package com.vtuli8709.nookstead.core.cloud

import com.vtuli8709.nookstead.core.merge.MergeEngine
import com.vtuli8709.nookstead.core.model.Library
import com.vtuli8709.nookstead.core.model.MergeStats

data class CloudSyncResult(
    val library: Library = Library.empty(),
    val stats: MergeStats = MergeStats(0, 0, 0),
    val remoteUpdatedAt: String = ""
)

/**
 * One cloud sync round trip, using the same merge rules as the LAN path:
 * pull the account's row, merge it with this device's library, push the
 * merged result back, and adopt what the service stored.
 *
 * Two devices syncing at once cannot lose edits permanently: the loser's
 * local library still holds its channels, and its next pull-merge-push
 * folds them back in (per-channel last-write-wins).
 */
class CloudSyncEngine(
    private val client: CloudSyncClient = CloudSyncClient()
) {
    fun sync(
        config: CloudConfig,
        session: CloudSession,
        local: Library,
        deviceName: String = ""
    ): CloudSyncResult {
        val remote = client.pullLibrary(config, session)
        val merged = if (remote == null) {
            CloudSyncResult(library = local)
        } else {
            val result = MergeEngine.mergeLibraries(local, remote.library)
            CloudSyncResult(library = result.library, stats = result.stats)
        }
        if (merged.library.channels.isEmpty() && remote == null) {
            // Nothing local and nothing remote: nothing to push.
            return merged
        }
        val pushed = client.pushLibrary(config, session, merged.library, deviceName)
        return merged.copy(
            library = MergeEngine.mergeLibraries(merged.library, pushed.library).library,
            remoteUpdatedAt = pushed.updatedAt
        )
    }
}
