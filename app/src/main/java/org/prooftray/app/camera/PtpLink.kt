package org.prooftray.app.camera

import android.net.Network
import android.os.Build
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.prooftray.app.data.PreviewImageInfo
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.DownloadVariant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/** Android-bound sockets; wire request construction and datasets are handled by the C++ codec. */
internal class PtpLink(
    network: Network?, private val host: String, private val port: Int, private val onDisconnected: (Throwable) -> Unit = {},
    private val sonyAccess: SonyAccess? = null, private val expectedMake: CameraMake = CameraMake.OTHER, private val mode: CameraMode = CameraMode.AP,
    private val initialSonyInfo: SonyDescription? = null, private val ownsSonyHotspot: Boolean = false,
    private val initialSelection: Boolean = false, private val diagnostic: (String) -> Unit = {}
) : Closeable {
    private val lock = Any()
    val transferGate = SonyTransferGate()
    val trace = CameraSessionTrace()
    private val volumes = mutableMapOf<Long, String?>()
    private var volumeRevision = -1
    private val closed = CountDownLatch(1)
    @Volatile private var timeoutFailure: PtpTimeout? = null
    @Volatile private var openingSony = false
    @Volatile private var connectionLimit: IOException? = null
    private val transport = PtpTransport(network, host, port, sonyAccess, expectedMake)
    @Volatile var make = CameraMake.OTHER
        private set
    @Volatile var connected = false
        private set
    private var transaction = 0L
    private lateinit var command: PtpPipe
    private val input get() = command.input
    private val output get() = command.output
    @Volatile private var eventPipe: PtpPipe? = null
    private var eventConnection: Long? = null
    private val sonyProbe = SonyCommandProbe({ sendEventPacket(13) }, ::closeWithCause)
    val catalogInbox = CameraCatalogInbox()
    @Volatile private var eventSocketLost = false
    @Volatile private var eventQuery: Int? = null
    @Volatile private var queryFailures = 0
    @Volatile var captureObjectEvents = false
    val catalogDegraded: Boolean get() = make == CameraMake.NIKON && eventSocketLost && (eventQuery == null || queryFailures >= 3)
    private val nikonEvents = NikonSessionEvents(lock, { sendEventPacket(13) }, ::closeWithCause) { error ->
        if (closed.count != 0L) {
            eventSocketLost = true
            trace.events = "已关闭，保留命令通道"
            refreshCatalog()
            Log.w("ProofTray.Camera", "Nikon event socket ended, data connection retained", error)
            diagnostic("尼康事件通道已关闭，继续通过命令通道传图")
            runCatching { eventPipe?.input?.close() }
        }
    }
    lateinit var device: JSONObject
        private set
    @Volatile private var operations = emptySet<Int>()
    private var sonyContents: SonyContentsCatalog? = null
    private var sonyMtp: SonyMtpCatalog? = null
    private var multipleStorages = false
    private val sonySession = SonyImportSession(lock, closed, ::sonyRequest, ::readDevice, ::storageChanged, ::close, diagnostic)
    private val selection = SonySelectionSession(lock, ::sendSonyControl, { code, params -> sonyRequest(code, params).data },
        refresh = sonySession::recheckProperties)
    private val virtual = SonyVirtualMedia(lock, sonySession, selection) { NativePtp.handles(data(0x1004)) }
    val virtualSelection: Boolean get() = sonySession.legacyTransfer && sonyMtp != null
    val sonySignals get() = selection.events
    private var selectedOriginal: Long? = null
    private val transferBuffer = ByteArray(64 * 1024)
    private var sonyOriginal: SonyMediaFile? = null
    private var sonyReadStamp: Long? = null
    private val rejectedPreviewOperations = mutableSetOf<Int>()
    private val catalogSignals = MutableStateFlow(0L)
    val catalogSequence: Long get() = catalogSignals.value
    private val revision = AtomicInteger()
    val catalogRevision: Int get() = revision.get()
    var nikonRequest: (NikonInstruction) -> Unit = {}
    val nikonStation: Boolean get() = make == CameraMake.NIKON && mode == CameraMode.STA
    val nikonWmu: Boolean get() = make == CameraMake.NIKON && mode == CameraMode.AP && supportsNikonWmu(operations)

    fun connect(identity: UUID) = synchronized(lock) {
        require(port in 1..65535 && host.isNotBlank()) { "相机地址或端口无效" }
        try {
            command = transport.open()
            val guid = ptpClientGuid(identity, expectedMake)
            val clientName = when (expectedMake) {
                CameraMake.SONY -> Build.MODEL.orEmpty().take(39).ifBlank { "Android Device" }
                CameraMake.NIKON -> "Android Device"
                CameraMake.OTHER -> "ProofTray"
            }
            val (type, body) = handshake(command, NativePtp.initialize(guid, clientName))
            if (type == 5) {
                val reason = body.uint(0)
                diagnostic("PTP/IP InitFail 0x${reason.toString(16)}")
                if (expectedMake == CameraMake.SONY && reason == 2L) throw sonyConnectionLimit()
                throw IOException("机身拒绝了连接，请检查相机的连接模式和确认提示")
            }
            check(type == 2 && body.size >= 24) { "PTP/IP 初始化响应无效" }
            val connection = body.uint(0)
            eventConnection = connection
            val events = transport.open(event = true)
            val (eventType, eventBody) = handshake(events, packet(3, uintBytes(connection)))
            if (eventType == 5) {
                diagnostic("PTP/IP 事件通道 InitFail 0x${eventBody.uint(0).toString(16)}")
                throw IOException("机身拒绝建立传图事件通道，请查看机身连接提示")
            }
            check(eventType == 4) { "PTP/IP 事件通道未被相机接受" }
            events.setReadTimeoutMillis(0)
            listenToEvents(events)
            if (expectedMake == CameraMake.NIKON) nikonEvents.start()
            if (expectedMake != CameraMake.SONY) {
                try { readDevice() } catch (error: PtpResponseException) {
                    if (error.response != 0x2003) throw error
                }
            }
            if (expectedMake == CameraMake.SONY || make == CameraMake.SONY) {
                openSonyImport()
            } else {
                val nikon = make == CameraMake.NIKON || expectedMake == CameraMake.NIKON
                val sessionId = if (nikon) 1L else SecureRandom().nextInt(Int.MAX_VALUE).toLong() + 1
                transact(0x1002, longArrayOf(sessionId), false, null, 0)
                transaction = 1
                if (make != CameraMake.NIKON) readDevice()
                check(make != CameraMake.SONY) { "请从相机页选择这台索尼机身，重新开启智能手机传输会话" }
                if (make == CameraMake.NIKON && mode == CameraMode.AP) {
                    operations = nikonOperations(operations) { op, params -> data(op, params) }
                }
                if (make == CameraMake.NIKON) nikonEventOperation(operations, device.optString("model"))?.let { op ->
                    eventQuery = op
                    nikonEvents.observe(::readNikonEvents)
                }
            }
            rejectedPreviewOperations.clear()
            synchronized(closed) {
                check(closed.count != 0L) { "传图会话已断开" }
                connected = true
            }
        } catch (error: Exception) {
            close()
            timeoutFailure?.let { throw it }
            connectionLimit?.let { throw it }
            throw IOException("连接相机失败：${error.message}", error)
        }
    }

    private fun handshake(pipe: PtpPipe, request: ByteArray): Pair<Int, ByteArray> {
        val deadline = if (expectedMake == CameraMake.NIKON && mode == CameraMode.STA) nikonEvents.deadline(10_000, "局域网握手") else null
        try {
            pipe.output.write(request)
            pipe.output.flush()
            return frame(pipe.input, 1024 * 1024)
        } finally { deadline?.exit() }
    }

    private fun listenToEvents(events: PtpPipe) {
        trace.events = "已建立"
        eventPipe = events
        Thread({
            try {
                while (closed.count != 0L && eventPipe === events) {
                    val (kind, payload) = frame(events.input, 1024 * 1024)
                    if (eventPipe !== events) return@Thread
                    val sony = make == CameraMake.SONY || expectedMake == CameraMake.SONY
                    if (kind == 13 && payload.isEmpty()) sendEventPacket(14)
                    if (kind == 14 && payload.isEmpty()) {
                        if (sony) sonyProbe.answered() else nikonEvents.received()
                    }
                    if (kind != 8 || payload.size < 6) continue
                    if (!sony) nikonEvents.received()
                    val code = (payload[0].toInt() and 255) or ((payload[1].toInt() and 255) shl 8)
                    if (sony) {
                        val first = if (payload.size >= 10) payload.uint(6) else null
                        if (first == SONY_VIRTUAL_MEDIA && sonyContents == null) {
                            if (code == 0x4004) virtual.added()
                            if (code == 0x4005) virtual.removed()
                        }
                        sonySession.onEvent(code, first)
                        selection.event(code, first, if (payload.size >= 14) payload.uint(10) else null)
                    }
                    if (!sony && (make == CameraMake.NIKON || expectedMake == CameraMake.NIKON)) {
                        val params = LongArray((payload.size - 6) / 4) { payload.uint(6 + it * 4) }
                        onNikonEvent(NikonEvent(code, params))
                    } else catalogEvent(code, sony)
                }
            } catch (error: Exception) {
                if (eventPipe !== events) return@Thread
                trace.events = "读取结束"
                if (closed.count != 0L && (make == CameraMake.NIKON || expectedMake == CameraMake.NIKON)) {
                    nikonEvents.eventDisconnected(error)
                } else {
                    if (closed.count != 0L) Log.w("ProofTray.Camera", "PTP event channel ended", error)
                    closeWithCause(error)
                }
            }
        }, "ProofTray-PTP-events").apply { isDaemon = true; start() }
    }

    private fun sendEventPacket(type: Int) {
        val output = eventPipe?.output ?: throw IOException("相机事件通道未建立")
        synchronized(output) {
            output.write(packet(type))
            output.flush()
        }
    }

    /** Only used after both event sources fail. Never run a command-channel timeout for this optional handshake. */
    fun restoreNikonEvents(stillWanted: () -> Boolean): Boolean {
        val connection = synchronized(closed) {
            if (!connected || !catalogDegraded || !stillWanted()) return false
            eventConnection?.also { eventConnection = null } ?: return false
        }
        var candidate: PtpPipe? = null
        try {
            val events = transport.replacementEvents()
            candidate = events
            if (!catalogDegraded || !stillWanted()) return false
            events.output.write(packet(3, uintBytes(connection)))
            events.output.flush()
            val (type, body) = frame(events.input, 1024 * 1024)
            if (type != 4 || body.isNotEmpty()) return false
            events.setReadTimeoutMillis(0)
            synchronized(closed) {
                if (!connected || !catalogDegraded || !stillWanted()) return false
                if (!nikonEvents.rearmEvents()) return false
                eventSocketLost = false
                listenToEvents(events)
                candidate = null
            }
            diagnostic("尼康事件通道已恢复，正在复核目录")
            refreshCatalog()
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.i("ProofTray.Camera", "Nikon event channel unavailable: ${error.javaClass.simpleName}")
            return false
        } finally {
            candidate?.let { runCatching { it.input.close() } }
        }
    }

    private fun storageChanged() {
        catalogInbox.reset(reload = true)
        revision.incrementAndGet()
        refreshCatalog()
    }

    private val explicitRefresh = AtomicInteger()
    val userRefresh: Int get() = explicitRefresh.get()

    fun refreshCatalog(user: Boolean = false) {
        if (user) {
            explicitRefresh.incrementAndGet()
            if (virtualSelection) virtual.refresh()
        }
        catalogInbox.record(0, null)
        catalogSignals.update { it + 1 }
    }

    private fun catalogEvent(code: Int, sony: Boolean) {
        when (code) {
            0x4004, 0x4005, 0x400b -> storageChanged()
            0x4002, 0x4003, 0x400d -> catalogSignals.update { it + 1 }
            0xc201, 0xc202, 0xc206, SONY_CONTENTS_CHANGED -> if (sony) catalogSignals.update { it + 1 }
        }
    }

    private fun onNikonEvent(event: NikonEvent) {
        if (event.code in setOf(0x4002, 0x4003, 0x400d)) {
            if (captureObjectEvents) catalogInbox.record(event.code, event.parameters.firstOrNull())
            catalogSignals.update { it + 1 }
            return
        }
        when (val instruction = event.instruction) {
            // LSS marked-image transfers belong to the classic Bluetooth task. Wi-Fi suspends that task.
            NikonInstruction.START_TRANSFER, NikonInstruction.END_TRANSFER -> Unit
            null -> catalogEvent(event.code, sony = false)
            else -> nikonRequest(instruction)
        }
    }

    private fun readNikonEvents() {
        if (!connected) return
        val operation = eventQuery ?: return
        val bytes = ByteArrayOutputStream()
        try { transact(operation, longArrayOf(), false, bytes, 1024 * 1024L) }
        catch (error: PtpResponseException) {
            if (error.response == 0xf001 || error.response == 0xf002) throw error
            if (error.response == 0x2005 || error.response == 0x2006) {
                operations = operations - operation
                eventQuery = nikonEventOperation(operations, device.optString("model"))?.takeUnless { it == operation }
                queryFailures = 0
                if (catalogDegraded) refreshCatalog()
            } else eventQueryFailed()
            return
        }
        val events = nikonEventRecords(operation, bytes.toByteArray()) ?: return eventQueryFailed()
        val wasDegraded = catalogDegraded
        queryFailures = 0
        if (wasDegraded) refreshCatalog()
        events.forEach(::onNikonEvent)
    }

    private fun eventQueryFailed() {
        if (queryFailures < 3 && ++queryFailures == 3 && eventSocketLost) refreshCatalog()
    }

    private fun readDevice(): Set<Int> {
        val info = JSONObject(NativePtp.info(data(0x1001), true))
        val detected = ptpCameraMake(info.optString("manufacturer"), info.optInt("vendor"))
        if (expectedMake == CameraMake.NIKON) check(detected == CameraMake.NIKON) { "Wi-Fi 设备与已配对的尼康相机不符" }
        if (expectedMake == CameraMake.SONY || make == CameraMake.SONY) {
            check(detected == CameraMake.SONY) { "Wi-Fi 设备与已配对的索尼相机不符" }
        }
        if (expectedMake == CameraMake.OTHER && detected == CameraMake.NIKON) {
            command.setReadTimeoutMillis(NIKON_COMMAND_TIMEOUT_MS)
            nikonEvents.start()
        }
        val supported = info.getJSONArray("operations").let { values -> (0 until values.length()).map { values.getInt(it) }.toSet() }
        if (!connected) {
            make = detected
            device = info
        }
        operations = supported
        return operations
    }

    private fun sonyRequest(operation: Int, params: LongArray): SonyReply {
        val bytes = ByteArrayOutputStream()
        var parameters = longArrayOf()
        val limit = if (operation == 0x9209 || operation == 0x923f) 16L * 1024 * 1024 else 1024L * 1024
        transact(operation, params, false, bytes, limit, onResponse = { parameters = it })
        return SonyReply(bytes.toByteArray(), parameters)
    }

    private fun openSonyImport() {
        val identified = if (make == CameraMake.SONY) {
            transaction = 1 // The manual route used transaction zero to identify the camera.
            operations
        } else null
        sonySession.updateSelection = selection::update
        val modern = sonySession.open(identified, initialSonyInfo, sonyAccess) {
            if (0x9805 !in operations) false
            else {
                val available = try { 0x1004 in operations && virtual.detect() }
                catch (error: PtpResponseException) {
                    if (error.response !in setOf(0x2005, 0x2013, 0x2019)) throw error
                    false
                }
                initialSelection || available
            }
        }
        if (modern) {
            sonyContents = SonyContentsCatalog({ op, params -> data(op, params) }, sonySession::slots)
        } else if (0x9805 in operations) {
            sonyMtp = SonyMtpCatalog(operations) { op, params -> data(op, params) }
        }
    }

    fun sonyTransferNotified() {
        if (make == CameraMake.SONY && selection.current.state != SonySelectionState.START) selection.notify(SonySelectionState.START)
    }

    fun recheckSonyCatalog() {
        if (connected && sonyContents != null) sonySession.recheckProperties()
    }

    fun sonySelection(): SonySelectionSession = synchronized(lock) {
        check(connected && (virtualSelection || (sonyContents != null && sonySession.canSelectOnCamera))) { "机身未开放选片发送，请改用手机选片" }
        selection
    }

    suspend fun beginVirtualSelection(signal: SonySelectionSignal): LongArray = virtual.begin(signal) {
        check(connected && virtualSelection) { "旧式机身选片不可用" }
        checkNotNull(sonyMtp).handles(SONY_VIRTUAL_MEDIA) ?: NativePtp.handles(data(0x1007, longArrayOf(SONY_VIRTUAL_MEDIA, 0, 0)))
    }

    fun virtualSelectionInfo(handle: Long, stamp: Long): Pair<JSONObject, Boolean> = synchronized(lock) {
        virtual.validate(handle, stamp)
        val info = objectInfo(handle, selection = stamp)
        val reduced = checkNotNull(sonyMtp).selectedSize(handle, info) == 1
        info to reduced
    }

    fun endVirtualSelection(cancelled: Boolean) = virtual.finish(cancelled)

    private fun sendSonyControl(code: Int, down: Boolean) {
        val value = if (down) byteArrayOf(2, 0) else byteArrayOf(1, 0)
        transact(0x9207, sonySession.controlParameters(code), false, null, 0, outgoing = value)
    }

    fun cancelSonySelection(version: Int) = selection.cancelBatch(version) {
        if (connected && virtualSelection) virtual.finish(cancelled = true)
        else if (connected && sonySession.canCancelSelection) {
            transact(0x9207, sonySession.controlParameters(0xd311), false, null, 0, outgoing = byteArrayOf(0, 0))
        }
    }

    /** Only explicit disconnect/switch actions may stop a hotspot that this connection requested. */
    fun finishImportSession() = synchronized(lock) {
        if (!connected) return@synchronized
        nikonEvents.close()
        try {
            if (make == CameraMake.SONY) {
                try { selection.disable() } finally { sonySession.finish() }
                if (ownsSonyHotspot && mode == CameraMode.AP && connected) {
                    sonySession.hotspotOffControl()?.let { code ->
                        sendSonyControl(code, true)
                        if (connected) sendSonyControl(code, false)
                    }
                }
            }
        } finally {
            if (connected) transact(0x1003, longArrayOf(), false, null, 0)
        }
        Unit
    }

    fun sonyCatalogCursor(storage: Long? = null, direction: CatalogDirection = CatalogDirection.NEWEST,
        startAt: SonyCaptureDay? = null): SonyContentsCatalog.Cursor? = synchronized(lock) {
        sonyContents?.cursor(storage?.toInt(), direction, startAt)
    }

    fun nextSonyPage(cursor: SonyContentsCatalog.Cursor): List<Long> = synchronized(lock) { cursor.next() }

    fun sonyChanges(completedThrough: (String) -> Long): SonyCatalogChanges? = synchronized(lock) {
        val catalog = sonyContents ?: return@synchronized null
        SonyCatalogChanges(completedThrough) { expectedRevision, changes ->
            synchronized(lock) {
                if (!connected) throw CancellationException("传图会话已结束")
                if (catalogRevision != expectedRevision) throw SonyCatalogNotReady()
                catalog.remember(changes)
            }
        }
    }

    fun sonyChangePage(slot: Int, time: Long, limit: Int, local: Boolean): SonyContentPage = synchronized(lock) {
        checkNotNull(sonyContents).page(slot, time, limit, local)
    }

    /** Snapshot the old WMU list only on a manual request. Always release both list locks before the next command. */
    fun nikonMarkedHandles(): LongArray = synchronized(lock) {
        check(connected && nikonWmu) { "机身没有提供旧式待传列表" }
        transact(0x9407, longArrayOf(3), false, null, 0)
        try { NativePtp.handles(data(0x9408)) }
        finally {
            if (connected) {
                try { transact(0x9407, longArrayOf(0), false, null, 0) }
                catch (failure: PtpResponseException) { closeWithCause(failure); throw failure }
            }
        }
    }

    fun storageIds(): LongArray = synchronized(lock) {
        if (sonyContents != null) sonySession.slots().map(Int::toLong).toLongArray()
        else {
            if (virtualSelection) virtual.requirePhoneMode()
            val ids = NativePtp.handles(data(0x1004))
            if (virtualSelection && SONY_VIRTUAL_MEDIA in ids) {
                virtual.added()
                throw SonyCatalogNotReady()
            }
            multipleStorages = ids.size > 1
            ids
        }
    }

    fun objectHandles(storage: Long): LongArray = synchronized(lock) {
        check(sonyContents == null) { "索尼内容目录需要按拍摄日期读取" }
        if (virtualSelection) virtual.requirePhoneMode()
        sonyMtp?.handles(storage, multipleStorages)?.let { return@synchronized it }
        NativePtp.handles(data(0x1007, longArrayOf(storage, 0, 0)))
    }

    private fun volumeLabel(storage: Long): String? {
        if (make != CameraMake.NIKON || 0x1005 !in operations || storage !in 1..0xffff_ffffL) return null
        if (volumeRevision != catalogRevision) { volumes.clear(); volumeRevision = catalogRevision }
        if (storage !in volumes) {
            volumes[storage] = try { ptpVolumeLabel(data(0x1005, longArrayOf(storage))) }
                catch (_: PtpResponseException) { null }
        }
        return volumes[storage]
    }

    fun confirmDownload(current: RemotePhoto, recorded: RemotePhoto, session: CameraBrowseSession,
        recovering: Boolean, hasCheckpoint: Boolean = true): RemotePhoto =
        synchronized(lock) {
            check(connected && session.link === this && recorded.cameraIdentity == session.sourceId) { "相机会话已变化" }
            val revision = catalogRevision
            val file = if (recovering && recorded.sonySelection == null) sonyContents?.recover(recorded, hasCheckpoint) else null
            val handle = file?.ref?.id ?: current.handle
            val info = if (file == null) objectInfo(handle, verify = true, selection = current.sonySelection) else {
                sonyOriginal = file
                selectedOriginal = null
                sonyReadStamp = null
                file.info()
            }
            val observed = cameraPhoto(info, handle, session) { current.asset.previewUri }
                ?: throw CameraFileChanged("原文件已不在机身目录中")
            val verified = observed.copy(sonySelection = current.sonySelection, volume = volumeLabel(observed.storage))
            if (revision != catalogRevision) throw CameraFileChanged("复核时机身存储卡已变化")
            validateCameraFile(recorded, verified, recovering)
            current.copy(handle = handle, volume = verified.volume, sonyVersion = verified.sonyVersion)
        }

    val hasSonyMediaIdentity: Boolean get() = sonyContents != null

    fun objectInfo(handle: Long, verify: Boolean = false, selection: Long? = null): JSONObject = synchronized(lock) {
        sonyContents?.let { catalog ->
            val file = when {
                selection != null -> this.selection.selected(handle, selection).file
                verify -> catalog.verify(handle)
                else -> catalog.file(handle)
            }
            if (verify) { sonyOriginal = file; selectedOriginal = selection; sonyReadStamp = null }
            return@synchronized file.info()
        }
        if (virtualSelection) {
            if (selection != null) virtual.validate(handle, selection) else virtual.requirePhoneMode()
            if (verify) selectedOriginal = selection
        }
        val info = sonyMtp?.info(handle) ?: JSONObject(NativePtp.info(data(0x1008, longArrayOf(handle)), false))
        if (info.getLong("size") == 0xffff_ffffL && 0x9803 in operations) {
            try {
                val size = data(0x9803, longArrayOf(handle, 0xdc04))
                if (size.size == 8) info.put("size", ByteBuffer.wrap(size).order(ByteOrder.LITTLE_ENDIAN).long)
            } catch (_: PtpResponseException) { /* Unknown size remains explicitly unsupported. */ }
        }
        info
    }
    private fun largePartialOp(): Int? = 0x9431.takeIf { make == CameraMake.NIKON && it in operations }

    val chunkSize: Int get() = if (make == CameraMake.SONY) SONY_CHUNK else 1024 * 1024
    fun supportsPartial(size: Long): Boolean = make == CameraMake.SONY || largePartialOp() != null || (0x101b in operations && size < 0xffff_ffffL)
    fun supportsLocation(): Boolean = make == CameraMake.NIKON && 0x9523 in operations

    fun updateRequestedTime(payload: ByteArray) = synchronized(lock) {
        if (connected && make == CameraMake.NIKON && 0x952a in operations) {
            transact(0x952a, longArrayOf(), false, null, 0, outgoing = payload)
        }
    }

    suspend fun awaitCatalogChange(after: Long, timeoutMillis: Long?) {
        if (timeoutMillis == null) catalogSignals.first { it != after || !connected }
        else withTimeoutOrNull(timeoutMillis) { catalogSignals.first { it != after || !connected } }
    }

    fun updateLocation(payload: ByteArray) = synchronized(lock) {
        require(payload.size == 41)
        check(supportsLocation()) { "相机未报告 Wi-Fi 位置同步能力" }
        try { transact(0x9523, longArrayOf(), false, null, 0, outgoing = payload) }
        catch (error: PtpResponseException) {
            if (error.response == 0x2005) operations = operations - 0x9523
            throw error
        }
        Unit
    }

    private fun previewBytes(request: PreviewCommand, handle: Long, budget: NikonImageBudget, checkActive: () -> Unit): ByteArray {
        checkActive()
        fun waitForCamera(): Boolean {
            checkActive()
            return !closed.await(50, TimeUnit.MILLISECONDS)
        }
        if (request.operation == GET_LSS_IMAGE) {
            return nikonImageWhenReady(::waitForCamera, budget) {
                checkActive()
                synchronized(lock) { data(request.operation, request.parameters(handle), budget = budget) }
            }
        }
        if (request.operation != GET_PARTIAL_SPECIFIC_THUMB) return synchronized(lock) {
            data(request.operation, request.parameters(handle), budget = budget)
        }
        // Release the command lock between chunks so the event channel can run its scheduled probe.
        return nikonPartialImage(handle, checkNotNull(request.size), ::waitForCamera, budget) { params ->
            checkActive()
            synchronized(lock) {
                check(connected) { "相机传图会话已结束" }
                val bytes = ByteArrayOutputStream(params[3].toInt())
                var total = 0L
                transact(request.operation, params, false, bytes, params[3], budget = budget, onResponse = { total = it.getOrNull(1) ?: 0L })
                NikonImagePart(bytes.toByteArray(), total)
            }
        }
    }

    private var profileBatch: String? = null
    private val nikonProfile by lazy {
        NikonImageProfile(device.optString("model"), device.optString("version")) { operation, arguments -> data(operation, arguments) }
    }

    fun portableSize(photo: RemotePhoto, requested: DownloadVariant, batchId: String): DownloadVariant = synchronized(lock) {
        if (make != CameraMake.NIKON || requested != DownloadVariant.CAMERA_JPEG_8MP) return@synchronized requested
        check(connected) { "相机会话已失效" }
        if (profileBatch != batchId) { nikonProfile.newBatch(); profileBatch = batchId }
        nikonProfile.choose(requested, photo.asset.format, operations)
    }

    fun portableImage(handle: Long, selectedAt: Long?, eightMp: Boolean, checkActive: () -> Unit): ByteArray {
        checkActive()
        if (make == CameraMake.SONY) return synchronized(lock) {
            check(!eightMp && connected) { "索尼机内副本只支持 2MP" }
            if (selectedAt != null && virtualSelection) virtual.validate(handle, selectedAt)
            val file = if (selectedAt == null || virtualSelection) sonyContents?.file(handle) else {
                val target = selection.selected(handle, selectedAt)
                check(target.reduced) { "机身指定发送原片" }
                target.file
            }
            try {
                if (file != null) {
                    check(sonyOriginal == file) { "机身照片已重新编目，请刷新目录" }
                    data(SONY_PREVIEW, file.ref.preview(true))
                } else {
                    check(0x9803 in operations) { "机身未提供 2MP 副本，请改用原片" }
                    sonyPreviewProperty(data(0x9803, longArrayOf(handle, SONY_SCREEN_PROP.toLong())))
                        ?: throw UnsupportedCameraImage("机身未提供有效的 2MP 副本，请改用原片")
                }
            } finally { sonyOriginal = null; selectedOriginal = null; sonyReadStamp = null }
        }
        check(make == CameraMake.NIKON) { "请在导入列表选择原片" }
        // FULL_HD/MPF_CLASS2 is a camera-rendered copy, including for supported RAW-only captures.
        val supported = nikonPortableCommands(operations, preferPartial = false, eightMp = eightMp)
        val commands = if (eightMp) supported else supported + PreviewCommand(GET_FHD_PICTURE)
        val budget = NikonImageBudget()
        for (request in commands) {
            if (request.operation !in operations) continue
            if (eightMp && !synchronized(lock) { nikonProfile.supportsEight(request.operation, operations) }) continue
            try {
                return previewBytes(request, handle, budget, checkActive)
            } catch (error: PtpResponseException) {
                if (error.receivedBytes != 0L || error.response !in setOf(0x2005, 0x2006, 0x200a, 0x2010, 0x201d, 0xa20d)) throw error
                if (error.response == 0x2005) synchronized(lock) { operations = operations - request.operation }
            }
        }
        if (eightMp) error("机身未提供 8MP 副本，请改用 2MP 或原格式")
        error("相机不支持便携副本导入，请选择原格式")
    }

    fun preview(photo: RemotePhoto, detailed: Boolean, checkActive: () -> Unit): CameraPreview {
        val handle = photo.handle
        if (make == CameraMake.SONY) return synchronized(lock) { sonyPreview(photo, detailed) }
        val nikon = make == CameraMake.NIKON
        val candidates = synchronized(lock) { previewCommands(detailed, operations, nikon, rejectedPreviewOperations) }
        val level = if (detailed) "detail" else "grid"
        val budget = NikonImageBudget()
        var best: CameraPreview? = null
        for (request in candidates) {
            if (request.operation == GET_THUMB && best != null) break
            try {
                val bytes = previewBytes(request, handle, budget, checkActive)
                val info = PreviewImageInfo.read(bytes) ?: continue
                val dimensions = info.dimensions
                Log.i("ProofTray.Preview", "$level op=0x${request.operation.toString(16)} advertised=${request.operation in operations}" +
                    " size=${dimensions.width}x${dimensions.height} bytes=${bytes.size}")
                val extension = if (info.mimeType.startsWith("image/hei")) "heic" else "jpg"
                if (dimensions.improves(best?.dimensions)) best = CameraPreview(bytes, dimensions, request.operation, extension)
                if (dimensions.sufficient(detailed)) return requireNotNull(best)
            } catch (error: PtpResponseException) {
                Log.i("ProofTray.Preview", "$level op=0x${request.operation.toString(16)} response=0x${error.response.toString(16)}")
                if (!canTryAnotherPreview(error.response)) throw error
                if (error.response == 0x2005) synchronized(lock) { rejectedPreviewOperations += request.operation }
            }
        }
        return best ?: error("相机没有返回可解码的预览；可尝试导入原片后查看")
    }

    /** Read only the start of a Nikon original when a visible preview needs its EXIF. Never fall back to GetObject here. */
    fun nikonPhotoHeader(photo: RemotePhoto): ByteArray? = synchronized(lock) {
        val size = photo.asset.sizeBytes
        if (make != CameraMake.NIKON || photo.asset.format !in setOf(MediaFormat.JPEG, MediaFormat.RAW) ||
            size <= 0 || !supportsPartial(size)) return@synchronized null
        val count = minOf(size, 64L * 1024).toInt()
        val bytes = ByteArrayOutputStream(count)
        try {
            partial(photo.handle, 0, count, bytes, firstRead = true)
        } catch (_: PtpResponseException) { return@synchronized null }
        catch (unsupported: IllegalStateException) { if (!supportsPartial(size)) return@synchronized null else throw unsupported }
        bytes.toByteArray()
    }

    private fun sonyPreview(photo: RemotePhoto, detailed: Boolean): CameraPreview {
        val handle = photo.handle
        val file = sonyContents?.file(handle)
        if (file != null) {
            check(cameraObjectId(file.info(), photo.cameraIdentity) == photo.asset.id) {
                "照片目录已更换，请刷新后查看预览"
            }
        }
        val requests = when {
            file != null -> buildList {
                add(SONY_PREVIEW to file.ref.preview(detailed))
                if (detailed) add(SONY_PREVIEW to file.ref.preview(false))
            }
            else -> buildList {
                if (0x9803 !in rejectedPreviewOperations) {
                    if (detailed) add(0x9803 to longArrayOf(handle, SONY_SCREEN_PROP.toLong()))
                    add(0x9803 to longArrayOf(handle, SONY_THUMB_PROP.toLong()))
                }
                add(GET_THUMB to longArrayOf(handle))
            }
        }
        var best: CameraPreview? = null
        for ((op, params) in requests) {
            if (op in rejectedPreviewOperations) continue
            val response = try { data(op, params) } catch (error: PtpResponseException) {
                if (op == 0x9803 && error.response == 0x2005) rejectedPreviewOperations += op
                if (canTryAnotherPreview(error.response) || error.response in setOf(0xa801, 0xa80a)) continue
                throw error
            }
            val bytes = if (op == 0x9803) sonyPreviewProperty(response) ?: continue else response
            val info = PreviewImageInfo.read(bytes) ?: continue
            val extension = if (info.mimeType.startsWith("image/hei")) "heic" else "jpg"
            if (info.dimensions.improves(best?.dimensions)) best = CameraPreview(bytes, info.dimensions, op, extension)
            if (info.dimensions.sufficient(detailed)) return checkNotNull(best)
        }
        return best ?: error("机身未提供可显示的预览，可导入原片查看")
    }

    fun partial(handle: Long, offset: Long, count: Int, destination: OutputStream, firstRead: Boolean): Long = synchronized(lock) {
        require(offset >= 0)
        require(count in 1..(4 * 1024 * 1024))
        if (make == CameraMake.SONY) {
            if (virtualSelection) selectedOriginal?.let { virtual.validate(handle, it) }
            val file = sonyContents?.let { catalog -> selectedOriginal?.let { selection.selected(handle, it).file } ?: catalog.file(handle) }
            if (file != null) return@synchronized readSonyFile(file, offset, count, destination, firstRead)
            val args = longArrayOf(handle, offset and 0xffff_ffffL, offset ushr 32, SONY_CHUNK.toLong())
            return@synchronized transact(0x9211, args, true, destination, count.toLong())
        }
        if (offset <= 0xffff_ffffL && 0x101b in operations) {
            try {
                return@synchronized transact(0x101b, longArrayOf(handle, offset, count.toLong()), true, destination, count.toLong())
            } catch (error: PtpResponseException) {
                if (error.response != 0x2005) throw error
                operations = operations - 0x101b
                if (error.receivedBytes > 0) throw error
            }
        }
        val operation = checkNotNull(largePartialOp()) { "分段读取不可用；重试时将改为整文件传输" }
        val parameters = longArrayOf(handle, offset and 0xffff_ffffL, offset ushr 32, count.toLong())
        try {
            transact(operation, if (make == CameraMake.NIKON) parameters + 0L else parameters, true, destination, count.toLong())
        } catch (error: PtpResponseException) {
            if (error.response == 0x2005) operations = operations - operation
            throw error
        }
    }

    private fun readSonyFile(file: SonyMediaFile, offset: Long, count: Int, destination: OutputStream, firstRead: Boolean): Long {
        check(file == sonyOriginal) { "传输中的原片已重新编目，请刷新后重新选择" }
        check(offset < file.size && count <= file.size - offset) { "读取范围超出原片大小，请刷新导入列表" }
        val reportSize = firstRead && sonySession.reportFileSize
        val args = file.ref.chunk(offset, count, reportSize)
        var metadata = longArrayOf()
        val received = transact(SONY_FILE, args, true, destination, count.toLong(), onResponse = { metadata = it })
        validateSonyReadMetadata(metadata, file.size, sonyReadStamp ?: file.modifiedUtc, reportSize)?.let { sonyReadStamp = it }
        if (offset + received == file.size) {
            try {
                finishSonyPayload(offset + received, file.size) {
                    transact(SONY_FILE, file.ref.finish(), false, ByteArrayOutputStream(1), 1)
                }?.let { Log.i("ProofTray.Camera", "Sony file fully received; final release acknowledgement unavailable", it) }
            } finally { sonyOriginal = null; selectedOriginal = null; sonyReadStamp = null }
        }
        return received
    }

    fun registrationCode(): String = synchronized(lock) {
        check(make == CameraMake.NIKON && 0x952b in operations && 0x935a in operations) { "这台相机未报告主机登记能力，请使用机身连接向导" }
        val bytes = data(0x952b)
        val count = if (bytes.size >= 4) bytes.uint(0).toInt() else 0
        if (count == 0 && bytes.size == 4) return@synchronized ""
        check(count in 1..16 && bytes.size >= 4 + count && bytes.copyOfRange(4, 4 + count).all { it.toInt() in 0..9 }) {
            "机身配对码格式尚未适配，请勿自动确认；保留当前机身提示以便调试"
        }
        bytes.copyOfRange(4, 4 + count).joinToString("") { it.toString() }
    }

    fun confirmRegistration() = synchronized(lock) {
        check(make == CameraMake.NIKON && 0x935a in operations) { "当前相机未提供尼康主机登记" }
        transact(0x935a, longArrayOf(0x2001), false, null, 0)
        Unit
    }

    fun original(handle: Long, destination: OutputStream, maximum: Long, progress: (Long) -> Unit): Long = synchronized(lock) {
        check(make != CameraMake.SONY) { "索尼原片需要分段读取" }
        transact(0x1009, longArrayOf(handle), true, destination, maximum, progress = progress)
    }

    private fun data(operation: Int, params: LongArray = longArrayOf(), maximum: Long = 16L * 1024 * 1024,
        budget: NikonImageBudget? = null): ByteArray {
        val bytes = ByteArrayOutputStream()
        transact(operation, params, true, bytes, maximum, budget = budget)
        return bytes.toByteArray()
    }

    private fun transact(
        operation: Int, params: LongArray, receive: Boolean, sink: OutputStream?, maximum: Long,
        outgoing: ByteArray? = null, progress: (Long) -> Unit = {}, budget: NikonImageBudget? = null, onResponse: ((LongArray) -> Unit)? = null
    ): Long {
        val timeout = budget?.remainingMillis() ?: nikonCommandSeconds(operation) * 1000
        val id = transaction
        trace.request(operation, id)
        if (expectedMake == CameraMake.SONY || transaction > 0) transaction++
        var declared = -1L
        var received = 0L
        var ended = false
        var lastType = -1
        val tracePreview = operation == GET_FHD_PICTURE || operation == GET_LSS_IMAGE
        val probe = sonyProbe.takeIf { make == CameraMake.SONY || expectedMake == CameraMake.SONY }
        val nikon = make == CameraMake.NIKON || expectedMake == CameraMake.NIKON
        val deadline = if (nikon) nikonEvents.deadline(timeout, "0x${operation.toString(16)}") else null
        openingSony = probe != null && (operation == 0x1002 || operation == 0x9210)
        try {
            output.write(NativePtp.command(operation, id, params, receive, outgoing != null))
            if (outgoing != null) {
                check(!receive && outgoing.size <= 4096) { "PTP 发送数据大小无效" }
                val start = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(id.toInt()).putLong(outgoing.size.toLong()).array()
                output.write(packet(9, start))
                output.write(packet(12, uintBytes(id) + outgoing))
            }
            output.flush()
            probe?.start(operation)
            while (true) {
                val header = ByteArray(8).also { input.readFully(it) }
                val length = header.uint(0)
                val type = header.uint(4).toInt()
                lastType = type
                if (length < 8 || (type != 10 && type != 12 && length > 1024 * 1024L)) throw IOException("PTP/IP 控制包长度越界：$length")
                var remaining = length - 8
                when (type) {
                    9 -> {
                        check(remaining in setOf(8L, 12L) && declared < 0 && sink != null) { "重复或无效的数据开始包" }
                        val start = ByteArray(remaining.toInt()).also { input.readFully(it) }
                        check(start.uint(0) == id) { "PTP 事务号不匹配" }
                        declared = if (start.size == 12) ByteBuffer.wrap(start, 4, 8).order(ByteOrder.LITTLE_ENDIAN).long else start.uint(4)
                        check(declared >= 0 && declared <= maximum) { "相机报告的传输大小超出限制：$declared" }
                        if (tracePreview) Log.i("ProofTray.Preview", "wire op=0x${operation.toString(16)} start declared=$declared")
                    }
                    10, 12 -> {
                        check(remaining >= 4 && declared >= 0 && !ended && sink != null) { "PTP 数据包顺序错误" }
                        val tid = ByteArray(4).also { input.readFully(it) }.uint(0)
                        check(tid == id) { "PTP 数据事务号不匹配" }
                        remaining -= 4
                        check(remaining <= declared - received) { "相机发送的数据超过声明长度" }
                        while (remaining > 0) {
                            val count = minOf(remaining, transferBuffer.size.toLong()).toInt()
                            input.readFully(transferBuffer, 0, count)
                            sink.write(transferBuffer, 0, count)
                            received += count
                            trace.progress(received)
                            remaining -= count
                            progress(received)
                        }
                        probe?.progress()
                        if (type == 12) {
                            ended = true
                            if (tracePreview) Log.i("ProofTray.Preview",
                                "wire op=0x${operation.toString(16)} end received=$received declared=$declared")
                        }
                    }
                    7 -> {
                        check(remaining in 6..26 && (remaining - 6) % 4 == 0L) { "PTP 响应包无效" }
                        val response = ByteArray(remaining.toInt()).also { input.readFully(it) }
                        probe?.stop()
                        check(response.uint(2) == id) { "PTP 响应事务号不匹配" }
                        val code = (response[0].toInt() and 255) or ((response[1].toInt() and 255) shl 8)
                        trace.progress(received, code)
                        if (tracePreview) Log.i("ProofTray.Preview", "wire op=0x${operation.toString(16)} response=0x${code.toString(16)}")
                        if (code != 0x2001 && !(nikon && nikonSessionAlreadyOpen(operation, code))) {
                            val detail = "PTP/IP　0x${operation.toString(16)} → 0x${code.toString(16)} · tid=$id"
                            Log.w("ProofTray.Camera", detail)
                            diagnostic(detail)
                            throw PtpResponseException(operation, code, received)
                        }
                        check((!receive && declared < 0) || (ended && received == declared)) { "数据尚未完整接收，相机提前返回成功" }
                        onResponse?.invoke(LongArray((response.size - 6) / 4) { response.uint(6 + 4 * it) })
                        return received
                    }
                    13 -> { check(remaining == 0L); output.write(packet(14)); output.flush() }
                    else -> throw IOException("未预期的 PTP/IP 包类型：$type")
                }
            }
        } catch (error: PtpResponseException) {
            throw error
        } catch (cancelled: CancellationException) {
            closeWithCause(cancelled)
            throw cancelled
        } catch (error: Exception) {
            timeoutFailure?.let { throw it }
            val detail = "PTP/IP 0x${operation.toString(16)} tid=$id stage=$lastType bytes=$received/$declared end=$ended"
            Log.w("ProofTray.Camera", detail, error)
            diagnostic(detail)
            val message = if (error.message.orEmpty().contains("ENOSPC")) "手机空间不足，请腾出空间后重试"
                else "相机传输中断，请检查 Wi-Fi 连接后重试"
            val failure = if (openingSony && error is EOFException) sonyConnectionLimit(error) else IOException(message, error)
            closeWithCause(failure)
            throw failure
        } finally {
            openingSony = false
            deadline?.exit()
            probe?.stop()
        }
    }

    override fun close() = closeWithCause(null)

    private fun sonyConnectionLimit(cause: Throwable? = null): IOException =
        IOException("索尼机身可能已达到连接上限，请断开其他手机或应用后再连接", cause).also { connectionLimit = it }

    private fun closeWithCause(error: Throwable?) {
        val notify = synchronized(closed) {
            if (closed.count == 0L) return
            timeoutFailure = error as? PtpTimeout
            if (openingSony && error is EOFException) sonyConnectionLimit(error)
            closed.countDown()
            val active = connected
            connected = false
            active && error != null
        }
        catalogSignals.update { it + 1 }
        selection.close()
        sonySession.close()
        sonyProbe.close()
        nikonEvents.close()
        transport.close()
        if (notify) onDisconnected(requireNotNull(error))
    }

    private fun frame(stream: DataInputStream, maximum: Int): Pair<Int, ByteArray> {
        val header = ByteArray(8).also { stream.readFully(it) }
        val size = header.uint(0)
        if (size !in 8..maximum.toLong()) throw IOException("握手或事件包长度无效")
        return header.uint(4).toInt() to ByteArray(size.toInt() - 8).also { stream.readFully(it) }
    }

    private fun packet(type: Int, payload: ByteArray = byteArrayOf()): ByteArray =
        ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN).putInt(8 + payload.size).putInt(type).put(payload).array()

    private fun uintBytes(value: Long): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value.toInt()).array()
    private fun ByteArray.uint(offset: Int): Long {
        if (offset < 0 || size - offset < 4) throw EOFException("PTP 字段不完整")
        return ByteBuffer.wrap(this, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffff_ffffL
    }
}
