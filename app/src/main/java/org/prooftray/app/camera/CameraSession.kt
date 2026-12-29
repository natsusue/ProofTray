package org.prooftray.app.camera

import android.util.Log
import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.prooftray.app.camera.runtime.WifiScheduler
import org.prooftray.app.camera.runtime.WifiTransfers

/** A generation owns all of its jobs, dialog replies and sockets, including during a blocking handshake. */
internal class CameraSession(
    val host: CameraSessionHost, val generation: Int, make: CameraMake, val recovery: WifiRecoveryOwner?
) : Closeable {
    @Volatile var make = make
        private set
    val scope = CoroutineScope(host.scope.coroutineContext + SupervisorJob(host.scope.coroutineContext[Job]))
    @Volatile var link: PtpLink? = null
        private set
    @Volatile var scheduler: WifiScheduler? = null
        private set
    var onRetire: () -> Unit = {}
    var beforeDisconnect: () -> Unit = {}
    private var onFailure: (Throwable) -> Unit = { failed(it) }
    private class Answer(val request: CameraConfirmation, val reject: () -> Unit, val remember: () -> Unit) {
        val result = CompletableDeferred<Unit>()
    }
    private var pending: Answer? = null

    fun checkCurrent() = host.checkCurrent(this)
    fun <T> locked(block: () -> T): T = synchronized(host) { checkCurrent(); block() }

    fun adopt(vendor: CameraMake, failure: (Throwable) -> Unit, retire: () -> Unit) = locked {
        check(make == CameraMake.OTHER && vendor != CameraMake.OTHER && link?.make == vendor && link?.connected == true)
        make = vendor
        onFailure = failure
        onRetire = retire
    }

    fun start(failure: (Throwable) -> Unit, connect: suspend () -> Unit) {
        onFailure = failure
        scope.launch {
            try {
                host.awaitHandover()
                currentCoroutineContext().ensureActive()
                checkCurrent()
                connect()
            } catch (error: Exception) {
                fail(if (error is TimeoutCancellationException) PtpTimeout("等待相机响应超时") else error)
                if (error is CancellationException) throw error
            }
        }
    }

    fun fail(error: Throwable) = synchronized(host) {
        if (host.active === this && host.state.value.connectionPhase != ConnectionPhase.DISCONNECTING) onFailure(error)
    }

    fun deadline(millis: Long, message: String) = scope.launch {
        delay(millis)
        synchronized(host) {
            if (host.active === this@CameraSession && host.state.value.connecting) fail(PtpTimeout(message))
        }
    }

    fun progress(phase: ConnectionPhase, message: String) = locked {
        host.state.update { it.copy(connectionPhase = phase, connectionTrail = it.connectionTrail - phase + phase, stage = message) }
    }

    fun diagnostic(detail: String) {
        host.state.update { if (it.generation == generation) it.copy(protocolDiagnostic = detail) else it }
    }

    suspend fun confirm(kind: CameraPrompt, target: String, stage: String, reject: () -> Unit, remember: () -> Unit = {}) {
        val caller = currentCoroutineContext()
        val answer = Answer(CameraConfirmation(kind, target), reject, remember)
        locked {
            caller.ensureActive()
            check(pending == null && host.state.value.connectionPhase != ConnectionPhase.DISCONNECTING) { "当前连接已结束或正在等待确认" }
            pending = answer
            host.state.update { it.copy(prompt = answer.request, stage = stage) }
        }
        try { answer.result.await() }
        finally { synchronized(host) { if (pending === answer) clearPrompt() } }
        caller.ensureActive()
        checkCurrent()
    }

    fun answer(id: String, allow: Boolean, remember: Boolean) = locked {
        if (host.state.value.connectionPhase == ConnectionPhase.DISCONNECTING) return@locked
        val answer = pending?.takeIf { it.request.id == id && it.result.isActive } ?: return@locked
        clearPrompt()
        if (allow) {
            if (remember) answer.remember()
            answer.result.complete(Unit)
        } else {
            answer.result.cancel(CancellationException("用户已取消连接确认"))
            answer.reject()
        }
    }

    private fun clearPrompt() {
        pending = null
        host.state.update { if (it.generation == generation) it.copy(prompt = null) else it }
    }

    fun paired(stage: String = "相机已配对，蓝牙控制已连接") = locked {
        host.retry = null
        onRetire = {}
        host.state.update { it.copy(connecting = false, busy = false, connectionPhase = ConnectionPhase.IDLE,
            pairingTarget = null, stage = stage, message = null) }
    }

    fun pairingFailed(error: Throwable, diagnostic: String? = null, message: String? = error.message) = locked {
        onRetire = {}
        Log.w("ProofTray.Bluetooth", "$make pairing failed during ${host.state.value.stage}", error)
        host.state.update { it.copy(connecting = false, busy = false, connectionPhase = ConnectionPhase.FAILED,
            message = message ?: "蓝牙配对未完成，请查看机身提示", protocolDiagnostic = diagnostic) }
    }

    suspend fun open(ptp: PtpLink, connect: suspend () -> Unit) {
        try {
            locked {
                check(link == null)
                link = ptp
            }
            host.requests.withLock {
                currentCoroutineContext().ensureActive()
                checkCurrent()
                connect()
            }
            currentCoroutineContext().ensureActive()
            checkCurrent()
        } catch (error: Exception) {
            ptp.close()
            throw error
        }
    }

    fun releaseFailedLink(failed: PtpLink) = locked {
        check(link === failed && !failed.connected && host.state.value.connecting)
        link = null
    }

    fun socketFailed(error: Throwable) { scope.launch { fail(error) } }

    suspend fun resetBrowser() {
        checkCurrent()
        host.browser.resetSession()
        currentCoroutineContext().ensureActive()
        checkCurrent()
    }

    fun publish(
        identity: CameraIdentity, mode: CameraMode, create: (WifiTransfers) -> WifiScheduler, decorate: (CameraState) -> CameraState = { it }
    ): CameraBrowseSession = locked {
        val session = checkNotNull(link?.takeIf { it.connected }) { "连接已取消或会话已结束" }
        val device = session.device
        check(scheduler == null)
        val browse = CameraBrowseSession(session, identity.source, device.optString("model"), generation)
        val owner = create(WifiTransfers(host, host.imports, browse, identity.id))
        scheduler = owner
        host.state.update { decorate(it.copy(connected = true, connecting = false, busy = false, connectionPhase = ConnectionPhase.READY,
            cameraName = device.optString("model"), connectionMake = session.make, make = session.make, stage = "已连接，可导入原片",
            recovering = false, wifiMode = mode, sourceId = identity.source, activeCameraId = identity.id, generation = generation,
            indexed = 0, total = 0, hasMore = false, catalogIds = emptySet(), protocolDiagnostic = null, message = null)) }
        scope.launch {
            while (owner.access.live) {
                try {
                    owner.run()
                    break
                } catch (stop: CancellationException) { throw stop }
                catch (error: Exception) {
                    host.imports.storageFailure(error)
                    host.imports.paused.first { !it }
                }
            }
        }
        host.ready()
        Log.i("ProofTray.Camera", "connect stage=ready; model=${device.optString("model")}; firmware=${device.optString("version")}")
        browse
    }

    fun report(watching: Boolean, message: String) {
        synchronized(host) {
            if (host.active === this && host.state.value.connected) {
                host.wifiStatus.value = AutoDownloadState(watching, message, System.currentTimeMillis())
            }
        }
    }

    fun watch(session: CameraBrowseSession, monitor: suspend (CameraBrowseSession) -> Unit) {
        scope.launch {
            host.imports.awaitReady()
            checkCurrent()
            if (!host.camera.value.matchesSelection(host.settings.state.value.selectedCamera)) {
                report(false, "请先选择已连接的机身")
                return@launch
            }
            monitorSession(host, session, ::report) { monitor(session) }
        }
    }

    fun failed(error: Throwable, keepNetwork: Boolean = false, diagnostic: String? = null) = locked {
        if (error is CancellationException) {
            host.retire()
            return@locked
        }
        val previous = host.state.value
        val lost = error is CameraNetworkLost
        val details = previous.connectionDetails(link?.trace, error.javaClass.simpleName, host.transfers.value)
        Log.w("ProofTray.Camera", details)
        val message = if (previous.connected && !lost && error !is PtpResponseException && error !is PtpInitFailure) {
            "相机传图会话已中断，请重新连接后重试"
        } else error.message ?: "连接失败"
        host.retire(message, keepNetwork)
        host.state.update {
            val trail = if (lost) it.connectionTrail - ConnectionPhase.PHONE_WIFI + ConnectionPhase.PHONE_WIFI else it.connectionTrail
            val detail = when {
                lost -> "Android Wi-Fi · 本次连接的网络已丢失"
                error is PtpTimeout -> error.message
                previous.connected -> previous.protocolDiagnostic ?: "PTP/IP · ${error.javaClass.simpleName}"
                else -> previous.protocolDiagnostic
            }
            it.copy(connectionTrail = trail, protocolDiagnostic = diagnostic ?: detail,
                lastDisconnect = if (previous.recovering) previous.lastDisconnect ?: details else details,
                stage = if (previous.connected) "连接已断开" else "失败步骤 · ${previous.stage}")
        }
    }

    override fun close() {
        pending?.result?.cancel()
        pending = null
        scope.cancel()
        link?.close()
        link = null
        onRetire()
    }
}
