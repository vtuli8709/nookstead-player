package com.vtuli8709.nookstead.core.cloud

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.vtuli8709.nookstead.core.merge.MergeEngine
import com.vtuli8709.nookstead.core.model.Channel
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

/**
 * Exercises the Supabase client against an in-process server that speaks the
 * same REST shapes. The real service is opt-in and never called from tests.
 */
class CloudSyncClientTest {

    private var server: HttpServer? = null
    private val handlerFailure = AtomicReference<Throwable?>(null)

    @After
    fun tearDown() {
        server?.stop(0)
        server = null
    }

    @Test
    fun signInPostsCredentialsAndParsesSession() {
        serve { exchange, body ->
            assertEquals("POST", exchange.requestMethod)
            assertEquals("/auth/v1/token", exchange.requestURI.path)
            assertEquals("grant_type=password", exchange.requestURI.query)
            assertEquals("anon-key", exchange.requestHeaders.getFirst("apikey"))
            val request = JSONObject(body)
            assertEquals("player@example.com", request.getString("email"))
            assertEquals("secret", request.getString("password"))
            respond(
                exchange, 200,
                """{"access_token":"access-1","refresh_token":"refresh-1","expires_in":3600,
                    "user":{"id":"user-1","email":"player@example.com"}}"""
            )
        }

        val session = CloudSyncClient().signIn(config(), "player@example.com", "secret")
        assertNoHandlerFailure()

        assertEquals("access-1", session.accessToken)
        assertEquals("refresh-1", session.refreshToken)
        assertEquals("user-1", session.userId)
        assertEquals("player@example.com", session.email)
        assertTrue(session.expiresAtMillis > System.currentTimeMillis())
    }

    @Test
    fun signInErrorSurfacesTheServiceMessage() {
        serve { exchange, _ ->
            respond(
                exchange, 400,
                """{"error":"invalid_grant","error_description":"Invalid login credentials"}"""
            )
        }

        try {
            CloudSyncClient().signIn(config(), "player@example.com", "wrong")
            fail("expected CloudException")
        } catch (e: CloudException) {
            assertNoHandlerFailure()
            assertEquals(400, e.status)
            assertEquals("Invalid login credentials", e.message)
        }
    }

    @Test
    fun refreshKeepsTheStoredIdentity() {
        serve { exchange, body ->
            assertEquals("/auth/v1/token", exchange.requestURI.path)
            assertEquals("grant_type=refresh_token", exchange.requestURI.query)
            assertEquals("refresh-1", JSONObject(body).getString("refresh_token"))
            // Supabase's refresh response has no user object.
            respond(exchange, 200, """{"access_token":"access-2","refresh_token":"refresh-2","expires_in":3600}""")
        }

        val old = CloudSession(
            accessToken = "access-1",
            refreshToken = "refresh-1",
            userId = "user-1",
            email = "player@example.com"
        )
        val session = CloudSyncClient().refresh(config(), old)
        assertNoHandlerFailure()

        assertEquals("access-2", session.accessToken)
        assertEquals("refresh-2", session.refreshToken)
        assertEquals("user-1", session.userId)
        assertEquals("player@example.com", session.email)
    }

    @Test
    fun pullReturnsNullWhenTheAccountHasNoRow() {
        serve { exchange, _ ->
            assertEquals("GET", exchange.requestMethod)
            assertEquals("/rest/v1/libraries", exchange.requestURI.path)
            assertTrue(exchange.requestURI.query.contains("user_id=eq.user-1"))
            assertEquals("Bearer access-1", exchange.requestHeaders.getFirst("Authorization"))
            assertEquals("anon-key", exchange.requestHeaders.getFirst("apikey"))
            respond(exchange, 200, "[]")
        }

        assertNull(CloudSyncClient().pullLibrary(config(), session()))
        assertNoHandlerFailure()
    }

    @Test
    fun pullParsesTheStoredLibrary() {
        serve { exchange, _ ->
            respond(exchange, 200, """[{"payload":$libraryJson,"updated_at":"2026-12-12T20:00:00+00:00","device":"AFTMM"}]""")
        }

        val row = CloudSyncClient().pullLibrary(config(), session())
        assertNoHandlerFailure()

        assertNotNull(row)
        assertEquals("AFTMM", row!!.device)
        assertEquals(2, row.library.channels.size)
        assertEquals("Alpha", row.library.channels.first { it.id == "ch-a" }.title)
    }

