package com.vtuli8709.nookstead.core.sync

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.merge.MergeEngine
import com.vtuli8709.nookstead.core.model.Channel
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

/**
 * Exercises the client against an in-process HTTP server that speaks the
 * desktop protocol. This keeps `:core:test` hermetic; the real server is
 * covered by [LanSyncIntegrationTest].
 */
class SyncClientTest {

    private var server: HttpServer? = null
    private val handlerFailure = AtomicReference<Throwable?>(null)

    @After
    fun tearDown() {
        server?.stop(0)
        server = null
    }

    @Test
    fun infoParsesTheDesktopAdvertisement() {
        serve { exchange, _ ->
            assertEquals("GET", exchange.requestMethod)
            assertEquals("/pair/info", exchange.requestURI.path)
            respond(
                exchange, 200,
                """
                {"app":"Nookstead Player","version":"1.0.0","schemaVersion":1,
                 "name":"DESKTOP-7","port":47616,"pairing":true,"expiresAt":1765555200000}
                """.trimIndent()
            )
        }

        val info = SyncClient().info(baseUrl())
        assertNoHandlerFailure()

        assertEquals("Nookstead Player", info.app)
        assertEquals("1.0.0", info.version)
        assertEquals(1, info.schemaVersion)
        assertEquals("DESKTOP-7", info.name)
        assertEquals(47616, info.port)
        assertTrue(info.pairing)
        assertEquals(1_765_555_200_000L, info.expiresAt)
    }

    @Test
    fun pairSendsTheCodeAndReturnsTokenAndLibrary() {
        serve { exchange, body ->
            assertEquals("POST", exchange.requestMethod)
            assertEquals("/pair", exchange.requestURI.path)
            assertEquals("application/json; charset=utf-8", exchange.requestHeaders.getFirst("Content-Type"))
            val request = JSONObject(body)
            assertEquals("482913", request.getString("code"))
            assertEquals("AFTMM", request.getString("deviceName"))
            assertEquals("android-tv", request.getString("platform"))
            respond(
                exchange, 200,
                """{"ok":true,"token":"${"a".repeat(64)}","deviceId":"dev-1",""" +
                    """"schemaVersion":1,"library":$libraryJson}"""
            )
        }

        val result = SyncClient().pair(baseUrl(), "482913", "AFTMM")
        assertNoHandlerFailure()

        assertEquals(64, result.token.length)
        assertEquals("dev-1", result.deviceId)
        assertEquals("DESKTOP-7", result.desktopName)
        assertEquals(1, result.schemaVersion)
        assertEquals(2, MergeEngine.alive(result.library.channels).size)
        assertEquals("Alpha", result.library.channels[0].title)
    }

    @Test
    fun pullSendsTheBearerTokenAndReadsTheDevice() {
        val token = "b".repeat(64)
        serve { exchange, _ ->
            assertEquals("GET", exchange.requestMethod)
            assertEquals("/library", exchange.requestURI.path)
            assertEquals("Bearer $token", exchange.requestHeaders.getFirst("Authorization"))
            respond(
                exchange, 200,
                """{"ok":true,"device":{"id":"dev-1","name":"AFTMM"},"library":$libraryJson}"""
            )
        }

        val result = SyncClient().pull(baseUrl(), token)
        assertNoHandlerFailure()

        assertEquals("dev-1", result.deviceId)
        assertEquals("AFTMM", result.deviceName)
        assertEquals(2, MergeEngine.alive(result.library.channels).size)
    }

