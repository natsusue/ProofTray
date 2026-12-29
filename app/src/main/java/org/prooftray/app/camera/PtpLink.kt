package org.prooftray.app.camera

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.prooftray.app.domain.DownloadVariant

/** One command/observer socket pair. The installed protocol owns authentication, events and media semantics. */
internal class PtpLink(
    private val host: String, private val port: Int, val mode: CameraMode, val transport: PtpTransport,
    private val onDisconnected: (Throwable) -> Unit, val diagnostic: (String) -> Unit, createSession: (PtpLink) -> PtpSession
) : Closeable {
    val lock = Any()
    val closed = CountDownLatch(1)
    val trace = CameraSessionTrace()
    val catalogInbox = CameraCatalogInbox()
    @Volatile var captureObjectEvents = false
    @Volatile var connected = false
        private set
    @Volatile var finishing = false
        private set
    @Volatile private var failure: Throwable? = null
    @Volatile private var awaitingUser = false
    @Volatile private var eventPipe: PtpPipe? = null
    @Volatile private var retiringEvents: PtpPipe? = null
    private var eventConnection: Long? = null
    private var replacingEvents = false
    private var transaction = 0L
    private var genericInitiator = true
    private lateinit var command: PtpPipe
    private val transferBuffer = ByteArray(64 * 1024)
    lateinit var device: JSONObject
        private set
    val identified get() = ::device.isInitialized
    @Volatile var operations = emptySet<Int>()
    @Volatile var protocol: PtpSession = createSession(this)
        private set
    val make get() = protocol.make
    private val catalogSignals = MutableStateFlow(0L)
    val catalogSequence: Long get() = catalogSignals.value
    private val revision = AtomicInteger()
    val catalogRevision: Int get() = revision.get()

    suspend fun connect(identity: UUID, initiator: CameraMake = make) {
        // A manually identified device remembers the name and GUID encoding of the original generic handshake.
        genericInitiator = initiator == CameraMake.OTHER
        require(port in 1..65535 && host.isNotBlank()) { "相机地址或端口无效" }
        try {
            protocol.beforeConnect()
            currentCoroutineContext().ensureActive()
            synchronized(lock) { initializeChannels(identity) }
            protocol.open(identity)
            currentCoroutineContext().ensureActive()
            synchronized(closed) {
                check(closed.count != 0L) { "传图会话已断开" }
                connected = true
            }
        } catch (error: Exception) {
            close()
            if (error is CancellationException || error is PtpInitFailure) throw error
            (failure as? IOException)?.let { throw it }
            throw IOException("连接相机失败：${error.message}", error)
        }
    }

    /** A manual IP can be promoted once, after reading GetDeviceInfo on the original sockets. */
    fun identify(factory: (PtpLink) -> PtpSession): PtpSession {
        check(identified && make == CameraMake.OTHER && closed.count != 0L) { "相机连接已变化" }
        val next = factory(this)
        synchronized(closed) {
            if (connected || closed.count == 0L || make != CameraMake.OTHER) {
                next.close()
                throw CancellationException("相机连接已变化")
            }
            protocol = next
        }
        return next
    }

    suspend fun awaitApproval(request: suspend () -> Unit) {
        awaitingUser = true
        try {
            check(closed.count != 0L) { "传图会话已断开" }
            request()
            currentCoroutineContext().ensureActive()
        } finally { awaitingUser = false }
    }

    fun initializeChannels(identity: UUID) {
        command = transport.open()
        val guid = if (genericInitiator) ptpClientGuid(identity) else protocol.initiatorGuid(identity)
        val name = if (genericInitiator) "ProofTray" else protocol.clientName
        val (type, body) = handshake(command, NativePtp.initialize(guid, name))
        if (type == 5) {
            val reason = body.ptpUInt(0)
            diagnostic("PTP/IP InitFail 0x${reason.toString(16)}")
            throw protocol.rejection(reason)
        }
        check(type == 2 && body.size >= 24) { "PTP/IP 初始化响应无效" }
        protocol.responder(body, identity)
        val connection = body.ptpUInt(0)
        eventConnection = connection
        val events = transport.open(event = true)
        val (eventType, eventBody) = handshake(events, ptpEventRequest(connection))
        if (eventType == 5) {
            diagnostic("PTP/IP 事件通道 InitFail 0x${eventBody.ptpUInt(0).toString(16)}")
            throw IOException("机身拒绝建立传图事件通道，请查看机身连接提示")
        }
        check(eventType == 4) { "PTP/IP 事件通道未被相机接受" }
        events.setReadTimeoutMillis(0)
        listenToEvents(events)
    }

    fun setCommandTimeout(millis: Int) = command.setReadTimeoutMillis(millis)
    fun startTransactions() { transaction = 1L }

    fun retireChannels() {
        val previous = eventPipe
        retiringEvents = previous
        transact(0x1003, longArrayOf(), false, null, 0)
        eventPipe = null
        previous?.close()
        command.close()
        transaction = 0L
    }

    fun finishSwitch() { retiringEvents = null }
    val switching: Boolean get() = retiringEvents != null

    private fun handshake(pipe: PtpPipe, request: ByteArray): Pair<Int, ByteArray> {
        val deadline = protocol.handshakeDeadline()
        try {
            pipe.output.write(request)
            pipe.output.flush()
            return pipe.readControlPacket()
        } finally { deadline?.exit() }
    }

    private fun listenToEvents(events: PtpPipe) {
        trace.events = "已建立"
        eventPipe = events
        Thread({
            try {
                while (closed.count != 0L && eventPipe === events) {
                    val (kind, payload) = events.readControlPacket()
                    if (eventPipe !== events) return@Thread
                    when (kind) {
                        13 -> if (payload.isEmpty()) sendEventPacket(14, events)
                        14 -> if (payload.isEmpty()) {
                            protocol.probeAnswered()
                        }
                        8 -> if (payload.size >= 6 && retiringEvents !== events) protocol.event(payload.ptpCode(), payload)
                    }
                }
            } catch (error: Exception) {
                if (eventPipe !== events || retiringEvents === events || closed.count == 0L) return@Thread
                trace.events = "读取结束"
                if (!protocol.eventsLost(error)) closeFromEvents(events, error)
            }
        }, "ProofTray-PTP-events").apply { isDaemon = true; start() }
    }

    fun detachEvents(): PtpPipe? = synchronized(closed) {
        if (closed.count == 0L) return null
        val events = eventPipe ?: return null
        eventPipe = null
        trace.events = "已关闭，保留命令通道"
        events
    }

    fun requestProbe() = sendEventPacket(13)

    private fun sendEventPacket(type: Int, events: PtpPipe? = eventPipe) {
        val output = events?.output ?: throw IOException("相机事件通道未建立")
        synchronized(output) {
            if (eventPipe !== events) return
            output.write(ptpPacket(type))
            output.flush()
        }
    }

    /** The connection number belongs to the command session. Only one replacement may be in flight. */
    fun replaceEvents(stillWanted: () -> Boolean, rearm: () -> Boolean): Boolean {
        val connection = synchronized(closed) {
            if (!connected || eventPipe != null || replacingEvents || !stillWanted()) return false
            val number = eventConnection ?: return false
            replacingEvents = true
            number
        }
        var candidate: PtpPipe? = null
        try {
            val events = transport.replacementEvents()
            candidate = events
            if (!stillWanted()) return false
            events.output.write(ptpEventRequest(connection))
            events.output.flush()
            val (type, body) = events.readControlPacket()
            if (type != 4 || body.isNotEmpty()) return false
            events.setReadTimeoutMillis(0)
            synchronized(closed) {
                if (!connected || eventConnection != connection || eventPipe != null || !stillWanted() || !rearm()) return false
                listenToEvents(events)
                candidate = null
            }
            return true
        } finally {
            candidate?.let { runCatching { it.close() } }
            synchronized(closed) { replacingEvents = false }
        }
    }

    fun storageChanged() {
        catalogInbox.reset(reload = true)
        revision.incrementAndGet()
        refreshCatalog()
    }

    private val explicitRefresh = AtomicInteger()
    val userRefresh: Int get() = explicitRefresh.get()

    fun refreshCatalog(user: Boolean = false) {
        if (user) {
            explicitRefresh.incrementAndGet()
            protocol.userRefresh()
        }
        catalogInbox.record(0, null)
        catalogSignals.update { it + 1 }
    }

    fun catalogSignal() { catalogSignals.update { it + 1 } }

    suspend fun awaitCatalogChange(after: Long, timeoutMillis: Long?) {
        if (timeoutMillis == null) catalogSignals.first { it != after || !connected }
        else withTimeoutOrNull(timeoutMillis) { catalogSignals.first { it != after || !connected } }
    }

    fun readDevice(): Set<Int> {
        val info = JSONObject(NativePtp.info(data(0x1001), true))
        val detected = ptpCameraMake(info.optString("manufacturer"), info.optInt("vendor"))
        check(make == CameraMake.OTHER || detected == make) { "Wi-Fi 设备与所选相机厂商不符" }
        protocol.validateDevice(info)
        if (!connected) device = info
        operations = info.getJSONArray("operations").let { values -> (0 until values.length()).map { values.getInt(it) }.toSet() }
        return operations
    }

    fun finishImportSession() = synchronized(lock) {
        if (!connected) return@synchronized
        finishing = true
        try { protocol.finish() } finally {
            if (connected) transact(0x1003, longArrayOf(), false, null, 0)
        }
        Unit
    }

    fun storageIds() = synchronized(lock) { protocol.storageIds() }
    fun objectHandles(storage: Long) = synchronized(lock) { protocol.objectHandles(storage) }
    fun objectInfo(handle: Long) = synchronized(lock) { protocol.objectInfo(handle) }
    fun confirmDownload(current: RemotePhoto, recorded: RemotePhoto, session: CameraBrowseSession, recovering: Boolean,
        hasCheckpoint: Boolean = true) = synchronized(lock) { protocol.confirmDownload(current, recorded, session, recovering, hasCheckpoint) }
    val chunkSize get() = protocol.chunkSize
    fun supportsPartial(size: Long) = protocol.supportsPartial(size)
    fun partial(handle: Long, offset: Long, count: Int, destination: OutputStream, firstRead: Boolean): Long = synchronized(lock) {
        require(offset >= 0 && count in 1..(4 * 1024 * 1024))
        protocol.partial(handle, offset, count, destination, firstRead)
    }
    fun original(handle: Long, destination: OutputStream, maximum: Long, progress: (Long) -> Unit) =
        synchronized(lock) { protocol.original(handle, destination, maximum, progress) }
    fun portableSize(photo: RemotePhoto, requested: DownloadVariant, batchId: String) =
        synchronized(lock) { protocol.portableSize(photo, requested, batchId) }
    fun portableImage(handle: Long, selectedAt: Long?, eightMp: Boolean, checkActive: () -> Unit) =
        protocol.portableImage(handle, selectedAt, eightMp, checkActive)
    fun preview(photo: RemotePhoto, detailed: Boolean, checkActive: () -> Unit) = protocol.preview(photo, detailed, checkActive)

    fun data(operation: Int, params: LongArray = longArrayOf(), maximum: Long = 16L * 1024 * 1024, timeoutMillis: Long? = null): ByteArray {
        val bytes = ByteArrayOutputStream()
        transact(operation, params, true, bytes, maximum, timeoutMillis = timeoutMillis)
        return bytes.toByteArray()
    }

    fun transact(
        operation: Int, params: LongArray, receive: Boolean, sink: OutputStream?, maximum: Long,
        outgoing: ByteArray? = null, progress: (Long) -> Unit = {}, timeoutMillis: Long? = null, onResponse: ((LongArray) -> Unit)? = null
    ): Long {
        val session = protocol
        val id = transaction
        trace.request(operation, id)
        if (session.countFromZero || id > 0) transaction++
        val preview: ((String) -> Unit)? = if (session.traceImage(operation)) {
            { stage -> Log.i("ProofTray.Preview", "wire op=0x${operation.toString(16)} $stage") }
        } else null
        val exchange = PtpExchange(command, id, transferBuffer, preview)
        val deadline = session.commandDeadline(operation, timeoutMillis)
        try {
            check(outgoing == null || (!receive && outgoing.size <= 4096)) { "PTP 发送数据大小无效" }
            exchange.send(NativePtp.command(operation, id, params, receive, outgoing != null), outgoing)
            session.commandSent(operation)
            val reply = exchange.read(sink, maximum, { bytes ->
                trace.progress(bytes)
                progress(bytes)
            }, session::dataReceived)
            session.commandComplete()
            val code = reply.code
            trace.progress(exchange.received, code)
            preview?.invoke("response=0x${code.toString(16)}")
            if (code != 0x2001 && !session.accepts(operation, code)) {
                val detail = "PTP/IP　0x${operation.toString(16)} → 0x${code.toString(16)} · tid=$id"
                Log.w("ProofTray.Camera", detail)
                diagnostic(detail)
                throw PtpResponseException(operation, code, exchange.received)
            }
            exchange.requireComplete(receive)
            if (exchange.deliveryFailure == null) onResponse?.invoke(reply.parameters())
        } catch (error: PtpResponseException) {
            throw error
        } catch (cancelled: CancellationException) {
            closeWithCause(cancelled)
            throw cancelled
        } catch (error: Exception) {
            (failure as? IOException)?.let { throw it }
            val detail = "PTP/IP 0x${operation.toString(16)} ${exchange.describe()}"
            Log.w("ProofTray.Camera", detail, error)
            diagnostic(detail)
            val message = if (error.message.orEmpty().contains("ENOSPC")) "手机空间不足，请腾出空间后重试"
                else "相机传输中断，请检查 Wi-Fi 连接后重试"
            val exception = session.ioFailure(error) ?: IOException(message, error)
            closeWithCause(exception)
            throw exception
        } finally {
            deadline?.exit()
            session.commandComplete()
        }
        // The peer's response was consumed and validated. This error belongs only to the local file.
        exchange.deliveryFailure?.let { throw it }
        return exchange.received
    }

    override fun close() = closeWithCause(null)
    fun closeWithCause(error: Throwable?) = closeFromEvents(null, error)

    private fun closeFromEvents(events: PtpPipe?, error: Throwable?) {
        val notify = synchronized(closed) {
            if (events != null && (eventPipe !== events || retiringEvents === events)) return
            if (closed.count == 0L) return
            failure = error?.let { protocol.ioFailure(it) ?: it }
            closed.countDown()
            val active = connected
            connected = false
            (active || awaitingUser) && error != null
        }
        catalogSignal()
        protocol.close()
        transport.close()
        if (notify) onDisconnected(requireNotNull(failure))
    }
}
