package org.prooftray.app.camera

import android.app.Application
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.prooftray.app.camera.runtime.CameraImports
import org.prooftray.app.camera.runtime.WifiScheduler
import org.prooftray.app.data.AppSettingsRepository
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.SortOrder

/**
 * One foreground session slot in the camera service process. The slot protects UI publication and Android resources.
 * All transitions use this monitor. Bluetooth waits, camera I/O and user confirmations run outside it.
 */
internal class CameraSessionHost(val context: Application, val ready: () -> Unit) : AutomaticTransferHost {
    val preferences = context.getSharedPreferences("camera-browser", Context.MODE_PRIVATE)
    val state = MutableStateFlow(CameraState(
        paused = preferences.getBoolean("downloadPaused", false),
        manuallyDisconnected = preferences.getBoolean("disconnected", false),
        catalogBatchSize = CatalogBatchSize.fromPreference(preferences.all["batchSize"])
    ))
    override val camera = state.asStateFlow()
    val visibility = MutableStateFlow(false)
    override val visible = visibility.asStateFlow()
    val foreground get() = visible.value
    val wifiStatus = MutableStateFlow(AutoDownloadState())
    private val errors = CoroutineExceptionHandler { _, error ->
        Log.e("ProofTray.Camera", "camera task failed", error)
        state.update { it.copy(message = error.message ?: "相机任务失败") }
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + errors)
    val identities = CameraIdentityStore(context)
    val settings = AppSettingsRepository.get(context)
    val scanner = CameraBleScanner(context, scope)
    val network = CameraNetwork(context, scope)
    val discovery = CameraDiscovery(context, scope, identities, network) { message ->
        state.update { if (it.connected || it.connecting) it else it.copy(message = message) }
    }
    val requests = Mutex()
    // The client reloads the latest catalog. Slow UI subscribers must not hold a completed import or a handover open.
    private val changed = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val catalogChanged = changed.asSharedFlow()
    @Volatile var catalogSort = SortOrder.NEWEST
    @Volatile var changingSelection = false
    @Volatile var active: CameraSession? = null
        private set
    private var generation = 0
    var retry: (() -> Unit)? = null
    private var handover: Job? = null
    val browser = CameraCatalogBrowser(context, scope, requests, ::wifiSession, ::catalogProgress) { changed.emit(Unit) }
    val imports = CameraImports(context, scope, state.value.paused, settings.state.value.cameras,
        display = { tasks -> state.update { it.copy(tasks = tasks) } },
        problem = { message -> state.update { it.copy(message = message) } },
        showPaused = { paused -> state.update { it.copy(paused = paused) } },
        changed = { changed.emit(Unit) })
    override val transfers get() = imports.store.tasks

    init { imports.start() }

    fun scheduler(session: CameraBrowseSession): WifiScheduler {
        val owner = active?.scheduler
        if (owner == null || owner.access.session != session || !owner.access.live) throw CancellationException("传输所属的机身已变化")
        return owner
    }

    fun wakeTransfers() { active?.scheduler?.wake() }

    fun pendingWifi(source: String): Boolean = transfers.value.any {
        it.channel == DownloadChannel.WIFI && it.owner.sourceId == source && it.canTransfer
    }

    override fun wifiSession(): CameraBrowseSession? {
        val snapshot = state.value
        val owner = active ?: return null
        val link = owner.link?.takeIf { it.connected && snapshot.connected && !snapshot.connecting } ?: return null
        if (snapshot.generation != owner.generation || owner !== active) return null
        return CameraBrowseSession(link, snapshot.sourceId, snapshot.cameraName, snapshot.generation)
    }

    suspend fun <T> read(session: CameraBrowseSession, read: (PtpLink) -> T): T = requests.withLock {
        if (wifiSession() != session) throw CancellationException("相机会话已变化")
        read(session.link)
    }

