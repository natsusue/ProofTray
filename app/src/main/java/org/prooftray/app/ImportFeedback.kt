package org.prooftray.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.LocalDate
import java.time.ZonedDateTime

internal data class ImportSummary(val count: Int, val photoId: String, val automatic: Boolean) {
    val message get() = if (automatic) "今日已自动导入 $count 张" else "导入完成 $count 张"
}

internal fun automaticImportTotal(day: Long, lastDay: Long, previous: Int, added: Int): Int =
    if (day == lastDay) previous + added else added

/** Lifecycle changes and delivery both run on the main thread, so a completion has exactly one destination. */
internal object ImportFeedback {
    private const val CHANNEL = "import-complete"
    private const val AUTO_NOTIFICATION_ID = 34
    private const val AUTO_INTERVAL_MS = 30_000L
    private val main = Handler(Looper.getMainLooper())
    private val counter = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val foreground = linkedSetOf<LibraryViewModel>()
    @Volatile var visibleClient: ((ImportSummary) -> Boolean)? = null
    private var nextUpdate = 0L
    private data class AutoUpdate(val day: Long, val summary: ImportSummary, val inApp: Boolean)
    private var pendingAutomatic: AutoUpdate? = null
    private var deferredInApp: AutoUpdate? = null

    fun enter(context: Context, model: LibraryViewModel) {
        foreground.add(model)
        cancelAutomaticNotification(context)
        deferredInApp?.takeIf { it.day == LocalDate.now().toEpochDay() }?.let { model.showImportCompletion(it.summary) }
        deferredInApp = null
    }
    fun leave(model: LibraryViewModel) { foreground.remove(model) }

    fun report(context: Context, count: Int, photoId: String, automatic: Boolean) {
        val app = context.applicationContext
        main.post {
            if (!automatic) {
                deliver(app, ImportSummary(count, photoId, false))
                return@post
            }
            val inApp = foreground.isNotEmpty()
            counter.launch {
                val preferences = app.getSharedPreferences("import-feedback", Context.MODE_PRIVATE)
                val day = LocalDate.now().toEpochDay()
                val total = automaticImportTotal(day, preferences.getLong("day", Long.MIN_VALUE), preferences.getInt("count", 0), count)
                preferences.edit().putLong("day", day).putInt("count", total).apply()
                main.post { queueAutomatic(app, AutoUpdate(day, ImportSummary(total, photoId, true), inApp)) }
            }
        }
    }

    private fun queueAutomatic(app: Context, latest: AutoUpdate) {
        val scheduled = pendingAutomatic != null
        deferredInApp = null
        pendingAutomatic = latest
        if (!scheduled) main.postAtTime({
            val update = pendingAutomatic
            pendingAutomatic = null
            if (update != null && update.day == LocalDate.now().toEpochDay()) {
                nextUpdate = SystemClock.uptimeMillis() + AUTO_INTERVAL_MS
                if (update.inApp && foreground.isEmpty()) deferredInApp = update else deliver(app, update.summary)
            }
        }, maxOf(SystemClock.uptimeMillis(), nextUpdate))
    }

    private fun cancelAutomaticNotification(context: Context) {
        try { context.getSystemService(NotificationManager::class.java).cancel(AUTO_NOTIFICATION_ID) }
        catch (error: RuntimeException) { Log.w("ProofTray.Import", "Unable to clear automatic import notification", error) }
    }

    fun fromCamera(context: Context, summary: ImportSummary) {
        main.post { deliver(context.applicationContext, summary) }
    }

    private fun deliver(context: Context, summary: ImportSummary) {
        if (visibleClient?.invoke(summary) == true) return
        foreground.lastOrNull()?.let {
            cancelAutomaticNotification(context)
            it.showImportCompletion(summary)
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
            val manager = context.getSystemService(NotificationManager::class.java)
            if (!manager.areNotificationsEnabled()) return
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "导入完成", NotificationManager.IMPORTANCE_LOW))
            val builder = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(summary.message).setContentText("在图库查看").setSilent(true).setOnlyAlertOnce(true)
                .setContentIntent(photoNotificationIntent(context, summary.photoId, summary.automatic)).setAutoCancel(true)
            if (summary.automatic) {
                val now = ZonedDateTime.now()
                val midnight = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
                builder.setTimeoutAfter(Duration.between(now, midnight).toMillis().coerceAtLeast(1))
            }
            manager.notify(if (summary.automatic) AUTO_NOTIFICATION_ID else 33, builder.build())
        } catch (error: RuntimeException) { Log.w("ProofTray.Import", "Unable to display import notification", error) }
    }
}
