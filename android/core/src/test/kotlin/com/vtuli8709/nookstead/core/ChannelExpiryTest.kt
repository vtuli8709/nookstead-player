package com.vtuli8709.nookstead.core.expiry

import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.merge.MergeEngine
import com.vtuli8709.nookstead.core.model.Channel
import com.vtuli8709.nookstead.core.model.Health
import com.vtuli8709.nookstead.core.model.Library
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelExpiryTest {

    private val now = 1_800_000_000_000L
    private fun ago(days: Int): String = Schema.formatMillis(now - days * 24L * 60L * 60L * 1000L)

    private fun channel(id: String, health: Health?): Channel =
        MergeEngine.migrate(listOf(Channel(id = id, url = "https://cdn.example.com/$id.m3u8"))).channels.first()
            .copy(health = health)

    @Test
    fun expiredMeansDownExpiredOrLegacyOffline() {
        assertTrue(ChannelExpiry.isExpired(channel("a", Health(state = "down"))))
        assertTrue(ChannelExpiry.isExpired(channel("a", Health(state = "expired"))))
        assertTrue(ChannelExpiry.isExpired(channel("a", Health(state = "offline"))))
        assertFalse(ChannelExpiry.isExpired(channel("a", Health(state = "live"))))
        assertFalse(ChannelExpiry.isExpired(channel("a", Health(state = "unknown"))))
        assertFalse(ChannelExpiry.isExpired(channel("a", null)))
        assertTrue(ChannelExpiry.isLive(channel("a", Health(state = "live"))))
    }

    @Test
    fun firstExpiredTimestampIsKeptUntilTheStreamWorksAgain() {
        val first = Health(state = "down", checkedAt = ago(3), expiredSince = ago(3))
        val stillDown = ChannelExpiry.withExpiry(first, Health(state = "down", checkedAt = ago(0)))
        assertEquals(first.expiredSince, stillDown.expiredSince)

        val recovered = ChannelExpiry.withExpiry(first, Health(state = "live", checkedAt = ago(0)))
        assertEquals("", recovered.expiredSince)

        val fresh = ChannelExpiry.withExpiry(null, Health(state = "down", checkedAt = ago(1)))
        assertEquals(ago(1), fresh.expiredSince)
    }

    @Test
    fun sevenDayExpiredChannelsAreTombstoned() {
        val library = Library(
            channels = listOf(
                channel("old", Health(state = "down", checkedAt = ago(8), expiredSince = ago(8))),
                channel("borderline", Health(state = "down", checkedAt = ago(6), expiredSince = ago(6))),
                channel("live", Health(state = "live", checkedAt = ago(9))),
                // Legacy down status without a tracked clock: kept until a
                // fresh check starts the 7-day countdown.
                channel("legacy", Health(state = "offline", checkedAt = ago(10)))
            )
        )
        val result = ChannelExpiry.prune(library, nowMillis = now)

        assertEquals(1, result.removed)
        val alive = MergeEngine.alive(result.library.channels).map { it.id }.toSet()
        assertEquals(setOf("borderline", "live", "legacy"), alive)
        // Tombstones still sync, so the delete reaches every device.
        val tombstoned = result.library.channels.filter { it.deletedAt != null }.map { it.id }.toSet()
        assertEquals(setOf("old"), tombstoned)
    }

    @Test
    fun alreadyDeletedChannelsAreNotTouched() {
        val deleted = channel("gone", Health(state = "down", expiredSince = ago(30)))
            .copy(deletedAt = ago(2), updatedAt = ago(2))
        val result = ChannelExpiry.prune(Library(channels = listOf(deleted)), nowMillis = now)
        assertEquals(0, result.removed)
        assertEquals(ago(2), result.library.channels.first().deletedAt)
    }

    @Test
    fun expiredAndRestrictedCanBeDeletedSeparately() {
        val library = Library(
            channels = listOf(
                channel("down", Health(state = "down")),
                channel("legacy", Health(state = "offline")),
                channel("locked", Health(state = "restricted")),
                channel("live", Health(state = "live")),
                channel("unknown", Health(state = "unknown"))
            )
        )

        val expired = ChannelExpiry.tombstone(library, ChannelExpiry.DELETABLE_EXPIRED, now)
        assertEquals(2, expired.removed)
        val afterExpired = MergeEngine.alive(expired.library.channels).map { it.id }.toSet()
        assertEquals(setOf("locked", "live", "unknown"), afterExpired)

        val restricted = ChannelExpiry.tombstone(library, ChannelExpiry.DELETABLE_RESTRICTED, now)
        assertEquals(1, restricted.removed)
        val afterRestricted = MergeEngine.alive(restricted.library.channels).map { it.id }.toSet()
        assertEquals(setOf("down", "legacy", "live", "unknown"), afterRestricted)
    }
}