    @Test
    fun pushSendsTombstonesAndParsesStats() {
        val token = "c".repeat(64)
        var captured = ""
        serve { exchange, body ->
            assertEquals("POST", exchange.requestMethod)
            assertEquals("/library", exchange.requestURI.path)
            assertEquals("Bearer $token", exchange.requestHeaders.getFirst("Authorization"))
            captured = body
            respond(
                exchange, 200,
                """{"ok":true,"stats":{"added":1,"updated":0,"total":3},"library":$libraryJson}"""
            )
        }

        val local = MergeEngine.migrate(
            listOf(
                Channel(id = "ch-alive", url = "https://cdn.example.com/alive.m3u8", title = "Alive"),
                Channel(
                    id = "ch-gone",
                    url = "https://cdn.example.com/gone.m3u8",
                    title = "Gone",
                    deletedAt = "2026-12-12T10:00:00.000Z",
                    updatedAt = "2026-12-12T10:00:00.000Z"
                )
            )
        )
        val result = SyncClient().push(baseUrl(), token, local)
        assertNoHandlerFailure()

        assertEquals(1, result.stats.added)
        assertEquals(3, result.stats.total)
        assertEquals(2, MergeEngine.alive(result.library.channels).size)

        val root = JSONObject(captured)
        val payload = root.getJSONObject("library")
        assertEquals(Schema.VERSION, payload.getInt("schemaVersion"))
        val channels = payload.getJSONArray("channels")
        assertEquals(2, channels.length())
        assertEquals("ch-alive", channels.getJSONObject(0).getString("id"))
        assertFalse(channels.getJSONObject(1).isNull("deletedAt"))
    }

    @Test
    fun invalidCodeSurfacesTheRemainingAttempts() {
        serve { exchange, _ ->
            respond(
                exchange, 401,
                """{"error":"invalid code","attemptsLeft":4,"pairing":true}"""
            )
        }

        try {
            SyncClient().pair(baseUrl(), "000000", "AFTMM")
            fail("expected SyncException")
        } catch (e: SyncException) {
            assertNoHandlerFailure()
            assertEquals(401, e.status)
            assertEquals("invalid code", e.message)
            assertEquals(4, e.attemptsLeft)
            assertEquals(true, e.pairingOpen)
        }
    }

    @Test
    fun revokedTokenSurfacesAsUnauthorized() {
        serve { exchange, _ ->
            respond(exchange, 401, """{"error":"unauthorized"}""")
        }

        try {
            SyncClient().pull(baseUrl(), "d".repeat(64))
            fail("expected SyncException")
        } catch (e: SyncException) {
            assertNoHandlerFailure()
            assertEquals(401, e.status)
            assertEquals("unauthorized", e.message)
        }
    }

    @Test
    fun malformedSuccessBodyBecomesAnIoException() {
        serve { exchange, _ ->
            respond(exchange, 200, "this is not json")
        }

        try {
            SyncClient().info(baseUrl())
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("malformed"))
        }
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
                respond(exchange, 500, """{"error":"test handler failed"}""")
            }
        }
        http.start()
        server = http
    }

    private fun respond(exchange: HttpExchange, status: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun baseUrl(): String = "http://127.0.0.1:${server!!.address.port}"

    private fun assertNoHandlerFailure() {
        handlerFailure.get()?.let { throw AssertionError("test server handler failed", it) }
    }

    private companion object {
        val libraryJson = """
            {
              "schemaVersion": 1,
              "exportedAt": "2026-12-12T10:00:00.000Z",
              "device": {"name": "DESKTOP-7", "app": "Nookstead Player", "version": "1.0.0"},
              "categories": ["News", "Sport"],
              "channels": [
                {"id":"ch-a","url":"https://cdn.example.com/a.m3u8","type":"HLS","title":"Alpha",
                 "channelName":"Alpha","pageTitle":"","pageUrl":"","origin":"","referer":"","source":"",
                 "category":"News","savedAt":"2026-12-12T09:00:00.000Z","updatedAt":"2026-12-12T09:00:00.000Z","deletedAt":null},
                {"id":"ch-b","url":"https://cdn.example.com/b.m3u8","type":"HLS","title":"Beta",
                 "channelName":"Beta","pageTitle":"","pageUrl":"","origin":"","referer":"","source":"",
                 "category":"Sport","savedAt":"2026-12-12T08:00:00.000Z","updatedAt":"2026-12-12T08:00:00.000Z","deletedAt":null}
              ]
            }
        """.trimIndent()
    }
}
