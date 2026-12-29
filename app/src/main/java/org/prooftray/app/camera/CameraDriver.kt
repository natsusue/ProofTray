package org.prooftray.app.camera

import org.prooftray.app.domain.AppSettings
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.SavedCamera

/** A manual IP was identified on already-open sockets. Publish only after the vendor handshake completes. */
internal class IdentifiedCamera(val protocol: PtpSession, val publish: () -> Unit)

/** Commands the picker and Android services can route without knowing a vendor's connection sequence. */
internal interface CameraDriver {
    fun knownCamera(device: BleCamera, saved: AppSettings): SavedCamera?
    fun pair(device: BleCamera, known: SavedCamera?, repair: Boolean)
    fun identified(attempt: CameraSession, ptp: PtpLink, route: WifiRoute, standardOpen: Boolean): IdentifiedCamera
    fun reuse(request: CameraConnection?, station: CameraEndpoint?): Boolean
    fun connect(config: CameraConnection, station: CameraEndpoint?)
    fun wakeWifi()
    fun disconnectControl()
    suspend fun awaitControlIdle()
    fun clearDeviceState()
    fun wifiReleased() = Unit
    fun transferServiceStopped()
    fun restoreVisibleStandby()
    fun resumeAutomatic()
    fun resumeLocation() = Unit
    fun setVisible(visible: Boolean) = Unit
    fun manualVariant(options: AppSettings): DownloadVariant
    suspend fun location(owner: Any, selected: AppSettings, current: () -> Boolean): CameraLocationChannel?
}
