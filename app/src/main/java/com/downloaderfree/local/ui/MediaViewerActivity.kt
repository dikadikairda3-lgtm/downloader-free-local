package com.downloaderfree.local.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import coil.load
import com.downloaderfree.local.DownloaderApp
import com.downloaderfree.local.R
import com.downloaderfree.local.data.MediaItem
import com.downloaderfree.local.databinding.ActivityMediaViewerBinding
import com.downloaderfree.local.util.MediaStoreHelper
import java.util.Locale

class MediaViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMediaViewerBinding
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var mediaUri: Uri
    private var mediaName: String = ""
    private var mediaMime: String = "video/mp4"
    private var isVideo: Boolean = true

    private var mediaPlayer: MediaPlayer? = null
    private var durationMs: Int = 0
    private var savedPositionMs: Int = 0
    private var isPrepared: Boolean = false
    private var isSeeking: Boolean = false
    private var isLooping: Boolean = true
    private var controlsVisible: Boolean = true
    private var shouldResumePlaying: Boolean = true
    private var hasPlaybackError: Boolean = false

    private var photoScale: Float = 1f

    private val progressRunnable = object : Runnable {
        override fun run() {
            if (isVideo && isPrepared && !isSeeking && !isFinishing && !isDestroyed) {
                val pos = runCatching { binding.videoView.currentPosition }.getOrDefault(0)
                binding.seekBar.progress = pos.coerceIn(0, durationMs.coerceAtLeast(1))
                binding.tvCurrentTime.text = formatTime(pos)
                if (runCatching { binding.videoView.isPlaying }.getOrDefault(false)) {
                    handler.postDelayed(this, 250L)
                }
            }
        }
    }

    private val hideControlsRunnable = Runnable {
        if (isVideo && !isSeeking && !hasPlaybackError && runCatching { binding.videoView.isPlaying }.getOrDefault(false)) {
            setControlsVisible(false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMediaViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val uriStr = intent.getStringExtra(EXTRA_URI).orEmpty()
        if (uriStr.isBlank()) {
            finish()
            return
        }
        mediaUri = Uri.parse(uriStr)
        mediaName = intent.getStringExtra(EXTRA_NAME).orEmpty().ifBlank { "Media" }
        mediaMime = intent.getStringExtra(EXTRA_MIME).orEmpty().ifBlank {
            if (intent.getBooleanExtra(EXTRA_IS_VIDEO, true)) "video/mp4" else "image/jpeg"
        }
        isVideo = intent.getBooleanExtra(EXTRA_IS_VIDEO, true)
        val meta = intent.getStringExtra(EXTRA_META).orEmpty()

        setupSystemBars()
        applyEdgeToEdgeInsets()

        binding.tvTitle.text = mediaName
        binding.tvSubtitle.text = meta
        binding.btnClose.setOnClickListener { finish() }
        binding.btnShare.setOnClickListener { shareCurrentMedia() }
        binding.btnOpenExternal.setOnClickListener { openWithExternalApp() }

        if (isVideo) {
            setupVideoPlayer()
        } else {
            setupPhotoViewer()
        }
    }

    @Suppress("DEPRECATION")
    private fun setupSystemBars() {
        window.statusBarColor = 0xFF0D0A12.toInt()
        window.navigationBarColor = 0xFF0D0A12.toInt()
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    private fun applyEdgeToEdgeInsets() {
        val baseTopPad = binding.topBar.paddingTop
        val baseTopLeft = binding.topBar.paddingLeft
        val baseTopRight = binding.topBar.paddingRight
        val baseBotPad = binding.bottomBar.paddingBottom
        val baseBotLeft = binding.bottomBar.paddingLeft
        val baseBotRight = binding.bottomBar.paddingRight

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootViewer) { _, insets ->
            val topSys = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val botSys = insets.getInsets(
                WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.topBar.setPadding(
                baseTopLeft + topSys.left,
                baseTopPad + topSys.top,
                baseTopRight + topSys.right,
                binding.topBar.paddingBottom
            )
            binding.bottomBar.setPadding(
                baseBotLeft + botSys.left,
                binding.bottomBar.paddingTop,
                baseBotRight + botSys.right,
                baseBotPad + botSys.bottom
            )
            insets
        }
    }

    private fun setupVideoPlayer() {
        binding.ivPhoto.visibility = View.GONE
        binding.videoView.visibility = View.VISIBLE
        binding.bottomBar.visibility = View.VISIBLE
        binding.btnCenterPlay.visibility = View.VISIBLE
        binding.pbBuffering.visibility = View.VISIBLE

        updateLoopButton()

        binding.touchOverlay.setOnClickListener {
            if (!hasPlaybackError) {
                setControlsVisible(!controlsVisible)
                if (controlsVisible) scheduleAutoHide()
            }
        }

        binding.btnPlayPause.setOnClickListener { togglePlayPause() }
        binding.btnCenterPlay.setOnClickListener { togglePlayPause() }

        binding.btnBack5.setOnClickListener { seekBy(-5000) }
        binding.btnForward5.setOnClickListener { seekBy(5000) }

        binding.btnLoop.setOnClickListener {
            isLooping = !isLooping
            runCatching { mediaPlayer?.isLooping = isLooping }
            updateLoopButton()
            scheduleAutoHide()
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeeking = true
                handler.removeCallbacks(hideControlsRunnable)
            }

            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.tvCurrentTime.text = formatTime(progress)
                }
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val target = seekBar?.progress ?: 0
                if (isPrepared) {
                    runCatching { binding.videoView.seekTo(target) }
                    savedPositionMs = target
                }
                isSeeking = false
                if (runCatching { binding.videoView.isPlaying }.getOrDefault(false)) {
                    handler.removeCallbacks(progressRunnable)
                    handler.post(progressRunnable)
                    scheduleAutoHide()
                }
            }
        })

        binding.videoView.setOnPreparedListener { mp ->
            if (isFinishing || isDestroyed) return@setOnPreparedListener
            mediaPlayer = mp
            isPrepared = true
            hasPlaybackError = false
            binding.pbBuffering.visibility = View.GONE
            binding.layoutError.visibility = View.GONE

            mp.isLooping = isLooping
            mp.setOnInfoListener { _, what, _ ->
                when (what) {
                    MediaPlayer.MEDIA_INFO_BUFFERING_START -> binding.pbBuffering.visibility = View.VISIBLE
                    MediaPlayer.MEDIA_INFO_BUFFERING_END,
                    MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> binding.pbBuffering.visibility = View.GONE
                }
                false
            }

            durationMs = mp.duration.coerceAtLeast(0)
            binding.seekBar.max = durationMs.coerceAtLeast(1)
            binding.tvTotalTime.text = formatTime(durationMs)

            if (savedPositionMs in 1 until durationMs) {
                runCatching { binding.videoView.seekTo(savedPositionMs) }
            }

            if (shouldResumePlaying) {
                binding.videoView.start()
                updatePlayIcons(playing = true)
                handler.removeCallbacks(progressRunnable)
                handler.post(progressRunnable)
                scheduleAutoHide()
            } else {
                updatePlayIcons(playing = false)
            }
        }

        binding.videoView.setOnCompletionListener {
            if (isLooping && isPrepared) {
                runCatching {
                    binding.videoView.seekTo(0)
                    binding.videoView.start()
                }
                updatePlayIcons(playing = true)
                handler.removeCallbacks(progressRunnable)
                handler.post(progressRunnable)
            } else {
                handler.removeCallbacks(progressRunnable)
                handler.removeCallbacks(hideControlsRunnable)
                binding.seekBar.progress = durationMs
                binding.tvCurrentTime.text = formatTime(durationMs)
                updatePlayIcons(playing = false)
                setControlsVisible(true)
            }
        }

        binding.videoView.setOnErrorListener { _, _, _ ->
            hasPlaybackError = true
            isPrepared = false
            handler.removeCallbacks(progressRunnable)
            handler.removeCallbacks(hideControlsRunnable)
            binding.pbBuffering.visibility = View.GONE
            binding.btnCenterPlay.visibility = View.GONE
            binding.bottomBar.visibility = View.GONE
            binding.topBar.visibility = View.VISIBLE
            binding.tvError.text = "Video tidak bisa diputar di pemutar bawaan (format atau codec mungkin tidak didukung)."
            binding.layoutError.visibility = View.VISIBLE
            true
        }

        binding.videoView.setVideoURI(mediaUri)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPhotoViewer() {
        binding.videoView.visibility = View.GONE
        binding.bottomBar.visibility = View.GONE
        binding.btnCenterPlay.visibility = View.GONE
        binding.pbBuffering.visibility = View.GONE
        binding.ivPhoto.visibility = View.VISIBLE

        val app = application as DownloaderApp
        binding.ivPhoto.load(mediaUri, app.imageLoader) {
            listener(
                onError = { _, _ ->
                    binding.tvError.text = "Foto gagal dimuat."
                    binding.layoutError.visibility = View.VISIBLE
                }
            )
        }

        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    photoScale = (photoScale * detector.scaleFactor).coerceIn(1f, 4f)
                    binding.ivPhoto.scaleX = photoScale
                    binding.ivPhoto.scaleY = photoScale
                    clampPhotoTranslation()
                    return true
                }
            }
        )

        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    controlsVisible = !controlsVisible
                    binding.topBar.visibility = if (controlsVisible) View.VISIBLE else View.GONE
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    photoScale = if (photoScale > 1.2f) 1f else 2.2f
                    binding.ivPhoto.scaleX = photoScale
                    binding.ivPhoto.scaleY = photoScale
                    clampPhotoTranslation()
                    return true
                }

                override fun onScroll(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    distanceX: Float,
                    distanceY: Float
                ): Boolean {
                    if (photoScale <= 1.01f) return false
                    binding.ivPhoto.translationX -= distanceX
                    binding.ivPhoto.translationY -= distanceY
                    clampPhotoTranslation()
                    return true
                }
            }
        )

        binding.touchOverlay.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)
            true
        }
    }

    private fun clampPhotoTranslation() {
        if (photoScale <= 1.01f) {
            binding.ivPhoto.translationX = 0f
            binding.ivPhoto.translationY = 0f
            return
        }
        val maxX = ((binding.ivPhoto.width * (photoScale - 1f)) / 2f).coerceAtLeast(0f)
        val maxY = ((binding.ivPhoto.height * (photoScale - 1f)) / 2f).coerceAtLeast(0f)
        binding.ivPhoto.translationX = binding.ivPhoto.translationX.coerceIn(-maxX, maxX)
        binding.ivPhoto.translationY = binding.ivPhoto.translationY.coerceIn(-maxY, maxY)
    }

    private fun togglePlayPause() {
        if (!isPrepared || hasPlaybackError) return
        val currentlyPlaying = runCatching { binding.videoView.isPlaying }.getOrDefault(false)
        if (currentlyPlaying) {
            binding.videoView.pause()
            savedPositionMs = runCatching { binding.videoView.currentPosition }.getOrDefault(savedPositionMs)
            shouldResumePlaying = false
            handler.removeCallbacks(progressRunnable)
            handler.removeCallbacks(hideControlsRunnable)
            updatePlayIcons(playing = false)
            setControlsVisible(true)
        } else {
            val pos = runCatching { binding.videoView.currentPosition }.getOrDefault(0)
            if (durationMs > 0 && pos >= durationMs - 150) {
                binding.videoView.seekTo(0)
            }
            binding.videoView.start()
            shouldResumePlaying = true
            updatePlayIcons(playing = true)
            handler.removeCallbacks(progressRunnable)
            handler.post(progressRunnable)
            scheduleAutoHide()
        }
    }

    private fun seekBy(deltaMs: Int) {
        if (!isPrepared || durationMs <= 0) return
        val current = runCatching { binding.videoView.currentPosition }.getOrDefault(0)
        val target = (current + deltaMs).coerceIn(0, durationMs)
        binding.videoView.seekTo(target)
        savedPositionMs = target
        binding.seekBar.progress = target
        binding.tvCurrentTime.text = formatTime(target)
        scheduleAutoHide()
    }

    private fun updatePlayIcons(playing: Boolean) {
        val iconRes = if (playing) R.drawable.ic_pause else R.drawable.ic_play
        val desc = if (playing) "Jeda" else "Putar"
        binding.btnPlayPause.setIconResource(iconRes)
        binding.btnCenterPlay.setIconResource(iconRes)
        binding.btnPlayPause.contentDescription = desc
        binding.btnCenterPlay.contentDescription = desc
    }

    private fun updateLoopButton() {
        binding.btnLoop.text = if (isLooping) "Ulang: Aktif" else "Ulang: Mati"
        binding.btnLoop.setTextColor(if (isLooping) 0xFFD0BCFF.toInt() else 0xFFC9C0D6.toInt())
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        val vis = if (visible) View.VISIBLE else View.GONE
        binding.topBar.visibility = vis
        if (isVideo && !hasPlaybackError) {
            binding.bottomBar.visibility = vis
            binding.btnCenterPlay.visibility = vis
        }
    }

    private fun scheduleAutoHide() {
        handler.removeCallbacks(hideControlsRunnable)
        handler.postDelayed(hideControlsRunnable, 3500L)
    }

    private fun shareCurrentMedia() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mediaMime
            putExtra(Intent.EXTRA_STREAM, mediaUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, "Bagikan media")) }
    }

    private fun openWithExternalApp() {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(mediaUri, mediaMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(intent) }
    }

    private fun formatTime(ms: Int): String {
        if (ms <= 0) return "0:00"
        val totalSec = ms / 1000
        val sec = totalSec % 60
        val min = (totalSec / 60) % 60
        val hrs = totalSec / 3600
        return if (hrs > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hrs, min, sec)
        } else {
            String.format(Locale.US, "%d:%02d", min, sec)
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(progressRunnable)
        handler.removeCallbacks(hideControlsRunnable)
        if (isVideo && isPrepared) {
            shouldResumePlaying = runCatching { binding.videoView.isPlaying }.getOrDefault(false)
            savedPositionMs = runCatching { binding.videoView.currentPosition }.getOrDefault(savedPositionMs)
            runCatching { binding.videoView.pause() }
            updatePlayIcons(playing = false)
        }
    }

    override fun onResume() {
        super.onResume()
        if (isVideo && isPrepared && !hasPlaybackError) {
            runCatching { binding.videoView.seekTo(savedPositionMs) }
            if (shouldResumePlaying) {
                runCatching { binding.videoView.start() }
                updatePlayIcons(playing = true)
                handler.post(progressRunnable)
                scheduleAutoHide()
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        mediaPlayer = null
        runCatching { binding.videoView.stopPlayback() }
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_URI = "extra_uri"
        private const val EXTRA_NAME = "extra_name"
        private const val EXTRA_IS_VIDEO = "extra_is_video"
        private const val EXTRA_MIME = "extra_mime"
        private const val EXTRA_META = "extra_meta"

        fun createIntent(context: Context, item: MediaItem): Intent {
            val sizeText = MediaStoreHelper.formatFileSize(item.sizeBytes)
            val kind = if (item.isVideo) "Video" else "Foto"
            return Intent(context, MediaViewerActivity::class.java).apply {
                putExtra(EXTRA_URI, item.uri.toString())
                putExtra(EXTRA_NAME, item.displayName)
                putExtra(EXTRA_IS_VIDEO, item.isVideo)
                putExtra(EXTRA_MIME, item.mimeType)
                putExtra(EXTRA_META, "${item.platform.displayName} • $kind • $sizeText")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }
}
