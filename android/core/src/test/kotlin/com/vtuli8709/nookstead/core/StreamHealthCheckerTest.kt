package com.vtuli8709.nookstead.core.health

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.vtuli8709.nookstead.core.model.Channel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class StreamHealthCheckerTest {

    private var server: HttpServer? = null

    @After
    fun tearDown() {
        server?.stop(0)
        server = null
    }

    @Test
    fun aReachableStreamIsLive() {
        serve { exchange ->
            assertEquals("bytes=0-0", exchange.requestHeaders.getFirst("Range"))
            assertEquals("https://page.example", exchange.requestHeaders.getFirst("Referer"))
            respond(exchange, 200, "#EXTM3U")
        }

        val health = StreamHealthChecker().check(
            Channel(url = url(), title = "Alpha", referer = "https://page.example")
        )

        assertEquals(StreamHealthChecker.STATE_LIVE, health.state)
        assertEquals(200, health.httpStatus)
        assertTrue(health.checkedAt.isNotEmpty())
    }

    @Test
    fun redirectsCountAsReachable() {
        serve { exchange -> respond(exchange, 302, "") }
        val health = StreamHealthChecker().check(Channel(url = url(), title = "Moved"))
        assertEquals(StreamHealthChecker.STATE_LIVE, health.state)
        assertEquals(302, health.httpStatus)
    }

    @Test
    fun anErrorStatusIsOffline() {
        serve { exchange -> respond(exchange, 404, "gone") }
        val health = StreamHealthChecker().check(Channel(url = url(), title = "Dead"))
        assertEquals(StreamHealthChecker.STATE_DOWN, health.state)
        assertEquals(404, health.httpStatus)
    }

    @Test
    fun aRefusedStreamIsRestrictedNotExpired() {
        serve { exchange -> respond(exchange, 403, "no") }
        val health = StreamHealthChecker().check(Channel(url = url(), title = "Locked"))
        assertEquals(StreamHealthChecker.STATE_RESTRICTED, health.state)
        assertEquals(403, health.httpStatus)
    }

    @Test
    fun anExpiredRefreshableLinkStaysUnknownInsteadOfRestricted() {
        val health = StreamHealthChecker().check(
            Channel(
                url = "http://127.0.0.1:1/stream.m3u8?expires=1000000000",
                title = "Signed",
                pageUrl = "https://page.example/watch"
            )
        )
        assertEquals(StreamHealthChecker.STATE_UNKNOWN, health.state)
        assertEquals(0, health.httpStatus)
        assertTrue(health.reason.contains("expired"))
    }

    @Test
    fun anExpiredLinkWithoutASourcePageStillProbesTheServer() {
        serve { exchange -> respond(exchange, 403, "no") }
        val health = StreamHealthChecker().check(
            Channel(
                url = url() + "?expires=1000000000",
                title = "Signed, no page"
            )
        )
        assertEquals(StreamHealthChecker.STATE_RESTRICTED, health.state)
        assertEquals(403, health.httpStatus)
    }

    @Test
    fun anUnreachableHostIsOfflineWithoutAStatus() {
        val health = StreamHealthChecker(connectTimeoutMs = 800).check(
            Channel(url = "http://127.0.0.1:1/never.m3u8", title = "Nobody")
        )
        assertEquals(StreamHealthChecker.STATE_DOWN, health.state)
        assertEquals(0, health.httpStatus)
    }

    @Test
    fun anEmptyUrlIsOffline() {
        val health = StreamHealthChecker().check(Channel(url = "", title = "Blank"))
        assertEquals(StreamHealthChecker.STATE_DOWN, health.state)
        assertEquals("no URL", health.reason)
    }

    private fun serve(handler: (HttpExchange) -> Unit) {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            handler(exchange)
        }
        http.start()
        server = http
    }

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
        exchange.close()
    }

    private fun url(): String = "http://127.0.0.1:${server!!.address.port}/stream.m3u8"
}
