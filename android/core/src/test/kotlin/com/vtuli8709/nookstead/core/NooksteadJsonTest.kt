package com.vtuli8709.nookstead.core.json

import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.merge.MergeEngine
import com.vtuli8709.nookstead.core.model.Channel
import com.vtuli8709.nookstead.core.model.DeviceInfo
import com.vtuli8709.nookstead.core.model.Health
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NooksteadJsonTest {

    private val channel = Channel(
        id = "ch-roundtrip",
        url = "https://cdn.example.com/live.m3u8",
        type = "HLS",
        title = "My Channel",
        channelName = "Channel Name",
        pageTitle = "Page",
        pageUrl = "https://page.example/",
        origin = "https://origin.example/",
        referer = "https://ref.example/",
        source = "capture",
        category = "Kids",
        savedAt = "2026-12-12T09:00:00.000Z",
        updatedAt = "2026-12-12T10:00:00.000Z",
        deletedAt = null,
        customTitle = true,
        customCategory = true,
        health = Health("live", "2026-12-12T10:05:00.000Z", 200, "live", "OK")
    )

    @Test
    fun channelJsonRoundTripsEveryField() {
        val restored = NooksteadJson.channelFromJson(NooksteadJson.channelToJson(channel))
        assertEquals(channel, restored)
    }

    @Test
    fun falseCustomFlagsAreOmittedAndDeletedAtIsExplicitlyNull() {
        val json = NooksteadJson.channelToJson(channel.copy(customTitle = false, customCategory = false, health = null))
        assertFalse(json.has("customTitle"))
        assertFalse(json.has("customCategory"))
        assertTrue(json.has("deletedAt"))
        assertTrue(json.isNull("deletedAt"))
        assertFalse(json.has("health"))
    }

    @Test
    fun tombstonedChannelKeepsItsDeletedAt() {
        val deleted = channel.copy(
            deletedAt = "2026-12-12T11:00:00.000Z",
            updatedAt = "2026-12-12T11:00:00.000Z"
        )
        val restored = NooksteadJson.channelFromJson(NooksteadJson.channelToJson(deleted))
        assertEquals("2026-12-12T11:00:00.000Z", restored.deletedAt)
    }

    @Test
    fun parsesTheRealDesktopExportFixture() {
        val text = resource("desktop-export-v1.json")
        val library = NooksteadJson.parseLibrary(text)

        assertEquals(Schema.VERSION, library.schemaVersion)
        assertEquals(3, library.channels.size)

        val custom = library.channels.first { it.id == "ch-custom" }
        assertEquals("Auto Name", custom.title)
        assertTrue(custom.customTitle)
        assertTrue(custom.customCategory)
        assertEquals("Kids", custom.category)
        assertEquals("live", custom.health?.state)
        assertEquals(200, custom.health?.httpStatus)

        val tombstone = library.channels.first { it.id == "ch-gone" }
        assertTrue(tombstone.isDeleted)

        // The desktop sanitizer maps an unknown category to General.
        val general = library.channels.first { it.id == "ch-general" }
        assertEquals("General", general.category)
    }

    @Test
    fun diskEnvelopeMatchesTheDesktopShape() {
        val library = NooksteadJson.parseLibrary(resource("desktop-export-v1.json"))
        val disk = NooksteadJson.toDiskJson(library)

        assertEquals(Schema.VERSION, disk.getInt("schemaVersion"))
        assertTrue(disk.getString("savedAt").endsWith("Z"))
        assertTrue(disk.has("streams"))
        assertFalse(disk.has("channels"))
        // Round-trips through the same parser the desktop uses.
        val restored = NooksteadJson.parseLibrary(disk.toString())
        assertEquals(library.channels.size, restored.channels.size)
    }

    @Test
    fun acceptsChannelsStreamsAndBareArrayEnvelopes() {
        val one = """[{"id":"ch-a","url":"https://cdn.example.com/a.m3u8","title":"A"}]"""
        val channels = """{"schemaVersion":1,"channels":$one}"""
        val streams = """{"schemaVersion":1,"savedAt":"2026-12-12T00:00:00.000Z","streams":$one}"""

        val fromArray = NooksteadJson.parseLibrary(one)
        val fromChannels = NooksteadJson.parseLibrary(channels)
        val fromStreams = NooksteadJson.parseLibrary(streams)

        assertEquals(1, fromArray.channels.size)
        assertEquals("ch-a", fromChannels.channels[0].id)
        assertEquals("https://cdn.example.com/a.m3u8", fromStreams.channels[0].url)
        assertEquals("A", fromArray.channels[0].title)
    }

    @Test
    fun unknownEnvelopeShapesProduceAnEmptyLibrary() {
        assertTrue(NooksteadJson.parseLibrary("{}").channels.isEmpty())
        assertTrue(NooksteadJson.parseLibrary("{\"channels\":\"nope\"}").channels.isEmpty())
        assertTrue(NooksteadJson.parseLibrary("").channels.isEmpty())
    }

    @Test
    fun exportHidesTombstonesUnlessAsked() {
        val library = MergeEngine.migrate(
            listOf(
                Channel(url = "https://cdn.example.com/alive.m3u8", title = "Alive"),
                Channel(
                    url = "https://cdn.example.com/gone.m3u8",
                    title = "Gone",
                    deletedAt = "2026-12-12T10:00:00.000Z",
                    updatedAt = "2026-12-12T10:00:00.000Z"
                )
            )
        )
        val without = NooksteadJson.exportJson(library, DeviceInfo(name = "TEST"), includeTombstones = false)
        val with = NooksteadJson.exportJson(library, DeviceInfo(name = "TEST"), includeTombstones = true)

        assertEquals(1, without.getJSONArray("channels").length())
        assertEquals(2, with.getJSONArray("channels").length())
        assertEquals("TEST", without.getJSONObject("device").getString("name"))
        assertEquals("Nookstead Player", without.getJSONObject("device").getString("app"))
        assertEquals(
            Schema.ASSIGNABLE_CATEGORIES.size,
            without.getJSONArray("categories").length()
        )
    }

    @Test
    fun libraryPayloadCarriesTombstonesForSync() {
        val library = MergeEngine.migrate(
            listOf(
                Channel(url = "https://cdn.example.com/alive.m3u8", title = "Alive"),
                Channel(
                    url = "https://cdn.example.com/gone.m3u8",
                    title = "Gone",
                    deletedAt = "2026-12-12T10:00:00.000Z",
                    updatedAt = "2026-12-12T10:00:00.000Z"
                )
            )
        )
        val payload = NooksteadJson.libraryPayload(library, includeTombstones = true)
        assertEquals(2, payload.getJSONArray("channels").length())
    }

    @Test
    fun syncPayloadsAndExportsOmitDeviceLocalHealthWhileDiskKeepsIt() {
        val library = MergeEngine.migrate(listOf(channel))
        val payload = NooksteadJson.libraryPayload(library)
        val exported = NooksteadJson.exportJson(library, DeviceInfo(name = "TEST"))
        val disk = NooksteadJson.toDiskJson(library)

        assertFalse(payload.getJSONArray("channels").getJSONObject(0).has("health"))
        assertFalse(exported.getJSONArray("channels").getJSONObject(0).has("health"))
        assertTrue(disk.getJSONArray("streams").getJSONObject(0).has("health"))
    }

    @Test
    fun statsParseWithSensibleDefaults() {
        val stats = NooksteadJson.statsFromJson(JSONObject("""{"added":3,"updated":2,"total":10}"""))
        assertEquals(3, stats.added)
        assertEquals(2, stats.updated)
        assertEquals(10, stats.total)
        assertEquals(0, NooksteadJson.statsFromJson(null).total)
    }

    private fun resource(name: String): String {
        val stream = javaClass.classLoader!!.getResourceAsStream(name)
            ?: error("missing test resource $name")
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
}
