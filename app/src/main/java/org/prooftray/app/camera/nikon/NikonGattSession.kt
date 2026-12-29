package org.prooftray.app.camera.nikon

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.util.Log
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.camera.GattAttributeCallback
import org.prooftray.app.camera.bluetoothGattCode
import org.prooftray.app.camera.bluetoothGattReason
import org.prooftray.app.camera.timedGattRelease

internal fun nikonUuid(id: String): UUID = UUID.fromString("0000$id-3dd4-4255-8d62-6dc7b9bd5561")

internal val nikonServiceIds = listOf(nikonUuid("de00"), nikonUuid("de01"), UUID.fromString("6155bdb9-c76d-628d-5542-d43d01de0000"))

private fun checkNikonAttribute(step: NikonGattStep, status: Int, operation: String) {
    if (status == BluetoothGatt.GATT_SUCCESS) return
    if (step.retry(status)) throw BleTransportException(status, operation, step)
    error("尼康蓝牙$operation · ${bluetoothGattCode(status)}。 ${bluetoothGattReason(status)}")
}

/** SnapBridge sets notifications before indications, and waits for each CCCD acknowledgement before authentication. */
internal suspend fun subscribeNikonProfile(present: (String) -> Boolean, subscribe: suspend (id: String, indication: Boolean) -> Int?) {
    var control = subscribe("2008", false)
    if (control == 0x81) {
        // After an initial 129, SnapBridge reasserts this CCCD for 50 intervals, then checks for a non-busy reply.
        suspend fun poll() { delay(100); control = subscribe("2008", false) }
        repeat(50) { poll() }
        // Only limit the still-busy tail, not the camera's required recovery window.
        if (control == 0x81) withTimeout(30_000) {
            while (control == 0x81) poll()
        }
    }
    checkNikonAttribute(NikonGattStep.SUBSCRIPTION, checkNotNull(control) { "未收到尼康控制点（2008）的订阅回调" }, "订阅 2008")
    for (id in listOf("200a", "2081")) {
        if (present(id)) subscribe(id, false)?.let { checkNikonAttribute(NikonGattStep.SUBSCRIPTION, it, "订阅 $id") }
    }
    // The reference waits for an indication descriptor callback. Identity is verified by the subsequent challenge exchange.
    suspend fun indicate(id: String) {
        val status = checkNotNull(subscribe(id, true)) { "未收到尼康特征 $id 的指示订阅回调" }
        if (NikonGattStep.SUBSCRIPTION.retry(status)) throw BleTransportException(status, "订阅 $id", NikonGattStep.SUBSCRIPTION)
    }
    indicate("2000")
    if (present("2020")) {
        indicate("2020")
        if (present("2021")) indicate("2021")
    }
}

