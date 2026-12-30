package com.vtuli8709.nookstead.core.merge

import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.model.Channel
import com.vtuli8709.nookstead.core.model.DeviceInfo
import com.vtuli8709.nookstead.core.model.Health
import com.vtuli8709.nookstead.core.model.Library
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MergeEngineTest {

    private val t1 = minutesAgo(40)
    private val t2 = minutesAgo(30)
    private val t3 = minutesAgo(20)
    private val t4 = minutesAgo(10)

    private fun minutesAgo(minutes: Long): String =
        Schema.formatMillis(System.currentTimeMillis() - minutes * 60_000L)

    private fun millis(iso: String): Long = Schema.parseMillis(iso)!!

    private fun ch(
        url: String = "https://cdn.example.com/live.m3u8",
        id: String = "",
        title: String = "News",
        channelName: String = "News",
        category: String = "News",
        type: String = "HLS",
        savedAt: String = t1,
        updatedAt: String = t1,
        deletedAt: String? = null,
        customTitle: Boolean = false,
        customCategory: Boolean = false,
        health: Health? = null
    ) = Channel(
        id = id,
        url = url,
        type = type,
        title = title,
        channelName = channelName,
        category = category,
        savedAt = savedAt,
        updatedAt = updatedAt,
        deletedAt = deletedAt,
        customTitle = customTitle,
        customCategory = customCategory,
        health = health
    )

    private fun lib(vararg channels: Channel) = Library(channels = channels.toList())

    @Test
    fun migrateFillsIdUpdatedAtDeletedAtAndUppercasesType() {
        val library = MergeEngine.migrate(listOf(ch(id = "", updatedAt = "", type = "hls")))
        assertEquals(1, library.schemaVersion)
        assertEquals(1, library.channels.size)
        val channel = library.channels[0]
        assertTrue(channel.id.length > 3)
        assertEquals(t1, channel.updatedAt)
        assertNull(channel.deletedAt)
        assertEquals("HLS", channel.type)
    }

    @Test
    fun dropsRecordsWithoutUrlAndFallsBackToGeneralCategory() {
        val library = MergeEngine.migrate(
            listOf(Channel(title = "no url"), ch(category = "Nonsense"))
        )
        assertEquals(1, library.channels.size)
        assertEquals("General", library.channels[0].category)
    }

    @Test
    fun dedupesSameChannelUnderMixedCaseHosts() {
        val library = MergeEngine.migrate(
            listOf(
                ch(url = "https://CDN.example.com/live.m3u8", title = "Old"),
                ch(url = "https://cdn.example.com/live.m3u8", title = "New", updatedAt = t2)
            )
        )
        assertEquals(1, library.channels.size)
        assertEquals("New", library.channels[0].title)
    }

    @Test
    fun mergeAddsNewChannelsAndUpdatesNewerRecords() {
        val local = lib(ch(id = "a", title = "A"))
        val incoming = lib(
            ch(id = "a", title = "A2", updatedAt = t2),
            ch(id = "b", url = "https://cdn.example.com/second.m3u8", title = "B")
        )
        val result = MergeEngine.mergeLibraries(local, incoming)
        assertEquals(1, result.stats.added)
        assertEquals(1, result.stats.updated)
        assertEquals(2, result.stats.total)
        assertEquals("A2", result.library.channels.first { it.id == "a" }.title)
    }

    @Test
    fun anIdenticalMergeReportsNoUpdates() {
        val local = lib(
            ch(id = "a", title = "A"),
            ch(id = "b", url = "https://cdn.example.com/second.m3u8", title = "B")
        )
        val result = MergeEngine.mergeLibraries(local, local)
        assertEquals(0, result.stats.added)
        assertEquals(0, result.stats.updated)
        assertEquals(2, result.stats.total)
    }

    @Test
    fun deleteTombstoneSurvivesAnOlderEdit() {
        val local = lib(ch(id = "a", deletedAt = t3, updatedAt = t3))
        val incoming = lib(ch(id = "a", title = "Still Here", updatedAt = t2))
        val result = MergeEngine.mergeLibraries(local, incoming)
        assertTrue(MergeEngine.alive(result.library.channels).isEmpty())
        assertEquals(t3, result.library.channels[0].deletedAt)
    }

    @Test
    fun anEditNewerThanTheTombstoneResurrectsTheChannel() {
        val local = lib(ch(id = "a", deletedAt = t3, updatedAt = t3))
        val incoming = lib(ch(id = "a", title = "Back", updatedAt = t4))
        val result = MergeEngine.mergeLibraries(local, incoming)
        assertEquals(1, MergeEngine.alive(result.library.channels).size)
        assertNull(result.library.channels[0].deletedAt)
    }

    @Test
    fun deleteWinsWhenAnEditSharesItsTimestamp() {
        val local = lib(ch(id = "a", deletedAt = t3, updatedAt = t3))
        val incoming = lib(ch(id = "a", title = "Same Time", updatedAt = t3))
        val result = MergeEngine.mergeLibraries(local, incoming)
        assertNotNull(result.library.channels[0].deletedAt)
    }

    @Test
    fun customTitleBeatsANewerSyncedDefaultTitle() {
        val local = lib(ch(id = "a", title = "My Channel", channelName = "My Channel", customTitle = true, updatedAt = t2))
        val incoming = lib(ch(id = "a", title = "Auto Name", updatedAt = t3))
        val channel = MergeEngine.mergeLibraries(local, incoming).library.channels[0]
        assertEquals("My Channel", channel.title)
        assertTrue(channel.customTitle)
    }

    @Test
    fun customCategoryBeatsANewerSyncedDefaultCategory() {
        val local = lib(ch(id = "a", category = "Kids", customCategory = true, updatedAt = t2))
        val incoming = lib(ch(id = "a", category = "News", updatedAt = t3))
        val channel = MergeEngine.mergeLibraries(local, incoming).library.channels[0]
        assertEquals("Kids", channel.category)
        assertTrue(channel.customCategory)
    }

    @Test
    fun healthIsNeverMergedAcrossDevices() {
        val local = lib(ch(id = "a", health = Health(state = "live", checkedAt = t2)))
        val incoming = lib(ch(id = "a", updatedAt = t3, health = Health(state = "down", checkedAt = t3)))
        val merged = MergeEngine.mergeLibraries(local, incoming).library.channels[0]
        assertEquals("live", merged.health?.state)

        val fresh = MergeEngine.mergeLibraries(Library.empty(), incoming).library.channels[0]
        assertNull(fresh.health)
    }

    @Test
    fun tombstonesOlderThanThirtyDaysArePurged() {
        val old = Schema.formatMillis(System.currentTimeMillis() - 31L * 24L * 60L * 60L * 1000L)
        val library = MergeEngine.migrate(listOf(ch(deletedAt = old, updatedAt = old)))
        assertEquals(0, library.channels.size)
    }

    @Test
    fun capsTheLibraryAtFiveHundredLiveChannels() {
        val many = (0 until 520).map { ch(url = "https://cdn.example.com/live$it.m3u8") }
        assertEquals(500, MergeEngine.migrate(many).channels.size)
    }

    @Test
    fun renameAndSetCategoryActuallyModifyTheRecord() {
        val library = MergeEngine.migrate(listOf(ch(id = "a")))
        val renamed = MergeEngine.rename(library, "https://cdn.example.com/live.m3u8", "Custom TV Name", millis(t2))
        val channel = renamed.channels[0]
        assertEquals("Custom TV Name", channel.title)
        assertTrue(channel.customTitle)
        assertEquals("https://cdn.example.com/live.m3u8", channel.url)

        val recategorised = MergeEngine.setCategory(renamed, "a", "Sport", millis(t3))
        assertEquals("Sport", recategorised.channels[0].category)
        assertTrue(recategorised.channels[0].customCategory)
    }

    @Test
    fun removeTombstonesAndUpsertRevivesAtTheTop() {
        val library = MergeEngine.migrate(listOf(ch(id = "a")))
        val removed = MergeEngine.remove(library, "a", millis(t2))
        assertTrue(MergeEngine.alive(removed.channels).isEmpty())
        assertEquals(t2, removed.channels[0].deletedAt)

        val back = MergeEngine.upsert(
            removed,
            Channel(url = "https://cdn.example.com/live.m3u8", title = "News"),
            millis(t3)
        )
        assertEquals(1, MergeEngine.alive(back.channels).size)
        assertNull(back.channels[0].deletedAt)
        assertEquals(t3, back.channels[0].savedAt)
    }

    @Test
    fun exportHidesTombstonesAndCanIncludeThemForSync() {
        val library = MergeEngine.migrate(
            listOf(
                ch(id = "a"),
                ch(id = "b", url = "https://cdn.example.com/gone.m3u8", deletedAt = t2, updatedAt = t2)
            )
        )
        assertEquals(1, MergeEngine.toExport(library, DeviceInfo(name = "PC")).channels.size)
        assertEquals(2, MergeEngine.toExport(library, includeTombstones = true).channels.size)
        assertEquals("DESKTOP-X", MergeEngine.toExport(library, DeviceInfo(name = "DESKTOP-X", version = "1.0.0")).device.name)
        assertEquals(Schema.VERSION, MergeEngine.toExport(library).schemaVersion)
        assertEquals(Schema.ASSIGNABLE_CATEGORIES, MergeEngine.toExport(library).categories)
    }

    @Test
    fun identityFallsBackToIdWhenUrlsDiffer() {
        val local = lib(ch(id = "a", url = "https://cdn.example.com/one.m3u8"))
        val incoming = lib(ch(id = "a", url = "https://cdn.example.com/two.m3u8", title = "Moved", updatedAt = t2))
        val library = MergeEngine.mergeLibraries(local, incoming).library
        assertEquals(1, library.channels.size)
        assertEquals("https://cdn.example.com/two.m3u8", library.channels[0].url)
    }

    @Test
    fun identityFallsBackToUrlWhenIdsDiffer() {
        val local = lib(ch(id = "a"))
        val incoming = lib(ch(id = "b", title = "Same Stream", updatedAt = t2))
        val library = MergeEngine.mergeLibraries(local, incoming).library
        assertEquals(1, library.channels.size)
        assertEquals("a", library.channels[0].id)
        assertEquals("Same Stream", library.channels[0].title)
    }

    @Test
    fun liveChannelsSortBeforeTombstones() {
        val library = MergeEngine.migrate(
            listOf(
                ch(id = "alive", savedAt = t1, updatedAt = t1),
                ch(id = "dead", url = "https://cdn.example.com/gone.m3u8", deletedAt = t3, updatedAt = t3)
            )
        )
        assertEquals(2, library.channels.size)
        assertNull(library.channels[0].deletedAt)
        assertNotNull(library.channels[1].deletedAt)
    }

    @Test
    fun updateStreamLinkKeepsIdentityAndClearsOldHealth() {
        val before = MergeEngine.migrate(
            listOf(
                ch(
                    id = "chan-1",
                    url = "https://cdn.example.com/live.m3u8?expires=100",
                    updatedAt = t1,
                    health = Health(state = "restricted", checkedAt = t2, httpStatus = 403)
                )
            )
        ).channels.first().copy(pageUrl = "https://page.example/watch", referer = "https://page.example/watch")
        val library = Library(channels = listOf(before))
        val now = System.currentTimeMillis()
        val updated = MergeEngine.updateStreamLink(
            library,
            "chan-1",
            "https://cdn.example.com/live.m3u8?expires=200",
            nowMillis = now
        )
        val channel = updated.channels.single()
        assertEquals("chan-1", channel.id)
        assertEquals("https://cdn.example.com/live.m3u8?expires=200", channel.url)
        assertEquals("https://page.example/watch", channel.pageUrl)
        assertEquals(Schema.formatMillis(now), channel.updatedAt)
        assertNull(channel.health)
    }

    @Test
    fun updateStreamLinkLeavesTombstonesAndNoOpsAlone() {
        val dead = ch(id = "dead", deletedAt = t2, updatedAt = t2)
        val library = MergeEngine.migrate(listOf(dead))
        val unchanged = MergeEngine.updateStreamLink(
            library,
            "dead",
            "https://cdn.example.com/new.m3u8",
            nowMillis = System.currentTimeMillis()
        )
        assertTrue(unchanged.channels.single().deletedAt != null)
        assertEquals(dead.url, unchanged.channels.single().url)
    }

    @Test
    fun clearProducesAnEmptyV1Library() {
        val cleared = MergeEngine.clear()
        assertEquals(Schema.VERSION, cleared.schemaVersion)
        assertTrue(cleared.channels.isEmpty())
    }
}
