package org.prooftray.app.camera.nikon

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import java.io.IOException
import java.net.Inet4Address
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.camera.CameraEndpoint
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraNetwork

internal fun stationEndpoint(name: String, host: String, port: Int, apps: ByteArray?): CameraEndpoint =
    when (apps?.toString(Charsets.US_ASCII)) {
        "NSPP" -> CameraEndpoint(name, host, port, CameraMake.NIKON, registration = true)
        "NSCC" -> CameraEndpoint(name, host, port, CameraMake.NIKON)
        else -> CameraEndpoint(name, host, port)
    }

@Suppress("DEPRECATION")
internal class NikonStationDiscovery(
    context: Context, private val scope: CoroutineScope, private val identities: NikonIdentity, private val routes: CameraNetwork,
    private val discoveryError: (String) -> Unit
) {
    private data class ServiceKey(val name: String, val network: Network?)
    private class Discovery(val generation: Int, val key: ServiceKey, val service: NsdServiceInfo)
    private val nsd = context.getSystemService(NsdManager::class.java)
    @Volatile private var discoveryGeneration = 0
    private var discoveryJob: Job? = null
    private var discoveryLock: WifiManager.MulticastLock? = null
    private var stationDiscovery: NsdManager.DiscoveryListener? = null
    private val mutableEndpoints = MutableStateFlow<List<CameraEndpoint>>(emptyList())
    val endpoints = mutableEndpoints.asStateFlow()
    private val toResolve = Channel<Discovery>(32)
    private val pending = mutableMapOf<ServiceKey, Discovery>()

    init {
        scope.launch {
            for (candidate in toResolve) {
                if (!synchronized(this@NikonStationDiscovery) { pending[candidate.key] === candidate }) continue
                try {
                    val result = CompletableDeferred<NsdServiceInfo>()
                    nsd.resolveService(candidate.service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, code: Int) { result.completeExceptionally(IOException("mDNS 解析失败 $code")) }
                        override fun onServiceResolved(info: NsdServiceInfo) { result.complete(info) }
                    })
                    val info = withTimeoutOrNull(8000) { result.await() } ?: continue
                    resolved(candidate, info)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    Log.i("ProofTray.Camera", "PTP service resolution failed: ${error.javaClass.simpleName}")
                } finally {
                    synchronized(this@NikonStationDiscovery) { pending.remove(candidate.key, candidate) }
                }
            }
        }
    }

    private fun NsdServiceInfo.key() = ServiceKey(serviceName, if (Build.VERSION.SDK_INT >= 33) network else null)

    @Synchronized private fun resolved(candidate: Discovery, info: NsdServiceInfo) {
        if (pending[candidate.key] !== candidate || candidate.generation != discoveryGeneration) return
        if (info.port !in 1..65535 || info.serviceName != candidate.key.name) return
        val network = info.key().network ?: candidate.key.network
        if (candidate.key.network != null && candidate.key.network != network) return
        val address = if (Build.VERSION.SDK_INT >= 34) {
            info.hostAddresses.firstOrNull { it is Inet4Address } ?: info.hostAddresses.firstOrNull()
        } else info.host
        val host = address?.hostAddress ?: return
        val endpoint = stationEndpoint(info.serviceName, host, info.port, info.attributes["apps"])
        if (endpoint.make != CameraMake.NIKON) return
        val guid = info.attributes["guid"]?.takeIf { it.isNotEmpty() }?.let { Base64.getEncoder().encodeToString(it) }
        val station = endpoint.copy(guid = guid, network = network)
        if (station.registration || identities.registered(station)) addEndpoint(candidate.generation, station)
    }

    @Synchronized
    private fun addEndpoint(generation: Int, endpoint: CameraEndpoint) {
        if (generation != discoveryGeneration) return
        val previous = mutableEndpoints.value.firstOrNull {
            (it.host == endpoint.host && it.port == endpoint.port) || (endpoint.make == CameraMake.NIKON && it.make == endpoint.make &&
                it.name == endpoint.name)
        }
        if (previous == endpoint) return
        mutableEndpoints.update { items -> (items.filterNot { it == previous } + endpoint).takeLast(30) }
        if (endpoint.make == CameraMake.NIKON) scheduleDiscoveryEnd(generation)
    }

    private fun scheduleDiscoveryEnd(generation: Int) {
        discoveryJob?.cancel()
        discoveryJob = scope.launch {
            delay(180_000)
            synchronized(this@NikonStationDiscovery) { if (generation == discoveryGeneration) stopDiscovery() }
        }
    }

    @Synchronized
    fun discover() {
        stopDiscovery()
        mutableEndpoints.value = emptyList()
        val generation = discoveryGeneration
        discoveryLock = routes.acquireMulticast()
        try { startDiscovery(generation) } catch (failure: Exception) {
            stopDiscovery()
            throw failure
        }
    }

    private fun startDiscovery(generation: Int) {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onServiceFound(info: NsdServiceInfo) {
                synchronized(this@NikonStationDiscovery) {
                    if (generation != discoveryGeneration || stationDiscovery !== this) return
                    val key = info.key()
                    if (key in pending) return
                    val candidate = Discovery(generation, key, info)
                    if (toResolve.trySend(candidate).isSuccess) pending[key] = candidate
                }
            }
            override fun onServiceLost(info: NsdServiceInfo) {
                synchronized(this@NikonStationDiscovery) {
                    if (generation != discoveryGeneration || stationDiscovery !== this) return
                    val key = info.key()
                    pending.remove(key)
                    mutableEndpoints.update { items -> items.filterNot {
                        it.make == CameraMake.NIKON && it.name == key.name && (key.network == null || key.network == it.network)
                    } }
                }
            }
            override fun onStartDiscoveryFailed(type: String, error: Int) {
                synchronized(this@NikonStationDiscovery) {
                    if (generation != discoveryGeneration || stationDiscovery !== this) return
                    stationDiscovery = null
                    discoveryError("尼康局域网搜索启动失败（$error），请重试或手动填写机身 IP")
                    stopDiscovery()
                }
            }
            override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
        }
        stationDiscovery = listener
        nsd.discoverServices("_ptp._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        scheduleDiscoveryEnd(generation)
    }

    @Synchronized
    fun stopDiscovery() {
        discoveryGeneration++
        pending.clear()
        while (toResolve.tryReceive().isSuccess) { /* Discard unresolved services from the old search. */ }
        discoveryJob?.cancel()
        discoveryJob = null
        stationDiscovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        stationDiscovery = null
        routes.releaseMulticast(discoveryLock)
        discoveryLock = null
    }
}
