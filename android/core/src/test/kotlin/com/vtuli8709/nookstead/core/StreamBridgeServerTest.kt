package com.vtuli8709.nookstead.core.bridge

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

class StreamBridgeServerTest {

    private lateinit var server: StreamBridgeServer
    private val added = CopyOnWriteArrayList<JSONObject>()
    private var focusCount = 0

    @Before
    fun setUp() {
        server = StreamBridgeServer(
            port = 0,
            appName = "Nookstead Player",
            appVersion = "0.1.0",
            handler = object : StreamBridgeServer.Handler {
                override fun savedCount(): Int = 3
                override fun library(): List<JSONObject> = listOf(
                    JSONObject().put("url", "https://cdn.example.com/a.m3u8").put("title", "Alpha")
                )
                override fun focus() { focusCount += 1 }
                override fun addStream(stream: JSONObject): Boolean {
                    added.add(stream)
                    return true
                }
                override fun addStreams(streams: List<JSONObject>): Int {
                    added.addAll(streams)
                    return streams.size
                }
            }
        )
        assertTrue(server.start())
    }

    @After
    fun tearDown() {
        server.stop()
    }

    @Test
    fun pingIsPlainOk() {
        val response = request("GET", "/ping")
        assertEquals(200, response.status)
        assertEquals("ok", response.body)
    }

    @Test
    fun preflightAllowsTheExtensionOrigin() {
        val response = request("OPTIONS", "/stream", origin = EXT_ORIGIN)
        assertEquals(204, response.status)
        assertEquals(EXT_ORIGIN, response.headers["access-control-allow-origin"])
        assertTrue(response.headers["access-control-allow-headers"].orEmpty().contains("Content-Type"))
    }

    @Test
    fun statusAndLibraryAnswerTheExtension() {
        val status = request("GET", "/status", origin = EXT_ORIGIN)
        assertEquals(200, status.status)
        val statusJson = JSONObject(status.body)
        assertEquals("Nookstead Player", statusJson.getString("name"))
        assertEquals(3, statusJson.getInt("saved"))

        val library = request("GET", "/library", origin = EXT_ORIGIN)
        assertEquals(200, library.status)
        val streams = JSONObject(library.body).getJSONArray("streams")
        assertEquals(1, streams.length())
        assertEquals("Alpha", streams.getJSONObject(0).getString("title"))
    }

    @Test
    fun aPostedStreamReachesTheHandler() {
        val response = request(
            "POST", "/stream", origin = EXT_ORIGIN,
            body = """{"url":"https://cdn.example.com/live.m3u8","title":"Live"}"""
        )
        assertEquals(200, response.status)
        assertTrue(JSONObject(response.body).getBoolean("ok"))
        assertEquals(1, added.size)
        assertEquals("https://cdn.example.com/live.m3u8", added[0].getString("url"))
    }

    @Test
    fun aBatchIsCappedByTheHandler() {
        val response = request(
            "POST", "/streams", origin = EXT_ORIGIN,
            body = """{"streams":[{"url":"https://cdn.example.com/1.m3u8"},{"url":"https://cdn.example.com/2.m3u8"}]}"""
        )
        assertEquals(200, response.status)
        assertEquals(2, JSONObject(response.body).getInt("added"))
        assertEquals(2, added.size)
    }

    @Test
    fun aWebPageCannotPostStreams() {
        val response = request(
            "POST", "/stream", origin = "https://evil.example",
            body = """{"url":"https://cdn.example.com/live.m3u8"}"""
        )
        assertEquals(403, response.status)
        assertTrue(added.isEmpty())
        // The response carries no usable CORS header for that origin.
        assertEquals("null", response.headers["access-control-allow-origin"])
    }

    @Test
    fun aWebPageCannotReadTheLibrary() {
        val response = request("GET", "/library", origin = "https://evil.example")
        assertEquals(403, response.status)
    }

    @Test
    fun focusIsForwarded() {
        val response = request("POST", "/focus", origin = EXT_ORIGIN)
        assertEquals(200, response.status)
        assertEquals(1, focusCount)
    }

    @Test
    fun malformedJsonIsRejected() {
        val response = request("POST", "/stream", origin = EXT_ORIGIN, body = "not json")
        assertEquals(400, response.status)
        assertTrue(added.isEmpty())
    }

    @Test
    fun stopClosesThePort() {
        server.stop()
        assertFalse(server.isRunning)
    }

    private data class Response(val status: Int, val headers: Map<String, String>, val body: String)

    private fun request(method: String, path: String, origin: String? = null, body: String = ""): Response {
        Socket("127.0.0.1", server.boundPort).use { socket ->
            val bytes = body.toByteArray(Charsets.UTF_8)
            val head = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: 127.0.0.1\r\n")
                if (origin != null) append("Origin: $origin\r\n")
                if (bytes.isNotEmpty()) {
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ${bytes.size}\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            val out = socket.getOutputStream()
            out.write(head.toByteArray(Charsets.UTF_8))
            if (bytes.isNotEmpty()) out.write(bytes)
            out.flush()

            val text = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            val split = text.split("\r\n\r\n", limit = 2)
            val headerLines = split[0].split("\r\n")
            val status = headerLines.first().split(" ").getOrNull(1)?.toIntOrNull() ?: 0
            val headers = HashMap<String, String>()
            for (line in headerLines.drop(1)) {
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            return Response(status, headers, split.getOrElse(1) { "" })
        }
    }

    private companion object {
        const val EXT_ORIGIN = "moz-extension://6c1d2f3a-1234-5678-9abc-def012345678"
    }
}
