package org.prooftray.app.camera.nikon

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.prooftray.app.camera.CameraBrowseSession
import org.prooftray.app.camera.CameraLocationChannel
import org.prooftray.app.camera.CameraLocationFix
import org.prooftray.app.camera.NativePtp

private fun nikonLocationPayload(fix: CameraLocationFix?): ByteArray =
    if (fix == null) NativePtp.location(0.0, 0.0, Double.NaN, 0, 0, false)
    else NativePtp.location(fix.latitude, fix.longitude, fix.altitude, fix.timeMillis, 0, true)

internal abstract class NikonLocationChannel(owner: Any, private val reports: NikonReports) :
    CameraLocationChannel(owner, 60_000_000_000L, "等待相机位置请求，GPS 处于待机") {
    override fun sampling(active: Boolean) {
        if (active) reports.locationSample.set(this) else reports.locationSample.compareAndSet(this, null)
    }
}

internal class NikonBleLocationChannel(
    owner: Any, reports: NikonReports, private val ble: NikonBle, private val session: Int, private val selected: () -> Boolean
) : NikonLocationChannel(owner, reports) {
    private var sent = false
    override fun isCurrent() = selected() && ble.locationSession() == session
    override fun requested(manual: Boolean) = manual || ble.state.value.locationRequested
    override suspend fun send(fix: CameraLocationFix): String {
        sent = true
        ble.updateLocation(nikonLocationPayload(fix), session)
        return "BLE"
    }
    override suspend fun clear() {
        if (sent && ble.locationSession() == session) ble.updateLocation(nikonLocationPayload(null), session)
        sent = false
    }
}

internal class NikonWifiLocationChannel(
    owner: Any, reports: NikonReports, private val wifi: CameraBrowseSession, private val requests: Mutex,
    private val currentWifi: () -> CameraBrowseSession?, private val selected: () -> Boolean
) : NikonLocationChannel(owner, reports) {
    private var sent = false
    private fun sameSession() = currentWifi()?.let { it.link === wifi.link && it.generation == wifi.generation } == true
    override fun isCurrent() = selected() && sameSession()
    override fun requested(manual: Boolean) = true
    override suspend fun send(fix: CameraLocationFix): String = requests.withLock {
        check(isCurrent()) { "相机会话已更换" }
        sent = true
        wifi.link.nikon.updateLocation(nikonLocationPayload(fix))
        "Wi-Fi"
    }
    override suspend fun clear() = requests.withLock {
        if (sent && sameSession()) wifi.link.nikon.updateLocation(nikonLocationPayload(null))
        sent = false
    }
}
