package org.rockupdater

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

private fun uuid16(id: Int) = UUID.fromString("%08x-0000-1000-8000-00805f9b34fb".format(id))

/** nordic_dfu_service.c in PebbleOS: read = CRC of its assets, write = restart into DfuTarg */
private val ROCK = UUID.fromString("524f434b-0001-4446-5500-706562626c65")
/** Espruino's console: the Nordic UART service, write and notify characteristics. It works whichever app is open. */
private val UART = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
private val UART_TO_WATCH = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
private val UART_FROM_WATCH = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
/** 0x10: don't echo this line */
const val ESPRUINO_ASK =
    "\u0010Bluetooth.println(JSON.stringify({v:process.version,b:(b=>b.build||b.commit.substr(0,8))(require(\"C16Build\")),p:E.getBattery()}))\n"
const val ESPRUINO_RESTART = "\u0010global.dfu()\n"

private val DFU_SERVICE = ParcelUuid(uuid16(0xFE59))

data class WatchInfo(
    val os: Os,
    val name: String,
    val address: String,
    val firmware: String?,
    val battery: Int?,
    /** null: Espruino, or a PebbleOS too old to tell, or to restart by itself */
    val assetsCrc: Long?,
)

/** What Espruino answers to [ESPRUINO_ASK], from everything it printed so far: version and battery. */
fun espruinoAnswer(text: String): Pair<String, Int>? {
    val m = Regex("""\{"v":"([^"]*)","b":"([^"]*)","p":(\d+)\}""").find(text) ?: return null
    return "${m.groupValues[1]}-${m.groupValues[2]}" to m.groupValues[3].toInt()
}

/** Where PebbleOS can be, from the address in DfuTarg, which is the factory one + 1 (in the last byte).
 *  PebbleOS uses the factory one + 2, so that the phone pairs with each system; before 2027 it shared Espruino's. */
fun pebbleAddresses(dfu: String) = listOf(1, -1).map { dfu.dropLast(2) + "%02X".format((dfu.takeLast(2).toInt(16) + it) and 0xFF) }

/** A watch that was found by scanning; [os] is null in DfuTarg. */
class Found(val device: BluetoothDevice, val os: Os?)

@SuppressLint("MissingPermission") // MainActivity asks before anything here runs
class Bluetooth(private val context: Context) {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter get() = manager.adapter

    val isOn get() = adapter?.isEnabled == true

    /** Watches the phone is connected to right now, whichever app connected them. */
    fun connected(): List<BluetoothDevice> =
        manager.getConnectedDevices(BluetoothProfile.GATT).filter { osOf(it.name) != null }

    fun device(address: String): BluetoothDevice? = adapter?.getRemoteDevice(address)

    fun osOf(name: String?) = Os.entries.firstOrNull { name?.startsWith(it.prefix) == true }

    fun isConnected(address: String) = manager.getConnectedDevices(BluetoothProfile.GATT).any { it.address == address }

    /** Both systems had the same address, so the phone may still have the other one's name: then ask the other way. */
    suspend fun read(device: BluetoothDevice): WatchInfo? {
        fun sure(i: WatchInfo?) = i != null && (i.assetsCrc != null || (i.os == Os.ESPRUINO && i.firmware != null))
        val espruino = osOf(device.name) == Os.ESPRUINO
        val first = if (espruino) readEspruino(device) else readPebble(device)
        if (sure(first)) return first
        return (if (espruino) readPebble(device) else readEspruino(device)).takeIf(::sure) ?: first
    }

    /** The version and battery are missing if it doesn't answer, for example while an app is busy. */
    private suspend fun readEspruino(device: BluetoothDevice): WatchInfo {
        val answer = withGatt(device, UART) { gatt ->
            if (gatt.listen(UART, UART_FROM_WATCH) && gatt.type(ESPRUINO_ASK)) gatt.hear(5000, ::espruinoAnswer) else null
        }
        return WatchInfo(Os.ESPRUINO, device.name ?: "Espruino", device.address, answer?.first, answer?.second, null)
    }

