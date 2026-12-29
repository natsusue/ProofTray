package org.prooftray.app.camera.sony

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Older cameras expose selected images as a temporary MTP store, without a D30F/D310 selection resource. */
internal class SonyVirtualMedia(
    private val commands: Any, private val session: SonyImportSession, private val selection: SonySelectionSession,
    private val storageIds: () -> LongArray
) {
    private val present = MutableStateFlow(false)
    @Volatile private var releasing = false
    private var acquired = false
    private val verifyStore = AtomicBoolean()

    fun detect(): Boolean {
        if (!present.value && SONY_VIRTUAL_MEDIA in storageIds()) added()
        return present.value
    }

    fun added() {
        if (!present.compareAndSet(false, true)) return
        selection.notify(SonySelectionState.START)
    }

    fun removed() {
        if (present.compareAndSet(true, false) && !releasing && selection.current.state == SonySelectionState.START) {
            selection.notify(SonySelectionState.CANCEL)
        }
    }

    fun refresh() { verifyStore.set(true) }

    fun requirePhoneMode() {
        if (!acquired && present.value && verifyStore.getAndSet(false) && SONY_VIRTUAL_MEDIA !in storageIds()) removed()
        if (present.value || acquired) throw SonyCatalogNotReady()
        session.startMtp(camera = false)
    }

    suspend fun begin(signal: SonySelectionSignal, handles: () -> LongArray): LongArray {
        selection.ownVirtualList(signal, emptySet())
        if (!present.value) withTimeoutOrNull(5000L) {
            combine(present, selection.events) { ready, latest -> ready || latest != signal }.first { it }
        }
        return synchronized(commands) {
            if (signal != selection.current) return@synchronized longArrayOf()
            check(detect()) { "机身选片存储区尚未就绪，请从机身重新发送" }
            session.startMtp(camera = true)
            acquired = true
            check(present.value && signal == selection.current) { "机身选片存储区已移除" }
            handles().also { selection.ownVirtualList(signal, it.toSet()) }
        }
    }

    fun validate(handle: Long, stamp: Long) {
        check(acquired && present.value) { "机身选片存储区已移除" }
        selection.checkSelected(handle, stamp)
    }

    fun finish(cancelled: Boolean) = synchronized(commands) {
        if (!acquired) return@synchronized
        releasing = true
        try { session.endMtp(cancelled) }
        finally {
            acquired = false
            releasing = false
        }
    }
}
