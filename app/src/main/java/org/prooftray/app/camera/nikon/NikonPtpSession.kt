package org.prooftray.app.camera.nikon

import android.net.Network
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import okio.AsyncTimeout
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraMode
import org.prooftray.app.camera.CameraPreview
import org.prooftray.app.camera.DirectPtpTransport
import org.prooftray.app.camera.GET_THUMB
import org.prooftray.app.camera.NativePtp
import org.prooftray.app.camera.PreviewPolicy
import org.prooftray.app.camera.PtpLink
import org.prooftray.app.camera.PtpResponseException
import org.prooftray.app.camera.PtpSession
import org.prooftray.app.camera.RemotePhoto
import org.prooftray.app.camera.canTryAnotherPreview
import org.prooftray.app.camera.ptpUInt
import org.prooftray.app.camera.ptpVolumeLabel
import org.prooftray.app.data.PreviewImageInfo
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat

internal fun nikonPtpLink(
    network: Network?, host: String, port: Int, mode: CameraMode, disconnected: (Throwable) -> Unit = {}, diagnostic: (String) -> Unit = {}
): PtpLink = PtpLink(host, port, mode,
    DirectPtpTransport(network, host, port, connectTimeout = 30_000, commandTimeout = NIKON_COMMAND_TIMEOUT_MS), disconnected, diagnostic) {
    NikonPtpSession(it)
}

internal val PtpLink.nikon: NikonPtpSession get() = checkNotNull(protocol as? NikonPtpSession) { "当前传图会话不是尼康相机" }

/** Nikon owns its command budget, separate event fallback, host registration and camera-rendered downloads. */
internal class NikonPtpSession(link: PtpLink, private val alreadyOpen: Boolean = false) : PtpSession(link, CameraMake.NIKON) {
    private val nikonEvents = NikonSessionEvents(lock, link::requestProbe, link::closeWithCause, ::retireNikonEvents)
    private val volumes = mutableMapOf<Long, String?>()
    private var volumeRevision = -1
    @Volatile private var eventSocketLost = false
    @Volatile private var eventQuery: Int? = null
    @Volatile private var queryFailures = 0
    override val catalogDegraded: Boolean get() = eventSocketLost && (eventQuery == null || queryFailures >= 3)
    private val rejectedPreviewOperations = mutableSetOf<Int>()
    var instruction: (NikonInstruction) -> Unit = {}
    val station: Boolean get() = mode == CameraMode.STA
    val wmu: Boolean get() = mode == CameraMode.AP && supportsNikonWmu(operations)

    override fun handshakeDeadline() = if (mode == CameraMode.STA) nikonEvents.deadline(10_000, "局域网握手") else null

    override suspend fun open(identity: UUID) {
        synchronized(lock) {
            if (link.identified) link.setCommandTimeout(NIKON_COMMAND_TIMEOUT_MS)
            nikonEvents.start()
            if (!link.identified) identifyBeforeSession()
            if (!alreadyOpen) openStandardSession(1L)
            if (!link.identified) link.readDevice()
            if (mode == CameraMode.AP) operations = nikonOperations(operations) { op, params -> link.data(op, params) }
            nikonEventOperation(operations, device.optString("model"))?.let { op ->
                eventQuery = op
                nikonEvents.observe(::readNikonEvents)
            }
        }
    }

    override fun commandDeadline(operation: Int, timeoutMillis: Long?): AsyncTimeout =
        nikonEvents.deadline(timeoutMillis ?: nikonCommandSeconds(operation) * 1000, "0x${operation.toString(16)}")
    override fun accepts(operation: Int, response: Int) = nikonSessionAlreadyOpen(operation, response)
    override fun traceImage(operation: Int) = operation == GET_FHD_PICTURE || operation == GET_LSS_IMAGE
    override fun probeAnswered() = nikonEvents.received()
    override fun finish() = nikonEvents.close()
    override fun close() = nikonEvents.close()

    override fun eventsLost(error: Throwable): Boolean {
        nikonEvents.eventDisconnected(error)
        return true
    }

    override fun event(code: Int, payload: ByteArray) {
        nikonEvents.received()
        val params = LongArray((payload.size - 6) / 4) { payload.ptpUInt(6 + it * 4) }
        onNikonEvent(NikonEvent(code, params))
    }

    private fun retireNikonEvents(error: Throwable) {
        val failed = link.detachEvents() ?: return
        eventSocketLost = true
        runCatching { failed.close() }
        Log.w("ProofTray.Camera", "Nikon event socket ended, data connection retained", error)
        link.diagnostic("尼康事件通道已关闭，继续通过命令通道传图")
        link.refreshCatalog()
    }

