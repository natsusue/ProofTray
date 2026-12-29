package org.prooftray.app.camera.nikon

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.prooftray.app.camera.BleState
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraScanFailed
import org.prooftray.app.camera.CameraWifiSettings
import org.prooftray.app.camera.PtpResponseException
import org.prooftray.app.camera.cameraSerial
import org.prooftray.app.camera.cameraSerialMatches
import org.prooftray.app.domain.SavedCamera

/** Initial phone registration and an ordinary control reconnect have different retry and transport policies. */
internal enum class NikonOpening(val attempts: Int, val rescanDelayMs: Long) {
    PAIRING(11, 0), CONTROL(5, 1000);

    fun forceLe(attempt: Int) = this == CONTROL && attempt > 0
}

/** A sleep wake-up uses its own short link outside the normal connection budget. */
internal suspend fun NikonBle.connectControl(
    address: String, names: Set<String>, expectedSerial: String?, registered: Boolean, known: SavedCamera?,
    opening: NikonOpening = NikonOpening.CONTROL, registerPhone: Boolean = false,
    progress: (String) -> Unit = { connectionMessage(it) }, checkOwner: () -> Unit = {}
): BleState {
    var current = address
    suspend fun rescan() {
        if (opening.rescanDelayMs > 0) delay(opening.rescanDelayMs)
        currentCoroutineContext().ensureActive()
        checkOwner()
        current = scanner.rediscoverNikon(names, current, expectedSerial, registered, NikonSearch.RETRY, known?.id).address
    }
    currentCoroutineContext().ensureActive()
    checkOwner()
    if (scanner.latestAdvertisement(current)?.needsWakeConnection == true) {
        progress("相机处于休眠，正在唤醒无线模块")
        try { wakeSleepingCamera(current) }
        catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (!retryableNikonOpening(error)) throw error
        }
        progress("正在重新发现已唤醒的相机")
        rescan()
    }
    for (attempt in 0 until opening.attempts) {
        currentCoroutineContext().ensureActive()
        checkOwner()
        try {
            val result = connect(current, opening.forceLe(attempt), registerPhone, expectedSerial)
            if (known != null && !current.equals(known.controlAddress, true) && expectedSerial != null &&
                cameraSerial(result.serialNumber) == null) {
                disconnect()
                error("机身蓝牙地址已变化，未能核实序列号，请重新选择")
            }
            return result
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (attempt + 1 == opening.attempts || !retryableNikonOpening(error)) throw error
            progress("控制连接中断，正在重试（${attempt + 2}/${opening.attempts}）")
            rescan()
        }
    }
    error("BLE 控制连接未能建立")
}

/** Retry only the reversible BLE preparation. Hotspot credentials and the mode-changing write are outside this block. */
internal suspend fun <T> prepareNikonWifi(reset: suspend () -> Unit, prepare: suspend () -> T): T {
    try { return prepare() }
    catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        if (!retryableBleFailure(error) && !(error is CameraScanFailed && error.code != 4)) throw error
    }
    reset()
    currentCoroutineContext().ensureActive()
    return prepare()
}

internal interface NikonWifiTransport : Closeable {
    fun readWifiConfiguration(): CameraWifiSettings?
    fun migrateToWifi()
}

/** The importer relinquishes the link before the Wi-Fi controller uses it. Never replay an uncertain migration. */
internal class NikonWifiHandoff(
    link: NikonWifiTransport, private val cameraId: String, private val controlAddress: String, val transferAddress: String,
    val serial: String?
) : Closeable {
    private val transport = AtomicReference<NikonWifiTransport?>(link)
    private val started = AtomicBoolean()

    fun matches(camera: SavedCamera): Boolean = camera.make == CameraMake.NIKON && camera.id == cameraId &&
        camera.controlAddress.equals(controlAddress, true) && camera.transferAddress.equals(transferAddress, true) &&
        cameraSerialMatches(cameraSerial(camera.serial), serial)

    suspend fun migrate(checkReady: (CameraWifiSettings) -> Unit): CameraWifiSettings? {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        val link = transport.get() ?: throw IOException("蓝牙传图会话已关闭")
        check(started.compareAndSet(false, true)) { "本次蓝牙切换请求已发送" }
        val wifi = try { link.readWifiConfiguration() } catch (error: IOException) {
            caller.ensureActive()
            if (error is PtpResponseException && error.response !in setOf(0x2005, 0x200a, 0x201d)) throw error
            null
        } ?: return null
        checkReady(wifi)
        caller.ensureActive()
        check(transport.get() === link) { "已停止切换 Wi-Fi" }
        link.migrateToWifi()
        return wifi
    }

    override fun close() { transport.getAndSet(null)?.close() }
}
