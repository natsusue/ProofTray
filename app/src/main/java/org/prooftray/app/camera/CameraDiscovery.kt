package org.prooftray.app.camera

import android.content.Context
import android.net.Network
import android.util.Log
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class CameraEndpoint(
    val name: String, val host: String, val port: Int = 15740, val make: CameraMake = CameraMake.OTHER, val registration: Boolean = false,
    val guid: String? = null, val sonyId: UUID? = null, val description: URI? = null,
    // Only the controller that ran discovery can reuse this route. It is never serialized to the UI or disk.
    internal val network: Network? = null, internal val sonyInfo: SonyDescription? = null,
    val sonyWifiPairing: Boolean = sonyInfo?.pairingRequired == true && !sonyInfo.ssh.equals("Enable", true),
    val sonyWifiRejected: Boolean = false
)

/** The manual picker merges results only. Each discovery task owns its lifecycle and multicast lock. */
internal class CameraDiscovery(
    context: Context, private val scope: CoroutineScope, identities: CameraIdentityStore, private val network: CameraNetwork,
    private val discoveryError: (String) -> Unit
) {
    private val stations = NikonStationDiscovery(context, scope, identities, network, discoveryError)
    private val nearby = MutableStateFlow<List<CameraEndpoint>>(emptyList())
    private var search: Job? = null
    val endpoints = combine(stations.endpoints, nearby, identities.rejectedSonyWifi) { mdns, ssdp, rejected ->
        mdns + ssdp.map { endpoint ->
            if (endpoint.sonyId != null && endpoint.sonyWifiPairing && sonyWifiKey(endpoint.sonyId) in rejected) {
                endpoint.copy(sonyWifiRejected = true)
            } else endpoint
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    @Synchronized fun discover() {
        stopDiscovery()
        nearby.value = emptyList()
        search = scope.launch {
            val owner = coroutineContext[Job]
            try {
                network.discoverSony { endpoint ->
                    synchronized(this@CameraDiscovery) {
                        if (owner === search) nearby.update { list ->
                            val others = list.filterNot {
                                (it.host == endpoint.host && it.port == endpoint.port) ||
                                    (it.sonyId != null && endpoint.sonyId != null && sonyNetworkMatches(it.sonyId, endpoint.sonyId))
                            }
                            (others + endpoint).takeLast(100)
                        }
                    }
                }
            } catch (stop: CancellationException) { throw stop }
            catch (failure: Exception) {
                Log.i("ProofTray.Camera", "SSDP unavailable: ${failure.javaClass.simpleName}")
            }
        }
        try { stations.discover() }
        catch (error: RuntimeException) { discoveryError(error.message ?: "局域网搜索启动失败") }
    }

    @Synchronized fun stopDiscovery() {
        search?.cancel()
        search = null
        stations.stopDiscovery()
    }
}
