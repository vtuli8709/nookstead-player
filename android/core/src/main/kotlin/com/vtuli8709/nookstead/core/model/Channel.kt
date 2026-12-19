package com.vtuli8709.nookstead.core.model

import com.vtuli8709.nookstead.core.Schema

/**
 * Device-local stream check result. Mirrors the desktop `normalizeHealth`
 * shape; never merged across devices.
 */
data class Health(
    val state: String = "unknown",
    val checkedAt: String = "",
    val httpStatus: Int = 0,
    val kind: String = "",
    val reason: String = "",
    /** First time this device saw the channel dead; cleared when it works again. */
    val expiredSince: String = ""
) {
    companion object {
        val STATES = setOf("live", "down", "expired", "restricted", "unknown")

        fun normalize(health: Health?): Health? {
            if (health == null) return null
            return Health(
                state = if (health.state in STATES) health.state else "unknown",
                checkedAt = Schema.str(health.checkedAt, 40),
                httpStatus = health.httpStatus,
                kind = Schema.str(health.kind, 20),
                reason = Schema.str(health.reason, 200),
                expiredSince = Schema.str(health.expiredSince, 40)
            )
        }
    }
}

/**
 * One saved channel, schema v1. Field names and truncation limits mirror the
 * desktop JSON exactly so a library can move between platforms losslessly.
 */
data class Channel(
    val id: String = "",
    val url: String = "",
    val type: String = "",
    val title: String = "",
    val channelName: String = "",
    val pageTitle: String = "",
    val pageUrl: String = "",
    val origin: String = "",
    val referer: String = "",
    val source: String = "",
    val category: String = Schema.DEFAULT_CATEGORY,
    val savedAt: String = "",
    val updatedAt: String = "",
    val deletedAt: String? = null,
    val customTitle: Boolean = false,
    val customCategory: Boolean = false,
    val health: Health? = null
) {
    val isDeleted: Boolean get() = !deletedAt.isNullOrEmpty()
}
