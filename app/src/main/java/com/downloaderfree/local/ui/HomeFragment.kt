package com.downloaderfree.local.ui

import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.downloaderfree.local.BuildConfig
import com.downloaderfree.local.DownloaderApp
import com.downloaderfree.local.R
import com.downloaderfree.local.data.AppPrefs
import com.downloaderfree.local.data.DownloadStateHolder
import com.downloaderfree.local.data.QueueItem
import com.downloaderfree.local.data.QueueStatus
import com.downloaderfree.local.databinding.FragmentHomeBinding
import com.downloaderfree.local.service.DownloadService
import com.downloaderfree.local.util.UrlHelper
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private val queueAdapter = QueueAdapter()
    private var showAllQueue = false
    private var latestQueue: List<QueueItem> = emptyList()

    private val cookieFilePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            requireContext().contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.onSuccess { text ->
            if (text.isNullOrBlank()) {
                DownloadStateHolder.showMessage("File cookies kosong atau gagal dibaca.", isError = true)
            } else {
                saveCookiesText(text)
            }
        }.onFailure { err ->
            DownloadStateHolder.showMessage(
                "Gagal membaca file cookies: ${err.message ?: "error"}",
                isError = true
            )
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.tvVersion.text = "v${BuildConfig.VERSION_NAME}"

        binding.rvQueue.layoutManager = LinearLayoutManager(requireContext())
        binding.rvQueue.adapter = queueAdapter
        (binding.rvQueue.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false

        setupThemeToggle()
        setupCookiesSection()
        setupButtons()
        observeState()
    }

    private fun setupThemeToggle() {
        val checkedId = when (AppPrefs.getThemeMode(requireContext())) {
            AppPrefs.THEME_DARK -> R.id.btnThemeDark
            AppPrefs.THEME_LIGHT -> R.id.btnThemeLight
            else -> R.id.btnThemeSystem
        }
        binding.toggleTheme.check(checkedId)
        binding.toggleTheme.addOnButtonCheckedListener { _, id, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = when (id) {
                R.id.btnThemeDark -> AppPrefs.THEME_DARK
                R.id.btnThemeLight -> AppPrefs.THEME_LIGHT
                else -> AppPrefs.THEME_SYSTEM
            }
            if (mode != AppPrefs.getThemeMode(requireContext())) {
                AppPrefs.setThemeMode(requireContext(), mode)
            }
        }
    }

    private fun setupCookiesSection() {
        updateCookieStatusLabel()
        binding.btnImportCookies.setOnClickListener {
            cookieFilePicker.launch(arrayOf("text/*", "application/octet-stream"))
        }
        binding.btnSaveCookies.setOnClickListener {
            saveCookiesText(binding.etCookies.text?.toString().orEmpty())
        }
        binding.btnClearCookies.setOnClickListener {
            AppPrefs.clearCookies(requireContext())
            binding.etCookies.setText("")
            updateCookieStatusLabel()
            DownloadStateHolder.showMessage("Cookies tersimpan telah dihapus.", isError = false)
        }
    }

    private fun saveCookiesText(raw: String) {
        AppPrefs.saveNetscapeCookies(requireContext(), raw)
            .onSuccess { rows ->
                updateCookieStatusLabel()
                DownloadStateHolder.showMessage("Berhasil menyimpan $rows baris cookies Netscape.", isError = false)
            }
            .onFailure { err ->
                DownloadStateHolder.showMessage(err.message ?: "Cookies tidak valid.", isError = true)
            }
    }

    private fun updateCookieStatusLabel() {
        val count = AppPrefs.getSavedCookieCount(requireContext())
        binding.tvCookieStatus.text = if (count > 0) {
            "Aktif: $count baris cookies tersimpan."
        } else {
            "Belum ada cookies tersimpan."
        }
    }

    private fun readClipboardText(): String {
        val cb = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = cb?.primaryClip ?: return ""
        if (clip.itemCount == 0) return ""
        return clip.getItemAt(0).coerceToText(requireContext())?.toString().orEmpty().trim()
    }

    private fun setupButtons() {
        binding.btnToggleSettings.setOnClickListener {
            val isVisible = binding.cardSettings.visibility == View.VISIBLE
            binding.cardSettings.visibility = if (isVisible) View.GONE else View.VISIBLE
            binding.btnToggleSettings.text = if (isVisible) "Pengaturan" else "Tutup"
        }

        binding.btnDismissMessage.setOnClickListener {
            DownloadStateHolder.dismissMessage()
        }

        binding.tvQueueTitle.setOnClickListener {
            if (latestQueue.size > 1) {
                showAllQueue = !showAllQueue
                renderQueue(latestQueue)
            }
        }

        binding.btnStartDownload.setOnClickListener {
            val typedRaw = binding.etUrls.text?.toString().orEmpty().trim()
            val fromInput = typedRaw.isNotEmpty()
            val raw = if (fromInput) typedRaw else readClipboardText()

            if (raw.isBlank()) {
                DownloadStateHolder.showMessage(
                    "Clipboard kosong. Salin link Instagram, Facebook, atau TikTok dulu.",
                    isError = true
                )
                return@setOnClickListener
            }

            val (valid, unsupported) = UrlHelper.parseSupportedUrls(raw)
            if (valid.isEmpty()) {
                val errMsg = if (fromInput) {
                    "Link di kolom input bukan link Instagram, Facebook, atau TikTok yang valid."
                } else {
                    "Link di clipboard bukan link Instagram, Facebook, atau TikTok yang valid."
                }
                DownloadStateHolder.showMessage(errMsg, isError = true)
                return@setOnClickListener
            }

            if (!DownloadStateHolder.state.value.isRunning) {
                DownloadStateHolder.clearFinished()
                showAllQueue = false
            }

            DownloadStateHolder.enqueueUrls(valid)
            if (fromInput) {
                binding.etUrls.setText("")
            }

            val extra = if (unsupported.isNotEmpty()) {
                " (${unsupported.size} link lain diabaikan)."
            } else {
                "."
            }
            DownloadStateHolder.showMessage("${valid.size} link ditambahkan ke antrean$extra", isError = false)
            DownloadService.startOrResume(requireContext())
        }

        binding.btnSkip.setOnClickListener {
            DownloadService.sendSkip(requireContext())
        }

        binding.btnCancelAll.setOnClickListener {
            DownloadService.sendCancel(requireContext())
        }

        binding.btnClearFinished.setOnClickListener {
            showAllQueue = false
            DownloadStateHolder.clearFinished()
        }

        binding.btnUpdateYtDlp.setOnClickListener {
            updateYtDlpInApp()
        }
    }

    private fun updateYtDlpInApp() {
        binding.btnUpdateYtDlp.isEnabled = false
        binding.tvUpdateStatus.visibility = View.VISIBLE
        binding.tvUpdateStatus.text = "Memeriksa & memperbarui yt-dlp…"
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                DownloaderApp.ensureEngineReady(requireContext().applicationContext).getOrElse {
                    return@withContext Result.failure<String>(it)
                }
                runCatching {
                    val status = YoutubeDL.getInstance().updateYoutubeDL(
                        requireContext().applicationContext,
                        YoutubeDL.UpdateChannel.STABLE
                    )
                    val ver = YoutubeDL.getInstance().version(requireContext().applicationContext).orEmpty()
                    AppPrefs.setLastYtDlpVersion(requireContext().applicationContext, ver)
                    DownloadStateHolder.setEngineStatus("Siap · yt-dlp $ver", ready = true, version = ver)
                    when (status) {
                        YoutubeDL.UpdateStatus.DONE -> "yt-dlp berhasil diperbarui ke $ver."
                        YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp sudah versi terbaru ($ver)."
                        else -> "Status update: ${status?.name ?: "selesai"} ($ver)."
                    }
                }
            }
            if (_binding == null) return@launch
            binding.btnUpdateYtDlp.isEnabled = true
            result.onSuccess { msg ->
                binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(requireContext(), R.color.colorSuccessText))
                binding.tvUpdateStatus.text = msg
            }.onFailure { err ->
                val msg = "Gagal update yt-dlp: ${err.message ?: "periksa koneksi internet"}"
                binding.tvUpdateStatus.setTextColor(ContextCompat.getColor(requireContext(), R.color.colorErrorText))
                binding.tvUpdateStatus.text = msg
                DownloadStateHolder.showMessage(msg, isError = true)
            }
        }
    }

    private fun appendUrlsToInput(rawText: String) {
        val urls = UrlHelper.extractAllUrls(rawText)
        val textToAdd = if (urls.isNotEmpty()) urls.joinToString("\n") else rawText.trim()
        val current = binding.etUrls.text?.toString().orEmpty().trimEnd()
        val merged = if (current.isEmpty()) textToAdd else "$current\n$textToAdd"
        binding.etUrls.setText(merged)
        binding.etUrls.setSelection(merged.length)
    }

    private fun renderQueue(queue: List<QueueItem>) {
        latestQueue = queue
        if (queue.size <= 1) showAllQueue = false

        val doneCount = queue.count { it.status == QueueStatus.DONE }
        val failCount = queue.count { it.status == QueueStatus.FAILED }
        binding.tvQueueTitle.text = when {
            queue.isEmpty() -> "Antrean Unduhan (0)"
            queue.size == 1 -> "Status Unduhan (1)"
            !showAllQueue -> {
                val summary = if (failCount > 0) "$doneCount OK · $failCount gagal" else "$doneCount selesai"
                "Antrean (${queue.size}) · $summary ▾"
            }
            else -> "Antrean (${queue.size}) ▴"
        }

        binding.tvQueueEmpty.visibility = if (queue.isEmpty()) View.VISIBLE else View.GONE
        val hasFinished = queue.any {
            it.status == QueueStatus.DONE ||
                it.status == QueueStatus.FAILED ||
                it.status == QueueStatus.SKIPPED ||
                it.status == QueueStatus.CANCELED
        }
        binding.btnClearFinished.visibility = if (hasFinished) View.VISIBLE else View.GONE

        val displayList = if (showAllQueue || queue.size <= 1) {
            queue
        } else {
            val focused = queue.firstOrNull {
                it.status == QueueStatus.DOWNLOADING ||
                    it.status == QueueStatus.RETRYING ||
                    it.status == QueueStatus.WAITING_DELAY
            } ?: queue.firstOrNull {
                it.status == QueueStatus.PENDING
            } ?: queue.lastOrNull {
                it.status == QueueStatus.FAILED
            } ?: queue.lastOrNull()
            listOfNotNull(focused)
        }
        queueAdapter.submitList(displayList)
    }

    private fun observeState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DownloadStateHolder.state.collect { st ->
                        binding.tvEngineStatus.text = st.engineStatus
                        val shownVer = st.ytDlpVersion.ifBlank { AppPrefs.getLastYtDlpVersion(requireContext()) }
                        binding.tvYtDlpVersion.text = if (shownVer.isNotBlank()) {
                            "Versi: $shownVer"
                        } else {
                            "Versi: belum diketahui"
                        }

                        if (st.message != null) {
                            binding.boxMessage.visibility = View.VISIBLE
                            binding.tvMessage.text = st.message.text
                            val bgColor = if (st.message.isError) R.color.colorErrorBg else R.color.colorInfoBg
                            val txtColor = if (st.message.isError) R.color.colorErrorText else R.color.colorInfoText
                            binding.boxMessage.background?.mutate()?.setTint(
                                ContextCompat.getColor(requireContext(), bgColor)
                            )
                            binding.tvMessage.setTextColor(ContextCompat.getColor(requireContext(), txtColor))
                        } else {
                            binding.boxMessage.visibility = View.GONE
                        }

                        binding.cardActiveStatus.visibility = if (st.isRunning) View.VISIBLE else View.GONE
                        if (st.isRunning) {
                            binding.tvActiveSummary.text = st.activeSummary.ifBlank { "Memproses antrean…" }
                            binding.tvActiveDetail.text = st.activeDetail
                            binding.progressActive.isIndeterminate = st.activeProgress <= 0
                            binding.progressActive.progress = st.activeProgress
                        }

                        renderQueue(st.queue)
                    }
                }
                launch {
                    DownloadStateHolder.pendingSharedText.collect { shared ->
                        if (!shared.isNullOrBlank()) {
                            DownloadStateHolder.consumeSharedText()
                            val (valid, _) = UrlHelper.parseSupportedUrls(shared)
                            if (valid.isNotEmpty()) {
                                appendUrlsToInput(valid.joinToString("\n") { it.first })
                                DownloadStateHolder.showMessage(
                                    "${valid.size} link ditambahkan dari Bagikan.",
                                    isError = false
                                )
                            } else {
                                appendUrlsToInput(shared)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
