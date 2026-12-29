package org.prooftray.app.camera.sony

import android.net.Network
import android.os.Build
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okio.AsyncTimeout
import org.json.JSONObject
import org.prooftray.app.camera.CameraCaptureDay
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraMode
import org.prooftray.app.camera.CameraPreview
import org.prooftray.app.camera.CatalogDirection
import org.prooftray.app.camera.NativePtp
import org.prooftray.app.camera.PtpDirectory
import org.prooftray.app.camera.PtpInitFailure
import org.prooftray.app.camera.PtpLink
import org.prooftray.app.camera.PtpPipe
import org.prooftray.app.camera.PtpResponseException
import org.prooftray.app.camera.PtpSession
import org.prooftray.app.camera.PtpTimeout
import org.prooftray.app.camera.RemotePhoto
import org.prooftray.app.camera.UnsupportedCameraImage
import org.prooftray.app.camera.cameraObjectId
import org.prooftray.app.camera.cameraSerial
import org.prooftray.app.camera.cameraSerialMatches
import org.prooftray.app.camera.canTryAnotherPreview
import org.prooftray.app.camera.ptpClientGuid
import org.prooftray.app.camera.ptpUInt
import org.prooftray.app.data.PreviewImageInfo

internal fun sonyClientGuid(identity: UUID) = ptpClientGuid(identity, ByteOrder.LITTLE_ENDIAN)

internal fun sonyPtpLink(
    network: Network?, host: String, port: Int, mode: CameraMode, access: SonyAccess? = null, info: SonyDescription? = null,
    ownsHotspot: Boolean = false, selection: Boolean = false, disconnected: (Throwable) -> Unit = {}, diagnostic: (String) -> Unit = {},
    entry: SonyEntry = SonyEntry.MANUAL, authorize: suspend (SonyDescription) -> Unit = { check(it.pairingRequired != true) { "索尼机身要求 Wi-Fi 配对" } }
): PtpLink = PtpLink(host, port, mode, SonyTransport(network, host, port, access), disconnected, diagnostic) {
    SonyPtpSession(it, access, info, ownsHotspot, selection, entry, authorize)
}

internal val PtpLink.sony: SonyPtpSession get() = checkNotNull(protocol as? SonyPtpSession) { "当前传图会话不支持索尼操作" }

