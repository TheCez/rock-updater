package org.rockupdater

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** Draws every screen into app/build/screens, and checks when an update can start. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class ScreensTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var started: Pair<Os, Boolean>? = null
    private var asked: Release? = null
    private var chosen: Boolean? = null
    private val info = WatchInfo(Os.PEBBLE, "Pebble 3A7F", "00:11", BUNDLE.build, 82, BUNDLE.assetsCrc)
    private val espruino = WatchInfo(Os.ESPRUINO, "Espruino C16 3a7f", "00:22", ESPRUINO.build, 74, null)
    private val both = mapOf(Os.PEBBLE to BUNDLE, Os.ESPRUINO to ESPRUINO)

    private fun show(name: String, dark: Boolean, watch: WatchState, saved: Map<Os, Bundle> = both, update: UpdateState = UpdateState.Idle, speed: Float? = null, file: FileState = FileState.None, known: Long? = null, copies: Map<Os, String?> = emptyMap(), online: Online = Online(), betas: Boolean = true) {
        rule.mainClock.autoAdvance = false // the waves never stop
        rule.setContent {
            AppTheme(dark, dynamic = false) {
                App(watch, saved, file, update, false, known, copies, speed, {}, {}, {}, {}, { os, assets -> started = os to assets }, {}, {}, online, {}, { asked = it }, betas, { chosen = it })
            }
        }
        rule.mainClock.advanceTimeBy(1500)
        draw(name, rule.activity.window)
    }

    private fun draw(name: String, window: Window) = rule.runOnUiThread {
        val view = window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun button(text: String) = rule.onNodeWithText(text, substring = true)
    private fun press(text: String) = button(text).performScrollTo().assertIsEnabled().performClick()
    private fun running(p: Progress) = UpdateState.Running(p)

    @Test fun start() {
        show("1_start", false, WatchState.Searching, emptyMap())
        rule.onAllNodesWithText("Choose file").assertCountEquals(2)
    }
    @Test fun licences() {
        show("12_about", false, WatchState.Connected(info))
        button("About and licences").performSemanticsAction(SemanticsActions.OnClick) // scrolling needs the stopped clock
        rule.runOnIdle { Snapshot.sendApplyNotifications() }
        rule.mainClock.advanceTimeBy(1000)
        shadowOf(Looper.getMainLooper()).idle()
        draw("13_licences", ShadowDialog.getLatestDialog().window!!)
        for (needed in listOf("Copyright (c) 2015, Nordic Semiconductor", "Apache License", "Unofficial")) button(needed).assertExists()
    }

    @Test fun sameAssets() {
        show("2_pebble", false, WatchState.Connected(info), speed = 9000f)
        press("Reinstall PebbleOS")
        assertEquals(Os.PEBBLE to false, started)
        press("Switch to Espruino")
        assertEquals(Os.ESPRUINO to false, started)
    }
    @Test fun fromEspruino() {
        show("3_espruino_dark", true, WatchState.Connected(espruino), speed = 9000f, known = BUNDLE.assetsCrc)
        press("Reinstall Espruino")
        assertEquals(Os.ESPRUINO to false, started)
        press("Switch to PebbleOS")
        assertEquals(Os.PEBBLE to false, started)
    }
    @Test fun fromEspruinoUnknownAssets() {
        show("3b_espruino", false, WatchState.Connected(espruino))
        press("Switch to PebbleOS")
        assertEquals(Os.PEBBLE to true, started)
    }
    private fun release(os: Os?, version: String, beta: Boolean) = Release(os, version, beta, "", 2_000_000, "")
    @Test fun latestAndBeta() {
        val offers = mapOf(Os.PEBBLE to Offers(release(Os.PEBBLE, "v4.48.0-016", false), release(Os.PEBBLE, "v4.49.0-017", true)), null to Offers(release(null, "2.7", false)))
        show("14_offers", false, WatchState.Connected(info), online = Online(offers, "2.6"))
        press("Download beta 4.49.0.017"); assertEquals("v4.49.0-017", asked!!.version)
        press("Download 4.48.0.016"); assertEquals("v4.48.0-016", asked!!.version)
        press("Download 2.7"); assertEquals(null, asked!!.os)
    }
    @Test fun haveTheBeta() {
        val beta = release(Os.PEBBLE, "v4.49.0-017", true)
        show("15_have_beta", true, WatchState.Connected(info), saved = both + (Os.PEBBLE to BUNDLE.copy(build = beta.version)), online = Online(mapOf(Os.PEBBLE to Offers(release(Os.PEBBLE, "v4.48.0-016", false), beta)), "2.6"))
        button("·  Beta").assertExists(); button("Go back to 4.48.0.016").assertExists()
        rule.onAllNodesWithText("Download", substring = true).assertCountEquals(0)
    }
    @Test fun latestOnly() {
        val beta = release(Os.PEBBLE, "v4.49.0-001", true)
        val offers = mapOf(Os.PEBBLE to Offers(release(Os.PEBBLE, "v4.48.0-002", false), beta), Os.ESPRUINO to Offers(null, release(Os.ESPRUINO, "2v30-001", true)), null to Offers(null, release(null, "9.9", true)))
        show("18_latest_only", false, WatchState.Connected(info), saved = mapOf(Os.PEBBLE to BUNDLE), online = Online(offers, "2.6"), betas = false)
        button("Download 4.48.0.002").assertExists(); button("Only a beta so far").assertExists()
        rule.onAllNodesWithText("Download beta", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("New Rock Updater").assertCountEquals(0)
        rule.onNodeWithText("Beta").performSemanticsAction(SemanticsActions.OnClick); assertEquals(true, chosen)
    }
    @Test fun updateOnlyWhenNewer() {
        show("17_update", false, WatchState.Connected(info.copy(firmware = "v4.48.0-001")), saved = both + (Os.PEBBLE to BUNDLE.copy(build = "v4.48.0-002")))
        button("Update PebbleOS").assertExists()
    }
    @Test fun downloading() = show("16_downloading", false, WatchState.Connected(info), file = FileState.Downloading("PebbleOS 4.48.0.016", .4f))
    @Test fun newAssets() {
        show("4_new_assets", false, WatchState.Connected(info.copy(assetsCrc = 1)))
        press("Reinstall PebbleOS")
        assertEquals(Os.PEBBLE to true, started)
    }
    @Test fun versionNames() {
        assertEquals("4.48.0 (1432)", version(BUNDLE.build))
        assertEquals("2v29.655 (1234abcd)", version(ESPRUINO.build))
        assertEquals("custom", version("custom"))
    }
    @Test fun oldFirmware() {
        show("4_old_firmware", false, WatchState.Connected(info.copy(assetsCrc = null)), known = BUNDLE.assetsCrc)
        press("Reinstall PebbleOS")
        assertEquals(Os.PEBBLE to true, started)
    }
    @Test fun updateMode() {
        show("5_update_mode", false, WatchState.UpdateMode, known = BUNDLE.assetsCrc)
        press("Install Espruino"); press("Install PebbleOS")
        assertEquals(Os.PEBBLE to false, started)
    }
    @Test fun lowBattery() {
        show("5_low_battery", false, WatchState.Connected(info.copy(battery = 12)))
        button("Reinstall PebbleOS").assertIsNotEnabled()
        button("Switch to Espruino").assertIsNotEnabled()
    }
    @Test fun quickSwitch() {
        show("2b_quick", false, WatchState.Connected(info), speed = 9000f, copies = mapOf(Os.PEBBLE to BUNDLE.build, Os.ESPRUINO to ESPRUINO.build))
        rule.onAllNodesWithText("This version is stored on the watch", substring = true).assertCountEquals(2)
        press("Switch to Espruino")
        assertEquals(Os.ESPRUINO to false, started)
    }
    @Test fun installingCopy() = show("8b_from_copy", false, WatchState.Connected(info), update = running(progressAt(ESPRUINO, stepsFor(false, Way.COPY), Step.COPY, null, 9000f)))
    @Test fun badFile() = show("6_bad_file", false, WatchState.Connected(info), file = FileState.Bad("The assets are missing from this update."))
    @Test fun sending() = show("7_sending", false, WatchState.Connected(info), update = running(progressAt(BUNDLE, stepsFor(true, Way.STORE), Step.ASSETS, 0.63f, 9000f)))
    @Test fun sendingEspruino() = show("8_switching_dark", true, WatchState.Connected(info), update = running(progressAt(ESPRUINO, stepsFor(false, Way.STORE), Step.FIRMWARE, 0.4f, 9000f)))
    @Test fun holdPower() = show("9_hold_power", false, WatchState.Connected(info), update = running(Progress(Os.PEBBLE, stepsFor(true, Way.STORE), Step.RESTART, byHand = Os.PEBBLE)))
    @Test fun byHandEspruino() = show("9_espruino_by_hand", false, WatchState.Connected(espruino), update = running(Progress(Os.PEBBLE, stepsFor(false, Way.STORE), Step.RESTART, byHand = Os.ESPRUINO)))
    @Test fun done() = show("10_done", false, WatchState.Connected(info), update = UpdateState.Done(Os.ESPRUINO, true, 171))
    @Test fun failed() = show("11_failed_dark", true, WatchState.Searching, update = UpdateState.Failed("The watch couldn't store the assets. If its screen is red, press POWER, then try again."))
}
