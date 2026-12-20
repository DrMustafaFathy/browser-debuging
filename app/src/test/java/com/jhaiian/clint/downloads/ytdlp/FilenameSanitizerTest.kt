package com.jhaiian.clint.downloads.ytdlp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class FilenameSanitizerTest {

    @Test
    fun preservesArabicCharactersAndStripsIllegalAndBidiChars() {
        val dirty = "\u202Eشرح: أفضل/تطبيق\\متصفح*؟\"<>|؟\u200F  "
        val clean = FilenameSanitizer.sanitizeBaseName(dirty)
        assertFalse(clean.contains('\u202E'))
        assertFalse(clean.contains('\u200F'))
        assertFalse(clean.contains('/'))
        assertFalse(clean.contains('\\'))
        assertFalse(clean.contains(':'))
        assertFalse(clean.contains('*'))
        assertFalse(clean.contains('"'))
        assertFalse(clean.contains('<'))
        assertFalse(clean.contains('>'))
        assertFalse(clean.contains('|'))
        assertTrue(clean.contains("شرح"))
        assertTrue(clean.contains("متصفح"))
    }

    @Test
    fun truncatesArabicAndEmojiWithoutSplittingSurrogatePairs() {
        val longTitle = "فيديو تجربة ".repeat(30) + "🎬🎥🔥".repeat(20)
        val sanitized = FilenameSanitizer.sanitizeBaseName(longTitle, maxChars = 60, maxUtf8Bytes = 100)
        assertTrue(sanitized.length <= 60)
        assertTrue(sanitized.toByteArray(StandardCharsets.UTF_8).size <= 100)
        // Ensure no lone high/low surrogate exists
        for (i in sanitized.indices) {
            val ch = sanitized[i]
            if (ch.isHighSurrogate()) {
                assertTrue(i + 1 < sanitized.length && sanitized[i + 1].isLowSurrogate())
            } else if (ch.isLowSurrogate()) {
                assertTrue(i > 0 && sanitized[i - 1].isHighSurrogate())
            }
        }
    }

    @Test
    fun fallsBackToVideoIdWhenBlank() {
        assertEquals("video_abc123", FilenameSanitizer.sanitizeBaseName("///:::***", fallbackId = "abc123"))
        assertEquals("video_media", FilenameSanitizer.sanitizeBaseName("", fallbackId = null))
    }

    @Test
    fun buildsFilenameWithQualityAndExtension() {
        val name = FilenameSanitizer.buildFilename("My Video: Test", "MP4", qualityTag = "1080p", fallbackId = "id1")
        assertEquals("My Video Test [1080p].mp4", name)
    }
}