/** Only a Sony link owns an import session, selection queue, virtual media and transaction probe. */
internal class SonyPtpSession(
    link: PtpLink, private val sonyAccess: SonyAccess? = null, initialSonyInfo: SonyDescription? = null,
    private val ownsSonyHotspot: Boolean = false, private val initialSelection: Boolean = false,
    private val entry: SonyEntry = SonyEntry.MANUAL, private val authorize: suspend (SonyDescription) -> Unit
) : PtpSession(link, CameraMake.SONY) {
    override fun initiatorGuid(identity: UUID) = sonyClientGuid(identity)
    override val clientName get() = Build.MODEL.orEmpty().take(39).ifBlank { "Android Device" }
    override val countFromZero = true
    val transferGate = SonyTransferGate()
    override suspend fun <T> browse(block: suspend () -> T): T = transferGate.browse(block)

    private val sonyProbe = SonyCommandProbe(link::requestProbe, link::closeWithCause)
    @Volatile private var opening = false
    private var sonyContents: SonyContentsCatalog? = null
    private var sonyMtp: SonyMtpCatalog? = null
    private var multipleStorages = false
    private var sonyInfo = initialSonyInfo
    private var sonyInitiator: UUID? = null
    private var sonyResponder: UUID? = null
    @Volatile private var sonySession = newSonySession()
    private val selection = SonySelectionSession(lock, ::sendSonyControl, { code, params -> sonyRequest(code, params).data },
        refresh = { sonySession.recheckProperties() })
    @Volatile private var virtual = newVirtualMedia()
    val virtualSelection: Boolean get() = sonySession.legacyTransfer && sonyMtp != null
    val signals get() = selection.events
    private var selectedOriginal: Long? = null
    private var sonyOriginal: SonyMediaFile? = null
    private var sonyReadStamp: Long? = null
    private val rejectedPreviewOperations = mutableSetOf<Int>()

    private fun newSonySession() = SonyImportSession(lock, closed, ::sonyRequest, link::readDevice, link::storageChanged,
        { link.closeWithCause(PtpTimeout("索尼机身切换传输模式超时")) }, link.diagnostic)

    private fun newVirtualMedia() = SonyVirtualMedia(lock, sonySession, selection) { NativePtp.handles(link.data(0x1004)) }

    override suspend fun beforeConnect() {
        val transport = link.transport as? SonyTransport ?: return
        val known = sonyInfo ?: return
        val info = transport.imagingViaSsh(known)
        info.checkImport(sonyAccess, entry, finalCheck = false)
        authorize(info)
        sonyInfo = info
    }

    override fun rejection(reason: Long): IOException = when (reason) {
        1L -> SonyInitiatorRejected()
        2L -> connectionLimit()
        else -> super.rejection(reason)
    }

    override fun responder(ack: ByteArray, identity: UUID) {
        val responder = sonyResponderId(ack, identity)
        val previous = sonyResponder
        check(previous == null || (responder != null && sonyNetworkMatches(previous, responder))) {
            "索尼功能切换后机身标识已变化，请重新连接"
        }
        sonyResponder = responder
    }

    override fun validateDevice(info: JSONObject) {
        if (!link.identified || (connected && !link.switching)) return
        val previous = cameraSerial(device.optString("serial"))
        val serial = cameraSerial(info.optString("serial"))
        check(device.optString("model") == info.optString("model") &&
            (previous == null || (serial != null && cameraSerialMatches(previous, serial)))) {
            "初始化传图会话时索尼机身身份发生变化"
        }
    }

    override suspend fun open(identity: UUID) {
        sonyInitiator = identity
        openSonyImport(SonyFunction.TRANSFER) { info -> link.awaitApproval { authorize(info) } }
    }

    override fun commandDeadline(operation: Int, timeoutMillis: Long?): AsyncTimeout? {
        opening = operation == 0x1002 || operation == 0x9210
        return null
    }

    override fun commandSent(operation: Int) = sonyProbe.start(operation)
    override fun dataReceived() = sonyProbe.progress()
    override fun commandComplete() {
        opening = false
        sonyProbe.stop()
    }

    override fun ioFailure(error: Throwable): IOException? = if (opening && error is EOFException) connectionLimit(error) else null
    private fun connectionLimit(cause: Throwable? = null) = PtpInitFailure("索尼机身可能已达到连接上限，请断开其他手机或应用后再连接", cause)
    override fun probeAnswered() = sonyProbe.answered()

    override fun event(code: Int, payload: ByteArray) {
        val first = if (payload.size >= 10) payload.ptpUInt(6) else null
        if (first == SONY_VIRTUAL_MEDIA && sonyContents == null) {
            if (code == 0x4004) virtual.added()
            if (code == 0x4005) virtual.removed()
        }
        sonySession.onEvent(code, first)
        selection.event(code, first, if (payload.size >= 14) payload.ptpUInt(10) else null)
        when (code) {
            0xc201, 0xc202, 0xc206, SONY_CONTENTS_CHANGED -> link.catalogSignal()
            else -> catalogEvent(code)
        }
    }

    override fun userRefresh() { if (virtualSelection) virtual.refresh() }

    override fun finish() {
        try { selection.disable() } finally { sonySession.finish() }
        if (ownsSonyHotspot && mode == CameraMode.AP && connected) {
            sonySession.hotspotOffControl()?.let { code ->
                sendSonyControl(code, true)
                if (connected) sendSonyControl(code, false)
            }
        }
    }

    override fun close() {
        selection.close()
        sonySession.close()
        sonyProbe.close()
    }

    private fun sonyRequest(operation: Int, params: LongArray): SonyReply {
        val bytes = ByteArrayOutputStream()
        var parameters = longArrayOf()
        val limit = if (operation == 0x9209 || operation == 0x923f) 16L * 1024 * 1024 else 1024L * 1024
        link.transact(operation, params, false, bytes, limit, onResponse = { parameters = it })
        return SonyReply(bytes.toByteArray(), parameters)
    }

    private fun hasVirtualSelection(): Boolean {
        if (0x9805 !in operations) return false
        val available = try { 0x1004 in operations && virtual.detect() }
        catch (error: PtpResponseException) {
            if (error.response !in setOf(0x2005, 0x2013, 0x2019)) throw error
            false
        }
        return (!connected && initialSelection) || selection.current.state == SonySelectionState.START || available
    }

    private inline fun openSonyImport(requested: SonyFunction, approve: (SonyDescription) -> Unit) {
        val identified = if (!connected && link.identified) {
            link.startTransactions()
            operations
        } else null
        sonySession.updateSelection = selection::update
        val modern = sonySession.open(identified, sonyInfo, sonyAccess, ::hasVirtualSelection, entry, requested) { description ->
            val info = if (description.deviceId == null && description.pairingRequired == true) {
                description.copy(deviceId = sonyResponder)
            } else description
            approve(info)
            sonyInfo = info
        }
        if (modern) {
            sonyContents = SonyContentsCatalog({ op, params -> link.data(op, params) }, sonySession::slots)
        } else if (requested == SonyFunction.TRANSFER && 0x9805 in operations) {
            sonyMtp = SonyMtpCatalog(operations) { op, params -> link.data(op, params) }
        }
    }

    /** The caller owns both the transfer gate and the command lock. A mode change keeps the Wi-Fi route and SSH session. */
    private fun switchSonyFunction(requested: SonyFunction) {
        check(connected && !link.finishing) { "索尼传图会话已结束" }
        if (sonySession.function.supports(requested)) return
        val identity = checkNotNull(sonyInitiator)
        val before = sonyInfo
        try {
            selection.disable()
            sonySession.finish()
            link.retireChannels()
            check(!closed.await(100, TimeUnit.MILLISECONDS)) { "索尼会话切换已取消" }
            sonyContents = null
            sonyMtp = null
            selectedOriginal = null
            sonyOriginal = null
            sonyReadStamp = null
            rejectedPreviewOperations.clear()
            synchronized(closed) {
                check(closed.count != 0L) { "索尼会话切换已取消" }
                sonySession = newSonySession()
                virtual = newVirtualMedia()
            }
            link.initializeChannels(identity)
            openSonyImport(requested) { info ->
                check(before?.deviceId == info.deviceId && before?.pairingRequired == info.pairingRequired) {
                    "切换功能时机身登记已变化，请重新连接"
                }
            }
            link.storageChanged()
        } catch (failure: Exception) {
            link.closeWithCause(failure)
            throw failure
        } finally { link.finishSwitch() }
    }

    fun resumeBrowsing() = synchronized(lock) {
        if (!connected || link.finishing || selection.current.state == SonySelectionState.START) return@synchronized
        switchSonyFunction(SonyFunction.TRANSFER)
        if (virtualSelection) {
            virtual.refresh()
            virtual.requirePhoneMode()
        } else if (sonyContents != null) sonySession.recheckProperties()
    }

    /** Scope auxiliary Sony requests to the session that authenticated the camera. PTP channels remain private. */
    suspend fun <T> withSonyService(service: SonyService, use: suspend (PtpPipe) -> T): T = transferGate.browse {
        require(service != SonyService.PTP)
        val sony = link.transport as? SonyTransport ?: error("当前连接未使用索尼网络服务")
        synchronized(lock) {
            check(connected && !link.finishing && selection.current.state != SonySelectionState.START) {
                "请先完成当前传图"
            }
            if (service == SonyService.STREAM) {
                check(sonyInfo?.remoteControl.equals("Enable", true)) { "机身未开放遥控服务" }
                switchSonyFunction(SonyFunction.REMOTE)
            }
        }
        try {
            currentCoroutineContext().ensureActive()
            sony.openService(service).use { use(it) }
        } finally {
            if (service == SonyService.STREAM) synchronized(lock) {
                if (connected && !link.finishing) switchSonyFunction(SonyFunction.TRANSFER)
            }
        }
    }

    fun transferNotified() {
        if (selection.current.state != SonySelectionState.START) selection.notify(SonySelectionState.START)
    }

    fun recheckCatalog() {
        if (connected && sonyContents != null) sonySession.recheckProperties()
    }

    fun selectionSession(): SonySelectionSession = synchronized(lock) {
        check(connected && (virtualSelection || (sonyContents != null && sonySession.canSelectOnCamera))) { "机身未开放选片发送，请改用手机选片" }
        selection
    }

    suspend fun beginVirtualSelection(signal: SonySelectionSignal): LongArray = virtual.begin(signal) {
        check(connected && virtualSelection) { "旧式机身选片不可用" }
        checkNotNull(sonyMtp).handles(SONY_VIRTUAL_MEDIA) ?: NativePtp.handles(link.data(0x1007, longArrayOf(SONY_VIRTUAL_MEDIA, 0, 0)))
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
        link.transact(0x9207, sonySession.controlParameters(code), false, null, 0, outgoing = value)
    }

    fun cancelSelection(version: Int) = selection.cancelBatch(version) {
        if (connected && virtualSelection) virtual.finish(cancelled = true)
        else if (connected && sonySession.canCancelSelection) {
            link.transact(0x9207, sonySession.controlParameters(0xd311), false, null, 0, outgoing = byteArrayOf(0, 0))
        }
    }

    override fun directory(direction: CatalogDirection, day: CameraCaptureDay?): PtpDirectory? = synchronized(lock) {
        val cursor = sonyContents?.cursor(direction = direction, startAt = day) ?: return@synchronized null
        PtpDirectory(cursor.dates, { cursor.hasMore }) { synchronized(lock) { cursor.next() } }
    }

    fun changes(completedThrough: (String) -> Long): SonyCatalogChanges? = synchronized(lock) {
        val catalog = sonyContents ?: return@synchronized null
        SonyCatalogChanges(completedThrough) { expectedRevision, changes ->
            synchronized(lock) {
                if (!connected) throw CancellationException("传图会话已结束")
                if (link.catalogRevision != expectedRevision) throw SonyCatalogNotReady()
                catalog.remember(changes)
            }
        }
    }

    fun changePage(slot: Int, time: Long, limit: Int, local: Boolean): SonyContentPage = synchronized(lock) {
        checkNotNull(sonyContents).page(slot, time, limit, local)
    }

    override fun storageIds(): LongArray {
        if (sonyContents != null) return sonySession.slots().map(Int::toLong).toLongArray()
        if (virtualSelection) virtual.requirePhoneMode()
        val ids = super.storageIds()
        if (virtualSelection && SONY_VIRTUAL_MEDIA in ids) {
            virtual.added()
            throw SonyCatalogNotReady()
        }
        multipleStorages = ids.size > 1
        return ids
    }

    override fun objectHandles(storage: Long): LongArray {
        check(sonyContents == null) { "索尼内容目录需要按拍摄日期读取" }
        if (virtualSelection) virtual.requirePhoneMode()
        return sonyMtp?.handles(storage, multipleStorages) ?: super.objectHandles(storage)
    }

    override fun recoveredFile(recorded: RemotePhoto, hasCheckpoint: Boolean): Pair<Long, JSONObject>? {
        if (recorded.selectionStamp != null) return null
        val file = sonyContents?.recover(recorded, hasCheckpoint) ?: return null
        sonyOriginal = file
        selectedOriginal = null
        sonyReadStamp = null
        return file.ref.id to file.info()
    }

    override val hasMediaIdentity: Boolean get() = sonyContents != null

    override fun rawInfo(handle: Long): JSONObject = sonyMtp?.info(handle) ?: super.rawInfo(handle)

    override fun objectInfo(handle: Long, verify: Boolean, selection: Long?): JSONObject {
        sonyContents?.let { catalog ->
            val file = when {
                selection != null -> this.selection.selected(handle, selection).file
                verify -> catalog.verify(handle)
                else -> catalog.file(handle)
            }
            if (verify) { sonyOriginal = file; selectedOriginal = selection; sonyReadStamp = null }
            return file.info()
        }
        if (virtualSelection) {
            if (selection != null) virtual.validate(handle, selection) else virtual.requirePhoneMode()
            if (verify) selectedOriginal = selection
        }
        return super.objectInfo(handle, verify, selection)
    }

    override fun portableImage(handle: Long, selectedAt: Long?, eightMp: Boolean, checkActive: () -> Unit): ByteArray {
        checkActive()
        return synchronized(lock) {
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
                    link.data(SONY_PREVIEW, file.ref.preview(true))
                } else {
                    check(0x9803 in operations) { "机身未提供 2MP 副本，请改用原片" }
                    sonyPreviewProperty(link.data(0x9803, longArrayOf(handle, SONY_SCREEN_PROP.toLong())))
                        ?: throw UnsupportedCameraImage("机身未提供有效的 2MP 副本，请改用原片")
                }
            } finally { sonyOriginal = null; selectedOriginal = null; sonyReadStamp = null }
        }
    }

    override fun preview(photo: RemotePhoto, detailed: Boolean, checkActive: () -> Unit): CameraPreview {
        checkActive()
        return synchronized(lock) { sonyPreview(photo, detailed) }
    }

    private fun sonyPreview(photo: RemotePhoto, detailed: Boolean): CameraPreview {
        val handle = photo.handle
        val file = sonyContents?.file(handle)
        if (file != null) {
            check(cameraObjectId(file.info(), photo.cameraIdentity) == photo.asset.id) {
                "照片目录已更换，请刷新后查看预览"
            }
        }
        val requests = sonyPreviewRequests(handle, file?.ref, detailed, rejectedPreviewOperations)
        var best: CameraPreview? = null
        for ((op, params) in requests) {
            if (op in rejectedPreviewOperations) continue
            val response = try { link.data(op, params) } catch (error: PtpResponseException) {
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

    override val chunkSize get() = SONY_CHUNK
    override fun supportsPartial(size: Long) = true
    override fun original(handle: Long, destination: OutputStream, maximum: Long, progress: (Long) -> Unit): Long =
        error("索尼原片需要分段读取")

    override fun partial(handle: Long, offset: Long, count: Int, destination: OutputStream, firstRead: Boolean): Long {
        if (virtualSelection) selectedOriginal?.let { virtual.validate(handle, it) }
        val file = sonyContents?.let { catalog -> selectedOriginal?.let { selection.selected(handle, it).file } ?: catalog.file(handle) }
        if (file != null) return readSonyFile(file, offset, count, destination, firstRead)
        val args = longArrayOf(handle, offset and 0xffff_ffffL, offset ushr 32, SONY_CHUNK.toLong())
        return link.transact(0x9211, args, true, destination, count.toLong())
    }

    private fun readSonyFile(file: SonyMediaFile, offset: Long, count: Int, destination: OutputStream, firstRead: Boolean): Long {
        check(file == sonyOriginal) { "传输中的原片已重新编目，请刷新后重新选择" }
        check(offset < file.size && count <= file.size - offset) { "读取范围超出原片大小，请刷新导入列表" }
        val reportSize = firstRead && sonySession.reportFileSize
        val args = file.ref.chunk(offset, count, reportSize)
        var metadata = longArrayOf()
        val received = link.transact(SONY_FILE, args, true, destination, count.toLong(), onResponse = { metadata = it })
        validateSonyReadMetadata(metadata, file.size, sonyReadStamp ?: file.modifiedUtc, reportSize)?.let { sonyReadStamp = it }
        if (offset + received == file.size) {
            try {
                finishSonyPayload(offset + received, file.size) {
                    link.transact(SONY_FILE, file.ref.finish(), false, ByteArrayOutputStream(1), 1)
                }?.let { Log.i("ProofTray.Camera", "Sony file fully received; final release acknowledgement unavailable", it) }
            } finally { sonyOriginal = null; selectedOriginal = null; sonyReadStamp = null }
        }
        return received
    }
}
