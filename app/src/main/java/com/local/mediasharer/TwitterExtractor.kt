package com.local.mediasharer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Итог первичной инспекции поста X (до скачивания тяжёлых видео и фото).
 */
sealed class TweetInspectResult {
    data class Ready(val inspected: InspectedTweet) : TweetInspectResult()
    data class FallbackToYtdlp(val link: ParsedLink.Twitter) : TweetInspectResult()
    data class Error(val userMessage: String) : TweetInspectResult()
    object Cancelled : TweetInspectResult()
}

/**
 * Извлекает посты X (Twitter) в двухфазной модели: инспекция метаданных/перевода/списка медиа
 * (основной пост + цитата + родительский ответ) и выполнение плана (пресет или выбор конструктора).
 */
class TwitterExtractor(private val app: App) : ContentExtractor<ParsedLink.Twitter> {

    private val cancelled = AtomicBoolean(false)
    private val activeCalls = CopyOnWriteArrayList<Call>()
    private val activeProcess = AtomicReference<Process?>(null)
    private val activeYtdlpId = AtomicReference<String?>(null)

    /**
     * Полный цикл по сохранённым пресетам (используется при выключенном конструкторе и из главного экрана).
     */
    override suspend fun extract(
        link: ParsedLink.Twitter,
        jobDir: File,
        onProgress: (ExtractionProgress) -> Unit
    ): ExtractionResult = withContext(Dispatchers.IO) {
        when (val inspectRes = inspect(link, onProgress)) {
            is TweetInspectResult.Ready -> {
                val plan = buildDefaultPlan(inspectRes.inspected, app.prefs)
                executePlan(inspectRes.inspected, plan, jobDir, onProgress)
            }
            is TweetInspectResult.FallbackToYtdlp -> {
                val maxSizeMb = app.prefs.maxFileSize.mb
                val requiredFreeMb = maxSizeMb + 80
                if (!app.cacheJanitor.hasEnoughFreeSpace(requiredFreeMb)) {
                    return@withContext ExtractionResult.Failure(
                        "Недостаточно свободной памяти на телефоне (требуется от $requiredFreeMb МБ)."
                    )
                }
                onProgress(ExtractionProgress("Резервная загрузка медиа X..."))
                fallbackToYtdlpOnly(link, jobDir, maxSizeMb, onProgress)
            }
            is TweetInspectResult.Error -> ExtractionResult.Failure(inspectRes.userMessage)
            TweetInspectResult.Cancelled -> ExtractionResult.Cancelled
        }
    }

    /**
     * Фаза 1: загружает JSON-метаданные, родительский пост, применяет перевод на русский
     * и формирует плоский список всех медиавложений без скачивания файлов.
     */
    suspend fun inspect(
        link: ParsedLink.Twitter,
        onProgress: (ExtractionProgress) -> Unit
    ): TweetInspectResult = withContext(Dispatchers.IO) {
        cancelled.set(false)

        if (!app.isNetworkAvailable()) {
            return@withContext TweetInspectResult.Error("Нет подключения к интернету. Проверьте сеть или VPN.")
        }

        val client = app.buildHttpClient()
        onProgress(ExtractionProgress("Загрузка данных поста X..."))

        val rawMainTweet = fetchTweetMetadata(client, link.tweetId)
        if (cancelled.get()) return@withContext TweetInspectResult.Cancelled
        if (rawMainTweet == null) {
            return@withContext TweetInspectResult.FallbackToYtdlp(link)
        }

        val rawParentTweet = rawMainTweet.replyingToStatusId?.let { parentId ->
            if (cancelled.get()) return@withContext TweetInspectResult.Cancelled
            onProgress(ExtractionProgress("Загрузка поста, на который дан ответ..."))
            fetchTweetMetadata(client, parentId)
        }
        if (cancelled.get()) return@withContext TweetInspectResult.Cancelled

        val mainTweet: TweetMeta
        val parentTweet: TweetMeta?
        if (app.prefs.translateTwitterToRu) {
            val needAnyTranslation = needsTranslationPass(rawMainTweet) ||
                (rawParentTweet != null && needsTranslationPass(rawParentTweet))
            if (needAnyTranslation) {
                onProgress(ExtractionProgress("Перевод текста поста на русский..."))
            }
            mainTweet = applyRussianTranslation(client, rawMainTweet)
            parentTweet = rawParentTweet?.let { applyRussianTranslation(client, it) }
        } else {
            mainTweet = rawMainTweet
            parentTweet = rawParentTweet
        }
        if (cancelled.get()) return@withContext TweetInspectResult.Cancelled

        val allMedia = collectAllMedia(mainTweet, parentTweet)
        TweetInspectResult.Ready(
            InspectedTweet(
                link = link,
                mainTweet = mainTweet,
                parentTweet = parentTweet,
                allMedia = allMedia
            )
        )
    }

