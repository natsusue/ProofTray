package org.prooftray.app.camera.nikon

import java.io.IOException
import org.prooftray.app.camera.CameraScanFailed
import org.prooftray.app.camera.PtpResponseException

internal class BluetoothLinkFailure(message: String, cause: Throwable) : IOException(message, cause)

/** Kept across BLE collector restarts; reconnecting the control link is not a successful photo transfer. */
internal class BluetoothRetryBudget {
    companion object { const val LIMIT = 10 }

    data class State(val failures: Int = 0, val retryAt: Long = 0, val blockedReason: String? = null) {
        val exhausted: Boolean get() = failures > LIMIT || blockedReason != null
        fun delayMillis(now: Long): Long = (retryAt - now).coerceAtLeast(0)
    }
    private var current = State()

    @Synchronized fun state(): State = current
    @Synchronized fun reset() { current = State() }
    @Synchronized fun block(reason: String) { current = current.copy(blockedReason = reason) }
    @Synchronized fun failed(now: Long, error: Throwable): State {
        val busy = error is PtpResponseException && error.receivedBytes == 0L && error.response in setOf(0x2013, 0x2019, 0xa20c)
        val retryable = busy || error is BluetoothLinkFailure || retryableBleFailure(error) || (error is CameraScanFailed && error.code != 4)
        current = if (retryable) State(current.failures + 1, now + 1000)
            else current.copy(blockedReason = error.message ?: "蓝牙传输未完成，请检查机身后手动重试")
        return current
    }
}
