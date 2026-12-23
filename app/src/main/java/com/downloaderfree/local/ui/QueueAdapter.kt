package com.downloaderfree.local.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.downloaderfree.local.R
import com.downloaderfree.local.data.QueueItem
import com.downloaderfree.local.data.QueueStatus
import com.downloaderfree.local.databinding.ItemQueueBinding

class QueueAdapter : ListAdapter<QueueItem, QueueAdapter.VH>(Diff) {

    inner class VH(private val b: ItemQueueBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: QueueItem) {
            val ctx = b.root.context
            b.tvPlatformBadge.text = item.platform.displayName
            b.tvQueueUrl.text = item.url
            b.tvQueueStatus.text = item.status.label

            val statusColorRes = when (item.status) {
                QueueStatus.DONE -> R.color.colorSuccessText
                QueueStatus.FAILED -> R.color.colorErrorText
                QueueStatus.RETRYING, QueueStatus.WAITING_DELAY -> R.color.colorWarningText
                QueueStatus.DOWNLOADING -> R.color.colorPrimary
                else -> R.color.colorTextSecondary
            }
            b.tvQueueStatus.setTextColor(ContextCompat.getColor(ctx, statusColorRes))

            val showProgress = item.status == QueueStatus.DOWNLOADING ||
                item.status == QueueStatus.RETRYING
            b.pbQueueItem.visibility = if (showProgress) View.VISIBLE else View.GONE
            b.pbQueueItem.isIndeterminate = showProgress && item.progress <= 0
            b.pbQueueItem.progress = item.progress

            if (item.detail.isNotBlank()) {
                b.tvQueueDetail.visibility = View.VISIBLE
                b.tvQueueDetail.text = item.detail
                val detailColor = if (item.status == QueueStatus.FAILED) {
                    R.color.colorErrorText
                } else {
                    R.color.colorTextSecondary
                }
                b.tvQueueDetail.setTextColor(ContextCompat.getColor(ctx, detailColor))
            } else {
                b.tvQueueDetail.visibility = View.GONE
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        return VH(ItemQueueBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position))
    }

    private object Diff : DiffUtil.ItemCallback<QueueItem>() {
        override fun areItemsTheSame(oldItem: QueueItem, newItem: QueueItem) =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: QueueItem, newItem: QueueItem) =
            oldItem == newItem
    }
}
