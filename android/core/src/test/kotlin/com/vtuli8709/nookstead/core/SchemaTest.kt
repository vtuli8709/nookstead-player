package com.vtuli8709.nookstead.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SchemaTest {
    @Test
    fun schemaVersionMatchesDesktop() {
        assertEquals(1, Schema.VERSION)
    }

    @Test
    fun capacityMatchesDesktop() {
        assertEquals(500, Schema.MAX_CHANNELS)
    }

    @Test
    fun tombstoneWindowMatchesDesktop() {
        assertEquals(30, Schema.TOMBSTONE_DAYS)
        assertEquals(30L * 24L * 60L * 60L * 1000L, Schema.TOMBSTONE_MS)
    }

    @Test
    fun normalizeUrlLowercasesHostDropsDefaultPortAndFragment() {
        assertEquals("http://example.com/a/b?x=1", Schema.normalizeUrl("HTTP://Example.COM:80/a/b?x=1#frag"))
        assertEquals("https://example.com/", Schema.normalizeUrl("https://example.com:443/"))
        assertEquals("https://example.com:8443/x", Schema.normalizeUrl("https://example.com:8443/x"))
        assertEquals("https://example.com/", Schema.normalizeUrl("https://example.com"))
        assertEquals("", Schema.normalizeUrl(""))
        assertEquals("rtsp://example.com/live", Schema.normalizeUrl("rtsp://example.com/live"))
        assertEquals("http://[::1]/a?x=1", Schema.normalizeUrl("http://[::1]:80/a?x=1#f"))
    }

    @Test
    fun isoFormatMatchesJavascriptToIsoString() {
        assertEquals("1970-01-01T00:00:00.000Z", Schema.formatMillis(0L))
    }

    @Test
    fun parseIsoWithZuluAndFraction() {
        val millis = Schema.parseMillis("2026-12-12T18:00:00.123Z")
        assertNotNull(millis)
        assertEquals("2026-12-12T18:00:00.123Z", Schema.formatMillis(millis!!))
    }

    @Test
    fun parseIsoOffsetsResolveToTheSameInstant() {
        val utc = Schema.parseMillis("2026-12-12T18:00:00Z")
        assertEquals(utc, Schema.parseMillis("2026-12-12T23:30:00+05:30"))
        assertEquals(utc, Schema.parseMillis("2026-12-12T13:00:00-0500"))
        assertEquals(utc, Schema.parseMillis("2026-12-12T18:00:00.000Z"))
    }

    @Test
    fun parseIsoRejectsJunkAndImpossibleDates() {
        assertNull(Schema.parseMillis("not a date"))
        assertNull(Schema.parseMillis("2026-13-01T00:00:00Z"))
        assertNull(Schema.parseMillis("2026-02-31T00:00:00Z"))
    }

    @Test
    fun isoOrCanonicalizesAnythingParseable() {
        assertEquals("2026-12-12T18:00:00.000Z", Schema.isoOr("2026-12-12T13:00:00-05:00", null))
        assertEquals("fallback", Schema.isoOr("junk", "fallback"))
        assertEquals("fallback", Schema.isoOr("", "fallback"))
    }

    @Test
    fun generatedIdsAreUniqueAndPrefixed() {
        val ids = (1..100).map { Schema.newId() }
        assertEquals(100, ids.toSet().size)
        assertTrue(ids.all { it.startsWith("ch-") })
    }

    @Test
    fun categoryFallsBackToGeneral() {
        assertEquals("General", Schema.normCategory("Nonsense"))
        assertEquals("General", Schema.normCategory(""))
        assertEquals("General", Schema.normCategory(null))
        assertEquals("Kids", Schema.normCategory("Kids"))
    }

    @Test
    fun localTimeUsesTheGivenZone() {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val india = java.util.TimeZone.getTimeZone("Asia/Kolkata")
        assertEquals("16:57", Schema.formatLocalTime("2026-12-12T16:57:00.000Z", utc))
        assertEquals("22:27", Schema.formatLocalTime("2026-12-12T16:57:00.000Z", india))
        assertEquals("", Schema.formatLocalTime("junk", utc))
        assertEquals("", Schema.formatLocalTime(null, utc))
    }
}
