package com.local.mediasharer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Состояние текущей задачи обработки ссылки, наблюдаемое интерфейсом (шторкой и главным экраном).
 */
sealed class TaskUiState {
    object Idle : TaskUiState()

    data class Running(
        val taskId: Long,
        val sourceLabel: String,
        val stageText: String,
        val progressPercent: Int? = null
    ) : TaskUiState()

    data class Success(
        val taskId: Long,
        val payload: SharePayload,
        val summaryText: String
    ) : TaskUiState()

    data class Error(
        val taskId: Long,
        val rawInput: String,
        val message: String
    ) : TaskUiState()

    data class Cancelled(val taskId: Long) : TaskUiState()
}

/**
 * Потокобезопасная шина состояния текущей задачи между DownloadService и Activity.
 */
object DownloadStateBus {
    private val _state = MutableStateFlow<TaskUiState>(TaskUiState.Idle)
    val state: StateFlow<TaskUiState> = _state.asStateFlow()

    fun update(newState: TaskUiState) {
        _state.value = newState
    }

    fun resetToIdle() {
        _state.value = TaskUiState.Idle
    }
}

/**
 * Кратковременный ForegroundService (dataSync), защищающий загрузку от остановки ОС при сворачивании
 * или блокировке экрана. После выдачи результата, ошибки или отмены немедленно завершает сам себя.
 */
