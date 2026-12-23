package com.downloaderfree.local.ui

import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.ImageLoader
import coil.load
import com.downloaderfree.local.data.MediaItem
import com.downloaderfree.local.databinding.ItemMediaBinding
import com.downloaderfree.local.util.MediaStoreHelper

class MediaAdapter(
    private val imageLoader: ImageLoader,
    private val onOpen: (MediaItem) -> Unit,
    private val onShare: (MediaItem) -> Unit,
    private val onDeleteConfirmed: (MediaItem) -> Unit
) : ListAdapter<MediaItem, MediaAdapter.VH>(Diff) {

    private var pendingDeleteUri: Uri? = null

    inner class VH(private val b: ItemMediaBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: MediaItem) {
            b.tvMediaName.text = item.displayName

            val sizeText = MediaStoreHelper.formatFileSize(item.sizeBytes)
            val tail = if (item.isVideo) {
                val dur = MediaStoreHelper.formatDuration(item.durationMs)
                if (dur.isNotEmpty()) dur else "Video"
            } else {
                "Foto"
            }
            b.tvMediaSubtitle.text = "${item.platform.shortPrefix} • $sizeText • $tail"

            b.ivThumbnail.load(item.uri, imageLoader)
            b.ivPlayOverlay.visibility = if (item.isVideo) View.VISIBLE else View.GONE

            b.ivThumbnail.setOnClickListener { onOpen(item) }
            b.ivPlayOverlay.setOnClickListener { onOpen(item) }

            b.btnOpen.text = if (item.isVideo) "Putar" else "Lihat"
            b.btnOpen.setOnClickListener { onOpen(item) }
            b.btnShare.setOnClickListener { onShare(item) }

            val isConfirming = pendingDeleteUri == item.uri
            b.btnDelete.text = if (isConfirming) "Yakin?" else "Hapus"
            b.btnDelete.setOnClickListener {
                if (pendingDeleteUri == item.uri) {
                    pendingDeleteUri = null
                    onDeleteConfirmed(item)
                } else {
                    val prevUri = pendingDeleteUri
                    pendingDeleteUri = item.uri
                    if (prevUri != null) {
                        val prevIdx = currentList.indexOfFirst { it.uri == prevUri }
                        if (prevIdx >= 0) notifyItemChanged(prevIdx)
                    }
                    notifyItemChanged(bindingAdapterPosition)
                }
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        return VH(ItemMediaBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position))
    }

    private object Diff : DiffUtil.ItemCallback<MediaItem>() {
        override fun areItemsTheSame(oldItem: MediaItem, newItem: MediaItem) =
            oldItem.uri == newItem.uri

        override fun areContentsTheSame(oldItem: MediaItem, newItem: MediaItem) =
            oldItem == newItem
    }
}
