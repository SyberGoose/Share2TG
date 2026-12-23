package com.local.mediasharer

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Управляет опциональным файлом cookies.txt (формат Netscape) для обхода антибот-проверок YouTube.
 * Файл хранится в приватном filesDir (вне cacheDir), чтобы не удаляться при очистке временного кэша.
 */
object CookiesManager {

    private const val COOKIES_FILE_NAME = "youtube_cookies.txt"
    private const val MAX_COOKIES_BYTES = 2 * 1024 * 1024 // 2 МБ — защита от случайного выбора медиафайла

    /**
     * Возвращает существующий непустой файл cookies либо null, если cookies не подключены.
     */
    fun getCookiesFile(context: Context): File? {
        val file = File(context.filesDir, COOKIES_FILE_NAME)
        return if (file.exists() && file.isFile && file.length() > 0L) file else null
    }

    fun hasCookies(context: Context): Boolean = getCookiesFile(context) != null

    /**
     * Импортирует выбранный через системный проводник cookies.txt с проверкой размера и формата Netscape.
     */
    fun importFromUri(context: Context, uri: Uri): Result<String> {
        return runCatching {
            val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read == -1) break
                    total += read
                    if (total > MAX_COOKIES_BYTES) {
                        throw IllegalArgumentException("Файл слишком большой (лимит 2 МБ). Выберите текстовый cookies.txt.")
                    }
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            } ?: throw IllegalStateException("Не удалось открыть выбранный файл.")

            if (bytes.isEmpty()) {
                throw IllegalArgumentException("Выбранный файл пуст.")
            }
            if (bytes.any { it == 0.toByte() }) {
                throw IllegalArgumentException("Выбранный файл не является текстовым cookies.txt.")
            }

            val text = String(bytes, Charsets.UTF_8)
            var validRows = 0
            var hasGoogleOrYoutubeDomain = false

            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                // Префикс #HttpOnly_ допустим в Netscape-формате для HttpOnly cookies
                val normalized = if (line.startsWith("#HttpOnly_", ignoreCase = true)) {
                    line.removePrefix("#HttpOnly_")
                } else if (line.startsWith("#")) {
                    continue
                } else {
                    line
                }

                val parts = normalized.split('\t')
                if (parts.size >= 7) {
                    validRows++
                    val domain = parts[0].lowercase(Locale.US)
                    if ("youtube.com" in domain || "google.com" in domain) {
                        hasGoogleOrYoutubeDomain = true
                    }
                }
            }

            if (validRows == 0) {
                throw IllegalArgumentException(
                    "Некорректный формат файла. Требуется cookies.txt в формате Netscape (разделитель — табуляция)."
                )
            }
            if (!hasGoogleOrYoutubeDomain) {
                throw IllegalArgumentException(
                    "В файле не найдены cookies доменов youtube.com или google.com."
                )
            }

            val target = File(context.filesDir, COOKIES_FILE_NAME)
            val tmp = File(context.filesDir, "$COOKIES_FILE_NAME.tmp")
            tmp.writeBytes(bytes)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }

            val kb = maxOf(1L, target.length() / 1024L)
            "Cookies YouTube подключены ($kb КБ, записей: $validRows)."
        }
    }

    /**
     * Удаляет сохранённый файл cookies YouTube из внутренней памяти приложения.
     */
    fun clear(context: Context): Boolean {
        val file = File(context.filesDir, COOKIES_FILE_NAME)
        return !file.exists() || file.delete()
    }

    /**
     * Формирует строку состояния для экрана настроек.
     */
    fun getStatusText(context: Context): String {
        val file = getCookiesFile(context) ?: return "Cookies YouTube не подключены."
        val kb = maxOf(1L, file.length() / 1024L)
        val dateStr = SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Date(file.lastModified()))
        return "Cookies подключены ($kb КБ, обновлён $dateStr)."
    }
}