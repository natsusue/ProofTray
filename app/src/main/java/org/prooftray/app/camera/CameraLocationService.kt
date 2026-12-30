package org.prooftray.app.camera

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.R
import org.prooftray.app.data.AppSettingsRepository
import org.prooftray.app.locationNotificationIntent

enum class LocationSyncPhase { OFF, WAITING, LOCATING, SYNCED, PAUSED, FAILED }

data class LocationSyncState(
    val running: Boolean = false,
    val message: String = "位置同步未开启",
    val accuracyMetres: Float? = null,
    val lastSentMillis: Long = 0,
    val phase: LocationSyncPhase = LocationSyncPhase.OFF,
    val lastRoute: String? = null,
    val lastError: String? = null,
    val eventSeq: Long = 0,
    val updatedAtMillis: Long = 0,
    val waitingForCamera: Boolean = false
)

internal fun shouldAlertLocationEvent(
    lastOutcome: LocationSyncPhase, nextPhase: LocationSyncPhase, manual: Boolean,
    lastOutcomeError: String? = null, nextError: String? = null
): Boolean = when (nextPhase) {
    LocationSyncPhase.SYNCED -> manual || lastOutcome != LocationSyncPhase.SYNCED
    LocationSyncPhase.FAILED -> manual || lastOutcome != LocationSyncPhase.FAILED || lastOutcomeError != nextError
    LocationSyncPhase.PAUSED -> manual || lastOutcome != LocationSyncPhase.PAUSED
    else -> false
}

