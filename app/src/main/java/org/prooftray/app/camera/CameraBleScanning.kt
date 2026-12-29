package org.prooftray.app.camera

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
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

internal fun canScanCameras(context: Context): Boolean {
    fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    return if (Build.VERSION.SDK_INT >= 31) granted(Manifest.permission.BLUETOOTH_SCAN) && granted(Manifest.permission.BLUETOOTH_CONNECT)
        else granted(Manifest.permission.ACCESS_FINE_LOCATION)
}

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

/** Keep the typed failure for the caller even when startScan already returned successfully. */
internal class CameraScan {
    val started = CompletableDeferred<Unit>()
    @Volatile private var failure: Exception? = null

    fun fail(error: Exception) {
        failure = error
        started.completeExceptionally(error)
    }

    fun checkResult() { failure?.let { throw it } }
}

internal fun safeScanResult(result: ScanResult, pending: CompletableDeferred<*>, decode: (ScanResult) -> BleCamera): BleCamera? = try {
    decode(result)
} catch (error: SecurityException) {
    pending.completeExceptionally(IOException("请允许附近设备权限后重新搜索相机", error))
    null
}

/** Discovery owns scan callbacks and their device cache, independently of either vendor's GATT session. */
@SuppressLint("MissingPermission")
internal class CameraBleScanner(context: Context, private val scope: CoroutineScope) {
    val adapter = context.getSystemService(BluetoothManager::class.java).adapter
    val state = MutableStateFlow(BleState(adapterEnabled = runCatching { adapter?.isEnabled == true }.getOrDefault(false)))
    private var scanJob: Job? = null
    @Volatile private var current: CameraScan? = null
    @Volatile private var activeScan: ScanCallback? = null
    private val discovered = ConcurrentHashMap<String, BluetoothDevice>()
    private val advertisements = ConcurrentHashMap<String, Pair<BleCamera, Long>>()

    init {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                val enabled = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
                if (!enabled) stopScan()
                state.update { it.copy(adapterEnabled = enabled).record(if (enabled) "手机蓝牙已开启，等待连接" else "手机蓝牙已关闭") }
            }
        }
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        else context.registerReceiver(receiver, filter)
    }

    fun owns(scan: CameraScan?) = scan != null && current === scan

    fun refreshAdapterState(): Boolean {
        val enabled = adapter != null && adapter.isEnabled
        state.update { it.copy(adapterEnabled = enabled) }
        return enabled
    }

    private fun scanCallback(scan: CameraScan, failure: CompletableDeferred<Unit>,
        decode: (ScanResult) -> BleCamera) = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            synchronized(this@CameraBleScanner) {
                if (!owns(scan) || activeScan !== this || !failure.isActive) return
                val item = safeScanResult(result, failure, decode) ?: return
                remember(item, result.device)
                publishCamera(item)
            }
        }
        override fun onScanFailed(errorCode: Int) {
            if (owns(scan) && activeScan === this) failure.completeExceptionally(CameraScanFailed(errorCode))
        }
    }

    @Synchronized
    fun scan(filters: List<ScanFilter>, decode: (ScanResult) -> BleCamera, stopAfterMillis: Long? = 20_000L): CameraScan {
        stopScan()
        val scan = CameraScan()
        current = scan
        discovered.clear()
        advertisements.clear()
        state.update { it.copy(cameras = emptyList(), scanning = true, scanError = null, message = "正在准备搜索相机") }
        scanJob = scope.launch {
            try {
                val options = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
                CameraBleScanning.standby({ issue ->
                    state.update { if (owns(scan)) it.copy(message = issue ?: "正在搜索相机") else it }
                }, maxFailures = 3) {
                    val failure = CompletableDeferred<Unit>()
                    val callback = scanCallback(scan, failure, decode)
                    try {
                        synchronized(this@CameraBleScanner) {
                            if (!owns(scan)) throw CancellationException("搜索已停止")
                            check(refreshAdapterState()) { "请先打开手机蓝牙" }
                            val scanner = adapter?.bluetoothLeScanner ?: throw CameraScanFailed(3)
                            activeScan = callback
                            scanner.startScan(filters, options, callback)
                            scan.started.complete(Unit)
                        }
                        if (stopAfterMillis == null) failure.await()
                        else withTimeoutOrNull(stopAfterMillis) { failure.await() }
                    } finally {
                        failure.cancel()
                        stopCallback(callback)
                    }
                }
                synchronized(this@CameraBleScanner) { if (owns(scan)) stopScan() }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                val reason = error.message ?: "无法扫描蓝牙"
                synchronized(this@CameraBleScanner) {
                    scan.fail(error)
                    if (owns(scan)) state.update { it.copy(scanning = false, scanError = reason, message = reason) }
                }
            }
        }.also { job -> job.invokeOnCompletion { if (!scan.started.isCompleted) scan.started.cancel() } }
        return scan
    }

    fun remember(item: BleCamera, device: BluetoothDevice) {
        if (discovered.size < 64 || discovered.containsKey(item.address)) discovered[item.address] = device
        if (advertisements.size < 64 || advertisements.containsKey(item.address)) {
            advertisements[item.address] = item to SystemClock.elapsedRealtime()
        }
    }

    fun deviceForAddress(address: String): BluetoothDevice {
        discovered[address]?.let { return it }
        val bluetooth = requireNotNull(adapter) { "手机不支持蓝牙" }
        return bluetooth.bondedDevices.firstOrNull { it.address.equals(address, ignoreCase = true) } ?: bluetooth.getRemoteDevice(address)
    }

    fun latestAdvertisement(address: String, maxAgeMillis: Long) = advertisements[address]?.takeIf {
        SystemClock.elapsedRealtime() - it.second <= maxAgeMillis
    }

    fun forgetAdvertisement(address: String) { advertisements.remove(address) }

    fun cachedDevice(address: String) = discovered[address]
    fun rememberDevice(address: String, device: BluetoothDevice) { discovered.putIfAbsent(address, device) }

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
    fun stopScan(expected: CameraScan? = null) {
        if (expected != null && !owns(expected)) return
        current = null
        scanJob?.cancel()
        scanJob = null
        activeScan?.let(::stopCallback)
        state.update { it.copy(scanning = false) }
    }
}
