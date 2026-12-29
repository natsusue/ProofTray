package org.prooftray.app.camera.sony

import java.io.Closeable
import java.io.IOException
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal const val SONY_SELECT_STATUS = 0xd1d8
internal const val SONY_RESOURCE_STATUS = 0xd1d9
internal const val SONY_SELECT_EVENT = 0xc235
internal const val SONY_CONTROL_RESULT = 0xc222
private const val TRANSFER_ENABLE = 0xd30f
private const val TRANSFER_MODE = 0xd310

internal data class SonySelectedFile(val file: SonyMediaFile, val reduced: Boolean)

/** The camera sends its own flat list. It has no per-capture dates or directory IDs. */
internal fun sonySelectedFiles(payload: ByteArray): List<SonySelectedFile> {
    val data = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
    fun length(limit: Int): Int = data.int.also { require(it in 0..limit) { "索尼机身选片记录长度异常" } }
    fun skip(count: Int) {
        require(count in 0..data.remaining()) { "索尼机身选片记录不完整" }
        data.position(data.position() + count)
    }
    return try {
        skip(4)
        val created = data.long
        val count = length((data.remaining() - 4).coerceAtLeast(0) / 68)
        val entries = List(count) {
            val slot = data.int
            val ref = SonyFileRef(slot, data.int.toLong() and 0xffff_ffffL, data.short.toInt() and 0xffff)
            val name = ByteArray(length(minOf(data.remaining(), 16384))).also { data.get(it) }
            val path = name.toString(Charsets.UTF_8).trimEnd('\u0000').replace('\\', '/')
            val format = data.int.toLong() and 0xffff_ffffL
            val size = data.long
            require(size >= 0 && path.substringAfterLast('/').isNotBlank()) { "机身选片缺少文件名或大小" }
            val material = data.sonyMaterialId()
            val imageType = data.get().toInt() and 255
            require(imageType in 0..1) { "不支持机身选择的传输尺寸" }
            val reduced = imageType == 1
            skip(length(data.remaining()))
            skip(1)
            if (data.int != 0) skip(20)
            SonySelectedFile(SonyMediaFile(ref, path, size, format, 0, 0, 0, created, "selection:$created", 0, 0, material), reduced)
        }
        require(!data.hasRemaining()) { "机身选片列表含有未知数据" }
        entries.distinctBy { it.file.ref.id }
    } catch (failure: BufferUnderflowException) { throw IllegalArgumentException("索尼机身选片记录被截断", failure) }
}

internal enum class SonySelectionState { WAITING, START, CANCEL, PAUSE, CLOSED }
internal data class SonySelectionSignal(val state: SonySelectionState, val version: Int)

