package com.jhaiian.clint.downloads.ytdlp

import org.json.JSONObject

data class YtDlpFormatOption(
    val id: String,
    val label: String,
    val height: Int?,
    val extension: String,
    val formatSelector: String,
    val isAudioOnly: Boolean,
    val estimatedBytes: Long?,
    val extractAudioFormat: String? = null
)

data class YtDlpMediaInfo(
    val sourceUrl: String,
    val canonicalUrl: String,
    val platform: MediaPlatform,
    val videoId: String?,
    val title: String,
    val uploader: String?,
    val durationSeconds: Long?,
    val thumbnailUrl: String?,
    val options: List<YtDlpFormatOption>,
    val isLive: Boolean = false
)

enum class YtDlpErrorKind {
    PRIVATE_OR_LOGIN,
    AGE_RESTRICTED,
    REGION_BLOCKED,
    UNAVAILABLE,
    PARSE_OR_UNSUPPORTED,
    DRM_PROTECTED,
    NETWORK,
    LIVE_UNSUPPORTED,
    ENGINE_INIT,
    INVALID_OUTPUT,
    UNKNOWN
}

data class YtDlpError(
    val kind: YtDlpErrorKind,
    val detail: String = ""
)

sealed class YtDlpProgress {
    data object Preparing : YtDlpProgress()
    data class Downloading(
        val percent: Float,
        val downloadedBytes: Long?,
        val totalBytes: Long?,
        val speedBytesPerSec: Long?,
        val etaSeconds: Long?
    ) : YtDlpProgress()
    data class Merging(val rawLine: String = "") : YtDlpProgress()
    data class ExtractingAudio(val rawLine: String = "") : YtDlpProgress()
}

data class YtDlpSource(
    val sourceUrl: String,
    val platform: String,
    val videoId: String?,
    val formatId: String,
    val formatSelector: String,
    val formatLabel: String,
    val extension: String,
    val isAudioOnly: Boolean,
    val extractAudioFormat: String? = null,
    val height: Int? = null,
    val thumbnailUrl: String? = null,
    val durationSeconds: Long? = null,
    val uploader: String? = null,
    val estimatedBytes: Long? = null
) {
    fun toJson(): String = JSONObject().apply {
        put("sourceUrl", sourceUrl)
        put("platform", platform)
        putOpt("videoId", videoId)
        put("formatId", formatId)
        put("formatSelector", formatSelector)
        put("formatLabel", formatLabel)
        put("extension", extension)
        put("isAudioOnly", isAudioOnly)
        putOpt("extractAudioFormat", extractAudioFormat)
        putOpt("height", height)
        putOpt("thumbnailUrl", thumbnailUrl)
        putOpt("durationSeconds", durationSeconds)
        putOpt("uploader", uploader)
        putOpt("estimatedBytes", estimatedBytes)
    }.toString()

    companion object {
        fun fromJson(json: String?): YtDlpSource? {
            if (json.isNullOrBlank()) return null
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            val sourceUrl = o.optString("sourceUrl").takeIf { it.isNotBlank() } ?: return null
            val formatSelector = o.optString("formatSelector").takeIf { it.isNotBlank() } ?: return null
            return YtDlpSource(
                sourceUrl = sourceUrl,
                platform = o.optString("platform", MediaPlatform.YOUTUBE.name),
                videoId = o.optStringOrNull("videoId"),
                formatId = o.optString("formatId", "best"),
                formatSelector = formatSelector,
                formatLabel = o.optString("formatLabel", "Best"),
                extension = o.optString("extension", "mp4"),
                isAudioOnly = o.optBoolean("isAudioOnly", false),
                extractAudioFormat = o.optStringOrNull("extractAudioFormat"),
                height = o.optIntOrNull("height"),
                thumbnailUrl = o.optStringOrNull("thumbnailUrl"),
                durationSeconds = o.optLongOrNull("durationSeconds"),
                uploader = o.optStringOrNull("uploader"),
                estimatedBytes = o.optLongOrNull("estimatedBytes")
            )
        }

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (has(key) && !isNull(key)) getString(key).takeIf { it.isNotBlank() } else null

        private fun JSONObject.optIntOrNull(key: String): Int? =
            if (has(key) && !isNull(key)) getInt(key) else null

        private fun JSONObject.optLongOrNull(key: String): Long? =
            if (has(key) && !isNull(key)) getLong(key) else null
    }
}
