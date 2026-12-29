package org.prooftray.app.camera

/** Coalesce repeated reports from the event socket and GetEvent without losing an object added during enumeration. */
internal class CameraCatalogInbox {
    data class Delta(val added: Set<Long>, val removed: Set<Long>, val enumerate: Boolean)
    private val added = linkedSetOf<Long>()
    private val removed = linkedSetOf<Long>()
    private var enumerate = false

    @Synchronized fun record(code: Int, handle: Long?) {
        when {
            code == 0x400d && added.isNotEmpty() -> return
            handle == null || handle !in 1..0xffff_fffeL || added.size + removed.size >= 4096 -> enumerate = true
            // Apply removals before additions. A handle can be reused within this very burst.
            code == 0x4002 -> added.add(handle)
            code == 0x4003 -> { added.remove(handle); removed.add(handle) }
            else -> enumerate = true
        }
    }

    @Synchronized fun reset(reload: Boolean) {
        added.clear()
        removed.clear()
        enumerate = reload
    }

    @Synchronized fun drain(): Delta = Delta(added.toSet(), removed.toSet(), enumerate).also { reset(false) }
}

internal class CatalogRetry {
    private var attempts = 0
    private val intervals = longArrayOf(1000, 3000, 8000)
    fun next(): Long? = intervals.getOrNull(attempts)?.also { attempts++ }
    fun reset() { attempts = 0 }
}

internal fun retryableCatalogError(error: Exception): Boolean =
    error is SonyCatalogNotReady || error is PtpResponseException && error.response in setOf(0x2013, 0x2019)
