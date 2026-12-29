package org.prooftray.app.camera

import android.os.SystemClock
import org.prooftray.app.camera.task.TransferTask

/** These values are captured at existing protocol boundaries. Reading diagnostics never issues a camera command. */
internal class CameraSessionTrace {
    private var lastOperation = 0
    private var transaction = 0L
    private var response: Int? = null
    private var lastProgress = SystemClock.elapsedRealtime()
    private var received = 0L
    @Volatile var events = "未建立"

    @Synchronized fun request(operation: Int, id: Long) {
        lastOperation = operation
        transaction = id
        response = null
        received = 0L
        lastProgress = SystemClock.elapsedRealtime()
    }

    @Synchronized fun progress(total: Long, code: Int? = null) {
        received = total
        response = code
        lastProgress = SystemClock.elapsedRealtime()
    }

    @Synchronized fun describe(): String {
        val quiet = (SystemClock.elapsedRealtime() - lastProgress).coerceAtLeast(0)
        val result = response?.let { "0x${it.toString(16)}" } ?: "未返回"
        return "事件通道 $events · 0x${lastOperation.toString(16)} / $transaction → $result · $received 字节 · 距进展 ${quiet}ms"
    }
}

internal fun CameraState.connectionDetails(trace: CameraSessionTrace?, reason: String, records: List<TransferTask>): String = buildString {
    append("会话 $generation · $connectionMake · ${wifiMode ?: "网络准备"} · $connectionPhase · $reason")
    trace?.let { append("\n"); append(it.describe()) }
    val task = records.firstOrNull { it.status == DownloadStatus.RUNNING && it.owner.sourceId == sourceId }
    if (task != null) {
        val phase = when {
            task.output.review -> "待核对"
            task.output.prepared > 0 -> "发布与记账"
            task.output.uri != null -> "写入中"
            else -> "接收中"
        }
        append("\n$phase · 已同步 ${task.output.synced} / ${task.expectedBytes} 字节")
    }
}
