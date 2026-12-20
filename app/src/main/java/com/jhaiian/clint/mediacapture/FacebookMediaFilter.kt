package com.jhaiian.clint.mediacapture

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Snapshot of the currently active/playing HTML5 `<video>` element on Facebook,
 * reported by lightweight read-only JS in `media_scanner.js`.
 */
data class ActiveVideoContext(
    val pageUrl: String = "",
    val sourceKey: String = "",
    val activeSrcs: Set<String> = emptySet(),
    val poster: String = "",
    val title: String = "",
    val width: Int? = null,
    val height: Int? = null,
    val switchedAtMillis: Long = 0L,
    val updatedAtMillis: Long = 0L
)

/**
 * Pure-Kotlin helper that:
 * 1. Validates genuine subtitle URLs/MIMEs/payloads and rejects fake `.srt` / stub entries.
 * 2. Deduplicates Facebook byte-range/chunk URLs (`bytestart`, `byteend`, `range`).
 * 3. Isolates only the active/playing Facebook video or Reel (plus its paired audio track)
 *    while leaving non-Facebook multi-video sites completely untouched.
 */
object FacebookMediaFilter {

    const val MIN_SUBTITLE_BYTES = 128L

    val SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa", "ttml")

    private val GENUINE_SUBTITLE_MIMES = setOf(
        "application/x-subrip",
        "text/vtt",
        "application/ttml+xml",
        "text/ttml+xml",
        "text/x-ssa",
        "text/ssa"
    )

    private val REJECTED_SUBTITLE_MIME_EXACT = setOf(
        "text/html",
        "application/json",
        "text/javascript",
        "application/javascript",
        "application/x-javascript",
        "text/css"
    )

    private val RANGE_PARAMS = setOf("bytestart", "byteend", "range")

    private val FACEBOOK_SUBTITLE_STUB_MARKERS = listOf(
        "/captions/empty",
        "/subtitles/empty",
        "/api/graphql",
        "/ajax/",
        "/logging",
        "placeholder",
        "auto_caption_stub",
        "dummy"
    )

