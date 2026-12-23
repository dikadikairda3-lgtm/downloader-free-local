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

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            ensureEngineReady(applicationContext)
        }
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
        private val initMutex = Mutex()

        @Volatile
        private var engineInitialized = false

        suspend fun ensureEngineReady(context: Context): Result<String> {
            return initMutex.withLock {
                if (engineInitialized) {
                    val ver = runCatching { YoutubeDL.getInstance().version(context) }.getOrNull().orEmpty()
                    return@withLock Result.success(ver)
                }
                try {
                    DownloadStateHolder.setEngineStatus("Menyiapkan yt-dlp & ffmpeg…", ready = false)
                    YoutubeDL.getInstance().init(context)
                    FFmpeg.getInstance().init(context)
                    engineInitialized = true
                    val ver = runCatching { YoutubeDL.getInstance().version(context) }.getOrNull() ?: "aktif"
                    AppPrefs.setLastYtDlpVersion(context, ver)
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
    }
}
