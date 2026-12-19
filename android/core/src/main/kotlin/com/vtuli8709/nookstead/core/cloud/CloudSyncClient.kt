package com.vtuli8709.nookstead.core.cloud

import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.json.NooksteadJson
import com.vtuli8709.nookstead.core.model.Library
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStreamReader
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URL

/** An HTTP-level failure from the cloud (Supabase) service. */
class CloudException(
    val status: Int,
    override val message: String
) : IOException(message)

/** Where the Supabase project lives. Off until the user configures it. */
data class CloudConfig(
    val baseUrl: String = "",
    val anonKey: String = ""
) {
    val isConfigured: Boolean get() = baseUrl.isNotBlank() && anonKey.isNotBlank()

    companion object {
        fun normalizeBase(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                trimmed
            } else {
                "https://$trimmed"
            }
        }
    }
}

/**
 * A signed-in cloud account. The refresh token is the long-lived secret; the
 * access token is short-lived. The password is never stored.
 */
data class CloudSession(
    val accessToken: String = "",
    val refreshToken: String = "",
    val userId: String = "",
    val email: String = "",
    val expiresAtMillis: Long = 0L
) {
    fun isExpired(nowMillis: Long = System.currentTimeMillis()): Boolean =
        expiresAtMillis > 0 && nowMillis >= expiresAtMillis - 60_000
}

/** One row of the `libraries` table: the merged library for an account. */
data class CloudRow(
    val library: Library = Library.empty(),
    val updatedAt: String = "",
    val device: String = ""
)

/**
 * Client for a Supabase project: email/password auth plus one `libraries` row
 * per account. All calls are blocking; callers run them off the main thread.
 *
 * The database side is documented in `supabase/schema.sql` (row level security
 * restricts every row to its owner).
 */
