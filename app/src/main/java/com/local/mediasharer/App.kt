package com.local.mediasharer

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Точка входа приложения: потокобезопасная фоновая инициализация движков yt-dlp/ffmpeg,
 * первичная очистка временного кэша и фабрика HTTP-клиента с учётом настроек прокси.
 */
class App : Application() {

    lateinit var prefs: PrefsStore
        private set

    lateinit var cacheJanitor: CacheJanitor
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initMutex = Mutex()

    @Volatile
    private var enginesReady: Boolean = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = PrefsStore(this)
        cacheJanitor = CacheJanitor(this)

        // Запускаем очистку следов прерванных загрузок и распаковку движков в фоне без блокировки UI
        appScope.launch {
            cacheJanitor.cleanupStale()
            ensureEnginesInitialized()
        }
    }

    /**
     * Гарантирует однократную инициализацию YoutubeDL и FFmpeg перед запуском задач загрузки/конвертации.
     */
    suspend fun ensureEnginesInitialized(): Result<Unit> {
        if (enginesReady) return Result.success(Unit)
        return initMutex.withLock {
            if (enginesReady) return@withLock Result.success(Unit)
            withContext(Dispatchers.IO) {
                runCatching {
                    YoutubeDL.getInstance().init(applicationContext)
                    FFmpeg.getInstance().init(applicationContext)
                    enginesReady = true
                }
            }
        }
    }

    /**
     * Проверяет наличие активного сетевого интерфейса с доступом к сети.
     * Флаг NET_CAPABILITY_VALIDATED намеренно не требуется, чтобы избежать ложных срабатываний на локальных VPN.
     */
    fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * Создаёт настроенный OkHttpClient с жёсткими таймаутами и опциональным прокси.
     */
    fun buildHttpClient(rawProxyUrl: String = prefs.proxyUrl): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)

        PrefsStore.parseProxy(rawProxyUrl)?.let { parsed ->
            builder.proxy(parsed.javaProxy)
        }

        return builder.build()
    }

    companion object {
        lateinit var instance: App
            private set
    }
}