package com.vtuli8709.nookstead.mobile

import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.merge.MergeEngine
import com.vtuli8709.nookstead.core.model.Channel
import com.vtuli8709.nookstead.core.model.Health
import com.vtuli8709.nookstead.core.model.Library
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the cloud-sync race: a manual sync sends a snapshot of
 * the library and adopts the round-trip result later. Edits, adds and deletes
 * made while the request is in flight must survive that adoption.
 */
class SyncReconcileTest {

    private val now = 1_800_000_000_000L
    private fun iso(millis: Long): String = Schema.formatMillis(millis)
    private val t1 = iso(now - 40 * 60_000L)
    private val t2 = iso(now - 30 * 60_000L)
    private val editAt = iso(now - 5 * 60_000L)

    private fun channel(
        id: String,
        title: String,
        updatedAt: String = t1,
        deletedAt: String? = null,
        customTitle: Boolean = false
    ) = Channel(
        id = id,
        url = "https://cdn.example.com/$id.m3u8",
        type = "HLS",
        title = title,
        channelName = title,
        category = "News",
        savedAt = t1,
        updatedAt = updatedAt,
        deletedAt = deletedAt,
        customTitle = customTitle
    )

    private fun libraryOf(vararg channels: Channel): Library =
        MergeEngine.migrate(channels.toList(), nowMillis = now)

    private fun library(channels: List<Channel>): Library = Library(channels = channels)

    @Test
    fun cloudRoundTripDoesNotUndoEditsAddsOrDeletesMadeDuringTheSync() {
        val initial = libraryOf(
            channel("ch-a", "Alpha"),
            channel("ch-c", "Gamma")
        )
        // What gets pushed at the start of the cloud sync.
        val snapshot = initial

        // While the request is in flight the user:
        //  - renames Alpha,
        //  - adds a new channel Bravo,
        //  - deletes Gamma (tombstone).
        val renamed = initial.channels.first { it.id == "ch-a" }
            .copy(title = "Alpha (renamed)", customTitle = true, updatedAt = editAt)
        val added = channel("ch-b", "Bravo", updatedAt = editAt)
        val currentAfterUserEdits = MergeEngine.mergeLibraries(
            initial,
            library(listOf(renamed, added))
        ).library
        val currentWithDelete = MergeEngine.remove(currentAfterUserEdits, "ch-c", now - 60_000L)

        // The cloud round trip merged the snapshot with a remote library that
        // also added Delta, and returns that merged result.
        val remote = libraryOf(channel("ch-d", "Delta", updatedAt = t2))
        val cloudResult = MergeEngine.mergeLibraries(snapshot, remote).library
        assertNull("precondition: server result predates the local delete",
            cloudResult.channels.firstOrNull { it.id == "ch-c" }?.deletedAt)
        // The server result reflects the old Alpha title (it never saw the rename).
        assertEquals("Alpha", cloudResult.channels.first { it.id == "ch-a" }.title)

        // This is what AppState.syncCloudLocked does when the result arrives.
        val adopted = reconcileSyncResult(currentWithDelete, cloudResult)

        val alpha = adopted.channels.first { it.id == "ch-a" }
        assertEquals("Alpha (renamed)", alpha.title)
        assertTrue(alpha.customTitle)
        assertNotNull("local add during sync survives", adopted.channels.firstOrNull { it.id == "ch-b" })
        val gamma = adopted.channels.first { it.id == "ch-c" }
        assertTrue("local delete during sync survives as a tombstone", gamma.isDeleted)
        assertFalse(MergeEngine.alive(adopted.channels).any { it.id == "ch-c" })
        assertNotNull("remote add from the sync round trip is adopted", adopted.channels.firstOrNull { it.id == "ch-d" })
    }

    @Test
    fun healthResultArrivingDuringTheSyncIsNotRolledBack() {
        val initial = MergeEngine.setHealth(
            libraryOf(channel("ch-a", "Alpha")),
            "ch-a",
            Health(state = "live", checkedAt = t1, httpStatus = 200)
        )
        val snapshot = initial

        // A health check finishes while the cloud request is in flight.
        val currentAfterHealth = MergeEngine.setHealth(
            initial,
            "ch-a",
            Health(state = "down", checkedAt = editAt, httpStatus = 503)
        )
        // The cloud round trip only knows the older health (normally health is
        // stripped from sync payloads; this guards any stale local value too).
        val cloudResult = MergeEngine.mergeLibraries(snapshot, Library.empty()).library

        val adopted = preserveLocalHealth(
            reconcileSyncResult(currentAfterHealth, cloudResult),
            currentAfterHealth
        )

        val health = adopted.channels.first { it.id == "ch-a" }.health
        assertEquals("down", health?.state)
        assertEquals(503, health?.httpStatus)
    }
}