class CloudSyncClient(
    private val connectTimeoutMs: Int = 8_000,
    private val readTimeoutMs: Int = 20_000
) {
    fun signIn(config: CloudConfig, email: String, password: String): CloudSession {
        requireConfigured(config)
        val body = JSONObject()
            .put("email", email.trim())
            .put("password", password)
        val text = request(
            "POST",
            authUrl(config, "password"),
            headers = mapOf("apikey" to config.anonKey),
            body = body
        )
        return parseSession(text, fallback = CloudSession(email = email.trim()))
    }

    fun signUp(config: CloudConfig, email: String, password: String): CloudSession {
        requireConfigured(config)
        val body = JSONObject()
            .put("email", email.trim())
            .put("password", password)
        val text = request("POST", config.baseUrl.trimEnd('/') + "/auth/v1/signup", mapOf("apikey" to config.anonKey), body)
        return parseSession(text, fallback = CloudSession(email = email.trim()))
    }

    fun refresh(config: CloudConfig, session: CloudSession): CloudSession {
        requireConfigured(config)
        val body = JSONObject().put("refresh_token", session.refreshToken)
        val text = request(
            "POST",
            authUrl(config, "refresh_token"),
            headers = mapOf("apikey" to config.anonKey),
            body = body
        )
        val refreshed = parseSession(text, fallback = session)
        return refreshed.copy(
            userId = refreshed.userId.ifEmpty { session.userId },
            email = refreshed.email.ifEmpty { session.email }
        )
    }

    /** The account's stored library, or null when the account has no row yet. */
    fun pullLibrary(config: CloudConfig, session: CloudSession): CloudRow? {
        requireConfigured(config)
        requireSession(session)
        val url = config.baseUrl.trimEnd('/') +
            "/rest/v1/libraries?select=payload,updated_at,device&user_id=eq." + session.userId
        val text = request("GET", url, headers = authHeaders(config, session))
        val array = try {
            JSONArray(text)
        } catch (e: Exception) {
            throw IOException("The cloud sent a malformed library response.", e)
        }
        if (array.length() == 0) return null
        val row = array.optJSONObject(0) ?: return null
        val payload = row.optJSONObject("payload") ?: return null
        return CloudRow(
            library = NooksteadJson.parseLibrary(payload),
            updatedAt = NooksteadJson.text(row, "updated_at"),
            device = NooksteadJson.text(row, "device")
        )
    }

    /** Upserts the account's single library row and returns what was stored. */
    fun pushLibrary(
        config: CloudConfig,
        session: CloudSession,
        library: Library,
        deviceName: String = ""
    ): CloudRow {
        requireConfigured(config)
        requireSession(session)
        val body = JSONObject()
            .put("user_id", session.userId)
            .put("payload", NooksteadJson.libraryPayload(library, includeTombstones = true))
            .put("updated_at", Schema.nowIso())
            .put("device", deviceName.take(60))
        val headers = authHeaders(config, session) + mapOf(
            "Prefer" to "resolution=merge-duplicates,return=representation"
        )
        val text = request(
            "POST",
            config.baseUrl.trimEnd('/') + "/rest/v1/libraries",
            headers = headers,
            body = body
        )
        val array = try {
            JSONArray(text)
        } catch (e: Exception) {
            throw IOException("The cloud sent a malformed save response.", e)
        }
        val row = array.optJSONObject(0) ?: return CloudRow(library = library)
        val payload = row.optJSONObject("payload")
        return CloudRow(
            library = if (payload == null) library else NooksteadJson.parseLibrary(payload),
            updatedAt = NooksteadJson.text(row, "updated_at"),
            device = NooksteadJson.text(row, "device")
        )
    }

    private fun parseSession(text: String, fallback: CloudSession): CloudSession {
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw IOException("The cloud sent a malformed sign-in response.", e)
        }
        val user = json.optJSONObject("user")
        val expiresIn = json.optLong("expires_in", 0L)
        return CloudSession(
            accessToken = NooksteadJson.text(json, "access_token"),
            refreshToken = NooksteadJson.text(json, "refresh_token"),
            userId = user?.let { NooksteadJson.text(it, "id") }.orEmpty()
                .ifEmpty { fallback.userId },
            email = user?.let { NooksteadJson.text(it, "email") }.orEmpty()
                .ifEmpty { fallback.email },
            expiresAtMillis = if (expiresIn > 0) {
                System.currentTimeMillis() + expiresIn * 1000L
            } else {
                fallback.expiresAtMillis
            }
        )
    }

    private fun authUrl(config: CloudConfig, grant: String): String =
        config.baseUrl.trimEnd('/') + "/auth/v1/token?grant_type=" + grant

    private fun authHeaders(config: CloudConfig, session: CloudSession): Map<String, String> = mapOf(
        "apikey" to config.anonKey,
        "Authorization" to "Bearer " + session.accessToken
    )

    private fun requireConfigured(config: CloudConfig) {
        if (!config.isConfigured) throw IllegalArgumentException("Cloud sync is not configured")
    }

    private fun requireSession(session: CloudSession) {
        if (session.accessToken.isEmpty() || session.userId.isEmpty()) {
            throw IllegalStateException("Not signed in to cloud sync")
        }
    }

    private fun request(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: JSONObject? = null
    ): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/json")
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (body != null) {
                // No streaming mode: it hides error response bodies.
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }

            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.let { readLimited(InputStreamReader(it, Charsets.UTF_8)) }.orEmpty()
            if (status !in 200..299) throw CloudException(status, errorMessage(status, text))
            return text
        } finally {
            connection.disconnect()
        }
    }

    private fun errorMessage(status: Int, text: String): String {
        val json = try {
            JSONObject(text)
        } catch (_: Exception) {
            JSONObject()
        }
        for (key in listOf("message", "error_description", "error", "msg")) {
            val value = NooksteadJson.text(json, key)
            if (value.isNotEmpty()) return value
        }
        return "HTTP $status"
    }

    private fun readLimited(reader: Reader): String {
        val builder = StringBuilder()
        val buffer = CharArray(8 * 1024)
        while (true) {
            val read = reader.read(buffer)
            if (read < 0) break
            if (builder.length + read > MAX_RESPONSE_CHARS) {
                throw IOException("The cloud response was too large.")
            }
            builder.append(buffer, 0, read)
        }
        return builder.toString()
    }

    private companion object {
        const val MAX_RESPONSE_CHARS = 8 * 1024 * 1024
    }
}
