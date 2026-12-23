package com.local.mediasharer

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Извлекает YouTube Shorts и короткие видео через встроенный yt-dlp с приоритетом H.264/AAC (MP4),
 * защитой от стримов, контролем размера, опциональными cookies и автообновлением движка при сбое парсинга.
 */
class YouTubeExtractor(private val app: App) : ContentExtractor<ParsedLink.YouTube> {

    private val cancelled = AtomicBoolean(false)
    private val activeProcessId = AtomicReference<String?>(null)

    override suspend fun extract(
        link: ParsedLink.YouTube,
        jobDir: File,
        onProgress: (ExtractionProgress) -> Unit
    ): ExtractionResult = withContext(Dispatchers.IO) {
        cancelled.set(false)

        if (!app.isNetworkAvailable()) {
            return@withContext ExtractionResult.Failure("Нет подключения к интернету. Проверьте сеть или VPN.")
        }

        val maxSizeMb = app.prefs.maxFileSize.mb
        // Для раздельной загрузки видео и аудио с последующей склейкой требуется ~2x объёма файла
        val requiredFreeMb = maxSizeMb * 2 + 50
        if (!app.cacheJanitor.hasEnoughFreeSpace(requiredFreeMb)) {
            return@withContext ExtractionResult.Failure(
                "Недостаточно свободной памяти на телефоне (требуется от $requiredFreeMb МБ)."
            )
        }

        onProgress(ExtractionProgress("Подготовка загрузчика..."))
        val initResult = app.ensureEnginesInitialized()
        if (initResult.isFailure) {
            return@withContext ExtractionResult.Failure(
                "Не удалось запустить движок загрузки. Попробуйте перезапустить приложение."
            )
        }

        if (cancelled.get()) return@withContext ExtractionResult.Cancelled

        // Плановое обновление yt-dlp выполняется не чаще раза в 7 дней и не блокирует загрузку при сбое
        if (app.prefs.isScheduledEngineUpdateDue()) {
            onProgress(ExtractionProgress("Проверка обновлений движка..."))
            runCatching {
                YoutubeDL.getInstance().updateYoutubeDL(app.applicationContext)
                app.prefs.lastEngineUpdateMs = System.currentTimeMillis()
            }
        }

        if (cancelled.get()) return@withContext ExtractionResult.Cancelled

        val firstAttempt = runSingleAttempt(link, jobDir, maxSizeMb, onProgress)
        if (firstAttempt !is AttemptOutcome.Failed) {
            return@withContext mapTerminalAttempt(firstAttempt, link)
        }

        // Самовосстановление: если YouTube изменил алгоритм выдачи, обновляем yt-dlp и повторяем 1 раз
        if (app.prefs.autoUpdateEngine && isRecoverableExtractionError(firstAttempt.rawError)) {
            onProgress(ExtractionProgress("Обновление движка после сбоя YouTube..."))
            val updated = runCatching {
                val status = YoutubeDL.getInstance().updateYoutubeDL(app.applicationContext)
                app.prefs.lastEngineUpdateMs = System.currentTimeMillis()
                status != null
            }.getOrDefault(false)

            if (cancelled.get()) return@withContext ExtractionResult.Cancelled

            if (updated) {
                cleanJobArtifacts(jobDir)
                onProgress(ExtractionProgress("Повторная загрузка видео..."))
                val retryAttempt = runSingleAttempt(link, jobDir, maxSizeMb, onProgress)
                return@withContext mapTerminalAttempt(retryAttempt, link)
            }
        }

        val hasCookies = CookiesManager.hasCookies(app.applicationContext)
        ExtractionResult.Failure(translateError(firstAttempt.rawError, maxSizeMb, hasCookies))
    }

    override fun cancelActive() {
        cancelled.set(true)
        val pid = activeProcessId.getAndSet(null)
        if (pid != null) {
            runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
        }
    }

