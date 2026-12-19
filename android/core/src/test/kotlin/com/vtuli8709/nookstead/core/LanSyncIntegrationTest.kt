package com.vtuli8709.nookstead.core.sync

import com.vtuli8709.nookstead.core.merge.MergeEngine
import com.vtuli8709.nookstead.core.model.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt-in end-to-end check against a real `lan-sync.js` instance. Run with:
 *
 *   node tools/lan-test-server.js <desktop-src-dir>
 *   gradlew :core:test -Pnookstead.testBase=http://127.0.0.1:PORT -Pnookstead.testCode=CODE
 *
 * Without the properties the test is reported as skipped.
 */
class LanSyncIntegrationTest {

    @Test
    fun pairPushPullAndAuthAgainstTheRealDesktopServer() {
        val base = System.getProperty("nookstead.testBase")
        val code = System.getProperty("nookstead.testCode")
        assumeTrue(
            "set -Pnookstead.testBase and -Pnookstead.testCode to run",
            !base.isNullOrBlank() && !code.isNullOrBlank()
        )

        val client = SyncClient(appVersion = "junit")
        val info = client.info(base!!)
        assertEquals("Nookstead Player", info.app)
        assertEquals(1, info.schemaVersion)
        assertTrue(info.pairing)
        assertTrue(info.port > 0)

        // One wrong attempt must be rejected and report the attempts left.
        val wrong = if (code == "000000") "111111" else "000000"
        try {
            client.pair(base, wrong, "JVM-TEST", "junit")
            fail("the desktop accepted a wrong pairing code")
        } catch (e: SyncException) {
            assertEquals(401, e.status)
            assertNotNull(e.attemptsLeft)
        }

        val paired = client.pair(base, code!!, "JVM-TEST", "junit")
        assertEquals(64, paired.token.length)
        assertTrue(paired.deviceId.startsWith("dev-"))
        // The desktop reports its machine name, the same one /pair/info shows.
        assertEquals(info.name, paired.desktopName)
        assertEquals(2, MergeEngine.alive(paired.library.channels).size)

        val local = MergeEngine.upsert(
            paired.library,
            Channel(
                url = "https://local.example/added.m3u8",
                title = "Added by JVM",
                type = "HLS",
                category = "News"
            )
        )
        val pushed = client.push(base, paired.token, local)
        assertEquals(1, pushed.stats.added)
        assertEquals(3, pushed.stats.total)

        val pulled = client.pull(base, paired.token)
        val alive = MergeEngine.alive(pulled.library.channels)
        assertEquals(3, alive.size)
        assertTrue(alive.any { it.url == "https://local.example/added.m3u8" })
        assertTrue(alive.any { it.title == "Added by JVM" })

        try {
            client.pull(base, "0".repeat(64))
            fail("the desktop accepted an unknown bearer token")
        } catch (e: SyncException) {
            assertEquals(401, e.status)
        }
    }
}
