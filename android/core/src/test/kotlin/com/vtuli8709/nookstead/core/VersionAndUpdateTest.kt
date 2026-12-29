package com.vtuli8709.nookstead.core

import com.sun.net.httpserver.HttpServer
import com.vtuli8709.nookstead.core.update.UpdateClient
import com.vtuli8709.nookstead.core.update.Version
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files

class VersionAndUpdateTest {

    private var server: HttpServer? = null

    @After
    fun tearDown() {
        server?.stop(0)
        server = null
    }

    @Test
    fun versionsCompareNumerically() {
        assertTrue(Version.isNewer("1.0.10", "1.0.9"))
        assertTrue(Version.isNewer("1.1", "1.0.3"))
        assertTrue(Version.isNewer("2", "1.9.9"))
        assertTrue(Version.isNewer("1.0.3", "1.0.3-beta"))
        assertFalse(Version.isNewer("1.0.3", "1.0.3"))
        assertFalse(Version.isNewer("1.0.2", "1.0.3"))
        assertFalse(Version.isNewer("1.0.3-beta", "1.0.3"))
        assertEquals(0, Version.compare("v1.0.3", "1.0.3"))
        assertEquals(0, Version.compare("1.0", "1.0.0"))
    }

    @Test
    fun manifestIsFetchedAndParsed() {
        serve { exchange ->
            val body = """{"version":"0.2.0","apk":"nookstead-mobile-0.2.0.apk","notes":"live badges"}"""
                .toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val manifest = UpdateClient().fetchManifest(baseUrl())
        assertEquals("0.2.0", manifest.version)
        assertEquals("nookstead-mobile-0.2.0.apk", manifest.apk)
        assertEquals("live badges", manifest.notes)
        assertTrue(Version.isNewer(manifest.version, "0.1.0"))
    }

    @Test
    fun theApkIsDownloadedToDisk() {
        val apkBytes = ByteArray(2048) { (it % 251).toByte() }
        serve { exchange ->
            if (exchange.requestURI.path.endsWith("android.json")) {
                val body = """{"version":"0.2.0","apk":"app.apk"}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            } else {
                exchange.sendResponseHeaders(200, apkBytes.size.toLong())
                exchange.responseBody.use { it.write(apkBytes) }
            }
        }
        val dir = Files.createTempDirectory("nookstead-update").toFile()
        val client = UpdateClient()
        val manifest = client.fetchManifest(baseUrl())
        val file = client.downloadApk(baseUrl(), manifest, dir)
        assertEquals("app.apk", file.name)
        assertTrue(file.readBytes().contentEquals(apkBytes))
        file.delete()
        dir.delete()
    }

    @Test
    fun anAbsoluteApkUrlIsDownloadedVerbatim() {
        val apkBytes = ByteArray(512) { (it % 127).toByte() }
        serve { exchange ->
            if (exchange.requestURI.path.endsWith("android.json")) {
                val body = """{"version":"0.2.4","apk":"${baseUrl()}/assets/app.apk"}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            } else {
                exchange.sendResponseHeaders(200, apkBytes.size.toLong())
                exchange.responseBody.use { it.write(apkBytes) }
            }
        }
        val dir = Files.createTempDirectory("nookstead-update-abs").toFile()
        val client = UpdateClient()
        val manifest = client.fetchManifest(baseUrl())
        val file = client.downloadApk(baseUrl(), manifest, dir)
        assertEquals("app.apk", file.name)
        assertTrue(file.readBytes().contentEquals(apkBytes))
        file.delete()
        dir.delete()
    }

    @Test
    fun aMissingFeedIsAnError() {
        serve { exchange ->
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        try {
            UpdateClient().fetchManifest(baseUrl())
            fail("expected an error")
        } catch (e: java.io.IOException) {
            assertTrue(e.message.orEmpty().contains("404"))
        }
    }

    private fun serve(handler: (com.sun.net.httpserver.HttpExchange) -> Unit) {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            handler(exchange)
        }
        http.start()
        server = http
    }

    private fun baseUrl(): String = "http://127.0.0.1:${server!!.address.port}"
}
