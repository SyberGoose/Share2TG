package com.local.mediasharer

import android.content.Context
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI

/**
 * Допустимые пресеты максимального разрешения загружаемого видео.
 */
enum class VideoQuality(val maxHeight: Int, val label: String) {
    STANDARD_720(720, "Стандартное (720p — быстрее)"),
    HIGH_1080(1080, "Высокое (1080p)");

    companion object {
        fun fromName(name: String?): VideoQuality =
            entries.firstOrNull { it.name == name } ?: STANDARD_720
    }
}

/**
 * Пороги максимального размера загружаемого видеофайла (предохранитель от переполнения кэша и перегрева).
 */
enum class MaxFileSize(val mb: Int, val label: String) {
    MB_50(50, "50 МБ"),
    MB_150(150, "150 МБ"),
    MB_300(300, "300 МБ");

    companion object {
        fun fromMb(mb: Int): MaxFileSize =
            entries.firstOrNull { it.mb == mb } ?: MB_150
    }
}

/**
 * Способ передачи готового результата после обработки.
 */
enum class ShareTarget(val label: String) {
    TELEGRAM_DIRECT("Сразу открывать Telegram"),
    SYSTEM_CHOOSER("Спрашивать приложение");

    companion object {
        fun fromName(name: String?): ShareTarget =
            entries.firstOrNull { it.name == name } ?: TELEGRAM_DIRECT
    }
}

/**
 * Результат разбора пользовательской строки прокси для OkHttp и yt-dlp.
 */
data class ParsedProxy(
    val normalizedUrl: String,
    val javaProxy: Proxy
)

/**
 * Хранилище пользовательских настроек, пресетов X и метаданных обновлений на базе SharedPreferences.
 */
class PrefsStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var videoQuality: VideoQuality
        get() = VideoQuality.fromName(prefs.getString(KEY_VIDEO_QUALITY, null))
        set(value) = prefs.edit().putString(KEY_VIDEO_QUALITY, value.name).apply()

    var maxFileSize: MaxFileSize
        get() = MaxFileSize.fromMb(prefs.getInt(KEY_MAX_FILE_SIZE_MB, MaxFileSize.MB_150.mb))
        set(value) = prefs.edit().putInt(KEY_MAX_FILE_SIZE_MB, value.mb).apply()

    var shareTarget: ShareTarget
        get() = ShareTarget.fromName(prefs.getString(KEY_SHARE_TARGET, null))
        set(value) = prefs.edit().putString(KEY_SHARE_TARGET, value.name).apply()

    // Преобразование зацикленных MP4 из X (animated_gif) в настоящий GIF для автопроигрывания в Telegram
    var convertTwitterGif: Boolean
        get() = prefs.getBoolean(KEY_CONVERT_TWITTER_GIF, true)
        set(value) = prefs.edit().putBoolean(KEY_CONVERT_TWITTER_GIF, value).apply()

    // Автоматический перевод иностранного текста постов X (Twitter) на русский язык
    var translateTwitterToRu: Boolean
        get() = prefs.getBoolean(KEY_TRANSLATE_TWITTER_TO_RU, true)
        set(value) = prefs.edit().putBoolean(KEY_TRANSLATE_TWITTER_TO_RU, value).apply()

    // Пресет способа передачи текста поста X: PNG-карточка, текстовая подпись Telegram или без текста
    var twitterTextMode: TwitterTextMode
        get() = TwitterTextMode.fromName(prefs.getString(KEY_TWITTER_TEXT_MODE, null))
        set(value) = prefs.edit().putString(KEY_TWITTER_TEXT_MODE, value.name).apply()

    // Извлекать видео, GIF и фото из цитируемых твитов и родительских ответов
    var includeQuoteMedia: Boolean
        get() = prefs.getBoolean(KEY_INCLUDE_QUOTE_MEDIA, true)
        set(value) = prefs.edit().putBoolean(KEY_INCLUDE_QUOTE_MEDIA, value).apply()

    // По умолчанию выключен (отправка сразу по пресетам); при включении открывает конструктор перед загрузкой X
    var showTwitterComposer: Boolean
        get() = prefs.getBoolean(KEY_SHOW_TWITTER_COMPOSER, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_TWITTER_COMPOSER, value).apply()

    var autoUpdateEngine: Boolean
        get() = prefs.getBoolean(KEY_AUTO_UPDATE_ENGINE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_UPDATE_ENGINE, value).apply()

    var lastEngineUpdateMs: Long
        get() = prefs.getLong(KEY_LAST_ENGINE_UPDATE_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_ENGINE_UPDATE_MS, value).apply()

    // Пустая строка означает прямое подключение или работу через системный VPN телефона
    var proxyUrl: String
        get() = prefs.getString(KEY_PROXY_URL, "").orEmpty().trim()
        set(value) = prefs.edit().putString(KEY_PROXY_URL, value.trim()).apply()

    // Метаданные встроенной проверки обновлений приложения (GitHub Releases)
    var lastAppUpdateCheckMs: Long
        get() = prefs.getLong(KEY_LAST_APP_UPDATE_CHECK_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_APP_UPDATE_CHECK_MS, value).apply()

    // Код версии, для которой всплывающий диалог обновления уже был показан
    var notifiedVersionCode: Int
        get() = prefs.getInt(KEY_NOTIFIED_VERSION_CODE, 0)
        set(value) = prefs.edit().putInt(KEY_NOTIFIED_VERSION_CODE, value).apply()

    fun isScheduledEngineUpdateDue(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!autoUpdateEngine) return false
        return nowMs - lastEngineUpdateMs >= ENGINE_UPDATE_INTERVAL_MS
    }

    fun isScheduledAppUpdateCheckDue(nowMs: Long = System.currentTimeMillis()): Boolean {
        return nowMs - lastAppUpdateCheckMs >= APP_UPDATE_CHECK_INTERVAL_MS
    }

    fun getCachedReleaseNotes(versionCode: Int): String? {
        if (prefs.getInt(KEY_CACHED_RELEASE_VERSION_CODE, 0) != versionCode) return null
        return prefs.getString(KEY_CACHED_RELEASE_NOTES, null)?.takeIf { it.isNotBlank() }
    }

    fun saveCachedReleaseNotes(versionCode: Int, notes: String) {
        prefs.edit()
            .putInt(KEY_CACHED_RELEASE_VERSION_CODE, versionCode)
            .putString(KEY_CACHED_RELEASE_NOTES, notes.trim())
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "share2tg_prefs"
        private const val KEY_VIDEO_QUALITY = "video_quality"
        private const val KEY_MAX_FILE_SIZE_MB = "max_file_size_mb"
        private const val KEY_SHARE_TARGET = "share_target"
        private const val KEY_CONVERT_TWITTER_GIF = "convert_twitter_gif"
        private const val KEY_TRANSLATE_TWITTER_TO_RU = "translate_twitter_to_ru"
        private const val KEY_TWITTER_TEXT_MODE = "twitter_text_mode"
        private const val KEY_INCLUDE_QUOTE_MEDIA = "include_quote_media"
        private const val KEY_SHOW_TWITTER_COMPOSER = "show_twitter_composer"
        private const val KEY_AUTO_UPDATE_ENGINE = "auto_update_engine"
        private const val KEY_LAST_ENGINE_UPDATE_MS = "last_engine_update_ms"
        private const val KEY_PROXY_URL = "proxy_url"
        private const val KEY_LAST_APP_UPDATE_CHECK_MS = "last_app_update_check_ms"
        private const val KEY_NOTIFIED_VERSION_CODE = "notified_version_code"
        private const val KEY_CACHED_RELEASE_VERSION_CODE = "cached_release_version_code"
        private const val KEY_CACHED_RELEASE_NOTES = "cached_release_notes"
        private const val ENGINE_UPDATE_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000
        private const val APP_UPDATE_CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000

        fun parseProxy(raw: String): ParsedProxy? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null

            return try {
                val uri = URI(trimmed)
                val scheme = uri.scheme?.lowercase() ?: return null
                val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
                val port = uri.port
                if (port !in 1..65535) return null

                val proxyType = when (scheme) {
                    "http", "https" -> Proxy.Type.HTTP
                    "socks", "socks5", "socks5h" -> Proxy.Type.SOCKS
                    else -> return null
                }

                // createUnresolved исключает блокирующий DNS-запрос в главном потоке при создании клиента
                val address = InetSocketAddress.createUnresolved(host, port)
                ParsedProxy(
                    normalizedUrl = "$scheme://$host:$port",
                    javaProxy = Proxy(proxyType, address)
                )
            } catch (_: Exception) {
                null
            }
        }

        fun isProxyInputValid(raw: String): Boolean {
            val trimmed = raw.trim()
            return trimmed.isEmpty() || parseProxy(trimmed) != null
        }
    }
}
