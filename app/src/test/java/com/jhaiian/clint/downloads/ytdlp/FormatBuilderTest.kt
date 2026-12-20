package com.jhaiian.clint.downloads.ytdlp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatBuilderTest {

    private val ytMatch = MatchedMediaUrl(
        url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        platform = MediaPlatform.YOUTUBE,
        videoId = "dQw4w9WgXcQ"
    )

    @Test
    fun buildsDynamicHeightsAndAudioWithCombinedSizes() {
        val json = """
            {
              "id": "dQw4w9WgXcQ",
              "title": "Sample Video",
              "uploader": "Test Channel",
              "duration": 100,
              "thumbnail": "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
              "formats": [
                {"format_id": "140", "ext": "m4a", "vcodec": "none", "acodec": "mp4a.40.2", "abr": 128, "filesize": 2000000},
                {"format_id": "137", "ext": "mp4", "vcodec": "avc1.640028", "acodec": "none", "width": 1920, "height": 1080, "vbr": 2500, "filesize": 30000000},
                {"format_id": "136", "ext": "mp4", "vcodec": "avc1.4d401f", "acodec": "none", "width": 1280, "height": 720, "vbr": 1200, "filesize": 15000000},
                {"format_id": "134", "ext": "mp4", "vcodec": "avc1.4d401e", "acodec": "none", "width": 640, "height": 360, "vbr": 500, "filesize": 6000000},
                {"format_id": "sb0", "ext": "mhtml", "vcodec": "none", "acodec": "none"}
              ]
            }
        """.trimIndent()

        val result = FormatBuilder.parse(json, ytMatch.url, ytMatch)
        assertTrue(result is YtDlpParseResult.Success)
        val info = (result as YtDlpParseResult.Success).info

        assertEquals("Sample Video", info.title)
        assertEquals("Test Channel", info.uploader)
        assertEquals(100L, info.durationSeconds)
        assertNotNull(info.thumbnailUrl)

        val ids = info.options.map { it.id }
        assertEquals(listOf("best", "1080p", "720p", "360p", "audio_m4a", "audio_mp3"), ids)
        // Best combines 1080p video + audio
        assertEquals(32_000_000L, info.options.first { it.id == "best" }.estimatedBytes)
        assertEquals(17_000_000L, info.options.first { it.id == "720p" }.estimatedBytes)
        assertEquals(2_000_000L, info.options.first { it.id == "audio_m4a" }.estimatedBytes)
        assertEquals("mp3", info.options.first { it.id == "audio_mp3" }.extractAudioFormat)
    }

    @Test
    fun rejectsDrmOnlyStreams() {
        val json = """
            {
              "id": "drm12345678",
              "title": "Protected",
              "formats": [
                {"format_id": "1", "ext": "mp4", "vcodec": "avc1", "acodec": "mp4a", "height": 720, "has_drm": true}
              ]
            }
        """.trimIndent()

        val result = FormatBuilder.parse(json, ytMatch.url, ytMatch)
        assertTrue(result is YtDlpParseResult.Failure)
        assertEquals(YtDlpErrorKind.DRM_PROTECTED, (result as YtDlpParseResult.Failure).error.kind)
    }

    @Test
    fun rejectsActiveLiveStreams() {
        val json = """
            {
              "id": "live1234567",
              "title": "Live Now",
              "is_live": true,
              "formats": [
                {"format_id": "95", "ext": "mp4", "vcodec": "avc1", "acodec": "mp4a", "height": 720}
              ]
            }
        """.trimIndent()

        val result = FormatBuilder.parse(json, ytMatch.url, ytMatch)
        assertTrue(result is YtDlpParseResult.Failure)
        assertEquals(YtDlpErrorKind.LIVE_UNSUPPORTED, (result as YtDlpParseResult.Failure).error.kind)
    }

    @Test
    fun handlesFormatsWithoutHeightOrFilesizeGracefully() {
        val json = """
            {
              "id": "aud12345678",
              "title": "Audio Track",
              "formats": [
                {"format_id": "251", "ext": "webm", "vcodec": "none", "acodec": "opus", "abr": 160}
              ]
            }
        """.trimIndent()

        val result = FormatBuilder.parse(json, ytMatch.url, ytMatch)
        assertTrue(result is YtDlpParseResult.Success)
        val info = (result as YtDlpParseResult.Success).info
        assertEquals(listOf("audio_m4a", "audio_mp3"), info.options.map { it.id })
        assertNull(info.options.first().estimatedBytes)
    }
}
