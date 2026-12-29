package com.osmooffload

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "ble"
private fun uuid16(v: Int) = UUID.fromString("0000%04x-0000-1000-8000-00805f9b34fb".format(v))
private val CCCD: UUID = uuid16(0x2902)
private const val WRITE_SPACING_MS = 100L

/**
 * GATT link to the camera's control channel (fff4/fff5). Bring-up order matters:
 * subscribe BOTH fff4 and fff5, then write `01 00` to the fff4 VALUE (with response)
 * and settle before any fff5 traffic. fff5 is write-without-response, so writes are paced.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class BleLink(
    private val context: Context,
    private val device: BluetoothDevice,
    private val scope: CoroutineScope,
) {
    private var gatt: BluetoothGatt? = null
    private var fff4: BluetoothGattCharacteristic? = null
    private var fff5: BluetoothGattCharacteristic? = null
    private val parser4 = FrameParser()
    private val parser5 = FrameParser()
    private val msgIds = AtomicInteger(0x2000)

    private val opLock = Mutex()
    private val writeLock = Mutex()
    @Volatile private var pending: CompletableDeferred<Int>? = null
    private val connectedDef = CompletableDeferred<Unit>()
    @Volatile private var lastWrite = 0L
    @Volatile var isConnected = false
        private set
    @Volatile var mtu = 23
        private set
    private var keepalive: Job? = null

    var onFrame: ((DumlFrame) -> Unit)? = null

    private val waiters = ArrayList<Waiter>()

    inner class Waiter(val match: (DumlFrame) -> Boolean) {
        val def = CompletableDeferred<DumlFrame>()
        suspend fun await(timeoutMs: Long): DumlFrame {
            try {
                return withTimeoutOrNull(timeoutMs) { def.await() } ?: throw TimeoutException("no matching frame")
            } finally {
                cancel()
            }
        }
        fun cancel() { synchronized(waiters) { waiters.remove(this) } }
    }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            AppLog.i(TAG, "connection state=$newState status=$status")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                isConnected = true
                connectedDef.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                isConnected = false
                val ex = IOException("BLE disconnected (status $status)")
                connectedDef.completeExceptionally(ex)
                pending?.completeExceptionally(ex)
                runCatching { g.close() }
            }
        }
        override fun onMtuChanged(g: BluetoothGatt, m: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = m
            pending?.complete(status)
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { pending?.complete(status) }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { pending?.complete(status) }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { pending?.complete(status) }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            handle(c, value)
        }
        // API < 33
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) handle(c, c.value ?: return)
        }
    }

    private fun handle(c: BluetoothGattCharacteristic, value: ByteArray) {
        AppLog.d(TAG, "${c.uuid.toString().substring(4, 8)} <- ${value.hex()}")
        val parser = if (c.uuid == uuid16(0xFFF4)) parser4 else parser5
        for (f in parser.feed(value)) dispatch(f)
    }

    private fun dispatch(f: DumlFrame) {
        // periodic camera pushes (status/battery/devinfo) go to logcat only, to keep the in-app log readable
        if (f.flags == FLAGS_PUSH || f.key == 0x0081 || f.key == 0x00F1) AppLog.d(TAG, "RX $f") else AppLog.i(TAG, "RX $f")
        runCatching { onFrame?.invoke(f) }
        val hit = synchronized(waiters) {
            val w = waiters.firstOrNull { !it.def.isCompleted && it.match(f) }
            if (w != null) waiters.remove(w)
            w
        }
        hit?.def?.complete(f)
    }

    /** Run one GATT operation and wait for its callback; one at a time. */
    private suspend fun op(what: String, timeoutMs: Long = 10_000, start: () -> Boolean) {
        opLock.withLock {
            val d = CompletableDeferred<Int>()
            pending = d
            try {
                if (!start()) throw IOException("GATT $what refused")
                val status = withTimeout(timeoutMs) { d.await() }
                if (status != BluetoothGatt.GATT_SUCCESS) throw IOException("GATT $what failed, status $status")
            } finally {
                pending = null
            }
        }
    }

    suspend fun connect() {
        val g = device.connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE)
            ?: throw IOException("connectGatt returned null")
        gatt = g
        withTimeout(20_000) { connectedDef.await() }
        runCatching { op("requestMtu") { g.requestMtu(247) } }
            .onFailure { AppLog.w(TAG, "MTU request failed: ${it.message}") }
        AppLog.i(TAG, "MTU=$mtu")
        op("discoverServices") { g.discoverServices() }
        for (s in g.services) {
            AppLog.i(TAG, "service ${s.uuid} chars=${s.characteristics.map { it.uuid.toString().substring(4, 8) }}")
        }
        val all = g.services.flatMap { it.characteristics }
        fff4 = all.firstOrNull { it.uuid == uuid16(0xFFF4) }
        fff5 = all.firstOrNull { it.uuid == uuid16(0xFFF5) }
        val c4 = fff4 ?: throw IOException("characteristic FFF4 not found (is this a DJI camera?)")
        val c5 = fff5 ?: throw IOException("characteristic FFF5 not found")
        subscribe(g, c4)
        subscribe(g, c5)
        // arm: 01 00 to the fff4 VALUE, with response, then settle
        op("arm fff4") { rawWrite(c4, byteArrayOf(0x01, 0x00), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) }
        delay(250)
        AppLog.i(TAG, "armed (01 00 -> fff4)")
    }

    private suspend fun subscribe(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
        g.setCharacteristicNotification(c, true)
        val cccd = c.getDescriptor(CCCD) ?: throw IOException("no CCCD on ${c.uuid}")
        val value = if (c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        op("subscribe ${c.uuid}") {
            if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
            else { cccd.value = value; g.writeDescriptor(cccd) }
        }
    }

    private fun rawWrite(c: BluetoothGattCharacteristic, v: ByteArray, type: Int): Boolean {
        val g = gatt ?: return false
        return if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, v, type) == BluetoothStatusCodes.SUCCESS
        } else {
            c.writeType = type
            c.value = v
            g.writeCharacteristic(c)
        }
    }

    fun disconnect() {
        stopKeepalive()
        runCatching { gatt?.disconnect() }
        isConnected = false
    }

    fun nextMsgId(): Int {
        val v = msgIds.getAndIncrement()
        if (v >= 0xFFF0) msgIds.set(0x2000)
        return v and 0xFFFF
    }

    suspend fun send(frame: DumlFrame) {
        writeLock.withLock {
            val gap = WRITE_SPACING_MS - (System.currentTimeMillis() - lastWrite)
            if (gap > 0) delay(gap)
            val raw = frame.encode()
            if (frame.key == 0x002B && frame.payload.contentEquals(byteArrayOf(0x01, 0x01))) AppLog.d(TAG, "TX $frame")
            else AppLog.i(TAG, "TX $frame")
            val c = fff5 ?: throw IOException("not connected")
            val chunk = (mtu - 3).coerceAtLeast(20)
            var off = 0
            while (off < raw.size) {
                val part = raw.copyOfRange(off, minOf(off + chunk, raw.size))
                var ok = false
                var tries = 0
                while (!ok && tries < 10) {
                    ok = rawWrite(c, part, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                    if (!ok) delay(15)
                    tries++
                }
                if (!ok) throw IOException("fff5 write failed")
                off += part.size
            }
            lastWrite = System.currentTimeMillis()
        }
    }

    fun waitFor(match: (DumlFrame) -> Boolean): Waiter {
        val w = Waiter(match)
        synchronized(waiters) { waiters.add(w) }
        return w
    }

    suspend fun request(frame: DumlFrame, timeoutMs: Long = 3000): DumlFrame {
        val w = waitFor { it.key == frame.key && it.flags != FLAGS_REQUEST }
        try {
            send(frame)
        } catch (e: Throwable) { w.cancel(); throw e }
        return w.await(timeoutMs)
    }

    /** fff5 is write-without-response, so a first write can silently drop: retry with a new msg id. */
    suspend fun requestRetry(build: (Int) -> DumlFrame, timeoutMs: Long = 3000, attempts: Int = 3): DumlFrame {
        var last: TimeoutException? = null
        for (i in 0 until attempts) {
            try {
                return request(build(nextMsgId()), timeoutMs)
            } catch (e: TimeoutException) {
                last = e
                AppLog.w(TAG, "no reply (attempt ${i + 1}/$attempts) for ${build(0).key.toString(16)}")
            }
        }
        throw last ?: TimeoutException("no reply")
    }

    fun startKeepalive(intervalMs: Long = 1000) {
        stopKeepalive()
        keepalive = scope.launch {
            while (isConnected) {
                try {
                    send(Cmd.sessionKeepalive(nextMsgId()))
                } catch (e: Exception) {
                    AppLog.d(TAG, "keepalive stopped: ${e.message}")
                    return@launch
                }
                delay(intervalMs)
            }
        }
    }

    fun stopKeepalive() { keepalive?.cancel(); keepalive = null }
}
