package org.prooftray.app.camera

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.AsyncTimeout
import org.json.JSONObject
import org.prooftray.app.data.PreviewImageInfo
import org.prooftray.app.domain.DownloadVariant

internal open class PtpInitFailure(message: String, cause: Throwable? = null) : IOException(message, cause)

internal class PtpDirectory(val dates: List<CameraCaptureDay>, val hasMore: () -> Boolean, val next: () -> List<Long>)

/** Standard PTP behavior. An identified camera has exactly one session for the lifetime of the transport. */
internal abstract class PtpSession(protected val link: PtpLink, val make: CameraMake) : Closeable {
    protected val lock get() = link.lock
    protected val closed get() = link.closed
    protected val connected get() = link.connected
    protected val device get() = link.device
    protected val mode get() = link.mode
    protected var operations: Set<Int>
        get() = link.operations
        set(value) { link.operations = value }

    open fun initiatorGuid(identity: UUID) = ptpClientGuid(identity)
    open val clientName: String get() = "Android Device"
    open val countFromZero: Boolean get() = false
    open suspend fun beforeConnect() = Unit
    open fun handshakeDeadline(): AsyncTimeout? = null
    open fun rejection(reason: Long): IOException = IOException("机身拒绝了连接，请检查相机的连接模式和确认提示")
    open fun responder(ack: ByteArray, identity: UUID) = Unit
    open fun validateDevice(info: JSONObject) = Unit

    abstract suspend fun open(identity: UUID)

    private val browsing = Mutex()
    open suspend fun <T> browse(block: suspend () -> T): T = browsing.withLock { block() }
    open val catalogDegraded: Boolean get() = false
    open fun restoreEvents(stillWanted: () -> Boolean) = false
    open val previewPolicy = PreviewPolicy()
    open fun photoHeader(photo: RemotePhoto): ByteArray? = null

    protected fun identifyBeforeSession() {
        try { link.readDevice() }
        catch (error: PtpResponseException) { if (error.response != 0x2003) throw error }
    }

    protected fun openStandardSession(id: Long) {
        link.transact(0x1002, longArrayOf(id), false, null, 0)
        link.startTransactions()
    }

    open fun finish() = Unit
    override fun close() = Unit
    open fun probeAnswered() = Unit
    open fun eventsLost(error: Throwable): Boolean = false
    open fun commandDeadline(operation: Int, timeoutMillis: Long?): AsyncTimeout? = null
    open fun commandSent(operation: Int) = Unit
    open fun dataReceived() = Unit
    open fun commandComplete() = Unit
    open fun accepts(operation: Int, response: Int): Boolean = false
    open fun traceImage(operation: Int): Boolean = false
    open fun ioFailure(error: Throwable): IOException? = null
    open fun userRefresh() = Unit
    open fun event(code: Int, payload: ByteArray) = catalogEvent(code)

    protected fun catalogEvent(code: Int) {
        when (code) {
            0x4004, 0x4005, 0x400b -> link.storageChanged()
            0x4002, 0x4003, 0x400d -> link.catalogSignal()
        }
    }

    open fun directory(direction: CatalogDirection, day: CameraCaptureDay?): PtpDirectory? = null
    open val hasMediaIdentity: Boolean get() = false
    open fun storageIds(): LongArray = NativePtp.handles(link.data(0x1004))
    open fun objectHandles(storage: Long): LongArray = NativePtp.handles(link.data(0x1007, longArrayOf(storage, 0, 0)))
    protected open fun volumeLabel(storage: Long): String? = null
    protected open fun rawInfo(handle: Long): JSONObject = JSONObject(NativePtp.info(link.data(0x1008, longArrayOf(handle)), false))

    open fun objectInfo(handle: Long, verify: Boolean = false, selection: Long? = null): JSONObject {
        val info = rawInfo(handle)
        if (info.getLong("size") == 0xffff_ffffL && 0x9803 in operations) {
            try {
                val size = link.data(0x9803, longArrayOf(handle, 0xdc04))
                if (size.size == 8) info.put("size", ByteBuffer.wrap(size).order(ByteOrder.LITTLE_ENDIAN).long)
            } catch (_: PtpResponseException) { /* Unknown size remains explicitly unsupported. */ }
        }
        return info
    }

    protected open fun recoveredFile(recorded: RemotePhoto, hasCheckpoint: Boolean): Pair<Long, JSONObject>? = null

    fun confirmDownload(current: RemotePhoto, recorded: RemotePhoto, session: CameraBrowseSession,
        recovering: Boolean, hasCheckpoint: Boolean): RemotePhoto {
        check(connected && session.link === link && recorded.cameraIdentity == session.sourceId) { "相机会话已变化" }
        val revision = link.catalogRevision
        val recovered = if (recovering) recoveredFile(recorded, hasCheckpoint) else null
        val handle = recovered?.first ?: current.handle
        val info = recovered?.second ?: objectInfo(handle, verify = true, selection = current.selectionStamp)
        val observed = cameraPhoto(info, handle, session.sourceId, session.cameraName, recorded) { current.asset.previewUri }
            ?: throw CameraFileChanged("原文件已不在机身目录中")
        val verified = observed.copy(selectionStamp = current.selectionStamp, volume = volumeLabel(observed.storage))
        if (revision != link.catalogRevision) throw CameraFileChanged("复核时机身存储卡已变化")
        validateCameraFile(recorded, verified, recovering)
        val source = if (current.asset.cameraFileKey == verified.asset.cameraFileKey) current else recorded
        return source.copy(handle = handle, volume = verified.volume, catalogVersion = verified.catalogVersion)
    }

    open val chunkSize: Int get() = 1024 * 1024
    open fun supportsPartial(size: Long) = 0x101b in operations && size < 0xffff_ffffL

    open fun partial(handle: Long, offset: Long, count: Int, destination: OutputStream, firstRead: Boolean): Long {
        check(offset <= 0xffff_ffffL && 0x101b in operations) { "分段读取不可用；重试时将改为整文件传输" }
        try {
            return link.transact(0x101b, longArrayOf(handle, offset, count.toLong()), true, destination, count.toLong())
        } catch (error: PtpResponseException) {
            if (error.response == 0x2005) operations = operations - 0x101b
            throw error
        }
    }

    open fun original(handle: Long, destination: OutputStream, maximum: Long, progress: (Long) -> Unit): Long =
        link.transact(0x1009, longArrayOf(handle), true, destination, maximum, progress = progress)

    open fun portableSize(photo: RemotePhoto, requested: DownloadVariant, batchId: String) = requested

    open fun portableImage(handle: Long, selectedAt: Long?, eightMp: Boolean, checkActive: () -> Unit): ByteArray =
        error("请在导入列表选择原片")

    open fun preview(photo: RemotePhoto, detailed: Boolean, checkActive: () -> Unit): CameraPreview {
        checkActive()
        val (operation, parameters) = thumbnailRequest(photo.handle)
        val bytes = synchronized(lock) { link.data(operation, parameters) }
        val info = PreviewImageInfo.read(bytes) ?: error("相机没有返回可解码的预览；可尝试导入原片后查看")
        val extension = if (info.mimeType.startsWith("image/hei")) "heic" else "jpg"
        return CameraPreview(bytes, info.dimensions, operation, extension)
    }
}
