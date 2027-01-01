package org.rockupdater

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

val BUNDLE = Bundle(Os.PEBBLE, "pt_crisp", "v4.48.0-1432-g7d2c7880e", "2027-01-01 12:00", 0xAAC45EEE, 847_460, 534_696, File("/x"), 621_648)
val ESPRUINO = Bundle(Os.ESPRUINO, "espruino", "2v29.655-1234abcd", "2027-01-01 12:00", null, 600_520, 0, File("/y"), 375_864)

@OptIn(ExperimentalCoroutinesApi::class)
class UpdateTest {
    private class FakeWatch(
        val canRestart: Boolean = true, var updateMode: Boolean = false, var failures: Int = 0,
        val storesAssets: Boolean = true, val after: Started = Started.RUNNING,
        override val running: Os = Os.PEBBLE,
    ) : Link {
        val log = mutableListOf<String>()
        override var knownAssets: Long? = null
        override var knownCopy: String? = null
        override val switcher = File("switch.zip")
        /** What doesn't work on this watch: the program goes back to DfuTarg */
        var refuses = setOf<String>()
        /** Requests that get lost first */
        var lostRequests = 0
        override suspend fun askRestart(again: Boolean): Boolean {
            assertEquals("restart" in log, again)
            log += "restart"
            if (!canRestart || lostRequests-- > 0) return false
            updateMode = true
            return true
        }
        override suspend fun waitForUpdateMode(timeoutMs: Long): Boolean {
            if (!canRestart && timeoutMs == 180_000L) updateMode = true // the user holds POWER
            return updateMode
        }
        override suspend fun send(zip: File, onProgress: (Float, Float) -> Unit) {
            log += zip.name
            onProgress(0.5f, 10_000f)
            if (failures > 0) { failures--; throw UpdateFailed("lost") }
            onProgress(1f, 10_000f)
            updateMode = if (zip.name == "assets.zip") storesAssets else zip.name in refuses
        }
        override suspend fun waitForWatch(timeoutMs: Long) = after
    }

    private val seen = mutableListOf<Progress>()
    private suspend fun run(w: FakeWatch, assets: Boolean, bundle: Bundle = BUNDLE) = runUpdate(w, bundle, assets, null) { seen += it }

    @Test fun sendsAssetsThenFirmware() = runTest {
        val w = FakeWatch()
        assertTrue(run(w, true))
        assertEquals(listOf("restart", "assets.zip", "store.zip"), w.log)
        assertEquals(BUNDLE.assetsCrc, w.knownAssets)
        assertEquals(BUNDLE.build, w.knownCopy)
        assertEquals(Step.entries - Step.SWITCH, seen.map { it.step }.distinct())
        assertTrue("the bar never goes back", seen.zipWithNext().all { (a, b) -> b.overall >= a.overall })
        assertNull(seen.first().secondsLeft)
        assertTrue(seen.last { it.step == Step.FIRMWARE }.secondsLeft!! in 1..110)
    }

    @Test fun skipsAssets() = runTest {
        val w = FakeWatch()
        assertTrue(run(w, false))
        assertEquals(listOf("restart", "store.zip"), w.log)
        assertEquals(listOf(Step.RESTART, Step.FIRMWARE, Step.COPY, Step.VERIFY), seen.last().steps)
    }

    @Test fun startsFromUpdateMode() = runTest {
        val w = FakeWatch(updateMode = true)
        run(w, false)
        assertEquals(listOf("store.zip"), w.log)
    }

    @Test fun asksForPowerButton() = runTest {
        assertTrue(run(FakeWatch(canRestart = false), false))
        assertTrue(seen.any { it.byHand == Os.PEBBLE } && seen.last().byHand == null)
    }

    @Test fun asksAgainBeforeThePowerButton() = runTest {
        val w = FakeWatch().apply { lostRequests = 2 }
        assertTrue(run(w, false))
        assertEquals(listOf("restart", "restart", "restart", "store.zip"), w.log)
        assertTrue(seen.none { it.byHand != null })
    }

    @Test fun switchesToEspruino() = runTest {
        val w = FakeWatch().apply { knownAssets = 7 }
        assertTrue(run(w, true, ESPRUINO)) // it has no assets, even if asked
        assertEquals(listOf("restart", "store.zip"), w.log)
        assertEquals("PebbleOS's assets are still on the watch", 7L, w.knownAssets)
        try { run(FakeWatch(after = Started.BACK_IN_UPDATE_MODE).apply { knownAssets = 7 }, false, ESPRUINO); fail() }
        catch (e: UpdateFailed) { assertEquals("Espruino didn't start properly. Try again.", e.message) }
    }

