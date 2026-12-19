package com.vtuli8709.nookstead.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JoinQrTest {

    @Test
    fun encodeAndDecodeRoundTrip() {
        val original = JoinPayload(
            baseUrl = "http://192.168.1.20:47616",
            token = "a".repeat(64),
            deviceId = "dev-42",
            desktopName = "DESKTOP-7"
        )
        val decoded = JoinQr.decode(JoinQr.encode(original))
        assertEquals(original, decoded)
    }

    @Test
    fun decodedPayloadBecomesAPairedDesktop() {
        val decoded = JoinQr.decode(
            JoinQr.encode(
                JoinPayload("http://10.0.0.5:47616", "b".repeat(64), "dev-9", "MY-PC")
            )
        )
        val paired = decoded!!.toPairedDesktop("2026-12-13T00:00:00.000Z")
        assertEquals("http://10.0.0.5:47616", paired.baseUrl)
        assertEquals("b".repeat(64), paired.token)
        assertEquals("dev-9", paired.deviceId)
        assertEquals("MY-PC", paired.desktopName)
        assertEquals("2026-12-13T00:00:00.000Z", paired.pairedAt)
    }

    @Test
    fun normalizesAnAddressWithoutScheme() {
        val decoded = JoinQr.decode("nookstead://join?url=192.168.1.20%3A47616&token=t1")
        assertEquals("http://192.168.1.20:47616", decoded!!.baseUrl)
        assertEquals("", decoded.desktopName)
    }

    @Test
    fun rejectsMissingOrUnusableValues() {
        assertNull(JoinQr.decode(""))
        assertNull(JoinQr.decode("nookstead://pair?host=1.2.3.4&code=123456"))
        assertNull(JoinQr.decode("nookstead://join"))
        assertNull(JoinQr.decode("nookstead://join?token=t1"))
        assertNull(JoinQr.decode("nookstead://join?url=192.168.1.20"))
        assertNull(JoinQr.decode("nookstead://join?url=https%3A%2F%2Fexample.com&token=t1"))
    }
}
