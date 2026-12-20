package com.jhaiian.clint.downloads.ytdlp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YtDlpOutputParserTest {

    @Test
    fun parsesDownloadProgressWithSpeedAndEta() {
        val line = "[download]  45.2% of ~123.45MiB at  3.45MiB/s ETA 00:18"
        val p = YtDlpOutputParser.parseLine(line)
        assertTrue(p is YtDlpProgress.Downloading)
        val d = p as YtDlpProgress.Downloading
        assertEquals(45.2f, d.percent, 0.01f)
        assertEquals(18L, d.etaSeconds)
        assertTrue((d.totalBytes ?: 0L) > 120_000_000L)
        assertTrue((d.speedBytesPerSec ?: 0L) > 3_000_000L)
    }

    @Test
    fun parsesDownloadCompletionAndHoursEta() {
        val done = YtDlpOutputParser.parseLine("[download] 100% of 50.00MiB in 00:12")
        assertTrue(done is YtDlpProgress.Downloading)
        assertEquals(100f, (done as YtDlpProgress.Downloading).percent, 0.01f)

        val longEta = YtDlpOutputParser.parseLine("[download]  10.0% of 2.00GiB at 500.00KiB/s ETA 01:02:03")
        assertTrue(longEta is YtDlpProgress.Downloading)
        assertEquals(3723L, (longEta as YtDlpProgress.Downloading).etaSeconds)
    }

    @Test
    fun parsesMergingAndAudioExtractionPhases() {
        assertTrue(YtDlpOutputParser.parseLine("[Merger] Merging formats into \"video.mp4\"") is YtDlpProgress.Merging)
        assertTrue(YtDlpOutputParser.parseLine("[ExtractAudio] Destination: track.mp3") is YtDlpProgress.ExtractingAudio)
        assertNull(YtDlpOutputParser.parseLine("[youtube] Extracting URL: https://youtu.be/abc"))
    }

    @Test
    fun classifiesErrorsCorrectly() {
        assertEquals(
            YtDlpErrorKind.PRIVATE_OR_LOGIN,
            YtDlpOutputParser.classifyError("ERROR: [facebook] 123: This video is private. Login required").kind
        )
        assertEquals(
            YtDlpErrorKind.AGE_RESTRICTED,
            YtDlpOutputParser.classifyError("ERROR: Sign in to confirm your age").kind
        )
        assertEquals(
            YtDlpErrorKind.REGION_BLOCKED,
            YtDlpOutputParser.classifyError("ERROR: The uploader has not made this video available in your country").kind
        )
        assertEquals(
            YtDlpErrorKind.DRM_PROTECTED,
            YtDlpOutputParser.classifyError("ERROR: This video is DRM protected").kind
        )
        assertEquals(
            YtDlpErrorKind.NETWORK,
            YtDlpOutputParser.classifyError("ERROR: Unable to download webpage: timed out").kind
        )
        assertEquals(
            YtDlpErrorKind.UNAVAILABLE,
            YtDlpOutputParser.classifyError("ERROR: Video unavailable").kind
        )
        val fbParseError = YtDlpOutputParser.classifyError("ERROR: [facebook] 123: Cannot parse data").kind
        assertNotEquals(YtDlpErrorKind.UNAVAILABLE, fbParseError)
        assertEquals(YtDlpErrorKind.PARSE_OR_UNSUPPORTED, fbParseError)
        assertEquals(
            YtDlpErrorKind.PARSE_OR_UNSUPPORTED,
            YtDlpOutputParser.classifyError("ERROR: No video formats found!").kind
        )
        assertEquals(
            YtDlpErrorKind.PARSE_OR_UNSUPPORTED,
            YtDlpOutputParser.classifyError("ERROR: Unsupported URL: https://www.facebook.com/reel/123").kind
        )
    }
}
