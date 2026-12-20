package com.jhaiian.clint.downloads.ytdlp

import kotlin.math.roundToLong

/**
 * Pure-Kotlin parser for real `yt-dlp` progress output and error classification.
 */
object YtDlpOutputParser {

    private val PROGRESS_REGEX = Regex(
        """\[download]\s+(\d+(?:\.\d+)?)%\s+of\s+~?\s*(\d+(?:\.\d+)?)([KMG]?i?B)(?:\s+at\s+(\d+(?:\.\d+)?)([KMG]?i?B)/s)?(?:\s+ETA\s+(\d+):(\d{2})(?::(\d{2}))?)?""",
        RegexOption.IGNORE_CASE
    )

    private val FINISHED_REGEX = Regex(
        """\[download]\s+100(?:\.0+)?%\s+of\s+~?\s*(\d+(?:\.\d+)?)([KMG]?i?B)""",
        RegexOption.IGNORE_CASE
    )

    fun parseLine(line: String?): YtDlpProgress? {
        if (line.isNullOrBlank()) return null
        val trimmed = line.trim()

        if (trimmed.startsWith("[Merger]", true) || trimmed.contains("Merging formats into", true) ||
            trimmed.startsWith("[Fixup", true)
        ) {
            return YtDlpProgress.Merging(trimmed)
        }

        if (trimmed.startsWith("[ExtractAudio]", true) || trimmed.contains("Extracting audio", true)) {
            return YtDlpProgress.ExtractingAudio(trimmed)
        }

        PROGRESS_REGEX.find(trimmed)?.let { m ->
            val pct = m.groupValues[1].toFloatOrNull()?.coerceIn(0f, 100f) ?: return null
            val total = parseBytes(m.groupValues[2], m.groupValues[3])
            val downloaded = total?.let { ((it * pct) / 100.0).roundToLong() }
            val speed = if (m.groupValues[4].isNotEmpty() && m.groupValues[5].isNotEmpty()) {
                parseBytes(m.groupValues[4], m.groupValues[5])
            } else null
            val eta = parseEtaSeconds(m.groupValues[6], m.groupValues[7], m.groupValues[8])
            return YtDlpProgress.Downloading(
                percent = pct,
                downloadedBytes = downloaded,
                totalBytes = total,
                speedBytesPerSec = speed,
                etaSeconds = eta
            )
        }

        FINISHED_REGEX.find(trimmed)?.let { m ->
            val total = parseBytes(m.groupValues[1], m.groupValues[2])
            return YtDlpProgress.Downloading(
                percent = 100f,
                downloadedBytes = total,
                totalBytes = total,
                speedBytesPerSec = null,
                etaSeconds = 0L
            )
        }

        return null
    }

    fun classifyError(rawStderr: String?): YtDlpError {
        val text = rawStderr.orEmpty().trim()
        val lower = text.lowercase()
        val concise = extractErrorLine(text)

        val kind = when {
            lower.contains("drm") || lower.contains("widevine") || lower.contains("encrypted") ->
                YtDlpErrorKind.DRM_PROTECTED
            lower.contains("sign in to confirm your age") || lower.contains("age-restricted") ||
                lower.contains("age restricted") ->
                YtDlpErrorKind.AGE_RESTRICTED
            lower.contains("private video") || lower.contains("this video is private") ||
                lower.contains("login required") || lower.contains("log in") ||
                lower.contains("sign in") || lower.contains("members-only") ||
                lower.contains("cookies-from-browser") || lower.contains("must be logged in") ||
                lower.contains("only available for registered") ->
                YtDlpErrorKind.PRIVATE_OR_LOGIN
            lower.contains("available in your country") || lower.contains("geo") ||
                lower.contains("blocked it in your country") || lower.contains("region") ->
                YtDlpErrorKind.REGION_BLOCKED
            lower.contains("this live event") || lower.contains("is live") ||
                lower.contains("live stream") ->
                YtDlpErrorKind.LIVE_UNSUPPORTED
            lower.contains("cannot parse data") || lower.contains("no video formats found") ||
                lower.contains("unsupported url") || lower.contains("unable to extract") ->
                YtDlpErrorKind.PARSE_OR_UNSUPPORTED
            lower.contains("video unavailable") || lower.contains("has been removed") ||
                lower.contains("does not exist") || lower.contains("http error 404") ||
                lower.contains("not found") || lower.contains("no longer available") ->
                YtDlpErrorKind.UNAVAILABLE
            lower.contains("unable to download webpage") || lower.contains("timed out") ||
                lower.contains("timeout") || lower.contains("connection reset") ||
                lower.contains("temporary failure in name resolution") ||
                lower.contains("network is unreachable") || lower.contains("no address associated") ||
                lower.contains("http error 5") || lower.contains("http error 429") ->
                YtDlpErrorKind.NETWORK
            else -> YtDlpErrorKind.UNKNOWN
        }
        return YtDlpError(kind, concise)
    }

    fun parseBytes(numberStr: String, unitStr: String): Long? {
        val value = numberStr.toDoubleOrNull() ?: return null
        val multiplier = when (unitStr.uppercase()) {
            "B" -> 1.0
            "KIB" -> 1024.0
            "MIB" -> 1024.0 * 1024.0
            "GIB" -> 1024.0 * 1024.0 * 1024.0
            "KB" -> 1000.0
            "MB" -> 1000.0 * 1000.0
            "GB" -> 1000.0 * 1000.0 * 1000.0
            else -> return null
        }
        return (value * multiplier).roundToLong().takeIf { it >= 0L }
    }

    private fun parseEtaSeconds(p1: String, p2: String, p3: String): Long? {
        if (p1.isEmpty() || p2.isEmpty()) return null
        val a = p1.toLongOrNull() ?: return null
        val b = p2.toLongOrNull() ?: return null
        return if (p3.isNotEmpty()) {
            val c = p3.toLongOrNull() ?: return null
            a * 3600L + b * 60L + c
        } else {
            a * 60L + b
        }
    }

    private fun extractErrorLine(text: String): String {
        if (text.isBlank()) return ""
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val errorLine = lines.lastOrNull { it.startsWith("ERROR:", ignoreCase = true) }
            ?: lines.lastOrNull()
            ?: ""
        return errorLine.removePrefix("ERROR:").removePrefix("error:").trim().take(240)
    }
}