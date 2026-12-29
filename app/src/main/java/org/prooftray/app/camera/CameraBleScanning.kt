package org.prooftray.app.camera

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.data.AppSettingsRepository

internal class CameraScanFailed(val code: Int) : IOException(bluetoothScanFailure(code))

/** Android accounts for scan starts across both camera brands, including interactive discovery. */
internal class BleScanWindow {
    private val starts = ArrayDeque<Long>()

    @Synchronized fun reserve(now: Long): Long {
        while (starts.isNotEmpty() && now - starts.first() >= 30_000) starts.removeFirst()
        if (starts.size >= 5) return (starts.first() + 30_000 - now).coerceAtLeast(1L)
        starts.addLast(now)
        return 0L
    }
}

internal object CameraBleScanning {
    private val window = BleScanWindow()

    suspend fun awaitSlot() {
        while (true) {
            currentCoroutineContext().ensureActive()
            val wait = window.reserve(SystemClock.elapsedRealtime())
            if (wait == 0L) return
            delay(wait)
        }
    }

    /** Always let the previous callback unregister before waiting for a new scan slot. */
    suspend fun <T> standby(report: (String?) -> Unit, maxFailures: Int = Int.MAX_VALUE, scan: suspend () -> T): T {
        var failures = 0
        while (true) {
            awaitSlot()
            try {
                report(null)
                return scan()
            } catch (error: CameraScanFailed) {
                if (error.code == 4 || failures >= maxFailures) throw error
                val wait = if (error.code == 6 || failures >= 4) 30_000L else 1000L shl failures
                failures = (failures + 1).coerceAtMost(4)
                Log.i("ProofTray.Bluetooth", "standby scan failed code=${error.code} retryMs=$wait")
                report("${error.message}，${wait / 1000} 秒后恢复监听")
                delay(wait)
            }
        }
    }
}

/** Discovery owns scan callbacks and their device cache, independently of either vendor's GATT session. */
@SuppressLint("MissingPermission")
internal class CameraBleScanner(context: Context, private val scope: CoroutineScope, private val identities: CameraIdentityStore) {
    private val adapter = context.getSystemService(BluetoothManager::class.java).adapter
    val state = MutableStateFlow(BleState(adapterEnabled = runCatching { adapter?.isEnabled == true }.getOrDefault(false)))
    private val settings = AppSettingsRepository.get(context)
    private var scanJob: Job? = null
    @Volatile private var scanGeneration = 0
    @Volatile private var activeScan: ScanCallback? = null
    private val discovered = ConcurrentHashMap<String, BluetoothDevice>()
    private val advertisements = ConcurrentHashMap<String, Pair<BleCamera, Long>>()
    private val nikonFilters = nikonServiceIds.map { ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build() }

    fun refreshAdapterState(): Boolean {
        val enabled = adapter != null && adapter.isEnabled
        state.update { it.copy(adapterEnabled = enabled) }
        return enabled
    }

