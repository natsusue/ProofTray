package org.prooftray.app.camera

import android.net.Network
import android.os.SystemClock
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.prooftray.app.domain.AppSettings

internal class WifiSelection(val network: Network, val id: WifiRouteId? = null)
internal class WifiRoute(val connection: CameraConnection, val binding: CameraWifiSession, val network: Network, val host: String)
internal class CameraIdentity(val source: String, val id: String?, val owner: WifiRecoveryOwner)

/** A retained route can cross connection generations, never controllers or camera identities. */
internal class WifiLease<P>(val route: WifiRoute, val plan: P, val identity: CameraIdentity, val networkId: WifiRouteId?) {
    val owner get() = identity.owner

    fun onOriginalRoute(network: CameraNetwork): Boolean {
        if (!network.owns(route.binding)) return false
        val current = route.binding.current() ?: return false
        return current.network == route.network && current.usable && networkId?.conflicts(current.id) != true
    }

    fun matches(host: CameraSessionHost, request: CameraConnection?, station: CameraEndpoint?): Boolean {
        val camera = host.camera.value
        val options = host.settings.state.value
        if (!camera.connected || camera.connecting || camera.manuallyDisconnected || camera.recovering ||
            owner.sourceId != camera.sourceId || owner.selectedId != options.selectedCameraId ||
            host.wifiSession() == null || !onOriginalRoute(host.network)) return false
        if (request == null) {
            val selected = options.selectedCamera ?: return false
            if (selected.make != camera.make) return false
            camera.activeCameraId?.let { return it == selected.id }
            return selected.wifiSourceId.isNotBlank() && selected.wifiSourceId == camera.sourceId
        }
        if (station?.network != null && station.network != route.network) return false
        val currentAp = request.mode == CameraMode.AP && request.host.isBlank() && request.ssid.isEmpty() &&
            runCatching { host.network.wifi() == route.network }.getOrDefault(false)
        return request.matchesLiveRoute(route.connection, route.host, networkId, currentAp)
    }

    fun canRecover(host: CameraSessionHost, error: Throwable): Boolean {
        if (host.changingSelection || error is CancellationException) return false
        val camera = host.camera.value
        val options = host.settings.state.value
        val pending = host.pendingWifi(owner.sourceId)
        if (!camera.recovering) return owner.allows(camera, options, host.foreground, SystemClock.elapsedRealtime(), error, pending)
        // An EOF followed by onLost for the retained route is still the original outage.
        if (!host.network.owns(route.binding) || !owner.canContinue(camera, options, host.foreground, pending)) return false
        return error is CameraNetworkLost || (route.binding.networkLost && recoverableWifiFailure(error))
    }

    fun retainedFor(error: Throwable, network: CameraNetwork) = error !is CameraNetworkLost && onOriginalRoute(network)
}

internal fun CameraSession.checkRecovery() {
    checkCurrent()
    val previous = recovery ?: return
    if (host.changingSelection || !previous.canContinue(host.camera.value, host.settings.state.value, host.foreground,
            host.pendingWifi(previous.sourceId))) {
        throw CancellationException("已停止自动重连")
    }
}

internal fun CameraSession.returningRoute(previous: WifiLease<*>): WifiRouteId = locked {
    checkRecovery()
    host.network.release()
    previous.networkId ?: throw IOException("无法确认原 Wi-Fi，请在前台重新连接相机")
}

internal suspend fun CameraSession.awaitWifiRelease() {
    val cleanup = host.network.pendingCleanup() ?: return
    progress(ConnectionPhase.PHONE_WIFI, "正在等待上一次相机网络释放")
    cleanup.join()
    checkRecovery()
}

