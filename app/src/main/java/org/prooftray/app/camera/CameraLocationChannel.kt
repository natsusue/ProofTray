package org.prooftray.app.camera

internal data class CameraLocationFix(
    val latitude: Double, val longitude: Double, val altitude: Double, val timeMillis: Long, val elapsedRealtimeNanos: Long
) {
    fun fresh(nowNanos: Long, maxAgeNanos: Long): Boolean =
        elapsedRealtimeNanos > 0 && nowNanos - elapsedRealtimeNanos in 0 until maxAgeNanos
}

/** A sample and its cleanup stay bound to the same camera session, including after a service restart. */
internal abstract class CameraLocationChannel(
    val owner: Any, val maxAgeNanos: Long, val idleMessage: String, val periodSeconds: Long? = null
) {
    open val paused: Boolean get() = false
    abstract fun isCurrent(): Boolean
    abstract fun requested(manual: Boolean): Boolean
    open fun sampling(active: Boolean) = Unit
    open suspend fun prepare(resume: Boolean) = Unit
    abstract suspend fun send(fix: CameraLocationFix): String
    abstract suspend fun clear()
}
