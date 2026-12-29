package org.prooftray.app.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.util.Log
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Own Android callbacks and process routing. Discovery and radio selection are controlled by the caller. */
@Suppress("DEPRECATION")
internal class CameraNetwork(private val context: Context, private val scope: CoroutineScope) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val wifiManager = context.applicationContext.getSystemService(WifiManager::class.java)
    private var binding: CameraWifiSession? = null
    private var processRoute: Network? = null
    private val retiring = mutableSetOf<ConnectivityManager.NetworkCallback>()
    private var cleanup: Job? = null

    fun acquireMulticast(): WifiManager.MulticastLock? = try {
        wifiManager?.createMulticastLock("ProofTray:camera-discovery")?.apply { setReferenceCounted(false); acquire() }
    } catch (_: SecurityException) { null }

    fun releaseMulticast(lock: WifiManager.MulticastLock?) {
        if (lock != null) runCatching { if (lock.isHeld) lock.release() }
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

    suspend fun awaitRoute(session: CameraWifiSession, timeoutMillis: Int?, returning: WifiRouteId?): Network {
        if (returning != null) {
            // Observe only. Automatic recovery must never open Android's hotspot consent sheet.
            return session.await(45_000) { it.usable && returning.matches(routeId(it)) }?.network
                ?: throw IOException("原 Wi-Fi 未恢复，请在前台重新连接相机")
        }
        if (session.requested) {
            session.await(timeoutMillis?.toLong() ?: 180_000L) { true }
                ?: throw IOException("等待 Android 连接机身热点超时，请在前台重试")
        }
        val route = session.await(6000) { it.usable } ?: throw IOException("相机 Wi-Fi 尚未取得可用的 IPv4 地址，请重试")
        if (session.expected?.conflicts(routeId(route)) == true) throw CameraNetworkLost()
        return route.network
    }

    suspend fun hotspotAddress(session: CameraWifiSession, preferDhcp: Boolean): String {
        fun address(route: CameraWifiRoute): String? {
            val props = route.properties ?: return null
            val dhcp = when {
                !preferDhcp -> null
                Build.VERSION.SDK_INT >= 30 -> props.dhcpServerAddress
                else -> matchingDhcpServer(props)
            }
            val routes = props.routes.filter { it.hasGateway() && it.gateway is Inet4Address }
            val gateway = routes.firstOrNull { it.isDefaultRoute }?.gateway ?: routes.mapNotNull { it.gateway }.distinct().singleOrNull()
            return listOfNotNull(dhcp, gateway).firstOrNull { !it.isAnyLocalAddress && !it.isLoopbackAddress && !it.isMulticastAddress }?.hostAddress
        }
        return session.await(4800) { it.usable && address(it) != null }?.let(::address)
            ?: throw IOException("已连上热点，但尚未取得机身地址，请重试或在手动连接中填写相机 IP")
    }

    private fun matchingDhcpServer(props: LinkProperties): InetAddress? {
        // Android 10 exposes a global lease. Use it only when its client address is on this particular Network.
        val lease = wifiManager?.dhcpInfo ?: return null
        return if (lease.serverAddress != 0 && props.linkAddresses.any { it.address == ipv4(lease.ipAddress) }) ipv4(lease.serverAddress) else null
    }

    private fun ipv4(value: Int): InetAddress = InetAddress.getByAddress(ByteArray(4) { (value ushr (8 * it)).toByte() })

    private fun observeWifi() = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()

    private fun includeLocation() = Build.VERSION.SDK_INT >= 31 &&
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    suspend fun selectWifi(expected: WifiRouteId, select: (List<Pair<Network, WifiRouteId>>, Network?) -> Network?): WifiSelection? {
        val candidates = try {
            manager.allNetworks.filterTo(mutableSetOf()) { network ->
                val caps = manager.getNetworkCapabilities(network) ?: return@filterTo false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
        } catch (_: SecurityException) { return null }
        if (candidates.isEmpty()) return null
        val session = CameraWifiSession(null, requested = false, includeLocation = includeLocation(), expected = expected)
        var registered = false
        try {
            manager.registerNetworkCallback(observeWifi(), session.callback)
            registered = true
            val visible = session.inspect(candidates).mapNotNull { route -> routeId(route)?.let { route.network to it } }
            val route = select(visible, manager.activeNetwork) ?: return null
            return WifiSelection(route, expected)
        } catch (_: SecurityException) {
            return null
        } finally {
            session.release()
            if (registered) unregister(session.callback)
        }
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
    fun bind(config: CameraConnection, preferred: WifiSelection?, returning: WifiRouteId?, timeoutMillis: Int?,
        lost: (CameraWifiSession, Throwable) -> Unit): CameraWifiSession {
        check(binding == null) { "上一次系统热点连接仍在进行" }
        check(retiring.isEmpty()) { "上一次相机网络仍未释放，请稍后重试" }
        val hotspot = if (config.mode == CameraMode.AP && config.ssid.isNotEmpty()) WifiRouteId(config.ssid, config.bssid) else null
        val fixed = when {
            returning != null -> null
            preferred != null -> preferred.network
            hotspot == null -> wifi()
            else -> null
        }
        val session = CameraWifiSession(fixed, fixed == null && returning == null, includeLocation(), returning ?: preferred?.id ?: hotspot, lost)
        try {
            if (session.requested) {
                val request = hotspotRequest(config.ssid, config.password, config.security, config.bssid)
                if (timeoutMillis != null) manager.requestNetwork(request, session.callback, timeoutMillis)
                else manager.requestNetwork(request, session.callback)
            } else manager.registerNetworkCallback(observeWifi(), session.callback)
        } catch (error: SecurityException) {
            throw IOException("Android 未允许连接热点，请在应用设置中允许附近设备权限后重试", error)
        }
        binding = session
        return session
    }

    @Synchronized fun owns(session: CameraWifiSession) = binding === session

    private fun routeId(route: CameraWifiRoute): WifiRouteId? {
        route.id?.let { return it }
        // Android 10 and 11 expose the current SSID through WifiManager. Verify the lease belongs to this network.
        if (Build.VERSION.SDK_INT >= 31) return null
        val info = try { wifiManager?.connectionInfo } catch (_: SecurityException) { null } ?: return null
        if (info.ipAddress == 0 || route.properties?.linkAddresses?.none { it.address == ipv4(info.ipAddress) } != false) return null
        return WifiRouteId.observed(info.ssid, info.bssid)
    }

    @Synchronized fun routeId(session: CameraWifiSession): WifiRouteId? {
        if (binding !== session) throw CameraNetworkLost()
        val route = session.current()?.takeIf { it.usable } ?: throw CameraNetworkLost()
        val observed = routeId(route)
        return session.expected?.confirmedBy(observed) ?: observed
    }

    @Synchronized fun bindProcess(session: CameraWifiSession, route: Network) {
        check(binding === session) { "相机网络已变化" }
        val previous = manager.boundNetworkForProcess
        if (previous == null && manager.activeNetwork == route) return
        if (previous == route) {
            processRoute = route
            return
        }
        if (!manager.bindProcessToNetwork(route)) throw IOException("未能切换到索尼相机网络")
        processRoute = route
    }

    @Synchronized
    fun release(expected: CameraWifiSession? = null) {
        if (expected != null && expected !== binding) throw CancellationException("网络已更换")
        val previous = binding ?: return
        binding = null
        previous.release()
        processRoute?.let { owned ->
            // The isolated camera process must resume Android's default route, even after a Wi-Fi handover.
            runCatching { if (manager.boundNetworkForProcess == owned) manager.bindProcessToNetwork(null) }
            processRoute = null
        }
        unregister(previous.callback)
    }

    @Synchronized fun pendingCleanup(): Job? {
        if (retiring.isEmpty()) return null
        cleanup?.takeIf { it.isActive }?.let { return it }
        return scope.launch {
            repeat(60) {
                delay(1000)
                synchronized(this@CameraNetwork) {
                    retiring.removeAll { tryUnregister(it) }
                    if (retiring.isEmpty()) {
                        cleanup = null
                        return@launch
                    }
                }
            }
        }.also { cleanup = it }
    }

    @Synchronized private fun unregister(callback: ConnectivityManager.NetworkCallback) {
        if (tryUnregister(callback)) return
        retiring += callback
        pendingCleanup()
    }

    // A callback can already be gone after onUnavailable. Never retry against the replacement session's callback.
    private fun tryUnregister(callback: ConnectivityManager.NetworkCallback): Boolean = try {
        manager.unregisterNetworkCallback(callback)
        true
    } catch (_: IllegalArgumentException) { true }
    catch (error: RuntimeException) {
        if (callback !in retiring) Log.w("ProofTray.Camera", "Wi-Fi callback cleanup pending: ${error.javaClass.simpleName}")
        false
    }
}