    suspend fun readPebble(device: BluetoothDevice, refresh: Boolean = false): WatchInfo? = withGatt(device, ROCK, refresh) { gatt ->
        WatchInfo(
            Os.PEBBLE, device.name ?: "Pebble", device.address,
            gatt.read(uuid16(0x180A), uuid16(0x2A26))?.decodeToString()?.trimEnd('\u0000'),
            gatt.read(uuid16(0x180F), uuid16(0x2A19))?.firstOrNull()?.toInt()?.and(0xFF),
            gatt.read(ROCK, ROCK)?.takeIf { it.size == 4 }
                ?.foldRight(0L) { byte, value -> value shl 8 or (byte.toLong() and 0xFF) },
        )
    }

    /** True if the watch took the request; it drops the connection right away. */
    suspend fun askRestart(device: BluetoothDevice, os: Os, refresh: Boolean): Boolean =
        if (os == Os.ESPRUINO) withGatt(device, UART, refresh) {
            it.write(UART, UART_TO_WATCH, byteArrayOf(3)) // Ctrl-C: stops a busy app
            delay(500)
            it.type(ESPRUINO_RESTART)
        } == true else withGatt(device, ROCK, refresh) { it.write(ROCK, ROCK, byteArrayOf(1)) } == true

    /** Address of a watch in DfuTarg, or null after the timeout. */
    suspend fun findUpdateMode(timeoutMs: Long): String? = find(timeoutMs, false)?.device?.address

    /** A watch in DfuTarg, or also one that runs Espruino and isn't connected to the phone, or PebbleOS at one of [pebble]:
     *  a paired PebbleOS sends no name, only its address. */
    suspend fun find(timeoutMs: Long, espruinoToo: Boolean = true, pebble: List<String> = emptyList()): Found? = withTimeoutOrNull(timeoutMs) {
        var found = scan(espruinoToo, pebble)
        while (found == null) { // refused: Android allows 5 scans in 30 s
            delay(5000)
            found = scan(espruinoToo, pebble)
        }
        found
    }

    /** Scans until the watch is there; null if the scan can't run. */
    private suspend fun scan(espruinoToo: Boolean, pebble: List<String>): Found? {
        val scanner = adapter?.bluetoothLeScanner ?: return null
        val found = CompletableDeferred<Found?>()
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, result: ScanResult) {
                val record = result.scanRecord ?: return
                if (record.deviceName == "DfuTarg" || record.serviceUuids.orEmpty().contains(DFU_SERVICE)) {
                    found.complete(Found(result.device, null))
                } else if (espruinoToo && osOf(record.deviceName) == Os.ESPRUINO) {
                    found.complete(Found(result.device, Os.ESPRUINO))
                } else if (result.device.address in pebble && osOf(record.deviceName) != Os.ESPRUINO) {
                    found.complete(Found(result.device, Os.PEBBLE))
                }
            }
            override fun onScanFailed(errorCode: Int) { found.complete(null) }
        }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        try {
            return found.await()
        } finally {
            if (isOn) scanner.stopScan(callback)
        }
    }

    /** [service]: the one this needs; [refresh]: don't trust what Android remembers of the watch's services */
    private suspend fun <T> withGatt(device: BluetoothDevice, service: UUID, refresh: Boolean = false, use: suspend (Gatt) -> T): T? {
        val gatt = Gatt()
        val connection = device.connectGatt(context, false, gatt, BluetoothDevice.TRANSPORT_LE) ?: return null
        try {
            return if (gatt.open(connection, service, refresh)) use(gatt) else null
        } finally {
            connection.disconnect()
            connection.close()
        }
    }
}

