package org.prooftray.app.camera

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.EOFException
import java.io.IOException
import java.net.Inet4Address
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.domain.AppSettings

internal class CameraNetworkLost : IOException("与相机的 Wi-Fi 连接已断开，请重新连接后重试")

/** Explicit requests must still describe the live destination. A matching vendor alone proves nothing. */
internal fun CameraConnection.matchesLiveRoute(
    live: CameraConnection, host: String, route: WifiRouteId?, currentHotspot: Boolean = false
): Boolean {
    if (make != CameraMake.OTHER && make != live.make) return false
    if (mode != live.mode || port != live.port) return false
    if (this.host.isNotBlank() && !this.host.trim().equals(host, true)) return false
    if (ssid.isNotEmpty() && !WifiRouteId(ssid, bssid).matches(route)) return false
    if (ssid.isNotEmpty() && live.ssid.isNotEmpty() && (security != live.security || password != live.password)) return false
    if (sonyAccess != null) {
        val previous = live.sonyAccess ?: return false
        if (sonyAccess.cameraKey != previous.cameraKey || sonyAccess.user != previous.user || sonyAccess.password != previous.password) return false
    }
    return this.host.isNotBlank() || ssid.isNotEmpty() || (mode == CameraMode.AP && currentHotspot)
}

internal class WifiRouteId(val ssid: String, private val bssid: String?) {
    fun matches(other: WifiRouteId?): Boolean =
        other != null && ssid == other.ssid && (bssid == null || bssid.equals(other.bssid, ignoreCase = true))

    fun conflicts(other: WifiRouteId?): Boolean =
        other != null && (ssid != other.ssid || (bssid != null && other.bssid != null && !bssid.equals(other.bssid, true)))

    /** A redacted callback must never weaken the BSSID that the camera supplied over Bluetooth. */
    fun confirmedBy(observed: WifiRouteId?): WifiRouteId {
        if (conflicts(observed)) throw CameraNetworkLost()
        return if (bssid != null) this else observed ?: this
    }

    companion object {
        fun observed(ssid: String?, bssid: String?): WifiRouteId? {
            val name = ssid?.removeSurrounding("\"")?.takeUnless { it.isBlank() || it.equals("<unknown ssid>", true) } ?: return null
            val address = bssid?.takeUnless {
                it.isBlank() || it == "02:00:00:00:00:00" || it == "00:00:00:00:00:00" || it.equals("ff:ff:ff:ff:ff:ff", true)
            }
            return WifiRouteId(name, address)
        }
    }
}

internal fun recoverableWifiFailure(error: Throwable): Boolean {
    val causes = generateSequence(error) { it.cause }.take(5).toList()
    if (causes.any { it is PtpResponseException || it is CameraFileChanged || it is CameraOutputException || it is CancellationException }) {
        return false
    }
    return causes.any {
        it is CameraNetworkLost || it is EOFException || it is SocketException || it is SocketTimeoutException
    }
}

/** Recovery never transfers a session to another body or repeats registration. A short second failure stops the loop. */
internal data class WifiRecoveryOwner(
    val sourceId: String, val selectedId: String?, val connectedAt: Long, val recovered: Boolean, val registration: Boolean
) {
    fun allows(camera: CameraState, options: AppSettings, foreground: Boolean, now: Long, error: Throwable): Boolean {
        if (!camera.connected || camera.sourceId != sourceId || !camera.matchesSelection(options.selectedCamera)) return false
        if (!recoverableWifiFailure(error) || !eligible(camera, options, foreground, camera.make)) return false
        if (recovered && now - connectedAt < 60_000L) return false
        return true
    }

    fun canContinue(camera: CameraState, options: AppSettings, foreground: Boolean): Boolean =
        camera.recovering && eligible(camera, options, foreground, camera.connectionMake)

    private fun eligible(camera: CameraState, options: AppSettings, foreground: Boolean, make: CameraMake): Boolean {
        if (registration || camera.paused || camera.manuallyDisconnected || selectedId != options.selectedCameraId) return false
        if (sourceId.isBlank() || sourceId.startsWith("session:")) return false
        if (foreground) return true
        if (!options.keepWifiInBackground(make, camera.wifiMode)) return false
        return options.automaticEnabled || camera.tasks.any {
            it.pending && !it.cancelRequested && !it.protectedOutput && it.channel == DownloadChannel.WIFI && it.photo.cameraIdentity == sourceId
        }
    }
}

internal data class CameraWifiRoute(
    val network: Network, val capabilities: NetworkCapabilities? = null, val properties: LinkProperties? = null, val blocked: Boolean = false
) {
    val usable: Boolean get() = !blocked && capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
        !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && properties?.linkAddresses?.any {
            val address = it.address
            address is Inet4Address && !address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isMulticastAddress
        } == true
    val id: WifiRouteId? get() = (capabilities?.transportInfo as? WifiInfo)?.let { WifiRouteId.observed(it.ssid, it.bssid) }
}