    override fun restoreEvents(stillWanted: () -> Boolean): Boolean {
        try {
            val restored = link.replaceEvents({ catalogDegraded && stillWanted() }) {
                if (!nikonEvents.rearmEvents()) false else {
                    eventSocketLost = false
                    true
                }
            }
            if (restored) {
                link.diagnostic("尼康事件通道已恢复，正在复核目录")
                link.refreshCatalog()
            }
            return restored
        } catch (stop: CancellationException) { throw stop }
        catch (error: Exception) {
            Log.i("ProofTray.Camera", "Nikon event channel unavailable: ${error.javaClass.simpleName}")
            return false
        }
    }

    private fun onNikonEvent(event: NikonEvent) {
        if (event.code in setOf(0x4002, 0x4003, 0x400d)) {
            if (link.captureObjectEvents) link.catalogInbox.record(event.code, event.parameters.firstOrNull())
            link.catalogSignal()
            return
        }
        when (val instruction = event.instruction) {
            // LSS marked-image transfers belong to the classic Bluetooth task. Wi-Fi suspends that task.
            NikonInstruction.START_TRANSFER, NikonInstruction.END_TRANSFER -> Unit
            null -> catalogEvent(event.code)
            else -> this.instruction(instruction)
        }
    }

    private fun readNikonEvents() {
        if (!connected) return
        val operation = eventQuery ?: return
        val bytes = ByteArrayOutputStream()
        try { link.transact(operation, longArrayOf(), false, bytes, 1024 * 1024L) }
        catch (error: PtpResponseException) {
            if (error.response == 0xf001 || error.response == 0xf002) throw error
            if (error.response == 0x2005 || error.response == 0x2006) {
                operations = operations - operation
                eventQuery = nikonEventOperation(operations, device.optString("model"))?.takeUnless { it == operation }
                queryFailures = 0
                if (catalogDegraded) link.refreshCatalog()
            } else eventQueryFailed()
            return
        }
        val events = nikonEventRecords(operation, bytes.toByteArray()) ?: return eventQueryFailed()
        val wasDegraded = catalogDegraded
        queryFailures = 0
        if (wasDegraded) link.refreshCatalog()
        events.forEach(::onNikonEvent)
    }

    private fun eventQueryFailed() {
        if (queryFailures < 3 && ++queryFailures == 3 && eventSocketLost) link.refreshCatalog()
    }

    /** Snapshot the old WMU list only on a manual request. Always release both list locks before the next command. */
    fun markedHandles(): LongArray = synchronized(lock) {
        check(connected && wmu) { "机身没有提供旧式待传列表" }
        link.transact(0x9407, longArrayOf(3), false, null, 0)
        try { NativePtp.handles(link.data(0x9408)) }
        finally {
            if (connected) {
                try { link.transact(0x9407, longArrayOf(0), false, null, 0) }
                catch (failure: PtpResponseException) { link.closeWithCause(failure); throw failure }
            }
        }
    }

    override fun volumeLabel(storage: Long): String? {
        if (0x1005 !in operations || storage !in 1..0xffff_ffffL) return null
        if (volumeRevision != link.catalogRevision) { volumes.clear(); volumeRevision = link.catalogRevision }
        if (storage !in volumes) {
            volumes[storage] = try { ptpVolumeLabel(link.data(0x1005, longArrayOf(storage))) }
                catch (_: PtpResponseException) { null }
        }
        return volumes[storage]
    }

    fun supportsLocation(): Boolean = 0x9523 in operations

    fun updateRequestedTime(payload: ByteArray) = synchronized(lock) {
        if (connected && 0x952a in operations) {
            link.transact(0x952a, longArrayOf(), false, null, 0, outgoing = payload)
        }
    }

