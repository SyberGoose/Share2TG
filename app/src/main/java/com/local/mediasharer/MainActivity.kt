package com.local.mediasharer

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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
 * Главный экран приложения: ручной запуск обработки ссылки, пресеты YouTube и X,
 * обновление движка, контроль кэша, прокси/cookies и модуль обновлений из GitHub Releases.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val appUpdater = AppUpdater()

    private var stateCollectorJob: Job? = null
    private var updateCheckJob: Job? = null
    private var updateDownloadJob: Job? = null
    private var handledTerminalTaskId: Long = -1L
    private var proxyExpanded: Boolean = false
    private var availableRelease: ReleaseInfo? = null
    private var pendingInstallAfterPermission: Boolean = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Результат не блокирует работу приложения */ }

    private val installPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (!pendingInstallAfterPermission) return@registerForActivityResult
        pendingInstallAfterPermission = false
        val release = availableRelease ?: return@registerForActivityResult
        if (AppUpdater.canRequestPackageInstalls(this)) {
            startUpdateDownload(release)
        } else {
            binding.tvUpdateStatus.text = "Разрешение на установку обновлений не выдано."
        }
    }

    private val cookiesPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importCookiesFile(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        requestMaxRefreshRate()

        bindInitialPreferences()
        bindInitialUpdateCard()
        setupListeners()
        requestNotificationPermissionIfNeeded()

        if (savedInstanceState == null && App.instance.prefs.isScheduledAppUpdateCheckDue()) {
            checkForAppUpdates(userInitiated = false)
        }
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
        appUpdater.cancelDownload()
        updateCheckJob?.cancel()
        updateDownloadJob?.cancel()
        uiScope.cancel()
        super.onDestroy()
    }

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

        when (prefs.twitterTextMode) {
            TwitterTextMode.CARD -> binding.toggleTwitterText.check(R.id.btnTwitterTextCard)
            TwitterTextMode.CAPTION -> binding.toggleTwitterText.check(R.id.btnTwitterTextCaption)
            TwitterTextMode.NONE -> binding.toggleTwitterText.check(R.id.btnTwitterTextNone)
        }

        binding.switchIncludeQuoteMedia.isChecked = prefs.includeQuoteMedia
        binding.switchTwitterComposer.isChecked = prefs.showTwitterComposer
        binding.switchTwitterGif.isChecked = prefs.convertTwitterGif
        binding.switchTranslateTwitter.isChecked = prefs.translateTwitterToRu
        binding.switchAutoUpdate.isChecked = prefs.autoUpdateEngine
        binding.etProxy.setText(prefs.proxyUrl)

        if (prefs.proxyUrl.isNotEmpty()) {
            setProxySectionExpanded(true)
        }
    }

    private fun bindInitialUpdateCard() {
        binding.tvAppVersion.text = "v${BuildConfig.VERSION_NAME}"
        val cachedNotes = App.instance.prefs.getCachedReleaseNotes(BuildConfig.VERSION_CODE)
        if (!cachedNotes.isNullOrBlank()) {
            showReleaseNotesBlock(
                title = "Что добавлено в версии v${BuildConfig.VERSION_NAME}:",
                notes = cachedNotes
            )
        }
    }

    private fun setupListeners() {
        val prefs = App.instance.prefs

        binding.btnPaste.setOnClickListener { pasteFromClipboard() }
        binding.btnDownload.setOnClickListener { startManualDownload() }
        binding.btnCancelDownload.setOnClickListener {
            DownloadService.cancel(this)
            DownloadStateBus.resetToIdle()
            hideProgressUi()
        }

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

        binding.toggleTwitterText.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.twitterTextMode = when (checkedId) {
                R.id.btnTwitterTextCaption -> TwitterTextMode.CAPTION
                R.id.btnTwitterTextNone -> TwitterTextMode.NONE
                else -> TwitterTextMode.CARD
            }
        }

        binding.switchIncludeQuoteMedia.setOnCheckedChangeListener { _, isChecked ->
            prefs.includeQuoteMedia = isChecked
        }

        binding.switchTwitterComposer.setOnCheckedChangeListener { _, isChecked ->
            prefs.showTwitterComposer = isChecked
        }

        binding.switchTwitterGif.setOnCheckedChangeListener { _, isChecked ->
            prefs.convertTwitterGif = isChecked
        }

        binding.switchTranslateTwitter.setOnCheckedChangeListener { _, isChecked ->
            prefs.translateTwitterToRu = isChecked
        }

        binding.switchAutoUpdate.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoUpdateEngine = isChecked
        }

        binding.btnUpdateEngine.setOnClickListener { triggerEngineUpdate() }
        binding.btnClearCache.setOnClickListener { triggerCacheClear() }

        binding.headerProxy.setOnClickListener { setProxySectionExpanded(!proxyExpanded) }
        binding.btnSaveProxy.setOnClickListener { saveProxySetting() }
        binding.btnTestProxy.setOnClickListener { testProxyConnectivity() }

        binding.btnImportCookies.setOnClickListener {
            cookiesPickerLauncher.launch(arrayOf("*/*"))
        }
        binding.btnClearCookies.setOnClickListener { clearCookiesFile() }

        binding.btnCheckUpdate.setOnClickListener { checkForAppUpdates(userInitiated = true) }
        binding.btnInstallUpdate.setOnClickListener {
            availableRelease?.let { startUpdateFlow(it) }
        }
        binding.btnCancelAppUpdate.setOnClickListener {
            appUpdater.cancelDownload()
            updateDownloadJob?.cancel()
            hideUpdateDownloadUi()
            binding.tvUpdateStatus.text = "Загрузка обновления отменена."
        }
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
            is TaskUiState.Idle -> hideProgressUi()
            is TaskUiState.Running -> {
                binding.tvMainError.visibility = View.GONE
                binding.progressContainer.visibility = View.VISIBLE
                binding.btnDownload.isEnabled = false
                binding.btnClearCache.isEnabled = false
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
        binding.btnClearCache.isEnabled = true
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
            binding.btnClearCache.isEnabled = DownloadStateBus.state.value !is TaskUiState.Running
            refreshCacheStatusText(prefix = "Кэш очищен. ")
        }
    }

    private fun refreshRuntimeIndicators() {
        updateTelegramHint()
        refreshCacheStatusText()
        refreshCookiesStatusUi()
    }

    private fun refreshCookiesStatusUi(customMessage: String? = null) {
        val hasCookies = CookiesManager.hasCookies(this)
        binding.tvCookiesStatus.text = customMessage ?: CookiesManager.getStatusText(this)
        binding.btnClearCookies.visibility = if (hasCookies) View.VISIBLE else View.GONE
    }

    private fun importCookiesFile(uri: Uri) {
        binding.btnImportCookies.isEnabled = false
        binding.tvCookiesStatus.text = "Проверка файла cookies..."

        uiScope.launch {
            val result = withContext(Dispatchers.IO) {
                CookiesManager.importFromUri(applicationContext, uri)
            }
            binding.btnImportCookies.isEnabled = true
            result.fold(
                onSuccess = { msg -> refreshCookiesStatusUi(msg) },
                onFailure = { err ->
                    refreshCookiesStatusUi(err.localizedMessage ?: "Не удалось импортировать файл cookies.")
                }
            )
        }
    }

    private fun clearCookiesFile() {
        uiScope.launch {
            withContext(Dispatchers.IO) {
                CookiesManager.clear(applicationContext)
            }
            refreshCookiesStatusUi("Cookies YouTube удалены.")
        }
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

    private fun checkForAppUpdates(userInitiated: Boolean) {
        if (updateCheckJob?.isActive == true || updateDownloadJob?.isActive == true) return

        if (userInitiated) {
            binding.btnCheckUpdate.isEnabled = false
            binding.tvUpdateStatus.text = "Проверка обновлений на GitHub..."
        }

        updateCheckJob = uiScope.launch {
            val result = appUpdater.checkForUpdate(App.instance)
            if (isFinishing || isDestroyed) return@launch

            binding.btnCheckUpdate.isEnabled = true

            when (result) {
                is UpdateCheckResult.UpdateAvailable -> {
                    val rel = result.release
                    availableRelease = rel
                    val sizeMb = if (rel.apkSizeBytes > 0L) {
                        String.format(Locale.US, " (~%.0f МБ)", rel.apkSizeBytes / (1024.0 * 1024.0))
                    } else {
                        ""
                    }
                    binding.tvUpdateStatus.text = "Доступна новая версия v${rel.versionName}$sizeMb."
                    showReleaseNotesBlock("Что нового в v${rel.versionName}:", rel.releaseNotes)
                    binding.btnInstallUpdate.visibility = View.VISIBLE

                    if (!userInitiated && rel.versionCode > App.instance.prefs.notifiedVersionCode) {
                        App.instance.prefs.notifiedVersionCode = rel.versionCode
                        showOneTimeUpdateDialog(rel)
                    }
                }
                is UpdateCheckResult.UpToDate -> {
                    availableRelease = null
                    binding.btnInstallUpdate.visibility = View.GONE
                    binding.tvUpdateStatus.text = "Установлена актуальная версия (v${result.currentVersionName})."
                    if (!result.releaseNotes.isNullOrBlank()) {
                        showReleaseNotesBlock(
                            "Что добавлено в версии v${result.currentVersionName}:",
                            result.releaseNotes
                        )
                    }
                }
                is UpdateCheckResult.NoReleasesYet -> {
                    availableRelease = null
                    binding.btnInstallUpdate.visibility = View.GONE
                    if (userInitiated) {
                        binding.tvUpdateStatus.text =
                            "Опубликованных релизов на GitHub пока нет (установлена v${result.currentVersionName})."
                    }
                }
                is UpdateCheckResult.Error -> {
                    if (userInitiated) {
                        binding.tvUpdateStatus.text = result.message
                    }
                }
            }
        }
    }

    private fun showReleaseNotesBlock(title: String, notes: String) {
        binding.tvUpdateNotesTitle.text = title
        binding.tvUpdateNotes.text = notes
        binding.updateNotesContainer.visibility = View.VISIBLE
    }

    private fun showOneTimeUpdateDialog(release: ReleaseInfo) {
        if (isFinishing || isDestroyed) return
        MaterialAlertDialogBuilder(this)
            .setTitle("Доступно обновление v${release.versionName}")
            .setMessage(release.releaseNotes)
            .setPositiveButton("Обновить") { _, _ ->
                startUpdateFlow(release)
            }
            .setNegativeButton("Не сейчас", null)
            .show()
    }

    private fun startUpdateFlow(release: ReleaseInfo) {
        if (updateDownloadJob?.isActive == true) return

        if (!AppUpdater.canRequestPackageInstalls(this)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Разрешение на установку")
                .setMessage(
                    "Чтобы установить обновление напрямую из приложения, разрешите Share2TG " +
                        "установку приложений из этого источника в настройках Android."
                )
                .setPositiveButton("Открыть настройки") { _, _ ->
                    pendingInstallAfterPermission = true
                    installPermissionLauncher.launch(AppUpdater.buildInstallPermissionIntent(this))
                }
                .setNegativeButton("Отмена", null)
                .show()
            return
        }

        startUpdateDownload(release)
    }

    private fun startUpdateDownload(release: ReleaseInfo) {
        if (updateDownloadJob?.isActive == true) return

        binding.btnCheckUpdate.isEnabled = false
        binding.btnInstallUpdate.isEnabled = false
        binding.updateProgressContainer.visibility = View.VISIBLE
        binding.tvUpdateDownloadStage.text = "Загрузка v${release.versionName}..."
        updateAppDownloadIndicator(null)

        updateDownloadJob = uiScope.launch {
            val downloadResult = appUpdater.downloadUpdate(App.instance, release) { pct ->
                uiScope.launch {
                    if (isFinishing || isDestroyed) return@launch
                    binding.tvUpdateDownloadStage.text = if (pct != null) {
                        "Загрузка v${release.versionName}: $pct%"
                    } else {
                        "Подготовка загрузки v${release.versionName}..."
                    }
                    updateAppDownloadIndicator(pct)
                }
            }

            if (isFinishing || isDestroyed) return@launch
            hideUpdateDownloadUi()

            when (downloadResult) {
                is ApkDownloadResult.Success -> {
                    binding.tvUpdateStatus.text = "Файл обновления готов. Запуск установщика..."
                    val launchRes = AppUpdater.launchApkInstaller(this@MainActivity, downloadResult.apkFile)
                    launchRes.onFailure { err ->
                        binding.tvUpdateStatus.text =
                            "Не удалось открыть установщик: ${err.localizedMessage ?: "неизвестная ошибка"}"
                    }
                }
                is ApkDownloadResult.Failure -> {
                    binding.tvUpdateStatus.text = downloadResult.message
                }
                ApkDownloadResult.Cancelled -> {
                    binding.tvUpdateStatus.text = "Загрузка обновления отменена."
                }
            }
        }
    }

    private fun hideUpdateDownloadUi() {
        binding.updateProgressContainer.visibility = View.GONE
        binding.btnCheckUpdate.isEnabled = true
        binding.btnInstallUpdate.isEnabled = true
    }

    private fun updateAppDownloadIndicator(progressPercent: Int?) {
        val indicator = binding.updateProgressIndicator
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
