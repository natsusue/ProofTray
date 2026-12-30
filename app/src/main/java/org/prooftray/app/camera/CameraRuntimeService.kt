package org.prooftray.app.camera

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.util.Log
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.prooftray.app.ImportFeedback
import org.prooftray.app.ImportSummary
import org.prooftray.app.data.AppSettingsRepository
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.SortOrder

/** Bound UI endpoint in :camera. Foreground services own ongoing jobs independently of the UI's lifetime. */
class CameraRuntimeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = AtomicReference<CameraPeer?>()
    private val controller by lazy { CameraController.get(this) }
    private val settings by lazy { AppSettingsRepository.get(this) }

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != OPEN_CAMERA_PIPE) return super.onTransact(code, data, reply, flags)
            if (getCallingUid() != Process.myUid()) throw SecurityException("相机服务仅供应用内部使用")
            data.enforceInterface(CAMERA_INTERFACE)
            val socket = data.readFileDescriptor() ?: return false
            val peer = CameraPeer(CameraPipe(socket), controller, settings)
            active.getAndSet(peer)?.close()
            scope.launch {
                try { peer.serve() }
                catch (stop: CancellationException) { throw stop }
                catch (error: Exception) { Log.i(TAG, "UI channel closed: ${error.javaClass.simpleName}") }
                finally {
                    peer.close()
                    if (active.compareAndSet(peer, null)) controller.setAppVisible(false)
                }
            }
            reply?.writeNoException()
            return true
        }
    }

    override fun onCreate() {
        super.onCreate()
        ImportFeedback.visibleClient = { summary -> active.get()?.onImport(summary) == true }
    }

    override fun onBind(intent: Intent): IBinder {
        // Initialize Android radio managers on the service main thread, not on a Binder transaction thread.
        controller.state
        return binder
    }

    override fun onDestroy() {
        ImportFeedback.visibleClient = null
        active.getAndSet(null)?.let { peer ->
            peer.close()
            controller.setAppVisible(false)
        }
        scope.cancel()
        super.onDestroy()
    }

    private companion object { const val TAG = "OpenBridge.Camera" }
}