/** One GATT operation at a time, each with a time limit. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION") // the calls before Android 13
private class Gatt : BluetoothGattCallback() {
    private lateinit var gatt: BluetoothGatt
    private val events = Channel<Pair<String, ByteArray?>>(Channel.UNLIMITED)

    private suspend fun event(name: String, timeoutMs: Long): Pair<String, ByteArray?>? = withTimeoutOrNull(timeoutMs) {
        var e = events.receive()
        while (e.first != name && e.first != "gone") e = events.receive()
        e.takeIf { it.first == name }
    }

    suspend fun open(connection: BluetoothGatt, service: UUID, refresh: Boolean): Boolean {
        gatt = connection
        event("connected", 12_000) ?: return false
        if (!discover()) return false
        if (refresh || gatt.getService(service) == null) {
            // Android remembers the services of a paired watch: look again after a firmware change
            try { BluetoothGatt::class.java.getMethod("refresh").invoke(gatt) } catch (e: ReflectiveOperationException) { return true }
            return discover()
        }
        return true
    }

    private suspend fun discover() = gatt.discoverServices() && event("services", 15_000) != null

    suspend fun read(service: UUID, characteristic: UUID): ByteArray? {
        val c = gatt.getService(service)?.getCharacteristic(characteristic) ?: return null
        return if (gatt.readCharacteristic(c)) event("read", 10_000)?.second else null
    }

    suspend fun write(service: UUID, characteristic: UUID, value: ByteArray): Boolean {
        val c = gatt.getService(service)?.getCharacteristic(characteristic) ?: return false
        val started = if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            c.value = value
            gatt.writeCharacteristic(c)
        }
        // The watch may restart before its answer gets out: the lost connection is then the answer
        return started && withTimeoutOrNull(10_000) {
            var e = events.receive()
            while (e.first != "written" && e.first != "gone") e = events.receive()
            e.first == "gone" || e.second != null
        } == true
    }

    /** Type a line into Espruino's console, in pieces that fit any connection. */
    suspend fun type(line: String): Boolean =
        line.toByteArray().toList().chunked(20).all { write(UART, UART_TO_WATCH, it.toByteArray()) }

    suspend fun listen(service: UUID, characteristic: UUID): Boolean {
        val c = gatt.getService(service)?.getCharacteristic(characteristic) ?: return false
        val d = c.getDescriptor(uuid16(0x2902)) ?: return false
        if (!gatt.setCharacteristicNotification(c, true)) return false
        val on = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val started = if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeDescriptor(d, on) == BluetoothStatusCodes.SUCCESS
        } else {
            d.value = on
            gatt.writeDescriptor(d)
        }
        return started && event("descriptor", 10_000) != null
    }

    /** Collects what the watch prints until [parse] finds its answer. */
    suspend fun <T> hear(timeoutMs: Long, parse: (String) -> T?): T? = withTimeoutOrNull(timeoutMs) {
        var answer = parse(heard.toString())
        while (answer == null) {
            delay(50)
            answer = parse(heard.toString())
        }
        answer
    }

    private val heard = StringBuffer()
    private val ok = ByteArray(0)

    override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
        events.trySend((if (state == BluetoothProfile.STATE_CONNECTED) "connected" else "gone") to null)
    }
    override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { events.trySend("services" to null) }
    override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
        events.trySend("written" to ok.takeIf { status == BluetoothGatt.GATT_SUCCESS })
    }
    override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { events.trySend("descriptor" to null) }
    @Deprecated("before Android 13")
    override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
        if (Build.VERSION.SDK_INT < 33) heard.append(c.value.decodeToString())
    }
    override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
        heard.append(value.decodeToString())
    }
    @Deprecated("before Android 13")
    override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
        if (Build.VERSION.SDK_INT < 33) events.trySend("read" to c.value.takeIf { status == BluetoothGatt.GATT_SUCCESS })
    }
    override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        events.trySend("read" to value.takeIf { status == BluetoothGatt.GATT_SUCCESS })
    }
}