    @Test fun switchesBackToPebble() = runTest {
        val w = FakeWatch(canRestart = false, running = Os.ESPRUINO)
        assertTrue(run(w, false))
        assertEquals(listOf("restart", "restart", "restart", "store.zip"), w.log)
        assertTrue(seen.any { it.byHand == Os.ESPRUINO })
    }

    @Test fun switchesFromTheCopy() = runTest {
        val w = FakeWatch().apply { knownCopy = ESPRUINO.build }
        assertTrue(run(w, false, ESPRUINO))
        assertEquals(listOf("restart", "switch.zip"), w.log)
        assertEquals(ESPRUINO.build, w.knownCopy)
        assertEquals(listOf(Step.RESTART, Step.SWITCH, Step.COPY, Step.VERIFY), seen.last().steps)
        val old = FakeWatch().apply { knownCopy = "another version" }
        run(old, false, ESPRUINO)
        assertEquals("a new version is sent and replaces the copy", listOf("restart", "store.zip"), old.log)
        assertEquals(ESPRUINO.build, old.knownCopy)
    }

    @Test fun sendsItWhenTheCopyIsGone() = runTest {
        val w = FakeWatch().apply { knownCopy = BUNDLE.build; refuses = setOf("switch.zip") }
        assertTrue(run(w, false))
        assertEquals(listOf("restart", "switch.zip", "store.zip"), w.log)
        assertEquals(BUNDLE.build, w.knownCopy)
        val never = FakeWatch().apply { knownCopy = BUNDLE.build; refuses = setOf("switch.zip", "store.zip") }
        assertTrue(run(never, false))
        assertEquals(listOf("restart", "switch.zip", "store.zip", "firmware.zip"), never.log)
        assertNull(never.knownCopy)
    }

    @Test fun remembersTheCopyOfAWatchNotSeenAgain() = runTest {
        val w = FakeWatch(after = Started.NOT_SEEN)
        assertFalse(run(w, false))
        assertEquals(BUNDLE.build, w.knownCopy)
        w.log.clear()
        run(w, false)
        assertEquals("switch.zip", w.log.last())
        val lost = FakeWatch(failures = 3).apply { knownCopy = "another version" }
        try { run(lost, false); fail() } catch (e: UpdateFailed) { assertNull(lost.knownCopy) }
    }

    @Test fun olderFileGoesThePlainWay() = runTest {
        val w = FakeWatch()
        assertTrue(run(w, false, BUNDLE.copy(storeSize = null)))
        assertEquals(listOf("restart", "firmware.zip"), w.log)
        assertNull(w.knownCopy)
    }

    @Test fun whereToFindPebble() {
        assertEquals(listOf("C1:60:00:00:00:03", "C1:60:00:00:00:01"), pebbleAddresses("C1:60:00:00:00:02"))
        assertEquals(listOf("C1:60:00:00:00:00", "C1:60:00:00:00:FE"), pebbleAddresses("C1:60:00:00:00:FF"))
    }

    @Test fun espruinoAnswers() {
        assertEquals("2v29.655-1234abcd" to 82, espruinoAnswer("\u001b[J>{\"v\":\"2v29.655\",\"b\":\"1234abcd\",\"p\":82}\r\n>"))
        assertNull(espruinoAnswer("{\"v\":\"2v29.655\",\"b\":\"12"))
    }

    @Test fun retriesATransfer() = runTest {
        val w = FakeWatch(failures = 2)
        assertTrue(run(w, false))
        assertEquals(3, w.log.count { it == "store.zip" })
        assertEquals(3, seen.maxOf { it.attempt })
    }

    private suspend fun failsWith(text: String, w: FakeWatch, assets: Boolean) {
        try { run(w, assets); fail("no failure") } catch (e: UpdateFailed) { assertTrue(e.message!!, text in e.message!!) }
    }

    @Test fun givesUpAfterThreeTries() = runTest { failsWith("lost", FakeWatch(failures = 3), false) }

    @Test fun noFirmwareAfterFailedAssets() = runTest {
        val w = FakeWatch(storesAssets = false)
        failsWith("couldn't store the assets", w, true)
        assertFalse("store.zip" in w.log)
        assertNull(w.knownAssets)
    }

    @Test fun badStartSendsAssetsNextTime() = runTest {
        for (bad in listOf(Started.BACK_IN_UPDATE_MODE, Started.WITH_OTHER_ASSETS)) {
            val w = FakeWatch(after = bad).apply { knownAssets = 1 }
            failsWith("didn't start properly", w, false)
            assertNull(w.knownAssets)
        }
        assertFalse(run(FakeWatch(after = Started.NOT_SEEN), false))
    }
}
