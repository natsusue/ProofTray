package org.prooftray.app.camera.nikon

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.camera.BleCamera
import org.prooftray.app.camera.CameraBleScanner
import org.prooftray.app.camera.CameraBleScanning
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraScan
import org.prooftray.app.camera.CameraScanFailed
import org.prooftray.app.camera.cameraBluetoothName
import org.prooftray.app.camera.record
import org.prooftray.app.camera.safeScanResult
import org.prooftray.app.domain.AppSettings
import org.prooftray.app.domain.PowerProfile

private const val NIKON_ADVERTISEMENT_MS = 60_000L

internal enum class NikonSearch(val rounds: Int, val timeoutMs: Long) {
    PAIRING(1, 10_000), CONTROL(13, 10_000), RETRY(1, 4000)
}

internal fun nikonStandbyMode(visible: Boolean, nearby: Boolean, profile: PowerProfile): Int = when {
    visible -> ScanSettings.SCAN_MODE_LOW_LATENCY
    nearby && profile == PowerProfile.RESPONSIVE -> ScanSettings.SCAN_MODE_BALANCED
    else -> ScanSettings.SCAN_MODE_LOW_POWER
}

internal fun nikonScanFilters() = nikonServiceIds.map { ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build() }

@SuppressLint("MissingPermission")
internal fun nikonScanResult(result: ScanResult): BleCamera {
    val name = cameraBluetoothName(result.scanRecord?.deviceName).ifBlank { cameraBluetoothName(result.device.name) }
    val manufacturer = result.scanRecord?.manufacturerSpecificData
    val payloads = if (manufacturer == null) emptyList() else (0 until manufacturer.size()).map { manufacturer.valueAt(it) }
    val record = nikonAdvertisement(payloads)
    return BleCamera(result.device.address, name.ifBlank { "Nikon 相机" }, advertisementFlags = record?.flags,
        advertisedClientId = record?.clientId)
}

