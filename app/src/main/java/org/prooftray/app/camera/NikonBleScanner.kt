package org.prooftray.app.camera

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.domain.AppSettings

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
    private val platform: CameraBleScanner, private val settings: StateFlow<AppSettings>, private val identities: CameraIdentityStore
) {
    val state get() = platform.state
    private val filters = nikonScanFilters()
    @Volatile private var scanning: CameraScan? = null

    fun refreshAdapterState() = platform.refreshAdapterState()
    fun pairedDevices() = platform.pairedDevices()
    fun stopScan() { scanning?.let(platform::stopScan) }
    fun deviceForAddress(address: String) = platform.deviceForAddress(address)
    fun latestAdvertisement(address: String) = platform.latestAdvertisement(address)?.takeIf { it.make == CameraMake.NIKON }
    fun forgetAdvertisement(address: String) = platform.forgetAdvertisement(address)
    fun publishCamera(device: BleCamera) = platform.publishCamera(device)

    private fun registeredClientId(): Int = identities.bleIdentity()?.let(::nikonClientId) ?: error("请先完成本应用的 BLE 配对")

    fun registeredAdvertisement(camera: BleCamera): Boolean =
        identities.bleIdentity()?.let { camera.advertisedClientId == nikonClientId(it) } ?: false

    suspend fun rediscoverNikon(names: Set<String>, previousAddress: String, expectedSerial: String? = null, registered: Boolean = true,
        retryLastAddress: Boolean = false, knownId: String? = null): BleCamera {
        require(previousAddress.isNotBlank() || names.any(String::isNotBlank)) { "尚未记录相机，请先搜索并选择相机" }
        val clientId = if (registered) registeredClientId() else null
        val previousDevice = platform.cachedDevice(previousAddress)
        val others = settings.value.cameras.filter { it.make == CameraMake.NIKON && it.id != knownId }
        val allowName = expectedSerial != null || others.none { matchesCameraName(it.name, names) }
        fun target(item: BleCamera) = !item.classic && item.make == CameraMake.NIKON &&
            (item.address == previousAddress || (allowName && matchesCameraName(item.name, names) &&
                others.none { it.controlAddress.equals(item.address, true) }))
        fun accepted(item: BleCamera) = target(item) && (clientId == null || item.advertisedClientId == clientId)

        // A saved camera may still be asleep. Only a retry after a real link attempt may fall back to the last address.
        val attempts = if (registered && !retryLastAddress) 13 else 1
        val timeout = when {
            retryLastAddress -> 4000L
            registered -> 10_000L
            else -> 20_000L
        }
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
                val first = withTimeoutOrNull(timeout) {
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
            if (retryLastAddress && previousAddress.isNotBlank()) {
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
        val options = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build()
        var firstScan = true
        while (true) {
            val match = CameraBleScanning.standby(report) {
                check(refreshAdapterState()) { "请先打开手机蓝牙" }
                val scanner = platform.adapter?.bluetoothLeScanner ?: throw CameraScanFailed(3)
                val received = AtomicBoolean(false)
                val pending = CompletableDeferred<Pair<BleCamera, BluetoothDevice>>()
                val callback = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        if (!pending.isActive) return
                        received.set(true)
                        val camera = safeScanResult(result, pending, ::nikonScanResult) ?: return
                        if (camera.advertisedClientId != clientId || !matchesCameraName(camera.name, names) || !accepts(camera) ||
                            !advertisementHasTransfers(camera.advertisementFlags)) return
                        pending.complete(camera to result.device)
                    }

                    override fun onScanFailed(errorCode: Int) { pending.completeExceptionally(CameraScanFailed(errorCode)) }
                }
                try {
                    scanner.startScan(filters, options, callback)
                    val initial = if (firstScan) withTimeoutOrNull(6000) { pending.await() } else null
                    initial ?: if (!firstScan || received.get()) {
                        withTimeoutOrNull(if (firstScan) 894_000L else 900_000L) { pending.await() }
                    } else null
                } finally {
                    pending.cancel()
                    runCatching { scanner.stopScan(callback) }
                }
            }
            if (match != null) {
                val caller = currentCoroutineContext()
                synchronized(platform) {
                    caller.ensureActive()
                    if (state.value.scanning) throw CancellationException("蓝牙搜索已更换")
                    platform.remember(match.first, match.second)
                    return match.first
                }
            }
            firstScan = false
            delay(1000)
        }
    }
}
