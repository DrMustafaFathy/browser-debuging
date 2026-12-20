package com.jhaiian.clint.downloads.ytdlp

import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin filename sanitizer preserving Arabic/Unicode characters,
 * stripping illegal filesystem and Bidi override chars, and enforcing
 * surrogate-pair-safe character and UTF-8 byte caps.
 */
object FilenameSanitizer {

    private const val DEFAULT_MAX_CHARS = 96
    private const val DEFAULT_MAX_UTF8_BYTES = 180

    private val ILLEGAL_CHARS = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
    private val MULTI_SPACE_REGEX = Regex("[\\s]+")
    private val MULTI_UNDERSCORE_REGEX = Regex("_+")

    fun sanitizeBaseName(
        rawTitle: String?,
        fallbackId: String? = null,
        maxChars: Int = DEFAULT_MAX_CHARS,
        maxUtf8Bytes: Int = DEFAULT_MAX_UTF8_BYTES
    ): String {
        val cleaned = clean(rawTitle.orEmpty())
        val base = cleaned.ifBlank {
            val safeId = clean(fallbackId.orEmpty()).replace(' ', '_')
            if (safeId.isNotBlank()) "video_$safeId" else "video_media"
        }
        return truncateSafely(base, maxChars, maxUtf8Bytes)
            .trimEnd('.', ' ', '_')
            .ifBlank { "video_media" }
    }

    fun buildFilename(
        title: String?,
        extension: String,
        qualityTag: String? = null,
        fallbackId: String? = null
    ): String {
        val ext = extension.trim().trimStart('.').lowercase()
            .filter { it in 'a'..'z' || it in '0'..'9' }
            .ifBlank { "mp4" }
        val tag = qualityTag?.let { clean(it) }?.takeIf { it.isNotBlank() }
        val suffix = if (tag != null) " [$tag]" else ""
        val reservedBytes = suffix.toByteArray(StandardCharsets.UTF_8).size + ext.length + 1
        val reservedChars = suffix.length + ext.length + 1
        val base = sanitizeBaseName(
            rawTitle = title,
            fallbackId = fallbackId,
            maxChars = (DEFAULT_MAX_CHARS - reservedChars).coerceAtLeast(24),
            maxUtf8Bytes = (DEFAULT_MAX_UTF8_BYTES - reservedBytes).coerceAtLeast(48)
        )
        return "$base$suffix.$ext"
    }

    private fun clean(input: String): String {
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            val code = ch.code
            val isControl = code in 0x00..0x1F || code == 0x7F
            val isBidi = code == 0x200E || code == 0x200F || code == 0x061C ||
                code in 0x202A..0x202E || code in 0x2066..0x2069 || code == 0xFEFF
            when {
                isControl || isBidi -> {}
                ch in ILLEGAL_CHARS -> sb.append(' ')
                ch == '\u00A0' -> sb.append(' ')
                else -> sb.append(ch)
            }
            i++
        }
        return sb.toString()
            .replace(MULTI_SPACE_REGEX, " ")
            .replace(MULTI_UNDERSCORE_REGEX, "_")
            .trim(' ', '.', '_', '-')
    }

    private fun truncateSafely(input: String, maxChars: Int, maxUtf8Bytes: Int): String {
        if (maxChars <= 0 || maxUtf8Bytes <= 0) return ""
        val out = StringBuilder(minOf(input.length, maxChars))
        var bytesUsed = 0
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            val charCount = Character.charCount(cp)
            val cpBytes = utf8ByteLength(cp)
            if (out.length + charCount > maxChars || bytesUsed + cpBytes > maxUtf8Bytes) {
                break
            }
            out.appendCodePoint(cp)
            bytesUsed += cpBytes
            i += charCount
        }
        return out.toString()
    }

    private fun utf8ByteLength(codePoint: Int): Int = when {
        codePoint <= 0x7F -> 1
        codePoint <= 0x7FF -> 2
        codePoint <= 0xFFFF -> 3
        else -> 4
    }
}
