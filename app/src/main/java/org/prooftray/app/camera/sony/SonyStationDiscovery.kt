package org.prooftray.app.camera.sony

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.prooftray.app.camera.CameraEndpoint
import org.prooftray.app.camera.CameraNetwork

/** Discovery owns its SSDP listener. A cancelled search cannot publish into the next result list. */
internal class SonyStationDiscovery(
    private val scope: CoroutineScope, private val identities: SonyIdentity, private val network: CameraNetwork
) {
    private val nearby = MutableStateFlow<List<CameraEndpoint>>(emptyList())
    private var search: Job? = null
    val endpoints = combine(nearby, identities.rejectedSonyWifi) { ssdp, rejected ->
        ssdp.map { endpoint ->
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
                    synchronized(this@SonyStationDiscovery) {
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
    }

    @Synchronized fun stopDiscovery() {
        search?.cancel()
        search = null
    }
}