    /**
     * Фаза 2: скачивает только выбранные медиа из основного поста/цитаты/ответа
     * и формирует карточку PNG, текстовую подпись Telegram или чистые медиафайлы.
     */
    suspend fun executePlan(
        inspected: InspectedTweet,
        plan: TwitterSharePlan,
        jobDir: File,
        onProgress: (ExtractionProgress) -> Unit
    ): ExtractionResult = withContext(Dispatchers.IO) {
        cancelled.set(false)

        if (!app.isNetworkAvailable()) {
            return@withContext ExtractionResult.Failure("Нет подключения к интернету. Проверьте сеть или VPN.")
        }

        val maxSizeMb = app.prefs.maxFileSize.mb
        val requiredFreeMb = maxSizeMb + 80
        if (!app.cacheJanitor.hasEnoughFreeSpace(requiredFreeMb)) {
            return@withContext ExtractionResult.Failure(
                "Недостаточно свободной памяти на телефоне (требуется от $requiredFreeMb МБ)."
            )
        }

        val client = app.buildHttpClient()
        val mediaClient = client.newBuilder()
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        val mainTweet = inspected.mainTweet
        val parentTweet = inspected.parentTweet
        val selectedMedia = inspected.allMedia.filter { it.id in plan.selectedMediaIds }

        val downloadedMediaFiles = mutableListOf<File>()
        var allMediaAreImages = true

        val isMultiPhotoOnly = selectedMedia.size > 1 && selectedMedia.all { it.type == TweetMediaType.PHOTO }
        if (isMultiPhotoOnly) {
            onProgress(ExtractionProgress("Загрузка фото (${selectedMedia.size} шт.)..."))
            val parallelPhotos = coroutineScope {
                selectedMedia.mapIndexed { idx, item ->
                    async(Dispatchers.IO) {
                        if (cancelled.get()) return@async null
                        val file = File(jobDir, "photo_${idx + 1}.jpg")
                        if (downloadBinary(mediaClient, item.url, file, maxBytes = 25L * 1024 * 1024)) file else null
                    }
                }.awaitAll().filterNotNull()
            }
            downloadedMediaFiles += parallelPhotos
        } else if (selectedMedia.isNotEmpty()) {
            val totalMedia = selectedMedia.size
            for ((idx, item) in selectedMedia.withIndex()) {
                if (cancelled.get()) return@withContext ExtractionResult.Cancelled
                val labelIndex = if (totalMedia > 1) " (${idx + 1}/$totalMedia)" else ""
                val fallbackTweetUrl = item.ownerTweetId
                    ?.takeIf { it.isNotBlank() }
                    ?.let { "https://x.com/i/status/$it" }
                    ?: inspected.link.canonicalUrl

                when (item.type) {
                    TweetMediaType.PHOTO -> {
                        onProgress(ExtractionProgress("Загрузка фото$labelIndex..."))
                        val file = File(jobDir, "photo_${idx + 1}.jpg")
                        if (downloadBinary(mediaClient, item.url, file, maxBytes = 25L * 1024 * 1024)) {
                            downloadedMediaFiles += file
                        }
                    }
                    TweetMediaType.VIDEO -> {
                        allMediaAreImages = false
                        onProgress(ExtractionProgress("Загрузка видео X$labelIndex..."))
                        val file = File(jobDir, "video_${idx + 1}.mp4")
                        val maxBytes = maxSizeMb.toLong() * 1024L * 1024L
                        val directOk = downloadBinary(mediaClient, item.url, file, maxBytes) { readBytes, totalBytes ->
                            reportBinaryProgress("Загрузка видео X$labelIndex", readBytes, totalBytes, onProgress)
                        }
                        if (directOk) {
                            downloadedMediaFiles += file
                        } else if (!cancelled.get()) {
                            file.delete()
                            onProgress(ExtractionProgress("Резервная загрузка видео X$labelIndex..."))
                            val ytdlpFile = downloadViaYtdlp(fallbackTweetUrl, jobDir, maxSizeMb, onProgress)
                            if (ytdlpFile != null) {
                                downloadedMediaFiles += ytdlpFile
                            }
                        }
                    }
                    TweetMediaType.GIF -> {
                        allMediaAreImages = false
                        onProgress(ExtractionProgress("Загрузка GIF$labelIndex..."))
                        val rawMp4 = File(jobDir, "gif_src_${idx + 1}.mp4")
                        val maxBytes = maxSizeMb.toLong() * 1024L * 1024L
                        val directOk = downloadBinary(mediaClient, item.url, rawMp4, maxBytes) { readBytes, totalBytes ->
                            reportBinaryProgress("Загрузка GIF$labelIndex", readBytes, totalBytes, onProgress)
                        }
                        val sourceMp4 = if (directOk) {
                            rawMp4
                        } else if (!cancelled.get()) {
                            rawMp4.delete()
                            onProgress(ExtractionProgress("Резервная загрузка GIF$labelIndex..."))
                            downloadViaYtdlp(fallbackTweetUrl, jobDir, maxSizeMb, onProgress)
                        } else {
                            null
                        }

                        if (sourceMp4 != null && !cancelled.get()) {
                            if (app.prefs.convertTwitterGif) {
                                onProgress(ExtractionProgress("Подготовка GIF для Telegram$labelIndex..."))
                                val gifOut = File(jobDir, "anim_${idx + 1}.gif")
                                val converted = convertMp4ToGif(sourceMp4, gifOut)
                                if (converted) {
                                    sourceMp4.delete()
                                    downloadedMediaFiles += gifOut
                                } else {
                                    gifOut.delete()
                                    downloadedMediaFiles += sourceMp4
                                }
                            } else {
                                downloadedMediaFiles += sourceMp4
                            }
                        }
                    }
                }
            }
        }

        if (cancelled.get()) return@withContext ExtractionResult.Cancelled

        var cardFile: File? = null
        var captionText: String? = null
        var clipboardFallback: String? = null
        val fullPlainText = buildFullClipboardText(mainTweet, parentTweet).trim()

        when (plan.textMode) {
            TwitterTextMode.CARD -> {
                val hasTextContent = mainTweet.text.isNotBlank() ||
                    mainTweet.quote != null ||
                    parentTweet != null ||
                    !mainTweet.replyingToHandle.isNullOrBlank() ||
                    downloadedMediaFiles.isEmpty()

                if (hasTextContent) {
                    onProgress(ExtractionProgress("Отрисовка карточки поста..."))
                    // Не дублируем статичный кадр внутри блока цитаты, если её реальные медиа уже приложены
                    val hasQuoteMediaSelected = selectedMedia.any { it.source == TweetMediaSource.QUOTE }
                    val rendered = renderCardSafely(
                        client = client,
                        mainTweet = mainTweet,
                        parentTweet = parentTweet,
                        selectedMedia = selectedMedia,
                        includeQuoteThumbnail = !hasQuoteMediaSelected,
                        jobDir = jobDir
                    )
                    cardFile = rendered.file
                    if (rendered.wasTruncated) {
                        clipboardFallback = fullPlainText
                    }
                }
            }
            TwitterTextMode.CAPTION -> {
                if (fullPlainText.isNotEmpty()) {
                    if (downloadedMediaFiles.isEmpty()) {
                        return@withContext ExtractionResult.Success(
                            payload = SharePayload.TextOnly(text = fullPlainText),
                            summaryText = "Текст поста X готов"
                        )
                    }
                    if (fullPlainText.length > MAX_TELEGRAM_CAPTION_LEN) {
                        captionText = fullPlainText.take(MAX_TELEGRAM_CAPTION_LEN - 1) + "…"
                        clipboardFallback = fullPlainText
                    } else {
                        captionText = fullPlainText
                    }
                }
            }
            TwitterTextMode.NONE -> {
                // Отправляем исключительно выбранные медиафайлы без текстовой карточки и подписи
            }
        }

        if (cancelled.get()) return@withContext ExtractionResult.Cancelled

        val allFiles = buildList {
            if (cardFile != null) add(cardFile)
            addAll(downloadedMediaFiles)
        }

        if (allFiles.isEmpty()) {
            return@withContext ExtractionResult.Failure(
                "Не удалось загрузить выбранные файлы поста X. Возможно, пост удалён, закрыт или имеет ограничение 18+."
            )
        }

        val payload = if (allFiles.size == 1) {
            val single = allFiles.first()
            SharePayload.SingleFile(
                file = single,
                mimeType = mimeTypeForFile(single),
                captionText = captionText,
                clipboardFallbackText = clipboardFallback
            )
        } else {
            val groupMime = if (allMediaAreImages) "image/*" else "*/*"
            SharePayload.MultipleFiles(
                files = allFiles,
                mimeType = groupMime,
                captionText = captionText,
                clipboardFallbackText = clipboardFallback
            )
        }

        ExtractionResult.Success(
            payload = payload,
            summaryText = buildSummaryLabel(cardFile != null, downloadedMediaFiles)
        )
    }