/** Starts only from a visible user action. Position acquisition is intermittent and stops while no usable camera channel exists. */
class CameraLocationService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val settings by lazy { AppSettingsRepository.get(this) }
    private val controller by lazy { CameraController.get(this) }
    private val locations by lazy { getSystemService(LocationManager::class.java) }
    private var startupFailure: String? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val owner = Any()
    private var sampleRequested = true
    private val syncJob = scope.launch(start = CoroutineStart.LAZY) { syncLoop() }
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm")

    override fun onCreate() {
        super.onCreate()
        settings.refresh()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            failStartup("需要精确位置授权后才能启动")
            return
        }
        try {
            createNotificationChannels()
            startForeground(32, notification(LocationSyncPhase.WAITING, "位置同步已启用"), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } catch (error: Exception) {
            failStartup("系统拒绝启动位置服务：${error.message}")
            return
        }
        clearResultNotification()
        mutableState.value = mutableState.value.copy(running = true, phase = LocationSyncPhase.WAITING,
            message = "位置同步已启用", lastError = null, waitingForCamera = false)
        scope.launch { controller.bleState.map { it.authenticated to it.locationRequested }.distinctUntilChanged().collect { wake.trySend(Unit) } }
        scope.launch {
            controller.state.map { Triple(it.connected, it.sonyControlConnected, it.manuallyDisconnected) }
                .distinctUntilChanged().collect { wake.trySend(Unit) }
        }
        scope.launch { controller.locationChanges.collect { wake.trySend(Unit) } }
        scope.launch {
            settings.state.map { listOf(it.locationSync, it.sonySelected, it.selectedAddress, it.powerProfile, it.nikonStationLocation) }
                .distinctUntilChanged().collect { wake.trySend(Unit) }
        }
    }

    private fun failStartup(reason: String) {
        startupFailure = reason
        mutableState.value = LocationSyncState(running = false, message = reason, phase = LocationSyncPhase.FAILED,
            lastError = reason, eventSeq = eventCounter.incrementAndGet(), updatedAtMillis = System.currentTimeMillis())
        postResultNotification(LocationSyncPhase.FAILED, "位置同步启动失败", reason, null)
        stopSelf()
    }

    private suspend fun syncLoop() {
        var failures = 0
        var lastOutcome = LocationSyncPhase.OFF
        var lastOutcomeError: String? = null

        fun report(
            phase: LocationSyncPhase, message: String, manual: Boolean = false, error: String? = null,
            route: String? = null, accuracy: Float? = null, waitingCamera: Boolean = false
        ): Boolean {
            if (phase == LocationSyncPhase.WAITING) clearResultNotification()
            val alert = shouldAlertLocationEvent(lastOutcome, phase, manual, lastOutcomeError, error)
            // A transient acquisition must not reset deduplication for repeated failures.
            if (phase != LocationSyncPhase.LOCATING) {
                lastOutcome = phase
                lastOutcomeError = error
            }
            val now = System.currentTimeMillis()
            val previous = mutableState.value
            val nextEventSeq = if (alert) eventCounter.incrementAndGet() else previous.eventSeq
            val nextEventAt = if (alert) now else previous.updatedAtMillis
            val synced = phase == LocationSyncPhase.SYNCED
            mutableState.value = previous.copy(
                running = true, message = message, accuracyMetres = accuracy ?: previous.accuracyMetres,
                lastSentMillis = if (synced) now else previous.lastSentMillis, phase = phase, lastRoute = route ?: previous.lastRoute,
                lastError = error, eventSeq = nextEventSeq, updatedAtMillis = nextEventAt, waitingForCamera = waitingCamera
            )
            runCatching {
                val body = if (synced) {
                    val time = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).format(timeFormat)
                    "$message · $time"
                } else message
                getSystemService(NotificationManager::class.java).notify(32, notification(phase, body))
            }
            return alert
        }

        fun fail(reason: String, manual: Boolean) {
            failures = (failures + 1).coerceAtMost(3)
            if (report(LocationSyncPhase.FAILED, "位置同步失败：$reason", manual, error = reason)) {
                postResultNotification(LocationSyncPhase.FAILED, "位置同步失败", reason, null)
            }
        }

        while (settings.state.value.locationSync) {
            wake.tryReceive()
            val manual = sampleRequested
            if (manual) failures = 0
            sampleRequested = false
            var period: Long? = null
            var sampling: CameraLocationChannel? = null
            try {
                val channel = withContext(Dispatchers.IO) { controller.location.prepare(owner, manual) }
                if (channel == null) {
                    sampleRequested = sampleRequested || manual
                    report(LocationSyncPhase.WAITING, "等待支持位置同步的相机连接", waitingCamera = true)
                    wake.receive()
                    continue
                }
                period = channel.periodSeconds
                if (!channel.requested(manual)) {
                    withContext(Dispatchers.IO) { controller.location.clear(owner) }
                    if (channel.paused) {
                        if (report(LocationSyncPhase.PAUSED, channel.idleMessage, manual, error = channel.idleMessage)) {
                            postResultNotification(LocationSyncPhase.PAUSED, "位置同步已暂停", channel.idleMessage, null)
                        }
                    } else {
                        report(LocationSyncPhase.WAITING, channel.idleMessage)
                    }
                    wake.receive()
                    continue
                }
                // Connection setup may wake the loop; sample against the now-bound session.
                wake.tryReceive()
                if (sampleRequested) continue
                if (!channel.isCurrent() || !channel.requested(manual)) continue
                sampling = channel
                channel.sampling(true)
                if (manual || lastOutcome != LocationSyncPhase.SYNCED) {
                    report(LocationSyncPhase.LOCATING, "正在获取当前位置...")
                }
                val sample = freshLocation(channel.maxAgeNanos)
                if (sample !is LocationSample.Ready) {
                    withContext(Dispatchers.IO) { controller.location.clear(owner) }
                    if (sample == LocationSample.Interrupted) continue
                    if (!channel.isCurrent() || !channel.requested(manual) || sampleRequested) continue
                    fail("未取得新鲜且准确的位置（超时或精度超过 100 米）；已停止发送旧坐标", manual)
                } else {
                    if (!channel.isCurrent() || !channel.requested(manual)) continue
                    val fix = sample.location
                    val route = withContext(Dispatchers.IO) {
                        val altitude = fix.altitude.takeIf { fix.hasAltitude() && it.isFinite() && kotlin.math.abs(it) <= 32767 } ?: Double.NaN
                        controller.location.sync(channel,
                            CameraLocationFix(fix.latitude, fix.longitude, altitude, fix.time, fix.elapsedRealtimeNanos))
                    }
                    val acc = fix.accuracy.toInt()
                    val message = "已通过 $route 同步位置，精度约 $acc 米"
                    failures = 0
                    if (report(LocationSyncPhase.SYNCED, message, manual, route = route, accuracy = fix.accuracy)) {
                        postResultNotification(LocationSyncPhase.SYNCED, "位置同步成功", "已通过 $route 写入位置，精度约 $acc 米", 15_000L)
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                runCatching { withContext(Dispatchers.IO) { controller.location.clear(owner) } }
                currentCoroutineContext().ensureActive()
                fail(error.message?.takeIf { it.isNotBlank() } ?: "位置同步异常", manual)
            } finally { sampling?.sampling(false) }
            if (sampleRequested) continue
            val seconds = period ?: settings.state.value.powerProfile.locationSeconds.toLong()
            val interval = (seconds * (1 shl failures)).coerceAtMost(900)
            withTimeoutOrNull(interval * 1000L) { wake.receive() }
        }
        stopSelf()
    }

    private sealed interface LocationSample {
        data class Ready(val location: Location) : LocationSample
        data object Interrupted : LocationSample
        data object TimedOut : LocationSample
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private suspend fun freshLocation(maxAgeNanos: Long): LocationSample {
        check(locations.isLocationEnabled) { "手机定位开关未开启" }
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).filter { locations.isProviderEnabled(it) }
        val cached = providers.mapNotNull { locations.getLastKnownLocation(it) }.filter { usable(it, maxAgeNanos) }.minByOrNull { it.accuracy }
        if (cached != null) return LocationSample.Ready(cached)
        val result = CompletableDeferred<Location>()
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) { if (usable(location, maxAgeNanos)) result.complete(Location(location)) }
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
            @Suppress("OVERRIDE_DEPRECATION") // Android 10 requires this listener method.
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }
        try {
            providers.forEach { locations.requestLocationUpdates(it, 10000L, 10f, listener, Looper.getMainLooper()) }
            return withTimeoutOrNull(30_000L) {
                select<LocationSample> {
                    result.onAwait { LocationSample.Ready(it) }
                    wake.onReceive { LocationSample.Interrupted }
                }
            } ?: LocationSample.TimedOut
        } finally { locations.removeUpdates(listener) }
    }

    private fun usable(location: Location, maxAgeNanos: Long): Boolean {
        val age = SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos
        return location.elapsedRealtimeNanos > 0 && age in 0 until maxAgeNanos && location.hasAccuracy() &&
            location.accuracy.isFinite() && location.accuracy in 0f..100f &&
            location.latitude.isFinite() && location.latitude in -90.0..90.0 && location.longitude.isFinite() &&
            location.longitude in -180.0..180.0 && location.time > 0
    }

    private fun createNotificationChannels() {
        val statusChannel = NotificationChannel("location-status", "位置同步结果", NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null)
            enableVibration(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(
            NotificationChannel("location", "相机位置同步", NotificationManager.IMPORTANCE_LOW), statusChannel
        ))
    }

    private fun notification(phase: LocationSyncPhase, message: String): Notification {
        val suffix = when (phase) {
            LocationSyncPhase.SYNCED -> " · 已同步"
            LocationSyncPhase.FAILED -> " · 同步失败"
            LocationSyncPhase.PAUSED -> " · 已暂停"
            LocationSyncPhase.LOCATING -> " · 定位中"
            LocationSyncPhase.WAITING -> " · 等待相机"
            LocationSyncPhase.OFF -> ""
        }
        return Notification.Builder(this, "location").setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("${getString(R.string.app_name)} 位置同步$suffix")
            .setContentText(message).setStyle(Notification.BigTextStyle().bigText(message))
            .setContentIntent(locationNotificationIntent(this)).setOnlyAlertOnce(true).setOngoing(true).build()
    }

    private fun postResultNotification(phase: LocationSyncPhase, title: String, body: String, autoTimeoutMillis: Long?) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return@runCatching
            }
            val manager = getSystemService(NotificationManager::class.java)
            if (!manager.areNotificationsEnabled()) return@runCatching
            if (startupFailure != null) createNotificationChannels()
            val builder = Notification.Builder(this, "location-status").setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title).setContentText(body).setStyle(Notification.BigTextStyle().bigText(body))
                .setContentIntent(locationNotificationIntent(this)).setAutoCancel(true)
            if (phase == LocationSyncPhase.SYNCED && autoTimeoutMillis != null) builder.setTimeoutAfter(autoTimeoutMillis)
            manager.notify(35, builder.build())
        }
    }

    private fun clearResultNotification() {
        runCatching { getSystemService(NotificationManager::class.java).cancel(35) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (startupFailure != null) return START_NOT_STICKY
        if (settings.state.value.locationSync) controller.resumeLocationSync()
        sampleRequested = true
        wake.trySend(Unit)
        // Start once, after the initial command has supplied its manual request.
        syncJob.start()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { runCatching { controller.location.clear(owner) } }
        if (startupFailure == null) {
            clearResultNotification()
            mutableState.value = mutableState.value.copy(running = false, phase = LocationSyncPhase.OFF,
                message = "位置同步已停止", lastError = null, waitingForCamera = false)
        }
        super.onDestroy()
    }

    companion object {
        private val eventCounter = AtomicLong(0)
        private val mutableState = MutableStateFlow(LocationSyncState())
        val state = mutableState.asStateFlow()
        fun startFromForeground(context: Context) { context.startForegroundService(Intent(context, CameraLocationService::class.java)) }
        fun stop(context: Context) { context.stopService(Intent(context, CameraLocationService::class.java)) }
    }
}
