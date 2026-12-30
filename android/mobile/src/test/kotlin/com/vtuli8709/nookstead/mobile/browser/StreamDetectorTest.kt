package com.vtuli8709.nookstead.mobile.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamDetectorTest {

    @Test
    fun refreshKeyIgnoresExpiringQueryParameters() {
        val old = "https://mz01.bhalocast.com:7061/hls/fox501a.m3u8?md5=old&expires=100&ch=fox501a"
        val fresh = "https://mz01.bhalocast.com:7061/hls/fox501a.m3u8?md5=new&expires=200&ch=fox501a"
        assertEquals("https://mz01.bhalocast.com:7061/hls/fox501a.m3u8", StreamDetector.refreshKey(old))
        assertEquals(StreamDetector.refreshKey(old), StreamDetector.refreshKey(fresh))
        assertTrue(StreamDetector.sameStream(old, "HLS", fresh, "hls"))
    }

    @Test
    fun differentManifestsOnTheSameHostDoNotMatch() {
        val a = "https://mz01.bhalocast.com:7061/hls/fox501a.m3u8?expires=100"
        val b = "https://mz01.bhalocast.com:7061/hls/willow2c.m3u8?expires=100"
        assertFalse(StreamDetector.sameStream(a, "HLS", b, "HLS"))
        assertEquals("HLS:" + StreamDetector.refreshKey(a), StreamDetector.canonicalKey(a, "HLS"))
    }

    @Test
    fun aFreshLinkFromAMirrorHostStillMatchesTheExpiredChannel() {
        val expired = "https://mz01.bhalocast.com:7061/hls/fox501a.m3u8?md5=old&expires=100&ch=fox501a"
        val fresh = "https://mz02.bhalocast.com:7061/hls/fox501a.m3u8?md5=new&expires=700&ch=fox501a"
        assertTrue(StreamDetector.sameManifestPath(expired, fresh))
        assertTrue(StreamDetector.sameRefreshTarget(fresh, expired, "HLS"))
        assertTrue(StreamDetector.sameRefreshTarget(fresh, expired, "hls"))
    }

    @Test
    fun refreshRejectsOtherStreamsAndWrongKinds() {
        val expired = "https://mz01.bhalocast.com:7061/hls/fox501a.m3u8?expires=100"
        val otherStream = "https://mz02.bhalocast.com:7061/hls/willow2c.m3u8?expires=700"
        val segment = "https://mz02.bhalocast.com:7061/hls/fox501a.ts?expires=700"
        val dash = "https://mz02.bhalocast.com:7061/hls/fox501a.mpd?expires=700"
        assertFalse(StreamDetector.sameRefreshTarget(otherStream, expired, "HLS"))
        assertFalse(StreamDetector.sameRefreshTarget(segment, expired, "HLS"))
        assertFalse(StreamDetector.sameRefreshTarget(dash, expired, "HLS"))
        assertFalse(StreamDetector.sameManifestPath("https://a.example/", "https://b.example/"))
    }

    @Test
    fun directVideoMatchingKeepsTheQueryString() {
        val a = "https://cdn.example/video.mp4?token=one"
        val b = "https://cdn.example/video.mp4?token=two"
        assertTrue(StreamDetector.sameStream(a, "VIDEO", a, "VIDEO"))
        assertFalse(StreamDetector.sameStream(a, "VIDEO", b, "VIDEO"))
    }
}
