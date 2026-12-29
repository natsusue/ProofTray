package org.prooftray.app.camera.sony

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.camera.BleCamera
import org.prooftray.app.camera.CameraConnection
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.GattFailure
import org.prooftray.app.camera.canScanCameras

@SuppressLint("MissingPermission")
internal class SonyControl(private val context: Context, private val deviceForAddress: (String) -> BluetoothDevice,
    reports: SonyReports, private val report: (Boolean, Boolean, Boolean) -> Unit) {
    private var current: SonyBleSession? = null
    private var retiring: SonyBleSession? = null
    private var generation = 0
    private val connections = Mutex()
    private data class SeenCamera(val address: String, val report: SonyControlData.Advertisement, val time: Long)
    @Volatile private var seen: SeenCamera? = null
    val standbyAllowed = reports.standbyAllowed
    val canScan: Boolean get() = canScanCameras(context)
    private val locationRevision = reports.locationRevision

    suspend fun pair(target: BleCamera, restoreOnly: Boolean, progress: (String) -> Unit): String {
        val device = deviceForAddress(target.address)
        rememberAdvertisement(device, SonyControlData.Advertisement(target.sonyPowered, target.sonyBackgroundTransfer))
        check(!restoreOnly || device.bondState != BluetoothDevice.BOND_NONE) { "系统配对已移除，请重新配对这台相机" }
        check(target.pairingAvailable || device.bondState == BluetoothDevice.BOND_BONDED) { "请在机身打开「智能手机连接」，再选择这台相机" }
        val systemPairing = usesSonySystemPairing(Build.VERSION.SDK_INT, Build.MANUFACTURER)
        if (!systemPairing && device.bondState == BluetoothDevice.BOND_NONE) {
            progress("正在准备手机蓝牙发现")
            val adapter = requireNotNull(context.getSystemService(BluetoothManager::class.java).adapter) { "手机不支持蓝牙" }
            awaitSonyDiscoveryGrace(context, adapter)
        }
        progress("正在连接所选机身的蓝牙")
        val link = session(device, forPairing = true)
        val bonded = device.bondState == BluetoothDevice.BOND_BONDED
        var confirmed = false
        try {
            link.confirmPairing(device, systemPairing, restoreOnly, progress)
            confirmed = true
            progress("正在确认机身的蓝牙控制服务")
            return link.confirmControl(device)
        } catch (error: SonyBluetoothFailure) {
            val newBond = !bonded && device.bondState != BluetoothDevice.BOND_NONE
            if (!canReconnectSonyPairing(error.gattStatus, confirmed, newBond)) throw error
            if (!confirmed && device.bondState != BluetoothDevice.BOND_BONDED) {
                sonyBluetoothStage("等待系统配对确认", link.pairingTimeLeft) {
                    awaitSonyBond(context, device, requestBond = false)
                }
            }
        }
        // A newly bonded camera can replace its service table. Reopen control once without repeating pairing.
        progress("系统已配对，正在重新连接这台机身的蓝牙控制服务")
        link.close()
        return session(device).confirmControl(device)
    }

    suspend fun transfer(address: String, cameraSelection: Boolean = false): SonyBleSession {
        val device = deviceForAddress(address)
        check(device.bondState == BluetoothDevice.BOND_BONDED) { "索尼系统配对已移除，请重新配对这台相机" }
        return session(device).also { if (!cameraSelection) it.checkImportAvailable() }
    }

    fun rememberAdvertisement(device: BluetoothDevice, advertisement: SonyControlData.Advertisement) {
        // Each valid advertisement replaces the previous capability report, including a missing background-transfer flag.
        seen = SeenCamera(device.address, advertisement, SystemClock.elapsedRealtime())
    }

    suspend fun standby(device: BluetoothDevice, allowed: () -> Boolean) {
        session(device, allowed = { standbyAllowed.value && allowed() && device.bondState == BluetoothDevice.BOND_BONDED })
    }

    suspend fun resumeNotifications(address: String): Boolean = connections.withLock {
        val link = synchronized(this) {
            current?.takeIf { it.bluetoothDevice?.address.equals(address, true) && it.controlReady }
        } ?: return@withLock false
        link.resumeNotifications()
    }

    suspend fun location(address: String): SonyBleSession {
        val device = deviceForAddress(address)
        check(device.bondState == BluetoothDevice.BOND_BONDED) { "请先在手机和机身确认索尼配对" }
        val session = session(device)
        check(session.supportsLocation) { "此机身未提供蓝牙位置关联服务" }
        return session
    }

    @Synchronized fun isCurrent(session: SonyBleSession): Boolean = current === session && session.controlReady

    private suspend fun session(
        device: BluetoothDevice, forPairing: Boolean = false, allowed: () -> Boolean = { true }
    ): SonyBleSession = connections.withLock {
        val caller = currentCoroutineContext()
        val (token, previous) = synchronized(this) {
            caller.ensureActive()
            if (!allowed()) throw CancellationException("索尼蓝牙待机目标已变化")
            current?.takeIf { it.controlReady && it.bluetoothDevice == device }?.let { return@withLock it }
            generation to detach()
        }
        // A cancelled waiter must leave the release visible to the next caller, including a pairing-to-control switch.
        previous?.close()
        previous?.awaitRelease()
        val session = synchronized(this) {
            caller.ensureActive()
            if (generation != token || !allowed()) throw CancellationException("索尼蓝牙连接已取消或目标已变化")
            retiring = null
            val report = seen?.takeIf { it.address == device.address && SystemClock.elapsedRealtime() - it.time in 0..30_000L }?.report
            val next = SonyBleSession(context, forPairing, report, ::controlState) { locationRevision.update { it + 1 } }
            current = next
            next
        }
        try {
            caller.ensureActive()
            session.open(device)
            if (!forPairing) session.confirmControl(device)
            synchronized(this) { check(current === session) { "索尼蓝牙连接已更换" } }
        } catch (failure: Exception) {
            synchronized(this) { if (current === session) detach() }
            session.close()
            throw failure
        }
        session
    }

    @Synchronized private fun controlState(session: SonyBleSession, ready: Boolean) {
        if (current !== session) return
        val confirmed = ready && session.controlReady
        report(confirmed, confirmed && session.transferReady, confirmed && session.transferObserved)
    }

    private fun detach(): SonyBleSession? {
        val previous = current ?: return retiring
        current = null
        retiring = previous
        report(false, false, false)
        return previous
    }

    suspend fun awaitIdle() {
        connections.withLock { synchronized(this) { retiring }?.awaitRelease() }
    }

    fun close(allowed: () -> Boolean = { true }) {
        val old = synchronized(this) {
            if (!allowed()) return
            generation++
            seen = null
            detach()
        }
        old?.close()
    }
}

