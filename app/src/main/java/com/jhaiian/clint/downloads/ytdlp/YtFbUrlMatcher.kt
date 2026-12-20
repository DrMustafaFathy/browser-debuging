package com.jhaiian.clint.downloads.ytdlp

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

enum class MediaPlatform {
    YOUTUBE,
    FACEBOOK
}

data class MatchedMediaUrl(
    val url: String,
    val platform: MediaPlatform,
    val videoId: String? = null
)

/**
 * Pure-Kotlin matcher and canonicalizer for YouTube and Facebook video URLs.
 * Handles messy English/Arabic share text and strips YouTube playlist params
 * so downloads default to the single video (--no-playlist).
 */
object YtFbUrlMatcher {

    private val URL_REGEX = Regex("https?://[^\\s<>\"'\\u200E\\u200F\\u061C\\u202A-\\u202E\\u2066-\\u2069]+", RegexOption.IGNORE_CASE)
    private val TRAILING_PUNCTUATION = setOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '،', '؛', '؟', '»', '«', '”', '’', '"', '\'')

    private val YOUTUBE_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
    private val NUMERIC_ID_REGEX = Regex("^\\d{5,}$")
    private val SHARE_TOKEN_REGEX = Regex("^[A-Za-z0-9_-]{4,}$")

    private val YOUTUBE_HOSTS = setOf(
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
        "music.youtube.com",
        "gaming.youtube.com",
        "youtube-nocookie.com",
        "www.youtube-nocookie.com"
    )
    private val YOUTU_BE_HOSTS = setOf("youtu.be", "www.youtu.be")

    private val FACEBOOK_HOSTS = setOf(
        "facebook.com",
        "www.facebook.com",
        "m.facebook.com",
        "mbasic.facebook.com",
        "web.facebook.com",
        "touch.facebook.com",
        "fb.com",
        "www.fb.com"
    )
    private val FB_WATCH_HOSTS = setOf("fb.watch", "www.fb.watch")

    private val STRIP_YOUTUBE_PARAMS = setOf(
        "list",
        "index",
        "start_radio",
        "pp",
        "feature",
        "si",
        "ab_channel",
        "playnext",
        "continue",
        "shuffle"
    )

    private val STRIP_FACEBOOK_PARAMS = setOf(
        "rdid",
        "share_url",
        "mibextid",
        "sfnsn",
        "ref",
        "refid",
        "fbclid",
        "__tn__",
        "notif_id",
        "notif_t"
    )

    fun isSupported(rawText: String?): Boolean = extract(rawText) != null

    fun extract(rawText: String?): MatchedMediaUrl? {
        if (rawText.isNullOrBlank()) return null
        val cleanedText = stripBidiControls(rawText)
        val matches = URL_REGEX.findAll(cleanedText)
        for (match in matches) {
            val candidate = trimTrailingPunctuation(match.value)
            parseCandidate(candidate)?.let { return it }
        }
        return null
    }

    private fun parseCandidate(candidate: String): MatchedMediaUrl? {
        val uri = try {
            URI(candidate)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
        val rawPath = uri.rawPath.orEmpty()
        val segments = rawPath.split('/').filter { it.isNotEmpty() }
        val params = parseQueryParams(uri.rawQuery)

        return when {
            host in YOUTU_BE_HOSTS -> parseYoutuBe(segments)
            host in YOUTUBE_HOSTS || host.endsWith(".youtube.com") -> parseYouTube(host, segments, params)
            host in FB_WATCH_HOSTS -> parseFbWatch(segments)
            host in FACEBOOK_HOSTS || host.endsWith(".facebook.com") -> parseFacebook(segments, params)
            else -> null
        }
    }

    private fun parseYoutuBe(segments: List<String>): MatchedMediaUrl? {
        val id = segments.firstOrNull()?.takeIf { YOUTUBE_ID_REGEX.matches(it) } ?: return null
        return MatchedMediaUrl(
            url = "https://www.youtube.com/watch?v=$id",
            platform = MediaPlatform.YOUTUBE,
            videoId = id
        )
    }

    private fun parseYouTube(
        host: String,
        segments: List<String>,
        params: Map<String, String>
    ): MatchedMediaUrl? {
        if (segments.isEmpty()) return null
        val first = segments[0].lowercase()
        when (first) {
            "watch" -> {
                val id = params["v"]?.takeIf { YOUTUBE_ID_REGEX.matches(it) } ?: return null
                val baseHost = if (host == "music.youtube.com") "https://music.youtube.com" else "https://www.youtube.com"
                return MatchedMediaUrl(
                    url = "$baseHost/watch?v=$id",
                    platform = MediaPlatform.YOUTUBE,
                    videoId = id
                )
            }
            "shorts", "live", "embed", "v" -> {
                val id = segments.getOrNull(1)?.takeIf { YOUTUBE_ID_REGEX.matches(it) } ?: return null
                val canonical = when (first) {
                    "shorts" -> "https://www.youtube.com/shorts/$id"
                    "live" -> "https://www.youtube.com/live/$id"
                    else -> "https://www.youtube.com/watch?v=$id"
                }
                return MatchedMediaUrl(
                    url = canonical,
                    platform = MediaPlatform.YOUTUBE,
                    videoId = id
                )
            }
            else -> return null
        }
    }

    private fun parseFbWatch(segments: List<String>): MatchedMediaUrl? {
        val token = segments.firstOrNull()?.takeIf { SHARE_TOKEN_REGEX.matches(it) } ?: return null
        return MatchedMediaUrl(
            url = "https://fb.watch/$token/",
            platform = MediaPlatform.FACEBOOK,
            videoId = token
        )
    }

    private fun parseFacebook(
        segments: List<String>,
        params: Map<String, String>
    ): MatchedMediaUrl? {
        if (segments.isEmpty()) return null
        val lower = segments.map { it.lowercase() }
        val first = lower[0]

        // facebook.com/watch/?v=123456 or /watch/live/?v=...
        if (first == "watch") {
            val v = params["v"]?.takeIf { NUMERIC_ID_REGEX.matches(it) } ?: return null
            return MatchedMediaUrl(
                url = "https://www.facebook.com/watch/?v=$v",
                platform = MediaPlatform.FACEBOOK,
                videoId = v
            )
        }

        // facebook.com/video.php?v=123456
        if (first == "video.php") {
            val v = params["v"]?.takeIf { NUMERIC_ID_REGEX.matches(it) } ?: return null
            return MatchedMediaUrl(
                url = "https://www.facebook.com/watch/?v=$v",
                platform = MediaPlatform.FACEBOOK,
                videoId = v
            )
        }

        // facebook.com/reel/<id> or /reels/<id>
        if ((first == "reel" || first == "reels") && segments.size >= 2) {
            val id = segments[1].takeIf { NUMERIC_ID_REGEX.matches(it) || SHARE_TOKEN_REGEX.matches(it) } ?: return null
            return MatchedMediaUrl(
                url = "https://www.facebook.com/reel/$id",
                platform = MediaPlatform.FACEBOOK,
                videoId = id
            )
        }

        // facebook.com/share/v/<token>, /share/r/<token>, /share/<token>
        if (first == "share") {
            if (segments.size >= 3 && (lower[1] == "v" || lower[1] == "r")) {
                val token = segments[2].takeIf { SHARE_TOKEN_REGEX.matches(it) } ?: return null
                return MatchedMediaUrl(
                    url = "https://www.facebook.com/share/${lower[1]}/$token/",
                    platform = MediaPlatform.FACEBOOK,
                    videoId = token
                )
            }
            if (segments.size == 2) {
                val token = segments[1].takeIf { SHARE_TOKEN_REGEX.matches(it) } ?: return null
                return MatchedMediaUrl(
                    url = "https://www.facebook.com/share/$token/",
                    platform = MediaPlatform.FACEBOOK,
                    videoId = token
                )
            }
            return null
        }

        // facebook.com/videos/<id> or facebook.com/<user>/videos/<id> or /<user>/videos/<slug>/<id>
        val videosIdx = lower.indexOf("videos")
        if (videosIdx >= 0 && videosIdx + 1 < segments.size) {
            val numericId = segments.subList(videosIdx + 1, segments.size)
                .lastOrNull { NUMERIC_ID_REGEX.matches(it) }
                ?: return null
            val pathJoined = segments.joinToString("/")
            return MatchedMediaUrl(
                url = "https://www.facebook.com/$pathJoined",
                platform = MediaPlatform.FACEBOOK,
                videoId = numericId
            )
        }

        // facebook.com/story.php?story_fbid=...&id=...
        if (first == "story.php" || first == "permalink.php") {
            val storyId = params["story_fbid"]?.takeIf { it.isNotBlank() } ?: return null
            val filtered = params.filterKeys { it.lowercase() !in STRIP_FACEBOOK_PARAMS }
            val query = filtered.entries.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }
            return MatchedMediaUrl(
                url = "https://www.facebook.com/$first?$query",
                platform = MediaPlatform.FACEBOOK,
                videoId = storyId
            )
        }

        // Check leftover ?v=<numericId> only on known safe paths is not desired (avoid false positives)
        return null
    }

    fun stripTrackingParams(url: String, platform: MediaPlatform): String {
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return url
        }
        val query = uri.rawQuery ?: return url
        val strip = if (platform == MediaPlatform.YOUTUBE) STRIP_YOUTUBE_PARAMS else STRIP_FACEBOOK_PARAMS
        val kept = parseQueryParams(query).filterKeys { it.lowercase() !in strip }
        val newQuery = if (kept.isEmpty()) null else kept.entries.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }
        return URI(uri.scheme, uri.authority, uri.path, newQuery, null).toString()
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

    private fun trimTrailingPunctuation(raw: String): String {
        var end = raw.length
        while (end > 0 && raw[end - 1] in TRAILING_PUNCTUATION) {
            end--
        }
        return raw.substring(0, end)
    }

    private fun stripBidiControls(text: String): String = buildString(text.length) {
        for (ch in text) {
            val code = ch.code
            val isBidi = code == 0x200E || code == 0x200F || code == 0x061C ||
                code in 0x202A..0x202E || code in 0x2066..0x2069
            if (!isBidi) append(ch)
        }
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
