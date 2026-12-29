package org.prooftray.app.camera.sony

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.camera.BleCamera
import org.prooftray.app.camera.BleState
import org.prooftray.app.camera.CameraBleScanning
import org.prooftray.app.camera.CameraLocationService
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraScanFailed
import org.prooftray.app.camera.CameraState
import org.prooftray.app.camera.CatalogRetry
import org.prooftray.app.camera.cameraBluetoothName
import org.prooftray.app.camera.canScanCameras
import org.prooftray.app.domain.AppSettings

internal data class SonyStandbyTarget(val address: String, val release: Boolean, val notify: Boolean = false)

internal fun sonyStandbyTarget(
    options: AppSettings, camera: CameraState, ble: BleState, visible: Boolean, locationRunning: Boolean,
    allowed: Boolean, standbyRunning: Boolean = true
): SonyStandbyTarget? {
    val address = options.sonyAddress
    if (!allowed || address.isBlank() || !ble.adapterEnabled || ble.scanning || ble.pairingInProgress) return null
    if (camera.manuallyDisconnected || camera.connecting || camera.pairingTarget != null) return null
    if (camera.connected && (camera.make != CameraMake.SONY || camera.activeCameraId != options.selectedCameraId)) return null
    val background = (options.locationSync && locationRunning) || (options.sonyTransferNotifications && standbyRunning)
    return SonyStandbyTarget(address, release = !visible && !background, notify = options.sonyTransferNotifications)
}

