package com.local.mediasharer

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.local.mediasharer.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.Locale

/**
 * Минималистичный главный экран приложения: ручной запуск обработки ссылки,
 * понятные базовые настройки, обновление движка, контроль кэша и свёрнутый блок прокси.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var stateCollectorJob: Job? = null
    private var handledTerminalTaskId: Long = -1L
    private var proxyExpanded: Boolean = false

    // Запрос разрешения на показ уведомления прогресса (Android 13+); сервис работает и при отказе
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Результат не блокирует работу приложения */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        bindInitialPreferences()
        setupListeners()
        requestNotificationPermissionIfNeeded()
    }

    override fun onStart() {
        super.onStart()
        refreshRuntimeIndicators()
        stateCollectorJob?.cancel()
        stateCollectorJob = uiScope.launch {
            DownloadStateBus.state.collect { state ->
                renderTaskState(state)
            }
        }
    }

    override fun onStop() {
        stateCollectorJob?.cancel()
        stateCollectorJob = null
        super.onStop()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    /**
     * Заполняет все элементы настроек текущими значениями из PrefsStore до навешивания слушателей.
     */
    private fun bindInitialPreferences() {
        val prefs = App.instance.prefs

        when (prefs.videoQuality) {
            VideoQuality.STANDARD_720 -> binding.toggleQuality.check(R.id.btnQuality720)
            VideoQuality.HIGH_1080 -> binding.toggleQuality.check(R.id.btnQuality1080)
        }

        when (prefs.maxFileSize) {
            MaxFileSize.MB_50 -> binding.toggleSize.check(R.id.btnSize50)
            MaxFileSize.MB_150 -> binding.toggleSize.check(R.id.btnSize150)
            MaxFileSize.MB_300 -> binding.toggleSize.check(R.id.btnSize300)
        }

        when (prefs.shareTarget) {
            ShareTarget.TELEGRAM_DIRECT -> binding.toggleTarget.check(R.id.btnTargetTelegram)
            ShareTarget.SYSTEM_CHOOSER -> binding.toggleTarget.check(R.id.btnTargetChooser)
        }

        binding.switchTwitterGif.isChecked = prefs.convertTwitterGif
        binding.switchAutoUpdate.isChecked = prefs.autoUpdateEngine
        binding.etProxy.setText(prefs.proxyUrl)

        // Если прокси уже настроен пользователем, сразу раскрываем блок для наглядности
        if (prefs.proxyUrl.isNotEmpty()) {
            setProxySectionExpanded(true)
        }
    }

    private fun setupListeners() {
        val prefs = App.instance.prefs

        // Блок ручной загрузки
        binding.btnPaste.setOnClickListener { pasteFromClipboard() }
        binding.btnDownload.setOnClickListener { startManualDownload() }
        binding.btnCancelDownload.setOnClickListener {
            DownloadService.cancel(this)
            DownloadStateBus.resetToIdle()
            hideProgressUi()
        }

        // Основные настройки
        binding.toggleQuality.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.videoQuality = when (checkedId) {
                R.id.btnQuality1080 -> VideoQuality.HIGH_1080
                else -> VideoQuality.STANDARD_720
            }
        }

        binding.toggleSize.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.maxFileSize = when (checkedId) {
                R.id.btnSize50 -> MaxFileSize.MB_50
                R.id.btnSize300 -> MaxFileSize.MB_300
                else -> MaxFileSize.MB_150
            }
        }

        binding.toggleTarget.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.shareTarget = when (checkedId) {
                R.id.btnTargetChooser -> ShareTarget.SYSTEM_CHOOSER
                else -> ShareTarget.TELEGRAM_DIRECT
            }
            updateTelegramHint()
        }

        binding.switchTwitterGif.setOnCheckedChangeListener { _, isChecked ->
            prefs.convertTwitterGif = isChecked
        }

        binding.switchAutoUpdate.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoUpdateEngine = isChecked
        }

        // Обслуживание движка и очистка кэша
        binding.btnUpdateEngine.setOnClickListener { triggerEngineUpdate() }
        binding.btnClearCache.setOnClickListener { triggerCacheClear() }

        // Свёрнутый блок прокси
        binding.headerProxy.setOnClickListener { setProxySectionExpanded(!proxyExpanded) }
        binding.btnSaveProxy.setOnClickListener { saveProxySetting() }
        binding.btnTestProxy.setOnClickListener { testProxyConnectivity() }
    }

    private fun pasteFromClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = clipboard?.primaryClip
        if (clip == null || clip.itemCount == 0) {
            Toast.makeText(this, "Буфер обмена пуст", Toast.LENGTH_SHORT).show()
            return
        }
        val text = clip.getItemAt(0).coerceToText(this)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(this, "В буфере обмена нет текста", Toast.LENGTH_SHORT).show()
            return
        }
        binding.etLink.setText(text)
        binding.tilLink.error = null
        binding.tvMainError.visibility = View.GONE
    }

    private fun startManualDownload() {
        val rawInput = binding.etLink.text?.toString()?.trim().orEmpty()
        if (rawInput.isEmpty()) {
            binding.tilLink.error = "Вставьте ссылку на YouTube или X"
            return
        }

        binding.tilLink.error = null
        binding.tvMainError.visibility = View.GONE
        handledTerminalTaskId = -1L
        DownloadStateBus.resetToIdle()
        DownloadService.start(this, rawInput)
    }

    private fun renderTaskState(state: TaskUiState) {
        when (state) {
            is TaskUiState.Idle -> {
                hideProgressUi()
            }
            is TaskUiState.Running -> {
                binding.tvMainError.visibility = View.GONE
                binding.progressContainer.visibility = View.VISIBLE
                binding.btnDownload.isEnabled = false
                binding.tvProgressStage.text = "${state.sourceLabel}: ${state.stageText}"
                updateProgressIndicator(state.progressPercent)
            }
            is TaskUiState.Success -> {
                if (handledTerminalTaskId == state.taskId) return
                handledTerminalTaskId = state.taskId
                hideProgressUi()
                refreshCacheStatusText()

                val shareResult = TelegramSharer.share(this, state.payload, App.instance.prefs.shareTarget)
                DownloadStateBus.resetToIdle()

                when (shareResult) {
                    is ShareResult.Launched -> {
                        if (shareResult.copiedToClipboard) {
                            Toast.makeText(
                                this,
                                "Полный текст поста скопирован в буфер обмена",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    is ShareResult.Error -> {
                        binding.tvMainError.text = shareResult.message
                        binding.tvMainError.visibility = View.VISIBLE
                    }
                }
            }
            is TaskUiState.Error -> {
                hideProgressUi()
                binding.tvMainError.text = state.message
                binding.tvMainError.visibility = View.VISIBLE
                refreshCacheStatusText()
            }
            is TaskUiState.Cancelled -> {
                hideProgressUi()
                DownloadStateBus.resetToIdle()
                refreshCacheStatusText()
            }
        }
    }

    private fun hideProgressUi() {
        binding.progressContainer.visibility = View.GONE
        binding.btnDownload.isEnabled = true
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
            indicator.setProgressCompat(progressPercent.coerceIn(0, 100), true)
        }
    }

    private fun triggerEngineUpdate() {
        binding.btnUpdateEngine.isEnabled = false
        binding.tvMaintenanceStatus.text = "Проверка обновлений движка yt-dlp..."

        uiScope.launch {
            val result = YouTubeExtractor.updateEngineNow(App.instance)
            binding.btnUpdateEngine.isEnabled = true
            binding.tvMaintenanceStatus.text = result.fold(
                onSuccess = { it },
                onFailure = { "Ошибка обновления: ${it.localizedMessage ?: "проверьте сеть или VPN"}" }
            )
        }
    }

    private fun triggerCacheClear() {
        binding.btnClearCache.isEnabled = false
        uiScope.launch {
            withContext(Dispatchers.IO) {
                App.instance.cacheJanitor.clearAll()
            }
            binding.btnClearCache.isEnabled = true
            refreshCacheStatusText(prefix = "Кэш очищен. ")
        }
    }

    private fun refreshRuntimeIndicators() {
        updateTelegramHint()
        refreshCacheStatusText()
    }

    private fun updateTelegramHint() {
        val directMode = App.instance.prefs.shareTarget == ShareTarget.TELEGRAM_DIRECT
        val tgPackage = TelegramSharer.findInstalledTelegramPackage(this)
        if (directMode && tgPackage == null) {
            binding.tvTelegramStatus.text = "Официальный Telegram не найден — откроется системное меню выбора."
            binding.tvTelegramStatus.visibility = View.VISIBLE
        } else {
            binding.tvTelegramStatus.visibility = View.GONE
        }
    }

    private fun refreshCacheStatusText(prefix: String = "") {
        uiScope.launch {
            val sizeMb = withContext(Dispatchers.IO) {
                App.instance.cacheJanitor.getCacheSizeMb()
            }
            val formatted = String.format(Locale.US, "%.1f", sizeMb)
            binding.tvMaintenanceStatus.text = "${prefix}Временный кэш приложения: $formatted МБ (очищается автоматически)."
        }
    }

    private fun setProxySectionExpanded(expanded: Boolean) {
        proxyExpanded = expanded
        binding.proxyContent.visibility = if (expanded) View.VISIBLE else View.GONE
        binding.tvProxyChevron.text = if (expanded) "▲" else "▼"
    }

    private fun saveProxySetting() {
        val raw = binding.etProxy.text?.toString()?.trim().orEmpty()
        if (!PrefsStore.isProxyInputValid(raw)) {
            binding.tilProxy.error = "Укажите адрес вида http://127.0.0.1:10809 или socks5://127.0.0.1:10808"
            return
        }
        binding.tilProxy.error = null
        App.instance.prefs.proxyUrl = raw
        binding.tvProxyStatus.text = if (raw.isEmpty()) {
            "Прокси отключён (используется прямое соединение / системный VPN)."
        } else {
            "Прокси сохранён: $raw"
        }
        binding.tvProxyStatus.visibility = View.VISIBLE
    }

    /**
     * Проверяет доступность YouTube через введённый прокси (или системный VPN, если поле пустое).
     */
    private fun testProxyConnectivity() {
        val raw = binding.etProxy.text?.toString()?.trim().orEmpty()
        if (!PrefsStore.isProxyInputValid(raw)) {
            binding.tilProxy.error = "Некорректный формат прокси"
            return
        }
        binding.tilProxy.error = null
        binding.btnTestProxy.isEnabled = false
        binding.tvProxyStatus.text = "Проверка соединения с YouTube..."
        binding.tvProxyStatus.visibility = View.VISIBLE

        uiScope.launch {
            val outcomeText = withContext(Dispatchers.IO) {
                if (!App.instance.isNetworkAvailable()) {
                    return@withContext "Нет подключения к интернету."
                }
                val startMs = SystemClock.elapsedRealtime()
                val client = App.instance.buildHttpClient(raw)
                val request = Request.Builder()
                    .url("https://www.youtube.com/generate_204")
                    .head()
                    .build()

                try {
                    client.newCall(request).execute().use { response ->
                        val elapsed = SystemClock.elapsedRealtime() - startMs
                        if (response.code in 200..399) {
                            "Связь с YouTube есть (HTTP ${response.code}, ${elapsed} мс)."
                        } else {
                            "YouTube ответил кодом HTTP ${response.code}. Проверьте VPN или прокси."
                        }
                    }
                } catch (e: Exception) {
                    "Нет ответа от YouTube (${e.localizedMessage ?: e.javaClass.simpleName}). Проверьте порт или VPN."
                }
            }

            binding.btnTestProxy.isEnabled = true
            binding.tvProxyStatus.text = outcomeText
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
