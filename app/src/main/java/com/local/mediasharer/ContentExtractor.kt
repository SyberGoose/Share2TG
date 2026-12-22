package com.local.mediasharer

import java.io.File

/**
 * Промежуточный статус выполнения задачи для отображения в шторке и уведомлении.
 * progressPercent == null означает неопределённый прогресс (подготовка, склейка, обновление движка).
 */
data class ExtractionProgress(
    val stageText: String,
    val progressPercent: Int? = null
)

/**
 * Итоговый результат работы провайдера контента.
 */
sealed class ExtractionResult {
    data class Success(
        val payload: SharePayload,
        val summaryText: String
    ) : ExtractionResult()

    data class Failure(val userMessage: String) : ExtractionResult()

    object Cancelled : ExtractionResult()
}

/**
 * Единый контракт для провайдеров платформ (YouTube, X/Twitter).
 */
interface ContentExtractor<T : ParsedLink> {
    suspend fun extract(
        link: T,
        jobDir: File,
        onProgress: (ExtractionProgress) -> Unit
    ): ExtractionResult

    /**
     * Прерывает активную загрузку или дочерний процесс, если задача запущена.
     */
    fun cancelActive()
}