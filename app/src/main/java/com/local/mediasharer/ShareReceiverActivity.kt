package com.local.mediasharer

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.local.mediasharer.databinding.ActivityShareReceiverBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Прозрачная Activity-шторка поверх YouTube или X (Twitter): принимает входящую ссылку
 * из системного меню «Поделиться», отображает прогресс и сразу открывает выбор чата Telegram.
 */
class ShareReceiverActivity : AppCompatActivity() {

    private lateinit var binding: ActivityShareReceiverBinding
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var stateCollectorJob: Job? = null
    private var lastRawInput: String = ""
    private var handledTerminalTaskId: Long = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityShareReceiverBinding.inflate(layoutInflater)
        setContentView(binding.root)
        requestMaxRefreshRate()

        setupListeners()

        // Запускаем новую загрузку только при первичном открытии, но не при пересоздании после поворота экрана
        if (savedInstanceState == null) {
            startFromIntent(intent)
        } else {
            lastRawInput = savedInstanceState.getString(KEY_LAST_INPUT).orEmpty()
            handledTerminalTaskId = savedInstanceState.getLong(KEY_HANDLED_TASK_ID, -1L)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        startFromIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        // Наблюдаем состояние шины только пока шторка на экране, чтобы исключить двойную отправку
        stateCollectorJob?.cancel()
        stateCollectorJob = uiScope.launch {
            DownloadStateBus.state.collect { state ->
                renderState(state)
            }
        }
    }

    override fun onStop() {
        stateCollectorJob?.cancel()
        stateCollectorJob = null
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_LAST_INPUT, lastRawInput)
        outState.putLong(KEY_HANDLED_TASK_ID, handledTerminalTaskId)
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun setupListeners() {
        binding.btnCancel.setOnClickListener {
            DownloadService.cancel(this)
            DownloadStateBus.resetToIdle()
            finish()
        }

        binding.btnClose.setOnClickListener {
            DownloadStateBus.resetToIdle()
            finish()
        }

        binding.btnRetry.setOnClickListener {
            if (lastRawInput.isNotBlank()) {
                DownloadStateBus.resetToIdle()
                showRunningUi("Share2TG", "Повторный запуск...", null)
                DownloadService.start(this, lastRawInput)
            } else {
                finish()
            }
        }

        // Закрытие по нажатию на затемнённый фон разрешено только в состоянии ошибки, чтобы случайно не сбить загрузку
        binding.rootOverlay.setOnClickListener {
            if (DownloadStateBus.state.value is TaskUiState.Error) {
                DownloadStateBus.resetToIdle()
                finish()
            }
        }
    }

    private fun startFromIntent(incomingIntent: Intent?) {
        val sharedText = if (incomingIntent?.action == Intent.ACTION_SEND && incomingIntent.type == "text/plain") {
            incomingIntent.getStringExtra(Intent.EXTRA_TEXT).orEmpty().trim()
        } else {
            ""
        }

        if (sharedText.isEmpty()) {
            showErrorUi("Входящая ссылка не обнаружена.")
            return
        }

        lastRawInput = sharedText
        handledTerminalTaskId = -1L
        DownloadStateBus.resetToIdle()
        showRunningUi("Share2TG", "Запуск обработки...", null)
        DownloadService.start(this, sharedText)
    }

    private fun renderState(state: TaskUiState) {
        when (state) {
            is TaskUiState.Idle -> {
                // Ожидание инициализации новой задачи
            }
            is TaskUiState.Running -> {
                showRunningUi(state.sourceLabel, state.stageText, state.progressPercent)
            }
            is TaskUiState.Success -> {
                if (handledTerminalTaskId == state.taskId) return
                handledTerminalTaskId = state.taskId
                dispatchShareResult(state.payload)
            }
            is TaskUiState.Error -> {
                if (state.rawInput.isNotBlank()) {
                    lastRawInput = state.rawInput
                }
                showErrorUi(state.message)
            }
            is TaskUiState.Cancelled -> {
                if (handledTerminalTaskId == state.taskId) return
                handledTerminalTaskId = state.taskId
                DownloadStateBus.resetToIdle()
                finish()
            }
        }
    }

    private fun dispatchShareResult(payload: SharePayload) {
        val result = TelegramSharer.share(this, payload, App.instance.prefs.shareTarget)
        DownloadStateBus.resetToIdle()

        when (result) {
            is ShareResult.Launched -> {
                if (result.copiedToClipboard) {
                    Toast.makeText(
                        this,
                        "Полный текст поста скопирован в буфер обмена",
                        Toast.LENGTH_LONG
                    ).show()
                }
                finish()
            }
            is ShareResult.Error -> {
                showErrorUi(result.message)
            }
        }
    }

    private fun showRunningUi(title: String, stage: String, progressPercent: Int?) {
        binding.tvTitle.text = title
        binding.tvStage.text = stage
        binding.tvStage.visibility = View.VISIBLE
        binding.tvError.visibility = View.GONE

        updateProgressIndicator(progressPercent)

        binding.btnCancel.visibility = View.VISIBLE
        binding.btnRetry.visibility = View.GONE
        binding.btnClose.visibility = View.GONE
    }

    private fun showErrorUi(message: String) {
        binding.tvTitle.text = "Не удалось обработать"
        binding.tvStage.visibility = View.GONE
        binding.progressIndicator.visibility = View.GONE
        binding.tvError.text = message
        binding.tvError.visibility = View.VISIBLE

        binding.btnCancel.visibility = View.GONE
        binding.btnRetry.visibility = if (lastRawInput.isNotBlank()) View.VISIBLE else View.GONE
        binding.btnClose.visibility = View.VISIBLE
    }

    /**
     * Безопасно переключает LinearProgressIndicator между неопределённым и процентным режимами
     * без IllegalStateException (особенность BaseProgressIndicator в Material Components).
     */
    private fun updateProgressIndicator(progressPercent: Int?) {
        val indicator = binding.progressIndicator
        if (progressPercent == null) {
            if (!indicator.isIndeterminate) {
                indicator.visibility = View.INVISIBLE
                indicator.isIndeterminate = true
            }
            indicator.visibility = View.VISIBLE
        } else {
            indicator.visibility = View.VISIBLE
            indicator.setProgressCompat(progressPercent.coerceIn(0, 100), false)
        }
    }

    companion object {
        private const val KEY_LAST_INPUT = "key_last_input"
        private const val KEY_HANDLED_TASK_ID = "key_handled_task_id"
    }
}
