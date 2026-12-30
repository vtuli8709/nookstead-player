package com.vtuli8709.nookstead.core

import com.vtuli8709.nookstead.core.health.StreamUrlExpiry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamUrlExpiryTest {

    @Test
    fun readsEpochSecondExpiryFromSignedLinks() {
        val url = "https://mz01.bhalocast.com:7061/hls/fox501a.m3u8?md5=abc&expires=1798511711&ch=fox501a"
        assertEquals(1_798_511_711_000L, StreamUrlExpiry.expiresAtMillis(url))
        assertFalse(StreamUrlExpiry.isExpired(url, 1_798_511_710_999L))
        assertTrue(StreamUrlExpiry.isExpired(url, 1_798_511_711_000L))
    }

    @Test
    fun readsMillisecondExpiryAndLeeway() {
        val url = "https://cdn.example/live.m3u8?Exp=1798511711000"
        assertEquals(1_798_511_711_000L, StreamUrlExpiry.expiresAtMillis(url))
        assertTrue(StreamUrlExpiry.isExpired(url, 1_798_511_700_000L, leewayMillis = 60_000L))
        assertFalse(StreamUrlExpiry.isExpired(url, 1_798_511_000_000L, leewayMillis = 60_000L))
    }

    @Test
    fun ignoresUrlsWithoutNumericExpiry() {
        assertNull(StreamUrlExpiry.expiresAtMillis("https://cdn.example/live.m3u8"))
        assertNull(StreamUrlExpiry.expiresAtMillis("https://cdn.example/live.m3u8?expires=soon"))
        assertNull(StreamUrlExpiry.expiresAtMillis("https://cdn.example/live.m3u8?X-Amz-Expires=3600"))
        assertFalse(StreamUrlExpiry.isExpired("https://cdn.example/live.m3u8", Long.MAX_VALUE))
    }
}
