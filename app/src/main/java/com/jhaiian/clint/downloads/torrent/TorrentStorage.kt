package com.jhaiian.clint.downloads.torrent

import android.content.Context
import android.os.Build
import android.os.Environment
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/**
 * Resolves and probes writable torrent storage forward-compatibly across Android 11+ and future releases.
 * Keeps `.fastresume` and temporary `.torrent` metadata inside `noBackupFilesDir/torrents/`.
 */
object TorrentStorage {

    private const val TAG = "TorrentEngine"
    private const val TORRENTS_SUBDIR = "Torrents"
    private const val INTERNAL_META_SUBDIR = "torrents"
    private const val PROBE_OFFSET = 4096L
    private val PROBE_PAYLOAD = byteArrayOf(0x43, 0x4C, 0x49, 0x4E, 0x54, 0x52, 0x41, 0x4D)

    fun resolveSaveDir(context: Context, preferredDir: File? = null): File {
        val candidates = buildList {
            if (preferredDir != null) add(preferredDir)
            val hasFullStorageAccess = Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
                Environment.isExternalStorageManager()
            if (hasFullStorageAccess) {
                val publicDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (publicDownloads != null) add(File(publicDownloads, TORRENTS_SUBDIR))
            }
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.let {
                add(File(it, TORRENTS_SUBDIR))
            }
            add(File(context.filesDir, TORRENTS_SUBDIR))
        }

        for (candidate in candidates) {
            if (ensureAndProbeRandomAccess(candidate)) {
                return candidate
            }
        }
        val fallback = File(context.filesDir, TORRENTS_SUBDIR)
        fallback.mkdirs()
        return fallback
    }

    /**
     * Validates real random-access read/write behavior required by libtorrent storage.
     * Writes header bytes -> seeks to offset 4096 -> writes probe payload -> seeks back -> verifies -> deletes.
     */
    fun ensureAndProbeRandomAccess(dir: File): Boolean {
        return runCatching {
            if (!dir.exists() && !dir.mkdirs()) return false
            if (!dir.isDirectory) return false
            val probeFile = File(dir, ".rw_probe_${UUID.randomUUID()}.tmp")
            try {
                RandomAccessFile(probeFile, "rw").use { raf ->
                    raf.write(byteArrayOf(0x01, 0x02, 0x03, 0x04))
                    raf.seek(PROBE_OFFSET)
                    raf.write(PROBE_PAYLOAD)
                    raf.fd.sync()
                    raf.seek(PROBE_OFFSET)
                    val readBack = ByteArray(PROBE_PAYLOAD.size)
                    raf.readFully(readBack)
                    if (!readBack.contentEquals(PROBE_PAYLOAD)) {
                        Log.w(TAG, "storage_probe_mismatch dir=${dir.absolutePath}")
                        return false
                    }
                }
                true
            } finally {
                runCatching { if (probeFile.exists()) probeFile.delete() }
            }
        }.onFailure { err ->
            Log.w(TAG, "storage_probe_failed dir=${dir.absolutePath} err=${err.message}")
        }.getOrDefault(false)
    }

    fun metaDir(context: Context): File {
        val dir = File(context.noBackupFilesDir, INTERNAL_META_SUBDIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun resumeFile(context: Context, infoHash: String): File =
        File(metaDir(context), "${infoHash.lowercase()}.fastresume")

    fun metadataFile(context: Context, infoHash: String): File =
        File(metaDir(context), "${infoHash.lowercase()}.torrent")

    fun saveMetadataBytes(context: Context, infoHash: String, bytes: ByteArray): File {
        val target = metadataFile(context, infoHash)
        target.writeBytes(bytes)
        return target
    }

    fun readMetadataBytes(context: Context, infoHash: String): ByteArray? {
        val file = metadataFile(context, infoHash)
        return if (file.isFile && file.length() > 0L) runCatching { file.readBytes() }.getOrNull() else null
    }

    fun deleteResumeData(context: Context, infoHash: String): Boolean {
        val file = resumeFile(context, infoHash)
        return if (file.exists()) runCatching { file.delete() }.getOrDefault(false) else false
    }

    fun deleteMetadata(context: Context, infoHash: String): Boolean {
        val file = metadataFile(context, infoHash)
        return if (file.exists()) runCatching { file.delete() }.getOrDefault(false) else false
    }

    fun deleteTorrentArtifacts(context: Context, infoHash: String) {
        deleteResumeData(context, infoHash)
        deleteMetadata(context, infoHash)
    }
}