    override suspend fun handles(session: CameraBrowseSession): CameraObjectSnapshot {
        val storages = read(session) { it.storageIds() }.sorted()
        val handles = mutableSetOf<Long>()
        for (storage in storages) handles.addAll(read(session) { it.objectHandles(storage) }.asList())
        return CameraObjectSnapshot(handles, "${session.link.catalogRevision}:${storages.joinToString(",")}")
    }

    override suspend fun photo(session: CameraBrowseSession, handle: Long): RemotePhoto? =
        read(session) { cameraPhoto(it.objectInfo(handle), handle, session) { null } }

    override suspend fun enqueueWifi(session: CameraBrowseSession, photos: List<RemotePhoto>, variant: DownloadVariant) =
        scheduler(session).enqueue(photos, variant, automatic = true)

    private fun catalogProgress(progress: BrowseProgress) {
        state.update { it.withCatalogProgress(progress) }
        if (!progress.busy && state.value.connected && progress.generation == state.value.generation) wakeTransfers()
    }

    fun refresh() {
        wifiSession()?.link?.refreshCatalog(user = true)
        refreshBrowser()
    }

    fun refreshBrowser() = browser.refresh(state.value.catalogBatchSize, catalogSort.catalogDirection())

    fun userConnected() {
        preferences.edit().putBoolean("disconnected", false).apply()
        state.update { it.copy(manuallyDisconnected = false) }
    }

    /** A real manufacturer switch waits only for the driver that actually held the previous radio. */
    @Synchronized fun handOver(previous: CameraDriver) {
        val earlier = handover
        handover = scope.launch {
            earlier?.join()
            previous.awaitControlIdle()
            synchronized(this@CameraSessionHost) { previous.clearDeviceState() }
        }
    }

    suspend fun awaitHandover() {
        val barrier = synchronized(this) { handover } ?: return
        barrier.join()
        synchronized(this) { if (handover === barrier) handover = null }
    }

    @Synchronized fun begin(make: CameraMake, phase: ConnectionPhase, pairing: BleCamera? = null, recovery: WifiRecoveryOwner? = null,
        mode: CameraMode? = null): CameraSession {
        check(!changingSelection) { "正在切换相机" }
        if (recovery == null) {
            CameraService.start(context)
            retire()
            userConnected()
        }
        check(active == null)
        val session = CameraSession(this, generation, make, recovery)
        active = session
        val stage = when {
            pairing != null -> "正在准备蓝牙配对"
            recovery != null -> "正在恢复同一机身的传图会话"
            else -> "正在准备相机连接"
        }
        state.update { it.copy(connecting = true, busy = true, generation = generation, connectionPhase = phase, manuallyDisconnected = false,
            protocolDiagnostic = if (recovery != null) it.protocolDiagnostic else null, connectionMake = make, connectionTrail = listOf(phase),
            recovering = recovery != null, wifiMode = mode, pairingTarget = pairing,
            bluetoothAssisted = phase == ConnectionPhase.BLUETOOTH && pairing == null, stage = stage, message = null) }
        return session
    }

    @Synchronized fun retire(reason: String? = null, keepNetwork: Boolean = false) {
        val session = active
        active = null
        generation++
        session?.close()
        browser.stop()
        if (!keepNetwork) network.release()
        discovery.stopDiscovery()
        wifiStatus.value = AutoDownloadState()
        state.update { it.disconnected(generation, reason) }
        val transfers = session?.scheduler?.access ?: return
        // A new session must not claim an old queued row while the prior owner is closing its stream or publishing.
        val earlier = handover
        handover = scope.launch {
            earlier?.join()
            session.scope.coroutineContext[Job]?.join()
            try {
                imports.awaitReady()
                transfers.releaseQueued()
            } catch (stop: CancellationException) { throw stop }
            catch (failure: Exception) { imports.storageFailure(failure) }
        }
    }

    @Synchronized fun stopRecovery(message: String) {
        if (!state.value.recovering) return
        retire()
        state.update { it.copy(stage = message, message = "断点已保留，重新连接同一台相机后复核") }
    }

    @Synchronized fun checkCurrent(session: CameraSession) {
        if (active !== session) throw CancellationException("连接操作已取消")
    }
}
