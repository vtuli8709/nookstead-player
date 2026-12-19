package com.vtuli8709.nookstead.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SyncTargetTest {
    @Test
    fun bareIpv4GetsTheDefaultPortAndScheme() {
        assertEquals("http://192.168.1.20:47616", SyncTarget.normalize("192.168.1.20"))
        assertEquals("http://10.0.0.5:47616", SyncTarget.normalize(" 10.0.0.5 "))
    }

    @Test
    fun explicitPortAndSchemeAreKept() {
        assertEquals("http://192.168.1.20:5000", SyncTarget.normalize("192.168.1.20:5000"))
        assertEquals("http://192.168.1.20:47616", SyncTarget.normalize("HTTP://192.168.1.20:47616"))
        assertEquals("http://192.168.1.20:47616", SyncTarget.normalize("http://192.168.1.20:47616/"))
    }

    @Test
    fun localhostAndIpv6AreAccepted() {
        assertEquals("http://localhost:47616", SyncTarget.normalize("localhost"))
        assertEquals("http://[fe80::1]:47616", SyncTarget.normalize("[fe80::1]:47616"))
        assertEquals("http://[::1]:47616", SyncTarget.normalize("http://[::1]:47616"))
    }

    @Test
    fun rejectsAnythingTheDesktopWouldRefuseOrThatCannotWork() {
        val bad = listOf(
            "",
            "   ",
            "https://192.168.1.20",
            "desktop.local",
            "192.168.1",
            "192.168.1.256",
            "192.168.1.20:0",
            "192.168.1.20:70000",
            "http://user:pass@192.168.1.20",
            "http://192.168.1.20/some/path",
            "192.168.1.20?x=1",
            "192.168.1.20#frag",
            "rtsp://192.168.1.20"
        )
        for (value in bad) {
            assertNull("expected rejection: $value", SyncTarget.normalize(value))
        }
    }

    @Test
    fun displayStripsOnlyTheSchemeAndTrailingSlash() {
        assertEquals("192.168.1.20:47616", SyncTarget.display("http://192.168.1.20:47616"))
        assertEquals("192.168.1.20:47616", SyncTarget.display("http://192.168.1.20:47616/"))
        assertEquals("", SyncTarget.display(null))
    }
}
