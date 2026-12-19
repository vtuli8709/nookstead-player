package com.vtuli8709.nookstead.core.m3u

import com.vtuli8709.nookstead.core.Schema
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class M3uParserTest {

    @Test
    fun parsesExtInfNameGroupAndType() {
        val text = """
            #EXTM3U
            #EXTINF:-1 tvg-name="BBC One" group-title="News",BBC One HD
            https://cdn.example.com/bbc.m3u8
        """.trimIndent()

        val result = M3uParser.parse(text)
        assertFalse(result.isHlsPlaylist)
        assertEquals(1, result.channels.size)
        val channel = result.channels[0]
        assertEquals("BBC One HD", channel.title)
        assertEquals("BBC One", channel.channelName)
        assertEquals("News", channel.category)
        assertEquals("HLS", channel.type)
        assertEquals("m3u", channel.source)
        assertEquals("", channel.referer)
        assertEquals(M3uParser.stableId("https://cdn.example.com/bbc.m3u8"), channel.id)
    }

    @Test
    fun quotedCommasInAttributesDoNotSplitTheTitle() {
        val text = """
            #EXTINF:-1 tvg-name="News, Live" group-title="News",Channel, The
            https://cdn.example.com/live.m3u8
        """.trimIndent()

        val channel = M3uParser.parse(text).channels.single()
        assertEquals("Channel, The", channel.title)
        assertEquals("News, Live", channel.channelName)
        assertEquals("News", channel.category)
    }

    @Test
    fun extVlcOptionSetsRefererAndIsResetForTheNextEntry() {
        val text = """
            #EXTINF:-1,One
            #EXTVLCOPT:http-referrer=https://ref.example/
            http://a.example/one.m3u8
            #EXTINF:-1,Two
            http://a.example/two.m3u8
        """.trimIndent()

        val channels = M3uParser.parse(text).channels
        assertEquals(2, channels.size)
        assertEquals("https://ref.example/", channels[0].referer)
        assertEquals("", channels[1].referer)
    }

    @Test
    fun extGrpAppliesUntilOverriddenByGroupTitle() {
        val text = """
            #EXTGRP:Movies
            #EXTINF:-1,M1
            http://a.example/1.m3u8
            #EXTINF:-1 group-title="News",N1
            http://a.example/2.m3u8
            #EXTINF:-1,M2
            http://a.example/3.m3u8
        """.trimIndent()

        val categories = M3uParser.parse(text).channels.map { it.category }
        assertEquals(listOf("Movies", "News", "Movies"), categories)
    }

    @Test
    fun idsAreStableAcrossParsesAndTimes() {
        val text = """
            #EXTINF:-1,Stable
            https://cdn.example.com/stable.m3u8
        """.trimIndent()

        val first = M3uParser.parse(text, nowMillis = 1_000L).channels.single()
        val second = M3uParser.parse(text, nowMillis = 9_000_000L).channels.single()
        assertEquals(first.id, second.id)
        assertEquals(M3uParser.stableId("https://cdn.example.com/stable.m3u8"), first.id)
    }

    @Test
    fun skipsUnsupportedAndMalformedUrls() {
        val text = """
            #EXTINF:-1,RTMP
            rtmp://host.example/live
            #EXTINF:-1,Relative
            not a url
            #EXTINF:-1,Good
            http://ok.example/z.m3u8
        """.trimIndent()

        val result = M3uParser.parse(text)
        assertEquals(1, result.channels.size)
        assertEquals(2, result.skipped)
        assertEquals("http://ok.example/z.m3u8", result.channels[0].url)
    }

    @Test
    fun rejectsAnHlsManifestInsteadOfImportingSegments() {
        val text = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXTINF:6.0,
            https://cdn.example.com/segment0.ts
        """.trimIndent()

        val result = M3uParser.parse(text)
        assertTrue(result.isHlsPlaylist)
        assertTrue(result.channels.isEmpty())
    }

    @Test
    fun parseToLibraryDeduplicatesRepeatedUrls() {
        val text = """
            #EXTINF:-1,First
            https://cdn.example.com/live.m3u8
            #EXTINF:-1,Second
            https://CDN.example.com/live.m3u8
        """.trimIndent()

        val library = M3uParser.parseToLibrary(text, nowMillis = 5_000L)
        assertEquals(1, library.channels.size)
        assertEquals("Second", library.channels[0].title)
    }

    @Test
    fun resolvesRelativeUrlsAgainstThePlaylistBase() {
        val text = """
            #EXTINF:-1,One
            streams/one.m3u8
        """.trimIndent()

        val channel = M3uParser.parse(text, baseUrl = "https://example.com/lists/main.m3u").channels.single()
        assertEquals("https://example.com/lists/streams/one.m3u8", channel.url)
    }

    @Test
    fun urlWithoutExtInfGetsANameFromItsPath() {
        val text = "http://cdn.example.com/live/My-Channel.m3u8"

        val channel = M3uParser.parse(text).channels.single()
        assertEquals("My Channel", channel.title)
        assertEquals("My Channel", channel.channelName)
        assertEquals("General", channel.category)
        assertEquals("HLS", channel.type)
    }

    @Test
    fun handlesBomCrlfAndUppercaseExtensions() {
        val text = "\uFEFF#EXTM3U\r\n#EXTINF:-1,One\r\nHTTP://CDN.EXAMPLE.COM/ONE.M3U8\r\n"

        val channel = M3uParser.parse(text).channels.single()
        assertEquals("HTTP://CDN.EXAMPLE.COM/ONE.M3U8", channel.url)
        assertEquals("HLS", channel.type)
        assertEquals(Schema.formatMillis(4_000L), M3uParser.parse(text, nowMillis = 4_000L).channels[0].savedAt)
    }

    @Test
    fun kodiStylePipeOptionsBecomeTheRefererWithoutPollutingTheUrl() {
        val text = """
            #EXTINF:-1,One
            http://a.example/one.m3u8|Referer=https://ref.example/&User-Agent=Player
        """.trimIndent()

        val channel = M3uParser.parse(text).channels.single()
        assertEquals("http://a.example/one.m3u8", channel.url)
        assertEquals("https://ref.example/", channel.referer)
    }

    @Test
    fun unknownGroupFallsBackToGeneral() {
        val text = """
            #EXTINF:-1 group-title="Nonsense",One
            http://a.example/1.m3u8
        """.trimIndent()

        assertEquals("General", M3uParser.parse(text).channels.single().category)
    }
}