    private fun scanCallback(token: Int, failure: CompletableDeferred<Unit>) = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            synchronized(this@CameraBleScanner) {
                if (scanGeneration != token || activeScan !== this || !failure.isActive) return
                val item = advertisedCamera(result, failure) ?: return
                remember(item, result.device)
                publishCamera(item)
            }
        }
        override fun onScanFailed(errorCode: Int) {
            if (scanGeneration == token && activeScan === this) failure.completeExceptionally(CameraScanFailed(errorCode))
        }
    }

    @Synchronized
    fun scan(includeSony: Boolean = false, stopAfterMillis: Long? = 20_000L): CompletableDeferred<Unit> {
        stopScan()
        val token = scanGeneration
        val started = CompletableDeferred<Unit>()
        discovered.clear()
        advertisements.clear()
        state.update { it.copy(cameras = emptyList(), scanning = true, scanError = null, message = "正在准备搜索相机") }
        scanJob = scope.launch {
            try {
                val filters = nikonFilters.toMutableList()
                if (includeSony) {
                    filters += ScanFilter.Builder().setManufacturerData(SonyControlData.COMPANY_ID, byteArrayOf(3, 0)).build()
                    filters += ScanFilter.Builder().setServiceUuid(ParcelUuid(SonyControlData.pairingService)).build()
                }
                val options = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
                CameraBleScanning.standby({ issue ->
                    state.update { if (token == scanGeneration) it.copy(message = issue ?: "正在搜索相机") else it }
                }, maxFailures = 3) {
                    val failure = CompletableDeferred<Unit>()
                    val callback = scanCallback(token, failure)
                    try {
                        synchronized(this@CameraBleScanner) {
                            if (token != scanGeneration) throw CancellationException("搜索已停止")
                            check(refreshAdapterState()) { "请先打开手机蓝牙" }
                            val scanner = adapter?.bluetoothLeScanner ?: throw CameraScanFailed(3)
                            activeScan = callback
                            scanner.startScan(filters, options, callback)
                            started.complete(Unit)
                        }
                        if (stopAfterMillis == null) failure.await()
                        else withTimeoutOrNull(stopAfterMillis) { failure.await() }
                    } finally {
                        failure.cancel()
                        stopCallback(callback)
                    }
                }
                synchronized(this@CameraBleScanner) { if (scanGeneration == token) stopScan() }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                val reason = error.message ?: "无法扫描蓝牙"
                synchronized(this@CameraBleScanner) {
                    if (scanGeneration == token) state.update { it.copy(scanning = false, scanError = reason, message = reason) }
                }
                started.completeExceptionally(error)
            }
        }.also { job -> job.invokeOnCompletion { if (!started.isCompleted) started.cancel() } }
        return started
    }

    private fun advertisedCamera(result: ScanResult, pending: CompletableDeferred<*>): BleCamera? = try {
        parseAdvertisement(result)
    } catch (error: SecurityException) {
        // BLUETOOTH_CONNECT may be revoked while Android still delivers queued scan results.
        pending.completeExceptionally(IOException("请允许附近设备权限后重新搜索相机", error))
        null
    }

    private fun parseAdvertisement(result: ScanResult): BleCamera {
        val name = cameraBluetoothName(result.scanRecord?.deviceName).ifBlank { cameraBluetoothName(result.device.name) }
        val sony = result.scanRecord?.getManufacturerSpecificData(SonyControlData.COMPANY_ID)
        val pairingService = result.scanRecord?.serviceUuids?.contains(ParcelUuid(SonyControlData.pairingService)) == true
        if ((sony != null && sony.size >= 2 && sony[0].toInt() == 3 && sony[1].toInt() == 0) || pairingService) {
            val available = result.device.bondState == BluetoothDevice.BOND_BONDED || SonyControlData.advertisesPairing(sony, pairingService)
            return BleCamera(result.device.address, name.ifBlank { "Sony α" }, make = CameraMake.SONY, pairingAvailable = available,
                sonyBackgroundTransfer = SonyControlData.advertisement(sony)?.backgroundTransfer)
        }
        val manufacturer = result.scanRecord?.manufacturerSpecificData
        val payloads = if (manufacturer == null) emptyList() else (0 until manufacturer.size()).map { manufacturer.valueAt(it) }
        val record = nikonAdvertisement(payloads)
        return BleCamera(result.device.address, name.ifBlank { "Nikon 相机" }, advertisementFlags = record?.flags,
            advertisedClientId = record?.clientId)
    }

    private fun remember(item: BleCamera, device: BluetoothDevice) {
        if (discovered.size < 64 || discovered.containsKey(item.address)) discovered[item.address] = device
        if (item.make == CameraMake.NIKON && (advertisements.size < 64 || advertisements.containsKey(item.address))) {
            advertisements[item.address] = item to SystemClock.elapsedRealtime()
        }
    }

    fun deviceForAddress(address: String): BluetoothDevice {
        discovered[address]?.let { return it }
        val bluetooth = requireNotNull(adapter) { "手机不支持蓝牙" }
        return bluetooth.bondedDevices.firstOrNull { it.address.equals(address, ignoreCase = true) } ?: bluetooth.getRemoteDevice(address)
    }

    fun latestAdvertisement(address: String): BleCamera? = advertisements[address]?.takeIf {
        SystemClock.elapsedRealtime() - it.second < 30000
    }?.first

    fun forgetAdvertisement(address: String) { advertisements.remove(address) }

    private fun registeredClientId(): Int = identities.bleIdentity()?.let(::nikonClientId) ?: error("请先完成本应用的 BLE 配对")

    fun registeredAdvertisement(camera: BleCamera): Boolean =
        identities.bleIdentity()?.let { camera.advertisedClientId == nikonClientId(it) } ?: false

    suspend fun rediscoverNikon(names: Set<String>, previousAddress: String, expectedSerial: String? = null, registered: Boolean = true,
        retryLastAddress: Boolean = false, knownId: String? = null): BleCamera {
        require(previousAddress.isNotBlank() || names.any(String::isNotBlank)) { "尚未记录相机，请先搜索并选择相机" }
        val clientId = if (registered) registeredClientId() else null
        val previousDevice = discovered[previousAddress]
        val others = settings.state.value.cameras.filter { it.make == CameraMake.NIKON && it.id != knownId }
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
        var scanToken: Int? = null
        try {
            for (attempt in 1..attempts) {
                val started = synchronized(this) {
                    caller.ensureActive()
                    if (scanToken != null && scanToken != scanGeneration) throw CancellationException("蓝牙搜索已更换")
                    scan(stopAfterMillis = null).also { scanToken = scanGeneration }
                }
                started.await()
                if (attempts > 1) state.update {
                    if (scanToken != scanGeneration) it else it.record("正在寻找已登记的相机，请唤醒机身（$attempt/$attempts）")
                }
                val first = withTimeoutOrNull(timeout) {
                    state.first { snapshot -> scanToken != scanGeneration || !snapshot.scanning || snapshot.cameras.any { item ->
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
                if (scanToken != scanGeneration) throw CancellationException("蓝牙搜索已更换")
                result.scanError?.let { error(it) }
                result.cameras.firstOrNull { it.address == previousAddress && accepted(it) }?.let { return it }
                val matches = result.cameras.filter(::accepted)
                check(matches.size <= 1) { "发现多台同名尼康机身，请从搜索列表重新选择" }
                matches.singleOrNull()?.let { return it }
                check(!registered || result.cameras.none(::target)) { "请在机身「已配对设备」中选回这台手机；若登记已移除，请重新配对" }
            }
            if (retryLastAddress && previousAddress.isNotBlank()) {
                if (previousDevice != null) discovered.putIfAbsent(previousAddress, previousDevice)
                return BleCamera(previousAddress, names.firstOrNull().orEmpty())
            }
            throw BleTransportException("未发现已关联相机广播，请检查蓝牙与关机后发送设置，或开机后重试")
        } finally { synchronized(this) { if (scanGeneration == scanToken) stopScan() } }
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
                val scanner = adapter?.bluetoothLeScanner ?: throw CameraScanFailed(3)
                val received = AtomicBoolean(false)
                val pending = CompletableDeferred<Pair<BleCamera, BluetoothDevice>>()
                val callback = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        if (!pending.isActive) return
                        received.set(true)
                        val camera = advertisedCamera(result, pending) ?: return
                        if (camera.advertisedClientId != clientId || !matchesCameraName(camera.name, names) || !accepts(camera) ||
                            !advertisementHasTransfers(camera.advertisementFlags)) return
                        pending.complete(camera to result.device)
                    }

                    override fun onScanFailed(errorCode: Int) { pending.completeExceptionally(CameraScanFailed(errorCode)) }
                }
                try {
                    scanner.startScan(nikonFilters, options, callback)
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
                synchronized(this) {
                    caller.ensureActive()
                    if (state.value.scanning) throw CancellationException("蓝牙搜索已更换")
                    remember(match.first, match.second)
                    return match.first
                }
            }
            firstScan = false
            delay(1000)
        }
    }

    fun publishCamera(device: BleCamera) {
        state.update { it.copy(cameras = (it.cameras.filterNot { old -> old.address == device.address } + device).takeLast(30)) }
    }

    fun pairedDevices(): List<BleCamera> {
        check(refreshAdapterState()) { "请先打开手机蓝牙" }
        return adapter.bondedDevices.map {
            BleCamera(it.address, cameraBluetoothName(it.name).ifBlank { "已配对设备" }, it.type != BluetoothDevice.DEVICE_TYPE_LE)
        }
            .sortedBy { it.name }
    }

    @Synchronized private fun stopCallback(callback: ScanCallback) {
        if (activeScan !== callback) return
        activeScan = null
        runCatching { adapter?.bluetoothLeScanner?.stopScan(callback) }
    }

    @Synchronized
    fun stopScan() {
        scanGeneration++
        scanJob?.cancel()
        scanJob = null
        activeScan?.let(::stopCallback)
        state.update { it.copy(scanning = false) }
    }
}
