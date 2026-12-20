package com.jhaiian.clint.downloads.torrent

import org.json.JSONArray
import org.json.JSONObject

/**
 * Download lifecycle states for BitTorrent items.
 * Intentionally contains no post-completion upload state.
 */
enum class TorrentState {
    FetchingMetadata,
    Queued,
    Checking,
    Downloading,
    Paused,
    Completed,
    Error,
    Cancelled
}

data class TorrentFileEntry(
    val index: Int,
    val path: String,
    val sizeBytes: Long,
    val selected: Boolean = true
)

data class TorrentMetadata(
    val infoHash: String,
    val name: String,
    val totalBytes: Long,
    val files: List<TorrentFileEntry>,
    val trackers: List<String>,
    val isPrivate: Boolean,
    val rawTorrentBytes: ByteArray? = null
) {
    val hasMetadata: Boolean get() = files.isNotEmpty()
    val displayName: String get() = name.ifBlank { infoHash }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TorrentMetadata) return false
        return infoHash == other.infoHash &&
            name == other.name &&
            totalBytes == other.totalBytes &&
            files == other.files &&
            trackers == other.trackers &&
            isPrivate == other.isPrivate &&
            (rawTorrentBytes?.contentEquals(other.rawTorrentBytes) ?: (other.rawTorrentBytes == null))
    }

    override fun hashCode(): Int {
        var result = infoHash.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + totalBytes.hashCode()
        result = 31 * result + files.hashCode()
        result = 31 * result + trackers.hashCode()
        result = 31 * result + isPrivate.hashCode()
        result = 31 * result + (rawTorrentBytes?.contentHashCode() ?: 0)
        return result
    }
}

data class TorrentDiagnostics(
    val seeds: Int = 0,
    val peers: Int = 0,
    val listSeeds: Int = 0,
    val listPeers: Int = 0,
    val dhtNodes: Long = 0L,
    val listenPort: Int = 0,
    val trackerStatus: String = "",
    val lastError: String? = null,
    val activeTrackers: Int = 0
)

data class TorrentProgress(
    val infoHash: String,
    val state: TorrentState,
    val wantedDoneBytes: Long,
    val wantedTotalBytes: Long,
    val totalDoneBytes: Long,
    val downloadRateBps: Long,
    val diagnostics: TorrentDiagnostics = TorrentDiagnostics(),
    val saveDir: String = "",
    val errorMessage: String? = null
)

/**
 * Pure-Kotlin completion guard enforcing zero post-completion retention in the session.
 * Never triggers completion when [totalWantedBytes] is zero.
 */
object TorrentCompletionPolicy {
    fun shouldFinalizeAndRemove(
        isFinishedAlert: Boolean,
        isFinished: Boolean,
        isSeed: Boolean,
        totalWantedBytes: Long,
        totalWantedDoneBytes: Long
    ): Boolean {
        val signaledComplete = isFinishedAlert || isFinished || isSeed
        return signaledComplete && totalWantedBytes > 0L && totalWantedDoneBytes >= totalWantedBytes
    }
}

/**
 * Persisted JSON descriptor stored in DownloadDatabase.COL_TORRENT_JSON.
 */
data class TorrentSource(
    val infoHash: String,
    val sourceUri: String,
    val displayName: String,
    val saveDir: String,
    val totalBytes: Long,
    val wantedBytes: Long,
    val selectedIndices: List<Int>,
    val totalFileCount: Int,
    val trackers: List<String>,
    val isPrivate: Boolean,
    val torrentFilePath: String? = null,
    val primaryRelativePath: String? = null
) {
    fun toJson(): String = JSONObject().apply {
        put("infoHash", infoHash.lowercase())
        put("sourceUri", sourceUri)
        put("displayName", displayName)
        put("saveDir", saveDir)
        put("totalBytes", totalBytes)
        put("wantedBytes", wantedBytes)
        put("totalFileCount", totalFileCount)
        put("isPrivate", isPrivate)
        putOpt("torrentFilePath", torrentFilePath)
        putOpt("primaryRelativePath", primaryRelativePath)
        put("selectedIndices", JSONArray().apply { selectedIndices.forEach { put(it) } })
        put("trackers", JSONArray().apply { trackers.forEach { put(it) } })
    }.toString()

    companion object {
        fun fromJson(raw: String?): TorrentSource? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val obj = JSONObject(raw)
                val infoHash = obj.optString("infoHash", "").lowercase()
                if (infoHash.length != 40) return null
                val indicesArr = obj.optJSONArray("selectedIndices")
                val indices = if (indicesArr != null) {
                    (0 until indicesArr.length()).map { indicesArr.getInt(it) }
                } else {
                    emptyList()
                }
                val trackersArr = obj.optJSONArray("trackers")
                val trackers = if (trackersArr != null) {
                    (0 until trackersArr.length()).mapNotNull { trackersArr.optString(it).takeIf(String::isNotBlank) }
                } else {
                    emptyList()
                }
                TorrentSource(
                    infoHash = infoHash,
                    sourceUri = obj.optString("sourceUri", ""),
                    displayName = obj.optString("displayName", infoHash),
                    saveDir = obj.optString("saveDir", ""),
                    totalBytes = obj.optLong("totalBytes", 0L),
                    wantedBytes = obj.optLong("wantedBytes", 0L),
                    selectedIndices = indices,
                    totalFileCount = obj.optInt("totalFileCount", 0),
                    trackers = trackers,
                    isPrivate = obj.optBoolean("isPrivate", false),
                    torrentFilePath = obj.optString("torrentFilePath").takeIf { it.isNotBlank() },
                    primaryRelativePath = obj.optString("primaryRelativePath").takeIf { it.isNotBlank() }
                )
            }.getOrNull()
        }
    }
}
