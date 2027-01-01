package org.rockupdater

import android.Manifest
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle as State
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val bluetooth by lazy { Bluetooth(this) }
    private var watch by mutableStateOf<WatchState>(WatchState.Searching)
    /** Copies in the app's own storage: the chosen files can be deleted */
    private var saved by mutableStateOf<Map<Os, Bundle>>(emptyMap())
    private var file by mutableStateOf<FileState>(FileState.None)
    private var resendAssets by mutableStateOf(false)
    private var online by mutableStateOf(Online())
    private var betas by mutableStateOf(false)

    private val askPermissions = registerForActivityResult(RequestMultiplePermissions()) {}
    private val turnOn = registerForActivityResult(StartActivityForResult()) {}
    private val pick = registerForActivityResult(OpenDocument()) { uri -> uri?.let(::import) }

    override fun onCreate(savedInstanceState: State?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) { Os.entries.mapNotNull { savedBundle(filesDir, it) }.associateBy { it.os } }
            saved = found + saved // a file opened meanwhile is newer
        }
        if (savedInstanceState == null) openedFile(intent)
        DailyCheck.plan(this)
        betas = Memory(this).betas
        lookOnline()
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { lookForWatch() } }
        setContent {
            val update by UpdateService.state.collectAsState()
            LaunchedEffect(update is UpdateState.Running) {
                val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                if (update is UpdateState.Running) window.addFlags(flag) else window.clearFlags(flag)
            }
            AppTheme {
                App(
                    watch, saved, file, update, resendAssets,
                    knownAssets = Memory(this).assets,
                    copies = Os.entries.associateWith { Memory(this).copy(it) },
                    lastSpeed = Memory(this).speed,
                    onPermission = { askPermissions.launch(permissions()) },
                    onTurnOn = { turnOn.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) },
                    onPick = { pick.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) },
                    onResendAssets = { resendAssets = it },
                    onStart = { os, sendAssets ->
                        file = FileState.None
                        UpdateService.start(this, saved.getValue(os), (watch as? WatchState.Connected)?.info, sendAssets)
                    },
                    onStop = { UpdateService.stop(this) },
                    onClose = {
                        getSystemService(NotificationManager::class.java).cancel(2)
                        resendAssets = false
                        watch = WatchState.Searching
                        UpdateService.state.value = UpdateState.Idle
                    },
                    online = online, onLook = ::lookOnline, onDownload = ::get,
                    betas = betas, onBetas = { betas = it; Memory(this).betas = it },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openedFile(intent)
    }

    private fun openedFile(intent: Intent) {
        if (intent.action == Intent.ACTION_VIEW) intent.data?.let(::import)
    }

    private fun lookOnline() {
        if (online.looking) return
        online = online.copy(looking = true, failed = false)
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) { try { fetchReleases() } catch (e: Exception) { null } }
            online = Online(found ?: online.offers, appVersion(this@MainActivity), false, found == null)
        }
    }

    private fun get(release: Release) = take {
        val name = "${release.os?.title ?: "Rock Updater"} ${version(release.version)}"
        file = FileState.Downloading(name, 0f)
        val got = download(release, java.io.File(cacheDir, "download")) { file = FileState.Downloading(name, it) }
        try {
            if (release.os == null) installApp(this, got) { file = FileState.Bad(it) }
            else {
                file = FileState.Checking
                val bundle = importBundle(got.inputStream(), filesDir)
                saved = saved + (bundle.os to bundle)
            }
        } finally { got.delete() }
    }

    private fun import(uri: Uri) = take {
        file = FileState.Checking
        val bundle = importBundle(contentResolver.openInputStream(uri) ?: throw BadBundle("The phone couldn't open this file."), filesDir)
        saved = saved + (bundle.os to bundle)
    }

    /** One file at a time, and none while the watch is being sent one */
    private fun take(work: () -> Unit) {
        if (UpdateService.state.value is UpdateState.Running || file.busy) return
        file = FileState.Checking
        lifecycleScope.launch {
            file = withContext(Dispatchers.IO) {
                try {
                    work()
                    FileState.None
                } catch (e: BadBundle) {
                    FileState.Bad(e.message!!)
                } catch (e: Exception) {
                    FileState.Bad("The phone couldn't open this file.")
                }
            }
        }
    }

    private fun permissions() = buildList {
        add(Manifest.permission.BLUETOOTH_SCAN)
        add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

    /** Runs while the app is on screen. Reads the watch when it appears, and then once a minute. */
    private suspend fun lookForWatch() {
        var lastRead = 0L
        while (true) {
            val running = UpdateService.state.value is UpdateState.Running
            val allowed = permissions().filter { it != Manifest.permission.POST_NOTIFICATIONS }
                .all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
            when {
                running -> {}
                !allowed -> watch = WatchState.NoPermission
                !bluetooth.isOn -> watch = WatchState.BluetoothOff
                else -> {
                    val devices = bluetooth.connected()
                    val shown = (watch as? WatchState.Connected)?.info
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (devices.isEmpty()) {
                        val found = bluetooth.find(9000, pebble = Memory(this).dfuAddress?.let(::pebbleAddresses).orEmpty())
                        val started = found?.device?.takeIf { found.os != null }
                        val next = when {
                            found == null -> WatchState.Searching
                            started == null -> WatchState.UpdateMode
                            started.address == shown?.address && now - lastRead < 60_000 -> watch
                            UpdateService.state.value is UpdateState.Running -> watch
                            else -> {
                                lastRead = now
                                bluetooth.read(started)?.let { WatchState.Connected(it) } ?: WatchState.Searching
                            }
                        }
                        if (UpdateService.state.value !is UpdateState.Running) watch = next
                        if (found != null) delay(8000) // found at once: keep within Android's 5 scans in 30 s
                    } else if (devices.none { it.address == shown?.address } || now - lastRead > 60_000) {
                        // With more than one Pebble connected, the one this app can update
                        val read = devices.mapNotNull { bluetooth.read(it) }
                        (read.firstOrNull { it.os == Os.ESPRUINO || it.assetsCrc != null } ?: read.firstOrNull())?.let {
                            watch = WatchState.Connected(it)
                            lastRead = now
                        }
                    }
                }
            }
            delay(1500)
        }
    }
}