    private fun runSingleAttempt(
        link: ParsedLink.YouTube,
        jobDir: File,
        maxSizeMb: Int,
        onProgress: (ExtractionProgress) -> Unit
    ): AttemptOutcome {
        val processId = "yt_${UUID.randomUUID()}"
        activeProcessId.set(processId)

        val request = buildYoutubeRequest(link.canonicalUrl, jobDir, maxSizeMb)
        var lastReportedPercent = -1

        return try {
            onProgress(ExtractionProgress("Получение информации о видео..."))
            val response = YoutubeDL.getInstance().execute(request, processId) { progress, _, _ ->
                if (cancelled.get()) return@execute
                val pct = progress.toInt()
                if (pct in 0..100 && pct != lastReportedPercent) {
                    lastReportedPercent = pct
                    val stage = if (pct >= 99) "Сборка видео для Telegram..." else "Загрузка видео: $pct%"
                    onProgress(ExtractionProgress(stage, pct))
                }
            }

            if (cancelled.get()) {
                return AttemptOutcome.Cancelled
            }

            val outputFile = findDownloadedVideo(jobDir)
            if (outputFile != null) {
                AttemptOutcome.Success(outputFile)
            } else {
                // yt-dlp при срабатывании --max-filesize или --match-filter часто завершается с кодом 0 без файла
                val combinedOutput = "${response.out}\n${response.err}".trim()
                AttemptOutcome.Failed(
                    rawError = combinedOutput.ifEmpty { "empty_output_file" },
                    maxSizeMb = maxSizeMb
                )
            }
        } catch (ce: CancellationException) {
            cancelActive()
            throw ce
        } catch (e: Exception) {
            if (cancelled.get()) {
                AttemptOutcome.Cancelled
            } else {
                AttemptOutcome.Failed(
                    rawError = e.message.orEmpty().ifBlank { e.javaClass.simpleName },
                    maxSizeMb = maxSizeMb
                )
            }
        } finally {
            activeProcessId.compareAndSet(processId, null)
        }
    }

    private fun buildYoutubeRequest(
        canonicalUrl: String,
        jobDir: File,
        maxSizeMb: Int
    ): YoutubeDLRequest {
        val maxHeight = app.prefs.videoQuality.maxHeight
        val outputTemplate = File(jobDir, "video.%(ext)s").absolutePath

        return YoutubeDLRequest(canonicalUrl).apply {
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--socket-timeout", "15")
            addOption("--retries", "2")
            addOption("--fragment-retries", "2")
            addOption("--match-filter", "!is_live & !is_upcoming")
            addOption("--max-filesize", "${maxSizeMb}M")
            // Приоритет H.264 + AAC в MP4 исключает лишнюю перекодировку на CPU и гарантирует плеер в Telegram
            addOption("-f", "bv*[height<=$maxHeight]+ba/b[height<=$maxHeight]/best")
            addOption("-S", "res:$maxHeight,vcodec:h264,acodec:aac,ext:mp4:m4a")
            addOption("--merge-output-format", "mp4")
            addOption("-o", outputTemplate)

            CookiesManager.getCookiesFile(app.applicationContext)?.let { cookiesFile ->
                addOption("--cookies", cookiesFile.absolutePath)
            }

            PrefsStore.parseProxy(app.prefs.proxyUrl)?.let { parsedProxy ->
                addOption("--proxy", parsedProxy.normalizedUrl)
            }
        }
    }

    private fun mapTerminalAttempt(attempt: AttemptOutcome, link: ParsedLink.YouTube): ExtractionResult {
        return when (attempt) {
            is AttemptOutcome.Success -> {
                val mime = if (attempt.file.extension.equals("mp4", ignoreCase = true)) {
                    "video/mp4"
                } else {
                    "video/*"
                }
                val label = if (link.isShorts) "YouTube Shorts готов" else "Видео YouTube готово"
                ExtractionResult.Success(
                    payload = SharePayload.SingleFile(file = attempt.file, mimeType = mime),
                    summaryText = label
                )
            }
            is AttemptOutcome.Failed -> {
                val hasCookies = CookiesManager.hasCookies(app.applicationContext)
                ExtractionResult.Failure(translateError(attempt.rawError, attempt.maxSizeMb, hasCookies))
            }
            AttemptOutcome.Cancelled -> ExtractionResult.Cancelled
        }
    }

    private fun findDownloadedVideo(jobDir: File): File? {
        val candidates = jobDir.listFiles()?.filter { file ->
            file.isFile &&
                file.length() > 0L &&
                !file.name.startsWith(".") &&
                !isTemporaryName(file.name)
        }.orEmpty()

        val mp4File = candidates.firstOrNull { it.extension.equals("mp4", ignoreCase = true) }
        if (mp4File != null) return mp4File

        return candidates.firstOrNull { file ->
            file.extension.lowercase() in SUPPORTED_VIDEO_EXTENSIONS
        }
    }

