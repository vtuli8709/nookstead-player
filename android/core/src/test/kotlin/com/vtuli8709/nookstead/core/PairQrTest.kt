package com.vtuli8709.nookstead.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairQrTest {

    @Test
    fun encodeAndDecodeRoundTrip() {
        val text = PairQr.encode("192.168.1.20", 47616, "482913")
        val payload = PairQr.decode(text)
        assertEquals(PairQrPayload("192.168.1.20", 47616, "482913"), payload)
        assertEquals("192.168.1.20:47616", payload!!.hostInput)
    }

    @Test
    fun decodesWithAnyParameterOrderAndExtraParameters() {
        val payload = PairQr.decode(
            "nookstead://pair?code=482913&foo=bar&port=50000&host=10.0.0.5"
        )
        assertEquals(PairQrPayload("10.0.0.5", 50000, "482913"), payload)
        assertEquals("10.0.0.5:50000", payload!!.hostInput)
    }

    @Test
    fun schemeIsCaseInsensitiveAndWhitespaceIsIgnored() {
        assertEquals(
            PairQrPayload("192.168.1.20", 47616, "482913"),
            PairQr.decode("  NOOKSTEAD://PAIR?host=192.168.1.20&port=47616&code=482913 ")
        )
    }

    @Test
    fun ipv6HostsSurviveEncoding() {
        val text = PairQr.encode("fe80::1", 47616, "482913")
        val payload = PairQr.decode(text)
        assertEquals(PairQrPayload("fe80::1", 47616, "482913"), payload)
        // SyncTarget needs the brackets when a port follows.
        assertEquals("[fe80::1]:47616", payload!!.hostInput)
    }

    @Test
    fun missingPortFallsBackToTheBareHost() {
        val payload = PairQr.decode("nookstead://pair?host=desktop.local&code=482913")
        assertEquals(PairQrPayload("desktop.local", 0, "482913"), payload)
        assertEquals("desktop.local", payload!!.hostInput)
    }

    @Test
    fun rejectsAnythingThatIsNotAPairingCode() {
        assertNull(PairQr.decode(""))
        assertNull(PairQr.decode("hello"))
        assertNull(PairQr.decode("https://example.com/?host=1.2.3.4&code=482913"))
        assertNull(PairQr.decode("nookstead://pair?host=1.2.3.4"))
        assertNull(PairQr.decode("nookstead://pair?code=482913"))
        assertNull(PairQr.decode("nookstead://pair?host=1.2.3.4&code=12345"))
        assertNull(PairQr.decode("nookstead://pair?host=1.2.3.4&code=abcdef"))
        assertNull(PairQr.decode("nookstead://pair"))
    }
}