@SuppressLint("MissingPermission")
internal class NikonBleScanner(
    private val platform: CameraBleScanner, private val settings: StateFlow<AppSettings>, private val identities: NikonIdentity,
    private val visible: StateFlow<Boolean>
) {
    val state get() = platform.state
    private val filters = nikonScanFilters()
    @Volatile private var scanning: CameraScan? = null

    fun refreshAdapterState() = platform.refreshAdapterState()
    fun pairedDevices() = platform.pairedDevices()
    fun stopScan() { scanning?.let(platform::stopScan) }
    fun deviceForAddress(address: String) = platform.deviceForAddress(address)
    fun latestAdvertisement(address: String) = platform.latestAdvertisement(address, NIKON_ADVERTISEMENT_MS)?.first
        ?.takeIf { it.make == CameraMake.NIKON }
    fun forgetAdvertisement(address: String) = platform.forgetAdvertisement(address)
    fun publishCamera(device: BleCamera) = platform.publishCamera(device)

    private fun registeredClientId(): Int = identities.bleIdentity()?.let(::nikonClientId) ?: error("请先完成本应用的 BLE 配对")

    fun registeredAdvertisement(camera: BleCamera): Boolean =
        identities.bleIdentity()?.let { camera.advertisedClientId == nikonClientId(it) } ?: false

    suspend fun rediscoverNikon(
        names: Set<String>, previousAddress: String, expectedSerial: String?, registered: Boolean, search: NikonSearch, knownId: String?
    ): BleCamera {
        require(previousAddress.isNotBlank() || names.any(String::isNotBlank)) { "尚未记录相机，请先搜索并选择相机" }
        val clientId = if (registered) registeredClientId() else null
        val previousDevice = platform.cachedDevice(previousAddress)
        val others = settings.value.cameras.filter { it.make == CameraMake.NIKON && it.id != knownId }
        val selectedAddress = search == NikonSearch.PAIRING && knownId == null
        val allowName = !selectedAddress && (expectedSerial != null ||
            ((registered || knownId == null) && others.none { matchesCameraName(it.name, names) }))
        fun target(item: BleCamera) = !item.classic && item.make == CameraMake.NIKON &&
            (item.address == previousAddress || (allowName && matchesCameraName(item.name, names) &&
                others.none { it.controlAddress.equals(item.address, true) }))
        fun accepted(item: BleCamera) = target(item) && (clientId == null || item.advertisedClientId == clientId)

        val attempts = search.rounds
        val caller = currentCoroutineContext()
        var previous: CameraScan? = null
        try {
            for (attempt in 1..attempts) {
                val scan = synchronized(platform) {
                    caller.ensureActive()
                    if (previous != null && !platform.owns(previous)) throw CancellationException("蓝牙搜索已更换")
                    platform.scan(filters, ::nikonScanResult, stopAfterMillis = null).also { scanning = it; previous = it }
                }
                scan.started.await()
                if (attempts > 1) state.update {
                    if (!platform.owns(scan)) it else it.record("正在寻找已登记的相机，请唤醒机身（$attempt/$attempts）")
                }
                val first = withTimeoutOrNull(search.timeoutMs) {
                    state.first { snapshot -> !platform.owns(scan) || !snapshot.scanning || snapshot.cameras.any { item ->
                        target(item) && (item.address == previousAddress || ((registered || expectedSerial != null) && accepted(item)))
                    } }
                }
                var result = first ?: state.value
                if (first != null && first.scanning && first.cameras.none { it.address == previousAddress }) {
                    result = withTimeoutOrNull(1000) {
                        state.first { !it.scanning || it.cameras.any { item -> item.address == previousAddress } || it.cameras.count(::accepted) > 1 }
                    } ?: state.value
                }
                caller.ensureActive()
                if (!platform.owns(scan)) throw CancellationException("蓝牙搜索已更换")
                scan.checkResult()
                result.cameras.firstOrNull { it.address == previousAddress && accepted(it) }?.let { return it }
                val matches = result.cameras.filter(::accepted)
                check(matches.size <= 1) { "发现多台同名尼康机身，请从搜索列表重新选择" }
                matches.singleOrNull()?.let { return it }
                check(!registered || result.cameras.none(::target)) { "请在机身「已配对设备」中选回这台手机；若登记已移除，请重新配对" }
            }
            // Only retrying a real link attempt may fall back to the most recently verified address.
            if (search == NikonSearch.RETRY && previousAddress.isNotBlank()) {
                if (previousDevice != null) platform.rememberDevice(previousAddress, previousDevice)
                return BleCamera(previousAddress, names.firstOrNull().orEmpty())
            }
            throw BleTransportException("未发现已关联相机广播，请检查蓝牙与关机后发送设置，或开机后重试")
        } finally {
            synchronized(platform) {
                previous?.let(platform::stopScan)
                if (scanning === previous) scanning = null
            }
        }
    }

    /** Wait for a selected camera's pending-image advertisement without opening GATT or repeatedly waking the camera. */
    suspend fun awaitNikonTransfer(names: Set<String>, report: (String?) -> Unit, accepts: (BleCamera) -> Boolean): BleCamera {
        require(names.any(String::isNotBlank)) { "请先关联相机" }
        val clientId = registeredClientId()
        // Reconfigure only this passive scanner. Re-entering the import watcher would cancel a live RFCOMM transfer.
        val (camera, device) = channelFlow<Pair<BleCamera, BluetoothDevice>> {
            val cached = platform.latestAdvertisement(settings.value.controlAddress, NIKON_ADVERTISEMENT_MS)
            val lastSeen = MutableStateFlow(cached?.takeIf { (item, _) ->
                item.make == CameraMake.NIKON && item.advertisedClientId == clientId && matchesCameraName(item.name, names) && accepts(item)
            }?.second)
            launch {
                // A newer advertisement extends the window without recreating a timer for every packet.
                while (true) {
                    val seen = lastSeen.filterNotNull().first()
                    delay((seen + NIKON_ADVERTISEMENT_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                    lastSeen.compareAndSet(seen, null)
                }
            }
            combine(visible, lastSeen, settings) { foreground, seen, options ->
                nikonStandbyMode(foreground, seen != null, options.powerProfile)
            }.distinctUntilChanged().collectLatest { mode ->
                scanPending(mode, report) { item, remote ->
                    if (!matchesCameraName(item.name, names) || !accepts(item)) return@scanPending
                    // A mode change may cancel this scan before the watcher resumes. Deliver to the outer owner directly.
                    when {
                        item.advertisedClientId != clientId -> lastSeen.value = null
                        advertisementHasTransfers(item.advertisementFlags) -> trySend(item to remote)
                        else -> lastSeen.value = SystemClock.elapsedRealtime()
                    }
                }
            }
        }.first()
        val caller = currentCoroutineContext()
        synchronized(platform) {
            caller.ensureActive()
            if (state.value.scanning) throw CancellationException("蓝牙搜索已更换")
            platform.remember(camera, device)
        }
        return camera
    }

    private suspend fun scanPending(mode: Int, report: (String?) -> Unit, observed: (BleCamera, BluetoothDevice) -> Unit) {
        val options = ScanSettings.Builder().setScanMode(mode).build()
        var firstScan = true
        while (true) {
            CameraBleScanning.standby(report) {
                check(refreshAdapterState()) { "请先打开手机蓝牙" }
                val scanner = platform.adapter?.bluetoothLeScanner ?: throw CameraScanFailed(3)
                val received = AtomicBoolean(false)
                val pending = CompletableDeferred<Unit>()
                val callback = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        if (!pending.isActive) return
                        received.set(true)
                        val camera = safeScanResult(result, pending, ::nikonScanResult) ?: return
                        observed(camera, result.device)
                    }

                    override fun onScanFailed(errorCode: Int) { pending.completeExceptionally(CameraScanFailed(errorCode)) }
                }
                try {
                    scanner.startScan(filters, options, callback)
                    if (firstScan) withTimeoutOrNull(6000) { pending.await() }
                    if (!firstScan || received.get()) withTimeoutOrNull(if (firstScan) 894_000L else 900_000L) { pending.await() }
                } finally {
                    pending.cancel()
                    runCatching { scanner.stopScan(callback) }
                }
            }
            firstScan = false
            delay(1000)
        }
    }
}
