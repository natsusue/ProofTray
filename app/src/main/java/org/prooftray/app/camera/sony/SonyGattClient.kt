package org.prooftray.app.camera.sony

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.camera.GattAttributeCallback
import org.prooftray.app.camera.GattDisconnect
import org.prooftray.app.camera.GattFailure

internal fun sonyOpeningTimeout(pairing: Boolean, powered: Boolean?): Long = if (pairing || powered == true) 30_000L else 60_000L

/** Owns one Sony GATT client from MTU negotiation through the last control or location request. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
internal class SonyGattClient(
    private val context: Context, private val pairing: Boolean, private val powered: Boolean?,
    private val bindServices: (BluetoothGatt) -> Boolean, private val invalidated: (Exception) -> Unit
) : GattAttributeCallback(), Closeable {
    private enum class Phase { CONNECTING, MTU, DISCOVERING, READY }
    private data class Request(val name: String, val attribute: Any, val write: Boolean, val result: CompletableDeferred<ByteArray>)

    private val operations = Mutex()
    private val listeners = mutableMapOf<BluetoothGattCharacteristic, (ByteArray) -> Unit>()
    private var opening: CompletableDeferred<Boolean>? = null
    private var pending: Request? = null
    private var gatt: BluetoothGatt? = null
    private var retiring: GattDisconnect? = null
    private var closed = false
    @Volatile private var phase = Phase.CONNECTING
    private var mtuWindowStarted = false
    @Volatile private var openingDeadline = 0L
    private val remaining: Long get() = openingDeadline - SystemClock.elapsedRealtime()
    val pairingTimeLeft: Long get() = if (pairing) remaining else 30_000L
    val ready: Boolean get() = phase == Phase.READY

    suspend fun open(device: BluetoothDevice) {
        val name = "连接索尼蓝牙并发现服务"
        fun timeout(): Nothing = throw sonyGattFailure(name, GattFailure.TIMEOUT, connecting = true)
        openingDeadline = SystemClock.elapsedRealtime() + sonyOpeningTimeout(pairing, powered)
        try {
            while (true) {
                withTimeoutOrNull(remaining) { awaitRelease() } ?: timeout()
                currentCoroutineContext().ensureActive()
                val result = CompletableDeferred<Boolean>()
                synchronized(this) {
                    if (remaining <= 0) timeout()
                    check(!closed && gatt == null) { "索尼蓝牙连接已结束" }
                    opening = result
                    gatt = device.connectGatt(context, false, this)
                        ?: throw sonyGattFailure(name, GattFailure.NOT_STARTED, connecting = true)
                }
                // MTU completion can move the deadline while this attempt is suspended. Keep waiting on the same client.
                var connected: Boolean?
                do {
                    val left = remaining
                    if (left <= 0) timeout()
                    connected = withTimeoutOrNull(left) { result.await() }
                } while (connected == null)
                if (connected) return
            }
        } catch (failure: Exception) { close(); throw failure }
    }

    @Synchronized override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        if (gatt !== this.gatt) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) retiring?.takeIf { it.gatt === gatt }?.disconnected?.complete(Unit)
            return
        }
        if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
            // Only link-state failures restart an opening client. A service-discovery result is a separate failure.
            val retry = opening != null && (status == 62 || status == 133)
            val reason = if (opening != null && status != 0) status else GattFailure.DISCONNECTED
            retire(reason, disconnected = newState == BluetoothProfile.STATE_DISCONNECTED, retry = retry)
        } else if (newState == BluetoothProfile.STATE_CONNECTED && phase == Phase.CONNECTING) {
            phase = Phase.MTU
            // The registration and control profiles can expose different service tables on the same device.
            runCatching { BluetoothGatt::class.java.getMethod("refresh").invoke(gatt) }
            try { if (!gatt.requestMtu(158)) discover(gatt) }
            catch (_: SecurityException) { retire(GattFailure.NOT_STARTED) }
        }
    }

    @Synchronized override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
        if (gatt !== this.gatt || phase != Phase.MTU) return
        if (pairing && !mtuWindowStarted) {
            mtuWindowStarted = true
            openingDeadline = SystemClock.elapsedRealtime() + 30_000L
        }
        discover(gatt)
    }

    private fun discover(gatt: BluetoothGatt) {
        phase = Phase.DISCOVERING
        try { if (!gatt.discoverServices()) retire(GattFailure.NOT_STARTED) }
        catch (_: SecurityException) { retire(GattFailure.NOT_STARTED) }
    }

    @Synchronized override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (gatt !== this.gatt || phase != Phase.DISCOVERING) return
        if (status != BluetoothGatt.GATT_SUCCESS) { retire(status); return }
        if (!bindServices(gatt)) { retire(GattFailure.MISSING_ATTRIBUTE); return }
        phase = Phase.READY
        opening?.complete(true)
        opening = null
    }

    @Synchronized override fun onServiceChanged(gatt: BluetoothGatt) {
        if (gatt === this.gatt) Log.d("ProofTray.Bluetooth", "Sony GATT services changed in $phase")
    }

    suspend fun read(item: BluetoothGattCharacteristic, name: String, timeout: Long): ByteArray =
        request(item, false, name, timeout) { it.readCharacteristic(item) }

    suspend fun write(item: BluetoothGattCharacteristic, value: ByteArray, name: String, timeout: Long, allowed: () -> Boolean) {
        request(item, true, name, timeout) { link ->
            check(allowed()) { "索尼蓝牙请求已失效，请等待新的位置或重新连接" }
            link.submitValue(item, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        }
    }

    suspend fun observe(item: BluetoothGattCharacteristic, name: String, timeout: Long, listener: ((ByteArray) -> Unit)?) {
        val descriptor = item.getDescriptor(CCCD) ?: throw sonyGattFailure(name, GattFailure.MISSING_ATTRIBUTE)
        val value = when {
            listener == null -> BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            item.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            else -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        }
        try {
            request(descriptor, true, name, timeout) { link ->
                if (listener == null) listeners.remove(item) else listeners[item] = listener
                link.submitSubscription(descriptor, value, enable = listener != null)
            }
        } catch (error: Exception) {
            synchronized(this) { if (listeners[item] === listener) listeners.remove(item) }
            throw error
        }
    }

    private suspend fun request(attribute: Any, write: Boolean, name: String, timeout: Long, start: (BluetoothGatt) -> Boolean): ByteArray =
        operations.withLock {
            val result = CompletableDeferred<ByteArray>()
            val caller = currentCoroutineContext()
            try {
                synchronized(this) {
                    caller.ensureActive()
                    val link = gatt?.takeIf { ready } ?: throw sonyGattFailure(name, GattFailure.DISCONNECTED)
                    pending = Request(name, attribute, write, result)
                    if (!start(link)) throw sonyGattFailure(name, GattFailure.NOT_STARTED)
                }
                withTimeoutOrNull(timeout) { result.await() } ?: run {
                    val failure = sonyGattFailure(name, GattFailure.TIMEOUT)
                    synchronized(this) { retire(GattFailure.TIMEOUT, failure) }
                    throw failure
                }
            } catch (cancelled: CancellationException) {
                // Android cannot cancel an individual ATT request. Retire its client before admitting another request.
                synchronized(this) { if (pending?.result === result && !result.isCompleted) close() }
                throw cancelled
            } finally { synchronized(this) { pending = null } }
        }

    @Synchronized override fun received(gatt: BluetoothGatt, attribute: Any, write: Boolean, status: Int, value: ByteArray) {
        val request = pending ?: return
        if (gatt !== this.gatt || attribute !== request.attribute || write != request.write) return
        if (status == BluetoothGatt.GATT_SUCCESS) request.result.complete(value.clone())
        else request.result.completeExceptionally(sonyGattFailure(request.name, status))
    }

    @Synchronized override fun changed(gatt: BluetoothGatt, item: BluetoothGattCharacteristic, value: ByteArray) {
        if (gatt !== this.gatt || !ready) return
        if (Build.VERSION.SDK_INT <= 30 && item.uuid == SERVICE_CHANGED && item.service?.uuid == GATT_SERVICE) {
            Log.d("ProofTray.Bluetooth", "Sony GATT services changed in $phase")
        } else listeners[item]?.invoke(value)
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        retire(GattFailure.DISCONNECTED)
    }

    suspend fun awaitRelease() {
        val previous = synchronized(this) { retiring } ?: return
        previous.release.awaitClosed { Log.w("ProofTray.Bluetooth", "Retired Sony GATT close failed; retried old client", it) }
        synchronized(this) { if (retiring === previous) retiring = null }
    }

    private fun retire(status: Int, cause: SonyBluetoothFailure? = null, disconnected: Boolean = false, retry: Boolean = false) {
        val link = gatt
        gatt = null
        phase = Phase.CONNECTING
        listeners.clear()
        if (link != null) {
            val old = GattDisconnect(link, "Sony", 5000)
            retiring = old
            if (disconnected) old.disconnected.complete(Unit)
            old.begin()
        }
        val request = pending
        val failure = cause ?: if (request != null) sonyGattFailure(request.name, status)
            else sonyGattFailure("索尼蓝牙连接", status, connecting = true)
        if (retry) opening?.complete(false) else opening?.completeExceptionally(failure)
        opening = null
        request?.result?.completeExceptionally(failure)
        invalidated(failure)
    }

    private companion object {
        val GATT_SERVICE: UUID = UUID.fromString("00001801-0000-1000-8000-00805f9b34fb")
        val SERVICE_CHANGED: UUID = UUID.fromString("00002a05-0000-1000-8000-00805f9b34fb")
    }
}
