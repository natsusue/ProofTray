package org.prooftray.app.camera

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred

/** Only an in-memory owner of the current RFCOMM session may act on an idle alarm. */
class NikonIdleAlarm : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val active = current.get() ?: return
        if (active.id == intent.data?.lastPathSegment) active.elapsed.complete(Unit)
    }

    internal class Ticket(context: Context) : AutoCloseable {
        val id = UUID.randomUUID().toString()
        val elapsed = CompletableDeferred<Unit>()
        private val manager = context.getSystemService(AlarmManager::class.java)
        private val alarm = PendingIntent.getBroadcast(context, 0, Intent(context, NikonIdleAlarm::class.java)
            .setData(Uri.parse("openbridge://camera/idle/$id")), PendingIntent.FLAG_IMMUTABLE)

        @SuppressLint("ScheduleExactAlarm")
        fun arm() {
            check(current.compareAndSet(null, this))
            val deadline = SystemClock.elapsedRealtime() + IDLE_MILLIS
            try {
                if (Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()) {
                    manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, alarm)
                } else manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, alarm)
            } catch (error: RuntimeException) {
                // An in-process timeout is active too, including if special access was revoked while scheduling.
                Log.i("ProofTray.Bluetooth", "Idle alarm unavailable: ${error.javaClass.simpleName}")
            }
        }

        override fun close() {
            current.compareAndSet(this, null)
            runCatching { manager.cancel(alarm) }
            alarm.cancel()
            elapsed.cancel()
        }
    }

    internal companion object {
        const val IDLE_MILLIS = 120_000L
        private val current = AtomicReference<Ticket?>()
    }
}
