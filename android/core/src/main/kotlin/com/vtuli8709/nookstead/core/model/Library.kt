package com.vtuli8709.nookstead.core.model

import com.vtuli8709.nookstead.core.Schema

data class Library(
    val schemaVersion: Int = Schema.VERSION,
    val channels: List<Channel> = emptyList()
) {
    companion object {
        fun empty() = Library()
    }
}

data class DeviceInfo(
    val name: String = "",
    val app: String = "Nookstead Player",
    val version: String = ""
)

/** Sync/export payload; tombstones are optional (excluded for backups). */
data class ExportPayload(
    val schemaVersion: Int = Schema.VERSION,
    val exportedAt: String = "",
    val device: DeviceInfo = DeviceInfo(),
    val categories: List<String> = Schema.ASSIGNABLE_CATEGORIES,
    val channels: List<Channel> = emptyList()
)

data class MergeStats(
    val added: Int,
    val updated: Int,
    val total: Int
)

data class MergeResult(
    val library: Library,
    val stats: MergeStats
)
