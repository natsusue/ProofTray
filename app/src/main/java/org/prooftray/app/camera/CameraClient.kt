package org.prooftray.app.camera

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.prooftray.app.ImportFeedback
import org.prooftray.app.ImportSummary
import org.prooftray.app.data.AppSettingsRepository
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PhotoListChange
import org.prooftray.app.domain.SortOrder

/** UI proxy. A new service connection restores subscriptions only, never a previous user's actions. */
class CameraClient private constructor(private val app: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val settings = AppSettingsRepository.get(app)
    private val camera = MutableStateFlow(CameraState())
    private val ble = MutableStateFlow(BleState())
    private val automatic = MutableStateFlow(AutoDownloadState())
    private val discovered = MutableStateFlow<List<CameraEndpoint>>(emptyList())
    private val location = MutableStateFlow(LocationSyncState())
    private val changes = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 1)
    private val errors = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val state = camera.asStateFlow()
    val bleState = ble.asStateFlow()
    val endpoints = discovered.asStateFlow()
    val autoState = automatic.asStateFlow()
    val locationState = location.asStateFlow()
    val catalogChanged = changes.asSharedFlow()
    val failures = errors.asSharedFlow()

    private class Request(val generation: Int, val message: JSONObject, val result: CompletableDeferred<JSONObject>?)
    private val sequence = AtomicLong()
    private val epoch = AtomicInteger()
    private val commands = Channel<Request>(Channel.UNLIMITED)
    private val replies = ConcurrentHashMap<Long, CompletableDeferred<JSONObject>>()
    private val link = MutableStateFlow<CameraPipe?>(null)
    @Volatile private var visible = false
    @Volatile private var sort = SortOrder.NEWEST
    private var bound = false
    private var rebind: Job? = null
    private var bindingDeadline: Job? = null
    @Volatile private var retry = 0
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            rebind?.cancel()
            rebind = null
            val attempt = epoch.get()
            scope.launch { attach(service, attempt) }
        }

        override fun onServiceDisconnected(name: ComponentName) = detach()
        override fun onBindingDied(name: ComponentName) = detach()
        override fun onNullBinding(name: ComponentName) = detach()
    }

    init {
        scope.launch(Dispatchers.Main.immediate) { bind() }
        scope.launch {
            for (request in commands) {
                val result = request.result
                if (result?.isCancelled == true) continue
                if (request.generation != epoch.get()) {
                    result?.completeExceptionally(IOException("相机服务已重启，请重新操作"))
                    continue
                }
                val pipe = withTimeoutOrNull(12_000) { link.filterNotNull().first() }
                if (pipe == null || request.generation != epoch.get()) {
                    val reason = "相机服务已切换，请重新操作"
                    if (result != null) result.completeExceptionally(IOException(reason)) else errors.tryEmit(reason)
                    continue
                }
                val id = request.message.optLong("request")
                if (result != null) replies[id] = result
                try { pipe.send(request.message) }
                catch (error: Exception) {
                    replies.remove(id)?.completeExceptionally(IOException("相机服务已断开", error))
                    pipe.close()
                }
            }
        }
    }

    private fun bind() {
        if (bound) return
        bound = try { app.bindService(Intent(app, CameraRuntimeService::class.java), connection, Context.BIND_AUTO_CREATE) }
        catch (_: RuntimeException) { false }
        if (!bound) { retryBinding(); return }
        // Give a cold camera process time to open its stores before replacing the binding.
        bindingDeadline?.cancel()
        bindingDeadline = scope.launch(Dispatchers.Main) {
            delay(12_000L)
            if (link.value == null) detach()
        }
    }

    private fun retryBinding() {
        if (rebind?.isActive == true) return
        if (retry >= 4) {
            if (bound) runCatching { app.unbindService(connection) }
            bound = false
            errors.tryEmit("相机服务暂不可用，返回前台后重试")
            return
        }
        val wait = 500L shl retry++
        rebind = scope.launch(Dispatchers.Main) {
            delay(wait)
            if (link.value == null) {
                if (bound) runCatching { app.unbindService(connection) }
                bound = false
                rebind = null
                bind()
            }
        }
    }

    private suspend fun attach(binder: IBinder, attempt: Int) {
        val pipe = try { CameraPipe.connect(binder) }
        catch (_: Exception) {
            scope.launch(Dispatchers.Main) { if (attempt == epoch.get()) retryBinding() }
            return
        }
        if (attempt != epoch.get()) { pipe.close(); return }
        val reader = CameraStatusReader()
        try {
            pipe.send(message(CameraCommand.VISIBLE).put("flag", visible))
            pipe.send(message(CameraCommand.SORT).put("id", sort.name))
            if (visible) pipe.send(message(CameraCommand.SYNC))
            if (attempt != epoch.get()) return
            link.value = pipe
            while (currentCoroutineContext().isActive && pipe.isOpen) {
                val packet = pipe.read()
                if (link.value !== pipe || attempt != epoch.get()) break
                receive(reader, packet)
            }
        } catch (stop: CancellationException) { throw stop }
        catch (error: Exception) { Log.i("OpenBridge.Camera", "Camera process changed: ${error.javaClass.simpleName}") }
        finally {
            pipe.close()
            scope.launch(Dispatchers.Main) { if (epoch.get() == attempt) detach() }
        }
    }

    private fun detach() {
        bindingDeadline?.cancel()
        bindingDeadline = null
        epoch.incrementAndGet()
        link.value?.close()
        link.value = null
        replies.values.forEach { it.completeExceptionally(IOException("相机服务已断开，未重放操作")) }
        replies.clear()
        val old = camera.value
        camera.value = old.disconnected(old.generation + 1, "相机服务正在恢复").copy(
            sonyControlConnected = false, sonyTransferReady = false, sonyNotificationsActive = false, sonyNearby = false)
        ble.value = BleState()
        discovered.value = emptyList()
        automatic.value = AutoDownloadState()
        location.value = LocationSyncState()
        retryBinding()
    }

    private fun receive(reader: CameraStatusReader, packet: JSONObject) {
        when {
            packet.has("reply") -> {
                val pending = replies.remove(packet.getLong("reply"))
                val failure = packet.optional("error")
                if (failure == null) pending?.complete(packet)
                else if (pending != null) pending.completeExceptionally(IOException(failure))
                else if (!packet.optBoolean("inspection")) errors.tryEmit(failure)
            }
            packet.has("catalog") -> changes.tryEmit(Unit)
            packet.has("ble") -> ble.value = decodeBle(packet.getJSONObject("ble"))
            packet.has("automatic") -> automatic.value = decodeAuto(packet.getJSONObject("automatic"))
            packet.has("endpoints") -> discovered.value = packet.getJSONArray("endpoints").values(::decodeEndpoint)
            packet.has("location") -> location.value = decodeLocation(packet.getJSONObject("location"))
            packet.has("import") -> ImportFeedback.fromCamera(app, ImportSummary(packet.getInt("total"),
                packet.getString("import"), packet.getBoolean("auto")))
            else -> reader.apply(packet)?.let {
                retry = 0
                camera.value = it
            }
        }
    }

    private fun message(command: CameraCommand) = JSONObject().put("command", command.name)

    private fun post(command: CameraCommand, fill: JSONObject.() -> Unit = {}) {
        commands.trySend(Request(epoch.get(), message(command).apply(fill), null))
    }

    private fun postForSelection(command: CameraCommand, fill: JSONObject.() -> Unit = {}) {
        val target = settings.state.value.selectedCameraId.orEmpty()
        post(command) { put("target", target); fill() }
    }

    private suspend fun request(command: CameraCommand, timeout: Long = 90_000, fill: JSONObject.() -> Unit = {}): JSONObject {
        val id = sequence.incrementAndGet()
        val result = CompletableDeferred<JSONObject>()
        try {
            commands.send(Request(epoch.get(), message(command).put("request", id).apply(fill), result))
            return withTimeoutOrNull(timeout) { result.await() } ?: throw IOException("等待相机服务超时，请核对任务状态")
        } finally {
            replies.remove(id)
            result.cancel()
        }
    }

    fun setAppVisible(value: Boolean) {
        visible = value
        if (value) {
            retry = 0
            if (!bound && rebind?.isActive != true) bind()
        }
        post(CameraCommand.VISIBLE) { put("flag", value) }
    }

    fun restoreVisibleStandby() = post(CameraCommand.SYNC)
    fun connect(config: CameraConnection) = postForSelection(CameraCommand.CONNECT) { put("config", encodeConnection(config)) }
    fun wakeWifi(receiveSelection: Boolean) = postForSelection(CameraCommand.WAKE) { put("flag", receiveSelection) }
    fun retryConnection() = postForSelection(CameraCommand.RETRY_CONNECTION)
    fun disconnectByUser() = post(CameraCommand.DISCONNECT)
    fun disconnectWifiSession() = post(CameraCommand.DISCONNECT_WIFI)
    fun disconnectControl() = post(CameraCommand.DISCONNECT_CONTROL)
    fun discoverSta() = post(CameraCommand.DISCOVER_STA)
    fun scanBle() = post(CameraCommand.SCAN)
    fun stopBleScan() = post(CameraCommand.STOP_SCAN)
    fun connectBle(device: BleCamera) = postForSelection(CameraCommand.PAIR) { put("device", encodeDevice(device)) }
    fun repairSelectedCamera() = postForSelection(CameraCommand.REPAIR)
    fun answerCameraPrompt(id: String, allow: Boolean, remember: Boolean) = postForSelection(CameraCommand.ANSWER_PROMPT) {
        put("id", id); put("flag", allow); put("remember", remember)
    }
    fun discoverClassic() = post(CameraCommand.DISCOVER_CLASSIC)
    suspend fun pairedDevices() = request(CameraCommand.PAIRED_DEVICES).getJSONArray("devices").values(::decodeDevice)
    fun assignBluetoothDevice(cameraId: String?, address: String, name: String, control: Boolean) = post(CameraCommand.ASSIGN_BLUETOOTH) {
        put("cameraId", cameraId); put("id", address); put("name", name); put("flag", control)
    }
    fun selectCamera(id: String) = post(CameraCommand.SELECT) { put("id", id) }
    fun removeCamera(id: String) = post(CameraCommand.REMOVE) { put("id", id) }
    fun receiveSonyInSession(): Boolean {
        if (!camera.value.connected) return false
        postForSelection(CameraCommand.RECEIVE_SELECTION)
        return true
    }
    fun resumeSonyBatch(generation: Int, id: String) = postForSelection(CameraCommand.RESUME_SONY_BATCH) {
        put("generation", generation); put("id", id)
    }
    fun cancelSonyBatch(generation: Int, version: Int) = postForSelection(CameraCommand.CANCEL_SELECTION) {
        put("generation", generation); put("version", version)
    }
    fun beginRegistration() = postForSelection(CameraCommand.START_REGISTRATION)
    fun switchToNikonBluetooth() = postForSelection(CameraCommand.BLUETOOTH)
    fun checkBluetoothTransfers() = postForSelection(CameraCommand.CHECK_TRANSFERS)
    fun checkWmuTransfers(generation: Int) = postForSelection(CameraCommand.CHECK_WMU) { put("generation", generation) }
    fun resumeAutomaticDownloads() = postForSelection(CameraCommand.RESUME_AUTO)
    fun refresh() = post(CameraCommand.REFRESH)
    fun refreshDiagnostics() = post(CameraCommand.DIAGNOSTICS)
    fun setCatalogSort(order: SortOrder) {
        sort = order
        post(CameraCommand.SORT) { put("id", order.name) }
    }
    fun setCatalogBatchSize(size: Int?) = post(CameraCommand.BATCH_SIZE) { put("size", size) }
    fun loadMore() = post(CameraCommand.LOAD)
    fun autoLoadMore(readId: Long) = post(CameraCommand.AUTO_LOAD) { put("read", readId) }
    fun stopCatalogRead() = post(CameraCommand.STOP_READING)
    fun jumpToDay(day: CameraCaptureDay) = post(CameraCommand.JUMP) { put("slot", day.slot); put("date", day.localMillis) }
    fun requestPreview(id: String, detailed: Boolean): () -> Unit {
        val token = sequence.incrementAndGet()
        val generation = camera.value.generation
        post(CameraCommand.PREVIEW) { put("token", token); put("id", id); put("flag", detailed); put("generation", generation) }
        return { post(CameraCommand.END_PREVIEW) { put("token", token) } }
    }
    suspend fun inspectPhoto(asset: PhotoAsset, generation: Int, show: suspend (String) -> Unit) {
        val token = sequence.incrementAndGet()
        try {
            val response = request(CameraCommand.INSPECT, timeout = 300_000) {
                put("generation", generation); put("source", asset.sourceId); put("id", asset.id); put("token", token)
            }
            val current = camera.value
            check(current.generation == generation && current.connected && current.sourceId == asset.sourceId) { "相机连接已更换" }
            show(response.getString("uri"))
        } finally { post(CameraCommand.END_PREVIEW) { put("token", token) } }
    }

    suspend fun enqueue(shown: CameraState, ids: Set<String>, variant: DownloadVariant) = request(CameraCommand.ENQUEUE) {
        put("ids", JSONArray(ids)); put("generation", shown.generation); put("source", shown.sourceId); put("variant", variant.name)
    }.getInt("count")
    fun pause(paused: Boolean) = post(CameraCommand.PAUSE) { put("flag", paused) }
    fun retry(id: String) = retryAll(listOf(id))
    fun retryAll(ids: List<String>) = post(CameraCommand.RETRY) { put("ids", JSONArray(ids)) }
    fun cancel(id: String) = post(CameraCommand.CANCEL) { put("id", id) }
    suspend fun clearDownloadHistory() { request(CameraCommand.CLEAR_TASKS) }
    suspend fun clearImportHistory() { request(CameraCommand.CLEAR_HISTORY) }
    suspend fun clearImportList() {
        request(CameraCommand.CLEAR_LIST) { put("generation", camera.value.generation); put("source", camera.value.sourceId) }
    }
    internal suspend fun hideImportSelection(sourceId: String?, ids: Set<String>) = request(CameraCommand.HIDE) {
        put("generation", camera.value.generation)
        put("ids", JSONArray(ids)); put("source", sourceId)
    }.getJSONArray("ids").strings().associateWith { PhotoListChange.removedFromImport() }

    companion object {
        @Volatile private var instance: CameraClient? = null
        fun get(application: Application): CameraClient = instance ?: synchronized(this) {
            instance ?: CameraClient(application).also { instance = it }
        }
    }
}
