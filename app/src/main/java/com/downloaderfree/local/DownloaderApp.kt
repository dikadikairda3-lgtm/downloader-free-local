package com.downloaderfree.local

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import coil.ImageLoader
import coil.decode.VideoFrameDecoder
import com.downloaderfree.local.data.AppPrefs
import com.downloaderfree.local.data.DownloadStateHolder
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class DownloaderApp : Application() {

    lateinit var imageLoader: ImageLoader
        private set

    override fun onCreate() {
        super.onCreate()
        AppPrefs.applyTheme(this)
        createNotificationChannel()

        imageLoader = ImageLoader.Builder(this)
            .components {
                add(VideoFrameDecoder.Factory())
            }
            .crossfade(true)
            .build()

        triggerAutoUpdate(applicationContext)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_DOWNLOAD,
                "Proses Unduhan",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Menampilkan progres antrean unduhan media di latar belakang"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_DOWNLOAD = "downloader_free_local_channel"
        private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val initMutex = Mutex()
        private val updateMutex = Mutex()

        @Volatile
        private var engineInitialized = false

        @Volatile
        private var lastAutoUpdateAttemptMs = 0L

        suspend fun ensureEngineReady(context: Context): Result<String> {
            return initMutex.withLock {
                if (engineInitialized) {
                    val ver = runCatching { YoutubeDL.getInstance().version(context) }
                        .getOrNull()
                        .orEmpty()
                        .ifBlank { AppPrefs.getLastYtDlpVersion(context) }
                    return@withLock Result.success(ver)
                }
                try {
                    DownloadStateHolder.setEngineStatus("Menyiapkan yt-dlp & ffmpeg…", ready = false)
                    YoutubeDL.getInstance().init(context)
                    FFmpeg.getInstance().init(context)
                    engineInitialized = true
                    val ver = runCatching { YoutubeDL.getInstance().version(context) }
                        .getOrNull()
                        .orEmpty()
                        .ifBlank { AppPrefs.getLastYtDlpVersion(context).ifBlank { "aktif" } }
                    if (ver != "aktif") {
                        AppPrefs.setLastYtDlpVersion(context, ver)
                    }
                    DownloadStateHolder.setEngineStatus("Siap · yt-dlp $ver", ready = true, version = ver)
                    Result.success(ver)
                } catch (e: Throwable) {
                    val msg = "Gagal inisialisasi yt-dlp/ffmpeg: ${e.message ?: e.javaClass.simpleName}"
                    DownloadStateHolder.setEngineStatus(msg, ready = false)
                    DownloadStateHolder.showMessage(msg, isError = true)
                    Result.failure(e)
                }
            }
        }

        fun triggerAutoUpdate(context: Context) {
            val appCtx = context.applicationContext
            appScope.launch {
                autoUpdateYtDlp(appCtx)
            }
        }

        private suspend fun autoUpdateYtDlp(context: Context) {
            if (DownloadStateHolder.state.value.isRunning) return

            val now = System.currentTimeMillis()
            if (now - lastAutoUpdateAttemptMs < 5_000L) return
            lastAutoUpdateAttemptMs = now

            val initRes = ensureEngineReady(context)
            if (initRes.isFailure) return

            if (!updateMutex.tryLock()) return
            try {
                if (DownloadStateHolder.state.value.isRunning) return
                val currentVer = initRes.getOrDefault("").ifBlank { "aktif" }
                DownloadStateHolder.setEngineStatus(
                    "Memeriksa update yt-dlp…",
                    ready = true,
                    version = currentVer
                )
                val status = YoutubeDL.getInstance().updateYoutubeDL(
                    context,
                    YoutubeDL.UpdateChannel.STABLE
                )
                val latestVer = runCatching { YoutubeDL.getInstance().version(context) }
                    .getOrNull()
                    .orEmpty()
                    .ifBlank { currentVer }
                if (latestVer != "aktif") {
                    AppPrefs.setLastYtDlpVersion(context, latestVer)
                }
                val label = when (status) {
                    YoutubeDL.UpdateStatus.DONE -> "Siap · yt-dlp $latestVer (diperbarui)"
                    else -> "Siap · yt-dlp $latestVer"
                }
                DownloadStateHolder.setEngineStatus(label, ready = true, version = latestVer)
            } catch (_: Throwable) {
                val fallbackVer = AppPrefs.getLastYtDlpVersion(context).ifBlank { "aktif" }
                DownloadStateHolder.setEngineStatus(
                    "Siap · yt-dlp $fallbackVer",
                    ready = true,
                    version = fallbackVer
                )
            } finally {
                updateMutex.unlock()
            }
        }
    }
}
