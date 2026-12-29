package org.prooftray.app.camera.nikon

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.camera.BleCamera
import org.prooftray.app.camera.BleState
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraPrompt
import org.prooftray.app.camera.CameraScanFailed
import org.prooftray.app.camera.cameraBluetoothName
import org.prooftray.app.camera.cameraSerial
import org.prooftray.app.camera.cameraSerialMatches
import org.prooftray.app.data.AppSettingsRepository
import org.prooftray.app.domain.AppSettings
import org.prooftray.app.domain.SavedCamera

/** BLE verifies the body. A confirmed BR/EDR registration remains usable even when the control link must return later. */
@SuppressLint("MissingPermission")
internal class BluetoothPairingCoordinator(
    private val context: Context, private val scope: CoroutineScope, private val ble: NikonBle, private val settings: AppSettingsRepository,
    private val beforeConnect: suspend () -> Unit
) {
    private data class VerifiedControl(val address: String, val name: String, val serial: String?, val wifiSupported: Boolean?)

    private data class Event(val device: BluetoothDevice? = null, val bond: Int? = null, val discoveryFinished: Boolean = false)
    private val adapter = context.getSystemService(BluetoothManager::class.java).adapter
    private var job: Deferred<Unit>? = null
    @Volatile private var generation = 0

    @Synchronized
    fun connect(camera: BleCamera, known: SavedCamera?, rediscover: Boolean = false, initializePairing: Boolean = true,
        confirmRepair: (suspend (CameraPrompt, String) -> Unit)? = null, onFailure: (Exception) -> Unit = {}): Deferred<Unit> {
        val previous = job
        previous?.cancel()
        val token = ++generation
        ble.pairingStatus("正在连接并检查系统配对", active = true, paired = false)
        ble.disconnect()
        job = scope.async {
            var pairedAddress = ""
            var savedBond: SavedCamera? = null
            fun progress(message: String) {
                synchronized(this@BluetoothPairingCoordinator) {
                    if (generation != token) throw CancellationException("相机选择已变化")
                    ble.pairingStatus(message, true, pairedAddress.isNotBlank(), pairedAddress)
                }
                Log.i("ProofTray.Bluetooth", "pairing: $message")
            }
            try {
                previous?.join()
                beforeConnect()
                val saved = settings.state.value
                val expectedSerial = cameraSerial(known?.serial.orEmpty())
                val verified = identify(camera, known, initializePairing, rediscover, expectedSerial, ::progress)
                val control = verified.connectedAddress
                currentCoroutineContext().ensureActive()
                val names = setOf(verified.cameraName, verified.serverName).filter(String::isNotBlank).toMutableSet()
                val serial = cameraSerial(verified.serialNumber)
                val initial = VerifiedControl(control, verified.cameraName.ifBlank { verified.serverName }, serial ?: expectedSerial,
                    ble.wifiSupport(control))
                val serialVerified = expectedSerial != null && serial != null && cameraSerialMatches(expectedSerial, serial)
                val (chosen, existing, otherClassic) = resolveBond(saved, camera, known, names, serial, initializePairing,
                    repairVerified = confirmRepair != null && serialVerified)
                pairedAddress = existing?.address.orEmpty()
                val atHandoff = if (initializeCameraPairing(initializePairing, existing != null)) {
                    if (known != null) ble.prepareSystemPairing(saved.pairingTimeSync).takeIf(String::isNotBlank)?.let(names::add)
                    // A transfer request may have arrived after identification but before the control channel was released.
                    ble.disconnectForHandoff(control) ?: verified
                } else verified
                val paired = if (confirmRepair != null && existing != null && known != null) {
                    check(existing.address.equals(known.transferAddress, true) && existing.address !in otherClassic) {
                        "系统传图设备与已保存的机身地址不一致，请先核对设备"
                    }
                    check(control.equals(known.controlAddress, true) || serialVerified) {
                        "无法确认变更地址后的机身身份，已保留系统配对"
                    }
                    progress("等待确认重建系统蓝牙配对")
                    resetNikonBond(context, adapter, existing, confirm = { prompt, target ->
                        confirmRepair(prompt, target)
                        pairedAddress = ""
                        progress("正在等待解除旧蓝牙配对")
                    }) {
                        val selected = settings.state.value.selectedCamera
                        generation == token && selected != null && selected.id == known.id && selected.transferAddress.equals(existing.address, true)
                    }
                    progress("旧配对已解除，请在手机和机身上核对新的配对码")
                    awaitSystemPairing(names, existing, otherClassic, ::progress)
                } else existing ?: run {
                    check(chosen != null || names.isNotEmpty()) { "未读到相机名称，无法关联系统配对设备" }
                    // Complete the application exchange before leaving BLE and searching for the camera's classic address.
                    progress("身份验证已完成，正在搜索对应的系统配对设备")
                    awaitSystemPairing(names, chosen, otherClassic, ::progress)
                }
                currentCoroutineContext().ensureActive()
                // The broadcast can arrive just before Android publishes the replacement device in bondedDevices.
                val published = withTimeoutOrNull(2100) {
                    while (paired.bondState != BluetoothDevice.BOND_BONDED || paired !in adapter.bondedDevices) delay(100)
                    true
                }
                check(published == true) { "系统尚未确认相机配对成功" }
                pairedAddress = paired.address
                // Commit the verified pair before a second radio search can time out. A bond never implies a live GATT.
                if (initializePairing) {
                    val caller = currentCoroutineContext()
                    val needsControl = needsNikonControlAfterBond(atHandoff, settings.state.value)
                    synchronized(this@BluetoothPairingCoordinator) {
                        caller.ensureActive()
                        if (generation != token) throw CancellationException("相机选择已变化")
                        ble.requireSystemBond(paired.address)
                        saveControl(initial, paired.address, known?.id)
                        savedBond = checkNotNull(settings.state.value.selectedCamera?.takeIf {
                            it.make == CameraMake.NIKON && it.controlAddress == control && it.transferAddress == paired.address
                        }) { "所选相机已更换" }
                        if (!needsControl) {
                            ble.pairingStatus("系统配对已保存，需要传图时将恢复蓝牙控制", false, true, paired.address)
                            return@async
                        }
                    }
                }
                val owner = savedBond ?: known
                val active = if (ble.state.value.authenticated && ble.state.value.connectedAddress == control) initial else {
                    progress("系统配对已完成，正在重新发现 BLE 控制地址")
                    restoreControl(initial, names + paired.name.orEmpty(), owner, known != null && !initializePairing, ::progress)
                }
                currentCoroutineContext().ensureActive()
                synchronized(this@BluetoothPairingCoordinator) {
                    if (generation != token) throw CancellationException("相机选择已变化")
                    if (savedBond != null) check(settings.state.value.selectedCameraId == owner?.id) { "所选相机已更换" }
                    ble.requireSystemBond(paired.address)
                    ble.completePairing(active.address, paired.address) {
                        if (savedBond == null || active != initial) saveControl(active, paired.address, owner?.id)
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException && !currentCoroutineContext().isActive) throw error
                Log.w("ProofTray.Bluetooth", "pairing sequence failed", error)
                val prefix = if (pairedAddress.isBlank()) "配对未完成" else "系统已配对，控制连接未完成"
                synchronized(this@BluetoothPairingCoordinator) {
                    if (generation == token) {
                        // Record a failed automatic reconnect before the pairing flag wakes the standby collector.
                        onFailure(error)
                        ble.disconnect()
                        val reason = if (error is TimeoutCancellationException) "等待机身或系统配对确认超时" else error.message
                        ble.pairingStatus("$prefix：${reason ?: "请重新尝试"}", false, pairedAddress.isNotBlank(), pairedAddress)
                    }
                }
                val savedId = savedBond?.id
                if (savedId != null && savedId == settings.state.value.selectedCameraId &&
                    (retryableBleFailure(error) || error is CameraScanFailed)) return@async
                if (error is TimeoutCancellationException) throw BleTransportException("等待机身或系统配对确认超时", retryable = false)
                throw error
            }
        }
        return checkNotNull(job)
    }

    private fun saveControl(control: VerifiedControl, classic: String, knownId: String?) {
        settings.savePairedCamera(CameraMake.NIKON, control.name, control.address, classic, control.serial.orEmpty(), knownId, control.wifiSupported)
    }

    // Fresh pairing can precede the first advertisement carrying this phone's client ID.
    private suspend fun restoreControl(
        initial: VerifiedControl, names: Set<String>, owner: SavedCamera?, registered: Boolean, progress: (String) -> Unit
    ): VerifiedControl {
        val address = ble.scanner.rediscoverNikon(names, initial.address, initial.serial, registered, NikonSearch.CONTROL, owner?.id).address
        val restored = ble.connectControl(address, names, initial.serial, registered, owner, progress = progress)
        val name = restored.cameraName.ifBlank { restored.serverName.ifBlank { initial.name } }
        return VerifiedControl(restored.connectedAddress, name, cameraSerial(restored.serialNumber) ?: initial.serial,
            ble.wifiSupport(restored.connectedAddress) ?: initial.wifiSupported)
    }

    private suspend fun identify(camera: BleCamera, known: SavedCamera?, initialize: Boolean, rediscover: Boolean, expectedSerial: String?,
        progress: (String) -> Unit): BleState {
        val registered = known != null && !initialize
        val address = if (camera.classic) known?.controlAddress.orEmpty() else camera.address
        check(address.isNotBlank()) { "请先搜索并连接相机的 BLE 控制设备" }
        if (registered) known?.transferAddress?.takeIf(String::isNotBlank)?.let(ble::requireSystemBond)
        val scan = initialize || rediscover || camera.classic || (registered && ble.scanner.latestAdvertisement(address) != camera)
        val names = if (scan && known != null) savedNames(known, address) else setOf(camera.name).filter(String::isNotBlank).toSet()
        val control = if (scan) {
            progress("正在重新发现相机当前的 BLE 地址")
            val search = if (initialize) NikonSearch.PAIRING else NikonSearch.CONTROL
            ble.scanner.rediscoverNikon(names, address, expectedSerial, registered, search, known?.id).address
        } else {
            check(!registered || ble.scanner.registeredAdvertisement(camera)) { "机身广播未确认这台手机的登记，请在前台核对配对" }
            address
        }
        val opening = if (initialize) NikonOpening.PAIRING else NikonOpening.CONTROL
        return ble.connectControl(control, names, expectedSerial, registered, known, opening,
            registerPhone = initialize && known == null, progress = progress)
    }

    private data class BondSelection(val chosen: BluetoothDevice?, val existing: BluetoothDevice?, val excluded: Set<String>)

    /** Match the verified body against a single snapshot of system bonds, excluding other saved cameras. */
    private fun resolveBond(saved: AppSettings, camera: BleCamera, known: SavedCamera?, names: Set<String>, serial: String?,
        initialize: Boolean, repairVerified: Boolean): BondSelection {
        val chosen = if (camera.classic) adapter.getRemoteDevice(camera.address) else null
        check(chosen == null || matchesCameraName(chosen.name, names)) { "所选系统设备与蓝牙相机名称不一致，请重新选择" }
        // Legacy transfer-only records may be completed when the selected body's verified classic address matches.
        val excluded = saved.cameras.filter { it.make == CameraMake.NIKON && it.id != known?.id &&
            (known != null || it.controlAddress.isNotBlank() || !cameraSerialMatches(serial, cameraSerial(it.serial))) }
            .mapTo(mutableSetOf()) { it.transferAddress }
        check(chosen == null || chosen.address !in excluded) { "该传图设备已关联其他机身，请重新选择" }
        val available = adapter.bondedDevices.filter { it.address !in excluded && it.type != BluetoothDevice.DEVICE_TYPE_LE }
        val matching = available.filter { matchesCameraName(it.name, names) }
        val verified = if (repairVerified && known != null) available.singleOrNull { it.address.equals(known.transferAddress, true) } else null
        val existing = if (chosen != null) chosen.takeIf { it.bondState == BluetoothDevice.BOND_BONDED }
            else verified ?: matching.firstOrNull { it.address == known?.transferAddress } ?: matching.singleOrNull()?.takeIf {
                initialize || known?.transferAddress.isNullOrBlank()
            }
        check(chosen != null || existing != null || matching.size <= 1) { "有多个同名配对记录，请在高级连接设置中选择传图设备" }
        check(existing != null || initialize) { "系统传图配对未确认，请检查这台相机的系统配对；如已移除，请重新配对" }
        return BondSelection(chosen, existing, excluded)
    }

    private fun savedNames(known: SavedCamera, control: String): Set<String> {
        if (known.name.isNotBlank()) return setOf(known.name)
        val classicName = known.transferAddress.takeIf(String::isNotBlank)?.let { adapter.getRemoteDevice(it).name }
        return listOfNotNull(classicName, adapter.getRemoteDevice(control).name).filter(String::isNotBlank).toSet()
    }

    suspend fun awaitCurrent() {
        val current = synchronized(this) { job }
        current?.join()
    }

    @Synchronized
    fun cancel() {
        generation++
        job?.cancel()
        ble.pairingStatus("蓝牙连接已结束", active = false, paired = ble.state.value.systemPaired, address = ble.state.value.classicAddress)
    }

    private suspend fun awaitSystemPairing(
        names: Set<String>, selected: BluetoothDevice?, otherClassic: Set<String>, progress: (String) -> Unit
    ): BluetoothDevice {
        val events = Channel<Event>(64)
        val sawDevice = AtomicBoolean()
        val bondTarget = AtomicReference(selected?.address)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == BluetoothAdapter.ACTION_DISCOVERY_FINISHED) {
                    events.trySend(Event(discoveryFinished = true))
                    return
                }
                @Suppress("DEPRECATION") val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                if (intent.action == BluetoothDevice.ACTION_FOUND) sawDevice.set(true)
                if (device.address in otherClassic || device.type == BluetoothDevice.DEVICE_TYPE_LE) return
                if (intent.action == BluetoothDevice.ACTION_FOUND) {
                    if (isNikonCameraName(device.name.orEmpty()) || matchesCameraName(device.name, names)) {
                        ble.scanner.publishCamera(BleCamera(device.address, cameraBluetoothName(device.name).ifBlank { "Nikon 相机" }, true))
                    }
                    if (matchesCameraName(device.name, names)) events.trySend(Event(device))
                } else if (intent.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                    val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, device.bondState)
                    val previous = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)
                    // A delayed BONDED -> NONE belongs to the old registration, not the current pairing attempt.
                    if (device.address != bondTarget.get() && !matchesCameraName(device.name, names)) return
                    if (state != BluetoothDevice.BOND_NONE || previous == BluetoothDevice.BOND_BONDING) events.trySend(Event(device, state))
                }
            }
        }
        val filter = IntentFilter(BluetoothDevice.ACTION_FOUND).apply {
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        else context.registerReceiver(receiver, filter)
        var ownsDiscovery = false
        try {
            suspend fun findDevice(): BluetoothDevice? = withTimeoutOrNull(120_000) {
                var target: BluetoothDevice? = null
                while (target == null) {
                    currentCoroutineContext().ensureActive()
                    check(adapter != null && adapter.isEnabled) { "手机蓝牙已关闭" }
                    var event = events.tryReceive().getOrNull()
                    if (event == null && !adapter.isDiscovering) {
                        delay(1000)
                        event = events.tryReceive().getOrNull()
                        if (event == null && !adapter.isDiscovering) {
                            ownsDiscovery = adapter.startDiscovery()
                            if (!ownsDiscovery && !adapter.isDiscovering) continue
                        }
                    }
                    // A system discovery round can finish much earlier than the pairing search.
                    val found = event ?: withTimeoutOrNull(20_000) { events.receive() } ?: continue
                    if (found.discoveryFinished) {
                        if (!adapter.isDiscovering) ownsDiscovery = false
                    } else if (found.device != null && found.bond != BluetoothDevice.BOND_NONE && matchesCameraName(found.device.name, names)) {
                        target = found.device
                    }
                }
                target
            }
            val device = selected ?: findDevice() ?: if (!sawDevice.get() && adapter.isEnabled) {
                if (ownsDiscovery) adapter.cancelDiscovery()
                ownsDiscovery = false
                progress("未收到蓝牙搜索结果，正在等待系统恢复后再试")
                delay(15_000)
                findDevice()
            } else null
            checkNotNull(device) { "未找到对应相机的系统配对设备，请保持机身在开始配对界面后重试" }
            currentCoroutineContext().ensureActive()
            if (ownsDiscovery) adapter.cancelDiscovery()
            ownsDiscovery = false
            bondTarget.set(device.address)
            if (device.bondState == BluetoothDevice.BOND_BONDED) return device
            progress("已找到相机，请核对手机和机身的配对码并确认")
            if (device.bondState != BluetoothDevice.BOND_BONDING) {
                currentCoroutineContext().ensureActive()
                check(device.createBond() || device.bondState != BluetoothDevice.BOND_NONE) { "系统未接受配对请求，请稍后重试" }
            }
            return withTimeout(120_000) {
                while (true) {
                    if (device.bondState == BluetoothDevice.BOND_BONDED) return@withTimeout device
                    val event = withTimeoutOrNull(1000) { events.receive() } ?: continue
                    if (event.device?.address != device.address) continue
                    Log.i("ProofTray.Bluetooth", "classic target bond state=${event.bond}")
                    if (event.bond == BluetoothDevice.BOND_BONDED) return@withTimeout device
                    check(event.bond != BluetoothDevice.BOND_NONE) { "系统配对未完成或已取消，请核对机身提示" }
                }
                @Suppress("UNREACHABLE_CODE") error("配对已结束")
            }
        } finally {
            if (ownsDiscovery) runCatching { adapter.cancelDiscovery() }
            runCatching { context.unregisterReceiver(receiver) }
            events.close()
        }
    }
}