    override fun cancelActive() {
        cancelled.set(true)
        activeCalls.forEach { call -> runCatching { call.cancel() } }
        activeCalls.clear()
        activeProcess.getAndSet(null)?.destroyForcibly()
        val pid = activeYtdlpId.getAndSet(null)
        if (pid != null) {
            runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
        }
    }

    /**
     * Объединяет медиа основного поста, цитаты и родительского ответа в единый список без дубликатов URL.
     */
    private fun collectAllMedia(mainTweet: TweetMeta, parentTweet: TweetMeta?): List<TweetMediaItem> {
        val seenUrls = LinkedHashSet<String>()
        val collected = mutableListOf<TweetMediaItem>()
        var seq = 0

        fun appendFrom(meta: TweetMeta?, source: TweetMediaSource) {
            if (meta == null) return
            for (item in meta.media) {
                if (!seenUrls.add(item.url)) continue
                seq++
                collected += item.copy(
                    id = "${source.name.lowercase(Locale.US)}_$seq",
                    source = source,
                    ownerTweetId = meta.id.takeIf { it.isNotBlank() }
                )
                if (collected.size >= MAX_TOTAL_MEDIA_ITEMS) return
            }
        }

        appendFrom(mainTweet, TweetMediaSource.MAIN)
        appendFrom(mainTweet.quote, TweetMediaSource.QUOTE)
        appendFrom(parentTweet, TweetMediaSource.PARENT)
        return collected
    }

