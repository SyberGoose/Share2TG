package com.local.mediasharer

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Описание найденного релиза из GitHub Releases.
 */
data class ReleaseInfo(
    val versionName: String,
    val versionCode: Int,
    val releaseNotes: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long
)

/**
 * Итог проверки обновлений приложения.
 */
sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: ReleaseInfo) : UpdateCheckResult()
    data class UpToDate(val currentVersionName: String, val releaseNotes: String?) : UpdateCheckResult()
    data class NoReleasesYet(val currentVersionName: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

/**
 * Итог загрузки файла обновления APK.
 */
sealed class ApkDownloadResult {
    data class Success(val apkFile: File) : ApkDownloadResult()
    data class Failure(val message: String) : ApkDownloadResult()
    object Cancelled : ApkDownloadResult()
}

/**
 * Проверяет наличие новых релизов Share2TG в GitHub Releases, скачивает APK
 * во временную папку cacheDir/updates/ с контролем целостности и открывает системный установщик.
 */
class AppUpdater {

    private val cancelled = AtomicBoolean(false)
    private val activeCall = AtomicReference<Call?>(null)

    /**
     * Запрашивает последний релиз из GitHub API и сравнивает его versionCode с текущим BuildConfig.VERSION_CODE.
     */
    suspend fun checkForUpdate(app: App): UpdateCheckResult = withContext(Dispatchers.IO) {
        if (!app.isNetworkAvailable()) {
            return@withContext UpdateCheckResult.Error("Нет подключения к интернету.")
        }

        val url = "https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases/latest"
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "Share2TG/${BuildConfig.VERSION_NAME} (Android)")
            .build()

        val client = app.buildHttpClient()
        try {
            client.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    app.prefs.lastAppUpdateCheckMs = System.currentTimeMillis()
                    return@withContext UpdateCheckResult.NoReleasesYet(BuildConfig.VERSION_NAME)
                }
                if (response.code == 403 && response.header("X-RateLimit-Remaining") == "0") {
                    return@withContext UpdateCheckResult.Error(
                        "Превышен лимит запросов GitHub API с текущего IP. Попробуйте позже."
                    )
                }
                if (!response.isSuccessful) {
                    return@withContext UpdateCheckResult.Error("GitHub ответил кодом HTTP ${response.code}.")
                }

                val bodyStr = response.body?.string().orEmpty()
                val root = JSONObject(bodyStr)
                val tagName = root.optString("tag_name").trim()
                val parsedVersion = parseSemVer(tagName)
                    ?: return@withContext UpdateCheckResult.Error(
                        "Не удалось распознать версию релиза ($tagName)."
                    )

                val (remoteVersionName, remoteVersionCode) = parsedVersion
                val rawNotes = root.optString("body").trim()
                val cleanNotes = rawNotes.ifBlank { "Описание изменений не указано." }

                app.prefs.lastAppUpdateCheckMs = System.currentTimeMillis()

                // Если удалённый релиз совпадает с текущим, кэшируем его описание изменений для показа в карточке
                if (remoteVersionCode == BuildConfig.VERSION_CODE) {
                    app.prefs.saveCachedReleaseNotes(BuildConfig.VERSION_CODE, cleanNotes)
                    return@withContext UpdateCheckResult.UpToDate(BuildConfig.VERSION_NAME, cleanNotes)
                }

                if (remoteVersionCode < BuildConfig.VERSION_CODE) {
                    val cached = app.prefs.getCachedReleaseNotes(BuildConfig.VERSION_CODE)
                    return@withContext UpdateCheckResult.UpToDate(BuildConfig.VERSION_NAME, cached)
                }

                // Поиск прямого APK-вложения в массиве assets релиза
                val assets = root.optJSONArray("assets")
                var apkUrl: String? = null
                var apkSize = 0L
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        val name = asset.optString("name")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = asset.optString("browser_download_url").takeIf { it.isNotBlank() }
                            apkSize = asset.optLong("size", 0L)
                            break
                        }
                    }
                }

                if (apkUrl == null) {
                    return@withContext UpdateCheckResult.Error(
                        "В релизе v$remoteVersionName не найден установочный APK."
                    )
                }

                UpdateCheckResult.UpdateAvailable(
                    ReleaseInfo(
                        versionName = remoteVersionName,
                        versionCode = remoteVersionCode,
                        releaseNotes = cleanNotes,
                        apkDownloadUrl = apkUrl,
                        apkSizeBytes = apkSize
                    )
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            UpdateCheckResult.Error("Ошибка сети при проверке обновлений: ${e.localizedMessage ?: "нет ответа"}")
        } catch (e: Exception) {
            UpdateCheckResult.Error("Сбой разбора ответа GitHub: ${e.localizedMessage ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Потоково скачивает APK во временную папку cacheDir/updates/ с проверкой места и размера.
     * Колбэк onProgress вызывается с фонового потока (UI обязан переключиться на Main).
     */
    suspend fun downloadUpdate(
        app: App,
        release: ReleaseInfo,
        onProgress: (Int?) -> Unit
    ): ApkDownloadResult = withContext(Dispatchers.IO) {
        cancelled.set(false)

        if (!app.isNetworkAvailable()) {
            return@withContext ApkDownloadResult.Failure("Нет подключения к интернету.")
        }

        val updatesDir = File(app.cacheDir, UPDATES_DIR_NAME)
        if (!updatesDir.exists() && !updatesDir.mkdirs()) {
            return@withContext ApkDownloadResult.Failure("Не удалось создать временную папку для обновления.")
        }

        val expectedMb = release.apkSizeBytes / (1024L * 1024L)
        val requiredFreeMb = maxOf(150L, expectedMb + 60L)
        if (!hasEnoughSpace(updatesDir, requiredFreeMb)) {
            return@withContext ApkDownloadResult.Failure(
                "Недостаточно свободного места на устройстве (требуется от $requiredFreeMb МБ)."
            )
        }

        cleanupUpdateCache(app.applicationContext)

        val partFile = File(updatesDir, "update.apk.part")
        val targetFile = File(updatesDir, "update.apk")

        val client = app.buildHttpClient()
            .newBuilder()
            .readTimeout(45, TimeUnit.SECONDS)
            .build()

        val request = Request.Builder()
            .url(release.apkDownloadUrl)
            .header("User-Agent", "Share2TG/${BuildConfig.VERSION_NAME} (Android)")
            .build()

        val call = client.newCall(request)
        activeCall.set(call)

        try {
            onProgress(null)
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext ApkDownloadResult.Failure(
                        "Не удалось скачать APK (HTTP ${response.code})."
                    )
                }

                val body = response.body
                    ?: return@withContext ApkDownloadResult.Failure("Пустой ответ сервера при загрузке APK.")

                val headerLength = body.contentLength()
                val totalExpected = if (headerLength > 0L) headerLength else release.apkSizeBytes
                var totalRead = 0L
                var lastPct = -1
                val buffer = ByteArray(32 * 1024)

                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        while (true) {
                            if (cancelled.get()) {
                                partFile.delete()
                                return@withContext ApkDownloadResult.Cancelled
                            }
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            totalRead += read

                            if (totalExpected > 0L) {
                                val pct = ((totalRead * 100L) / totalExpected).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                    }
                }

                if (cancelled.get()) {
                    partFile.delete()
                    return@withContext ApkDownloadResult.Cancelled
                }

                // Проверка целостности длины файла для защиты от обрезанного APK
                if (totalRead <= 0L || (headerLength > 0L && totalRead != headerLength)) {
                    partFile.delete()
                    return@withContext ApkDownloadResult.Failure(
                        "Загрузка APK оборвалась до завершения. Попробуйте повторить."
                    )
                }

                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }

                ApkDownloadResult.Success(targetFile)
            }
        } catch (ce: CancellationException) {
            cancelDownload()
            partFile.delete()
            throw ce
        } catch (e: Exception) {
            partFile.delete()
            if (cancelled.get()) {
                ApkDownloadResult.Cancelled
            } else {
                ApkDownloadResult.Failure(
                    "Ошибка загрузки обновления: ${e.localizedMessage ?: e.javaClass.simpleName}"
                )
            }
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    /**
     * Прерывает активное скачивание APK.
     */
    fun cancelDownload() {
        cancelled.set(true)
        activeCall.getAndSet(null)?.cancel()
    }

    private fun hasEnoughSpace(dir: File, minRequiredMb: Long): Boolean {
        val availableBytes = try {
            StatFs(dir.absolutePath).availableBytes
        } catch (_: Exception) {
            return true
        }
        return availableBytes >= minRequiredMb * 1024L * 1024L
    }

    companion object {
        private const val UPDATES_DIR_NAME = "updates"
        private val SEMVER_REGEX = Regex("""^(\d+)\.(\d+)\.(\d+)$""")

        /**
         * Разбирает тег вида v1.0.1 или 1.0.1 в пару (versionName, versionCode)
         * по формуле release.yml: X * 10000 + Y * 100 + Z.
         */
        fun parseSemVer(rawTag: String): Pair<String, Int>? {
            val clean = rawTag.trim().removePrefix("v").removePrefix("V")
            val match = SEMVER_REGEX.matchEntire(clean) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            if (minor !in 0..99 || patch !in 0..99) return null
            return clean to (major * 10000 + minor * 100 + patch)
        }

        /**
         * Проверяет наличие разрешения на установку APK из этого приложения (Android 8+).
         */
        fun canRequestPackageInstalls(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.packageManager.canRequestPackageInstalls()
            } else {
                true
            }
        }

        /**
         * Формирует Intent на системный экран выдачи разрешения «Установка неизвестных приложений».
         */
        fun buildInstallPermissionIntent(context: Context): Intent {
            return Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            )
        }

        /**
         * Открывает системный диалог установки для скачанного APK через FileProvider.
         */
        fun launchApkInstaller(context: Context, apkFile: File): Result<Unit> {
            return runCatching {
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    apkFile
                )
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }.recoverCatching { err ->
                if (err is ActivityNotFoundException) {
                    throw IllegalStateException("На устройстве не найден системный установщик пакетов.")
                }
                throw err
            }
        }

        /**
         * Удаляет временные файлы скачанных обновлений из cacheDir/updates/.
         */
        fun cleanupUpdateCache(context: Context) {
            runCatching {
                val updatesDir = File(context.cacheDir, UPDATES_DIR_NAME)
                if (updatesDir.exists()) {
                    updatesDir.listFiles()?.forEach { it.deleteRecursively() }
                }
            }
        }
    }
}