package org.prooftray.app.camera

import android.net.ConnectivityManager
import android.net.Network
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.domain.AppSettings

internal class CameraNetworkLost : IOException("与相机的 Wi-Fi 连接已断开，请重新连接后重试")

internal class WifiRouteId(val ssid: String, private val bssid: String?) {
    fun matches(other: WifiRouteId?): Boolean =
        other != null && ssid == other.ssid && (bssid == null || bssid.equals(other.bssid, ignoreCase = true))
}

internal fun recoverableWifiFailure(error: Throwable): Boolean {
    if (error is PtpResponseException || error is CameraFileChanged || error is CameraOutputException) return false
    return generateSequence(error) { it.cause }.take(5).any {
        it is CameraNetworkLost || it is EOFException || it is SocketException || it is SocketTimeoutException
    }
}

/** Recovery never transfers a session to another body or repeats registration. A short second failure stops the loop. */
internal data class WifiRecoveryOwner(
    val sourceId: String, val selectedId: String?, val connectedAt: Long, val recovered: Boolean, val registration: Boolean
) {
    fun allows(camera: CameraState, options: AppSettings, foreground: Boolean, now: Long, error: Throwable): Boolean {
        if (registration || !camera.connected || camera.paused || camera.manuallyDisconnected || !recoverableWifiFailure(error)) return false
        if (sourceId.isBlank() || sourceId.startsWith("session:") || camera.sourceId != sourceId ||
            selectedId != options.selectedCameraId || !camera.matchesSelection(options.selectedCamera)) return false
        if (recovered && now - connectedAt < 60_000L) return false
        if (foreground) return true
        if (!options.keepWifiInBackground(camera.make, camera.wifiMode)) return false
        return options.automaticEnabled || camera.tasks.any {
            it.pending && !it.cancelRequested && !it.protectedOutput && it.channel == DownloadChannel.WIFI && it.photo.cameraIdentity == sourceId
        }
    }
}

/** A network callback belongs to one connection attempt and the two sockets bound to its selected network. */
internal class CameraWifiSession(
    fixed: Network?, private val sony: Boolean, private val lost: (CameraWifiSession, Throwable) -> Unit
) : ConnectivityManager.NetworkCallback() {
    private val available = CompletableDeferred<Network>()
    private var selected = fixed
    private var ended = false

    init { if (fixed != null) available.complete(fixed) }

    @Synchronized fun activeOn(route: Network) = !ended && selected == route

    @Synchronized override fun onAvailable(network: Network) {
        if (ended || selected != null) return
        selected = network
        available.complete(network)
    }

    @Synchronized override fun onUnavailable() = finish(IOException("相机热点连接未获准或未出现，可重试或手动连接"))

    @Synchronized override fun onLost(network: Network) {
        if (network == selected) finish(CameraNetworkLost())
    }

    private fun finish(error: IOException) {
        if (ended) return
        ended = true
        if (!available.completeExceptionally(error)) lost(this, error)
    }

    suspend fun awaitRoute(): Network {
        if (!sony) return available.await()
        return withTimeoutOrNull(60_000) { available.await() }
            ?: throw IOException("等待 Android 连接机身热点超时，请在前台重试")
    }

    @Synchronized fun release() {
        ended = true
        available.cancel()
    }
}