    private fun reportBinaryProgress(
        prefix: String,
        readBytes: Long,
        totalBytes: Long,
        onProgress: (ExtractionProgress) -> Unit
    ) {
        if (totalBytes > 0L) {
            val pct = ((readBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
            onProgress(ExtractionProgress("$prefix: $pct%", pct))
        } else {
            val mb = String.format(Locale.US, "%.1f", readBytes / (1024.0 * 1024.0))
            onProgress(ExtractionProgress("$prefix: $mb МБ", null))
        }
    }

    private fun fetchTweetMetadata(client: OkHttpClient, tweetId: String): TweetMeta? {
        val fromFx = fetchFromFxTwitter(client, tweetId)
        if (fromFx != null) return fromFx
        if (cancelled.get()) return null
        return fetchFromVxTwitter(client, tweetId)
    }

    private fun fetchFromFxTwitter(client: OkHttpClient, tweetId: String): TweetMeta? {
        val body = if (app.prefs.translateTwitterToRu) {
            executeGetText(client, "https://api.fxtwitter.com/status/$tweetId/ru")
                ?: executeGetText(client, "https://api.fxtwitter.com/status/$tweetId")
        } else {
            executeGetText(client, "https://api.fxtwitter.com/status/$tweetId")
        } ?: return null

        return runCatching {
            val root = JSONObject(body)
            val tweetObj = root.optJSONObject("tweet") ?: return null
            parseFxTweetObject(tweetObj)
        }.getOrNull()
    }

    private fun parseFxTweetObject(obj: JSONObject): TweetMeta {
        val author = obj.optJSONObject("author")
        val authorName = author?.optCleanString("name") ?: "X User"
        val authorHandle = author?.optCleanString("screen_name") ?: "x"
        val avatarUrl = author?.optCleanString("avatar_url")
        val tweetId = obj.optCleanString("id").orEmpty()

        val rawText = obj.optCleanString("text").orEmpty()
        val mediaItems = parseFxMedia(obj.optJSONObject("media"), tweetId)
        val quoteMeta = obj.optJSONObject("quote")?.let { parseFxTweetObject(it) }
        val hasAttachments = mediaItems.isNotEmpty() || quoteMeta != null

        val translationObj = obj.optJSONObject("translation")
        val translatedTargetLang = translationObj?.optCleanString("target_lang")?.lowercase(Locale.US)
        val preTranslated = if (translatedTargetLang == null || translatedTargetLang.startsWith("ru")) {
            translationObj?.optCleanString("text")
                ?.let { cleanTweetText(it, hasMediaOrQuote = hasAttachments) }
                ?.takeIf { it.isNotBlank() }
        } else {
            null
        }

        return TweetMeta(
            id = tweetId,
            authorName = authorName,
            authorHandle = authorHandle,
            avatarUrl = avatarUrl,
            text = cleanTweetText(rawText, hasMediaOrQuote = hasAttachments),
            lang = obj.optCleanString("lang")?.lowercase(Locale.US),
            preTranslatedText = preTranslated,
            dateLabel = formatTwitterDate(obj.optCleanString("created_at")),
            replyingToHandle = obj.optCleanString("replying_to"),
            replyingToStatusId = obj.optCleanString("replying_to_status"),
            quote = quoteMeta,
            media = mediaItems
        )
    }

    private fun parseFxMedia(mediaObj: JSONObject?, ownerTweetId: String): List<TweetMediaItem> {
        if (mediaObj == null) return emptyList()
        val result = mutableListOf<TweetMediaItem>()
        val targetHeight = app.prefs.videoQuality.maxHeight

        val allArr = mediaObj.optJSONArray("all")
        if (allArr != null && allArr.length() > 0) {
            for (i in 0 until allArr.length()) {
                val item = allArr.optJSONObject(i) ?: continue
                parseFxMediaItem(item, targetHeight, ownerTweetId)?.let { result += it }
            }
            return result.take(MAX_PER_TWEET_MEDIA)
        }

        mediaObj.optJSONArray("photos")?.let { photos ->
            for (i in 0 until photos.length()) {
                val item = photos.optJSONObject(i) ?: continue
                val url = item.optCleanString("url") ?: continue
                result += TweetMediaItem("", TweetMediaType.PHOTO, url, url, TweetMediaSource.MAIN, ownerTweetId)
            }
        }
        mediaObj.optJSONArray("videos")?.let { videos ->
            for (i in 0 until videos.length()) {
                val item = videos.optJSONObject(i) ?: continue
                parseFxMediaItem(item, targetHeight, ownerTweetId)?.let { result += it }
            }
        }
        return result.take(MAX_PER_TWEET_MEDIA)
    }

    private fun parseFxMediaItem(item: JSONObject, targetHeight: Int, ownerTweetId: String): TweetMediaItem? {
        val rawType = item.optCleanString("type")?.lowercase() ?: return null
        val thumb = item.optCleanString("thumbnail_url")
        return when (rawType) {
            "photo", "image" -> {
                val url = item.optCleanString("url") ?: return null
                TweetMediaItem("", TweetMediaType.PHOTO, url, thumb ?: url, TweetMediaSource.MAIN, ownerTweetId)
            }
            "gif", "animated_gif" -> {
                val url = pickBestMp4Variant(item.optJSONArray("variants"), targetHeight)
                    ?: item.optCleanString("url")
                    ?: return null
                TweetMediaItem("", TweetMediaType.GIF, url, thumb, TweetMediaSource.MAIN, ownerTweetId)
            }
            "video" -> {
                val url = pickBestMp4Variant(item.optJSONArray("variants"), targetHeight)
                    ?: item.optCleanString("url")
                    ?: return null
                TweetMediaItem("", TweetMediaType.VIDEO, url, thumb, TweetMediaSource.MAIN, ownerTweetId)
            }
            else -> null
        }
    }

    private fun pickBestMp4Variant(variants: JSONArray?, targetHeight: Int): String? {
        if (variants == null || variants.length() == 0) return null
        val mp4Candidates = mutableListOf<Pair<Int, String>>()

        for (i in 0 until variants.length()) {
            val v = variants.optJSONObject(i) ?: continue
            val contentType = v.optCleanString("content_type").orEmpty().lowercase()
            val url = v.optCleanString("url") ?: continue
            if ("mp4" in contentType || url.contains(".mp4", ignoreCase = true)) {
                val bitrate = v.optInt("bitrate", 0)
                mp4Candidates += bitrate to url
            }
        }
        if (mp4Candidates.isEmpty()) return null

        val sorted = mp4Candidates.sortedBy { it.first }
        return if (targetHeight <= 720 && sorted.size >= 3) {
            sorted[sorted.size - 2].second
        } else {
            sorted.last().second
        }
    }

    private fun fetchFromVxTwitter(client: OkHttpClient, tweetId: String): TweetMeta? {
        val body = executeGetText(client, "https://api.vxtwitter.com/Twitter/status/$tweetId") ?: return null
        return runCatching {
            val obj = JSONObject(body)
            if (obj.optCleanString("tweetID") == null && obj.optCleanString("text") == null) {
                return null
            }
            parseVxTweetObject(obj)
        }.getOrNull()
    }

    private fun parseVxTweetObject(obj: JSONObject): TweetMeta {
        val tweetId = obj.optCleanString("tweetID").orEmpty()
        val mediaItems = mutableListOf<TweetMediaItem>()
        obj.optJSONArray("media_extended")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val url = item.optCleanString("url") ?: continue
                val thumb = item.optCleanString("thumbnail_url")
                val type = when (item.optCleanString("type")?.lowercase()) {
                    "image", "photo" -> TweetMediaType.PHOTO
                    "gif", "animated_gif" -> TweetMediaType.GIF
                    "video" -> TweetMediaType.VIDEO
                    else -> continue
                }
                mediaItems += TweetMediaItem(
                    id = "",
                    type = type,
                    url = url,
                    thumbnailUrl = thumb ?: if (type == TweetMediaType.PHOTO) url else null,
                    source = TweetMediaSource.MAIN,
                    ownerTweetId = tweetId
                )
            }
        }

        val quoteObj = obj.optJSONObject("qrt")
        val quoteMeta = quoteObj?.let { parseVxTweetObject(it) }
        val rawText = obj.optCleanString("text").orEmpty()

        return TweetMeta(
            id = tweetId,
            authorName = obj.optCleanString("user_name") ?: "X User",
            authorHandle = obj.optCleanString("user_screen_name") ?: "x",
            avatarUrl = obj.optCleanString("user_profile_image_url"),
            text = cleanTweetText(rawText, hasMediaOrQuote = mediaItems.isNotEmpty() || quoteMeta != null),
            lang = obj.optCleanString("lang")?.lowercase(Locale.US),
            preTranslatedText = null,
            dateLabel = formatTwitterDate(obj.optCleanString("date")),
            replyingToHandle = obj.optCleanString("replyingTo"),
            replyingToStatusId = obj.optCleanString("replyingToID"),
            quote = quoteMeta,
            media = mediaItems.take(MAX_PER_TWEET_MEDIA)
        )
    }

