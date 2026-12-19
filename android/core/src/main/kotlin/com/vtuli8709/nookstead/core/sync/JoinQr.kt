package com.vtuli8709.nookstead.core.sync

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * A desktop connection shared from one paired device to another (TV shows
 * the QR, phone scans it). It carries the same bearer token the desktop
 * issued, so only show it on demand and never leave it on screen.
 */
data class JoinPayload(
    val baseUrl: String,
    val token: String,
    val deviceId: String,
    val desktopName: String
) {
    fun toPairedDesktop(pairedAt: String = ""): PairedDesktop = PairedDesktop(
        baseUrl = baseUrl,
        token = token,
        deviceId = deviceId,
        desktopName = desktopName,
        pairedAt = pairedAt
    )
}

/**
 * The "join an existing connection" QR format:
 *
 *     nookstead://join?url=http%3A%2F%2F192.168.1.20%3A47616&token=...&device=dev-...&name=DESKTOP-7
 *
 * Hand-rolled parsing so it also runs in JVM unit tests.
 */
object JoinQr {
    const val SCHEME = "nookstead://join"

    fun encode(payload: JoinPayload): String {
        fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
        return "$SCHEME?url=${enc(payload.baseUrl)}" +
            "&token=${enc(payload.token)}" +
            "&device=${enc(payload.deviceId)}" +
            "&name=${enc(payload.desktopName)}"
    }

    fun decode(text: String): JoinPayload? {
        val trimmed = text.trim()
        if (!trimmed.regionMatches(0, SCHEME, 0, SCHEME.length, ignoreCase = true)) return null
        val rest = trimmed.substring(SCHEME.length)
        if (!rest.startsWith("?")) return null

        val params = HashMap<String, String>()
        for (part in rest.substring(1).split("&")) {
            val index = part.indexOf('=')
            if (index <= 0) continue
            val key = part.substring(0, index)
            val value = try {
                URLDecoder.decode(part.substring(index + 1), "UTF-8")
            } catch (_: Exception) {
                part.substring(index + 1)
            }
            params[key] = value
        }

        val baseUrl = SyncTarget.normalize(params["url"]) ?: return null
        val token = params["token"]?.trim().orEmpty()
        if (token.isEmpty()) return null
        return JoinPayload(
            baseUrl = baseUrl,
            token = token,
            deviceId = params["device"]?.trim().orEmpty(),
            desktopName = params["name"]?.trim().orEmpty()
        )
    }
}
