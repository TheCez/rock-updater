package org.rockupdater

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import no.nordicsemi.android.dfu.DfuBaseService
import no.nordicsemi.android.dfu.DfuProgressListenerAdapter
import no.nordicsemi.android.dfu.DfuServiceInitiator
import no.nordicsemi.android.dfu.DfuServiceListenerHelper
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed interface UpdateState {
    data object Idle : UpdateState
    data class Running(val progress: Progress) : UpdateState
    data class Done(val os: Os, val checked: Boolean, val seconds: Int) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/** What the phone remembers between runs. */
class Memory(context: Context) {
    private val prefs = context.getSharedPreferences("watch", Context.MODE_PRIVATE)
    var assets: Long?
        get() = prefs.getLong("assets", -1).takeIf { it >= 0 }
        set(value) = prefs.edit().putLong("assets", value ?: -1).apply()
    /** The watch's address in DfuTarg */
    var dfuAddress: String?
        get() = prefs.getString("dfu_address", null)
        set(value) = prefs.edit().putString("dfu_address", value).apply()
    /** Offer betas too, not only what was tried on a watch */
    var betas: Boolean
        get() = prefs.getBoolean("betas", false)
        set(value) = prefs.edit().putBoolean("betas", value).apply()
    /** The version of [os] that the watch keeps a copy of */
    fun copy(os: Os) = prefs.getString("copy_${os.slot}", null)
    fun setCopy(os: Os, build: String?) = prefs.edit().putString("copy_${os.slot}", build).apply()
    var speed: Float?
        get() = prefs.getFloat("speed", 0f).takeIf { it > 0 }
        set(value) = prefs.edit().putFloat("speed", value ?: 0f).apply()
}

/** Keeps the update going while the screen is off or another app is open. */
class UpdateService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, notification("Updating the watch", null), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (job?.isActive == true) return START_NOT_STICKY
        val bundle = savedBundle(filesDir, Os.valueOf(intent?.getStringExtra("os") ?: Os.PEBBLE.name))
        if (bundle == null) {
            state.value = UpdateState.Failed("Choose the update file again.")
            stopSelf()
            return START_NOT_STICKY
        }
        job = scope.launch {
            val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rockupdater:update")
            lock.acquire(45 * 60_000L)
            val start = SystemClock.elapsedRealtime()
            val memory = Memory(this@UpdateService)
            var speed = memory.speed
            try {
                val checked = runUpdate(
                    PhoneLink(this@UpdateService, bundle, intent?.getStringExtra("watch"), Os.valueOf(intent?.getStringExtra("running") ?: bundle.os.name)),
                    bundle, intent?.getBooleanExtra("assets", true) ?: true, speed,
                ) {
                    speed = it.speed ?: speed
                    state.value = UpdateState.Running(it)
                    show(notification(it.step.title, it.overall))
                }
                state.value = UpdateState.Done(bundle.os, checked, ((SystemClock.elapsedRealtime() - start) / 1000).toInt())
                show(notification("Update finished", null), 2)
            } catch (e: CancellationException) {
                state.value = UpdateState.Failed("Stopped. The watch may still be in update mode: start the update again to finish it.")
                throw e
            } catch (e: Exception) {
                state.value = UpdateState.Failed((e as? UpdateFailed)?.message ?: "Something went wrong: $e")
                show(notification("The update didn't finish", null), 2)
            } finally {
                memory.speed = speed
                if (lock.isHeld) lock.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() = scope.cancel()

    private fun show(n: Notification, id: Int = 1) = getSystemService(NotificationManager::class.java).notify(id, n)

    private fun notification(text: String, progress: Float?): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("update", "Watch updates", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, "update")
            .setSmallIcon(R.drawable.ic_watch)
            .setContentTitle(text)
            .setContentText(progress?.let { "${(it * 100).toInt()} %" })
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .apply { if (progress != null) setProgress(100, (progress * 100).toInt(), false) }
            .build()
    }

    companion object {
        val state = MutableStateFlow<UpdateState>(UpdateState.Idle)

        /** [watch]: null if it is in update mode */
        fun start(context: Context, bundle: Bundle, watch: WatchInfo?, sendAssets: Boolean) {
            val way = wayFor(bundle, Memory(context).copy(bundle.os))
            state.value = UpdateState.Running(Progress(bundle.os, stepsFor(sendAssets, way), Step.RESTART))
            context.startForegroundService(
                Intent(context, UpdateService::class.java).putExtra("os", bundle.os.name)
                    .putExtra("watch", watch?.address).putExtra("running", watch?.os?.name).putExtra("assets", sendAssets),
            )
        }

        fun stop(context: Context) = context.stopService(Intent(context, UpdateService::class.java))
    }
}

private class PhoneLink(
    private val context: Context, private val bundle: Bundle, private val watch: String?, override val running: Os,
) : Link {
    private val bluetooth = Bluetooth(context)
    private val memory = Memory(context)
    private var target: String? = null

    override var knownAssets by memory::assets
    override var knownCopy: String?
        get() = memory.copy(bundle.os)
        set(value) = memory.setCopy(bundle.os, value)
    /** Part of this app; the DFU library wants a file */
    override val switcher by lazy {
        File(context.cacheDir, "switch.zip").also { file ->
            context.assets.open("switch_${bundle.os.name.lowercase()}.zip").use { from -> file.outputStream().use { from.copyTo(it) } }
        }
    }

    override suspend fun askRestart(again: Boolean): Boolean {
        val device = bluetooth.connected().firstOrNull { it.address == watch }
            // Espruino is usually not connected to the phone; PebbleOS is paired, so its address is enough
            ?: (if (running == Os.ESPRUINO) bluetooth.find(15_000)?.let { if (it.os == null) return true else it.device }
            else watch?.let(bluetooth::device))
            ?: return false
        return bluetooth.askRestart(device, running, again)
    }

    override suspend fun waitForUpdateMode(timeoutMs: Long): Boolean {
        val found = bluetooth.findUpdateMode(timeoutMs) ?: return false
        target = found
        memory.dfuAddress = found
        return true
    }

    override suspend fun send(zip: File, onProgress: (Float, Float) -> Unit) = suspendCancellableCoroutine { next ->
        val listener = object : DfuProgressListenerAdapter() {
            override fun onProgressChanged(address: String, percent: Int, speed: Float, avgSpeed: Float, part: Int, parts: Int) =
                onProgress(percent / 100f, avgSpeed * 1000)
            override fun onDfuCompleted(address: String) { finish(); if (next.isActive) next.resume(Unit) }
            override fun onDfuAborted(address: String) = fail("The transfer was stopped.")
            override fun onError(address: String, error: Int, type: Int, message: String?) =
                fail("The transfer failed (${message ?: "error"}, $error). Keep the watch close to the phone and try again.")
            fun finish() = DfuServiceListenerHelper.unregisterProgressListener(context, this)
            fun fail(message: String) { finish(); if (next.isActive) next.resumeWithException(UpdateFailed(message)) }
        }
        DfuServiceListenerHelper.registerProgressListener(context, listener)
        // Our own service holds the foreground state and the notification
        val controller = DfuServiceInitiator(target!!)
            .setForeground(false)
            .setDisableNotification(true)
            .setPrepareDataObjectDelay(300)
            .setZip(zip.path)
            .start(context, DfuService::class.java)
        next.invokeOnCancellation { controller.abort(); listener.finish() }
    }

    override suspend fun waitForWatch(timeoutMs: Long): Started {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        val pebble = pebbleAddresses(target!!)
        var unread = 0
        while (SystemClock.elapsedRealtime() < end) {
            if (bundle.os == Os.ESPRUINO) {
                if (bluetooth.connected().any { bluetooth.osOf(it.name) == Os.ESPRUINO }) return Started.RUNNING
                bluetooth.find(10_000)?.let { return if (it.os == null) Started.BACK_IN_UPDATE_MODE else Started.RUNNING }
                continue
            }
            val found = bluetooth.find(4000, espruinoToo = false, pebble = pebble)
            if (found != null && found.os == null) return Started.BACK_IN_UPDATE_MODE
            val device = found?.device ?: pebble.firstOrNull(bluetooth::isConnected)?.let(bluetooth::device)
            if (device != null) {
                // Android still remembers the services of the system that ran before
                val crc = bluetooth.readPebble(device, refresh = true)?.assetsCrc
                if (crc != null) return if (crc == bundle.assetsCrc) Started.RUNNING else Started.WITH_OTHER_ASSETS
                // It runs, but doesn't let this phone read it: not paired (any more)
                if (++unread == 2) return Started.RUNNING
            }
            delay(2000)
        }
        return Started.NOT_SEEN
    }
}

class DfuService : DfuBaseService() {
    override fun getNotificationTarget(): Class<out Activity> = MainActivity::class.java
}
