package org.prooftray.app.camera.nikon

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okio.AsyncTimeout
import org.prooftray.app.camera.PtpTimeout

/** Shared by the Wi-Fi and classic Bluetooth command executors. */
internal class NikonCommandScheduler(private val commands: Any, private val failed: (Throwable) -> Unit) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val active: Boolean get() = scope.isActive

    fun observe(readEvents: () -> Unit) = schedule(1000, 5000, readEvents)

    fun schedule(first: Long, interval: Long, request: () -> Unit): Job = scope.launch {
        delay(first)
        while (isActive) {
            val started = System.nanoTime()
            try {
                synchronized(commands) {
                    if (!isActive) return@launch
                    request()
                }
            } catch (error: IOException) {
                if (isActive) failed(error)
                return@launch
            }
            delay((interval - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).coerceAtLeast(0))
        }
    }

    override fun close() = scope.cancel()
}

/** SnapBridge serializes probes and GetEvent with the command executor. The event reader must remain independent. */
internal class NikonSessionEvents(
    private val commands: Any, private val send: () -> Unit, private val failed: (Throwable) -> Unit, private val closeEvents: (Throwable) -> Unit
) : Closeable {
    private val scheduler = NikonCommandScheduler(commands, failed)
    @Volatile private var reply: CountDownLatch? = null
    @Volatile private var eventEnded = false
    private var probes: Job? = null

    fun start() {
        probe()
        synchronized(this) {
            if (!eventEnded) probes = scheduler.schedule(9000, 9000) { probe() }
        }
    }

    fun observe(readEvents: () -> Unit) = scheduler.observe(readEvents)

    @Synchronized fun rearmEvents(): Boolean {
        if (!scheduler.active || !eventEnded) return false
        eventEnded = false
        probes = scheduler.schedule(9000, 9000) { probe() }
        return true
    }

    fun deadline(millis: Long, operation: String): AsyncTimeout = object : AsyncTimeout() {
        override fun timedOut() { failed(PtpTimeout("尼康 PTP $operation 超时")) }
    }.apply { timeout(millis, TimeUnit.MILLISECONDS); enter() }

    private fun probe() {
        val response = CountDownLatch(1)
        reply = response
        try {
            if (!scheduler.active || eventEnded) return
            send()
            if (!response.await(10, TimeUnit.SECONDS)) throw PtpTimeout("尼康 PTP 事件通道探测超时")
        } catch (error: IOException) {
            eventDisconnected(error)
        } finally { reply = null }
    }

    // A normal event can reach the registered receive callback ahead of the probe response.
    fun received() { reply?.countDown() }

    fun eventDisconnected(error: Throwable) {
        synchronized(this) {
            if (eventEnded || !scheduler.active) return
            eventEnded = true
            probes?.cancel()
            reply?.countDown()
        }
        // SnapBridge retires the event socket separately. GetEvent still runs on the data socket.
        closeEvents(error)
    }

    override fun close() {
        scheduler.close()
        reply?.countDown()
    }
}
