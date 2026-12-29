package org.prooftray.app.camera

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException

private const val CONTROL_LIMIT = 1024 * 1024L

internal fun ByteArray.ptpCode(): Int = (this[0].toInt() and 255) or ((this[1].toInt() and 255) shl 8)

internal fun ByteArray.ptpUInt(offset: Int): Long {
    if (offset < 0 || size - offset < 4) throw EOFException("PTP 字段不完整")
    return ByteBuffer.wrap(this, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffff_ffffL
}

private fun uintBytes(value: Long): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value.toInt()).array()

private fun DataInputStream.readPacketBytes(size: Int): ByteArray = ByteArray(size).also { readFully(it) }

internal fun ptpPacket(type: Int, payload: ByteArray = byteArrayOf()): ByteArray =
    ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN).putInt(8 + payload.size).putInt(type).put(payload).array()

internal fun ptpEventRequest(connection: Long) = ptpPacket(3, uintBytes(connection))

internal fun PtpPipe.readControlPacket(): Pair<Int, ByteArray> {
    val header = input.readPacketBytes(8)
    val size = header.ptpUInt(0)
    if (size !in 8..CONTROL_LIMIT) throw IOException("握手或事件包长度无效")
    return header.ptpUInt(4).toInt() to input.readPacketBytes(size.toInt() - 8)
}

internal class PtpReply(private val body: ByteArray) {
    val code = body.ptpCode()
    fun parameters() = LongArray((body.size - 6) / 4) { body.ptpUInt(6 + 4 * it) }
}

/** One command and its optional data phase. Session policy decides which response codes count as success. */
internal class PtpExchange(
    pipe: PtpPipe, private val id: Long, private val buffer: ByteArray, private val preview: ((String) -> Unit)? = null
) {
    private val input = pipe.input
    private val output = pipe.output
    private var declared = -1L
    private var ended = false
    private var lastType = -1
    var received = 0L
        private set
    var deliveryFailure: Exception? = null
        private set

    fun describe() = "tid=$id stage=$lastType bytes=$received/$declared end=$ended"

    fun send(command: ByteArray, outgoing: ByteArray?) {
        output.write(command)
        if (outgoing != null) {
            val start = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(id.toInt()).putLong(outgoing.size.toLong()).array()
            output.write(ptpPacket(9, start))
            output.write(ptpPacket(12, uintBytes(id) + outgoing))
        }
        output.flush()
    }

    fun read(sink: OutputStream?, maximum: Long, progress: (Long) -> Unit, packetReceived: () -> Unit): PtpReply {
        val header = ByteArray(8)
        while (true) {
            input.readFully(header)
            val length = header.ptpUInt(0)
            lastType = header.ptpUInt(4).toInt()
            if (length < 8 || (lastType != 10 && lastType != 12 && length > CONTROL_LIMIT)) {
                throw IOException("PTP/IP 控制包长度越界：$length")
            }
            val size = length - 8
            when (lastType) {
                9 -> {
                    check((size == 8L || size == 12L) && declared < 0 && sink != null) { "重复或无效的数据开始包" }
                    startData(size.toInt(), maximum)
                }
                10, 12 -> {
                    check(size >= 4 && declared >= 0 && !ended && sink != null) { "PTP 数据包顺序错误" }
                    readData(size - 4, sink, progress)
                    packetReceived()
                    if (lastType == 12) {
                        ended = true
                        preview?.invoke("end received=$received declared=$declared")
                    }
                }
                7 -> {
                    check(size in 6..26 && (size - 6) % 4 == 0L) { "PTP 响应包无效" }
                    val response = input.readPacketBytes(size.toInt())
                    check(response.ptpUInt(2) == id) { "PTP 响应事务号不匹配" }
                    return PtpReply(response)
                }
                13 -> {
                    check(size == 0L)
                    output.write(ptpPacket(14))
                    output.flush()
                }
                else -> throw IOException("未预期的 PTP/IP 包类型：$lastType")
            }
        }
    }

    // An error response may legitimately terminate a partial transfer. Only check completeness on success.
    fun requireComplete(receive: Boolean) {
        check((!receive && declared < 0) || (ended && received == declared)) { "数据尚未完整接收，相机提前返回成功" }
    }

    private fun startData(size: Int, maximum: Long) {
        val start = input.readPacketBytes(size)
        check(start.ptpUInt(0) == id) { "PTP 事务号不匹配" }
        declared = if (size == 12) ByteBuffer.wrap(start, 4, 8).order(ByteOrder.LITTLE_ENDIAN).long else start.ptpUInt(4)
        check(declared in 0..maximum) { "相机报告的传输大小超出限制：$declared" }
        preview?.invoke("start declared=$declared")
    }

    private fun readData(size: Long, sink: OutputStream, progress: (Long) -> Unit) {
        check(input.readPacketBytes(4).ptpUInt(0) == id) { "PTP 数据事务号不匹配" }
        check(size <= declared - received) { "相机发送的数据超过声明长度" }
        var remaining = size
        while (remaining > 0) {
            val count = minOf(remaining, buffer.size.toLong()).toInt()
            input.readFully(buffer, 0, count)
            received += count
            remaining -= count
            // Finish consuming this bounded transaction so a local write error cannot desynchronize the next command.
            if (deliveryFailure != null) continue
            try {
                sink.write(buffer, 0, count)
                progress(received)
            } catch (cancelled: CancellationException) {
                deliveryFailure = cancelled
            } catch (error: IOException) {
                val reason = if (error.message.orEmpty().contains("ENOSPC")) "手机空间不足，请腾出空间后重试"
                    else "写入手机相册失败，请检查存储状态后重试"
                deliveryFailure = CameraOutputException(reason, error)
            }
        }
    }
}
