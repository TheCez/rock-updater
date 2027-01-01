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
    private fun pebble(n: Int, beta: Boolean) = entry("pebbleos-v4.4$n.0-00$n", "rock_pebbleos_update.zip", beta)
    private fun read(vararg e: String) = readReleases(e.joinToString(",", "[", "]"))

    @Test fun versionsOnlyGoUp() {
        val up = listOf("2v29.655-1234abcd", "2v29.655-001", "2v29.655-002", "2v29.656-001", "2v29.1000-001", "2v30-001", "2v30-002", "2v30.1-001", "3v00-001")
        for (i in up.indices) for (j in up.indices) assertEquals("${up[i]} over ${up[j]}", i > j, newer(up[i], up[j]))
        assertTrue(newer("v4.48.0-001", "v4.48.0-1438-g2a10d2506")); assertTrue(newer("v4.48.0-001", "v4.48.0-rock2")); assertFalse(newer("v4.48.0-001", "v4.48.0-001"))
        assertTrue(newer("v4.49.0-001", "v4.48.0-012")); assertTrue(newer("v4.48.0-001", null))
        assertTrue(newer("2.10", "2.9")); assertTrue(newer("3", "2.9.1")); assertFalse(newer("2.6", "2.6")); assertFalse(newer("2.5", "2.6"))
        assertEquals("4.48.0.001", version("v4.48.0-001")); assertEquals("2v29.655", version("2v29.655-001")); assertEquals("2v29.655.002", version("2v29.655-002")); assertEquals("2v30", version("2v30-001"))
    }

    @Test fun betaUntilItIsReleased() {
        val before = read(pebble(5, false), pebble(7, true), pebble(4, true), entry("pebbleos-v4.99.0-rock9", "rock_pebbleos_update.zip", true)).getValue(Os.PEBBLE)
        assertEquals("v4.45.0-005", before.latest!!.version); assertEquals("v4.47.0-007", before.beta!!.version)
        val after = read(pebble(5, false), pebble(7, false), pebble(4, true), entry("pebbleos-v4.99.0-rock9", "rock_pebbleos_update.zip", true)).getValue(Os.PEBBLE)
        assertEquals("v4.47.0-007", after.latest!!.version); assertNull(after.beta)
    }

    @Test fun leavesOutWhatIsNotOurs() {
        val all = read(
            entry("app-2.7", "RockUpdater.apk", false), entry("app-2.8", "other.apk", false), entry("espruino-2v29-001", "rock_espruino_update.zip", false, sha = ""),
            entry("pebbleos-v1.0.0-005", "rock_pebbleos_update.zip", false, repo = "someone/else"), entry("x-1", "RockUpdater.apk", false),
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
        val good = Release(Os.PEBBLE, "v1-001", false, "http://127.0.0.1:${server.address.port}/f", data.size.toLong(), sha)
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
