package com.jhaiian.clint.downloads.ytdlp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class YtFbUrlMatcherTest {

    @Test
    fun matchesStandardYouTubeWatchAndStripsPlaylistParams() {
        val raw = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PL1234567890&index=3&start_radio=1"
        val result = YtFbUrlMatcher.extract(raw)
        assertNotNull(result)
        assertEquals(MediaPlatform.YOUTUBE, result!!.platform)
        assertEquals("dQw4w9WgXcQ", result.videoId)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", result.url)
    }

    @Test
    fun matchesYouTubeShortsLiveAndShortLinks() {
        val shorts = YtFbUrlMatcher.extract("https://youtube.com/shorts/abcDEF12345?feature=share")
        assertEquals(MediaPlatform.YOUTUBE, shorts?.platform)
        assertEquals("https://www.youtube.com/shorts/abcDEF12345", shorts?.url)

        val live = YtFbUrlMatcher.extract("https://m.youtube.com/live/xyz98765432")
        assertEquals(MediaPlatform.YOUTUBE, live?.platform)
        assertEquals("https://www.youtube.com/live/xyz98765432", live?.url)

        val short = YtFbUrlMatcher.extract("https://youtu.be/dQw4w9WgXcQ?si=abcdef123")
        assertEquals(MediaPlatform.YOUTUBE, short?.platform)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", short?.url)
    }

    @Test
    fun extractsFromMessyArabicAndEnglishShareText() {
        val arabicShare = "شاهد هذا الفيديو الرائع! \u200Fhttps://youtu.be/dQw4w9WgXcQ?list=PL99&index=1،"
        val yt = YtFbUrlMatcher.extract(arabicShare)
        assertNotNull(yt)
        assertEquals(MediaPlatform.YOUTUBE, yt!!.platform)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", yt.url)

        val fbShare = "Check out this reel: https://www.facebook.com/reel/123456789012345/"
        val fb = YtFbUrlMatcher.extract(fbShare)
        assertNotNull(fb)
        assertEquals(MediaPlatform.FACEBOOK, fb!!.platform)
        assertEquals("123456789012345", fb.videoId)
    }

    @Test
    fun matchesFacebookWatchVideosShareAndFbWatch() {
        val watch = YtFbUrlMatcher.extract("https://m.facebook.com/watch/?v=987654321098765")
        assertEquals(MediaPlatform.FACEBOOK, watch?.platform)
        assertEquals("987654321098765", watch?.videoId)

        val pageVideo = YtFbUrlMatcher.extract("https://www.facebook.com/SomePage/videos/112233445566778/")
        assertEquals(MediaPlatform.FACEBOOK, pageVideo?.platform)
        assertEquals("112233445566778", pageVideo?.videoId)

        val shareV = YtFbUrlMatcher.extract("https://www.facebook.com/share/v/1AbCdEfG23/")
        assertEquals(MediaPlatform.FACEBOOK, shareV?.platform)
        assertEquals("https://www.facebook.com/share/v/1AbCdEfG23/", shareV?.url)

        val fbWatch = YtFbUrlMatcher.extract("https://fb.watch/ab12CD34ef/")
        assertEquals(MediaPlatform.FACEBOOK, fbWatch?.platform)
        assertEquals("https://fb.watch/ab12CD34ef/", fbWatch?.url)
    }

    @Test
    fun rejectsNonYtFbAndNonVideoUrls() {
        assertNull(YtFbUrlMatcher.extract("https://vimeo.com/123456789"))
        assertNull(YtFbUrlMatcher.extract("https://example.com/video.mp4"))
        assertNull(YtFbUrlMatcher.extract("https://www.youtube.com/"))
        assertNull(YtFbUrlMatcher.extract("https://www.youtube.com/results?search_query=music"))
        assertNull(YtFbUrlMatcher.extract("https://www.facebook.com/"))
        assertNull(YtFbUrlMatcher.extract("https://www.facebook.com/profile.php?id=123456789"))
        assertNull(YtFbUrlMatcher.extract("plain text with no link"))
        assertNull(YtFbUrlMatcher.extract(null))
    }
}
