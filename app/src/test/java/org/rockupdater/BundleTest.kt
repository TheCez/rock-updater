package org.rockupdater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BundleTest {
    private val dir = Files.createTempDirectory("bundle").toFile()

    private fun zip(vararg files: Pair<String, ByteArray>) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { z -> files.forEach { (n, b) -> z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
    }.toByteArray()

    private fun part(kind: String = "application") = zip("manifest.json" to """{"manifest":{"$kind":{}}}""".toByteArray())
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun info(fw: ByteArray, assets: ByteArray, board: String = "rock", format: Int = 1) =
        """{"format":$format,"board":"$board","name":"pt_crisp","build":"b1","created":"now","assets_crc":"aac45eee",
           "firmware":{"sha256":"${sha(fw)}","size":10},"assets":{"sha256":"${sha(assets)}","size":20}}""".toByteArray()

    private fun error(file: ByteArray) = try { importBundle(file.inputStream(), dir); null } catch (e: BadBundle) { e.message }
    private fun says(text: String, file: ByteArray) = error(file).let { assertTrue("$it", it != null && text in it) }

    @Test fun checksEverything() {
        val p = part()
        val good = zip("update.json" to info(p, p), "firmware.zip" to p, "assets.zip" to p)
        assertNull(error(good))
        assertEquals(0xAAC45EEE, savedBundle(dir, Os.PEBBLE)!!.assetsCrc)

        says("damaged", ByteArray(0))
        says("damaged", "not a zip".toByteArray())
        says("only one part", p)
        says("isn't a watch update", zip("a.txt" to p))
        says("assets are missing", zip("update.json" to info(p, p), "firmware.zip" to p))
        says("firmware is missing", zip("update.json" to info(p, p), "assets.zip" to p))
        says("firmware in this update is damaged", zip("update.json" to info(part("x"), p), "firmware.zip" to p, "assets.zip" to p))
        says("different watch", zip("update.json" to info(p, p, board = "c16"), "firmware.zip" to p, "assets.zip" to p))
        says("newer version", zip("update.json" to info(p, p, format = 2), "firmware.zip" to p, "assets.zip" to p))
        val boot = part("softdevice_bootloader")
        says("protected parts", zip("update.json" to info(boot, p), "firmware.zip" to boot, "assets.zip" to p))
        says("damaged", good.copyOf(good.size / 2))
        assertNotNull("a bad file must not replace the good one", savedBundle(dir, Os.PEBBLE))
    }

    @Test fun keepsOneOfEach() {
        val p = part()
        val pebble = zip("update.json" to info(p, p), "firmware.zip" to p, "assets.zip" to p)
        assertNull("an older file", importBundle(pebble.inputStream(), dir).storeSize)
        val stored = String(info(p, p)).dropLast(1) + ""","store":{"sha256":"${sha(p)}","size":5}}"""
        says("is missing", zip("update.json" to stored.toByteArray(), "firmware.zip" to p, "assets.zip" to p))
        assertEquals(5L, importBundle(zip("update.json" to stored.toByteArray(), "firmware.zip" to p, "assets.zip" to p, "store.zip" to p).inputStream(), dir).storeSize)
        val json = """{"format":1,"board":"rock","system":"espruino","name":"espruino","build":"b2","created":"now","firmware":{"sha256":"${sha(p)}","size":10}}"""
        val picked = File(dir, "download.zip").apply { writeBytes(zip("update.json" to json.toByteArray(), "firmware.zip" to p)) }
        importBundle(pebble.inputStream(), dir)
        assertEquals(Os.ESPRUINO, importBundle(picked.inputStream(), dir).os)
        picked.delete() // the app has its own copy
        assertEquals("b1", savedBundle(dir, Os.PEBBLE)!!.build)
        assertEquals("b2", savedBundle(dir, Os.ESPRUINO)!!.build)
        assertTrue(savedBundle(dir, Os.ESPRUINO)!!.firmware.exists())
        says("newer version", zip("update.json" to json.replace("\"espruino\",\"name", "\"other\",\"name").toByteArray(), "firmware.zip" to p))
    }

    /** With -Pupdate=path: a real file from the PebbleOS project */
    @Test fun acceptsRealUpdate() {
        val path = System.getProperty("update")
        assumeTrue(path != null)
        val b = importBundle(File(path!!).inputStream(), dir)
        println("REAL ${b.build} ${b.name} ${b.os} assets ${b.assetsCrc?.toString(16)} firmware ${b.firmwareSize} assets ${b.assetsSize}")
        println("STORE ${b.storeSize}")
        assertTrue(b.storeSize!! in 300_000..b.firmwareSize && b.store.exists())
        assertTrue(b.firmwareSize > 500_000 && (b.os == Os.ESPRUINO || b.assetsSize > 500_000))
    }
}
