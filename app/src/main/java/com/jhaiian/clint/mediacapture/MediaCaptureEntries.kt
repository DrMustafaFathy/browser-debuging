package com.jhaiian.clint.mediacapture

import android.net.Uri
import com.jhaiian.clint.downloads.ytdlp.FilenameSanitizer
import com.jhaiian.clint.downloads.ytdlp.YtFbUrlMatcher
import com.jhaiian.clint.util.get
import com.jhaiian.clint.util.set

data class MediaCaptureEntry(
    val media: DetectedMedia,
    val audio: DetectedMedia?,
    val estimatedBytes: Long?,
    val containerExtension: String?
)

internal fun mediaCaptureEntry(media: DetectedMedia, audio: DetectedMedia? = null) = MediaCaptureEntry(
    media,
    audio,
    if (audio != null) optionEstimatedBytes(MediaCaptureOption(media, audio)) else media.estimate?.estimatedBytes,
    media.estimate?.containerExtension
)

fun mediaCaptureEntryBytes(entry: MediaCaptureEntry): Long? =
    optionEstimatedBytes(MediaCaptureOption(entry.media, entry.audio))

fun pickPairedAudio(media: DetectedMedia, all: List<DetectedMedia>): DetectedMedia? =
    compatibleAudioTracks(media, all).firstOrNull()

fun pickSoleSubtitle(media: DetectedMedia, all: List<DetectedMedia>): DetectedMedia? {
    val group = media.groupUrl ?: return null
    val subtitles = all.filter { it.kind == MediaKind.SUBTITLE && it.groupUrl == group }
    return subtitles.singleOrNull()
}

private val GENERIC_VIDEO_TITLE_REGEX = Regex(
    "^(?:facebook|fb|watch|reels?|videos?|home|play|pause|mute|unmute|muted|fullscreen|video player|media player|audio player|loading\\.{0,3}|untitled|document|about:blank|instagram|tiktok|twitter|x|youtube|shorts|original audio|live|hd|sd|sponsored)$",
    RegexOption.IGNORE_CASE
)
private val NOTIFICATION_PREFIX_REGEX = Regex("^\\(\\d+\\+?\\)\\s*")
private val SITE_SUFFIX_REGEX = Regex(
    "\\s+(?:[|\\-–—•·]\\s*(?:facebook|facebook watch|reels?|instagram|tiktok|youtube|twitter|x|vimeo|dailymotion|reddit|twitch)|on\\s+(?:facebook|instagram|tiktok|x|twitter))\\s*$",
    RegexOption.IGNORE_CASE
)
private val VIDEO_BY_REGEX = Regex("^video\\s+by\\s+", RegexOption.IGNORE_CASE)
private val GENERIC_URL_STEM_REGEX = Regex(
    "^(?:index|master|playlist|manifest|videoplayback|video|media|stream|chunk|segment|output|file|download|play|watch|\\d+p?|[0-9a-f]{24,})$",
    RegexOption.IGNORE_CASE
)
private val KNOWN_MEDIA_EXTENSIONS = setOf(
    "mp4", "m4v", "webm", "mkv", "mov", "3gp", "3g2", "flv", "avi", "wmv",
    "mp3", "m4a", "aac", "ogg", "oga", "opus", "flac", "wav", "weba"
)
private val PATH_VIDEO_ID_REGEX = Regex(
    "/(?:videos?|reels?|shorts|status|watch|embed|p|v)/([A-Za-z0-9_-]{5,})",
    RegexOption.IGNORE_CASE
)
private val NUMERIC_ID_SEGMENT_REGEX = Regex("^(\\d{5,})$")
private val ID_QUERY_KEYS = listOf("v", "vid", "video_id", "videoId", "item_id", "id")

