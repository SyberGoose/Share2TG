package com.local.mediasharer

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File

/**
 * Результат обработки ссылки, готовый к передаче в Telegram.
 */
sealed class SharePayload {
    abstract val clipboardFallbackText: String?

    data class SingleFile(
        val file: File,
        val mimeType: String,
        val captionText: String? = null,
        override val clipboardFallbackText: String? = null
    ) : SharePayload()

    data class MultipleFiles(
        val files: List<File>,
        val mimeType: String,
        val captionText: String? = null,
        override val clipboardFallbackText: String? = null
    ) : SharePayload()

    data class TextOnly(
        val text: String,
        override val clipboardFallbackText: String? = null
    ) : SharePayload()
}

/**
 * Итог попытки открыть окно отправки в Telegram или системный диалог выбора.
 */
sealed class ShareResult {
    data class Launched(val copiedToClipboard: Boolean) : ShareResult()
    data class Error(val message: String) : ShareResult()
}

/**
 * Передаёт готовые файлы (с опциональной текстовой подписью) или чистый текст в официальный
 * клиент Telegram через FileProvider без доступа к общему хранилищу устройства.
 */
object TelegramSharer {

    private val OFFICIAL_TELEGRAM_PACKAGES = listOf(
        "org.telegram.messenger",
        "org.telegram.messenger.web"
    )

    fun share(context: Context, payload: SharePayload, shareTarget: ShareTarget): ShareResult {
        val intent = when (payload) {
            is SharePayload.SingleFile -> buildSingleIntent(context, payload)
            is SharePayload.MultipleFiles -> buildMultipleIntent(context, payload)
            is SharePayload.TextOnly -> buildTextIntent(payload)
        } ?: return ShareResult.Error("Не найдены готовые данные для отправки.")

        var copiedToClipboard = false
        payload.clipboardFallbackText?.takeIf { it.isNotBlank() }?.let { fallbackText ->
            copyToClipboard(context, fallbackText)
            copiedToClipboard = true
        }

        val targetPackage = if (shareTarget == ShareTarget.TELEGRAM_DIRECT) {
            findInstalledTelegramPackage(context)
        } else {
            null
        }

        val launchIntent = if (targetPackage != null) {
            intent.apply { setPackage(targetPackage) }
        } else {
            Intent.createChooser(intent, "Отправить через...")
        }

        if (context !is Activity) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        return try {
            context.startActivity(launchIntent)
            ShareResult.Launched(copiedToClipboard = copiedToClipboard)
        } catch (_: ActivityNotFoundException) {
            ShareResult.Error("На устройстве не найдено приложение для отправки файла.")
        } catch (e: Exception) {
            ShareResult.Error("Не удалось открыть Telegram: ${e.localizedMessage ?: "неизвестная ошибка"}")
        }
    }

    fun findInstalledTelegramPackage(context: Context): String? {
        val pm = context.packageManager
        return OFFICIAL_TELEGRAM_PACKAGES.firstOrNull { pkg -> isPackageInstalled(pm, pkg) }
    }

    private fun buildSingleIntent(context: Context, payload: SharePayload.SingleFile): Intent? {
        if (!payload.file.exists() || payload.file.length() == 0L) return null
        val uri = fileToContentUri(context, payload.file)

        return Intent(Intent.ACTION_SEND).apply {
            type = payload.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            payload.captionText?.takeIf { it.isNotBlank() }?.let { caption ->
                putExtra(Intent.EXTRA_TEXT, caption)
            }
            clipData = ClipData.newUri(context.contentResolver, "Share2TG", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun buildMultipleIntent(context: Context, payload: SharePayload.MultipleFiles): Intent? {
        val validFiles = payload.files.filter { it.exists() && it.length() > 0L }
        if (validFiles.isEmpty()) return null

        if (validFiles.size == 1) {
            val singleMime = guessMimeType(validFiles.first())
            return buildSingleIntent(
                context,
                SharePayload.SingleFile(
                    file = validFiles.first(),
                    mimeType = singleMime,
                    captionText = payload.captionText,
                    clipboardFallbackText = payload.clipboardFallbackText
                )
            )
        }

        val uris = ArrayList<Uri>(validFiles.size)
        validFiles.forEach { uris += fileToContentUri(context, it) }

        val clip = ClipData.newUri(context.contentResolver, "Share2TG", uris.first())
        for (i in 1 until uris.size) {
            clip.addItem(ClipData.Item(uris[i]))
        }

        return Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = payload.mimeType
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            payload.captionText?.takeIf { it.isNotBlank() }?.let { caption ->
                putExtra(Intent.EXTRA_TEXT, caption)
            }
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun buildTextIntent(payload: SharePayload.TextOnly): Intent? {
        val clean = payload.text.trim()
        if (clean.isEmpty()) return null
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, clean)
        }
    }

    private fun fileToContentUri(context: Context, file: File): Uri {
        val authority = "${context.packageName}.fileprovider"
        return FileProvider.getUriForFile(context, authority, file)
    }

    private fun guessMimeType(file: File): String = when (file.extension.lowercase()) {
        "mp4" -> "video/mp4"
        "gif" -> "image/gif"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        else -> "*/*"
    }

    private fun copyToClipboard(context: Context, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("Текст поста X", text))
    }

    private fun isPackageInstalled(pm: PackageManager, packageName: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }
}
