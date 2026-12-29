package org.prooftray.app.camera

import android.content.Context
import android.net.Network
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import org.prooftray.app.camera.nikon.NikonStationDiscovery
import org.prooftray.app.camera.sony.SonyDescription
import org.prooftray.app.camera.sony.SonyStationDiscovery

data class CameraEndpoint(
    val name: String, val host: String, val port: Int = 15740, val make: CameraMake = CameraMake.OTHER, val registration: Boolean = false,
    val guid: String? = null, val sonyId: UUID? = null, val description: URI? = null,
    // Only the controller that ran discovery can reuse this route. It is never serialized to the UI or disk.
    internal val network: Network? = null, internal val sonyInfo: SonyDescription? = null,
    val sonyWifiPairing: Boolean = sonyInfo?.pairingRequired == true && !sonyInfo.ssh.equals("Enable", true),
    val sonyWifiRejected: Boolean = false
)

/** Merge the results of the two independent discovery sessions for the manual picker. */
internal class CameraDiscovery(
    context: Context, scope: CoroutineScope, identities: CameraIdentityStore, network: CameraNetwork,
    private val discoveryError: (String) -> Unit
) {
    private val stations = NikonStationDiscovery(context, scope, identities.nikon, network, discoveryError)
    private val devices = SonyStationDiscovery(scope, identities.sony, network)
    val endpoints = combine(stations.endpoints, devices.endpoints) { mdns, ssdp -> mdns + ssdp }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    @Synchronized fun discover() {
        stopDiscovery()
        devices.discover()
        try { stations.discover() }
        catch (error: RuntimeException) { discoveryError(error.message ?: "局域网搜索启动失败") }
    }

    @Synchronized fun stopDiscovery() {
        devices.stopDiscovery()
        stations.stopDiscovery()
    }
}
