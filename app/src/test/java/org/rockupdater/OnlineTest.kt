package org.rockupdater

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OnlineTest {
    private fun entry(tag: String, file: String, beta: Boolean, sha: String = "sha256:" + "a".repeat(64), repo: String = "TheCez/rock-releases") =
        """{"tag_name":"$tag","draft":false,"prerelease":$beta,"assets":[{"name":"$file","size":5,"digest":"$sha","browser_download_url":"https://github.com/$repo/releases/download/$tag/$file"}]}"""
    private fun pebble(n: Int, beta: Boolean) = entry("pebbleos-v4.4$n.0-rock$n", "rock_pebbleos_update.zip", beta)
    private fun read(vararg e: String) = readReleases(e.joinToString(",", "[", "]"))

    @Test fun versionsOnlyGoUp() {
        assertTrue(newer("v4.48.0-rock16", "v4.48.0-rock9"))
        assertTrue("builds from before the numbers", newer("v4.48.0-rock3", "v4.48.0-1438-g2a10d2506"))
        assertTrue(newer("2v29.655-rock2", "2v29.655-1234abcd"))
        assertTrue(newer("2.10", "2.9")); assertTrue(newer("3", "2.9.1")); assertFalse(newer("2.6", "2.6")); assertFalse(newer("2.5", "2.6"))
        assertEquals("4.48.0 build 16", version("v4.48.0-rock16")); assertEquals("2v29.655 build 7", version("2v29.655-rock7"))
    }

    @Test fun betaUntilItIsReleased() {
        val before = read(pebble(9, false), pebble(10, true), pebble(8, true)).getValue(Os.PEBBLE)
        assertEquals("v4.49.0-rock9", before.latest!!.version); assertEquals("v4.410.0-rock10", before.beta!!.version)
        val after = read(pebble(9, false), pebble(10, false), pebble(8, true)).getValue(Os.PEBBLE)
        assertEquals("v4.410.0-rock10", after.latest!!.version); assertNull(after.beta)
    }

    @Test fun leavesOutWhatIsNotOurs() {
        val all = read(
            entry("app-2.7", "RockUpdater.apk", false), entry("app-2.8", "other.apk", false), entry("espruino-2v29-rock1", "rock_espruino_update.zip", false, sha = ""),
            entry("pebbleos-v1.0.0-rock5", "rock_pebbleos_update.zip", false, repo = "someone/else"), entry("x-1", "RockUpdater.apk", false),
        )
        assertEquals("2.7", all.getValue(null).latest!!.version); assertNull(all.getValue(null).beta)
        assertNull(all.getValue(Os.ESPRUINO).latest); assertNull(all.getValue(Os.PEBBLE).latest)
    }

    @Test fun downloadIsChecked() {
        val data = ByteArray(200_000) { it.toByte() }
        val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { it.sendResponseHeaders(200, data.size.toLong()); it.responseBody.use { o -> o.write(data) } }; start()
        }
        val good = Release(Os.PEBBLE, "v1-rock1", false, "http://127.0.0.1:${server.address.port}/f", data.size.toLong(), sha)
        val to = File.createTempFile("download", null)
        fun error(r: Release) = try { download(r, to) {}; null } catch (e: BadBundle) { e.message }
        try {
            var last = 0f
            assertTrue(download(good, to) { last = it }.readBytes().contentEquals(data)); assertEquals(1f, last)
            assertTrue("damaged" in error(good.copy(sha256 = "0".repeat(64)))!!); assertFalse(to.exists())
            assertTrue("damaged" in error(good.copy(size = 1000))!!)
            assertTrue("damaged" in error(good.copy(size = data.size + 1L))!!)
        } finally { server.stop(0) }
        assertTrue("connection" in error(good)!!)
    }
}
