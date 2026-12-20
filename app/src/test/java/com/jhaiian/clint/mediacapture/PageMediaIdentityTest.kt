package com.jhaiian.clint.mediacapture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageMediaIdentityTest {

    @Test
    fun youtubeVideoChangesResetWhileNoiseParamsDoNot() {
        val ytA = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        val ytANoise = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=45s&si=abc123&feature=share#comments"
        val ytB = "https://www.youtube.com/watch?v=9bZkp7q19f0"

        assertFalse(PageMediaIdentity.shouldReset(ytA, ytANoise))
        assertTrue(PageMediaIdentity.isSameIdentity(ytA, ytANoise))
        assertTrue(PageMediaIdentity.shouldReset(ytA, ytB))
    }

    @Test
    fun facebookReelChangesResetWhileTrackingParamsDoNot() {
        val reelA = "https://www.facebook.com/reel/1234567890"
        val reelANoise = "https://m.facebook.com/reel/1234567890?fbclid=IwAR123&ref=share&mibextid=xyz"
        val reelB = "https://www.facebook.com/reel/9876543210"

        assertFalse(PageMediaIdentity.shouldReset(reelA, reelANoise))
        assertTrue(PageMediaIdentity.shouldReset(reelA, reelB))
    }

    @Test
    fun generalSitesResetOnPathChangeAndIgnoreUtmParams() {
        val page1 = "https://example.com/video/1"
        val page1Utm = "https://example.com/video/1?utm_source=feed&utm_medium=social#player"
        val page2 = "https://example.com/video/2"

        assertFalse(PageMediaIdentity.shouldReset(page1, page1Utm))
        assertTrue(PageMediaIdentity.shouldReset(page1, page2))
    }

    @Test
    fun youtubeVideoIdReturnsNullForHomeSearchAndChannelPages() {
        assertEquals("dQw4w9WgXcQ", PageMediaIdentity.youtubeVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("abcdefghijk", PageMediaIdentity.youtubeVideoId("https://youtube.com/shorts/abcdefghijk"))
        assertNull(PageMediaIdentity.youtubeVideoId("https://www.youtube.com/"))
        assertNull(PageMediaIdentity.youtubeVideoId("https://www.youtube.com/results?search_query=kotlin"))
        assertNull(PageMediaIdentity.youtubeVideoId("https://www.youtube.com/@Google"))
    }
}
