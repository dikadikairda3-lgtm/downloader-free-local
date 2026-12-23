package com.downloaderfree.local.ui

import android.content.Intent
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
import com.downloaderfree.local.DownloaderApp
import com.downloaderfree.local.R
import com.downloaderfree.local.data.AppPrefs
import com.downloaderfree.local.data.DownloadStateHolder
import com.downloaderfree.local.data.MediaItem
import com.downloaderfree.local.data.Platform
import com.downloaderfree.local.databinding.FragmentDownloadsBinding
import com.downloaderfree.local.util.MediaStoreHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DownloadsFragment : Fragment() {

    private var _binding: FragmentDownloadsBinding? = null
    private val binding get() = _binding!!

    private var selectedPlatform: Platform? = null
    private lateinit var mediaAdapter: MediaAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDownloadsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val app = requireActivity().application as DownloaderApp
        mediaAdapter = MediaAdapter(
            imageLoader = app.imageLoader,
            onOpen = { openMedia(it) },
            onShare = { shareMedia(it) },
            onDeleteConfirmed = { deleteMedia(it) }
        )

        binding.rvDownloads.layoutManager = LinearLayoutManager(requireContext())
        binding.rvDownloads.adapter = mediaAdapter

        binding.btnThemeCycle.setOnClickListener {
            val next = when (AppPrefs.getThemeMode(requireContext())) {
                AppPrefs.THEME_SYSTEM -> AppPrefs.THEME_DARK
                AppPrefs.THEME_DARK -> AppPrefs.THEME_LIGHT
                else -> AppPrefs.THEME_SYSTEM
            }
            AppPrefs.setThemeMode(requireContext(), next)
        }

        binding.chipGroupFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedPlatform = when (checkedIds.firstOrNull()) {
                R.id.chipInstagram -> Platform.INSTAGRAM
                R.id.chipFacebook -> Platform.FACEBOOK
                R.id.chipTikTok -> Platform.TIKTOK
                else -> null
            }
            refreshMedia()
        }

        binding.btnRefreshMedia.setOnClickListener {
            refreshMedia()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadStateHolder.mediaVersion.collect {
                    refreshMedia()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshMedia()
    }

    fun refreshMedia() {
        if (_binding == null) return
        val filter = selectedPlatform
        val ctx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val allItems = withContext(Dispatchers.IO) {
                MediaStoreHelper.querySavedMedia(ctx, null)
            }
            if (_binding == null) return@launch

            val videoCount = allItems.count { it.isVideo }
            val photoCount = allItems.size - videoCount
            binding.tvDownloadsSubtitle.text = "Movies & Pictures • $videoCount video • $photoCount foto"

            val igCount = allItems.count { it.platform == Platform.INSTAGRAM }
            val fbCount = allItems.count { it.platform == Platform.FACEBOOK }
            val ttCount = allItems.count { it.platform == Platform.TIKTOK }

            binding.chipAll.text = "Semua ${allItems.size}"
            binding.chipInstagram.text = "IG $igCount"
            binding.chipFacebook.text = "FB $fbCount"
            binding.chipTikTok.text = "TikTok $ttCount"

            val filtered = if (filter != null) {
                allItems.filter { it.platform == filter }
            } else {
                allItems
            }
            mediaAdapter.submitList(filtered)
            binding.tvEmptyDownloads.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun openMedia(item: MediaItem) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(item.uri, item.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(intent) }.onFailure {
            showInlineMessage("Tidak ada aplikasi pemutar/penampil untuk ${item.displayName}.", isError = true)
        }
    }

    private fun shareMedia(item: MediaItem) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = item.mimeType
            putExtra(Intent.EXTRA_STREAM, item.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, "Bagikan media")) }.onFailure {
            showInlineMessage("Gagal membuka menu bagikan.", isError = true)
        }
    }

    private fun deleteMedia(item: MediaItem) {
        val ctx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                MediaStoreHelper.deleteMedia(ctx, item)
            }
            if (_binding == null) return@launch
            if (ok) {
                showInlineMessage("Berhasil menghapus ${item.displayName}.", isError = false)
                DownloadStateHolder.notifyMediaChanged()
                refreshMedia()
            } else {
                showInlineMessage("Gagal menghapus file (mungkin sudah dipindah atau tidak ada izin).", isError = true)
            }
        }
    }

    private fun showInlineMessage(text: String, isError: Boolean) {
        binding.tvMediaMessage.visibility = View.VISIBLE
        binding.tvMediaMessage.text = text
        val bg = if (isError) R.color.colorErrorBg else R.color.colorInfoBg
        val fg = if (isError) R.color.colorErrorText else R.color.colorInfoText
        binding.tvMediaMessage.background?.mutate()?.setTint(
            ContextCompat.getColor(requireContext(), bg)
        )
        binding.tvMediaMessage.setTextColor(ContextCompat.getColor(requireContext(), fg))
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