fun suggestMediaCaptureFilename(
    media: DetectedMedia,
    pageTitle: String,
    containerExtension: String? = null,
    activeTitle: String? = null,
    pageUrl: String? = null
): String {
    if (media.kind == MediaKind.SUBTITLE) {
        val fromUrl = runCatching { Uri.parse(media.url).lastPathSegment }.getOrNull()
        if (!fromUrl.isNullOrBlank() && fromUrl.contains('.') && !fromUrl.endsWith(".m3u8") && !fromUrl.endsWith(".mpd")) {
            return fromUrl
        }
        val subExt = if (media.isHlsPlaylist || media.format.equals("HLS", true)) "vtt" else media.format.lowercase()
        val resolvedPageUrl = pageUrl ?: media.pageUrl
        return FilenameSanitizer.buildFilename(
            title = resolveMediaCaptureTitle(activeTitle, pageTitle),
            extension = subExt,
            fallbackId = extractVideoIdFallback(resolvedPageUrl, media.url)
        )
    }

    val urlSegment = runCatching { Uri.parse(media.url).lastPathSegment }.getOrNull().orEmpty()
    val urlExt = urlSegment.substringAfterLast('.', "").lowercase().takeIf { it in KNOWN_MEDIA_EXTENSIONS }
    val ext = when {
        media.format.equals("HLS", true) || media.format.equals("DASH", true) -> containerExtension ?: "mp4"
        urlExt != null -> urlExt
        else -> media.format.lowercase().ifBlank { "mp4" }
    }

    val resolvedPageUrl = pageUrl ?: media.pageUrl
    val resolvedTitle = resolveMediaCaptureTitle(activeTitle, pageTitle)
    val fallbackId = extractVideoIdFallback(resolvedPageUrl, media.url)

    return FilenameSanitizer.buildFilename(
        title = resolvedTitle,
        extension = ext,
        fallbackId = fallbackId
    )
}

internal fun resolveMediaCaptureTitle(activeTitle: String?, pageTitle: String?): String? =
    cleanVideoTitle(activeTitle) ?: cleanVideoTitle(pageTitle)

internal fun cleanVideoTitle(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    for (rawLine in raw.lineSequence()) {
        var line = rawLine.replace(Regex("\\s+"), " ").trim()
        if (line.isEmpty()) continue
        line = line.replace(NOTIFICATION_PREFIX_REGEX, "").trim()
        line = line.replace(SITE_SUFFIX_REGEX, "").trim()
        if (line.length < 2) continue
        if (GENERIC_VIDEO_TITLE_REGEX.matches(line)) continue
        if (VIDEO_BY_REGEX.containsMatchIn(line)) continue
        if (line.startsWith("http://", true) || line.startsWith("https://", true)) continue
        if (line.all { it.isDigit() }) continue
        return line
    }
    return null
}

internal fun extractVideoIdFallback(pageUrl: String?, mediaUrl: String?): String? {
    if (!pageUrl.isNullOrBlank()) {
        YtFbUrlMatcher.extract(pageUrl)?.videoId?.takeIf { it.isNotBlank() }?.let { return it }
        val uri = runCatching { Uri.parse(pageUrl) }.getOrNull()
        if (uri != null) {
            for (key in ID_QUERY_KEYS) {
                val value = runCatching { uri.getQueryParameter(key) }.getOrNull()?.trim()
                if (!value.isNullOrBlank() && value.length in 4..64) return value
            }
            val path = uri.path.orEmpty()
            PATH_VIDEO_ID_REGEX.find(path)?.groupValues?.getOrNull(1)?.let { return it }
            uri.pathSegments?.asReversed()?.firstOrNull { NUMERIC_ID_SEGMENT_REGEX.matches(it) }?.let { return it }
        }
    }
    if (!mediaUrl.isNullOrBlank()) {
        val seg = runCatching { Uri.parse(mediaUrl).lastPathSegment }.getOrNull().orEmpty()
        val stem = seg.substringBeforeLast('.').trim()
        if (stem.length >= 4 && !GENERIC_URL_STEM_REGEX.matches(stem)) {
            return stem.take(64)
        }
    }
    return null
}

fun isMediaCaptureManifestBased(media: DetectedMedia): Boolean =
    media.kind != MediaKind.SUBTITLE && media.groupUrl != null &&
        (media.format.equals("HLS", true) || media.format.equals("DASH", true))
