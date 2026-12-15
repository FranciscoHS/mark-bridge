package io.ffsilva.markbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

class MarkException(msg: String) : Exception(msg)

/**
 * One BLE connection to the Mark. All GATT operations are serialised, because
 * Android only allows one outstanding operation at a time.
 * Callers must have the Bluetooth runtime permissions before using this.
 */
@SuppressLint("MissingPermission")
class MarkConnection(private val context: Context, private val log: (String) -> Unit) {

    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private val opLock = Mutex()

    private var connected = CompletableDeferred<Boolean>()
    private var servicesDone = CompletableDeferred<Int>()
    private var mtuDone = CompletableDeferred<Int>()
    private var descDone = CompletableDeferred<Int>()
    private var writeDone = CompletableDeferred<Int>()

    /** Every notification from 0xEE03, already joined if it was split. */
    val incoming = Channel<ByteArray>(Channel.UNLIMITED)
    private val joiner = RecordJoiner()

    @Volatile var isConnected = false
        private set

    /** Scan for the Mark. Returns it, or null after the timeout. */
    suspend fun findMark(timeoutMs: Long = 20_000): BluetoothDevice? {
        val scanner = adapter?.bluetoothLeScanner ?: throw MarkException("Bluetooth is off")
        val found = CompletableDeferred<BluetoothDevice>()
        val seen = HashMap<String, String>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.scanRecord?.deviceName ?: try { result.device.name } catch (_: SecurityException) { null }
                seen[result.device.address] = name ?: "?"
                val uuids = result.scanRecord?.serviceUuids?.map { it.uuid } ?: emptyList()
                val isMark = (name != null && name.trim().equals(MarkProtocol.DEVICE_NAME, ignoreCase = true)) ||
                    MarkProtocol.SERVICE in uuids
                if (isMark) found.complete(result.device)
            }
            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { onScanResult(0, it) }
            }
            override fun onScanFailed(errorCode: Int) {
                found.completeExceptionally(MarkException("Bluetooth scan failed (error $errorCode)"))
            }
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        log("Scanning for the Mark…")
        scanner.startScan(null, settings, cb)
        val device = try {
            withTimeoutOrNull(timeoutMs) { found.await() }
        } finally {
            try { scanner.stopScan(cb) } catch (_: Exception) {}
        }
        if (device == null) {
            val named = seen.values.filter { it != "?" }.distinct().take(8)
            log("Scan saw ${seen.size} Bluetooth device(s)" + if (named.isNotEmpty()) ": ${named.joinToString()}" else "")
            if (seen.isEmpty()) log("No devices at all: check that Location is switched on in quick settings (some phones need it for Bluetooth scanning)")
        } else log("Found Mark at ${device.address}")
        return device
    }

    fun deviceForAddress(address: String): BluetoothDevice? =
        try { adapter?.getRemoteDevice(address) } catch (_: Exception) { null }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                isConnected = true
                connected.complete(true)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                isConnected = false
                connected.complete(false)
                log("Disconnected (status $status)")
                // Unblock anything waiting.
                servicesDone.complete(-1); mtuDone.complete(-1); descDone.complete(-1); writeDone.complete(-1)
                incoming.trySend(DISCONNECTED)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { servicesDone.complete(status) }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { mtuDone.complete(mtu) }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { descDone.complete(status) }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { writeDone.complete(status) }

        // Android 13+
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            handleNotification(c, value)
        }

        // Android 12 and older
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            handleNotification(c, c.value ?: return)
        }
    }

    private fun handleNotification(c: BluetoothGattCharacteristic, value: ByteArray) {
        if (c.uuid != MarkProtocol.NOTIFY_CHAR) return
        joiner.feed(value.copyOf())?.let { incoming.trySend(it) }
    }

    suspend fun connect(device: BluetoothDevice) {
        connected = CompletableDeferred(); servicesDone = CompletableDeferred()
        mtuDone = CompletableDeferred(); descDone = CompletableDeferred()
        log("Connecting to ${device.address}…")
        val g = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        gatt = g
        val ok = withTimeoutOrNull(15_000) { connected.await() } ?: false
        if (!ok) { close(); throw MarkException("Could not connect. Press a button on the Mark to wake it and try again.") }

        g.discoverServices()
        if (withTimeout(10_000) { servicesDone.await() } != BluetoothGatt.GATT_SUCCESS)
            throw MarkException("Service discovery failed")
        val service = g.getService(MarkProtocol.SERVICE) ?: throw MarkException("This doesn't look like a Mark (no 0xEE01 service)")
        writeChar = service.getCharacteristic(MarkProtocol.WRITE_CHAR) ?: throw MarkException("Missing 0xEE02")
        val notify = service.getCharacteristic(MarkProtocol.NOTIFY_CHAR) ?: throw MarkException("Missing 0xEE03")

        g.requestMtu(247)
        val mtu = withTimeoutOrNull(5_000) { mtuDone.await() } ?: -1
        log("MTU $mtu")

        g.setCharacteristicNotification(notify, true)
        val cccd = notify.getDescriptor(MarkProtocol.CCCD) ?: throw MarkException("Missing CCCD")
        val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(cccd, enable)
        } else {
            @Suppress("DEPRECATION")
            cccd.value = enable
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
        if (withTimeout(5_000) { descDone.await() } != BluetoothGatt.GATT_SUCCESS)
            throw MarkException("Could not enable notifications")
        log("Connected")
    }

    suspend fun send(cmd: ByteArray) = opLock.withLock {
        val g = gatt ?: throw MarkException("Not connected")
        val c = writeChar ?: throw MarkException("Not connected")
        writeDone = CompletableDeferred()
        val type = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        val started = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, cmd, type) == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            c.writeType = type
            @Suppress("DEPRECATION")
            c.value = cmd
            @Suppress("DEPRECATION")
            g.writeCharacteristic(c)
        }
        if (!started) throw MarkException("Write failed")
        withTimeoutOrNull(2_000) { writeDone.await() }
        Unit
    }

    /** Wait for the next notification matching [pred]; others are passed to [other]. */
    suspend fun await(timeoutMs: Long, other: (ByteArray) -> Unit = {}, pred: (ByteArray) -> Boolean): ByteArray? =
        withTimeoutOrNull(timeoutMs) {
            var result: ByteArray? = null
            while (result == null) {
                val m = incoming.receive()
                if (m === DISCONNECTED) throw MarkException("The Mark disconnected")
                if (pred(m)) result = m else other(m)
            }
            result
        }

    fun close() {
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
        isConnected = false
    }

    companion object {
        /** Sentinel pushed into [incoming] when the link drops. */
        val DISCONNECTED = ByteArray(0)
    }
}
