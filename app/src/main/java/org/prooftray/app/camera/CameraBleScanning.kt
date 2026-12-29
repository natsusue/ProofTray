package org.prooftray.app.camera

import android.os.SystemClock
import android.util.Log
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal class CameraScanFailed(val code: Int) : IOException(bluetoothScanFailure(code))

/** Android accounts for scan starts across both camera brands, including interactive discovery. */
internal class BleScanWindow {
    private val starts = ArrayDeque<Long>()

    @Synchronized fun reserve(now: Long): Long {
        while (starts.isNotEmpty() && now - starts.first() >= 30_000) starts.removeFirst()
        if (starts.size >= 5) return (starts.first() + 30_000 - now).coerceAtLeast(1L)
        starts.addLast(now)
        return 0L
    }
}

internal object CameraBleScanning {
    private val window = BleScanWindow()

    suspend fun awaitSlot() {
        while (true) {
            currentCoroutineContext().ensureActive()
            val wait = window.reserve(SystemClock.elapsedRealtime())
            if (wait == 0L) return
            delay(wait)
        }
    }

    /** Always let the previous callback unregister before waiting for a new scan slot. */
    suspend fun <T> standby(report: (String?) -> Unit, maxFailures: Int = Int.MAX_VALUE, scan: suspend () -> T): T {
        var failures = 0
        while (true) {
            awaitSlot()
            try {
                report(null)
                return scan()
            } catch (error: CameraScanFailed) {
                if (error.code == 4 || failures >= maxFailures) throw error
                val wait = if (error.code == 6 || failures >= 4) 30_000L else 1000L shl failures
                failures = (failures + 1).coerceAtMost(4)
                Log.i("ProofTray.Bluetooth", "standby scan failed code=${error.code} retryMs=$wait")
                report("${error.message}，${wait / 1000} 秒后恢复监听")
                delay(wait)
            }
        }
    }
}
