package org.prooftray.app.camera

import android.os.SystemClock
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.prooftray.app.data.AppSettingsRepository
import org.prooftray.app.domain.AppSettings

/** Serialize samples and cleanup. Each controller selects and validates its own location transport. */
internal class CameraLocationRouter(
    private val settings: AppSettingsRepository, private val camera: StateFlow<CameraState>,
    private val open: suspend (Any, AppSettings, () -> Boolean) -> CameraLocationChannel?
) {
    private val writes = Mutex()
    private var target: CameraLocationChannel? = null

    suspend fun prepare(owner: Any, resume: Boolean): CameraLocationChannel? = writes.withLock {
        val previous = target
        if (previous != null && previous.owner === owner && previous.isCurrent()) {
            previous.prepare(resume)
            return@withLock previous
        }
        target = null
        previous?.clear()
        val selected = settings.state.value
        fun selectionCurrent(): Boolean {
            val latest = settings.state.value
            val connection = camera.value
            if (!connection.matchesSelection(latest.selectedCamera)) return false
            if (!latest.locationSync || connection.manuallyDisconnected) return false
            return latest.selectedCameraId == selected.selectedCameraId && latest.selectedAddress == selected.selectedAddress
        }
        if (!selectionCurrent()) return@withLock null
        val channel = open(owner, selected, ::selectionCurrent) ?: return@withLock null
        target = channel
        check(channel.isCurrent()) { "位置同步目标已变化" }
        channel.prepare(resume)
        channel
    }

    suspend fun sync(channel: CameraLocationChannel, fix: CameraLocationFix): String = writes.withLock {
        check(target === channel && channel.isCurrent()) { "位置同步目标已变化" }
        check(fix.fresh(SystemClock.elapsedRealtimeNanos(), channel.maxAgeNanos)) { "定位已过期，等待新的位置" }
        channel.send(fix)
    }

    suspend fun finishSelection() = writes.withLock {
        val current = target
        target = null
        current?.clear()
        Unit
    }

    suspend fun clear(owner: Any) = writes.withLock {
        val current = target?.takeIf { it.owner === owner } ?: return@withLock
        target = null
        current.clear()
    }
}
