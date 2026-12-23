package com.downloaderfree.local.data

import android.net.Uri

enum class Platform(val displayName: String, val folderName: String, val shortPrefix: String) {
    INSTAGRAM("Instagram", "Instagram", "IG"),
    FACEBOOK("Facebook", "Facebook", "FB"),
    TIKTOK("TikTok", "TikTok", "TT");

    companion object {
        fun fromFolderName(name: String): Platform? =
            entries.firstOrNull { it.folderName.equals(name, ignoreCase = true) }
    }
}

enum class QueueStatus(val label: String) {
    PENDING("Menunggu"),
    DOWNLOADING("Mengunduh"),
    RETRYING("Mengulang"),
    WAITING_DELAY("Jeda Anti-Limit"),
    DONE("Selesai"),
    SKIPPED("Dilewati"),
    FAILED("Gagal"),
    CANCELED("Dibatalkan")
}

data class QueueItem(
    val id: Long,
    val url: String,
    val platform: Platform,
    val status: QueueStatus = QueueStatus.PENDING,
    val progress: Int = 0,
    val detail: String = "",
    val attempt: Int = 0,
    val savedFiles: Int = 0
)

data class MediaItem(
    val uri: Uri,
    val displayName: String,
    val platform: Platform,
    val isVideo: Boolean,
    val sizeBytes: Long,
    val dateAddedSec: Long,
    val mimeType: String,
    val legacyFilePath: String? = null,
    val durationMs: Long = 0L
)

data class UiMessage(
    val text: String,
    val isError: Boolean,
    val id: Long = System.nanoTime()
)

data class DownloadUiState(
    val queue: List<QueueItem> = emptyList(),
    val isRunning: Boolean = false,
    val activeSummary: String = "",
    val activeDetail: String = "",
    val activeProgress: Int = 0,
    val engineStatus: String = "Menyiapkan yt-dlp…",
    val engineReady: Boolean = false,
    val ytDlpVersion: String = "",
    val message: UiMessage? = null
)
