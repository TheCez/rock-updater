package org.rockupdater

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** The two systems the watch can run. Each has its own saved update, and its own part of the watch's storage. */
enum class Os(val title: String, val slot: String, /** How its Bluetooth name starts */ val prefix: String, val example: String) {
    PEBBLE("PebbleOS", "update", "Pebble", "rock_pt_crisp_update.zip"),
    ESPRUINO("Espruino", "espruino", "Espruino C16", "rock_espruino_update.zip"),
}

/** A checked update file, unpacked into [dir]. Made by scripts/make_update_bundle.py of the PebbleOS project. */
data class Bundle(
    val os: Os,
    val name: String,
    val build: String,
    val created: String,
    /** null: Espruino, which has no assets */
    val assetsCrc: Long?,
    val firmwareSize: Long,
    val assetsSize: Long,
    val dir: File,
    /** Size of the firmware that also leaves a copy on the watch; null: an older file without it */
    val storeSize: Long? = null,
) {
    val firmware get() = File(dir, "firmware.zip")
    val assets get() = File(dir, "assets.zip")
    val store get() = File(dir, "store.zip")
}

class BadBundle(message: String) : Exception(message)

private const val MAX_PART = 4 shl 20
private val PARTS = setOf("update.json", "firmware.zip", "assets.zip", "store.zip")

/** Unpacks and checks an update file, and keeps it in [files] as the one for its system. Throws [BadBundle] with a message for the user. */
fun importBundle(input: InputStream, files: File): Bundle {
    val fresh = File(files, "new").apply { deleteRecursively(); mkdirs() }
    val names = mutableSetOf<String>()
    try {
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                names += entry.name
                if (entry.name !in PARTS) continue
                File(fresh, entry.name).outputStream().use { out ->
                    val buffer = ByteArray(65536)
                    var total = 0
                    while (true) {
                        val n = zip.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > MAX_PART) throw BadBundle("This file is too large to be a watch update.")
                        out.write(buffer, 0, n)
                    }
                }
            }
        }
        val bundle = when {
            names.isEmpty() -> throw BadBundle("This isn't a zip file, or it's damaged.")
            "manifest.json" in names ->
                throw BadBundle("This zip holds only one part of an update. Choose the file ending in _update.zip.")
            "update.json" !in names -> throw BadBundle("This zip isn't a watch update.")
            "firmware.zip" !in names -> throw BadBundle("The firmware is missing from this update.")
            else -> readBundle(fresh)
        }
        val dir = File(files, bundle.os.slot)
        dir.deleteRecursively()
        if (!fresh.renameTo(dir)) throw BadBundle("The phone couldn't save the update. Check its free space.")
        return bundle.copy(dir = dir)
    } catch (e: BadBundle) {
        throw e
    } catch (e: Exception) {
        throw BadBundle("This update is damaged. Copy it to the phone again.")
    } finally {
        fresh.deleteRecursively()
    }
}

/** The update chosen last time for this system, if it is still intact. */
fun savedBundle(files: File, os: Os): Bundle? =
    try { readBundle(File(files, os.slot)).takeIf { it.os == os } } catch (e: Exception) { null }

private fun readBundle(dir: File): Bundle {
    val info = JSONObject(File(dir, "update.json").readText())
    if (info.getInt("format") != 1) throw BadBundle("This update needs a newer version of this app.")
    if (info.getString("board") != "rock") throw BadBundle("This update is for a different watch.")
    val os = when (info.optString("system", "pebbleos")) {
        "pebbleos" -> Os.PEBBLE
        "espruino" -> Os.ESPRUINO
        else -> throw BadBundle("This update needs a newer version of this app.")
    }
    fun size(part: String): Long {
        val file = File(dir, "$part.zip")
        if (!file.exists()) throw BadBundle(if (part == "store") "The packed firmware is missing from this update." else "The $part are missing from this update.")
        val want = info.getJSONObject(part)
        val sha = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        if (sha != want.getString("sha256")) throw BadBundle("The $part in this update is damaged. Copy the file to the phone again.")
        // Application packages only: nothing may ever replace the watch's bootloader or SoftDevice.
        val kinds = ZipFile(file).use { zip ->
            JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).reader().readText())
                .getJSONObject("manifest").keys().asSequence().toSet()
        }
        if (kinds != setOf("application")) throw BadBundle("This update would change protected parts of the watch, so it was refused.")
        return want.getLong("size")
    }
    return Bundle(
        os, info.getString("name"), info.getString("build"), info.getString("created"),
        if (os == Os.PEBBLE) info.getString("assets_crc").toLong(16) else null,
        size("firmware"), if (os == Os.PEBBLE) size("assets") else 0, dir,
        if (info.has("store")) size("store") else null,
    )
}
