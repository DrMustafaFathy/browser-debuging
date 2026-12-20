package com.jhaiian.clint.downloads.torrent

import android.content.Context
import com.jhaiian.clint.R
import com.jhaiian.clint.downloads.ClintDownloadManager
import com.jhaiian.clint.downloads.DownloadItem
import com.jhaiian.clint.downloads.DownloadLifecycle
import com.jhaiian.clint.downloads.DownloadLog
import com.jhaiian.clint.downloads.DownloadNotificationHelper
import com.jhaiian.clint.downloads.DownloadStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/**
 * Bridges [TorrentEngine] with Clint's download queue, foreground service, notifications, and SQLite persistence.
 */
object TorrentDownloadJob {

    suspend fun run(context: Context, initialItem: DownloadItem) {
        val source = initialItem.torrent ?: run {
            DownloadLifecycle.fail(
                context,
                initialItem,
                context.getString(R.string.torrent_error_invalid_source),
                scheduleRetry = false
            )
            return
        }
        val hash = source.infoHash.lowercase()
        if (initialItem.status == DownloadStatus.COMPLETE) {
            TorrentEngine.markCompleted(hash)
            return
        }

        var current = initialItem.copy(
            status = DownloadStatus.CONNECTING,
            resumable = true,
            totalBytes = source.wantedBytes.takeIf { it > 0L } ?: source.totalBytes.takeIf { it > 0L } ?: -1L
        )
        ClintDownloadManager.publish(current)
        DownloadNotificationHelper.showProgressNotification(context, current)

        val doneSignal = CompletableDeferred<Unit>()

        val listener = object : TorrentEngine.Listener {
            override fun onProgress(progress: TorrentProgress) {
                if (ClintDownloadManager.isStale(current) || ClintDownloadManager.isRemoved(current.id)) {
                    doneSignal.complete(Unit)
                    return
                }
                if (DownloadLifecycle.isStopping(current.id)) {
                    TorrentEngine.pause(hash)
                    doneSignal.complete(Unit)
                    return
                }
                val mappedStatus = when (progress.state) {
                    TorrentState.FetchingMetadata,
                    TorrentState.Checking,
                    TorrentState.Queued -> DownloadStatus.CONNECTING
                    TorrentState.Downloading -> DownloadStatus.DOWNLOADING
                    TorrentState.Paused -> DownloadStatus.PAUSED
                    TorrentState.Completed -> DownloadStatus.COMPLETE
                    TorrentState.Error -> DownloadStatus.FAILED
                    TorrentState.Cancelled -> DownloadStatus.PAUSED
                }
                if (mappedStatus == DownloadStatus.COMPLETE) {
                    return
                }
                val wantedTotal = progress.wantedTotalBytes.takeIf { it > 0L } ?: current.totalBytes
                val updatedSource = if (progress.saveDir.isNotBlank() && progress.saveDir != source.saveDir) {
                    (current.torrent ?: source).copy(saveDir = progress.saveDir, wantedBytes = wantedTotal.coerceAtLeast(0L))
                } else {
                    (current.torrent ?: source).copy(wantedBytes = wantedTotal.coerceAtLeast(0L))
                }
                current = current.copy(
                    status = mappedStatus,
                    bytesDownloaded = progress.wantedDoneBytes.coerceAtLeast(0L),
                    totalBytes = wantedTotal,
                    speedBytesPerSec = progress.downloadRateBps.coerceAtLeast(0L),
                    resumable = true,
                    activeConnections = progress.diagnostics.peers,
                    torrentSeeds = progress.diagnostics.seeds,
                    torrentPeers = progress.diagnostics.peers,
                    torrentListSeeds = progress.diagnostics.listSeeds,
                    torrentListPeers = progress.diagnostics.listPeers,
                    torrentDhtNodes = progress.diagnostics.dhtNodes,
                    torrentTrackerStatus = progress.diagnostics.trackerStatus,
                    torrent = updatedSource,
                    errorMessage = progress.errorMessage
                )
                ClintDownloadManager.noteActivity(current.id)
                ClintDownloadManager.publish(current)
                DownloadNotificationHelper.showProgressNotificationThrottled(context, current)
            }

            override fun onCompleted(infoHash: String, wantedDoneBytes: Long, wantedTotalBytes: Long, saveDir: String) {
                val targetFile = resolveCompletedFile(current.torrent ?: source, saveDir)
                val finalBytes = wantedDoneBytes.coerceAtLeast(wantedTotalBytes)
                current = current.copy(
                    bytesDownloaded = finalBytes,
                    totalBytes = wantedTotalBytes.coerceAtLeast(finalBytes),
                    speedBytesPerSec = 0L,
                    file = targetFile,
                    torrent = (current.torrent ?: source).copy(
                        saveDir = saveDir.ifBlank { source.saveDir },
                        wantedBytes = wantedTotalBytes.coerceAtLeast(0L)
                    ),
                    errorMessage = null
                )
                DownloadLog.i(current.id, "TORRENT") { "Completed hash=$infoHash saved=${targetFile?.absolutePath ?: saveDir}" }
                doneSignal.complete(Unit)
                ClintDownloadManager.completeTorrentNow(context, current)
            }

            override fun onError(infoHash: String, message: String) {
                if (ClintDownloadManager.isStale(current) || ClintDownloadManager.isRemoved(current.id)) return
                DownloadLog.w(current.id, "TORRENT") { "Error hash=$infoHash: $message" }
                current = current.copy(errorMessage = message)
                ClintDownloadManager.publish(current)
            }
        }

        val startResult = TorrentEngine.startOrResume(context, source, listener)
        if (startResult.isFailure) {
            val err = startResult.exceptionOrNull()?.message
                ?: context.getString(R.string.torrent_error_start_failed)
            DownloadLifecycle.fail(context, current, err, scheduleRetry = false)
            return
        }

        val resolvedDir = startResult.getOrNull()?.absolutePath.orEmpty()
        if (resolvedDir.isNotBlank() && resolvedDir != source.saveDir) {
            current = current.copy(torrent = source.copy(saveDir = resolvedDir))
            ClintDownloadManager.persistDownload(current)
        }

        try {
            currentCoroutineContext().ensureActive()
            doneSignal.await()
            if (DownloadLifecycle.isStopping(current.id)) {
                TorrentEngine.pause(hash)
                DownloadLifecycle.settleStopped(context, current)
            }
        } catch (ce: CancellationException) {
            TorrentEngine.pause(hash)
            if (DownloadLifecycle.isStopping(current.id)) {
                DownloadLifecycle.settleStopped(context, current)
            }
            throw ce
        }
    }

    private fun resolveCompletedFile(source: TorrentSource, saveDir: String): File? {
        val base = saveDir.ifBlank { source.saveDir }
        if (base.isBlank()) return null
        val dir = File(base)
        source.primaryRelativePath?.takeIf { it.isNotBlank() }?.let { rel ->
            val candidate = File(dir, rel)
            if (candidate.exists()) return candidate
        }
        val named = File(dir, source.displayName)
        if (named.exists()) return named
        return if (dir.exists()) dir else null
    }
}
