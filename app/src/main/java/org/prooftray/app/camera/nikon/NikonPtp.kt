package org.prooftray.app.camera.nikon

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.prooftray.app.camera.NativePtp
import org.prooftray.app.camera.PtpResponseException
import org.prooftray.app.camera.PtpTimeout
import org.prooftray.app.domain.DownloadVariant

private const val NIKON_GET_EVENT = 0x90c7
private const val NIKON_GET_EVENT_EX = 0x941c
internal const val NIKON_COMMAND_TIMEOUT_MS = 180_000
private const val PARTIAL_THUMB_CHUNK = 10 * 1024
private const val MAX_PREVIEW_BYTES = 16 * 1024 * 1024

/** The Bluetooth part of 2004 follows a one-byte mask and, when present, the fixed Wi-Fi descriptor. */
internal fun nikonSppLength(packet: ByteArray): Int {
    require(packet.isNotEmpty() && packet[0].toInt() and 2 != 0) { "机身未提供经典蓝牙传图配置" }
    val offset = if (packet[0].toInt() and 1 != 0) 98 else 1
    require(packet.size >= offset + 4) { "机身经典蓝牙传图配置不完整" }
    return ByteBuffer.wrap(packet, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int.coerceAtLeast(0)
}

internal class NikonImagePart(val data: ByteArray, val total: Long)
internal class NikonReceivedImage(val bytes: ByteArray, val variant: DownloadVariant)

/** Missing and unrenderable thumbnails have different fallbacks. Never retry a command that already delivered data. */
internal fun nikonImageFallback(size: DownloadVariant, retry: Boolean, error: PtpResponseException): DownloadVariant? {
    if (error.receivedBytes != 0L || size == DownloadVariant.ORIGINAL || error.response !in setOf(0x2010, 0xa20d)) return null
    if (retry || (size == DownloadVariant.CAMERA_JPEG_8MP && error.response == 0x2010)) return DownloadVariant.ORIGINAL
    return DownloadVariant.CAMERA_JPEG
}

/** The same budget covers every part of one image. Only a zero-data DeviceBusy reply may be retried. */
internal class NikonImageBudget(private val now: () -> Long = System::nanoTime) {
    private val started = now()
    private var busySteps = 0
    private var generating = 0

    fun remainingMillis(): Long {
        val remaining = NIKON_COMMAND_TIMEOUT_MS - (now() - started) / 1_000_000L
        if (remaining <= 0) throw PtpTimeout("尼康机内图像接收超时")
        return remaining
    }

    fun waitBusy(response: Int, wait: () -> Boolean): Boolean {
        val steps = when (response) {
            0x2019 -> {
                if (busySteps >= 30) return false
                1 shl (busySteps++ / 3).coerceAtMost(4)
            }
            0xa20c -> {
                if (++generating > 10) return false
                20 // Thumbnail generation in progress. Keep the 1 s delay interruptible in 50 ms slices.
            }
            else -> return false
        }
        repeat(steps) {
            remainingMillis()
            if (!wait()) return false
        }
        return true
    }
}

internal fun <T> nikonImageWhenReady(waitForCamera: () -> Boolean, budget: NikonImageBudget = NikonImageBudget(), fetch: () -> T): T {
    while (true) {
        budget.remainingMillis()
        try { return fetch() }
        catch (error: PtpResponseException) {
            if (error.receivedBytes != 0L || !budget.waitBusy(error.response, waitForCamera)) throw error
        }
    }
}

/** Response parameter two is the size of the complete camera-rendered image, independent of the original file. */
internal fun nikonPartialImage(
    handle: Long, size: Int, waitForCamera: () -> Boolean, budget: NikonImageBudget = NikonImageBudget(), fetch: (LongArray) -> NikonImagePart
): ByteArray {
    var image: ByteArray? = null
    var offset = 0
    while (true) {
        val count = minOf(PARTIAL_THUMB_CHUNK, (image?.size ?: PARTIAL_THUMB_CHUNK) - offset)
        val part = nikonImageWhenReady(waitForCamera, budget) { fetch(longArrayOf(handle, size.toLong(), offset.toLong(), count.toLong())) }
        check(part.total in 1..MAX_PREVIEW_BYTES.toLong()) { "尼康分段预览总长度无效" }
        val output = image ?: ByteArray(part.total.toInt()).also { image = it }
        check(part.total == output.size.toLong() && part.data.size in 1..minOf(count, output.size - offset)) {
            "尼康分段预览长度已变化或未返回有效数据"
        }
        part.data.copyInto(output, offset)
        offset += part.data.size
        if (offset == output.size) return output
    }
}

internal fun nikonEventOperation(operations: Set<Int>, model: String = ""): Int? = when {
    NIKON_GET_EVENT_EX in operations -> NIKON_GET_EVENT_EX
    NIKON_GET_EVENT in operations -> NIKON_GET_EVENT
    model.trim().uppercase().removePrefix("NIKON ") == "D3300" -> NIKON_GET_EVENT
    else -> null
}

internal fun nikonCommandSeconds(operation: Int): Long = when (operation) {
    NIKON_GET_EVENT, NIKON_GET_EVENT_EX -> 60L
    else -> NIKON_COMMAND_TIMEOUT_MS / 1000L
}

internal enum class NikonInstruction { START_TRANSFER, END_TRANSFER, UPDATE_TIME, CURRENT_LOCATION, NEW_LOCATION }

internal class NikonEvent(val code: Int, val parameters: LongArray) {
    val instruction: NikonInstruction? get() {
        if (code != 0xc700) return null
        val value = parameters.getOrNull(1)
        return when (parameters.firstOrNull()) {
            1L -> when (value) {
                0x11L -> NikonInstruction.START_TRANSFER
                0x22L -> NikonInstruction.END_TRANSFER
                else -> null
            }
            2L -> NikonInstruction.UPDATE_TIME
            3L -> when (value) {
                0L -> NikonInstruction.CURRENT_LOCATION
                0x11L -> NikonInstruction.NEW_LOCATION
                else -> null
            }
            else -> null
        }
    }
}

/** Legacy events always carry one parameter. Each extended record specifies its own parameter count. */
internal fun nikonEventRecords(operation: Int, payload: ByteArray): List<NikonEvent>? {
    val data = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
    val extended = operation == NIKON_GET_EVENT_EX
    val count = when {
        extended && data.remaining() >= 4 -> data.int
        operation == NIKON_GET_EVENT && data.remaining() >= 2 -> data.short.toInt() and 0xffff
        else -> return null
    }
    val minimumSize = if (extended) 4 else 6
    if (count !in 0..data.remaining() / minimumSize) return null
    val events = ArrayList<NikonEvent>(count)
    repeat(count) {
        if (data.remaining() < minimumSize) return null
        val code = data.short.toInt() and 0xffff
        val parameters = if (extended) data.short.toInt() and 0xffff else 1
        if (parameters > data.remaining() / 4) return null
        events.add(NikonEvent(code, LongArray(parameters) { data.int.toLong() and 0xffff_ffffL }))
    }
    return events
}

/** SnapBridge also accepts SessionAlreadyOpen for OpenSession when reconnecting to the camera. */
internal fun nikonSessionAlreadyOpen(operation: Int, response: Int): Boolean = operation == 0x1002 && response == 0x201e

/** GetVendorCodes(Operation) returns an array of 32-bit values. Only the 16-bit entries are PTP opcodes. */
internal fun nikonOperations(base: Set<Int>, read: (Int, LongArray) -> ByteArray): Set<Int> {
    if (0x9439 !in base) return base
    val codes = NativePtp.handles(read(0x9439, longArrayOf(9)))
    return buildSet {
        addAll(base)
        for (code in codes) if (code in 0..0xffffL) add(code.toInt())
    }
}
