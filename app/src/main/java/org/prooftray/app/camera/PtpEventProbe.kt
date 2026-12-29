package org.prooftray.app.camera

import java.io.Closeable
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import okio.AsyncTimeout

internal class PtpTimeout(message: String) : SocketTimeoutException(message)

/** Receiving a probe response never extends the transaction's own deadline. */
internal class SonyProbeSchedule {
    private var probeAt: Long? = null
    var commandDeadline: Long? = null
        private set
    val deadline: Long? get() {
        val probe = probeAt ?: return commandDeadline
        return minOf(probe, commandDeadline ?: probe)
    }
    var waiting = false
        private set

    fun start(now: Long) {
        commandDeadline = now + 30_000
        progress(now)
    }

    fun progress(now: Long) {
        waiting = false
        probeAt = now + 1000
    }

    fun sent(now: Long) {
        waiting = true
        probeAt = now + 10_000
    }

    fun answered() {
        if (!waiting) return
        waiting = false
        probeAt = null
    }

    fun stop() {
        waiting = false
        probeAt = null
        commandDeadline = null
    }
}

/** Only a command awaiting its next data packet or response can start a Sony probe. */
internal class SonyCommandProbe(private val send: () -> Unit, private val failed: (Throwable) -> Unit) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val schedule = SonyProbeSchedule()
    private var timer: Job? = null
    private var scheduledAt = 0L
    private var operation = 0
    private var closed = false

    private fun now() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())

    @Synchronized fun start(operation: Int) {
        if (closed) return
        this.operation = operation
        schedule.start(now())
        arm()
    }

    @Synchronized fun progress() {
        if (closed) return
        schedule.progress(now())
        arm()
    }

    @Synchronized fun answered() {
        if (closed || !schedule.waiting) return
        schedule.answered()
        arm()
    }

    // A later deadline can reuse the existing timer. The timer rechecks the schedule before acting.
    private fun arm() {
        val at = schedule.deadline
        if (at != null && timer != null && scheduledAt <= at) return
        timer?.cancel()
        timer = null
        if (at == null) return
        scheduledAt = at
        timer = scope.launch(start = CoroutineStart.LAZY) {
            delay((at - now()).coerceAtLeast(0))
            tick(coroutineContext.job)
        }
        timer?.start()
    }

    private fun tick(owner: Job) {
        val timeout = synchronized(this) {
            if (closed || timer !== owner) return
            timer = null
            val at = schedule.deadline ?: return
            val time = now()
            if (time < at) { arm(); return }
            val commandExpired = schedule.commandDeadline?.let { time >= it } == true
            if (commandExpired || schedule.waiting) {
                schedule.stop()
                val detail = "索尼 PTP 0x${operation.toString(16)}"
                PtpTimeout(if (commandExpired) "$detail 命令超时" else "$detail 事件通道探测超时")
            } else {
                schedule.sent(time)
                arm()
                null
            }
        }
        if (timeout != null) failed(timeout)
        else try { send() } catch (error: IOException) { failed(error) }
    }

    @Synchronized fun stop() {
        schedule.stop()
        timer?.cancel()
        timer = null
    }

    @Synchronized override fun close() {
        closed = true
        stop()
        scope.cancel()
    }
}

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