/** Foreground control session for the camera selected by the user. */
@SuppressLint("MissingPermission")
internal class SonyBleSession(
    private val context: Context, private val forPairing: Boolean, advertisement: SonyControlData.Advertisement?,
    private val report: (SonyBleSession, Boolean) -> Unit, locationChanged: () -> Unit
) {
    @Volatile private var control: BluetoothGattService? = null
    @Volatile private var pairing: BluetoothGattService? = null
    @Volatile private var verified: Pair<BluetoothGattService, String>? = null
    @Volatile private var functions: Pair<BluetoothGattService, Set<Int>?>? = null
    @Volatile private var location: BluetoothGattService? = null
    private val wifiManager = context.applicationContext.getSystemService(WifiManager::class.java)
    private val hotspotRequests = Mutex()
    private var hotspotStatus: SonyHotspotStatus? = null
    private val cameraInfo = mutableMapOf<Int, ByteArray>()
    @Volatile var transferReady = false
        private set
    @Volatile var transferObserved = false
        private set
    @Volatile private var needs5GHz = false
    @Volatile private var transferUnsupported = false
    private var cameraStatus = SonyControlData.CameraStatus()
    @Volatile private var wifiSubscribed = false
    @Volatile private var lanConfirmation: CompletableDeferred<Boolean>? = null
    private val backgroundTransfer = advertisement?.backgroundTransfer == true
    private val client = SonyGattClient(context, forPairing, advertisement?.powered, ::bindServices, ::onServicesInvalidated)
    @Volatile var bluetoothDevice: BluetoothDevice? = null
        private set
    val live: Boolean get() = client.ready
    val pairingTimeLeft: Long get() = if (controlReady) 30_000L else client.pairingTimeLeft
    private val verifiedControl: Boolean get() = verified?.let { it.first === control } == true
    val controlReady: Boolean get() = live && verifiedControl
    val supportsLocation: Boolean get() = listOf(SonyLocationProtocol.STATUS, SonyLocationProtocol.LOCATION,
        SonyLocationProtocol.CAPABILITIES, SonyLocationProtocol.LOCK, SonyLocationProtocol.ENABLE,
        SonyLocationProtocol.TIME_SETTING, SonyLocationProtocol.AREA_SETTING).all { location.find(it) != null }
    val locationSync = SonyLocationSession(object : SonyLocationTransport {
        override val live: Boolean get() = this@SonyBleSession.live
        override suspend fun read(id: Int): ByteArray = this@SonyBleSession.read(requiredLocation(id))
        override suspend fun write(id: Int, value: ByteArray, allowed: () -> Boolean) {
            try { this@SonyBleSession.write(requiredLocation(id), value, allowed = allowed) }
            catch (error: SonyBluetoothFailure) {
                if (id != SonyLocationProtocol.LOCK || !value.contentEquals(byteArrayOf(1))) throw error
                val message = when (error.gattStatus) {
                    0x9d -> "机身暂不允许位置关联，请检查机身设置"
                    0x9f -> "位置关联正由其他设备使用，请先关闭其他手机或 Creators’ App 的位置关联"
                    else -> throw error
                }
                throw IllegalStateException(message, error)
            }
        }
        override suspend fun observe(callback: ((ByteArray) -> Unit)?) {
            client.observe(requiredLocation(SonyLocationProtocol.STATUS), "设置位置状态通知（DD01）", 8000, callback)
        }
        override fun close() = this@SonyBleSession.close()
    }, SystemClock::elapsedRealtimeNanos, locationChanged)

    private fun bindServices(gatt: BluetoothGatt): Boolean {
        control = gatt.getService(SonyControlData.controlService)
        pairing = gatt.getService(SonyControlData.pairingService)
        location = gatt.getService(SonyLocationProtocol.service)
        return control != null || (forPairing && pairing.find(0xee01) != null)
    }

    @Synchronized private fun onServicesInvalidated(reason: Exception) {
        verified = null; control = null; pairing = null; location = null; functions = null
        wifiSubscribed = false
        cameraInfo.clear()
        transferReady = false
        transferObserved = false
        transferUnsupported = false
        needs5GHz = false
        cameraStatus = SonyControlData.CameraStatus()
        hotspotStatus?.failed(reason)
        lanConfirmation?.completeExceptionally(reason)
        report(this, false)
    }

    fun close() = client.close()
    suspend fun awaitRelease() = client.awaitRelease()

    suspend fun open(device: BluetoothDevice) {
        bluetoothDevice = device
        client.open(device)
    }

    suspend fun confirmPairing(device: BluetoothDevice, systemPairing: Boolean, restoreOnly: Boolean, progress: (String) -> Unit) {
        // Discovery, EE03, EE04 and the bond confirmation consume the same post-MTU pairing window.
        sonyBluetoothStage("确认索尼机身配对", pairingTimeLeft) {
            if (device.bondState == BluetoothDevice.BOND_BONDING) {
                progress("正在等待已有的系统配对请求完成")
                awaitSonyBond(context, device, requestBond = false)
            }
            val bonded = device.bondState == BluetoothDevice.BOND_BONDED
            if (bonded) progress("正在核对已有配对")
            check(!restoreOnly || bonded) { "系统配对未确认，请核对这台相机的配对状态" }
            if (!bonded || (!restoreOnly && !systemPairing && !acceptsExistingBond())) pair(device, systemPairing, progress)
        }
    }

    private suspend fun acceptsExistingBond(): Boolean {
        if (control == null) return false
        return try {
            if (!supportsFunction(SonyControlData.SSH_INFO, 0xcc17)) return false
            // A successful protected read confirms access even if Wi-Fi authentication is still initializing.
            read(required(0xcc17), 30_000)
            true
        } catch (error: SonyBluetoothFailure) {
            if (!live || !error.attributeRejected) throw error
            false
        }
    }

    suspend fun confirmControl(device: BluetoothDevice): String {
        check(device.bondState == BluetoothDevice.BOND_BONDED) { "手机与这台机身的系统配对尚未确认" }
        val service = control ?: throw sonyGattFailure("读取机身控制服务", GattFailure.MISSING_ATTRIBUTE)
        verified?.takeIf { live && it.first === service }?.let { return it.second }
        val model = readDeviceInfo()
        observeInfo(0xcc03)
        if (supportsFunction(SonyControlData.MEDIA_INFO, 0xcc0f)) observeInfo(0xcc0f)
        if (supportsFunction(SonyControlData.BATTERY_INFO, 0xcc10)) observeInfo(0xcc10)
        if (supportsFunction(SonyControlData.LENS_INFO, 0xcca6)) observeInfo(0xcca6, initial = false)
        observeCameraStatus()
        verified = service to model
        if (!live || !verifiedControl || device.bondState != BluetoothDevice.BOND_BONDED) {
            throw sonyGattFailure("确认蓝牙控制连接", GattFailure.DISCONNECTED)
        }
        report(this, true)
        return model
    }

    private suspend fun readDeviceInfo(): String = sonyBluetoothStage("读取索尼机身信息") {
        check(read(required(0xcc0a), 30_000).isNotEmpty()) { "机身返回的固件信息为空（CC0A）" }
        val model = read(required(0xcc0b), 30_000).toString(Charsets.US_ASCII).trimEnd('\u0000').trim()
        check(model.isNotBlank()) { "机身返回的型号为空（CC0B）" }
        deviceField(0xcca7)?.let { recordInfo(0xcca7, it, true) }
        if (supportsFunction(SonyControlData.WIFI_BAND, 0xccab)) {
            needs5GHz = deviceField(0xccab)?.let(SonyControlData::requires5GHz) == true
        }
        model
    }

    private suspend fun deviceField(id: Int): ByteArray? {
        val field = control.find(id)?.takeIf { it.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0 } ?: return null
        return try { read(field, 30_000) }
        catch (failure: SonyBluetoothFailure) {
            // Legacy cameras may omit a read. A reply with an ATT error still terminates the device-info stage.
            if (!live || failure.gattStatus != GattFailure.NOT_STARTED) throw failure
            null
        }
    }

    private suspend fun readFunctions(): Set<Int>? {
        val service = control ?: throw sonyGattFailure("读取机身控制服务", GattFailure.MISSING_ATTRIBUTE)
        functions?.takeIf { it.first === service }?.let { return it.second }
        val supported = deviceField(0xcc0d)?.let(SonyControlData::supportedFunctions)
        if (control !== service) throw sonyGattFailure("读取机身功能列表（CC0D）", GattFailure.DISCONNECTED)
        functions = service to supported
        return supported
    }

    private suspend fun supportsFunction(feature: Int, legacyCharacteristic: Int): Boolean =
        readFunctions()?.contains(feature) ?: (control.find(legacyCharacteristic) != null)

    private suspend fun pair(device: BluetoothDevice, systemPairing: Boolean, progress: (String) -> Unit) {
        val command = requireNotNull(pairing.find(0xee01)) { "未发现索尼配对服务，请在机身打开「智能手机连接」并保持在等待连接画面" }
        val status = pairing.find(0xee03)
        val notify = status != null && status.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
        val accepted = AtomicBoolean()
        val rejection = CompletableDeferred<SonyBluetoothFailure>()
        var subscribed = false
        try {
            if (status != null && (notify || status.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0)) {
                progress("正在订阅机身配对进度")
                subscribed = optionalPairingRequest {
                    client.observe(status, "订阅机身配对进度（EE03）", 30_000) { data ->
                        val reply = SonyControlData.pairResult(data) ?: return@observe
                        if (reply.failure == null) accepted.set(true)
                        else rejection.complete(SonyBluetoothFailure(reply.failure, reply.diagnostic))
                    }
                }
            }
            pairing.find(0xee04)?.takeIf { it.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0 }?.let { info ->
                progress("正在读取机身配对信息")
                optionalPairingRequest { read(info, 30_000) }
            }
            supervisorScope {
                val confirmation = async(start = CoroutineStart.LAZY) {
                    awaitSonyBond(context, device, systemPairing) {
                        if (!systemPairing) {
                            progress("正在发送配对请求，请在手机和机身上确认")
                            try { write(command, byteArrayOf(6, 8, 1, 0, 0, 0, 0), 30_000) }
                            catch (error: SonyBluetoothFailure) {
                                if (error.gattStatus != GattFailure.DISCONNECTED || !accepted.get()) throw error
                            }
                        }
                        progress("正在等待系统配对，请核对手机和机身的提示")
                    }
                }
                try {
                    select<Unit> {
                        rejection.onAwait { throw it }
                        confirmation.onAwait { }
                    }
                }
                finally { confirmation.cancel() }
            }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (rejection.isCompleted) throw rejection.await()
            throw error
        } finally {
            if (subscribed && status != null) stopObserving(status)
        }
        // A bond may win select just before a refusal arrives. EE03 denial also overrides an earlier positive indication.
        if (rejection.isCompleted) throw rejection.await()
    }

    private suspend fun optionalPairingRequest(block: suspend () -> Unit): Boolean = try { block(); true }
        catch (error: SonyBluetoothFailure) {
            currentCoroutineContext().ensureActive()
            if (!live || (!error.attributeRejected && error.gattStatus != GattFailure.NOT_STARTED)) throw error
            Log.i("ProofTray.Bluetooth", "Optional Sony pairing request skipped: ${error.diagnostic}")
            false
        }

    private suspend fun optionalInfo(id: Int): ByteArray? {
        val field = control.find(id)?.takeIf { it.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0 } ?: return null
        return try { read(field, 15_000) }
        catch (failure: SonyBluetoothFailure) { if (!live) throw failure else null }
    }

    /** Re-subscribe on the verified control link only. No discovery or paired-device changes are performed here. */
    suspend fun resumeNotifications(): Boolean {
        if (transferObserved || !controlReady || transferUnsupported) return false
        val field = control.find(0xcc03) ?: return false
        if (field.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) == 0) return false
        observeInfo(0xcc03)
        if (controlReady) report(this, true)
        return !transferObserved && !transferUnsupported && controlReady
    }

    /** Each optional characteristic gets one initial read after its subscription, with newer notifications taking priority. */
    private suspend fun observeInfo(id: Int, initial: Boolean = true) {
        val field = control.find(id) ?: return
        if (field.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) == 0) return
        suspend fun subscribe() {
            client.observe(field, "订阅${field.displayName()}", 15_000) { bytes -> recordInfo(id, bytes, false) }
        }
        try {
            sonyBluetoothStage("订阅${field.displayName()}", 15_000) {
                try { subscribe() }
                catch (failure: SonyBluetoothFailure) {
                    if (id != 0xcc03 || failure.attributeRejected || !live) throw failure
                    delay(300)
                    if (!live || control.find(id) !== field) throw failure
                    subscribe()
                }
                if (id == 0xcc03) transferObserved = true
                if (initial) optionalInfo(id)?.let { recordInfo(id, it, true) }
            }
        } catch (failure: SonyBluetoothFailure) {
            if (!live) throw failure
            if (id == 0xcc03 && failure.attributeRejected) transferUnsupported = true
            Log.i("ProofTray.Bluetooth", "Sony optional notification unavailable: ${failure.diagnostic}")
        }
    }

    @Synchronized private fun recordInfo(id: Int, bytes: ByteArray, initial: Boolean) {
        if (!live || (initial && id in cameraInfo)) return
        cameraInfo[id] = bytes
        if (id == 0xcc03) {
            transferReady = SonyControlData.pushReady(bytes) ?: return
            if (controlReady) report(this, true)
        }
    }

    @Synchronized private fun hasWifiStatus(): Boolean = wifiSubscribed && cameraStatus.wifi != null

    private suspend fun observeCameraStatus(forHotspot: Boolean = false) {
        val status = control.find(0xcc09) ?: return
        try {
            sonyBluetoothStage("订阅并读取机身状态（CC09）") {
                if (!wifiSubscribed) {
                    client.observe(status, "订阅机身状态（CC09）", 30_000) { data ->
                        updateStatus(SonyControlData.cameraStatus(data))
                    }
                    synchronized(this) { wifiSubscribed = live && control.find(0xcc09) === status }
                }
                if (status.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) {
                    updateStatus(SonyControlData.cameraStatus(read(status, 30_000)), initial = true)
                }
            }
        } catch (error: SonyBluetoothFailure) {
            if (!live || (forHotspot && !hasWifiStatus())) throw error
            Log.i("ProofTray.Bluetooth", "Sony camera status unavailable: ${error.diagnostic}")
        }
    }

    @Synchronized private fun updateStatus(status: SonyControlData.CameraStatus, initial: Boolean = false) {
        if (!live) return
        // A notification can arrive before the initial read completes. Merge independently reported fields by age.
        cameraStatus = if (initial) status.merge(cameraStatus) else cameraStatus.merge(status)
        if (!initial) status.wifi?.let { hotspotStatus?.notified(it) }
    }

    @Synchronized fun checkImportAvailable() {
        if (!cameraStatus.permitsImport(backgroundTransfer)) {
            val mode = if (backgroundTransfer) "后台传输" else "照片传输"
            throw SonyBluetoothFailure("机身当前未允许$mode，请确认机身状态和智能手机连接设置", "索尼机身状态（CC09）· $mode 暂不可用")
        }
    }

    suspend fun networkSsid(): String? {
        if (!supportsFunction(SonyControlData.ACCESS_POINT, 0xcca1)) return null
        val network = control.find(0xcca1) ?: return null
        return try { SonyControlData.networkSsid(read(network, 30_000)) }
        catch (error: SonyBluetoothFailure) { if (!live) throw error else null }
    }

    suspend fun prepareLan(): SonyLanResult = hotspotRequests.withLock {
        val unsupported = SonyLanResult.Unsupported
        if (!supportsFunction(SonyControlData.SMARTPHONE_CONTROL, 0xcca3)) return@withLock unsupported
        val command = control.find(0xcca3) ?: return@withLock unsupported
        val status = control.find(0xcc0e) ?: return@withLock unsupported
        val id = control.find(0xcca2) ?: return@withLock unsupported
        val result = CompletableDeferred<Boolean>()
        lanConfirmation = result
        var subscribed = false
        try {
            val accepted = withTimeoutOrNull(30_000) {
                client.observe(status, "订阅机身控制结果（CC0E）", 30_000) { data ->
                    SonyControlData.smartphoneControlResult(data)?.let(result::complete)
                }
                subscribed = true
                write(command, byteArrayOf(3, 0, 0, 1), 30_000)
                result.await()
            }
            if (accepted == false) return@withLock SonyLanResult.Rejected
            if (accepted == null) return@withLock SonyLanResult.Timeout
        } finally {
            lanConfirmation = null
            if (subscribed) stopObserving(status)
        }
        val bytes = read(id, 30_000)
        if (bytes.size != 16) return@withLock SonyLanResult.InvalidIdentity
        val identity = ByteBuffer.wrap(bytes).let { UUID(it.long, it.long) }
        if (!identity.isSonyDeviceId()) return@withLock SonyLanResult.InvalidIdentity
        SonyLanResult.Accepted(identity)
    }

    private fun pairedDevice(): BluetoothDevice {
        val device = checkNotNull(bluetoothDevice)
        check(live && device.bondState == BluetoothDevice.BOND_BONDED) { "索尼蓝牙连接已结束，请重新连接" }
        return device
    }

    suspend fun connection(manual: CameraConnection): CameraConnection =
        manual.copy(sonyAccess = access(pairedDevice()), make = CameraMake.SONY)

    suspend fun cameraHotspot(): SonyHotspot {
        val device = pairedDevice()
        val hotspot = hotspot()
        val credentials = access(device)
        check(wifiManager?.is5GHzBandSupported != false || !needs5GHz) { "手机不支持机身当前的 5 GHz 热点，请在机身选择 2.4 GHz" }
        return SonyHotspot(hotspot.connection.copy(sonyAccess = credentials), hotspot.startedHere)
    }

    private suspend fun access(device: BluetoothDevice): SonyAccess? =
        if (supportsFunction(SonyControlData.SSH_INFO, 0xcc17)) readAccess(device) else null

    private suspend fun readAccess(device: BluetoothDevice): SonyAccess? {
        check(device.bondState == BluetoothDevice.BOND_BONDED) { "索尼系统配对已移除，请重新配对这台相机" }
        return SonyControlData.access(read(required(0xcc17), 30_000))
    }

    private suspend fun hotspot(): SonyHotspot = hotspotRequests.withLock {
        // A valid notification can supply a missing snapshot. Otherwise retry only the missing step once.
        if (!hasWifiStatus()) observeCameraStatus(forHotspot = true)
        check(hasWifiStatus()) { "未能取得索尼机身的 Wi-Fi 状态（CC09），请检查机身连接设置并重新连接" }
        val watch = SonyHotspotStatus()
        synchronized(this) {
            check(live) { "索尼蓝牙连接已结束" }
            watch.read(cameraStatus.wifi, watch.revision())
            hotspotStatus = watch
        }
        try {
            watch.guard {
                val startedHere = startHotspot(watch)
                watch.beginInfo()
                withTimeoutOrNull(15_000) {
                    val ssid = wifiText(0xcc06)
                    val passphrase = wifiText(0xcc07)
                    val bssid = control.find(0xcc0c)?.takeIf { it.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0 }?.let {
                        try { SonyControlData.bssid(read(it, 15_000)) }
                        catch (failure: SonyBluetoothFailure) {
                            if (failure.gattStatus != GattFailure.NOT_STARTED || !live) throw failure
                            null // Android could not start the optional read. A returned ATT error still ends the exchange.
                        }
                    }
                    SonyHotspot(CameraConnection(ssid = ssid, password = passphrase, make = CameraMake.SONY, bssid = bssid), startedHere)
                } ?: throw IOException("读取索尼热点参数超时（CC06/CC07/CC0C）")
            }
        } finally {
            synchronized(this) { hotspotStatus = null }
            watch.close()
        }
    }

    private suspend fun startHotspot(watch: SonyHotspotStatus): Boolean = withTimeoutOrNull(30_000) {
        watch.startAndWait { write(required(0xcc08), byteArrayOf(1), 30_000) }
    } ?: throw IOException("等待机身开启 Wi-Fi 超时，请检查机身连接状态")

    private suspend fun wifiText(id: Int): String {
        val characteristic = required(id)
        val text = SonyControlData.wifiText(read(characteristic, 15_000))
        check(text.isNotEmpty()) { "${characteristic.displayName()}为空" }
        return text
    }

    private fun required(id: Int) = control.find(id) ?: throw sonyGattFailure("查找机身特征（${id.toString(16).uppercase()}）",
        GattFailure.MISSING_ATTRIBUTE)
    private fun requiredLocation(id: Int) = requireNotNull(location.find(id)) { "机身位置关联服务已失效" }

    private fun BluetoothGattService?.find(id: Int): BluetoothGattCharacteristic? =
        this?.characteristics?.firstOrNull { (it.uuid.mostSignificantBits ushr 32) == id.toLong() }

    private fun BluetoothGattCharacteristic.displayName(): String {
        val id = (uuid.mostSignificantBits ushr 32).toInt()
        val name = when (id) {
            0xee01 -> "机身配对请求"
            0xee04 -> "机身配对信息"
            0xcc03 -> "机身选片状态"
            0xcc0f -> "存储卡信息"
            0xcc10 -> "电池信息"
            0xcca6 -> "镜头信息"
            0xcca7 -> "机身标识"
            0xcc06 -> "机身热点名称"
            0xcc07 -> "机身热点密码"
            0xcc08 -> "机身热点开关"
            0xcc09 -> "机身热点状态"
            0xcc0a -> "机身固件信息"
            0xcc0b -> "机身型号"
            0xcc0d -> "机身功能列表"
            0xcc0e -> "机身控制结果"
            0xcc17 -> "机身访问认证信息"
            0xcca1 -> "机身网络设置"
            0xcca2 -> "机身网络标识"
            0xcca3 -> "智能手机控制"
            0xccab -> "热点频段"
            else -> "蓝牙特征"
        }
        return "$name（${id.toString(16).uppercase()}）"
    }

    private suspend fun read(characteristic: BluetoothGattCharacteristic, timeout: Long = 8000): ByteArray =
        client.read(characteristic, "读取${characteristic.displayName()}", timeout)

    private suspend fun write(
        characteristic: BluetoothGattCharacteristic, value: ByteArray, timeout: Long = 8000, allowed: () -> Boolean = { true }
    ) {
        client.write(characteristic, value, "写入${characteristic.displayName()}", timeout, allowed)
    }

    private suspend fun stopObserving(item: BluetoothGattCharacteristic) {
        if (live) withContext(NonCancellable) {
            try { client.observe(item, "结束${item.displayName()}通知", 6000, null) }
            catch (failure: SonyBluetoothFailure) { Log.i("ProofTray.Bluetooth", failure.diagnostic) }
        }
    }
}

internal class SonyHotspot(val connection: CameraConnection, val startedHere: Boolean)

internal sealed interface SonyLanResult {
    class Accepted(val id: UUID) : SonyLanResult
    data object Rejected : SonyLanResult
    data object Timeout : SonyLanResult
    data object InvalidIdentity : SonyLanResult
    data object Unsupported : SonyLanResult
}