/** Only the command owner changes controls. The event thread can deliver a result before the PTP response arrives. */
internal class SonySelectionSession(
    private val commands: Any, private val send: (Int, Boolean) -> Unit, private val read: (Int, LongArray) -> ByteArray,
    private val refresh: () -> Unit = {}, private val statusTimeout: Long = 5000
) : Closeable {
    private class Result(val code: Int) {
        val ready = CountDownLatch(1)
        @Volatile var accepted = false
    }

    private val signals = MutableStateFlow(SonySelectionSignal(SonySelectionState.WAITING, 0))
    @Volatile private var enabled = false
    private var transferring = false
    private var files = emptyMap<Long, SonySelectedFile>()
    private var activeVersion = -1
    private var virtualHandles: Set<Long>? = null
    @Volatile private var result: Result? = null
    val current: SonySelectionSignal get() = signals.value

    val events = signals.asStateFlow()

    private data class Availability(val listed: Boolean, val resource: Int) {
        val ready: Boolean get() = listed && resource == 1
    }

    private val availability = MutableStateFlow(Availability(false, 0))
    private var appended = false

    @Synchronized fun update(list: SonyScalar?, resource: SonyScalar?) {
        val status = resource?.takeIf { it.enabled in 1..2 }?.value?.toInt()?.and(255) ?: 0
        val next = Availability(list?.contentsReadable == true, status)
        val ready = availability.value.ready
        availability.value = next
        if (!ready && next.ready && !enabled && current.state == SonySelectionState.WAITING) notify(SonySelectionState.START)
    }

    @Synchronized fun notify(state: SonySelectionState) {
        val previous = current
        if (previous.state == SonySelectionState.CLOSED) return
        if (state == SonySelectionState.START && previous.state == state) {
            if (enabled) appended = true
            return
        }
        appended = false
        signals.value = SonySelectionSignal(state, previous.version + 1)
    }

    @Synchronized fun takeAppend(signal: SonySelectionSignal): Boolean {
        if (current != signal || !appended) return false
        appended = false
        return true
    }

    private suspend fun awaitStatus(signal: SonySelectionSignal, stage: String, expected: (Availability) -> Boolean): Boolean {
        if (current != signal) return false
        if (expected(availability.value)) return true
        val signalled = withTimeoutOrNull(statusTimeout) {
            combine(availability, signals) { status, latest -> expected(status) || latest != signal }.first { it }
        }
        if (current != signal) return false
        if (signalled == null && !expected(availability.value)) synchronized(commands) {
            if (current != signal) return false
            if (!expected(availability.value)) refresh()
        }
        if (current != signal) return false
        if (!expected(availability.value)) throw IOException("索尼机身选片$stage 超时，已复核资源状态，请在机身重试")
        return true
    }

    /** D1D9 is 1 while the camera offers the list and 2 after taking the transfer resource. */
    suspend fun enable(signal: SonySelectionSignal): Boolean {
        synchronized(commands) {
            if (signal.state != SonySelectionState.START || current != signal) return false
            activeVersion = signal.version
        }
        if (!awaitStatus(signal, "等待列表") { it.ready }) return false
        synchronized(commands) {
            if (current != signal) return false
            if (!enabled) enableResource()
        }
        // Property deltas must run on the command executor while the caller waits.
        return awaitStatus(signal, "申请资源") { it.resource == 2 }
    }

    fun event(code: Int, first: Long?, second: Long?) {
        when (code) {
            SONY_CONTROL_RESULT -> {
                val waiting = result ?: return
                if (first != (0x9207_0000L or waiting.code.toLong())) return
                waiting.accepted = second == 1L
                waiting.ready.countDown()
            }
            SONY_SELECT_EVENT -> when (first) {
                1L -> notify(SonySelectionState.START)
                2L -> notify(SonySelectionState.CANCEL)
                3L -> notify(SonySelectionState.PAUSE)
            }
        }
    }

    private fun enableResource() {
        val response = Result(TRANSFER_ENABLE)
        result = response
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
        try {
            send(TRANSFER_ENABLE, true)
            // Once the command succeeded it must be released even when its vendor event never arrives.
            enabled = true
            val remaining = (deadline - System.nanoTime()).coerceAtLeast(0)
            if (!response.ready.await(remaining, TimeUnit.NANOSECONDS)) throw IOException("等待机身选片模式确认超时")
            if (!response.accepted) throw IOException("机身未允许选片发送，请确认机身传输设置")
        } finally { result = null }
    }

    fun begin(signal: SonySelectionSignal): List<SonySelectedFile> = synchronized(commands) {
        if (!enabled || current != signal || signal.state != SonySelectionState.START) return@synchronized emptyList()
        val entries = sonySelectedFiles(read(0x923f, longArrayOf()))
        if (entries.isEmpty() || current != signal) return@synchronized emptyList()
        // D310 completes on the command response. Only D30F requires an extra OperationResults event.
        if (!transferring) {
            send(TRANSFER_MODE, true)
            transferring = true
        }
        if (current != signal) return@synchronized emptyList()
        files = entries.associateBy { it.file.ref.id }
        entries
    }

    fun ownVirtualList(signal: SonySelectionSignal, handles: Set<Long>) = synchronized(commands) {
        check(current == signal && signal.state == SonySelectionState.START) { "机身选片列表已变化" }
        activeVersion = signal.version
        virtualHandles = handles
    }

    fun checkSelected(handle: Long, stamp: Long) = synchronized(commands) {
        val virtual = virtualHandles
        if (virtual != null) {
            check(activeVersion == current.version && activeVersion.toLong() == stamp && handle in virtual) { "机身选片已结束" }
        } else selected(handle, stamp)
        Unit
    }

    fun selected(handle: Long, stamp: Long): SonySelectedFile = synchronized(commands) {
        val selected = files[handle]
        check(transferring && activeVersion == current.version && selected != null && selected.file.modifiedUtc == stamp) {
            "机身选片已变化或暂停，请在机身重新确认传输"
        }
        selected
    }

    fun skip(file: SonyMediaFile) = synchronized(commands) {
        if (activeVersion != current.version || files[file.ref.id]?.file != file) return@synchronized
        read(0x9240, longArrayOf(file.ref.content, file.ref.selector))
        Unit
    }

    fun cancelBatch(version: Int, cancelOnCamera: () -> Unit) = synchronized(commands) {
        if (current.version != version || current.state != SonySelectionState.START) return@synchronized
        try {
            if ((enabled || virtualHandles != null) && activeVersion == version) cancelOnCamera()
        } finally {
            if (current.version == version) notify(SonySelectionState.CANCEL)
        }
    }

    fun disable() = synchronized(commands) {
        files = emptyMap()
        virtualHandles = null
        val previous = activeVersion
        activeVersion = -1
        try {
            if (transferring) {
                transferring = false
                send(TRANSFER_MODE, false)
            }
        } finally {
            try {
                if (enabled) send(TRANSFER_ENABLE, false)
            } finally {
                enabled = false
                synchronized(this) {
                    if (current.version == previous) {
                        val more = appended
                        notify(SonySelectionState.WAITING)
                        if (more) notify(SonySelectionState.START)
                    }
                }
            }
        }
    }

    override fun close() {
        notify(SonySelectionState.CLOSED)
        result?.ready?.countDown()
    }
}
