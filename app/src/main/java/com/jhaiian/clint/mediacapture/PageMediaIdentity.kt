package com.jhaiian.clint.mediacapture

import com.jhaiian.clint.downloads.ytdlp.MediaPlatform
import com.jhaiian.clint.downloads.ytdlp.YtFbUrlMatcher
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin canonical page/video identity helper used across all websites
 * (YouTube, Facebook Reels/videos, TikTok, Instagram, and general sites)
 * to decide when navigation genuinely switched to a different video/page.
 */
object PageMediaIdentity {

    private val FACEBOOK_HOSTS = setOf(
        "facebook.com",
        "www.facebook.com",
        "m.facebook.com",
        "mbasic.facebook.com",
        "web.facebook.com",
        "touch.facebook.com",
        "fb.com",
        "www.fb.com",
        "fb.watch",
        "www.fb.watch"
    )

    private val NOISE_PARAMS = setOf(
        "fbclid",
        "gclid",
        "dclid",
        "msclkid",
        "mc_cid",
        "mc_eid",
        "si",
        "feature",
        "t",
        "start",
        "ref",
        "ref_src",
        "ref_url",
        "refid",
        "mibextid",
        "sfnsn",
        "rdid",
        "share_url",
        "__tn__",
        "notif_id",
        "notif_t",
        "ab_channel",
        "pp",
        "playnext",
        "continue",
        "shuffle",
        "list",
        "index",
        "start_radio",
        "igsh",
        "igshid"
    )

    fun isFacebookHost(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val host = parseUri(url)?.host?.lowercase()?.trimEnd('.') ?: return false
        return host in FACEBOOK_HOSTS || host.endsWith(".facebook.com")
    }

    /**
     * Returns the single YouTube video ID if [url] points to an individual video/Short/live page.
     * Returns null for YouTube home feed, search results, channel pages, and non-YouTube URLs.
     */
    fun youtubeVideoId(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val matched = YtFbUrlMatcher.extract(url) ?: return null
        return if (matched.platform == MediaPlatform.YOUTUBE) matched.videoId else null
    }

    /**
     * Derives a canonical identity key for [url], ignoring `#fragment` and tracking/playback
     * noise parameters (`utm_*`, `fbclid`, `gclid`, `si`, `feature`, `t`, `start`, `ref`, etc.).
     */
    fun canonicalKey(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val trimmed = url.trim()
        val matched = YtFbUrlMatcher.extract(trimmed)
        if (matched != null && !matched.videoId.isNullOrBlank()) {
            return when (matched.platform) {
                MediaPlatform.YOUTUBE -> "yt:${matched.videoId}"
                MediaPlatform.FACEBOOK -> "fb:${matched.videoId}"
            }
        }
        val uri = parseUri(trimmed) ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
        val rawPath = uri.rawPath.orEmpty().ifEmpty { "/" }
        val normalizedPath = if (rawPath.length > 1) rawPath.trimEnd('/') else rawPath
        val keptParams = parseQueryParams(uri.rawQuery)
            .filterKeys { key ->
                val lower = key.lowercase()
                !lower.startsWith("utm_") && lower !in NOISE_PARAMS
            }
            .toSortedMap()
        return if (keptParams.isEmpty()) {
            "$scheme://$host$normalizedPath"
        } else {
            val query = keptParams.entries.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }
            "$scheme://$host$normalizedPath?$query"
        }
    }

    fun isSameIdentity(previousUrl: String?, nextUrl: String?): Boolean {
        val prev = canonicalKey(previousUrl) ?: return false
        val next = canonicalKey(nextUrl) ?: return false
        return prev == next
    }

    /**
     * Returns true only when the canonical page/video identity genuinely changed.
     * Prevents false resets on duplicate callbacks, `#comments` hashes, `&t=45`, `&si=...`,
     * `&fbclid=...`, or `utm_*` updates for the same video/page.
     */
    fun shouldReset(previousUrl: String?, nextUrl: String?): Boolean {
        val prev = canonicalKey(previousUrl)
        val next = canonicalKey(nextUrl)
        if (prev == null && next == null) return false
        return prev != next
    }

    private fun parseUri(raw: String): URI? = try {
        URI(raw)
    } catch (_: Exception) {
        null
    }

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