/** Android network acquisition only. The controller chooses discovery, deadlines and fallback. */
internal suspend fun <T> CameraSession.acquireWifi(
    config: CameraConnection, preferred: WifiSelection?, returning: WifiRouteId?, timeoutMillis: Int?,
    resolve: suspend (CameraWifiSession, Network) -> T
): T {
    progress(ConnectionPhase.PHONE_WIFI, when {
        returning != null -> "等待原 Wi-Fi 恢复，断点已保留"
        config.ssid.isNotEmpty() -> "正在连接热点，出现系统提示时请确认"
        else -> "正在检查手机 Wi-Fi"
    })
    currentCoroutineContext().ensureActive()
    val binding = locked {
        checkRecovery()
        host.network.bind(config, preferred, returning, timeoutMillis) { owner, error ->
            // A recovery may retain the original Android callback. A new binding always has its own callback.
            host.scope.launch {
                synchronized(host) {
                    if (host.network.owns(owner)) host.active?.fail(error)
                }
            }
        }
    }
    try {
        return binding.acquire {
            val route = host.network.awaitRoute(binding, timeoutMillis, returning)
            checkRecovery()
            val result = resolve(binding, route)
            if (!binding.activeOn(route)) throw CameraNetworkLost()
            result
        }
    } catch (error: IOException) {
        currentCoroutineContext().ensureActive()
        val lost = preferred != null && !binding.activeOn(preferred.network)
        locked { host.network.release(binding) }
        if (lost && error !is CameraNetworkLost) throw CameraNetworkLost()
        throw error
    }
}

/** A direct connection's deadline covers both the Android request and the caller's PTP handshake. */
internal suspend fun CameraSession.withDirectRoute(
    config: CameraConnection, station: CameraEndpoint?, previous: WifiLease<*>?, open: suspend (WifiRoute) -> Unit
) {
    if (previous != null) {
        delay(1000)
        checkRecovery()
        if (previous.onOriginalRoute(host.network)) return open(previous.route)
    }
    val returning = previous?.let { returningRoute(it) }
    val preferred = if (returning == null) station?.network?.let { WifiSelection(it) } else null
    awaitWifiRelease()
    val timer = if (previous == null && config.mode == CameraMode.AP && config.ssid.isNotEmpty()) {
        deadline(180_000, "等待机身热点和传图会话超时")
    } else null
    try {
        val route = acquireWifi(config, preferred, returning, timeoutMillis = null) { binding, network ->
            val address = config.host.trim().ifEmpty {
                check(config.mode == CameraMode.AP) { "STA 模式请填相机 IP，或从发现列表选择相机" }
                host.network.hotspotAddress(binding, preferDhcp = true)
            }
            WifiRoute(config, binding, network, address)
        }
        open(route)
    } finally { timer?.cancel() }
}

internal fun CameraSession.verifyCamera(
    cameraId: String?, expectedSerial: String?, fallback: String? = null, registration: Boolean = false, matchBySerial: Boolean = false
): CameraIdentity {
    checkRecovery()
    val session = checkNotNull(link?.takeIf { it.connected }) { "连接已取消或会话已结束" }
    val serial = cameraSerial(session.device.optString("serial"))
    check(cameraSerialMatches(serial, expectedSerial)) { "Wi-Fi 相机与已连接的蓝牙相机不一致，已停止连接" }
    val source = serial?.let { "${session.device.optString("model")}:$it" } ?: fallback ?: "session:${UUID.randomUUID()}"
    val saved = host.settings.state.value
    if (recovery != null) {
        check(source == recovery.sourceId && saved.selectedCameraId == recovery.selectedId) { "恢复连接时机身身份发生变化，未继续传输" }
    }
    val id = cameraId ?: saved.cameraForSource(session.make, source, serial, matchBySerial)
    if (id != null) {
        val expected = saved.cameras.firstOrNull { it.id == id }
        check(expected != null && expected.make == session.make && cameraSerialMatches(serial, cameraSerial(expected.serial))) {
            "Wi-Fi 相机与所选机身不一致，请核对后重试"
        }
        host.settings.markConnected(id, serial, source)
    }
    val owner = WifiRecoveryOwner(source, saved.selectedCameraId, SystemClock.elapsedRealtime(), recovery != null, registration)
    return CameraIdentity(source, id, owner)
}

private fun AppSettings.cameraForSource(make: CameraMake, source: String, serial: String?, matchBySerial: Boolean): String? {
    if (source.startsWith("session:")) return null
    return cameras.singleOrNull {
        if (it.make != make) return@singleOrNull false
        if (it.wifiSourceId.isNotBlank()) return@singleOrNull it.wifiSourceId == source
        val known = cameraSerial(it.serial)
        matchBySerial && known != null && serial != null && cameraSerialMatches(known, serial)
    }?.id
}
