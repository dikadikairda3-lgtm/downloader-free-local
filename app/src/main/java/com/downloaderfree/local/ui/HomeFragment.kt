package com.downloaderfree.local.ui

import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.downloaderfree.local.BuildConfig
import com.downloaderfree.local.R
import com.downloaderfree.local.data.AppPrefs
import com.downloaderfree.local.data.DownloadStateHolder
import com.downloaderfree.local.data.QueueItem
import com.downloaderfree.local.data.QueueStatus
import com.downloaderfree.local.databinding.FragmentHomeBinding
import com.downloaderfree.local.service.DownloadService
import com.downloaderfree.local.util.UrlHelper
import kotlinx.coroutines.launch

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private val queueAdapter = QueueAdapter()
    private var showAllQueue = false
    private var latestQueue: List<QueueItem> = emptyList()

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

        updateThemeButtonText()
        binding.tvVersion.text = "v${BuildConfig.VERSION_NAME}"

        binding.rvQueue.layoutManager = LinearLayoutManager(requireContext())
        binding.rvQueue.adapter = queueAdapter
        (binding.rvQueue.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false

        setupButtons()
        observeState()
    }

    private fun updateThemeButtonText() {
        val label = when (AppPrefs.getThemeMode(requireContext())) {
            AppPrefs.THEME_DARK -> "Gelap"
            AppPrefs.THEME_LIGHT -> "Terang"
            else -> "Sistem"
        }
        binding.btnThemeCycle.text = label
    }

    private fun cycleTheme() {
        val next = when (AppPrefs.getThemeMode(requireContext())) {
            AppPrefs.THEME_SYSTEM -> AppPrefs.THEME_DARK
            AppPrefs.THEME_DARK -> AppPrefs.THEME_LIGHT
            else -> AppPrefs.THEME_SYSTEM
        }
        AppPrefs.setThemeMode(requireContext(), next)
    }

    private fun readClipboardText(): String {
        val cb = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = cb?.primaryClip ?: return ""
        if (clip.itemCount == 0) return ""
        return clip.getItemAt(0).coerceToText(requireContext())?.toString().orEmpty().trim()
    }

    private fun setupButtons() {
        binding.btnThemeCycle.setOnClickListener {
            cycleTheme()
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
            DownloadStateHolder.dismissMessage()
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

    private fun findFocusedItem(queue: List<QueueItem>): QueueItem? {
        return queue.firstOrNull {
            it.status == QueueStatus.DOWNLOADING ||
                it.status == QueueStatus.RETRYING ||
                it.status == QueueStatus.WAITING_DELAY
        } ?: queue.firstOrNull {
            it.status == QueueStatus.PENDING
        } ?: queue.lastOrNull {
            it.status == QueueStatus.FAILED
        } ?: queue.lastOrNull()
    }

    private fun renderQueue(queue: List<QueueItem>) {
        latestQueue = queue
        if (queue.size <= 1) showAllQueue = false

        if (queue.isEmpty()) {
            binding.layoutQueueHeader.visibility = View.GONE
            binding.btnClearFinished.visibility = View.GONE
            queueAdapter.submitList(emptyList())
            return
        }

        binding.layoutQueueHeader.visibility = View.VISIBLE
        val doneCount = queue.count { it.status == QueueStatus.DONE }
        val failCount = queue.count { it.status == QueueStatus.FAILED }
        binding.tvQueueTitle.text = when {
            queue.size == 1 -> "Status Unduhan (1)"
            !showAllQueue -> {
                val summary = if (failCount > 0) "$doneCount OK · $failCount gagal" else "$doneCount selesai"
                "Antrean (${queue.size}) · $summary ▾"
            }
            else -> "Antrean (${queue.size}) ▴"
        }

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
            listOfNotNull(findFocusedItem(queue))
        }
        queueAdapter.submitList(displayList)
    }

    private fun observeState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DownloadStateHolder.state.collect { st ->
                        val engineVer = st.ytDlpVersion.ifBlank { AppPrefs.getLastYtDlpVersion(requireContext()) }
                        binding.tvVersion.text = if (engineVer.isNotBlank()) {
                            "v${BuildConfig.VERSION_NAME} • yt-dlp $engineVer"
                        } else {
                            "v${BuildConfig.VERSION_NAME}"
                        }

                        val focused = findFocusedItem(st.queue)
                        binding.tvPlatformLabel.text = if (focused != null) {
                            "Platform: ${focused.platform.displayName}"
                        } else {
                            "Platform: -"
                        }

                        when {
                            st.isRunning -> {
                                val detailText = st.activeDetail.ifBlank { st.activeSummary }
                                binding.tvStatusMessage.text = detailText.ifBlank { "Memproses unduhan…" }
                                binding.tvStatusMessage.setTextColor(
                                    ContextCompat.getColor(requireContext(), R.color.colorTextPrimary)
                                )
                            }
                            st.message != null -> {
                                binding.tvStatusMessage.text = st.message.text
                                val color = if (st.message.isError) R.color.colorErrorText else R.color.colorTextPrimary
                                binding.tvStatusMessage.setTextColor(
                                    ContextCompat.getColor(requireContext(), color)
                                )
                            }
                            else -> {
                                binding.tvStatusMessage.text = if (!st.engineReady) {
                                    st.engineStatus
                                } else {
                                    "Siap mengunduh video atau foto."
                                }
                                binding.tvStatusMessage.setTextColor(
                                    ContextCompat.getColor(requireContext(), R.color.colorTextPrimary)
                                )
                            }
                        }

                        val activeVis = if (st.isRunning) View.VISIBLE else View.GONE
                        binding.progressActive.visibility = activeVis
                        binding.layoutActiveControls.visibility = activeVis
                        if (st.isRunning) {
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
