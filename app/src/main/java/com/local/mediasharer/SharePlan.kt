package com.local.mediasharer

import java.util.concurrent.ConcurrentHashMap

/**
 * Способ передачи текста поста X (Twitter) в Telegram.
 */
enum class TwitterTextMode(val label: String) {
    CARD("Карточка"),
    CAPTION("Подпись"),
    NONE("Без текста");

    companion object {
        fun fromName(name: String?): TwitterTextMode =
            entries.firstOrNull { it.name == name } ?: CARD
    }
}

/**
 * Тип медиавложения внутри поста X.
 */
enum class TweetMediaType(val label: String) {
    PHOTO("Фото"),
    VIDEO("Видео"),
    GIF("GIF")
}

/**
 * Источник медиавложения в структуре твита (основной пост, цитата или родительский ответ).
 */
enum class TweetMediaSource(val label: String) {
    MAIN("Пост"),
    QUOTE("Цитата"),
    PARENT("Ответ")
}

/**
 * Единичное медиавложение, пригодное для выборочной загрузки в конструкторе или по пресету.
 */
data class TweetMediaItem(
    val id: String,
    val type: TweetMediaType,
    val url: String,
    val thumbnailUrl: String?,
    val source: TweetMediaSource,
    val ownerTweetId: String?
)

/**
 * Разобранные метаданные одного твита (основного, цитируемого или родительского).
 */
data class TweetMeta(
    val id: String,
    val authorName: String,
    val authorHandle: String,
    val avatarUrl: String?,
    val text: String,
    val lang: String?,
    val preTranslatedText: String?,
    val dateLabel: String?,
    val replyingToHandle: String?,
    val replyingToStatusId: String?,
    val quote: TweetMeta?,
    val media: List<TweetMediaItem>
)

/**
 * Результат первичной инспекции поста X (метаданные, перевод и плоский список всех найденных медиа).
 */
data class InspectedTweet(
    val link: ParsedLink.Twitter,
    val mainTweet: TweetMeta,
    val parentTweet: TweetMeta?,
    val allMedia: List<TweetMediaItem>
)

/**
 * Итоговый план сборки отправки X, сформированный по пресетам или в конструкторе шторки.
 */
data class TwitterSharePlan(
    val textMode: TwitterTextMode,
    val selectedMediaIds: Set<String>
)

/**
 * Потокобезопасное кратковременное хранилище для передачи выбранного плана X из Activity в DownloadService.
 */
object PendingTwitterPlans {

    private data class Entry(
        val inspected: InspectedTweet,
        val plan: TwitterSharePlan
    )

    private val plans = ConcurrentHashMap<Long, Entry>()

    fun put(taskId: Long, inspected: InspectedTweet, plan: TwitterSharePlan) {
        if (plans.size > 10) {
            plans.clear()
        }
        plans[taskId] = Entry(inspected, plan)
    }

    fun take(taskId: Long): Pair<InspectedTweet, TwitterSharePlan>? {
        val entry = plans.remove(taskId) ?: return null
        return entry.inspected to entry.plan
    }

    fun remove(taskId: Long) {
        plans.remove(taskId)
    }
}