    private fun cleanJobArtifacts(jobDir: File) {
        jobDir.listFiles()?.forEach { file ->
            if (!file.name.startsWith(".")) {
                file.deleteRecursively()
            }
        }
    }

    private fun isTemporaryName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".part") ||
            lower.endsWith(".ytdl") ||
            lower.endsWith(".temp") ||
            lower.endsWith(".tmp")
    }

    /**
     * Определяет, имеет ли смысл запускать автообновление yt-dlp (только для ошибок парсинга/форматов YouTube).
     */
    private fun isRecoverableExtractionError(rawError: String): Boolean {
        val low = rawError.lowercase()
        val nonRecoverableMarkers = listOf(
            "max-filesize",
            "larger than max",
            "does not pass filter",
            "is_live",
            "is_upcoming",
            "private video",
            "video unavailable",
            "this video has been removed",
            "sign in to confirm",
            "confirm your age",
            "not a bot",
            "timed out",
            "connection refused",
            "proxyerror",
            "failed to resolve",
            "nameresolutionerror",
            "network is unreachable",
            "no address associated"
        )
        return nonRecoverableMarkers.none { it in low }
    }

    /**
     * Преобразует диагностический вывод yt-dlp в краткую причину на русском языке.
     */
    private fun translateError(rawError: String, maxSizeMb: Int, hasCookies: Boolean): String {
        val low = rawError.lowercase()
        return when {
            "max-filesize" in low || "larger than max" in low ->
                "Видео превышает лимит размера ($maxSizeMb МБ). Увеличьте лимит в настройках."
            "does not pass filter" in low || "is_live" in low || "is_upcoming" in low || "live event" in low ->
                "Прямые трансляции и запланированные эфиры не поддерживаются."
            "private video" in low || "video unavailable" in low || "has been removed" in low ->
                "Видео недоступно, удалено или имеет закрытый доступ."
            "sign in to confirm" in low || "confirm your age" in low || "not a bot" in low -> {
                if (hasCookies) {
                    "YouTube запросил проверку (защита от ботов или 18+). Обновите cookies.txt или смените сервер VPN."
                } else {
                    "YouTube запросил проверку (защита от ботов или 18+). Смените сервер VPN или подключите cookies.txt в разделе «Сеть и прокси»."
                }
            }
            "proxy" in low || "socks" in low ->
                "Ошибка подключения через прокси. Проверьте адрес и порт прокси в настройках."
            "timed out" in low || "unable to download webpage" in low || "connection" in low ||
                "resolve" in low || "unreachable" in low || "reset by peer" in low ->
                "Нет ответа от YouTube. Проверьте интернет, VPN или настройки прокси."
            else ->
                "Не удалось скачать видео. Попробуйте повторить или обновить движок в настройках."
        }
    }

    private sealed class AttemptOutcome {
        data class Success(val file: File) : AttemptOutcome()
        data class Failed(val rawError: String, val maxSizeMb: Int) : AttemptOutcome()
        object Cancelled : AttemptOutcome()
    }

    companion object {
        private val SUPPORTED_VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "mov", "m4v")

        /**
         * Ручное обновление движка yt-dlp из экрана настроек.
         */
        suspend fun updateEngineNow(app: App): Result<String> = withContext(Dispatchers.IO) {
            if (!app.isNetworkAvailable()) {
                return@withContext Result.failure(IllegalStateException("Нет подключения к интернету."))
            }
            val init = app.ensureEnginesInitialized()
            if (init.isFailure) {
                return@withContext Result.failure(IllegalStateException("Движок загрузки ещё не инициализирован."))
            }

            runCatching {
                val context: Context = app.applicationContext
                val status = YoutubeDL.getInstance().updateYoutubeDL(context)
                app.prefs.lastEngineUpdateMs = System.currentTimeMillis()
                val version = YoutubeDL.getInstance().version(context).orEmpty()
                val versionSuffix = if (version.isNotBlank()) " ($version)" else ""

                when (status) {
                    YoutubeDL.UpdateStatus.DONE -> "Движок успешно обновлён$versionSuffix"
                    YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "Уже установлена актуальная версия$versionSuffix"
                    null -> "Не удалось проверить обновления. Проверьте сеть или VPN."
                }
            }
        }
    }
}