    private val CUE_MARKER_REGEX = Regex(
        """(?:\d{1,2}:)?\d{1,2}:\d{2}[.,]\d{1,3}\s*-->\s*(?:\d{1,2}:)?\d{1,2}:\d{2}[.,]\d{1,3}|^WEBVTT\b|^Dialogue:|<tt[\s>]""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
    )

    /** Returns the lowercased file extension from the URL **path** only (never query params). */
    fun pathExtension(rawUrl: String?): String {
        if (rawUrl.isNullOrBlank()) return ""
        val path = runCatching { URI(rawUrl.trim()).rawPath }.getOrNull().orEmpty()
        val lastSeg = path.substringAfterLast('/')
        val dot = lastSeg.lastIndexOf('.')
        return if (dot >= 0 && dot < lastSeg.length - 1) {
            lastSeg.substring(dot + 1).lowercase()
        } else {
            ""
        }
    }

    fun isGenuineSubtitleExtension(ext: String?): Boolean =
        !ext.isNullOrBlank() && ext.lowercase() in SUBTITLE_EXTENSIONS

    fun isHttpUrl(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        val scheme = runCatching { URI(rawUrl.trim()).scheme?.lowercase() }.getOrNull() ?: return false
        return scheme == "http" || scheme == "https"
    }

    fun isRejectedSubtitleMime(contentType: String?): Boolean {
        val ct = normalizeMime(contentType) ?: return false
        if (ct in REJECTED_SUBTITLE_MIME_EXACT) return true
        if (ct.contains("javascript") || ct.contains("json")) return true
        return ct.startsWith("image/") || ct.startsWith("video/") || ct.startsWith("audio/")
    }

    fun isGenuineSubtitleMime(contentType: String?): Boolean {
        val ct = normalizeMime(contentType) ?: return false
        if (isRejectedSubtitleMime(ct)) return false
        return ct in GENUINE_SUBTITLE_MIMES
    }

    fun isFacebookPlaceholderSubtitleUrl(rawUrl: String?): Boolean {
        if (!isHttpUrl(rawUrl)) return true
        val lower = rawUrl!!.trim().lowercase()
        return FACEBOOK_SUBTITLE_STUB_MARKERS.any { lower.contains(it) }
    }

    /**
     * Strict validation of a fetched subtitle response payload.
     * Rejects known `<128B` responses, rejected MIMEs, HTML/JSON bodies, and bodies without cue markers.
     */
    fun isValidSubtitlePayload(
        bodyText: String?,
        contentLength: Long? = null,
        contentType: String? = null
    ): Boolean {
        if (isRejectedSubtitleMime(contentType)) return false
        if (contentLength != null && contentLength < MIN_SUBTITLE_BYTES) return false
        if (bodyText == null) return true
        val trimmed = bodyText.removePrefix("\uFEFF").trim()
        if (trimmed.isEmpty()) return false
        if (bodyText.toByteArray(Charsets.UTF_8).size < MIN_SUBTITLE_BYTES && !CUE_MARKER_REGEX.containsMatchIn(trimmed)) {
            return false
        }
        val lowerHead = trimmed.take(64).lowercase()
        if (lowerHead.startsWith("<!doctype") || lowerHead.startsWith("<html") ||
            lowerHead.startsWith("{") || lowerHead.startsWith("[")
        ) {
            return false
        }
        return CUE_MARKER_REGEX.containsMatchIn(trimmed)
    }

    fun shouldAcceptSubtitleCandidate(
        url: String?,
        pageUrl: String?,
        contentType: String?,
        contentLength: Long?,
        fromTrackTag: Boolean,
        confirmedValidPayload: Boolean
    ): Boolean {
        if (!isHttpUrl(url)) return false
        if (isRejectedSubtitleMime(contentType)) return false
        if (contentLength != null && contentLength < MIN_SUBTITLE_BYTES) return false
        val hasGenuineExt = isGenuineSubtitleExtension(pathExtension(url))
        val hasGenuineMime = isGenuineSubtitleMime(contentType)
        if (!hasGenuineExt && !hasGenuineMime) return false
        if (PageMediaIdentity.isFacebookHost(pageUrl) || PageMediaIdentity.isFacebookHost(url)) {
            if (isFacebookPlaceholderSubtitleUrl(url)) return false
            return confirmedValidPayload || (fromTrackTag && (hasGenuineMime || contentLength == null || contentLength >= MIN_SUBTITLE_BYTES))
        }
        return true
    }

    fun shouldKeepSubtitleInFacebookList(media: DetectedMedia): Boolean {
        if (media.kind != MediaKind.SUBTITLE) return true
        return shouldAcceptSubtitleCandidate(
            url = media.url,
            pageUrl = media.pageUrl,
            contentType = media.mimeType,
            contentLength = media.sizeBytes,
            fromTrackTag = media.fromTrackTag,
            confirmedValidPayload = media.subtitleVerified || (media.cueCount ?: 0) > 0
        )
    }

    /** Normalized subtitle dedupe key: lowercased URL path + language/label (ignoring query tokens). */
    fun normalizeSubtitleKey(media: DetectedMedia): String {
        val uri = runCatching { URI(media.url) }.getOrNull()
        val host = uri?.host?.lowercase().orEmpty()
        val path = uri?.rawPath?.lowercase().orEmpty().ifBlank { media.url.substringBefore('?').lowercase() }
        val lang = media.language?.trim()?.lowercase().orEmpty()
        val label = media.label?.trim()?.lowercase().orEmpty()
        return "sub:$host$path#$lang#$label"
    }

    /** Strips byte-range chunk query params (`bytestart`, `byteend`, `range`) so chunks collapse to one URL. */
    fun stripRangeParams(rawUrl: String): String {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return rawUrl.trim()
        val query = uri.rawQuery ?: return rawUrl.substringBefore('#')
        val kept = parseQueryParams(query).filterKeys { it.lowercase() !in RANGE_PARAMS }
        return try {
            val newQuery = if (kept.isEmpty()) null else kept.entries.joinToString("&") { (k, v) ->
                if (v.isEmpty()) encode(k) else "${encode(k)}=${encode(v)}"
            }
            URI(uri.scheme, uri.authority, uri.path, newQuery, null).toString()
        } catch (_: Exception) {
            rawUrl.substringBefore('#')
        }
    }

    fun facebookDedupeKey(media: DetectedMedia): String {
        if (media.kind == MediaKind.SUBTITLE) return normalizeSubtitleKey(media)
        val cleanUrl = stripRangeParams(media.url)
        return if (media.groupUrl != null && media.url == media.groupUrl) {
            "$cleanUrl#${media.width}x${media.height}#${media.bandwidthBitsPerSec}#${media.mimeType}#${media.representationId}#${media.language}"
        } else {
            cleanUrl
        }
    }

    /**
     * Filters and deduplicates captured items strictly for Facebook hosts.
     * For all non-Facebook hosts, returns [items] unchanged.
     */
    fun filter(
        items: List<DetectedMedia>,
        pageUrl: String?,
        activeContext: ActiveVideoContext?
    ): List<DetectedMedia> {
        if (items.isEmpty() || !PageMediaIdentity.isFacebookHost(pageUrl)) return items

        // 1. Exclude fake/unconfirmed subtitles before counting or listing.
        val withoutFakeSubs = items.filter { it.kind != MediaKind.SUBTITLE || shouldKeepSubtitleInFacebookList(it) }

        // 2. Scope by canonical Reel/video sourceKey so stale previous-Reel captures drop immediately.
        val currentKey = PageMediaIdentity.canonicalKey(pageUrl)
        val keyScoped = if (currentKey != null) {
            val matching = withoutFakeSubs.filter {
                val itemKey = PageMediaIdentity.canonicalKey(it.pageUrl)
                itemKey == null || itemKey == currentKey
            }
            matching.ifEmpty { withoutFakeSubs }
        } else {
            withoutFakeSubs
        }

        // 3. Collapse byte-range / chunk duplicates, keeping the entry with the richest metadata.
        val deduped = dedupePreferringBest(keyScoped)

        // 4. Separate genuine subtitles from video/audio streams.
        val mediaOnly = deduped.filter { it.kind != MediaKind.SUBTITLE }
        val validSubs = deduped.filter { it.kind == MediaKind.SUBTITLE }
        if (mediaOnly.isEmpty()) return validSubs

        val filteredMedia = isolateActiveStreams(mediaOnly, activeContext)

        // 5. Safe fallback: never return an empty list if non-subtitle captures exist for this page.
        val finalMedia = filteredMedia.ifEmpty { fallbackLatestMedia(mediaOnly) }
        return finalMedia + validSubs
    }

    private fun isolateActiveStreams(
        mediaOnly: List<DetectedMedia>,
        activeContext: ActiveVideoContext?
    ): List<DetectedMedia> {
        if (activeContext == null) {
            return collapseUnrelatedStreams(mediaOnly)
        }

        // Priority 1: Direct URL match against the active <video>.currentSrc / <source> URLs.
        val activeCleanSrcs = activeContext.activeSrcs
            .filter { isHttpUrl(it) }
            .map { stripRangeParams(it) }
            .toSet()

        if (activeCleanSrcs.isNotEmpty()) {
            val matchedVideos = mediaOnly.filter {
                it.kind == MediaKind.VIDEO && (
                    stripRangeParams(it.url) in activeCleanSrcs ||
                        (it.groupUrl != null && stripRangeParams(it.groupUrl) in activeCleanSrcs)
                    )
            }
            if (matchedVideos.isNotEmpty()) {
                val matchedGroups = matchedVideos.mapNotNull { it.groupUrl?.let(::stripRangeParams) }.toSet()
                val pairedAudio = mediaOnly.filter { audio ->
                    audio.kind == MediaKind.AUDIO && (
                        (audio.groupUrl != null && stripRangeParams(audio.groupUrl) in matchedGroups) ||
                            matchedVideos.any { v -> kotlin.math.abs(audio.detectedAtMillis - v.detectedAtMillis) <= 4_000L }
                        )
                }
                return matchedVideos + pairedAudio
            }
        }

        // Priority 2: Pure MSE/DASH streams (where <video>.currentSrc is blob:) scoped by Reel switch window.
        val windowStart = if (activeContext.switchedAtMillis > 0L) activeContext.switchedAtMillis - 1_500L else 0L
        val windowed = if (windowStart > 0L) {
            mediaOnly.filter { it.detectedAtMillis >= windowStart }
        } else {
            mediaOnly
        }
        if (windowed.isEmpty()) return emptyList()
        return collapseUnrelatedStreams(windowed)
    }

    /**
     * When multiple unrelated progressive/DASH videos were preloaded for the Facebook feed,
     * keep the single most recent video (or manifest group with all its quality/audio variants)
     * plus its paired audio track.
     */
    private fun collapseUnrelatedStreams(mediaOnly: List<DetectedMedia>): List<DetectedMedia> {
        val videos = mediaOnly.filter { it.kind == MediaKind.VIDEO }
        val audios = mediaOnly.filter { it.kind == MediaKind.AUDIO }
        if (videos.isEmpty()) {
            return audios.maxByOrNull { it.detectedAtMillis }?.let(::listOf).orEmpty()
        }

        // If manifest-based (DASH/HLS) videos exist, pick the latest active group and keep its variants + audio.
        val latestVideo = videos.maxByOrNull { it.detectedAtMillis } ?: return emptyList()
        val activeGroup = latestVideo.groupUrl?.let(::stripRangeParams)
        if (activeGroup != null) {
            val groupVideos = videos.filter { it.groupUrl?.let(::stripRangeParams) == activeGroup }
            val groupAudios = audios.filter { it.groupUrl?.let(::stripRangeParams) == activeGroup }
            return groupVideos + groupAudios
        }

        // Progressive standalone videos: keep only the newest video + closest paired audio (if separate audio exists).
        val pairedAudio = audios
            .filter { kotlin.math.abs(it.detectedAtMillis - latestVideo.detectedAtMillis) <= 5_000L }
            .maxByOrNull { it.detectedAtMillis }
            ?: audios.maxByOrNull { it.detectedAtMillis }
        return listOfNotNull(latestVideo, pairedAudio)
    }

    private fun fallbackLatestMedia(mediaOnly: List<DetectedMedia>): List<DetectedMedia> {
        val latestVideo = mediaOnly.filter { it.kind == MediaKind.VIDEO }.maxByOrNull { it.detectedAtMillis }
        val latestAudio = mediaOnly.filter { it.kind == MediaKind.AUDIO }.maxByOrNull { it.detectedAtMillis }
        return listOfNotNull(latestVideo, latestAudio)
    }

    private fun dedupePreferringBest(items: List<DetectedMedia>): List<DetectedMedia> {
        val map = LinkedHashMap<String, DetectedMedia>()
        for (item in items) {
            val key = facebookDedupeKey(item)
            val existing = map[key]
            if (existing == null || metadataScore(item) >= metadataScore(existing)) {
                map[key] = item
            }
        }
        return map.values.toList()
    }

    private fun metadataScore(media: DetectedMedia): Int {
        var score = 0
        if (media.width != null && media.height != null) score += 4
        if (media.sizeBytes != null && media.sizeBytes > 0L) score += 3
        if (media.durationSeconds != null && media.durationSeconds > 0.0) score += 2
        if (media.bandwidthBitsPerSec != null && media.bandwidthBitsPerSec > 0L) score += 1
        if (media.subtitleVerified || (media.cueCount ?: 0) > 0) score += 4
        if (media.fromTrackTag) score += 2
        return score
    }

    private fun normalizeMime(contentType: String?): String? =
        contentType?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) decode(pair.substring(0, eq)) else decode(pair)
            val value = if (eq >= 0) decode(pair.substring(eq + 1)) else ""
            if (key.isNotEmpty()) result[key] = value
        }
        return result
    }

    private fun decode(s: String): String = try {
        URLDecoder.decode(s, StandardCharsets.UTF_8.name())
    } catch (_: Exception) {
        s
    }

    private fun encode(s: String): String = try {
        URLEncoder.encode(s, StandardCharsets.UTF_8.name())
    } catch (_: Exception) {
        s
    }
}
