package org.prooftray.app.camera

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.util.Base64
import java.util.UUID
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

data class CameraEndpoint(
    val name: String, val host: String, val port: Int = 15740, val make: CameraMake = CameraMake.OTHER, val registration: Boolean = false,
    val guid: String? = null, val sonyId: UUID? = null, val description: URI? = null
)

internal fun stationEndpoint(name: String, host: String, port: Int, apps: ByteArray?): CameraEndpoint =
    when (apps?.toString(Charsets.US_ASCII)) {
        "NSPP" -> CameraEndpoint(name, host, port, CameraMake.NIKON, registration = true)
        "NSCC" -> CameraEndpoint(name, host, port, CameraMake.NIKON)
        else -> CameraEndpoint(name, host, port)
    }

@Suppress("DEPRECATION")
internal class CameraNetwork(context: Context, private val scope: CoroutineScope, private val identities: CameraIdentityStore) {
    private data class Discovery(val generation: Int, val service: NsdServiceInfo)
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val wifiManager = context.applicationContext.getSystemService(WifiManager::class.java)
    private val nsd = context.getSystemService(NsdManager::class.java)
    private var binding: CameraWifiSession? = null
    private var sonyRoute: Network? = null
    private var previousRoute: Network? = null
    @Volatile private var discoveryGeneration = 0
    private var discoveryJob: Job? = null
    private var sonyDiscovery: Job? = null
    private var discoveryLock: WifiManager.MulticastLock? = null
    private var stationDiscovery: NsdManager.DiscoveryListener? = null
    private val mutableEndpoints = MutableStateFlow<List<CameraEndpoint>>(emptyList())
    val endpoints = mutableEndpoints.asStateFlow()
    private val toResolve = Channel<Discovery>(32)

