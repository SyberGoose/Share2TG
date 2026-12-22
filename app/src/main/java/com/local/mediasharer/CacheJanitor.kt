package com.local.mediasharer

import android.content.Context
import android.os.StatFs
import java.io.File

/**
 * Управляет изолированной подпапкой приватного кэша приложения (cacheDir/media_tmp).
 * Гарантирует отсутствие доступа к сторонним файлам телефона и очистку недокачанных фрагментов после сбоев.
 */
class CacheJanitor(context: Context) {

    private val baseDir: File = File(context.cacheDir, ROOT_DIR_NAME)
    private val lock = Any()

    /**
     * Создаёт изолированную рабочую директорию для одной задачи загрузки с маркером активного процесса.
     * Перед созданием очищает устаревшие и незавершённые сессии.
     */
    fun createJobDir(): File {
        return synchronized(lock) {
            ensureBaseDir()
            cleanupStaleLocked(activeJobDir = null, keepCompletedCount = 0)

            val jobDir = File(baseDir, "$JOB_PREFIX${System.currentTimeMillis()}")
            if (!jobDir.mkdirs() && !jobDir.exists()) {
                throw IllegalStateException("Не удалось создать временную папку кэша")
            }

            // Маркер позволяет отличить аварийно прерванную загрузку (разряд батареи / краш) при следующем старте
            File(jobDir, IN_PROGRESS_MARKER).writeText("1")
            jobDir
        }
    }

    /**
     * Снимает маркер активной загрузки после успешного формирования итоговых файлов.
     * Временные фрагменты yt-dlp (.part, .ytdl, .temp) удаляются сразу.
     */
    fun markJobCompleted(jobDir: File) {
        synchronized(lock) {
            if (!isInsideBaseDir(jobDir) || !jobDir.exists()) return@synchronized
            File(jobDir, IN_PROGRESS_MARKER).delete()
            jobDir.listFiles()?.forEach { file ->
                if (isTempFragment(file.name)) {
                    file.delete()
                }
            }
        }
    }

    /**
     * Немедленно удаляет папку конкретной задачи (вызывается при отмене или ошибке загрузки).
     */
    fun deleteJobDir(jobDir: File?) {
        synchronized(lock) {
            if (jobDir == null || !isInsideBaseDir(jobDir)) return@synchronized
            jobDir.deleteRecursively()
        }
    }

    /**
     * Очищает незавершённые сессии, просроченные файлы (старше TTL) и лишние старые загрузки.
     */
    fun cleanupStale(activeJobDir: File? = null, keepCompletedCount: Int = MAX_RETAINED_COMPLETED_JOBS) {
        synchronized(lock) {
            ensureBaseDir()
            cleanupStaleLocked(activeJobDir, keepCompletedCount)
        }
    }

    /**
     * Принудительно очищает весь временный кэш приложения (например, из экрана настроек).
     */
    fun clearAll() {
        synchronized(lock) {
            if (!baseDir.exists()) return@synchronized
            baseDir.listFiles()?.forEach { entry ->
                if (entry.name != NOMEDIA_FILE && isInsideBaseDir(entry)) {
                    entry.deleteRecursively()
                }
            }
        }
    }

    /**
     * Возвращает текущий объём временных файлов приложения в мегабайтах.
     */
    fun getCacheSizeMb(): Double {
        return synchronized(lock) {
            if (!baseDir.exists()) return@synchronized 0.0
            val bytes = baseDir.walkTopDown()
                .filter { it.isFile && it.name != NOMEDIA_FILE }
                .sumOf { it.length() }
            bytes / (1024.0 * 1024.0)
        }
    }

    /**
     * Проверяет наличие минимально необходимого свободного места на разделе кэша перед загрузкой.
     */
    fun hasEnoughFreeSpace(minRequiredMb: Int): Boolean {
        ensureBaseDir()
        val availableBytes = try {
            StatFs(baseDir.absolutePath).availableBytes
        } catch (_: Exception) {
            return true
        }
        val requiredBytes = minRequiredMb.toLong() * 1024L * 1024L
        return availableBytes >= requiredBytes
    }

    private fun cleanupStaleLocked(activeJobDir: File?, keepCompletedCount: Int) {
        val now = System.currentTimeMillis()
        val activeCanonical = activeJobDir?.canonicalPath
        val completedDirs = mutableListOf<File>()

        baseDir.listFiles()?.forEach { entry ->
            if (entry.name == NOMEDIA_FILE) return@forEach
            if (!isInsideBaseDir(entry)) return@forEach

            // Не трогаем папку выполняющейся прямо сейчас задачи
            if (activeCanonical != null && entry.canonicalPath == activeCanonical) return@forEach

            if (!entry.isDirectory || !entry.name.startsWith(JOB_PREFIX)) {
                entry.deleteRecursively()
                return@forEach
            }

            val marker = File(entry, IN_PROGRESS_MARKER)
            val isExpired = now - entry.lastModified() > COMPLETED_TTL_MS

            // Незавершённые после сбоя и устаревшие сессии удаляются немедленно
            if (marker.exists() || isExpired) {
                entry.deleteRecursively()
            } else {
                completedDirs += entry
            }
        }

        // Оставляем не более keepCompletedCount самых свежих папок, чтобы Telegram успел дочитать активный файл
        if (completedDirs.size > keepCompletedCount) {
            completedDirs
                .sortedByDescending { it.lastModified() }
                .drop(keepCompletedCount)
                .forEach { it.deleteRecursively() }
        }
    }

    private fun ensureBaseDir() {
        if (!baseDir.exists()) {
            baseDir.mkdirs()
        }
        // Запрещает медиасканеру индексировать временные видео в системной Галерее
        val nomedia = File(baseDir, NOMEDIA_FILE)
        if (!nomedia.exists()) {
            runCatching { nomedia.createNewFile() }
        }
    }

    /**
     * Защитная проверка пути: исключает выход операций удаления за пределы cacheDir/media_tmp.
     */
    private fun isInsideBaseDir(target: File): Boolean {
        return try {
            val baseCanonical = baseDir.canonicalPath
            val targetCanonical = target.canonicalPath
            targetCanonical == baseCanonical || targetCanonical.startsWith("$baseCanonical${File.separator}")
        } catch (_: Exception) {
            false
        }
    }

    private fun isTempFragment(fileName: String): Boolean {
        val lower = fileName.lowercase()
        return lower.endsWith(".part") ||
            lower.endsWith(".ytdl") ||
            lower.endsWith(".temp") ||
            lower.endsWith(".tmp")
    }

    companion object {
        private const val ROOT_DIR_NAME = "media_tmp"
        private const val JOB_PREFIX = "job_"
        private const val IN_PROGRESS_MARKER = ".in_progress"
        private const val NOMEDIA_FILE = ".nomedia"
        private const val COMPLETED_TTL_MS = 30L * 60 * 1000
        private const val MAX_RETAINED_COMPLETED_JOBS = 1
    }
}
