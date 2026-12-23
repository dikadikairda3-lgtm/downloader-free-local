package com.downloaderfree.local.util

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.downloaderfree.local.data.MediaItem
import com.downloaderfree.local.data.Platform
import java.io.File
import java.util.Locale

object MediaStoreHelper {
    private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "mov", "m4v")
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp")
    private val ID_LOCALE = Locale("id", "ID")

    fun isVideoFile(file: File): Boolean = file.extension.lowercase() in VIDEO_EXTS
    fun isImageFile(file: File): Boolean = file.extension.lowercase() in IMAGE_EXTS
    fun isMediaFile(file: File): Boolean = isVideoFile(file) || isImageFile(file)

    private fun resolveMimeType(file: File): String {
        val ext = file.extension.lowercase()
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        return if (isVideoFile(file)) "video/mp4" else "image/jpeg"
    }

    fun saveToPublicFolder(context: Context, source: File, platform: Platform): Uri? {
        val isVideo = isVideoFile(source)
        val mimeType = resolveMimeType(source)
        val rootDirName = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
        val relativeFolder = "$rootDirName/Downloader Free/${platform.folderName}"

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = if (isVideo) {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, source.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$relativeFolder/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val itemUri = resolver.insert(collection, values) ?: return null
            try {
                resolver.openOutputStream(itemUri)?.use { out ->
                    source.inputStream().use { input -> input.copyTo(out) }
                } ?: throw IllegalStateException("OutputStream kosong")
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(itemUri, done, null, null)
                itemUri
            } catch (e: Exception) {
                runCatching { resolver.delete(itemUri, null, null) }
                null
            }
        } else {
            @Suppress("DEPRECATION")
            val baseDir = Environment.getExternalStoragePublicDirectory(rootDirName)
            val targetDir = File(baseDir, "Downloader Free/${platform.folderName}")
            if (!targetDir.exists()) targetDir.mkdirs()
            val targetFile = uniqueFile(targetDir, source.name)
            source.copyTo(targetFile, overwrite = false)
            MediaScannerConnection.scanFile(
                context,
                arrayOf(targetFile.absolutePath),
                arrayOf(mimeType),
                null
            )
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                targetFile
            )
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}_$i$ext")
            i++
        }
        return candidate
    }

    fun querySavedMedia(context: Context, filterPlatform: Platform?): List<MediaItem> {
        val result = mutableListOf<MediaItem>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            result.addAll(
                queryMediaStoreCollection(
                    context = context,
                    collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    rootDir = Environment.DIRECTORY_MOVIES,
                    isVideo = true,
                    filterPlatform = filterPlatform
                )
            )
            result.addAll(
                queryMediaStoreCollection(
                    context = context,
                    collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    rootDir = Environment.DIRECTORY_PICTURES,
                    isVideo = false,
                    filterPlatform = filterPlatform
                )
            )
        } else {
            val platforms = if (filterPlatform != null) listOf(filterPlatform) else Platform.entries
            platforms.forEach { platform ->
                @Suppress("DEPRECATION")
                val videoDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    "Downloader Free/${platform.folderName}"
                )
                @Suppress("DEPRECATION")
                val imageDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "Downloader Free/${platform.folderName}"
                )
                result.addAll(listLegacyFolder(context, videoDir, platform, true))
                result.addAll(listLegacyFolder(context, imageDir, platform, false))
            }
        }
        return result.sortedByDescending { it.dateAddedSec }
    }

    private fun queryMediaStoreCollection(
        context: Context,
        collection: Uri,
        rootDir: String,
        isVideo: Boolean,
        filterPlatform: Platform?
    ): List<MediaItem> {
        val items = mutableListOf<MediaItem>()
        val projection = if (isVideo) {
            arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.Video.Media.DURATION
            )
        } else {
            arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.RELATIVE_PATH
            )
        }
        val pathPrefix = if (filterPlatform != null) {
            "$rootDir/Downloader Free/${filterPlatform.folderName}%"
        } else {
            "$rootDir/Downloader Free/%"
        }
        val selection =
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
        val args = arrayOf(pathPrefix)
        val sort = "${MediaStore.MediaColumns.DATE_ADDED} DESC"

        runCatching {
            context.contentResolver.query(collection, projection, selection, args, sort)?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val dateIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val mimeIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val relIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
                val durIdx = if (isVideo) cursor.getColumnIndex(MediaStore.Video.Media.DURATION) else -1

                while (cursor.moveToNext()) {
                    val relPath = cursor.getString(relIdx).orEmpty().trimEnd('/')
                    val folder = relPath.substringAfterLast('/')
                    val platform = Platform.fromFolderName(folder) ?: continue
                    val id = cursor.getLong(idIdx)
                    val uri = ContentUris.withAppendedId(collection, id)
                    val name = cursor.getString(nameIdx) ?: "media"
                    val size = cursor.getLong(sizeIdx)
                    val dateAdded = cursor.getLong(dateIdx)
                    val mime = cursor.getString(mimeIdx) ?: if (isVideo) "video/mp4" else "image/jpeg"
                    val durMs = if (durIdx >= 0) cursor.getLong(durIdx) else 0L
                    items.add(
                        MediaItem(
                            uri = uri,
                            displayName = name,
                            platform = platform,
                            isVideo = isVideo,
                            sizeBytes = size,
                            dateAddedSec = dateAdded,
                            mimeType = mime,
                            durationMs = durMs
                        )
                    )
                }
            }
        }
        return items
    }

    private fun listLegacyFolder(
        context: Context,
        dir: File,
        platform: Platform,
        isVideo: Boolean
    ): List<MediaItem> {
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return dir.listFiles().orEmpty()
            .filter { it.isFile && isMediaFile(it) }
            .map { file ->
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file
                )
                MediaItem(
                    uri = uri,
                    displayName = file.name,
                    platform = platform,
                    isVideo = isVideo,
                    sizeBytes = file.length(),
                    dateAddedSec = file.lastModified() / 1000L,
                    mimeType = resolveMimeType(file),
                    legacyFilePath = file.absolutePath
                )
            }
    }

    fun deleteMedia(context: Context, item: MediaItem): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.delete(item.uri, null, null) > 0
            } else {
                val path = item.legacyFilePath
                if (path != null) {
                    val f = File(path)
                    val deleted = f.delete()
                    MediaScannerConnection.scanFile(context, arrayOf(path), null, null)
                    deleted
                } else {
                    false
                }
            }
        }.getOrDefault(false)
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(ID_LOCALE, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(ID_LOCALE, "%.2f MB", mb)
        return String.format(ID_LOCALE, "%.2f GB", mb / 1024.0)
    }

    fun formatDuration(ms: Long): String {
        if (ms <= 0L) return ""
        val totalSec = ms / 1000L
        val sec = totalSec % 60L
        val min = (totalSec / 60L) % 60L
        val hrs = totalSec / 3600L
        return if (hrs > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hrs, min, sec)
        } else {
            String.format(Locale.US, "%d:%02d", min, sec)
        }
    }
}
