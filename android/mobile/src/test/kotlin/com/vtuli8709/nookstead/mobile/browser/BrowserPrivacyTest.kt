package com.vtuli8709.nookstead.mobile.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserPrivacyTest {

    @Test
    fun privateDownloadsNeverReadOrAttachSharedCookies() {
        var reads = 0
        val privateHeader = BrowserPrivacy.cookieHeaderForDownload(true) {
            reads += 1
            "session=secret"
        }
        assertNull("private download must not carry shared cookies", privateHeader)
        assertEquals("private download must not even read the shared cookie jar", 0, reads)
    }

    @Test
    fun normalDownloadsUseTheSharedCookieJarWhenPresent() {
        assertEquals(
            "session=secret",
            BrowserPrivacy.cookieHeaderForDownload(false) { "session=secret" }
        )
        val empty: String? = null
        assertNull(BrowserPrivacy.cookieHeaderForDownload(false) { "" })
        assertNull(BrowserPrivacy.cookieHeaderForDownload(false) { empty })
    }

    @Test
    fun cookiesAreRejectedOnlyWhileAPrivateTabIsActive() {
        assertFalse(BrowserPrivacy.cookiesAllowed(activeTabPrivate = true))
        assertTrue(BrowserPrivacy.cookiesAllowed(activeTabPrivate = false))
    }

    @Test
    fun backgroundWebViewsAreParkedWheneverPrivacyModesMix() {
        // Moving to a private tab parks every other WebView (normal or private).
        assertTrue(BrowserPrivacy.mustParkInactiveWebView(inactiveTabPrivate = false, nextTabPrivate = true))
        assertTrue(BrowserPrivacy.mustParkInactiveWebView(inactiveTabPrivate = true, nextTabPrivate = true))
        // Moving to a normal tab parks any private WebView before cookies return.
        assertTrue(BrowserPrivacy.mustParkInactiveWebView(inactiveTabPrivate = true, nextTabPrivate = false))
        // Normal -> normal keeps background tabs cached (paused only).
        assertFalse(BrowserPrivacy.mustParkInactiveWebView(inactiveTabPrivate = false, nextTabPrivate = false))
    }
}
