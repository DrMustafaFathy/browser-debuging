package com.jhaiian.clint.mediacapture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FacebookMediaFilterTest {

    @Test
    fun pathExtensionIgnoresQueryParametersForSubtitles() {
        assertEquals("", FacebookMediaFilter.pathExtension("https://video.xx.fbcdn.net/v/t42/track?ext=foo.srt&token=1"))
        assertEquals("srt", FacebookMediaFilter.pathExtension("https://video.xx.fbcdn.net/v/t42/captions_en.srt?oh=abc"))
        assertEquals("vtt", FacebookMediaFilter.pathExtension("https://cdn.example.com/sub/en.vtt#frag"))
    }

    @Test
    fun rejectsBogusHtmlJsonTinyAndPlaceholderSubtitles() {
        val fbPage = "https://www.facebook.com/reel/1234567890"

        // HTML body disguised as .srt
        assertFalse(
            FacebookMediaFilter.isValidSubtitlePayload(
                bodyText = "<!DOCTYPE html><html><body>Login required</body></html>",
                contentLength = 256L,
                contentType = "text/html"
            )
        )
        // JSON error body disguised as .srt
        assertFalse(
            FacebookMediaFilter.isValidSubtitlePayload(
                bodyText = "{\"error\":\"not found\",\"padding\":\"xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx\"}",
                contentLength = 180L,
                contentType = "application/json"
            )
        )
        // Tiny empty stub (<128 bytes without cues)
        assertFalse(
            FacebookMediaFilter.isValidSubtitlePayload(
                bodyText = "empty",
                contentLength = 5L,
                contentType = "text/plain"
            )
        )
        // Query-param fake .srt on Facebook
        assertFalse(
            FacebookMediaFilter.shouldAcceptSubtitleCandidate(
                url = "https://video.xx.fbcdn.net/v/t42/endpoint?file=fake.srt",
                pageUrl = fbPage,
                contentType = "text/plain",
                contentLength = 512L,
                fromTrackTag = false,
                confirmedValidPayload = false
            )
        )
        // Unconfirmed placeholder stub URL on Facebook
        assertFalse(
            FacebookMediaFilter.shouldAcceptSubtitleCandidate(
                url = "https://www.facebook.com/captions/empty/en.srt",
                pageUrl = fbPage,
                contentType = "application/x-subrip",
                contentLength = 512L,
                fromTrackTag = true,
                confirmedValidPayload = true
            )
        )
        // Unconfirmed non-track .srt on Facebook
        assertFalse(
            FacebookMediaFilter.shouldAcceptSubtitleCandidate(
                url = "https://video.xx.fbcdn.net/v/t42/maybe.srt",
                pageUrl = fbPage,
                contentType = "text/plain",
                contentLength = 512L,
                fromTrackTag = false,
                confirmedValidPayload = false
            )
        )
    }

    @Test
    fun acceptsGenuineVerifiedSrtAndVttTracks() {
        val fbPage = "https://www.facebook.com/reel/1234567890"
        val validSrt = """
            1
            00:00:00,000 --> 00:00:02,500
            Hello everyone, welcome to this video tutorial.

            2
            00:00:02,600 --> 00:00:05,100
            Today we are checking subtitle validation cleanly.
        """.trimIndent()
        assertTrue(
            FacebookMediaFilter.isValidSubtitlePayload(
                bodyText = validSrt,
                contentLength = validSrt.toByteArray(Charsets.UTF_8).size.toLong(),
                contentType = "application/x-subrip"
            )
        )
        assertTrue(
            FacebookMediaFilter.shouldAcceptSubtitleCandidate(
                url = "https://video.xx.fbcdn.net/v/t42/en.srt",
                pageUrl = fbPage,
                contentType = "application/x-subrip",
                contentLength = 400L,
                fromTrackTag = false,
                confirmedValidPayload = true
            )
        )
        assertTrue(
            FacebookMediaFilter.shouldAcceptSubtitleCandidate(
                url = "https://video.xx.fbcdn.net/v/t42/en.vtt",
                pageUrl = fbPage,
                contentType = "text/vtt",
                contentLength = 350L,
                fromTrackTag = true,
                confirmedValidPayload = false
            )
        )
    }

    @Test
    fun deduplicatesFacebookByteRangeChunksAndDropsStalePreviousReel() {
        val reelA = "https://www.facebook.com/reel/1111111111"
        val reelB = "https://www.facebook.com/reel/2222222222"
        val chunk1 = DetectedMedia(
            id = "c1",
            url = "https://video.xx.fbcdn.net/v/t42/reelB.mp4?bytestart=0&byteend=100000&oh=sig",
            kind = MediaKind.VIDEO,
            format = "MP4",
            pageUrl = reelB,
            detectedAtMillis = 2000L
        )
        val chunk2 = DetectedMedia(
            id = "c2",
            url = "https://video.xx.fbcdn.net/v/t42/reelB.mp4?bytestart=100001&byteend=200000&oh=sig",
            kind = MediaKind.VIDEO,
            format = "MP4",
            width = 720,
            height = 1280,
            pageUrl = reelB,
            detectedAtMillis = 2100L
        )
        val staleReelA = DetectedMedia(
            id = "stale",
            url = "https://video.xx.fbcdn.net/v/t42/reelA.mp4?oh=old",
            kind = MediaKind.VIDEO,
            format = "MP4",
            pageUrl = reelA,
            detectedAtMillis = 1000L
        )
        val fakeSub = DetectedMedia(
            id = "fake_sub",
            url = "https://video.xx.fbcdn.net/v/t42/fake.srt",
            kind = MediaKind.SUBTITLE,
            format = "SRT",
            mimeType = "text/html",
            pageUrl = reelB,
            detectedAtMillis = 2200L,
            fromTrackTag = false,
            subtitleVerified = false
        )

        val result = FacebookMediaFilter.filter(
            items = listOf(staleReelA, chunk1, chunk2, fakeSub),
            pageUrl = reelB,
            activeContext = ActiveVideoContext(
                pageUrl = reelB,
                sourceKey = "fb:2222222222",
                activeSrcs = setOf(chunk1.url),
                switchedAtMillis = 1900L,
                updatedAtMillis = 2100L
            )
        )
        assertEquals(1, result.size)
        assertEquals("c2", result.first().id)
    }

    @Test
    fun leavesNonFacebookMultiVideoSitesUntouched() {
        val page = "https://example.com/videos/gallery"
        val items = listOf(
            DetectedMedia(id = "v1", url = "https://example.com/a.mp4", kind = MediaKind.VIDEO, format = "MP4", pageUrl = page),
            DetectedMedia(id = "v2", url = "https://example.com/b.mp4", kind = MediaKind.VIDEO, format = "MP4", pageUrl = page),
            DetectedMedia(id = "v3", url = "https://example.com/c.mp4", kind = MediaKind.VIDEO, format = "MP4", pageUrl = page)
        )
        val result = FacebookMediaFilter.filter(items, page, null)
        assertEquals(3, result.size)
        assertEquals(listOf("v1", "v2", "v3"), result.map { it.id })
    }
}