    @Test
    fun pushUpsertsWithTheBearerToken() {
        serve { exchange, body ->
            assertEquals("POST", exchange.requestMethod)
            assertEquals("/rest/v1/libraries", exchange.requestURI.path)
            assertEquals("Bearer access-1", exchange.requestHeaders.getFirst("Authorization"))
            assertTrue(exchange.requestHeaders.getFirst("Prefer").contains("merge-duplicates"))
            val request = JSONObject(body)
            assertEquals("user-1", request.getString("user_id"))
            assertEquals("AFTMM", request.getString("device"))
            val payload = request.getJSONObject("payload")
            assertEquals(2, payload.getJSONArray("channels").length())
            respond(
                exchange, 201,
                """[{"payload":${payload},"updated_at":"2026-12-12T20:00:00+00:00","device":"AFTMM"}]"""
            )
        }

        val library = MergeEngine.migrate(
            listOf(
                Channel(id = "ch-a", url = "https://cdn.example.com/a.m3u8", title = "Alpha"),
                Channel(id = "ch-b", url = "https://cdn.example.com/b.m3u8", title = "Beta")
            )
        )
        val row = CloudSyncClient().pushLibrary(config(), session(), library, "AFTMM")
        assertNoHandlerFailure()

        assertEquals(2, row.library.channels.size)
        assertEquals("AFTMM", row.device)
    }

    @Test
    fun expiredTokenSurfacesAsCloudException() {
        serve { exchange, _ ->
            respond(exchange, 401, """{"message":"JWT expired"}""")
        }

        try {
            CloudSyncClient().pullLibrary(config(), session())
            fail("expected CloudException")
        } catch (e: CloudException) {
            assertNoHandlerFailure()
            assertEquals(401, e.status)
            assertEquals("JWT expired", e.message)
        }
    }

    @Test
    fun syncMergesRemoteAndLocalAndPushesTheUnion() {
        var pushed: JSONObject? = null
        serve { exchange, body ->
            if (exchange.requestMethod == "GET") {
                respond(exchange, 200, """[{"payload":$libraryJson,"updated_at":"2026-12-12T20:00:00+00:00","device":"DESKTOP"}]""")
            } else {
                pushed = JSONObject(body)
                val payload = pushed!!.getJSONObject("payload")
                respond(exchange, 201, """[{"payload":$payload,"updated_at":"2026-12-12T21:00:00+00:00","device":"AFTMM"}]""")
            }
        }

        val local = MergeEngine.migrate(
            listOf(
                Channel(id = "ch-local", url = "https://cdn.example.com/local.m3u8", title = "Local Only")
            )
        )
        val result = CloudSyncEngine().sync(config(), session(), local, "AFTMM")
        assertNoHandlerFailure()

        assertEquals(3, result.library.channels.size)
        assertNotNull(pushed)
        assertEquals(3, pushed!!.getJSONObject("payload").getJSONArray("channels").length())
        assertEquals("2026-12-12T21:00:00+00:00", result.remoteUpdatedAt)
    }

    private fun serve(handler: (HttpExchange, String) -> Unit) {
        handlerFailure.set(null)
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/") { exchange ->
            val body = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
            try {
                handler(exchange, body)
            } catch (t: Throwable) {
                handlerFailure.set(t)
                respond(exchange, 500, """{"message":"test handler failed"}""")
            }
        }
        http.start()
        server = http
    }

    private fun respond(exchange: HttpExchange, status: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun config(): CloudConfig =
        CloudConfig(baseUrl = "http://127.0.0.1:${server!!.address.port}", anonKey = "anon-key")

    private fun session(): CloudSession =
        CloudSession(accessToken = "access-1", refreshToken = "refresh-1", userId = "user-1", email = "player@example.com")

    private fun assertNoHandlerFailure() {
        handlerFailure.get()?.let { throw AssertionError("test server handler failed", it) }
    }

    private companion object {
        val libraryJson = """
            {
              "schemaVersion": 1,
              "channels": [
                {"id":"ch-a","url":"https://cdn.example.com/a.m3u8","type":"HLS","title":"Alpha",
                 "channelName":"Alpha","category":"News",
                 "savedAt":"2026-12-12T09:00:00.000Z","updatedAt":"2026-12-12T09:00:00.000Z","deletedAt":null},
                {"id":"ch-b","url":"https://cdn.example.com/b.m3u8","type":"HLS","title":"Beta",
                 "channelName":"Beta","category":"Sport",
                 "savedAt":"2026-12-12T08:00:00.000Z","updatedAt":"2026-12-12T08:00:00.000Z","deletedAt":null}
              ]
            }
        """.trimIndent()
    }
}
