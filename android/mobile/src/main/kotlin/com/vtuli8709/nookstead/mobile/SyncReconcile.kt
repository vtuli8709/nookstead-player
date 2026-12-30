package com.vtuli8709.nookstead.mobile

import com.vtuli8709.nookstead.core.merge.MergeEngine
import com.vtuli8709.nookstead.core.model.Health
import com.vtuli8709.nookstead.core.model.Library

/**
 * Folds a finished sync round trip (built from the snapshot that was sent to
 * the desktop/cloud) back into [currentLocal], the library as it stands *now*.
 *
 * Replacing the library with the round-trip result would undo edits, adds and
 * deletes made while the request was in flight. Merging per-channel
 * last-write-wins keeps those local changes (and the incoming remote changes);
 * the next sync pushes them to the server.
 */
internal fun reconcileSyncResult(currentLocal: Library, synced: Library): Library =
    MergeEngine.mergeLibraries(currentLocal, synced).library

/**
 * Health is device-local, so a merge must not roll back the check results
 * that arrived while the sync's network round trip was in flight.
 */
internal fun preserveLocalHealth(merged: Library, local: Library): Library {
    val byId = HashMap<String, Health?>(local.channels.size * 2)
    for (channel in local.channels) {
        val health = channel.health ?: continue
        byId[channel.id] = health
    }
    return MergeEngine.setHealthBatch(merged, byId)
}