private class CameraPeer(
    private val pipe: CameraPipe, private val controller: CameraController, private val settings: AppSettingsRepository
) {
    private val previews = mutableMapOf<Long, () -> Unit>()
    private val imports = Channel<ImportSummary>(Channel.UNLIMITED)
    @Volatile private var visible = false

    fun onImport(summary: ImportSummary) = visible && pipe.isOpen && imports.trySend(summary).isSuccess

    fun close() {
        imports.close()
        pipe.close()
    }

    suspend fun serve() = coroutineScope {
        fun publish(send: suspend () -> Unit) = launch {
            try { send() } finally { pipe.close() }
        }
        val snapshots = CameraStatusWriter()
        publish { controller.state.collect { snapshots.write(it, pipe::send) } }
        publish { controller.bleState.collect { pipe.send(JSONObject().put("ble", encodeBle(it))) } }
        publish { controller.endpoints.collect { pipe.send(JSONObject().put("endpoints", it.pack(::encodeEndpoint))) } }
        publish { controller.autoState.collect { pipe.send(JSONObject().put("automatic", encodeAuto(it))) } }
        publish { CameraLocationService.state.collect { pipe.send(JSONObject().put("location", encodeLocation(it))) } }
        publish {
            pipe.send(JSONObject().put("catalog", true))
            controller.catalogChanged.collect { pipe.send(JSONObject().put("catalog", true)) }
        }
        publish {
            for (event in imports) pipe.send(JSONObject().put("import", event.photoId).put("total", event.count).put("auto", event.automatic))
        }
        try {
            while (isActive && pipe.isOpen) {
                val request = pipe.read()
                currentCoroutineContext().ensureActive()
                if (!pipe.isOpen) break
                val id = request.optLong("request")
                val reply = JSONObject().put("reply", id)
                try {
                    if (!execute(CameraCommand.valueOf(request.getString("command")), request, reply, this)) continue
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    reply.put("error", "相机操作已取消")
                } catch (error: Exception) {
                    reply.put("error", error.message ?: "相机操作失败")
                }
                if (id != 0L || reply.has("error")) pipe.send(reply)
            }
        } finally {
            close()
            coroutineContext.job.cancelChildren()
            previews.values.forEach { release -> runCatching { release() } }
            previews.clear()
        }
    }

    /** A large preview must leave the command reader free to handle cancellation and disconnect. */
    private suspend fun execute(
        command: CameraCommand, data: JSONObject, result: JSONObject, peer: CoroutineScope
    ): Boolean = with(controller) {
        fun id() = data.getString("id")
        fun flag() = data.getBoolean("flag")
        fun generation() = data.getInt("generation")
        fun ids() = data.getJSONArray("ids").strings().toSet()
        if (command !in localCommands) settings.refresh()
        if (data.has("target") && data.getString("target") != settings.state.value.selectedCameraId.orEmpty()) {
            throw IOException("相机选择已更改，请重试")
        }
        when (command) {
            CameraCommand.VISIBLE -> {
                visible = flag()
                setAppVisible(visible)
            }
            CameraCommand.SYNC -> restoreVisibleStandby()
            CameraCommand.CONNECT -> connect(decodeConnection(data.getJSONObject("config")))
            CameraCommand.WAKE -> wakeWifi(flag())
            CameraCommand.RETRY_CONNECTION -> retryConnection()
            CameraCommand.DISCONNECT -> disconnectByUser()
            CameraCommand.DISCONNECT_WIFI -> disconnectWifiSession()
            CameraCommand.DISCONNECT_CONTROL -> disconnectControl()
            CameraCommand.DISCOVER_STA -> discoverSta()
            CameraCommand.SCAN -> scanBle()
            CameraCommand.STOP_SCAN -> stopBleScan()
            CameraCommand.PAIR -> connectBle(decodeDevice(data.getJSONObject("device")))
            CameraCommand.REPAIR -> repairSelectedCamera()
            CameraCommand.DISCOVER_CLASSIC -> discoverClassic()
            CameraCommand.PAIRED_DEVICES -> result.put("devices", pairedDevices().pack(::encodeDevice))
            CameraCommand.ASSIGN_BLUETOOTH -> assignBluetoothDevice(data.optional("cameraId"), id(), data.getString("name"), flag())
            CameraCommand.SELECT -> selectCamera(id())
            CameraCommand.REMOVE -> removeCamera(id())
            CameraCommand.RECEIVE_SELECTION -> check(receiveSonyInSession()) { "相机会话已结束，请重新连接" }
            CameraCommand.CANCEL_SELECTION -> cancelSonyBatch(generation(), data.getInt("version"))
            CameraCommand.RESUME_SONY_BATCH -> resumeSonyBatch(generation(), id())
            CameraCommand.ANSWER_PROMPT -> answerCameraPrompt(id(), flag(), data.getBoolean("remember"))
            CameraCommand.START_REGISTRATION -> beginRegistration()
            CameraCommand.BLUETOOTH -> switchToNikonBluetooth()
            CameraCommand.CHECK_TRANSFERS -> checkBluetoothTransfers()
            CameraCommand.CHECK_WMU -> checkWmuTransfers(generation())
            CameraCommand.RESUME_AUTO -> resumeAutomaticDownloads()
            CameraCommand.REFRESH -> refresh()
            CameraCommand.DIAGNOSTICS -> refreshDiagnostics()
            CameraCommand.SORT -> setCatalogSort(SortOrder.valueOf(id()))
            CameraCommand.BATCH_SIZE -> setCatalogBatchSize(if (data.has("size")) data.getInt("size") else null)
            CameraCommand.LOAD -> loadMore()
            CameraCommand.AUTO_LOAD -> autoLoadMore(data.getLong("read"))
            CameraCommand.STOP_READING -> stopCatalogRead()
            CameraCommand.JUMP -> jumpToDay(decodeDay(data))
            CameraCommand.PREVIEW -> {
                if (state.value.generation == generation()) previews[data.getLong("token")] = requestPreview(id(), flag())
            }
            CameraCommand.INSPECT -> {
                val token = data.getLong("token")
                val source = data.getString("source")
                val photoId = id()
                val session = generation()
                result.put("inspection", true)
                val job = peer.launch {
                    try {
                        inspectPhoto(photoId, session, source) { uri ->
                            pipe.send(result.put("uri", uri))
                            awaitCancellation()
                        }
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        pipe.send(result.put("error", failure.message ?: "暂时无法获取超清预览"))
                    }
                }
                previews[token] = { job.cancel() }
                return@with false
            }
            CameraCommand.END_PREVIEW -> previews.remove(data.getLong("token"))?.invoke()
            CameraCommand.ENQUEUE -> {
                val size = DownloadVariant.valueOf(data.getString("variant"))
                result.put("count", enqueue(generation(), data.getString("source"), ids(), size))
            }
            CameraCommand.PAUSE -> pause(flag())
            CameraCommand.RETRY -> retry(ids())
            CameraCommand.CANCEL -> cancel(id())
            CameraCommand.CLEAR_TASKS -> clearDownloadHistory()
            CameraCommand.CLEAR_HISTORY -> clearImportHistory()
            CameraCommand.CLEAR_LIST -> clearImportList(generation(), data.getString("source"))
            CameraCommand.HIDE -> result.put("ids", JSONArray(hideImportSelection(generation(), data.optional("source"), ids())))
        }
        true
    }

    private companion object {
        val localCommands = setOf(CameraCommand.PREVIEW, CameraCommand.INSPECT, CameraCommand.END_PREVIEW, CameraCommand.LOAD,
            CameraCommand.AUTO_LOAD, CameraCommand.DIAGNOSTICS, CameraCommand.SORT, CameraCommand.CANCEL, CameraCommand.PAUSE)
    }
}
