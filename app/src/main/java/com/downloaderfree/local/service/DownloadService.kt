package com.downloaderfree.local.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.downloaderfree.local.DownloaderApp
import com.downloaderfree.local.MainActivity
import com.downloaderfree.local.R
import com.downloaderfree.local.data.AppPrefs
import com.downloaderfree.local.data.DownloadStateHolder
import com.downloaderfree.local.data.Platform
import com.downloaderfree.local.data.QueueItem
import com.downloaderfree.local.data.QueueStatus
import com.downloaderfree.local.util.MediaStoreHelper
import com.downloaderfree.local.util.UrlHelper
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random

class DownloadService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var workerJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var currentProcessId: String? = null

    @Volatile
    private var activeHttpConn: HttpURLConnection? = null

    @Volatile
    private var skipCurrentRequested = false

    @Volatile
    private var cancelAllRequested = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SKIP -> {
                skipCurrentRequested = true
                killCurrentProcess()
            }

            ACTION_CANCEL -> {
                cancelAllRequested = true
                skipCurrentRequested = true
                DownloadStateHolder.cancelAllPending()
                killCurrentProcess()
            }

            ACTION_START -> {
                startForegroundSafe(buildNotification("Menyiapkan antrean…", "Memulai proses…", 0))
                if (workerJob?.isActive != true) {
                    cancelAllRequested = false
                    workerJob = serviceScope.launch { processQueueLoop() }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelAllRequested = true
        killCurrentProcess()
        stopSelf()
    }

    override fun onDestroy() {
        killCurrentProcess()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun killCurrentProcess() {
        currentProcessId?.let { pid ->
            runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
        }
        runCatching { activeHttpConn?.disconnect() }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DownloaderFreeLocal::QueueLock")
            .apply {
                setReferenceCounted(false)
                acquire(60 * 60 * 1000L) // Maksimal 1 jam
            }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private suspend fun processQueueLoop() {
        acquireWakeLock()
        try {
            val initResult = DownloaderApp.ensureEngineReady(applicationContext)
            if (initResult.isFailure) {
                DownloadStateHolder.setRunning(false)
                return
            }

            while (!cancelAllRequested) {
                val item = DownloadStateHolder.nextPendingItem() ?: break
                skipCurrentRequested = false

                val (doneCount, totalCount) = DownloadStateHolder.countCompletedOrProcessed()
                val indexLabel = "${doneCount + 1}/$totalCount"
                val header = "${item.platform.displayName} ($indexLabel)"

                processSingleItem(item, header)

                // Jeda otomatis anti-rate limit hanya jika masih ada item berikutnya
                if (!cancelAllRequested && DownloadStateHolder.hasMorePending()) {
                    val delaySec = if (item.platform == Platform.INSTAGRAM) {
                        Random.nextInt(12, 17) // 12–16 detik untuk Instagram
                    } else {
                        Random.nextInt(4, 7) // 4–6 detik untuk TikTok/Facebook
                    }
                    runRateLimitDelay(item, header, delaySec)
                }
            }
        } finally {
            DownloadStateHolder.setRunning(false)
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private suspend fun runRateLimitDelay(lastItem: QueueItem, header: String, totalSeconds: Int) {
        skipCurrentRequested = false
        for (remaining in totalSeconds downTo 1) {
            if (cancelAllRequested || skipCurrentRequested) break
            val detail = "Jeda anti-limit ${lastItem.platform.displayName}: $remaining dtk"
            DownloadStateHolder.setRunning(true, "Menunggu link berikutnya", detail, 0)
            DownloadStateHolder.updateItem(lastItem.id) {
                if (it.status == QueueStatus.DONE) {
                    it.copy(detail = "Selesai (${it.savedFiles} file) · Jeda $remaining dtk")
                } else {
                    it
                }
            }
            updateNotification("Jeda anti-limit ($header)", detail, 0, indeterminate = true)
            delay(1000L)
        }
        DownloadStateHolder.updateItem(lastItem.id) {
            if (it.status == QueueStatus.DONE) {
                it.copy(detail = "Tersimpan ${it.savedFiles} file")
            } else {
                it
            }
        }
    }

    private suspend fun processSingleItem(item: QueueItem, header: String) {
        val maxRetries = 2
        var lastError = ""

        for (attempt in 1..(maxRetries + 1)) {
            if (cancelAllRequested || skipCurrentRequested) {
                val status = if (cancelAllRequested) QueueStatus.CANCELED else QueueStatus.SKIPPED
                DownloadStateHolder.updateItem(item.id) {
                    it.copy(
                        status = status,
                        progress = 0,
                        detail = if (cancelAllRequested) "Dibatalkan" else "Dilewati"
                    )
                }
                return
            }

            val statusLabel = if (attempt == 1) QueueStatus.DOWNLOADING else QueueStatus.RETRYING
            val attemptNote = if (attempt == 1) "Mengunduh…" else "Retry ${attempt - 1}/$maxRetries…"

            DownloadStateHolder.updateItem(item.id) {
                it.copy(status = statusLabel, progress = 0, attempt = attempt, detail = attemptNote)
            }
            DownloadStateHolder.setRunning(true, header, attemptNote, 0)
            updateNotification(header, attemptNote, 0, indeterminate = true)

            val jobDir = File(cacheDir, "dl_temp/job_${item.id}_${System.currentTimeMillis()}")
            jobDir.mkdirs()

            try {
                val outcome = executeYtDlpDownload(item, header, jobDir)
                val downloadedFiles = jobDir.listFiles().orEmpty()
                    .filter { it.isFile && MediaStoreHelper.isMediaFile(it) && it.length() > 0L }

                if (downloadedFiles.isNotEmpty()) {
                    val savedCount = saveFilesToMediaStore(downloadedFiles, item.platform)
                    if (savedCount > 0) {
                        DownloadStateHolder.updateItem(item.id) {
                            it.copy(
                                status = QueueStatus.DONE,
                                progress = 100,
                                savedFiles = savedCount,
                                detail = "Tersimpan $savedCount file"
                            )
                        }
                        DownloadStateHolder.notifyMediaChanged()
                        return
                    } else {
                        lastError = "Gagal memindahkan file ke folder Movies/Pictures."
                    }
                } else if (outcome.isPhotoFallbackNeeded || outcome.errorMessage.isNullOrBlank()) {
                    DownloadStateHolder.setRunning(true, header, "Mencoba mode foto/carousel…", 0)
                    updateNotification(header, "Mencoba mode foto/carousel…", 0, indeterminate = true)
                    val fallbackCount = tryDownloadImagesFallback(item, jobDir)
                    if (fallbackCount > 0) {
                        val mediaFiles = jobDir.listFiles().orEmpty()
                            .filter { it.isFile && MediaStoreHelper.isMediaFile(it) && it.length() > 0L }
                        val savedCount = saveFilesToMediaStore(mediaFiles, item.platform)
                        if (savedCount > 0) {
                            DownloadStateHolder.updateItem(item.id) {
                                it.copy(
                                    status = QueueStatus.DONE,
                                    progress = 100,
                                    savedFiles = savedCount,
                                    detail = "Tersimpan $savedCount foto"
                                )
                            }
                            DownloadStateHolder.notifyMediaChanged()
                            return
                        }
                    }
                    lastError = outcome.errorMessage ?: "Tidak ada media yang berhasil diunduh."
                } else {
                    lastError = outcome.errorMessage
                }
            } catch (e: YoutubeDL.CanceledException) {
                val status = if (cancelAllRequested) QueueStatus.CANCELED else QueueStatus.SKIPPED
                DownloadStateHolder.updateItem(item.id) {
                    it.copy(
                        status = status,
                        progress = 0,
                        detail = if (cancelAllRequested) "Dibatalkan" else "Dilewati"
                    )
                }
                return
            } catch (e: Throwable) {
                lastError = e.message ?: e.javaClass.simpleName
            } finally {
                currentProcessId = null
                runCatching { jobDir.deleteRecursively() }
            }

            if (skipCurrentRequested || cancelAllRequested) {
                val status = if (cancelAllRequested) QueueStatus.CANCELED else QueueStatus.SKIPPED
                DownloadStateHolder.updateItem(item.id) {
                    it.copy(
                        status = status,
                        progress = 0,
                        detail = if (cancelAllRequested) "Dibatalkan" else "Dilewati"
                    )
                }
                return
            }

            val canRetry = attempt <= maxRetries && UrlHelper.isRetryableError(lastError)
            if (canRetry) {
                val waitSec = if (item.platform == Platform.INSTAGRAM) attempt * 8 else attempt * 4
                for (rem in waitSec downTo 1) {
                    if (cancelAllRequested || skipCurrentRequested) break
                    val note = "Error sementara, ulang otomatis dalam $rem dtk (${attempt}/$maxRetries)"
                    DownloadStateHolder.updateItem(item.id) {
                        it.copy(status = QueueStatus.RETRYING, detail = note)
                    }
                    DownloadStateHolder.setRunning(true, header, note, 0)
                    updateNotification(header, note, 0, indeterminate = true)
                    delay(1000L)
                }
            } else {
                break
            }
        }

        val friendly = UrlHelper.formatFriendlyError(lastError, item.platform)
        DownloadStateHolder.updateItem(item.id) {
            it.copy(status = QueueStatus.FAILED, progress = 0, detail = friendly)
        }
        DownloadStateHolder.showMessage("${item.platform.displayName}: $friendly", isError = true)
    }

    private data class ExecOutcome(
        val errorMessage: String? = null,
        val isPhotoFallbackNeeded: Boolean = false
    )

    private fun executeYtDlpDownload(item: QueueItem, header: String, jobDir: File): ExecOutcome {
        val processId = "dl_${item.id}_${System.currentTimeMillis()}"
        currentProcessId = processId

        val request = YoutubeDLRequest(item.url).apply {
            addOption("-o", File(jobDir, "${item.platform.shortPrefix}_%(id)s_%(autonumber)02d.%(ext)s").absolutePath)
            // Kualitas tertinggi tanpa batas resolusi (video vertikal 1080x1920/2K/4K ikut terambil)
            addOption("-f", "bv*+ba[ext=m4a]/bv*+ba/b")
            addOption("-S", "res,fps,br,ext:mp4:m4a")
            addOption("--merge-output-format", "mp4")
            addOption("--yes-playlist")
            addOption("--restrict-filenames")
            addOption("--no-warnings")
            addOption("--no-mtime")
            addOption("--newline")
            addOption("--socket-timeout", "25")
            addOption("--retries", "2")
            if (AppPrefs.hasCookies(applicationContext)) {
                addOption("--cookies", AppPrefs.getCookiesFile(applicationContext).absolutePath)
            }
        }

        var lastUiUpdateMs = 0L
        return try {
            YoutubeDL.getInstance().execute(request, processId) { progress, etaSec, _ ->
                val pct = progress.toInt().coerceIn(0, 100)
                val now = System.currentTimeMillis()
                if (now - lastUiUpdateMs >= 350L || pct == 100) {
                    lastUiUpdateMs = now
                    val detail = if (etaSec > 0) "$pct% · Sisa ~${etaSec} dtk" else "$pct%"
                    DownloadStateHolder.updateItem(item.id) {
                        it.copy(status = QueueStatus.DOWNLOADING, progress = pct, detail = detail)
                    }
                    DownloadStateHolder.setRunning(true, header, detail, pct)
                    updateNotification(header, detail, pct, indeterminate = pct <= 0)
                }
            }
            ExecOutcome()
        } catch (e: YoutubeDL.CanceledException) {
            throw e
        } catch (e: Throwable) {
            val msg = e.message ?: "Error yt-dlp tidak diketahui"
            ExecOutcome(
                errorMessage = msg,
                isPhotoFallbackNeeded = UrlHelper.isLikelyPhotoOnlyError(msg)
            )
        }
    }

    private fun tryDownloadImagesFallback(item: QueueItem, jobDir: File): Int {
        val processId = "meta_${item.id}_${System.currentTimeMillis()}"
        currentProcessId = processId

        val cookiesFile = AppPrefs.getCookiesFile(applicationContext)
        val hasCookies = AppPrefs.hasCookies(applicationContext)

        val request = YoutubeDLRequest(item.url).apply {
            addOption("--dump-single-json")
            addOption("--ignore-no-formats-error")
            addOption("--no-download")
            addOption("--no-warnings")
            addOption("--socket-timeout", "25")
            if (hasCookies) {
                addOption("--cookies", cookiesFile.absolutePath)
            }
        }

        val jsonText = runCatching {
            YoutubeDL.getInstance().execute(request, processId, null).out
        }.getOrNull().orEmpty().trim()

        if (jsonText.isBlank()) return 0

        val urls = extractImageUrlsFromJson(jsonText)
        if (urls.isEmpty()) return 0

        var saved = 0
        val baseId = System.currentTimeMillis()
        urls.forEachIndexed { idx, imgUrl ->
            if (cancelAllRequested || skipCurrentRequested) return saved
            val ext = guessImageExt(imgUrl)
            val dest = File(jobDir, "${item.platform.shortPrefix}_img_${baseId}_${idx + 1}.$ext")
            val ok = downloadBinary(imgUrl, dest, if (hasCookies) cookiesFile else null)
            if (ok && dest.length() > 0L) saved++
        }
        return saved
    }

    private fun extractImageUrlsFromJson(jsonText: String): List<String> {
        val found = linkedSetOf<String>()
        runCatching {
            val root = JSONObject(jsonText)
            val entries: JSONArray? = root.optJSONArray("entries")
            if (entries != null && entries.length() > 0) {
                for (i in 0 until entries.length()) {
                    entries.optJSONObject(i)?.let { pickBestImageUrl(it)?.let(found::add) }
                }
            } else {
                pickBestImageUrl(root)?.let(found::add)
            }
        }
        return found.toList()
    }

    private fun pickBestImageUrl(obj: JSONObject): String? {
        val ext = obj.optString("ext").lowercase()
        val directUrl = obj.optString("url")
        if (directUrl.startsWith("http") && ext in setOf("jpg", "jpeg", "png", "webp")) {
            return directUrl
        }
        val thumbs = obj.optJSONArray("thumbnails") ?: return null
        var bestUrl: String? = null
        var bestArea = -1L
        for (i in 0 until thumbs.length()) {
            val t = thumbs.optJSONObject(i) ?: continue
            val u = t.optString("url")
            if (!u.startsWith("http")) continue
            val area = t.optLong("width", 0L) * t.optLong("height", 0L)
            if (area >= bestArea) {
                bestArea = area
                bestUrl = u
            }
        }
        return bestUrl
    }

    private fun guessImageExt(url: String): String {
        val clean = url.substringBefore('?').lowercase()
        return when {
            clean.endsWith(".png") -> "png"
            clean.endsWith(".webp") -> "webp"
            else -> "jpg"
        }
    }

    private fun downloadBinary(urlStr: String, target: File, cookiesFile: File?): Boolean {
        return runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20000
                readTimeout = 25000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
                cookiesFile?.let { file ->
                    AppPrefs.buildCookieHeaderForUrl(file, urlStr)?.let { header ->
                        setRequestProperty("Cookie", header)
                    }
                }
            }
            activeHttpConn = conn
            if (conn.responseCode in 200..299) {
                conn.inputStream.use { input ->
                    target.outputStream().use { out -> input.copyTo(out) }
                }
                true
            } else {
                false
            }
        }.getOrDefault(false).also {
            runCatching { activeHttpConn?.disconnect() }
            activeHttpConn = null
        }
    }

    private fun saveFilesToMediaStore(files: List<File>, platform: Platform): Int {
        var count = 0
        files.forEach { f ->
            if (MediaStoreHelper.saveToPublicFolder(applicationContext, f, platform) != null) {
                count++
            }
        }
        return count
    }

    private fun startForegroundSafe(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(title: String, text: String, progress: Int, indeterminate: Boolean) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(title, text, progress, indeterminate))
    }

    private fun buildNotification(
        title: String,
        text: String,
        progress: Int,
        indeterminate: Boolean = true
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            10,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val skipIntent = Intent(this, DownloadService::class.java).apply { action = ACTION_SKIP }
        val skipPending = PendingIntent.getService(
            this,
            11,
            skipIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, DownloadService::class.java).apply { action = ACTION_CANCEL }
        val cancelPending = PendingIntent.getService(
            this,
            12,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, DownloaderApp.CHANNEL_DOWNLOAD)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .setProgress(100, progress, indeterminate)
            .addAction(0, "Lewati", skipPending)
            .addAction(0, "Batal", cancelPending)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 4102
        private const val ACTION_START = "com.downloaderfree.local.action.START"
        private const val ACTION_SKIP = "com.downloaderfree.local.action.SKIP"
        private const val ACTION_CANCEL = "com.downloaderfree.local.action.CANCEL"

        fun startOrResume(context: Context) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun sendSkip(context: Context) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_SKIP
            }
            context.startService(intent)
        }

        fun sendCancel(context: Context) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_CANCEL
            }
            context.startService(intent)
        }
    }
}
