package com.vtuli8709.nookstead.core.sync

import com.vtuli8709.nookstead.core.json.NooksteadJson
import com.vtuli8709.nookstead.core.model.DeviceInfo
import com.vtuli8709.nookstead.core.model.Library
import com.vtuli8709.nookstead.core.model.MergeStats
import org.json.JSONObject
import java.io.IOException
import java.io.InputStreamReader
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URL

/** An HTTP-level failure from the desktop sync server. */
class SyncException(
    val status: Int,
    override val message: String,
    val attemptsLeft: Int? = null,
    val pairingOpen: Boolean? = null
) : IOException(message)

data class PairInfo(
    val app: String = "",
    val version: String = "",
    val schemaVersion: Int = 0,
    val name: String = "",
    val port: Int = 0,
    val pairing: Boolean = false,
    val expiresAt: Long = 0L
)

data class PairResult(
    val token: String = "",
    val deviceId: String = "",
    val desktopName: String = "",
    val schemaVersion: Int = 0,
    val library: Library = Library.empty()
)

data class PullResult(
    val deviceId: String = "",
    val deviceName: String = "",
    val library: Library = Library.empty()
)

data class PushResult(
    val library: Library = Library.empty(),
    val stats: MergeStats = MergeStats(0, 0, 0)
)

/**
 * Client for the desktop LAN server (`src/lan-sync.js`), Phase A.
 *
 * All calls are blocking; callers run them off the main thread. No redirects
 * are followed and only cleartext HTTP to a LAN address is supported, matching
 * what the server itself accepts.
 */
class SyncClient(
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 20_000,
    private val appVersion: String = ""
) {
    fun info(baseUrl: String): PairInfo {
        val json = execute("GET", baseUrl, "/pair/info")
        return PairInfo(
            app = NooksteadJson.text(json, "app"),
            version = NooksteadJson.text(json, "version"),
            schemaVersion = json.optInt("schemaVersion", 0),
            name = NooksteadJson.text(json, "name"),
            port = json.optInt("port", 0),
            pairing = json.optBoolean("pairing", false),
            expiresAt = json.optLong("expiresAt", 0L)
        )
    }

    fun pair(
        baseUrl: String,
        code: String,
        deviceName: String,
        platform: String = "android-tv"
    ): PairResult {
        val body = JSONObject().apply {
            put("code", code.trim())
            put("deviceName", deviceName)
            put("platform", platform)
        }
        val json = execute("POST", baseUrl, "/pair", body = body)
        val libraryJson = json.optJSONObject("library")
        val library = if (libraryJson == null) Library.empty() else NooksteadJson.parseLibrary(libraryJson)
        return PairResult(
            token = NooksteadJson.text(json, "token"),
            deviceId = NooksteadJson.text(json, "deviceId"),
            desktopName = libraryJson
                ?.optJSONObject("device")
                ?.let { NooksteadJson.text(it, "name") }
                .orEmpty(),
            schemaVersion = json.optInt("schemaVersion", 0),
            library = library
        )
    }

    fun pull(baseUrl: String, token: String): PullResult {
        val json = execute("GET", baseUrl, "/library", token = token)
        val device = json.optJSONObject("device")
        val libraryJson = json.optJSONObject("library")
        return PullResult(
            deviceId = device?.let { NooksteadJson.text(it, "id") }.orEmpty(),
            deviceName = device?.let { NooksteadJson.text(it, "name") }.orEmpty(),
            library = if (libraryJson == null) Library.empty() else NooksteadJson.parseLibrary(libraryJson)
        )
    }

    /**
     * Push the full local library (tombstones included) and receive the
     * merged result. One round trip both pushes this device's edits and pulls
     * the desktop's.
     */
    fun push(
        baseUrl: String,
        token: String,
        library: Library,
        device: DeviceInfo = DeviceInfo(app = "Nookstead Player", version = appVersion)
    ): PushResult {
        val body = JSONObject().put(
            "library",
            NooksteadJson.libraryPayload(library, includeTombstones = true)
        )
        val json = execute("POST", baseUrl, "/library", token = token, body = body)
        val libraryJson = json.optJSONObject("library")
        return PushResult(
            library = if (libraryJson == null) Library.empty() else NooksteadJson.parseLibrary(libraryJson),
            stats = NooksteadJson.statsFromJson(json.optJSONObject("stats"))
        )
    }

    private fun execute(
        method: String,
        baseUrl: String,
        path: String,
        token: String? = null,
        body: JSONObject? = null
    ): JSONObject {
        val url = URL(baseUrl.trimEnd('/') + path)
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "Nookstead-Player-Android/$appVersion")
            token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }

            if (body != null) {
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                // Do not use setFixedLengthStreamingMode: with streaming
                // mode HttpURLConnection hides the error response body
                // (getErrorStream() returns null for non-2xx responses).
                connection.outputStream.use { it.write(bytes) }
            }

            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.let { readLimited(InputStreamReader(it, Charsets.UTF_8)) }.orEmpty()

            if (status !in 200..299) throw errorFrom(status, text)
            if (text.isEmpty()) return JSONObject()
            return try {
                JSONObject(text)
            } catch (e: Exception) {
                throw IOException("The desktop sent a malformed response (HTTP $status).", e)
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun errorFrom(status: Int, text: String): SyncException {
        val json = try {
            JSONObject(text)
        } catch (_: Exception) {
            JSONObject()
        }
        val message = if (json.has("error") && !json.isNull("error")) {
            json.optString("error")
        } else {
            "HTTP $status"
        }
        val attemptsLeft = if (json.has("attemptsLeft")) json.optInt("attemptsLeft") else null
        val pairingOpen = if (json.has("pairing")) json.optBoolean("pairing") else null
        return SyncException(status, message, attemptsLeft, pairingOpen)
    }

    private fun readLimited(reader: Reader): String {
        val builder = StringBuilder()
        val buffer = CharArray(8 * 1024)
        while (true) {
            val read = reader.read(buffer)
            if (read < 0) break
            if (builder.length + read > MAX_RESPONSE_CHARS) {
                throw IOException("The desktop response was too large.")
            }
            builder.append(buffer, 0, read)
        }
        return builder.toString()
    }

    private companion object {
        const val MAX_RESPONSE_CHARS = 8 * 1024 * 1024
    }
}