    private fun needsTranslationPass(meta: TweetMeta): Boolean {
        val hasDistinctPreTranslation = !meta.preTranslatedText.isNullOrBlank() &&
            !meta.preTranslatedText.equals(meta.text, ignoreCase = true)
        val mainNeeds = !hasDistinctPreTranslation && needsRussianTranslation(meta.text, meta.lang)
        val quoteNeeds = meta.quote != null && needsTranslationPass(meta.quote)
        return mainNeeds || quoteNeeds
    }

    private fun applyRussianTranslation(client: OkHttpClient, meta: TweetMeta): TweetMeta {
        if (cancelled.get()) return meta

        val hasDistinctPreTranslation = !meta.preTranslatedText.isNullOrBlank() &&
            !meta.preTranslatedText.equals(meta.text, ignoreCase = true)

        val resolvedText = when {
            hasDistinctPreTranslation -> meta.preTranslatedText!!
            needsRussianTranslation(meta.text, meta.lang) ->
                translateViaGoogleGtx(client, meta.text) ?: meta.text
            else -> meta.text
        }

        val resolvedQuote = meta.quote?.let { applyRussianTranslation(client, it) }
        return meta.copy(text = resolvedText, quote = resolvedQuote)
    }

    /**
     * Определяет необходимость перевода на русский: учитывает специфические нерусские
     * кириллические буквы (украинский, белорусский и др.), код языка X и долю кириллицы.
     */
    private fun needsRussianTranslation(text: String, lang: String?): Boolean {
        if (text.isBlank()) return false

        val stripped = text
            .replace(URL_REGEX, " ")
            .replace(MENTION_REGEX, " ")

        if (stripped.any { it.lowercaseChar() in NON_RUSSIAN_CYRILLIC_CHARS }) {
            return true
        }

        val cleanLang = lang?.lowercase(Locale.US)?.substringBefore('-')
        if (!cleanLang.isNullOrBlank() && cleanLang !in UNKNOWN_LANG_CODES) {
            return cleanLang != "ru"
        }

        var totalLetters = 0
        var cyrillicLetters = 0
        for (ch in stripped) {
            if (Character.isLetter(ch)) {
                totalLetters++
                if (ch in '\u0400'..'\u04FF') {
                    cyrillicLetters++
                }
            }
        }
        if (totalLetters < 2) return false
        return (cyrillicLetters.toDouble() / totalLetters) < 0.35
    }

    private fun translateViaGoogleGtx(client: OkHttpClient, text: String): String? {
        if (cancelled.get() || text.isBlank()) return null

        val url = HttpUrl.Builder()
            .scheme("https")
            .host("translate.googleapis.com")
            .addPathSegments("translate_a/single")
            .addQueryParameter("client", "gtx")
            .addQueryParameter("sl", "auto")
            .addQueryParameter("tl", "ru")
            .addQueryParameter("dt", "t")
            .addQueryParameter("q", text.take(2500))
            .build()

        val translateClient = client.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", HTTP_USER_AGENT)
            .build()

        val call = translateClient.newCall(request)
        activeCalls.add(call)
        return try {
            call.execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string() ?: return null
                val root = JSONArray(body)
                val sentences = root.optJSONArray(0) ?: return null
                val sb = StringBuilder()
                for (i in 0 until sentences.length()) {
                    val seg = sentences.optJSONArray(i) ?: continue
                    val part = seg.optString(0)
                    if (part.isNotEmpty() && part != "null") {
                        sb.append(part)
                    }
                }
                sb.toString().trim().takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        } finally {
            activeCalls.remove(call)
        }
    }