/** Only control reconnect attempts force LE. Pairing and wake-up use Android's default transport. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
internal fun BluetoothDevice.openNikonGatt(context: Context, callback: BluetoothGattCallback, forceLe: Boolean): BluetoothGatt {
    val client = if (forceLe) connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        else connectGatt(context, false, callback)
    return client ?: throw BleTransportException("Android 未能启动尼康蓝牙连接", false)
}

/** One Android GATT owner per attempt. The admission lock spans multi-step read/modify/write operations. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
internal class NikonGattSession(
    private val context: Context, private val discovering: () -> Unit,
    private val controlPoint: (ByteArray) -> Unit, private val ended: (Exception) -> Unit
) : GattAttributeCallback() {
    private data class Result(val status: Int, val bytes: ByteArray = byteArrayOf())
    private class Request(val target: Any, val write: Boolean, val result: CompletableDeferred<Result> = CompletableDeferred())

    private val failure = AtomicReference<Exception?>()
    private val linked = CompletableDeferred<Unit>()
    private val discovered = CompletableDeferred<Int>()
    private val disconnected = CompletableDeferred<Unit>()
    private val indications = Channel<ByteArray>(16)
    private val admission = Mutex()
    private val owner = Any()
    private var client: BluetoothGatt? = null
    private var pending: Request? = null
    @Volatile private var service: BluetoothGattService? = null
    @Volatile private var modelNumber: BluetoothGattCharacteristic? = null
    val release = timedGattRelease("Nikon", NIKON_DISCONNECT_MS) {
        val gatt = synchronized(owner) { client }
        gatt?.close()
        synchronized(owner) { client = null }
    }
    val live: Boolean get() = failure.get() == null && service != null

    suspend fun open(device: BluetoothDevice, forceLe: Boolean) = operation {
        val caller = currentCoroutineContext()
        val gatt = synchronized(owner) {
            caller.ensureActive()
            failure.get()?.let { throw it }
            device.openNikonGatt(context, this, forceLe).also { client = it }
        }
        withTimeout(30_000) { linked.await() }
        discovering()
        synchronized(owner) {
            caller.ensureActive()
            failure.get()?.let { throw it }
            if (!gatt.discoverServices()) throw BleTransportException("Android 未能启动尼康服务发现")
        }
        val status = withTimeout(20_000) { discovered.await() }
        if (status != BluetoothGatt.GATT_SUCCESS) throw BleTransportException(status, "服务发现失败", NikonGattStep.DISCOVERY)
        // Android can complete discovery with an incomplete cached service. Retry the connection, never reuse a partial profile.
        val required = listOf(nikonUuid("2000"), nikonUuid("2008"))
        service = nikonServiceIds.asSequence().mapNotNull(gatt::getService).firstOrNull { candidate ->
            required.all { candidate.getCharacteristic(it)?.getDescriptor(CCCD) != null }
        } ?: throw BleTransportException("机身没有提供完整的尼康蓝牙控制服务，请确认智能设备连接模式", step = NikonGattStep.DISCOVERY)
        modelNumber = gatt.getService(DEVICE_INFORMATION)?.getCharacteristic(MODEL_NUMBER)
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        if (synchronized(owner) { gatt !== client }) return
        if (newState == BluetoothProfile.STATE_DISCONNECTED) disconnected.complete(Unit)
        if (failure.get() != null) return
        if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
            stop(BleTransportException(status, if (linked.isCompleted) "通道断开" else "建立连接失败"))
        } else if (newState == BluetoothProfile.STATE_CONNECTED) linked.complete(Unit)
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (synchronized(owner) { gatt === client } && failure.get() == null) discovered.complete(status)
    }

    override fun onServiceChanged(gatt: BluetoothGatt) {
        if (synchronized(owner) { gatt === client } && discovered.isCompleted) {
            stop(BleTransportException("尼康服务已变化，需重新建立控制连接"))
        }
    }

    override fun changed(gatt: BluetoothGatt, item: BluetoothGattCharacteristic, value: ByteArray) {
        if (synchronized(owner) { gatt !== client } || !live) return
        when (item) {
            characteristic("2000") -> if (!indications.trySend(value.clone()).isSuccess) stop(BleTransportException("尼康认证响应队列已满"))
            characteristic("2008") -> controlPoint(value.clone())
        }
    }

    override fun received(gatt: BluetoothGatt, attribute: Any, write: Boolean, status: Int, value: ByteArray) {
        val request = synchronized(owner) {
            pending?.takeIf { client === gatt && it.target === attribute && it.write == write && failure.get() == null }
        } ?: return
        request.result.complete(Result(status, value.clone()))
    }

    private suspend fun request(target: Any, write: Boolean, submit: (BluetoothGatt) -> Boolean): Result? {
        val caller = currentCoroutineContext()
        val request = Request(target, write)
        try {
            synchronized(owner) {
                caller.ensureActive()
                failure.get()?.let { throw it }
                check(pending == null)
                pending = request
                if (!submit(checkNotNull(client))) return null
            }
            return withTimeoutOrNull(5000) { request.result.await() } ?: throw BleTransportException("等待尼康蓝牙响应超时")
        } finally {
            synchronized(owner) { if (pending === request) pending = null }
        }
    }

    suspend fun subscribe() = operation {
        subscribeNikonProfile({ characteristic(it) != null }) { id, indication ->
            val item = required(id)
            val descriptor = item.getDescriptor(CCCD) ?: return@subscribeNikonProfile null
            val value = if (indication) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            val status = request(descriptor, true) { it.submitSubscription(descriptor, value, enable = true) }?.status
                ?: throw BleTransportException("Android 未能提交尼康特征 $id 订阅", step = NikonGattStep.SUBSCRIPTION)
            Log.i("ProofTray.Bluetooth", "GATT subscribe characteristic=$id indication=$indication status=$status")
            status
        }
    }

    suspend fun authenticationStage(expected: Int) = authenticationRecord(withTimeout(5000) { indications.receive() }, expected)

    suspend fun read(id: String): ByteArray = operation { readValue(id) }

    private suspend fun readValue(id: String): ByteArray {
        val item = required(id)
        val result = request(item, false) { it.readCharacteristic(item) } ?: error("Android 未能发起尼康特征 $id 读取")
        checkNikonAttribute(NikonGattStep.ATTRIBUTE, result.status, "读取 $id")
        return result.bytes
    }

    suspend fun write(id: String, value: ByteArray, endsControlLink: Boolean = false, tolerateAttributeRejection: Boolean = false,
        allowed: () -> Boolean = { true }): Boolean = operation(requireLiveAfter = !endsControlLink) {
        if (!allowed()) return@operation false
        val status = submitWrite(id, value)
        if (tolerateAttributeRejection && isNikonAttributeRejection(status)) {
            Log.i("ProofTray.Bluetooth", "Optional pairing write rejected: characteristic=$id status=$status")
            return@operation false
        }
        checkNikonAttribute(if (id == "2000") NikonGattStep.AUTHENTICATION else NikonGattStep.ATTRIBUTE, status, "写入 $id")
        true
    }

    private suspend fun submitWrite(id: String, value: ByteArray): Int {
        val item = required(id)
        val result = request(item, true) { it.submitValue(item, value, item.writeType) }
        if (result != null) return result.status
        if (id == "2000") throw BleTransportException("Android 未能提交尼康蓝牙认证请求", step = NikonGattStep.AUTHENTICATION)
        error("Android 未能发起尼康特征 $id 写入")
    }

    private suspend fun writeValue(id: String, value: ByteArray) = checkNikonAttribute(NikonGattStep.ATTRIBUTE, submitWrite(id, value), "写入 $id")

    suspend fun syncRequestedTime(currentTime: () -> ByteArray, allowed: () -> Boolean): Boolean = operation {
        syncNikonRequestedTime(currentTime, ::readValue, ::writeValue, allowed)
    }

    suspend fun acknowledgeConnectionRequest(allowed: () -> Boolean) = operation {
        check(allowed()) { "相机传输切换已取消" }
        val control = NikonControlPoint.decode(readValue("2008")) ?: return@operation
        if (!control.connectionRequested) return@operation
        check(allowed()) { "相机传输切换已取消" }
        writeValue("2008", control.copy(connection = 0).encode())
    }

    fun readable(id: String): Boolean = ((characteristic(id)?.properties ?: 0) and BluetoothGattCharacteristic.PROPERTY_READ) != 0

    fun writable(id: String): Boolean {
        val writes = BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
        return (characteristic(id)?.properties ?: 0) and writes != 0
    }
    private fun characteristic(id: String) = if (id == "2a24") modelNumber else service?.getCharacteristic(nikonUuid(id))
    private fun required(id: String): BluetoothGattCharacteristic {
        if (service == null) throw (failure.get() ?: BleTransportException("尼康服务所属连接已结束"))
        return checkNotNull(characteristic(id)) { "相机缺少蓝牙特征 $id" }
    }

    private suspend fun <T> operation(requireLiveAfter: Boolean = true, block: suspend () -> T): T = admission.withLock {
        currentCoroutineContext().ensureActive()
        failure.get()?.let { throw it }
        try {
            block().also { if (requireLiveAfter) failure.get()?.let { cause -> throw cause } }
        } catch (error: Exception) {
            failure.get()?.let { throw it }
            // An outstanding ATT request cannot be cancelled separately. Never reuse its callback for the next request.
            if (error is CancellationException || error is BleTransportException || error is SecurityException) stop(error)
            throw error
        }
    }

    fun stop(cause: Exception = CancellationException("蓝牙连接操作已取消")) {
        if (!failure.compareAndSet(null, cause)) return
        indications.close(cause)
        linked.completeExceptionally(cause)
        discovered.completeExceptionally(cause)
        val gatt = synchronized(owner) {
            pending?.result?.completeExceptionally(cause)
            client
        }
        release.begin { finished ->
            ended(cause)
            if (gatt == null || disconnected.isCompleted) finished()
            else {
                gatt.disconnect()
                disconnected.invokeOnCompletion { finished() }
            }
        }
    }

    private companion object {
        val DEVICE_INFORMATION: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
        val MODEL_NUMBER: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
    }
}