    fun updateLocation(payload: ByteArray) = synchronized(lock) {
        require(payload.size == 41)
        check(supportsLocation()) { "相机未报告 Wi-Fi 位置同步能力" }
        try { link.transact(0x9523, longArrayOf(), false, null, 0, outgoing = payload) }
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
                synchronized(lock) { link.data(request.operation, request.parameters(handle), timeoutMillis = budget.remainingMillis()) }
            }
        }
        if (request.operation != GET_PARTIAL_SPECIFIC_THUMB) return synchronized(lock) {
            link.data(request.operation, request.parameters(handle), timeoutMillis = budget.remainingMillis())
        }
        // Release the command lock between chunks so the event channel can run its scheduled probe.
        return nikonPartialImage(handle, checkNotNull(request.size), ::waitForCamera, budget) { params ->
            checkActive()
            synchronized(lock) {
                check(connected) { "相机传图会话已结束" }
                val bytes = ByteArrayOutputStream(params[3].toInt())
                var total = 0L
                link.transact(request.operation, params, false, bytes, params[3], timeoutMillis = budget.remainingMillis(),
                    onResponse = { total = it.getOrNull(1) ?: 0L })
                NikonImagePart(bytes.toByteArray(), total)
            }
        }
    }

    private var profileBatch: String? = null
    private val nikonProfile by lazy {
        NikonImageProfile(device.optString("model"), device.optString("version")) { operation, arguments -> link.data(operation, arguments) }
    }

    override fun portableSize(photo: RemotePhoto, requested: DownloadVariant, batchId: String): DownloadVariant = synchronized(lock) {
        if (requested != DownloadVariant.CAMERA_JPEG_8MP) return@synchronized requested
        check(connected) { "相机会话已失效" }
        if (profileBatch != batchId) { nikonProfile.newBatch(); profileBatch = batchId }
        nikonProfile.choose(requested, photo.asset.format, operations)
    }


    override fun portableImage(handle: Long, selectedAt: Long?, eightMp: Boolean, checkActive: () -> Unit): ByteArray {
        checkActive()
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

    override val previewPolicy = PreviewPolicy(interleaved = true, recoverOrientation = true)

    override fun preview(photo: RemotePhoto, detailed: Boolean, checkActive: () -> Unit): CameraPreview {
        val handle = photo.handle
        val candidates = synchronized(lock) { nikonPreviewCommands(detailed, operations, rejectedPreviewOperations) }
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
    override fun photoHeader(photo: RemotePhoto): ByteArray? = synchronized(lock) {
        val size = photo.asset.sizeBytes
        if (photo.asset.format !in setOf(MediaFormat.JPEG, MediaFormat.RAW) ||
            size <= 0 || !supportsPartial(size)) return@synchronized null
        val count = minOf(size, 64L * 1024).toInt()
        val bytes = ByteArrayOutputStream(count)
        try {
            link.partial(photo.handle, 0, count, bytes, firstRead = true)
        } catch (_: PtpResponseException) { return@synchronized null }
        catch (unsupported: IllegalStateException) { if (!supportsPartial(size)) return@synchronized null else throw unsupported }
        bytes.toByteArray()
    }


    private fun largePartialOp(): Int? = 0x9431.takeIf { it in operations }
    override fun supportsPartial(size: Long) = largePartialOp() != null || super.supportsPartial(size)

    override fun partial(handle: Long, offset: Long, count: Int, destination: OutputStream, firstRead: Boolean): Long {
        if (offset <= 0xffff_ffffL && 0x101b in operations) {
            try { return super.partial(handle, offset, count, destination, firstRead) }
            catch (error: PtpResponseException) {
                if (error.response != 0x2005 || error.receivedBytes > 0) throw error
            }
        }
        val operation = checkNotNull(largePartialOp()) { "分段读取不可用；重试时将改为整文件传输" }
        val parameters = longArrayOf(handle, offset and 0xffff_ffffL, offset ushr 32, count.toLong(), 0)
        try { return link.transact(operation, parameters, true, destination, count.toLong()) }
        catch (error: PtpResponseException) {
            if (error.response == 0x2005) operations = operations - operation
            throw error
        }
    }

    fun registrationCode(): String = synchronized(lock) {
        check(make == CameraMake.NIKON && 0x952b in operations && 0x935a in operations) { "这台相机未报告主机登记能力，请使用机身连接向导" }
        val bytes = link.data(0x952b)
        val count = if (bytes.size >= 4) bytes.ptpUInt(0).toInt() else 0
        if (count == 0 && bytes.size == 4) return@synchronized ""
        check(count in 1..16 && bytes.size >= 4 + count && bytes.copyOfRange(4, 4 + count).all { it.toInt() in 0..9 }) {
            "机身配对码格式尚未适配，请勿自动确认；保留当前机身提示以便调试"
        }
        bytes.copyOfRange(4, 4 + count).joinToString("") { it.toString() }
    }

    fun confirmRegistration() = synchronized(lock) {
        check(make == CameraMake.NIKON && 0x935a in operations) { "当前相机未提供尼康主机登记" }
        link.transact(0x935a, longArrayOf(0x2001), false, null, 0)
        Unit
    }
}
