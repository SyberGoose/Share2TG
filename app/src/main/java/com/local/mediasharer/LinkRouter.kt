package com.local.mediasharer

import android.net.Uri

/**
 * Типизированный результат разбора входящей ссылки.
 */
sealed class ParsedLink {
    data class YouTube(
        val canonicalUrl: String,
        val videoId: String,
        val isShorts: Boolean
    ) : ParsedLink()

    data class Twitter(
        val canonicalUrl: String,
        val tweetId: String,
        val username: String?
    ) : ParsedLink()

    data class Unsupported(val reason: String) : ParsedLink()
}

/**
 * Извлекает ссылку из переданного текста, очищает трекинг-параметры и определяет провайдера контента.
 */
object LinkRouter {

    private val URL_REGEX = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)
    private val YOUTUBE_ID_REGEX = Regex("""^[A-Za-z0-9_-]{11}$""")
    private val TWEET_ID_REGEX = Regex("""^\d{5,25}$""")

    private val YOUTUBE_HOSTS = setOf(
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
        "music.youtube.com",
        "youtu.be",
        "www.youtu.be"
    )

    private val TWITTER_HOSTS = setOf(
        "x.com",
        "www.x.com",
        "mobile.x.com",
        "twitter.com",
        "www.twitter.com",
        "mobile.twitter.com",
        "fxtwitter.com",
        "vxtwitter.com",
        "fixupx.com",
        "fixvx.com"
    )

    /**
     * Ищет первый HTTP/HTTPS URL в строке (YouTube и X часто передают заголовок рядом со ссылкой)
     * и возвращает классифицированный объект ParsedLink.
     */
    fun parse(rawInput: String?): ParsedLink {
        val text = rawInput?.trim().orEmpty()
        if (text.isEmpty()) {
            return ParsedLink.Unsupported("Ссылка не найдена. Скопируйте ссылку из YouTube или X.")
        }

        val rawUrl = extractFirstUrl(text)
            ?: return ParsedLink.Unsupported("В переданном тексте нет корректной ссылки.")

        val uri = try {
            Uri.parse(rawUrl)
        } catch (_: Exception) {
            return ParsedLink.Unsupported("Некорректный формат ссылки.")
        }

        val host = uri.host?.lowercase()
            ?: return ParsedLink.Unsupported("Не удалось определить сайт по ссылке.")

        return when {
            host in YOUTUBE_HOSTS -> parseYouTube(uri, host)
            host in TWITTER_HOSTS -> parseTwitter(uri)
            else -> ParsedLink.Unsupported("Поддерживаются только ссылки YouTube и X (Twitter).")
        }
    }

    private fun extractFirstUrl(text: String): String? {
        val match = URL_REGEX.find(text)?.value ?: return null
        // Убираем случайную пунктуацию в конце предложения, если ссылка вставлена из текста
        return match.trimEnd('.', ',', ';', ')', ']', '!')
    }

    private fun parseYouTube(uri: Uri, host: String): ParsedLink {
        val segments = uri.pathSegments.orEmpty()

        // Сокращённые ссылки вида https://youtu.be/<id>
        if (host == "youtu.be" || host == "www.youtu.be") {
            val videoId = segments.firstOrNull().orEmpty()
            return buildYouTubeResult(videoId, isShorts = false)
        }

        val first = segments.firstOrNull()?.lowercase()
        return when {
            first == "shorts" && segments.size >= 2 -> {
                buildYouTubeResult(segments[1], isShorts = true)
            }
            first == "watch" -> {
                val videoId = uri.getQueryParameter("v").orEmpty()
                buildYouTubeResult(videoId, isShorts = false)
            }
            (first == "live" || first == "embed") && segments.size >= 2 -> {
                buildYouTubeResult(segments[1], isShorts = false)
            }
            else -> ParsedLink.Unsupported("Ссылка ведёт на раздел YouTube, а не на конкретное видео или Shorts.")
        }
    }

    private fun buildYouTubeResult(videoId: String, isShorts: Boolean): ParsedLink {
        if (!YOUTUBE_ID_REGEX.matches(videoId)) {
            return ParsedLink.Unsupported("Не удалось определить идентификатор видео YouTube.")
        }
        // Канонический URL гарантирует удаление трекинг-меток (si, feature) и параметров плейлистов (list)
        val canonicalUrl = if (isShorts) {
            "https://www.youtube.com/shorts/$videoId"
        } else {
            "https://www.youtube.com/watch?v=$videoId"
        }
        return ParsedLink.YouTube(
            canonicalUrl = canonicalUrl,
            videoId = videoId,
            isShorts = isShorts
        )
    }

    private fun parseTwitter(uri: Uri): ParsedLink {
        val segments = uri.pathSegments.orEmpty()

        // Поддерживаются форматы /<user>/status/<id>, /i/status/<id> и /i/web/status/<id>
        val statusIdx = segments.indexOfFirst { it.equals("status", ignoreCase = true) || it.equals("statuses", ignoreCase = true) }
        if (statusIdx == -1 || statusIdx + 1 >= segments.size) {
            return ParsedLink.Unsupported("Ссылка ведёт не на конкретный пост X (Twitter).")
        }

        val tweetId = segments[statusIdx + 1]
        if (!TWEET_ID_REGEX.matches(tweetId)) {
            return ParsedLink.Unsupported("Некорректный идентификатор поста X (Twitter).")
        }

        val username = segments.firstOrNull()?.takeIf {
            !it.equals("i", ignoreCase = true) && statusIdx == 1
        }
        val canonicalUser = username ?: "i"

        return ParsedLink.Twitter(
            canonicalUrl = "https://x.com/$canonicalUser/status/$tweetId",
            tweetId = tweetId,
            username = username
        )
    }
}