    private suspend fun renderCardSafely(
        client: OkHttpClient,
        mainTweet: TweetMeta,
        parentTweet: TweetMeta?,
        selectedMedia: List<TweetMediaItem>,
        includeQuoteThumbnail: Boolean,
        jobDir: File
    ): CardRenderResult = coroutineScope {
        val allocatedBitmaps = Collections.synchronizedList(mutableListOf<Bitmap>())

        fun loadTracked(url: String?, maxDim: Int): Bitmap? {
            if (url.isNullOrBlank() || cancelled.get()) return null
            val bmp = downloadBitmap(client, url, maxDim) ?: return null
            allocatedBitmaps.add(bmp)
            return bmp
        }

        try {
            val mainAvatarDeferred = async(Dispatchers.IO) { loadTracked(mainTweet.avatarUrl, 256) }
            val parentAvatarDeferred = async(Dispatchers.IO) { loadTracked(parentTweet?.avatarUrl, 200) }
            val quoteAvatarDeferred = async(Dispatchers.IO) { loadTracked(mainTweet.quote?.avatarUrl, 160) }

            val quoteFirstMedia = if (includeQuoteThumbnail) mainTweet.quote?.media?.firstOrNull() else null
            val quoteThumbUrl = if (quoteFirstMedia != null &&
                (quoteFirstMedia.type == TweetMediaType.PHOTO || quoteFirstMedia.thumbnailUrl != null)
            ) {
                quoteFirstMedia.thumbnailUrl ?: quoteFirstMedia.url
            } else {
                null
            }
            val quoteThumbDeferred = async(Dispatchers.IO) { loadTracked(quoteThumbUrl, 1000) }

            val mainAvatar = mainAvatarDeferred.await()
            val parentAvatar = parentAvatarDeferred.await()
            val quoteAvatar = quoteAvatarDeferred.await()
            val quoteThumb = quoteThumbDeferred.await()

            val parentModel = parentTweet?.let { p ->
                TweetRenderModel(
                    authorName = p.authorName,
                    authorHandle = p.authorHandle,
                    text = p.text,
                    dateLabel = p.dateLabel,
                    avatarBitmap = parentAvatar
                )
            }
            val quoteModel = mainTweet.quote?.let { q ->
                TweetRenderModel(
                    authorName = q.authorName,
                    authorHandle = q.authorHandle,
                    text = q.text,
                    dateLabel = q.dateLabel,
                    avatarBitmap = quoteAvatar
                )
            }

            val mediaBadge = when {
                selectedMedia.isEmpty() -> null
                selectedMedia.size == 1 -> when (selectedMedia.first().type) {
                    TweetMediaType.VIDEO -> "прикреплено видео"
                    TweetMediaType.GIF -> "прикреплена GIF"
                    TweetMediaType.PHOTO -> "прикреплено фото"
                }
                selectedMedia.all { it.type == TweetMediaType.PHOTO } -> "прикреплено фото: ${selectedMedia.size}"
                selectedMedia.all { it.type == TweetMediaType.VIDEO } -> "прикреплено видео: ${selectedMedia.size}"
                else -> "прикреплено медиа: ${selectedMedia.size}"
            }

            val renderModel = TweetRenderModel(
                authorName = mainTweet.authorName,
                authorHandle = mainTweet.authorHandle,
                text = mainTweet.text,
                dateLabel = mainTweet.dateLabel,
                avatarBitmap = mainAvatar,
                replyingToHandle = mainTweet.replyingToHandle,
                parentTweet = parentModel,
                quoteTweet = quoteModel,
                quoteThumbnail = quoteThumb,
                mediaBadgeLabel = mediaBadge
            )

            TweetCardRenderer.renderToFile(renderModel, File(jobDir, "tweet_card.png"))
        } finally {
            synchronized(allocatedBitmaps) {
                allocatedBitmaps.forEach { bmp ->
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
        }
    }

    private fun executeGetText(client: OkHttpClient, url: String): String? {
        if (cancelled.get()) return null
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", HTTP_USER_AGENT)
            .header("Accept", "application/json")
            .build()

        val call = client.newCall(request)
        activeCalls.add(call)
        return try {
            call.execute().use { response ->
                if (!response.isSuccessful) return null
                response.body?.string()
            }
        } catch (_: IOException) {
            null
        } finally {
            activeCalls.remove(call)
        }
    }

    private fun downloadBinary(
        client: OkHttpClient,
        url: String,
        targetFile: File,
        maxBytes: Long,
        onProgressBytes: ((Long, Long) -> Unit)? = null
    ): Boolean {
        if (cancelled.get()) return false
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", HTTP_USER_AGENT)
            .build()

        val call = client.newCall(request)
        activeCalls.add(call)
        return try {
            call.execute().use { response ->
                if (!response.isSuccessful) return false
                val body = response.body ?: return false
                val contentLength = body.contentLength()
                if (contentLength > maxBytes) return false

                var totalRead = 0L
                var lastPct = -1
                var lastReportedBytes = 0L
                val buffer = ByteArray(16 * 1024)

                body.byteStream().use { input ->
                    FileOutputStream(targetFile).use { output ->
                        while (true) {
                            if (cancelled.get()) return false
                            val read = input.read(buffer)
                            if (read == -1) break
                            totalRead += read
                            if (totalRead > maxBytes) return false
                            output.write(buffer, 0, read)

                            if (onProgressBytes != null) {
                                if (contentLength > 0L) {
                                    val pct = ((totalRead * 100L) / contentLength).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        onProgressBytes(totalRead, contentLength)
                                    }
                                } else if (totalRead - lastReportedBytes >= 256L * 1024L) {
                                    lastReportedBytes = totalRead
                                    onProgressBytes(totalRead, -1L)
                                }
                            }
                        }
                    }
                }
                totalRead > 0L
            }
        } catch (_: Exception) {
            targetFile.delete()
            false
        } finally {
            activeCalls.remove(call)
        }
    }

    private fun downloadBitmap(client: OkHttpClient, url: String, maxDim: Int): Bitmap? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", HTTP_USER_AGENT)
            .build()
        val call = client.newCall(request)
        activeCalls.add(call)
        return try {
            call.execute().use { response ->
                if (!response.isSuccessful) return null
                val bytes = response.body?.bytes() ?: return null
                if (bytes.isEmpty() || bytes.size > 8 * 1024 * 1024) return null

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

                var sampleSize = 1
                while (bounds.outWidth / sampleSize > maxDim * 2 || bounds.outHeight / sampleSize > maxDim * 2) {
                    sampleSize *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
            }
        } catch (_: Exception) {
            null
        } finally {
            activeCalls.remove(call)
        }
    }

    private suspend fun fallbackToYtdlpOnly(
        link: ParsedLink.Twitter,
        jobDir: File,
        maxSizeMb: Int,
        onProgress: (ExtractionProgress) -> Unit
    ): ExtractionResult {
        val videoFile = downloadViaYtdlp(link.canonicalUrl, jobDir, maxSizeMb, onProgress)
        if (cancelled.get()) return ExtractionResult.Cancelled
        if (videoFile != null) {
            return ExtractionResult.Success(
                payload = SharePayload.SingleFile(file = videoFile, mimeType = mimeTypeForFile(videoFile)),
                summaryText = "Медиа X готово"
            )
        }
        return ExtractionResult.Failure(
            "Не удалось получить пост X. Проверьте VPN/прокси или убедитесь, что аккаунт не закрыт и пост не имеет пометки 18+."
        )
    }

    private suspend fun downloadViaYtdlp(
        canonicalUrl: String,
        jobDir: File,
        maxSizeMb: Int,
        onProgress: (ExtractionProgress) -> Unit
    ): File? {
        if (app.ensureEnginesInitialized().isFailure) return null
        if (cancelled.get()) return null

        val pid = "x_${UUID.randomUUID()}"
        activeYtdlpId.set(pid)

        val outPrefix = "x_media_${System.currentTimeMillis()}"
        val request = YoutubeDLRequest(canonicalUrl).apply {
            addOption("--no-playlist")
            addOption("--socket-timeout", "15")
            addOption("--retries", "2")
            addOption("--max-filesize", "${maxSizeMb}M")
            addOption("-f", "bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4]/best")
            addOption("--merge-output-format", "mp4")
            addOption("-o", File(jobDir, "$outPrefix.%(ext)s").absolutePath)
            PrefsStore.parseProxy(app.prefs.proxyUrl)?.let { parsed ->
                addOption("--proxy", parsed.normalizedUrl)
            }
        }

        return try {
            YoutubeDL.getInstance().execute(request, pid) { progress, _, _ ->
                if (!cancelled.get()) {
                    val pct = progress.toInt()
                    if (pct in 0..100) {
                        onProgress(ExtractionProgress("Загрузка медиа X: $pct%", pct))
                    }
                }
            }
            if (cancelled.get()) return null
            jobDir.listFiles()?.firstOrNull { file ->
                file.isFile && file.name.startsWith(outPrefix) && file.length() > 0L &&
                    !file.name.endsWith(".part") && !file.name.endsWith(".ytdl")
            }
        } catch (ce: CancellationException) {
            cancelActive()
            throw ce
        } catch (_: Exception) {
            null
        } finally {
            activeYtdlpId.compareAndSet(pid, null)
        }
    }

    private suspend fun convertMp4ToGif(inputMp4: File, outputGif: File): Boolean {
        if (app.ensureEnginesInitialized().isFailure) return false
        val binary = locateFfmpegBinary(app.applicationContext) ?: return false
        if (cancelled.get()) return false

        val filterGraph = "fps=15,scale='min(480,iw)':-1:flags=lanczos," +
            "split[s0][s1];[s0]palettegen=max_colors=128:stats_mode=diff[p];" +
            "[s1][p]paletteuse=dither=bayer:bayer_scale=3"

        val pb = ProcessBuilder(
            binary.executable.absolutePath,
            "-y",
            "-i", inputMp4.absolutePath,
            "-vf", filterGraph,
            "-loop", "0",
            outputGif.absolutePath
        ).apply {
            redirectErrorStream(true)
            if (binary.ldLibraryPath.isNotBlank()) {
                environment()["LD_LIBRARY_PATH"] = binary.ldLibraryPath
            }
        }

        return try {
            val process = pb.start()
            activeProcess.set(process)

            val drainThread = Thread {
                runCatching { process.inputStream.bufferedReader().use { it.readText() } }
            }.apply { start() }

            val finished = process.waitFor(25, TimeUnit.SECONDS)
            if (!finished || cancelled.get()) {
                process.destroyForcibly()
                drainThread.join(500)
                return false
            }
            drainThread.join(1000)

            process.exitValue() == 0 &&
                outputGif.exists() &&
                outputGif.length() in 1L..MAX_GIF_BYTES
        } catch (_: Exception) {
            false
        } finally {
            activeProcess.set(null)
        }
    }

    private fun locateFfmpegBinary(context: Context): FfmpegBinary? {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir.orEmpty()
        val unpackedRoot = File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg")

        if (unpackedRoot.exists()) {
            val candidate = unpackedRoot.walkTopDown()
                .firstOrNull { it.isFile && it.name == "ffmpeg" && isElfExecutable(it) }
            if (candidate != null) {
                if (!candidate.canExecute()) {
                    runCatching { candidate.setExecutable(true) }
                }
                val libDirs = buildList {
                    candidate.parentFile?.parentFile?.let { File(it, "lib") }
                        ?.takeIf { it.exists() }
                        ?.let { add(it.absolutePath) }
                    if (nativeLibDir.isNotBlank()) add(nativeLibDir)
                }
                return FfmpegBinary(candidate, libDirs.joinToString(File.pathSeparator))
            }
        }

        if (nativeLibDir.isNotBlank()) {
            val directSo = File(nativeLibDir, "libffmpeg.so")
            if (directSo.exists() && isElfExecutable(directSo)) {
                return FfmpegBinary(directSo, nativeLibDir)
            }
        }
        return null
    }

    private fun isElfExecutable(file: File): Boolean {
        return runCatching {
            file.inputStream().use { stream ->
                val header = ByteArray(4)
                stream.read(header) == 4 &&
                    header[0] == 0x7F.toByte() &&
                    header[1] == 'E'.code.toByte() &&
                    header[2] == 'L'.code.toByte() &&
                    header[3] == 'F'.code.toByte()
            }
        }.getOrDefault(false)
    }

    private fun cleanTweetText(raw: String, hasMediaOrQuote: Boolean): String {
        var text = raw
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .trim()

        if (hasMediaOrQuote) {
            text = TRAILING_TCO_REGEX.replace(text, "").trim()
        }
        return text
    }

    private fun formatTwitterDate(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val patterns = listOf(
            "EEE MMM dd HH:mm:ss Z yyyy",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        val outFormat = SimpleDateFormat("dd.MM.yyyy · HH:mm", Locale.getDefault())
        for (pattern in patterns) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).parse(raw)
            }.getOrNull()
            if (parsed != null) return outFormat.format(parsed)
        }
        return raw.take(32)
    }

    private fun buildFullClipboardText(main: TweetMeta, parent: TweetMeta?): String = buildString {
        if (parent != null) {
            appendLine("${parent.authorName} (@${parent.authorHandle}):")
            if (parent.text.isNotBlank()) appendLine(parent.text)
            appendLine("———")
        }
        appendLine("${main.authorName} (@${main.authorHandle}):")
        if (main.text.isNotBlank()) append(main.text)
        if (main.quote != null) {
            if (isNotEmpty()) appendLine().appendLine()
            appendLine("Цитата ${main.quote.authorName} (@${main.quote.authorHandle}):")
            append(main.quote.text)
        }
    }

    private fun buildSummaryLabel(hasCard: Boolean, mediaFiles: List<File>): String {
        return when {
            hasCard && mediaFiles.isEmpty() -> "Карточка поста X готова"
            hasCard && mediaFiles.any { it.extension.equals("gif", true) } -> "Карточка и GIF готовы"
            hasCard && mediaFiles.any { it.extension.equals("mp4", true) } -> "Карточка и видео готовы"
            hasCard -> "Карточка и фото готовы"
            mediaFiles.any { it.extension.equals("gif", true) } -> "GIF из X готова"
            mediaFiles.any { it.extension.equals("mp4", true) } -> "Видео из X готово"
            else -> "Медиа X готово"
        }
    }

    private fun mimeTypeForFile(file: File): String = when (file.extension.lowercase()) {
        "mp4" -> "video/mp4"
        "gif" -> "image/gif"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        else -> "*/*"
    }

    private fun JSONObject.optCleanString(key: String): String? {
        if (isNull(key)) return null
        return optString(key).takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
    }

    private data class FfmpegBinary(
        val executable: File,
        val ldLibraryPath: String
    )

    companion object {
        private const val HTTP_USER_AGENT = "Share2TG/1.1 (Android)"
        private const val MAX_PER_TWEET_MEDIA = 4
        private const val MAX_TOTAL_MEDIA_ITEMS = 10
        private const val MAX_GIF_BYTES = 25L * 1024L * 1024L
        private const val MAX_TELEGRAM_CAPTION_LEN = 1024

        private val TRAILING_TCO_REGEX = Regex("""(\s*https?://t\.co/[A-Za-z0-9]+)+$""")
        private val URL_REGEX = Regex("""https?://\S+""")
        private val MENTION_REGEX = Regex("""@\w+""")

        // Специфические нерусские кириллические буквы (укр., бел., серб., каз. и др.)
        private val NON_RUSSIAN_CYRILLIC_CHARS = setOf(
            'і', 'ї', 'є', 'ґ', 'ў', 'қ', 'ғ', 'ң', 'ұ', 'ү', 'һ', 'ә', 'ө', 'ћ', 'ђ', 'љ', 'њ', 'џ'
        )
        private val UNKNOWN_LANG_CODES = setOf("und", "zxx", "qme", "qht", "qam", "art")

        /**
         * Формирует план отправки по умолчанию из настроек PrefsStore.
         */
        fun buildDefaultPlan(inspected: InspectedTweet, prefs: PrefsStore): TwitterSharePlan {
            val selectedIds = inspected.allMedia
                .filter { it.source == TweetMediaSource.MAIN || prefs.includeQuoteMedia }
                .map { it.id }
                .toSet()

            // Если медиа нет, режим NONE заменяется на CARD, чтобы текстовый твит не завершался пустой ошибкой
            val textMode = if (prefs.twitterTextMode == TwitterTextMode.NONE && selectedIds.isEmpty()) {
                TwitterTextMode.CARD
            } else {
                prefs.twitterTextMode
            }
            return TwitterSharePlan(textMode = textMode, selectedMediaIds = selectedIds)
        }
    }
}