/** Keep the callback that selected a route through discovery, both PTP sockets and any retained-session recovery. */
internal class CameraWifiSession(
    fixed: Network?, val requested: Boolean, includeLocation: Boolean, val expected: WifiRouteId? = null,
    private val lost: (CameraWifiSession, Throwable) -> Unit = { _, _ -> }
) {
    private data class Snapshot(val routes: Map<Network, CameraWifiRoute> = emptyMap(), val error: Throwable? = null)
    private val state = MutableStateFlow(Snapshot())
    private val interrupted = CompletableDeferred<Throwable>()
    private var handedOff = false
    private var selected = fixed
    private val listener = if (Build.VERSION.SDK_INT >= 31 && includeLocation) {
        Listener(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO)
    } else Listener()
    val callback: ConnectivityManager.NetworkCallback get() = listener

    private inner class Listener : ConnectivityManager.NetworkCallback {
        constructor() : super()
        @RequiresApi(31) constructor(flags: Int) : super(flags)

        override fun onAvailable(network: Network) = available(network)
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = update(network) { it.copy(capabilities = caps) }
        override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) = update(network) { it.copy(properties = props) }
        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) = update(network) { it.copy(blocked = blocked) }
        override fun onLost(network: Network) = removed(network)
        override fun onUnavailable() = finish(IOException("相机热点连接未获准或未出现，可重试或手动连接"))
    }

    @Synchronized fun activeOn(network: Network) = selected == network && state.value.routes[network]?.usable == true
    @Synchronized fun current(): CameraWifiRoute? = selected?.let { state.value.routes[it] }
    val networkLost: Boolean get() = state.value.error is CameraNetworkLost

    @Synchronized private fun available(network: Network) {
        val snapshot = state.value
        if (snapshot.error != null) return
        if (requested && selected == null) selected = network
        if (selected != null && network != selected) {
            // requestNetwork can announce a replacement without onLost for the route owning our sockets.
            if (requested) finish(CameraNetworkLost())
            return
        }
        if (network !in snapshot.routes) state.value = Snapshot(snapshot.routes + (network to CameraWifiRoute(network)))
    }

    @Synchronized private fun update(network: Network, change: (CameraWifiRoute) -> CameraWifiRoute) {
        val routes = state.value.routes
        val route = change(routes[network] ?: return)
        if (network == selected && expected?.conflicts(route.id) == true) {
            finish(CameraNetworkLost())
            return
        }
        state.value = Snapshot(routes + (network to route))
    }

    @Synchronized private fun removed(network: Network) {
        if (state.value.error != null) return
        if (network == selected) finish(CameraNetworkLost())
        else state.value = Snapshot(state.value.routes - network)
    }

    @Synchronized private fun finish(error: IOException) {
        if (state.value.error != null) return
        state.value = Snapshot(error = error)
        if (handedOff) lost(this, error) else interrupted.complete(error)
    }

    /** Discovery owns failures until it hands the route to PTP. Only one of the two can handle a given loss. */
    suspend fun <T> acquire(resolve: suspend () -> T): T = coroutineScope {
        val pending = async { resolve() }
        try {
            val result = select<T> { interrupted.onAwait { throw it }; pending.onAwait { it } }
            synchronized(this@CameraWifiSession) {
                state.value.error?.let { throw it }
                handedOff = true
            }
            result
        } finally { pending.cancel() }
    }

    /** For Sony's preflight, a known different SSID is already an answer. Wait only for missing callback data. */
    suspend fun inspect(candidates: Set<Network>): List<CameraWifiRoute> {
        val snapshot = withTimeoutOrNull(5000) {
            state.first { current ->
                current.error?.let { throw it }
                candidates.all { network ->
                    val route = current.routes[network]
                    route != null && (route.usable || expected?.conflicts(route.id) == true)
                }
            }
        } ?: state.value
        return snapshot.routes.values.filter { it.network in candidates && it.usable }
    }

    /** Choose once, while still observing the same Network. A lost candidate cannot be claimed by a late collector. */
    suspend fun await(timeoutMillis: Long, matches: (CameraWifiRoute) -> Boolean): CameraWifiRoute? = withTimeoutOrNull(timeoutMillis) {
        state.mapNotNull { snapshot ->
            snapshot.error?.let { throw it }
            val route = snapshot.routes.values.singleOrNull(matches) ?: return@mapNotNull null
            synchronized(this@CameraWifiSession) {
                if (state.value !== snapshot || (selected != null && selected != route.network)) return@synchronized null
                selected = route.network
                if (snapshot.routes.size > 1) state.value = Snapshot(mapOf(route.network to route))
                route
            }
        }.first()
    }

    @Synchronized fun release() {
        val cancelled = CancellationException("相机网络已释放")
        state.value = Snapshot(error = cancelled)
        if (!handedOff) interrupted.complete(cancelled)
    }
}
