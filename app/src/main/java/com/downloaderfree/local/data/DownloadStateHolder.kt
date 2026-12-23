package com.downloaderfree.local.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

object DownloadStateHolder {
    private val idGen = AtomicLong(1L)
    private val queueLock = Any()

    private val _state = MutableStateFlow(DownloadUiState())
    val state: StateFlow<DownloadUiState> = _state.asStateFlow()

    private val _pendingSharedText = MutableStateFlow<String?>(null)
    val pendingSharedText: StateFlow<String?> = _pendingSharedText.asStateFlow()

    private val _mediaVersion = MutableStateFlow(0L)
    val mediaVersion: StateFlow<Long> = _mediaVersion.asStateFlow()

    fun enqueueUrls(urls: List<Pair<String, Platform>>): List<QueueItem> {
        val added = urls.map { (url, platform) ->
            QueueItem(id = idGen.getAndIncrement(), url = url, platform = platform)
        }
        synchronized(queueLock) {
            _state.update { it.copy(queue = it.queue + added) }
        }
        return added
    }

    fun nextPendingItem(): QueueItem? {
        synchronized(queueLock) {
            return _state.value.queue.firstOrNull { it.status == QueueStatus.PENDING }
        }
    }

    fun hasMorePending(): Boolean = synchronized(queueLock) {
        _state.value.queue.any { it.status == QueueStatus.PENDING }
    }

    fun updateItem(id: Long, transform: (QueueItem) -> QueueItem) {
        synchronized(queueLock) {
            _state.update { current ->
                current.copy(
                    queue = current.queue.map { if (it.id == id) transform(it) else it }
                )
            }
        }
    }

    fun cancelAllPending() {
        synchronized(queueLock) {
            _state.update { current ->
                current.copy(
                    queue = current.queue.map {
                        if (it.status == QueueStatus.PENDING ||
                            it.status == QueueStatus.WAITING_DELAY
                        ) {
                            it.copy(status = QueueStatus.CANCELED, detail = "Dibatalkan pengguna")
                        } else {
                            it
                        }
                    }
                )
            }
        }
    }

    fun clearFinished() {
        synchronized(queueLock) {
            _state.update { current ->
                current.copy(
                    queue = current.queue.filter {
                        it.status == QueueStatus.PENDING ||
                            it.status == QueueStatus.DOWNLOADING ||
                            it.status == QueueStatus.RETRYING ||
                            it.status == QueueStatus.WAITING_DELAY
                    }
                )
            }
        }
    }

    fun setRunning(
        running: Boolean,
        summary: String = "",
        detail: String = "",
        progress: Int = 0
    ) {
        _state.update {
            it.copy(
                isRunning = running,
                activeSummary = summary,
                activeDetail = detail,
                activeProgress = progress
            )
        }
    }

    fun setEngineStatus(status: String, ready: Boolean, version: String? = null) {
        _state.update {
            it.copy(
                engineStatus = status,
                engineReady = ready,
                ytDlpVersion = version ?: it.ytDlpVersion
            )
        }
    }

    fun showMessage(text: String, isError: Boolean = false) {
        _state.update { it.copy(message = UiMessage(text = text, isError = isError)) }
    }

    fun dismissMessage() {
        _state.update { it.copy(message = null) }
    }

    fun pushSharedText(text: String) {
        _pendingSharedText.value = text
    }

    fun consumeSharedText(): String? {
        val current = _pendingSharedText.value
        _pendingSharedText.value = null
        return current
    }

    fun notifyMediaChanged() {
        _mediaVersion.update { it + 1L }
    }

    fun countCompletedOrProcessed(): Pair<Int, Int> = synchronized(queueLock) {
        val list = _state.value.queue
        val finished = list.count {
            it.status == QueueStatus.DONE ||
                it.status == QueueStatus.SKIPPED ||
                it.status == QueueStatus.FAILED ||
                it.status == QueueStatus.CANCELED
        }
        finished to list.size
    }
}
