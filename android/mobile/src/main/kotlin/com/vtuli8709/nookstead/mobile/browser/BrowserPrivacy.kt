package com.vtuli8709.nookstead.mobile.browser

/**
 * Privacy rules for the shared-WebView browser profile.
 *
 * Private tabs share the WebView data directory with normal tabs, so privacy
 * relies on two policies:
 *  - cookies are rejected globally while a private tab is the visible tab;
 *  - no other WebView may stay alive in the background while a private tab is
 *    visible (and a private WebView is torn down before shared cookies are
 *    re-enabled), because WebView.onPause() does not stop page JavaScript.
 *
 * These pure helpers keep the rules testable without Android framework code.
 */
object BrowserPrivacy {
    /** Whether WebView may send/accept cookies while the active tab has this privacy state. */
    fun cookiesAllowed(activeTabPrivate: Boolean): Boolean = !activeTabPrivate

    /**
     * Cookie header for a download started from a tab. Private tabs never
     * read or attach the shared cookie jar, even if they are currently active
     * while cookies are rejected globally.
     */
    fun <T : CharSequence> cookieHeaderForDownload(
        privateTab: Boolean,
        readSharedJar: () -> T?
    ): String? {
        if (privateTab) return null
        val cookie = readSharedJar()?.toString().orEmpty()
        return cookie.ifEmpty { null }
    }

    /**
     * Whether an inactive tab's WebView must be destroyed (parked) when
     * [nextTabPrivate] becomes the visible tab:
     *  - moving to a private tab parks every other WebView (normal and lazy
     *    private ones), so nothing can run in the background once cookies are
     *    disabled globally;
     *  - moving to a normal tab parks any private WebView before cookies are
     *    re-enabled, so a private page cannot keep working with the shared jar.
     */
    fun mustParkInactiveWebView(inactiveTabPrivate: Boolean, nextTabPrivate: Boolean): Boolean =
        nextTabPrivate || inactiveTabPrivate
}
