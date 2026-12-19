package com.vtuli8709.nookstead.core.expiry

import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.merge.MergeEngine
import com.vtuli8709.nookstead.core.model.Channel
import com.vtuli8709.nookstead.core.model.Health
import com.vtuli8709.nookstead.core.model.Library

data class PruneResult(val library: Library, val removed: Int)

/**
 * Expiry rules shared by the desktop and the Android apps:
 *
 * - A channel is expired when its last check said it is dead
 *   (`down`/`expired`, or `offline` from older Android builds).
 * - The first time a device sees it expired is remembered in
 *   [Health.expiredSince] and cleared as soon as a check succeeds, so a
 *   flapping stream restarts the clock.
 * - Expired channels are hidden from the list and cannot be played.
 * - One that stays expired for [RETENTION_DAYS] days is tombstoned, so the
 *   deletion merges to every device on the next sync.
 */
object ChannelExpiry {
    const val RETENTION_DAYS = 7

    private val EXPIRED_STATES = setOf("down", "expired", "offline")
    private val RESTRICTED_STATES = setOf("restricted")

    /** States the "delete expired" action removes. */
    val DELETABLE_EXPIRED: Set<String> = EXPIRED_STATES

    /** States the "delete restricted" action removes. */
    val DELETABLE_RESTRICTED: Set<String> = RESTRICTED_STATES

    fun isExpired(channel: Channel): Boolean =
        channel.health?.state in EXPIRED_STATES

    fun isRestricted(channel: Channel): Boolean =
        channel.health?.state in RESTRICTED_STATES

    fun isLive(channel: Channel): Boolean =
        channel.health?.state == "live"

    /** Carries the first-expired timestamp across a fresh check result. */
    fun withExpiry(previous: Health?, checked: Health): Health {
        if (checked.state !in EXPIRED_STATES) return checked.copy(expiredSince = "")
        val since = previous?.expiredSince.orEmpty().ifEmpty { checked.checkedAt }
        return checked.copy(expiredSince = since)
    }

    /**
     * Tombstones every alive channel whose health state is in [states], so the
     * delete merges to all devices. Returns the new library and the count.
     */
    fun tombstone(
        library: Library,
        states: Set<String>,
        nowMillis: Long = System.currentTimeMillis()
    ): PruneResult {
        if (states.isEmpty()) return PruneResult(library, 0)
        var next = library
        var removed = 0
        for (channel in library.channels) {
            if (channel.deletedAt != null) continue
            val state = channel.health?.state ?: continue
            if (state in states) {
                next = MergeEngine.remove(next, channel.id, nowMillis)
                removed += 1
            }
        }
        return PruneResult(next, removed)
    }

    /** Tombstones channels that have stayed expired for [days] days. */
    fun prune(
        library: Library,
        nowMillis: Long = System.currentTimeMillis(),
        days: Int = RETENTION_DAYS
    ): PruneResult {
        val cutoff = nowMillis - days * 24L * 60L * 60L * 1000L
        var next = library
        var removed = 0
        for (channel in library.channels) {
            if (channel.deletedAt != null) continue
            if (!isExpired(channel)) continue
            // Only a tracked first-expired time counts: a legacy "down"
            // status must not delete a channel the moment this runs.
            val since = Schema.parseMillis(channel.health?.expiredSince) ?: continue
            if (since <= cutoff) {
                next = MergeEngine.remove(next, channel.id, nowMillis)
                removed += 1
            }
        }
        return PruneResult(next, removed)
    }
}