/** Passive standby only follows an existing system bond. Wi-Fi and pairing always require their own user action. */
@SuppressLint("MissingPermission")
internal class SonyBleStandby(
    private val context: Context, scope: CoroutineScope, private val control: SonyControl, private val settings: StateFlow<AppSettings>,
    private val camera: StateFlow<CameraState>, private val bluetooth: StateFlow<BleState>,
    private val issue: (String?) -> Unit, private val found: (Boolean) -> Unit
) {
    private val visible = MutableStateFlow(false)
    private val running = MutableStateFlow(false)
    private val restart = MutableStateFlow(0)

    init {
        scope.launch {
            val activity = combine(visible, CameraLocationService.state.map { it.running }.distinctUntilChanged(), control.standbyAllowed) {
                foreground, location, allowed -> Triple(foreground, location, allowed)
            }
            combine(settings, camera, bluetooth, activity, running) { options, state, ble, flags, service ->
                sonyStandbyTarget(options, state, ble, flags.first, flags.second, flags.third, service)
            }.combine(restart) { target, token -> target to token }.distinctUntilChanged().collectLatest { (target, _) ->
                issue(null)
                if (target == null) return@collectLatest
                if (target.release) {
                    control.close { current(target) }
                    return@collectLatest
                }
                if (!canScanCameras(context)) { issue("缺少附近设备或蓝牙扫描权限，请在系统设置中允许"); return@collectLatest }
                try { watch(target) }
                catch (stop: CancellationException) { throw stop }
                catch (error: Exception) {
                    Log.i("ProofTray.Bluetooth", "Sony standby paused: ${error.javaClass.simpleName}")
                    issue(error.message ?: "索尼蓝牙监听已暂停")
                }
            }
        }
    }

    fun setVisible(value: Boolean) { visible.value = value }
    fun setRunning(value: Boolean) { running.value = value }
    fun resume() { restart.update { it + 1 } }

    private fun current(target: SonyStandbyTarget): Boolean = target == sonyStandbyTarget(
        settings.value, camera.value, bluetooth.value, visible.value, CameraLocationService.state.value.running,
        control.standbyAllowed.value, running.value
    )

    private suspend fun watch(target: SonyStandbyTarget) {
        while (current(target) && canScanCameras(context)) {
            if (target.notify && camera.value.sonyControlConnected && !camera.value.sonyNotificationsActive) {
                val retries = CatalogRetry()
                while (current(target) && camera.value.sonyControlConnected && !camera.value.sonyNotificationsActive) {
                    val wait = retries.next() ?: break
                    if (withTimeoutOrNull(wait) { camera.first { !it.sonyControlConnected || it.sonyNotificationsActive } } != null) break
                    try {
                        if (!control.resumeNotifications(target.address)) break
                    } catch (error: SonyBluetoothFailure) {
                        if (error.attributeRejected || !camera.value.sonyControlConnected) break
                    }
                }
                if (camera.value.sonyControlConnected && !camera.value.sonyNotificationsActive) issue("机身选片通知尚未恢复，可手动连接 Wi-Fi")
            }
            camera.first { !it.sonyControlConnected }
            currentCoroutineContext().ensureActive()
            if (!current(target)) return
            val device = CameraBleScanning.standby(issue) {
                if (current(target) && canScanCameras(context)) awaitPoweredCamera(target) else null
            } ?: return
            currentCoroutineContext().ensureActive()
            if (!current(target)) return
            try { control.standby(device) { current(target) } }
            catch (error: SonyBluetoothFailure) {
                if (error.attributeRejected) throw error
                // Wait for another advertisement before opening a new GATT client.
                Log.i("ProofTray.Bluetooth", "Sony control link ended: ${error.diagnostic}")
            }
        }
    }

    private suspend fun awaitPoweredCamera(target: SonyStandbyTarget): BluetoothDevice? = coroutineScope {
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter ?: return@coroutineScope null
        val device = adapter.bondedDevices.firstOrNull { it.address.equals(target.address, true) } ?: error("系统配对已移除，请重新配对")
        val scanner = adapter.bluetoothLeScanner ?: throw CameraScanFailed(3)
        val result = CompletableDeferred<BluetoothDevice?>()
        var expiry: Job? = null
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, scan: ScanResult) {
                if (result.isCompleted || scan.device != device || !current(target)) return
                val raw = scan.scanRecord?.getManufacturerSpecificData(SonyControlData.COMPANY_ID)
                val advertisement = SonyControlData.advertisement(raw) ?: return
                control.rememberAdvertisement(device, advertisement)
                if (advertisement.powered == true) result.complete(device) else {
                    expiry?.cancel()
                    found(true)
                    expiry = launch { delay(30_000); found(false) }
                }
            }
            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, it) }
            }
            override fun onScanFailed(errorCode: Int) {
                result.completeExceptionally(CameraScanFailed(errorCode))
            }
        }
        val filter = ScanFilter.Builder().setManufacturerData(SonyControlData.COMPANY_ID, byteArrayOf(3, 0)).build()
        val options = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build()
        try {
            scanner.startScan(listOf(filter), options, callback)
            result.await()
        } finally {
            result.cancel()
            expiry?.cancel()
            found(false)
            runCatching { scanner.stopScan(callback) }
        }
    }
}

internal fun sonyScanFilters() = listOf(
    ScanFilter.Builder().setManufacturerData(SonyControlData.COMPANY_ID, byteArrayOf(3, 0)).build(),
    ScanFilter.Builder().setServiceUuid(ParcelUuid(SonyControlData.pairingService)).build()
)

@SuppressLint("MissingPermission")
internal fun sonyScanResult(result: ScanResult): BleCamera? {
    val name = cameraBluetoothName(result.scanRecord?.deviceName).ifBlank { cameraBluetoothName(result.device.name) }
    val sony = result.scanRecord?.getManufacturerSpecificData(SonyControlData.COMPANY_ID)
    val pairingService = result.scanRecord?.serviceUuids?.contains(ParcelUuid(SonyControlData.pairingService)) == true
    if ((sony != null && sony.size >= 2 && sony[0].toInt() == 3 && sony[1].toInt() == 0) || pairingService) {
        val available = result.device.bondState == BluetoothDevice.BOND_BONDED || SonyControlData.advertisesPairing(sony, pairingService)
        val capabilities = SonyControlData.advertisement(sony)
        return BleCamera(result.device.address, name.ifBlank { "Sony α" }, make = CameraMake.SONY, pairingAvailable = available,
            sonyBackgroundTransfer = capabilities?.backgroundTransfer, sonyPowered = capabilities?.powered)
    }
    return null
}
