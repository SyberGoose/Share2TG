package com.local.mediasharer

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.checkbox.MaterialCheckBox
import com.local.mediasharer.databinding.ActivityShareReceiverBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Экран приёма ссылок из системного меню «Поделиться»: отображает прогресс обработки,
 * опциональный конструктор выбора элементов поста X и передаёт результат в Telegram.
 */
class ShareReceiverActivity : AppCompatActivity() {

    private lateinit var binding: ActivityShareReceiverBinding
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var stateCollectorJob: Job? = null
    private var inspectJob: Job? = null
    private var inspectExtractor: TwitterExtractor? = null

    private var lastRawInput: String = ""
    private var expectedTaskId: Long = -1L
    private var handledTerminalTaskId: Long = -1L

    // Состояние активного конструктора поста X
    private var inspectedTweet: InspectedTweet? = null
    private var lastSubmittedPlan: TwitterSharePlan? = null
    private val mediaCheckBoxes = linkedMapOf<String, MaterialCheckBox>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityShareReceiverBinding.inflate(layoutInflater)
        setContentView(binding.root)
        requestMaxRefreshRate()

        setupListeners()

        if (savedInstanceState == null) {
            startFromIntent(intent)
        } else {
            lastRawInput = savedInstanceState.getString(KEY_LAST_INPUT).orEmpty()
            expectedTaskId = savedInstanceState.getLong(KEY_EXPECTED_TASK_ID, -1L)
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
        outState.putLong(KEY_EXPECTED_TASK_ID, expectedTaskId)
        outState.putLong(KEY_HANDLED_TASK_ID, handledTerminalTaskId)
    }

