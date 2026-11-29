package com.maxrave.domain.mediaservice.handler

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

interface DownloadHandler {
    suspend fun downloadTrack(
        videoId: String,
        title: String,
        thumbnail: String,
    )

    fun removeDownload(videoId: String)

    fun removeAllDownloads()

    val downloads: StateFlow<Map<String, Pair<Download?, Download?>>>

    val downloadTask: StateFlow<Map<String, Int>>

    /** Songs downloading or waiting their turn, with live byte counts. Empty where not tracked. */
    val transfers: StateFlow<Map<String, DownloadTransfer>> get() = NoTransfers

    /** The current run of downloads (since the queue was last empty). */
    val batch: StateFlow<DownloadBatch> get() = NoBatch

    /**
     * Copy from Media3
     */
    companion object State {
        const val STATE_QUEUED: Int = 0

        /** The download is stopped for a specified [.stopReason].  */
        const val STATE_STOPPED: Int = 1

        /** The download is currently started.  */
        const val STATE_DOWNLOADING: Int = 2

        /** The download completed.  */
        const val STATE_COMPLETED: Int = 3

        /** The download failed.  */
        const val STATE_FAILED: Int = 4

        /** The download is being removed.  */
        const val STATE_REMOVING: Int = 5

        /** The download will restart after all downloaded data is removed.  */
        const val STATE_RESTARTING: Int = 7
    }

    data class Download(
        val state: Int,
    )
}

/** One song's download as it happens. */
data class DownloadTransfer(
    val videoId: String,
    val title: String,
    val bytesDone: Long = 0,
    /** 0 until the stream size is known. */
    val bytesTotal: Long = 0,
    val bytesPerSecond: Long = 0,
    /** Queued behind other downloads, not started yet. */
    val waiting: Boolean = true,
) {
    val fraction: Float get() = if (bytesTotal > 0) (bytesDone.toFloat() / bytesTotal).coerceIn(0f, 1f) else 0f
}

/** Songs queued in the current run, how many finished or failed, and the bytes the finished ones took. */
data class DownloadBatch(
    val total: Int = 0,
    val done: Int = 0,
    val failed: Int = 0,
    val doneBytes: Long = 0,
)

private val NoTransfers = MutableStateFlow<Map<String, DownloadTransfer>>(emptyMap())
private val NoBatch = MutableStateFlow(DownloadBatch())