class DownloadService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobLock = Any()

    private var activeJob: Job? = null
    private var activeCancelAction: (() -> Unit)? = null
    private var activeJobDir: File? = null
    private var activeTaskId: Long = 0L

    @Volatile
    private var lastNotificationUpdateMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                handleCancelRequest()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val rawInput = intent.getStringExtra(EXTRA_RAW_INPUT).orEmpty()
                val requestedTaskId = intent.getLongExtra(EXTRA_TASK_ID, 0L)
                val taskId = if (requestedTaskId > 0L) requestedTaskId else taskIdGenerator.incrementAndGet()
                // Обязательный немедленный переход в foreground после вызова startForegroundService
                enterForeground("Подготовка ссылки...", null)
                startExtractionTask(taskId, rawInput)
                return START_NOT_STICKY
            }
            else -> {
                finishForegroundAndStop()
                return START_NOT_STICKY
            }
        }
    }

    /**
     * Защитный обработчик системного таймаута dataSync ForegroundService на Android 15+.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        val (taskId, cancelAction, job, jobDir) = clearActiveRefs()
        cancelAction?.invoke()
        job?.cancel()
        if (jobDir != null) {
            App.instance.cacheJanitor.deleteJobDir(jobDir)
        }
        if (taskId != 0L) {
            DownloadStateBus.update(
                TaskUiState.Error(
                    taskId = taskId,
                    rawInput = "",
                    message = "Время загрузки истекло по ограничению системы. Попробуйте повторить."
                )
            )
        }
        finishForegroundAndStop()
    }

    override fun onDestroy() {
        val (_, cancelAction, job, _) = clearActiveRefs()
        cancelAction?.invoke()
        job?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startExtractionTask(taskId: Long, rawInput: String) {
        // Прерываем предыдущую задачу, если пользователь поделился новой ссылкой до завершения старой
        val (_, prevCancel, prevJob, prevDir) = clearActiveRefs()
        prevCancel?.invoke()
        prevJob?.cancel()
        if (prevDir != null) {
            serviceScope.launch { App.instance.cacheJanitor.deleteJobDir(prevDir) }
        }

        val parsed = LinkRouter.parse(rawInput)
        if (parsed is ParsedLink.Unsupported) {
            DownloadStateBus.update(
                TaskUiState.Error(
                    taskId = taskId,
                    rawInput = rawInput,
                    message = parsed.reason
                )
            )
            finishForegroundAndStop()
            return
        }

        val sourceLabel = when (parsed) {
            is ParsedLink.YouTube -> if (parsed.isShorts) "YouTube Shorts" else "YouTube"
            is ParsedLink.Twitter -> "X (Twitter)"
            is ParsedLink.Unsupported -> "Ссылка"
        }

        // Регистрируем activeTaskId до запуска корутины, чтобы исключить гонку с isTaskCurrent(taskId)
        synchronized(jobLock) {
            activeTaskId = taskId
            activeJob = null
            activeCancelAction = null
            activeJobDir = null
        }

        DownloadStateBus.update(
            TaskUiState.Running(
                taskId = taskId,
                sourceLabel = sourceLabel,
                stageText = "Подготовка...",
                progressPercent = null
            )
        )
        updateNotification("$sourceLabel: подготовка...", null, force = true)

        val job = serviceScope.launch {
            var jobDir: File? = null
            try {
                jobDir = App.instance.cacheJanitor.createJobDir()
                val result = when (parsed) {
                    is ParsedLink.YouTube -> {
                        val extractor = YouTubeExtractor(App.instance)
                        registerActiveState(taskId, jobDir) { extractor.cancelActive() }
                        extractor.extract(parsed, jobDir) { progress ->
                            if (!isTaskCurrent(taskId)) return@extract
                            DownloadStateBus.update(
                                TaskUiState.Running(
                                    taskId = taskId,
                                    sourceLabel = sourceLabel,
                                    stageText = progress.stageText,
                                    progressPercent = progress.progressPercent
                                )
                            )
                            updateNotification(
                                text = "$sourceLabel — ${progress.stageText}",
                                progressPercent = progress.progressPercent,
                                force = false
                            )
                        }
                    }
                    is ParsedLink.Twitter -> {
                        val extractor = TwitterExtractor(App.instance)
                        registerActiveState(taskId, jobDir) { extractor.cancelActive() }
                        extractor.extract(parsed, jobDir) { progress ->
                            if (!isTaskCurrent(taskId)) return@extract
                            DownloadStateBus.update(
                                TaskUiState.Running(
                                    taskId = taskId,
                                    sourceLabel = sourceLabel,
                                    stageText = progress.stageText,
                                    progressPercent = progress.progressPercent
                                )
                            )
                            updateNotification(
                                text = "$sourceLabel — ${progress.stageText}",
                                progressPercent = progress.progressPercent,
                                force = false
                            )
                        }
                    }
                    is ParsedLink.Unsupported -> {
                        ExtractionResult.Failure(parsed.reason)
                    }
                }

                if (!isTaskCurrent(taskId)) {
                    App.instance.cacheJanitor.deleteJobDir(jobDir)
                    return@launch
                }

                when (result) {
                    is ExtractionResult.Success -> {
                        App.instance.cacheJanitor.markJobCompleted(jobDir)
                        DownloadStateBus.update(
                            TaskUiState.Success(
                                taskId = taskId,
                                payload = result.payload,
                                summaryText = result.summaryText
                            )
                        )
                    }
                    is ExtractionResult.Failure -> {
                        App.instance.cacheJanitor.deleteJobDir(jobDir)
                        DownloadStateBus.update(
                            TaskUiState.Error(
                                taskId = taskId,
                                rawInput = rawInput,
                                message = result.userMessage
                            )
                        )
                    }
                    ExtractionResult.Cancelled -> {
                        App.instance.cacheJanitor.deleteJobDir(jobDir)
                        DownloadStateBus.update(TaskUiState.Cancelled(taskId))
                    }
                }
            } catch (_: CancellationException) {
                App.instance.cacheJanitor.deleteJobDir(jobDir)
                if (isTaskCurrent(taskId)) {
                    DownloadStateBus.update(TaskUiState.Cancelled(taskId))
                }
            } catch (e: Exception) {
                App.instance.cacheJanitor.deleteJobDir(jobDir)
                if (isTaskCurrent(taskId)) {
                    DownloadStateBus.update(
                        TaskUiState.Error(
                            taskId = taskId,
                            rawInput = rawInput,
                            message = "Сбой обработки: ${e.localizedMessage ?: "неизвестная ошибка"}"
                        )
                    )
                }
            } finally {
                val shouldStop = synchronized(jobLock) {
                    if (activeTaskId == taskId) {
                        activeTaskId = 0L
                        activeJob = null
                        activeCancelAction = null
                        activeJobDir = null
                        true
                    } else {
                        false
                    }
                }
                if (shouldStop) {
                    finishForegroundAndStop()
                }
            }
        }

        val superseded = synchronized(jobLock) {
            if (activeTaskId == taskId) {
                activeJob = job
                false
            } else {
                true
            }
        }
        if (superseded) {
            job.cancel()
        }
    }

    private fun handleCancelRequest() {
        val (cancelledTaskId, cancelAction, job, jobDir) = clearActiveRefs()
        cancelAction?.invoke()
        job?.cancel()
        if (jobDir != null) {
            serviceScope.launch { App.instance.cacheJanitor.deleteJobDir(jobDir) }
        }
        if (cancelledTaskId != 0L) {
            DownloadStateBus.update(TaskUiState.Cancelled(cancelledTaskId))
        }
        finishForegroundAndStop()
    }

    private fun registerActiveState(taskId: Long, jobDir: File, cancelAction: (() -> Unit)?) {
        synchronized(jobLock) {
            if (activeTaskId == taskId) {
                activeJobDir = jobDir
                activeCancelAction = cancelAction
            }
        }
    }

    private fun isTaskCurrent(taskId: Long): Boolean {
        return synchronized(jobLock) { activeTaskId == taskId }
    }

    private fun clearActiveRefs(): ActiveRefs {
        return synchronized(jobLock) {
            val snapshot = ActiveRefs(activeTaskId, activeCancelAction, activeJob, activeJobDir)
            activeTaskId = 0L
            activeCancelAction = null
            activeJob = null
            activeJobDir = null
            snapshot
        }
    }

    private fun enterForeground(text: String, progressPercent: Int?) {
        val notification = buildNotification(text, progressPercent)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
        lastNotificationUpdateMs = SystemClock.elapsedRealtime()
    }

    private fun updateNotification(text: String, progressPercent: Int?, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastNotificationUpdateMs < NOTIFICATION_THROTTLE_MS) return
        lastNotificationUpdateMs = now

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(text, progressPercent))
    }

    private fun buildNotification(text: String, progressPercent: Int?): Notification {
        val cancelIntent = Intent(this, DownloadService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPendingIntent = PendingIntent.getService(
            this,
            101,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .addAction(0, "Отмена", cancelPendingIntent)

        if (progressPercent != null) {
            builder.setProgress(100, progressPercent.coerceIn(0, 100), false)
        } else {
            builder.setProgress(0, 0, true)
        }

        return builder.build()
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            "Загрузка медиа",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Отображает прогресс загрузки видео и позволяет отменить задачу"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun finishForegroundAndStop() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private data class ActiveRefs(
        val taskId: Long,
        val cancelAction: (() -> Unit)?,
        val job: Job?,
        val jobDir: File?
    )

    companion object {
        private const val CHANNEL_ID = "share2tg_download"
        private const val NOTIFICATION_ID = 4201
        private const val NOTIFICATION_THROTTLE_MS = 400L

        private const val ACTION_START = "com.local.mediasharer.action.START"
        private const val ACTION_CANCEL = "com.local.mediasharer.action.CANCEL"
        private const val EXTRA_RAW_INPUT = "extra_raw_input"
        private const val EXTRA_TASK_ID = "extra_task_id"

        private val taskIdGenerator = AtomicLong(0L)

        /**
         * Запускает обработку ссылки в ForegroundService и возвращает уникальный taskId этой задачи.
         */
        fun start(context: Context, rawInput: String): Long {
            val taskId = taskIdGenerator.incrementAndGet()
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RAW_INPUT, rawInput)
                putExtra(EXTRA_TASK_ID, taskId)
            }
            ContextCompat.startForegroundService(context, intent)
            return taskId
        }

        /**
         * Отправляет сигнал отмены активной задачи.
         */
        fun cancel(context: Context) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_CANCEL
            }
            context.startService(intent)
        }
    }
}