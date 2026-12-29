package org.prooftray.app.camera.sony

import java.io.Closeable
import java.io.IOException
import java.nio.BufferUnderflowException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okio.AsyncTimeout
import org.prooftray.app.camera.PtpResponseException

internal class SonyReply(val data: ByteArray, val parameters: LongArray)

/** One Sony import session. Only the event reader posts changes, and only the command owner reads properties. */
internal class SonyImportSession(
    private val commands: Any, private val closed: CountDownLatch, private val request: (Int, LongArray) -> SonyReply,
    private val readDevice: () -> Set<Int>, private val slotsChanged: () -> Unit, private val abort: () -> Unit,
    private val diagnostic: (String) -> Unit
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val propertiesChanged = AtomicBoolean()
    private val deviceChanged = AtomicBoolean()
    private val modeUpdates = ArrayBlockingQueue<Unit>(1)
    @Volatile private var transferError: Long? = null
    private var mtpType = 0
    var legacyTransfer = false
        private set
    var function = SonyFunction.TRANSFER
        private set
    private var controls = emptySet<Int>()
    private var propertyOption = false
    private val properties = mutableMapOf<Int, SonyScalar>()

    val reportFileSize: Boolean get() = properties[SONY_CONTENT_VERSION]?.supportsFileSizeReport == true
    val canSelectOnCamera: Boolean get() = 0xd30f in controls && 0xd310 in controls
    val canCancelSelection: Boolean get() = 0xd311 in controls
    var updateSelection: ((SonyScalar?, SonyScalar?) -> Unit)? = null

    fun controlParameters(code: Int): LongArray =
        if (propertyOption) longArrayOf(code.toLong(), 1) else longArrayOf(code.toLong())

    fun hotspotOffControl(): Int? {
        fun available(property: Int): Boolean {
            val state = properties[property] ?: return false
            return state.enabled in 1..2 && (state.value and 0xffff) == 1L
        }
        return when {
            0xd308 in controls && available(0xd12b) -> 0xd308
            0xd2e8 in controls && available(0xd296) -> 0xd2e8
            else -> null
        }
    }

    /** Only operations up to and including SDIO Connect(3) participate in initialization recovery. */
    inline fun open(
        identified: Set<Int>?, discovered: SonyDescription?, access: SonyAccess?, noinline virtualMedia: () -> Boolean = { false },
        entry: SonyEntry = SonyEntry.MANUAL, requested: SonyFunction = SonyFunction.TRANSFER, authorize: (SonyDescription) -> Unit = {}
    ): Boolean {
        var first = identified
        var info = discovered ?: SonyDescription()
        var retries = 0
        while (true) {
            val operations = try {
                synchronized(commands) {
                    check(closed.count != 0L) { "传图会话已断开" }
                    val supported = first ?: readDevice()
                    if (0x923a in supported) info = info.complete(entry) { file -> request(0x923a, longArrayOf(file.code)).data }
                    info.checkImport(access, entry)
                    supported
                }
            } catch (error: PtpResponseException) {
                retries = retryInitialization(error, retries)
                first = null
                continue
            }
            // Waiting for a user decision must not hold the command lock or consume an initialization retry.
            authorize(info)
            try {
                synchronized(commands) {
                    check(closed.count != 0L) { "传图会话已断开" }
                    function = info.function(requested)
                    initialize(info, operations)
                }
            } catch (error: PtpResponseException) {
                retries = retryInitialization(error, retries)
                first = null
                continue
            }
            synchronized(commands) { startTransfer(info.contentsMode, operations, virtualMedia) }
            return info.contentsMode
        }
    }

    private fun retryInitialization(error: PtpResponseException, retries: Int): Int {
        if (retries >= 7 || (error.response != 0x201e && error.response != 0xa101)) throw error
        if (error.response == 0x201e) synchronized(commands) {
            check(closed.count != 0L) { "传图会话已断开" }
            request(0x1003, longArrayOf())
        }
        val next = retries + 1
        diagnostic("索尼传图会话初始化 · 0x${error.response.toString(16)} · ${next} 秒后重试")
        check(!closed.await(next.toLong(), TimeUnit.SECONDS)) { "传图会话已断开" }
        return next
    }

    private fun startTransfer(contentsMode: Boolean, negotiated: Set<Int>, virtualMedia: () -> Boolean) {
        if (!contentsMode && 0x9209 !in negotiated && 0x9212 !in negotiated) return
        refreshProperties(changedOnly = false)
        // After SDIO setup the device can advertise different operations. Later reads require DeviceInfoChanged.
        val operations = try { readDevice() } catch (_: PtpResponseException) { negotiated }
        if (function == SonyFunction.TRANSFER && 0x9212 in operations) {
            legacyTransfer = true
            if (!virtualMedia()) startMtp(camera = false)
        }
        observeChanges()
    }

    private fun initialize(description: SonyDescription, operations: Set<Int>) {
        propertyOption = false
        controls = emptySet()
        val sdio = description.usesSdioOpen(operations)
        if (sdio) request(0x9210, longArrayOf(1, function.code))
        else request(0x1002, longArrayOf(1))
        if (!sdio && description.server == null && 0x9201 !in operations && 0x9202 !in operations) return

        fun connect(phase: Long) { request(0x9201, longArrayOf(phase, 0, 0)) }
        connect(1)
        connect(2)
        val version = if (0x9216 in operations) request(0x9216, longArrayOf()).parameters.firstOrNull() else null
        propertyOption = (version ?: 0L) >= 310
        val parameters = if (propertyOption) longArrayOf(300, 1) else longArrayOf(300)
        controls = sonyExtendedCodes(request(0x9202, parameters).data).controls
        connect(3)
    }

    fun slots(): List<Int> {
        val readable = (1..2).filter { properties[SONY_SLOT_ONE + it - 1]?.contentsReadable == true }
        if (readable.isEmpty()) diagnostic("索尼机身尚未报告可读卡槽，请检查存储卡和智能手机传输状态")
        return readable
    }

    fun onEvent(code: Int, parameter: Long?) {
        when (code) {
            SONY_PROPERTIES_CHANGED -> {
                propertiesChanged.set(true)
                modeUpdates.offer(Unit)
            }
            0x4008 -> deviceChanged.set(true)
            SONY_TRANSFER_EVENT -> {
                transferError = parameter ?: 0L
                modeUpdates.offer(Unit)
                return
            }
            else -> return
        }
        changes.trySend(Unit)
    }

    fun recheckProperties() = synchronized(commands) {
        if (closed.count != 0L && scope.isActive) refreshProperties(changedOnly = false, recheck = true)
    }

    private fun refreshProperties(changedOnly: Boolean, recheck: Boolean = false) {
        val kind = if (changedOnly) 1L else 0L
        val params = if (propertyOption) longArrayOf(kind, 1) else longArrayOf(kind)
        val updated = try { sonyTransferProperties(request(0x9209, params).data, controls) }
        catch (error: BufferUnderflowException) { throw IllegalArgumentException("索尼属性表不完整", error) }
        val changed = (changedOnly || recheck) && (SONY_SLOT_ONE..SONY_SLOT_TWO).any { code ->
            code in updated && properties[code]?.contentsReadable != updated[code]?.contentsReadable
        }
        if (!changedOnly) properties.clear()
        properties.putAll(updated)
        if (recheck || SONY_SELECT_STATUS in updated || SONY_RESOURCE_STATUS in updated) {
            updateSelection?.invoke(properties[SONY_SELECT_STATUS], properties[SONY_RESOURCE_STATUS])
        }
        if (changed) slotsChanged()
    }

    private fun observeChanges() {
        scope.launch {
            for (signal in changes) {
                synchronized(commands) {
                    if (!isActive) return@launch
                    if (propertiesChanged.getAndSet(false)) update { refreshProperties(changedOnly = true) }
                    if (isActive && deviceChanged.getAndSet(false)) update { readDevice() }
                }
            }
        }
    }

    private inline fun update(read: () -> Unit) {
        try { read() }
        catch (stop: CancellationException) { throw stop }
        catch (error: Exception) {
            // Keep the previous snapshot on a rejected or malformed update. Transport errors already close the link.
            if (closed.count != 0L) diagnostic(error.message ?: "索尼机身状态更新失败")
        }
    }

    /** Legacy MTP requires permission for phone selection. The property change can precede the command response. */
    private fun awaitTransferMode() {
        val message = "机身尚未允许手机选片，请检查传输模式后重试"
        val timeout = object : AsyncTimeout() { override fun timedOut() = abort() }
        timeout.timeout(5, TimeUnit.SECONDS)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        timeout.enter()
        try {
            while (true) {
                check(closed.count != 0L) { "传图会话已断开" }
                transferError?.let { error("机身未进入手机选片模式（0xC20D · $it），请检查机身提示") }
                if (properties[SONY_TRANSFER_ENABLED]?.value == 1L) return
                val remaining = deadline - System.nanoTime()
                check(remaining > 0 && modeUpdates.poll(remaining, TimeUnit.NANOSECONDS) != null) { message }
                if (propertiesChanged.getAndSet(false)) refreshProperties(changedOnly = true)
            }
        } finally { if (timeout.exit()) throw IOException(message) }
    }

    /** The virtual storage is selected by the camera. Only phone selection waits for D295. */
    fun startMtp(camera: Boolean) = synchronized(commands) {
        val type = if (camera) 1 else 2
        if (!legacyTransfer || mtpType == type) return@synchronized
        endMtp()
        transferError = null
        request(0x9212, longArrayOf(type.toLong(), 1, 0))
        mtpType = type
        if (!camera) {
            try { awaitTransferMode() }
            catch (error: Exception) {
                if (closed.count != 0L) runCatching { endMtp(cancelled = true) }
                throw error
            }
        }
    }

    fun endMtp(cancelled: Boolean = false) = synchronized(commands) {
        val type = mtpType
        if (type == 0) return@synchronized
        mtpType = 0
        request(0x9212, longArrayOf(type.toLong(), 0, if (cancelled) 1 else 0))
        Unit
    }

    fun finish() {
        close()
        endMtp()
    }

    override fun close() {
        scope.cancel()
        changes.close()
        modeUpdates.offer(Unit)
    }
}