    override fun onDestroy() {
        cancelPendingInspection()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun setupListeners() {
        binding.btnCancel.setOnClickListener {
            cancelPendingInspection()
            DownloadService.cancel(this)
            DownloadStateBus.resetToIdle()
            finish()
        }

        binding.btnClose.setOnClickListener {
            cancelPendingInspection()
            DownloadStateBus.resetToIdle()
            finish()
        }

        binding.btnRetry.setOnClickListener {
            val existingInspected = inspectedTweet
            val existingPlan = lastSubmittedPlan
            if (existingInspected != null && existingPlan != null) {
                handledTerminalTaskId = -1L
                DownloadStateBus.resetToIdle()
                showRunningUi("X (Twitter)", "Повторная загрузка...", null)
                expectedTaskId = DownloadService.startWithTwitterPlan(this, existingInspected, existingPlan)
            } else if (lastRawInput.isNotBlank()) {
                launchInput(lastRawInput)
            } else {
                finish()
            }
        }

        binding.toggleComposerText.addOnButtonCheckedListener { _, _, isChecked ->
            if (isChecked) {
                updateComposerSendButtonState()
            }
        }

        binding.btnComposerSend.setOnClickListener {
            submitComposerPlan()
        }
    }

    private fun startFromIntent(incomingIntent: Intent?) {
        val sharedText = if (incomingIntent?.action == Intent.ACTION_SEND && incomingIntent.type == "text/plain") {
            incomingIntent.getStringExtra(Intent.EXTRA_TEXT).orEmpty().trim()
        } else {
            ""
        }

        if (sharedText.isEmpty()) {
            expectedTaskId = -1L
            DownloadStateBus.resetToIdle()
            showErrorUi("Входящая ссылка не обнаружена.")
            return
        }

        launchInput(sharedText)
    }

    private fun launchInput(rawInput: String) {
        cancelPendingInspection()
        inspectedTweet = null
        lastSubmittedPlan = null
        lastRawInput = rawInput
        handledTerminalTaskId = -1L
        DownloadStateBus.resetToIdle()

        val parsed = LinkRouter.parse(rawInput)
        if (parsed is ParsedLink.Twitter && App.instance.prefs.showTwitterComposer) {
            startTwitterInspection(parsed)
        } else {
            showRunningUi("Share2TG", "Запуск обработки...", null)
            expectedTaskId = DownloadService.start(this, rawInput)
        }
    }

    /**
     * Загружает только метаданные и список медиа поста X, после чего открывает конструктор.
     */
    private fun startTwitterInspection(link: ParsedLink.Twitter) {
        expectedTaskId = -1L
        showRunningUi("X (Twitter)", "Загрузка структуры поста...", null)

        val extractor = TwitterExtractor(App.instance)
        inspectExtractor = extractor

        inspectJob = uiScope.launch {
            val result = extractor.inspect(link) { progress ->
                uiScope.launch {
                    if (!isFinishing && !isDestroyed) {
                        showRunningUi("X (Twitter)", progress.stageText, progress.progressPercent)
                    }
                }
            }

            if (isFinishing || isDestroyed) return@launch
            inspectExtractor = null

            when (result) {
                is TweetInspectResult.Ready -> {
                    inspectedTweet = result.inspected
                    showComposerUi(result.inspected)
                }
                is TweetInspectResult.FallbackToYtdlp -> {
                    showRunningUi("X (Twitter)", "Резервная загрузка медиа...", null)
                    expectedTaskId = DownloadService.start(this@ShareReceiverActivity, link.canonicalUrl)
                }
                is TweetInspectResult.Error -> {
                    showErrorUi(result.userMessage)
                }
                TweetInspectResult.Cancelled -> {
                    // Отмена инициирована пользователем
                }
            }
        }
    }

    private fun showComposerUi(inspected: InspectedTweet) {
        val defaultPlan = TwitterExtractor.buildDefaultPlan(inspected, App.instance.prefs)

        binding.tvTitle.text = "Настройка отправки X"
        binding.tvStage.visibility = View.GONE
        binding.progressIndicator.visibility = View.GONE
        binding.tvError.visibility = View.GONE
        binding.composerContainer.visibility = View.VISIBLE

        val main = inspected.mainTweet
        val summaryPreview = buildString {
            append("@${main.authorHandle}")
            if (main.text.isNotBlank()) {
                append(": ")
                append(main.text)
            } else if (main.quote != null) {
                append(" (цитата @${main.quote.authorHandle})")
            }
        }
        binding.tvComposerSummary.text = summaryPreview

        when (defaultPlan.textMode) {
            TwitterTextMode.CARD -> binding.toggleComposerText.check(R.id.btnComposerCard)
            TwitterTextMode.CAPTION -> binding.toggleComposerText.check(R.id.btnComposerCaption)
            TwitterTextMode.NONE -> binding.toggleComposerText.check(R.id.btnComposerNone)
        }

        binding.composerMediaList.removeAllViews()
        mediaCheckBoxes.clear()

        if (inspected.allMedia.isEmpty()) {
            binding.tvComposerMediaHeader.visibility = View.GONE
            binding.composerMediaList.visibility = View.GONE
            binding.tvComposerEmptyHint.visibility = View.VISIBLE
        } else {
            binding.tvComposerMediaHeader.visibility = View.VISIBLE
            binding.composerMediaList.visibility = View.VISIBLE
            binding.tvComposerEmptyHint.visibility = View.GONE

            // Нумеруем медиа отдельно по каждому типу для понятной подписи чекбокса
            val typeCounters = mutableMapOf<TweetMediaType, Int>()
            for (item in inspected.allMedia) {
                val number = (typeCounters[item.type] ?: 0) + 1
                typeCounters[item.type] = number

                val checkBox = MaterialCheckBox(this).apply {
                    text = "${item.type.label} $number (${item.source.label})"
                    isChecked = item.id in defaultPlan.selectedMediaIds
                    setOnCheckedChangeListener { _, _ -> updateComposerSendButtonState() }
                }
                mediaCheckBoxes[item.id] = checkBox
                binding.composerMediaList.addView(checkBox)
            }
        }

        binding.btnCancel.visibility = View.VISIBLE
        binding.btnComposerSend.visibility = View.VISIBLE
        binding.btnRetry.visibility = View.GONE
        binding.btnClose.visibility = View.GONE

        updateComposerSendButtonState()
    }

    private fun readSelectedTextMode(): TwitterTextMode {
        return when (binding.toggleComposerText.checkedButtonId) {
            R.id.btnComposerCaption -> TwitterTextMode.CAPTION
            R.id.btnComposerNone -> TwitterTextMode.NONE
            else -> TwitterTextMode.CARD
        }
    }

    private fun updateComposerSendButtonState() {
        val textMode = readSelectedTextMode()
        val hasSelectedMedia = mediaCheckBoxes.values.any { it.isChecked }
        binding.btnComposerSend.isEnabled = (textMode != TwitterTextMode.NONE) || hasSelectedMedia
    }

    private fun submitComposerPlan() {
        val inspected = inspectedTweet ?: return
        val selectedIds = mediaCheckBoxes.filterValues { it.isChecked }.keys.toSet()
        val plan = TwitterSharePlan(
            textMode = readSelectedTextMode(),
            selectedMediaIds = selectedIds
        )
        lastSubmittedPlan = plan
        handledTerminalTaskId = -1L
        DownloadStateBus.resetToIdle()
        showRunningUi("X (Twitter)", "Загрузка выбранного...", null)
        expectedTaskId = DownloadService.startWithTwitterPlan(this, inspected, plan)
    }

    private fun cancelPendingInspection() {
        inspectExtractor?.cancelActive()
        inspectExtractor = null
        inspectJob?.cancel()
        inspectJob = null
    }

    private fun renderState(state: TaskUiState) {
        when (state) {
            is TaskUiState.Idle -> Unit
            is TaskUiState.Running -> {
                if (expectedTaskId > 0L && state.taskId != expectedTaskId) return
                showRunningUi(state.sourceLabel, state.stageText, state.progressPercent)
            }
            is TaskUiState.Success -> {
                if (expectedTaskId > 0L && state.taskId != expectedTaskId) return
                if (handledTerminalTaskId == state.taskId) return
                handledTerminalTaskId = state.taskId
                dispatchShareResult(state.payload)
            }
            is TaskUiState.Error -> {
                if (expectedTaskId > 0L && state.taskId != expectedTaskId) return
                if (state.rawInput.isNotBlank()) {
                    lastRawInput = state.rawInput
                }
                showErrorUi(state.message)
            }
            is TaskUiState.Cancelled -> {
                if (expectedTaskId > 0L && state.taskId != expectedTaskId) return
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
        binding.composerContainer.visibility = View.GONE

        updateProgressIndicator(progressPercent)

        binding.btnCancel.visibility = View.VISIBLE
        binding.btnComposerSend.visibility = View.GONE
        binding.btnRetry.visibility = View.GONE
        binding.btnClose.visibility = View.GONE
    }

    private fun showErrorUi(message: String) {
        binding.tvTitle.text = "Не удалось обработать"
        binding.tvStage.visibility = View.GONE
        binding.progressIndicator.visibility = View.GONE
        binding.composerContainer.visibility = View.GONE
        binding.tvError.text = message
        binding.tvError.visibility = View.VISIBLE

        binding.btnCancel.visibility = View.GONE
        binding.btnComposerSend.visibility = View.GONE
        binding.btnRetry.visibility = if (lastRawInput.isNotBlank()) View.VISIBLE else View.GONE
        binding.btnClose.visibility = View.VISIBLE
    }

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
        private const val KEY_EXPECTED_TASK_ID = "key_expected_task_id"
        private const val KEY_HANDLED_TASK_ID = "key_handled_task_id"
    }
}