    init {
        scope.launch {
            for (candidate in toResolve) {
                if (candidate.generation != discoveryGeneration) continue
                runCatching {
                    val result = CompletableDeferred<NsdServiceInfo>()
                    nsd.resolveService(candidate.service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, code: Int) { result.completeExceptionally(IOException("mDNS 解析失败 $code")) }
                        override fun onServiceResolved(info: NsdServiceInfo) { result.complete(info) }
                    })
                    val info = withTimeoutOrNull(8000) { result.await() } ?: return@runCatching
                    if (candidate.generation != discoveryGeneration) return@runCatching
                    val host = info.host?.hostAddress ?: return@runCatching
                    if (info.port !in 1..65535) return@runCatching
                    val endpoint = stationEndpoint(info.serviceName, host, info.port, info.attributes["apps"])
                    if (endpoint.make != CameraMake.NIKON) return@runCatching
                    val guid = info.attributes["guid"]?.takeIf { it.isNotEmpty() }?.let { Base64.getEncoder().encodeToString(it) }
                    val station = endpoint.copy(guid = guid)
                    if (station.registration || identities.registered(station)) addEndpoint(candidate.generation, station)
                }
            }
        }
    }

    private fun acquireMulticast(): WifiManager.MulticastLock? = try {
        wifiManager?.createMulticastLock("ProofTray:camera-discovery")?.apply { setReferenceCounted(false); acquire() }
    } catch (_: SecurityException) { null }

    private fun releaseMulticast(lock: WifiManager.MulticastLock?) {
        if (lock != null) runCatching { if (lock.isHeld) lock.release() }
    }

    suspend fun findSony(network: Network, id: UUID?): SonyLanCamera {
        val lock = acquireMulticast()
        return try { findSonyCamera(network, id) } finally { releaseMulticast(lock) }
    }

    fun wifi(): Network {
        val candidates = manager.allNetworks.filter {
            val capabilities = manager.getNetworkCapabilities(it)
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        manager.activeNetwork?.takeIf { it in candidates }?.let { return it }
        return candidates.singleOrNull() ?: error(if (candidates.isEmpty()) {
            "手机尚未连接 Wi-Fi；请连接相机热点，或让手机与相机进入同一局域网"
        } else "手机存在多个 Wi-Fi 网络，请使用自动连接相机热点入口")
    }

    suspend fun awaitAddress(network: Network) {
        withTimeoutOrNull(6000) {
            while (true) {
                if (manager.getLinkProperties(network)?.linkAddresses?.any { it.address is Inet4Address } == true) return@withTimeoutOrNull true
                delay(100)
            }
        } ?: throw IOException("Wi-Fi 已响应，但尚未分配 IPv4 地址，请重试")
    }

    suspend fun hotspotAddress(network: Network, preferDhcp: Boolean): String {
        repeat(24) {
            val props = manager.getLinkProperties(network)
            if (props != null) {
                val dhcp = when {
                    !preferDhcp -> null
                    Build.VERSION.SDK_INT >= 30 -> props.dhcpServerAddress
                    else -> matchingDhcpServer(props)
                }
                val routes = props.routes.filter { it.hasGateway() && it.gateway is Inet4Address }
                val gateway = routes.firstOrNull { it.isDefaultRoute }?.gateway ?: routes.mapNotNull { it.gateway }.distinct().singleOrNull()
                listOfNotNull(dhcp, gateway).firstOrNull { !it.isAnyLocalAddress && !it.isLoopbackAddress && !it.isMulticastAddress }
                    ?.hostAddress?.let { return it }
            }
            delay(200)
        }
        throw IOException("已连上热点，但尚未取得机身地址，请重试或在手动连接中填写相机 IP")
    }

    private fun matchingDhcpServer(props: LinkProperties): InetAddress? {
        // Android 10 exposes a global lease. Use it only when its client address is on this particular Network.
        val lease = wifiManager?.dhcpInfo ?: return null
        return if (lease.serverAddress != 0 && props.linkAddresses.any { it.address == ipv4(lease.ipAddress) }) ipv4(lease.serverAddress) else null
    }

    private fun ipv4(value: Int): InetAddress = InetAddress.getByAddress(ByteArray(4) { (value ushr (8 * it)).toByte() })

    fun matchingSonyWifi(targetSsid: String, targetBssid: String?, sharedLan: Boolean = false): Network? {
        fun WifiInfo.matches() = ssid?.removeSurrounding("\"") == targetSsid &&
            (targetBssid == null || targetBssid.equals(bssid, true))
        return try {
            val routes = manager.allNetworks.mapNotNull { route ->
                val capabilities = manager.getNetworkCapabilities(route) ?: return@mapNotNull null
                if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    return@mapNotNull null
                }
                // A local-only network's lifetime belongs to its request. Reacquire it if the previous session just released its callback.
                if (!sharedLan && !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
                route to (capabilities.transportInfo as? WifiInfo)
            }
            val matches = routes.filter { it.second?.matches() == true }
            if (matches.isNotEmpty()) return matches.singleOrNull()?.first
            // Older Android versions may only expose the current SSID through WifiManager.
            val route = routes.singleOrNull()?.first ?: return null
            val info = wifiManager?.connectionInfo ?: return null
            val props = manager.getLinkProperties(route) ?: return null
            route.takeIf { info.matches() && info.ipAddress != 0 && props.linkAddresses.any { it.address == ipv4(info.ipAddress) } }
        } catch (_: SecurityException) { null }
    }

    fun checkApSecurity(security: CameraWifiSecurity) {
        val wifi = checkNotNull(wifiManager) { "手机未提供 Wi-Fi 服务" }
        check(wifi.isWifiEnabled) { "请先开启手机 Wi-Fi，再连接相机热点" }
        val requiresSae = security == CameraWifiSecurity.WPA3 || (security == CameraWifiSecurity.WPA2_WPA3 && Build.VERSION.SDK_INT == 29)
        check(!requiresSae || wifi.isWpa3SaeSupported) { "手机不支持该热点的加密方式，请在机身选择 WPA2 后重试" }
    }

    private fun hotspotRequest(ssid: String, password: String, security: CameraWifiSecurity, bssid: String?): NetworkRequest {
        checkApSecurity(security)
        val specifier = WifiNetworkSpecifier.Builder().setSsid(ssid).apply {
            bssid?.let { setBssid(MacAddress.fromString(it)) }
            when (security) {
                CameraWifiSecurity.OPEN -> Unit
                CameraWifiSecurity.WPA2 -> setWpa2Passphrase(password)
                CameraWifiSecurity.WPA3 -> setWpa3Passphrase(password)
                CameraWifiSecurity.WPA2_WPA3 -> {
                    if (wifiManager?.isWpa3SaeSupported == true) setWpa3Passphrase(password) else setWpa2Passphrase(password)
                }
            }
        }.build()
        return NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(specifier).build()
    }

    @Synchronized
    fun bind(config: CameraConnection, preferred: Network?, lost: (CameraWifiSession, Throwable) -> Unit): CameraWifiSession {
        check(binding == null) { "上一次系统热点连接仍在进行" }
        val fixed = preferred ?: when {
            config.mode != CameraMode.AP || config.ssid.isEmpty() -> wifi()
            config.sonyCamera -> matchingSonyWifi(config.ssid, config.bssid)
            else -> null
        }
        val callback = CameraWifiSession(fixed, config.sonyCamera, lost)
        try {
            if (fixed == null) {
                manager.requestNetwork(hotspotRequest(config.ssid, config.password, config.security, config.bssid), callback)
            } else {
                val watch = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
                manager.registerNetworkCallback(watch, callback)
            }
        } catch (error: SecurityException) {
            throw IOException("Android 未允许连接热点，请在应用设置中允许附近设备权限后重试", error)
        }
        binding = callback
        return callback
    }

    @Synchronized fun owns(session: CameraWifiSession) = binding === session

    @Synchronized fun retaining(route: Network): Boolean = try {
        binding?.activeOn(route) == true && manager.getNetworkCapabilities(route)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    } catch (_: SecurityException) { false }

    fun routeId(route: Network): WifiRouteId? = try {
        val caps = manager.getNetworkCapabilities(route)
        val properties = manager.getLinkProperties(route)
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            null
        } else {
            val current = wifiManager?.connectionInfo?.takeIf { wifi ->
                wifi.ipAddress != 0 && properties?.linkAddresses?.any { it.address == ipv4(wifi.ipAddress) } == true
            }
            val info = caps.transportInfo as? WifiInfo
            listOfNotNull(info, current).firstNotNullOfOrNull { wifi ->
                val name = wifi.ssid?.removeSurrounding("\"")?.takeUnless { it.isBlank() || it.equals("<unknown ssid>", true) }
                val hardware = wifi.bssid?.takeUnless { it == "02:00:00:00:00:00" || it == "00:00:00:00:00:00" }
                name?.let { WifiRouteId(it, hardware) }
            }
        }
    } catch (_: SecurityException) { null }

    /** Passive observation only. A fresh hotspot request requiring user consent belongs to the foreground UI. */
    suspend fun awaitReturn(expected: WifiRouteId): Network {
        val available = CompletableDeferred<Network>()
        val watch = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            private fun checkRoute(route: Network) {
                if (available.isActive && expected.matches(routeId(route))) available.complete(route)
            }
            override fun onAvailable(network: Network) = checkRoute(network)
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = checkRoute(network)
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = checkRoute(network)
        }
        manager.registerNetworkCallback(watch, callback)
        return try {
            withTimeoutOrNull(45_000) { available.await() } ?: throw IOException("原 Wi-Fi 未恢复，请在前台重新连接相机")
        } finally {
            available.cancel()
            runCatching { manager.unregisterNetworkCallback(callback) }
        }
    }

    /** Bind only for the active Sony IP session, after discovery and before opening SSH or PTP. */
    @Synchronized fun bindSony(session: CameraWifiSession, route: Network) {
        check(binding === session) { "相机网络已变化" }
        val previous = manager.boundNetworkForProcess
        if (previous == route || (previous == null && manager.activeNetwork == route)) return
        if (!manager.bindProcessToNetwork(route)) throw IOException("未能切换到索尼相机网络")
        previousRoute = previous
        sonyRoute = route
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
            synchronized(this@CameraNetwork) { if (generation == discoveryGeneration) stopDiscovery() }
        }
    }

    @Synchronized
    fun discover() {
        stopDiscovery()
        mutableEndpoints.value = emptyList()
        val generation = discoveryGeneration
        discoveryLock = acquireMulticast()
        try { startDiscovery(generation) } catch (failure: Exception) {
            stopDiscovery()
            throw failure
        }
    }

    private fun startDiscovery(generation: Int) {
        sonyDiscovery = scope.launch {
            try {
                withTimeoutOrNull(30_000) {
                    discoverSonyCameras(wifi()).collect { camera ->
                        addEndpoint(generation, CameraEndpoint(camera.name, camera.host, make = CameraMake.SONY,
                            sonyId = camera.id, description = camera.service))
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: IOException) { /* The manual address field remains available on networks blocking SSDP. */ }
            catch (_: IllegalStateException) { /* No unique Wi-Fi network selected. */ }
            catch (_: SecurityException) { /* Local network discovery is unavailable. */ }
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onServiceFound(info: NsdServiceInfo) {
                if (generation == discoveryGeneration) toResolve.trySend(Discovery(generation, info))
            }
            override fun onServiceLost(info: NsdServiceInfo) {
                if (generation != discoveryGeneration) return
                mutableEndpoints.update { items -> items.filterNot { it.make == CameraMake.NIKON && it.name == info.serviceName } }
            }
            override fun onStartDiscoveryFailed(type: String, error: Int) = Unit
            override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
        }
        stationDiscovery = listener
        nsd.discoverServices("_ptp._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        scheduleDiscoveryEnd(generation)
    }

    @Synchronized
    fun stopDiscovery() {
        discoveryGeneration++
        sonyDiscovery?.cancel()
        sonyDiscovery = null
        discoveryJob?.cancel()
        discoveryJob = null
        stationDiscovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        stationDiscovery = null
        releaseMulticast(discoveryLock)
        discoveryLock = null
    }

    @Synchronized
    fun release() {
        val previous = binding ?: return
        binding = null
        previous.release()
        sonyRoute?.let { owned ->
            runCatching { if (manager.boundNetworkForProcess == owned) manager.bindProcessToNetwork(previousRoute) }
            sonyRoute = null
            previousRoute = null
        }
        runCatching { manager.unregisterNetworkCallback(previous) }
    }
}
