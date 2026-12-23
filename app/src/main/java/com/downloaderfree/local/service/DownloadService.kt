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
import java.net.URLEncoder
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
                } else if (item.platform == Platform.INSTAGRAM && !cancelAllRequested && !skipCurrentRequested) {
                    // Jalur cadangan Instagram tanpa login (embed -> preview -> guest GraphQL)
                    DownloadStateHolder.setRunning(true, header, "Mencoba jalur tanpa login IG…", 0)
                    updateNotification(header, "Mencoba jalur tanpa login IG…", 0, indeterminate = true)
                    val igFallbackCount = tryInstagramCookielessFallback(item, jobDir)
                    if (igFallbackCount > 0) {
                        val mediaFiles = jobDir.listFiles().orEmpty()
                            .filter { it.isFile && MediaStoreHelper.isMediaFile(it) && it.length() > 0L }
                        val savedCount = saveFilesToMediaStore(mediaFiles, item.platform)
                        if (savedCount > 0) {
                            val hasVideo = mediaFiles.any { MediaStoreHelper.isVideoFile(it) }
                            val kind = if (hasVideo) "file" else "foto"
                            DownloadStateHolder.updateItem(item.id) {
                                it.copy(
                                    status = QueueStatus.DONE,
                                    progress = 100,
                                    savedFiles = savedCount,
                                    detail = "Tersimpan $savedCount $kind (tanpa login)"
                                )
                            }
                            DownloadStateHolder.notifyMediaChanged()
                            return
                        }
                    }

                    if (outcome.isPhotoFallbackNeeded || outcome.errorMessage.isNullOrBlank()) {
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
                    }
                    lastError = outcome.errorMessage ?: "Tidak ada media yang berhasil diunduh."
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

    // =====================================================================
    // Fallback Instagram Tanpa Login / Tanpa Cookie Akun
    // 1) Embed captioned / embed  2) OpenGraph preview  3) Guest GraphQL
    // =====================================================================

    private fun tryInstagramCookielessFallback(item: QueueItem, jobDir: File): Int {
        val shortcode = extractInstagramShortcode(item.url) ?: return 0
        val foundVideos = linkedSetOf<String>()
        val foundImages = linkedSetOf<String>()
        var guestCookieHeader: String? = null

        // Jalur 1: halaman embed Instagram
        val embedUrls = listOf(
            "https://www.instagram.com/reel/$shortcode/embed/captioned/",
            "https://www.instagram.com/p/$shortcode/embed/captioned/",
            "https://www.instagram.com/p/$shortcode/embed/"
        )
        for (embedUrl in embedUrls) {
            if (cancelAllRequested || skipCurrentRequested) return 0
            val html = httpGetText(
                urlStr = embedUrl,
                userAgent = DESKTOP_UA,
                referer = "https://www.instagram.com/"
            ) ?: continue
            foundVideos.addAll(extractVideoUrlsFromHtml(html))
            foundImages.addAll(extractImageUrlsFromHtml(html))
            if (foundVideos.isNotEmpty()) break
        }

        // Jalur 2: meta og:video via UA preview
        if (foundVideos.isEmpty() && !cancelAllRequested && !skipCurrentRequested) {
            val previewHtml = httpGetText(
                urlStr = "https://www.instagram.com/p/$shortcode/",
                userAgent = PREVIEW_UA,
                referer = "https://www.instagram.com/"
            )
            if (!previewHtml.isNullOrBlank()) {
                foundVideos.addAll(extractVideoUrlsFromHtml(previewHtml))
            }
        }

        // Jalur 3: sesi tamu (guest csrftoken) + GraphQL publik
        if (foundVideos.isEmpty() && !cancelAllRequested && !skipCurrentRequested) {
            val guestCookies = fetchInstagramGuestCookies(shortcode)
            if (guestCookies.isNotEmpty()) {
                guestCookieHeader = guestCookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
                val (gqlVideos, gqlImages) = tryInstagramGraphQl(shortcode, guestCookies)
                foundVideos.addAll(gqlVideos)
                foundImages.addAll(gqlImages)
            }
        }

        // Prioritaskan mengunduh video terlebih dahulu
        var saved = 0
        foundVideos.forEachIndexed { idx, videoUrl ->
            if (cancelAllRequested || skipCurrentRequested) return saved
            val num = (idx + 1).toString().padStart(2, '0')
            val dest = File(jobDir, "IG_${shortcode}_$num.mp4")
            val ok = downloadBinary(
                urlStr = videoUrl,
                target = dest,
                cookiesFile = null,
                referer = "https://www.instagram.com/",
                extraCookieHeader = guestCookieHeader
            )
            if (ok && dest.length() > 10_000L) {
                saved++
            } else {
                runCatching { dest.delete() }
            }
        }
        if (saved > 0) return saved

        // Jika tidak ada video, simpan foto (carousel / postingan foto)
        foundImages.forEachIndexed { idx, imgUrl ->
            if (cancelAllRequested || skipCurrentRequested) return saved
            val ext = guessImageExt(imgUrl)
            val num = (idx + 1).toString().padStart(2, '0')
            val dest = File(jobDir, "IG_${shortcode}_img_$num.$ext")
            val ok = downloadBinary(
                urlStr = imgUrl,
                target = dest,
                cookiesFile = null,
                referer = "https://www.instagram.com/",
                extraCookieHeader = guestCookieHeader
            )
            if (ok && dest.length() > 5_000L) {
                saved++
            } else {
                runCatching { dest.delete() }
            }
        }
        return saved
    }

    private fun extractInstagramShortcode(url: String): String? {
        val regex = Regex(
            "instagram\\.com/(?:[^/]+/)?(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)",
            RegexOption.IGNORE_CASE
        )
        return regex.find(url)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    private fun extractVideoUrlsFromHtml(html: String): List<String> {
        val searchable = html.replace("\\\\\"", "\"").replace("\\\"", "\"")
        val urls = linkedSetOf<String>()
        val patterns = listOf(
            Regex("\"video_url\"\\s*:\\s*\"([^\"]+)\""),
            Regex("\"playback_url\"\\s*:\\s*\"([^\"]+)\""),
            Regex("<video[^>]+src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE),
            Regex("<meta[^>]+property=[\"']og:video(?::secure_url)?[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE),
            Regex("<meta[^>]+content=[\"']([^\"']+)[\"'][^>]+property=[\"']og:video(?::secure_url)?[\"']", RegexOption.IGNORE_CASE)
        )
        patterns.forEach { regex ->
            regex.findAll(searchable).forEach { match ->
                val cleaned = unescapeMediaUrl(match.groupValues.getOrNull(1).orEmpty())
                if (cleaned.startsWith("http") && !cleaned.contains("blob:", ignoreCase = true)) {
                    urls.add(cleaned)
                }
            }
        }
        return urls.toList()
    }

    private fun extractImageUrlsFromHtml(html: String): List<String> {
        val searchable = html.replace("\\\\\"", "\"").replace("\\\"", "\"")
        val urls = linkedSetOf<String>()

        val displayRegex = Regex("\"display_url\"\\s*:\\s*\"([^\"]+)\"")
        displayRegex.findAll(searchable).forEach { match ->
            val cleaned = unescapeMediaUrl(match.groupValues.getOrNull(1).orEmpty())
            if (cleaned.startsWith("http") && !cleaned.contains("/s150x150/")) {
                urls.add(cleaned)
            }
        }

        val imgTagRegex = Regex("<img[^>]*EmbeddedMediaImage[^>]*>", RegexOption.IGNORE_CASE)
        val srcRegex = Regex("src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
        imgTagRegex.findAll(searchable).forEach { tagMatch ->
            val src = srcRegex.find(tagMatch.value)?.groupValues?.getOrNull(1).orEmpty()
            val cleaned = unescapeMediaUrl(src)
            if (cleaned.startsWith("http") && !cleaned.contains("/s150x150/")) {
                urls.add(cleaned)
            }
        }
        return urls.toList()
    }

    private fun unescapeMediaUrl(raw: String): String {
        return raw
            .replace("\\\\u0026", "&")
            .replace("\\u0026", "&")
            .replace("\\\\u002F", "/")
            .replace("\\u002F", "/")
            .replace("\\\\u002f", "/")
            .replace("\\u002f", "/")
            .replace("\\\\u003D", "=")
            .replace("\\u003D", "=")
            .replace("\\\\u003d", "=")
            .replace("\\u003d", "=")
            .replace("\\\\u0025", "%")
            .replace("\\u0025", "%")
            .replace("\\\\/", "/")
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .replace("&#x26;", "&")
            .replace("&#038;", "&")
            .trim()
    }

    private fun fetchInstagramGuestCookies(shortcode: String): Map<String, String> {
        val cookies = linkedMapOf<String, String>()
        val targets = listOf(
            "https://www.instagram.com/reel/$shortcode/",
            "https://www.instagram.com/"
        )
        for (target in targets) {
            if (cancelAllRequested || skipCurrentRequested) break
            var conn: HttpURLConnection? = null
            runCatching {
                conn = (URL(target).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 15000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", DESKTOP_UA)
                    setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                }
                activeHttpConn = conn
                conn!!.responseCode
                conn!!.headerFields.forEach { (key, values) ->
                    if (key != null && key.equals("Set-Cookie", ignoreCase = true)) {
                        values.forEach { cookieLine ->
                            val pair = cookieLine.substringBefore(';').trim()
                            val eq = pair.indexOf('=')
                            if (eq > 0) {
                                val name = pair.substring(0, eq).trim()
                                val value = pair.substring(eq + 1).trim()
                                if (name.isNotEmpty() && value.isNotEmpty()) {
                                    cookies[name] = value
                                }
                            }
                        }
                    }
                }
            }
            runCatching { conn?.disconnect() }
            activeHttpConn = null
            if (cookies.containsKey("csrftoken")) break
        }
        return cookies
    }

    private fun tryInstagramGraphQl(
        shortcode: String,
        guestCookies: Map<String, String>
    ): Pair<List<String>, List<String>> {
        val csrfToken = guestCookies["csrftoken"] ?: return emptyList<String>() to emptyList<String>()
        val cookieHeader = guestCookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val videos = linkedSetOf<String>()
        val images = linkedSetOf<String>()

        val variables = JSONObject().apply {
            put("shortcode", shortcode)
            put("fetch_tagged_user_count", JSONObject.NULL)
            put("hoisted_comment_id", JSONObject.NULL)
            put("hoisted_reply_id", JSONObject.NULL)
        }.toString()

        val docIds = listOf("8845758582119845", "10015901848480474")
        val headers = mapOf(
            "User-Agent" to DESKTOP_UA,
            "Accept" to "*/*",
            "Accept-Language" to "en-US,en;q=0.9",
            "Content-Type" to "application/x-www-form-urlencoded",
            "X-IG-App-ID" to "936619743392459",
            "X-CSRFToken" to csrfToken,
            "X-ASBD-ID" to "129477",
            "X-Requested-With" to "XMLHttpRequest",
            "Origin" to "https://www.instagram.com",
            "Referer" to "https://www.instagram.com/reel/$shortcode/",
            "Cookie" to cookieHeader
        )

        for (docId in docIds) {
            if (cancelAllRequested || skipCurrentRequested) break
            val body = "variables=${URLEncoder.encode(variables, "UTF-8")}&doc_id=$docId"
            val resp = httpPostFormText("https://www.instagram.com/graphql/query", body, headers)
                ?: continue
            runCatching {
                val data = JSONObject(resp).optJSONObject("data") ?: return@runCatching
                val media = data.optJSONObject("xdt_shortcode_media")
                    ?: data.optJSONObject("shortcode_media")
                    ?: return@runCatching
                extractMediaFromGraphNode(media, videos, images)
            }
            if (videos.isNotEmpty() || images.isNotEmpty()) break
        }
        return videos.toList() to images.toList()
    }

    private fun extractMediaFromGraphNode(
        node: JSONObject,
        videos: MutableSet<String>,
        images: MutableSet<String>
    ) {
        val sidecarEdges = node.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")
        if (sidecarEdges != null && sidecarEdges.length() > 0) {
            for (i in 0 until sidecarEdges.length()) {
                val child = sidecarEdges.optJSONObject(i)?.optJSONObject("node") ?: continue
                extractSingleGraphItem(child, videos, images)
            }
            return
        }
        extractSingleGraphItem(node, videos, images)
    }

    private fun extractSingleGraphItem(
        item: JSONObject,
        videos: MutableSet<String>,
        images: MutableSet<String>
    ) {
        val isVideo = item.optBoolean("is_video", false)
        val videoUrl = item.optString("video_url")
        if (videoUrl.startsWith("http")) {
            videos.add(unescapeMediaUrl(videoUrl))
            return
        }
        val videoVersions = item.optJSONArray("video_versions")
        if (videoVersions != null && videoVersions.length() > 0) {
            var bestUrl: String? = null
            var bestArea = -1L
            for (i in 0 until videoVersions.length()) {
                val v = videoVersions.optJSONObject(i) ?: continue
                val u = v.optString("url")
                if (!u.startsWith("http")) continue
                val area = v.optLong("width", 0L) * v.optLong("height", 0L)
                if (area >= bestArea) {
                    bestArea = area
                    bestUrl = u
                }
            }
            if (bestUrl != null) {
                videos.add(unescapeMediaUrl(bestUrl))
                return
            }
        }
        if (!isVideo) {
            val displayUrl = item.optString("display_url")
            if (displayUrl.startsWith("http")) {
                images.add(unescapeMediaUrl(displayUrl))
            }
        }
    }

    private fun httpGetText(
        urlStr: String,
        userAgent: String,
        referer: String? = null,
        cookieHeader: String? = null
    ): String? {
        var conn: HttpURLConnection? = null
        return runCatching {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 20000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                referer?.let { setRequestProperty("Referer", it) }
                cookieHeader?.let { setRequestProperty("Cookie", it) }
            }
            activeHttpConn = conn
            if (conn!!.responseCode in 200..299) {
                conn!!.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                null
            }
        }.getOrNull().also {
            runCatching { conn?.disconnect() }
            activeHttpConn = null
        }
    }

    private fun httpPostFormText(
        urlStr: String,
        formBody: String,
        headers: Map<String, String>
    ): String? {
        var conn: HttpURLConnection? = null
        return runCatching {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15000
                readTimeout = 20000
                instanceFollowRedirects = true
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            activeHttpConn = conn
            conn!!.outputStream.use { it.write(formBody.toByteArray(Charsets.UTF_8)) }
            if (conn!!.responseCode in 200..299) {
                conn!!.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                null
            }
        }.getOrNull().also {
            runCatching { conn?.disconnect() }
            activeHttpConn = null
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

    private fun downloadBinary(
        urlStr: String,
        target: File,
        cookiesFile: File?,
        referer: String? = null,
        extraCookieHeader: String? = null
    ): Boolean {
        return runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20000
                readTimeout = 25000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", DESKTOP_UA)
                referer?.let { setRequestProperty("Referer", it) }
                if (cookiesFile != null) {
                    AppPrefs.buildCookieHeaderForUrl(cookiesFile, urlStr)?.let { header ->
                        setRequestProperty("Cookie", header)
                    }
                } else if (!extraCookieHeader.isNullOrBlank()) {
                    setRequestProperty("Cookie", extraCookieHeader)
                }
            }
            activeHttpConn = conn
            if (conn.responseCode in 200..299 &&
                !conn.contentType.orEmpty().contains("text/html", ignoreCase = true)
            ) {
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

        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val PREVIEW_UA =
            "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)"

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
