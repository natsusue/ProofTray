package org.prooftray.app.camera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.prooftray.app.taskNotificationIntent
import org.prooftray.app.R
import org.prooftray.app.data.AppSettingsRepository
import org.prooftray.app.domain.AutoDownloadKind

class CameraService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wakeLock: PowerManager.WakeLock? = null
    private var idleStop = false
    override fun onCreate() {
        super.onCreate()
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel("camera", "相机连接与传输", NotificationManager.IMPORTANCE_LOW))
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ProofTray:camera-transfer")
            .apply { setReferenceCounted(false) }
        startForeground(31, notification("相机连接准备中"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        running = true
        val controller = CameraController.get(this)
        val settings = AppSettingsRepository.get(this).state
        scope.launch {
            controller.state.map { camera ->
                (camera.connected && camera.busy && !camera.connecting) ||
                    (!camera.transmissionPaused && !camera.paused && camera.tasks.any { it.status == DownloadStatus.RUNNING })
            }.distinctUntilChanged().collectLatest { needsWake ->
                if (!needsWake) return@collectLatest
                val lock = wakeLock ?: return@collectLatest
                try {
                    while (isActive) {
                        lock.acquire(10 * 60 * 1000L)
                        delay(8 * 60 * 1000L)
                    }
                } finally { if (lock.isHeld) lock.release() }
            }
        }
        scope.launch {
            var lastText = ""
            combine(controller.state, controller.bleState, controller.autoState, settings, controller.nikonStandbyAllowed) {
                camera, ble, auto, _, _ -> Triple(camera, ble, auto)
            }
                .collectLatest { (state, ble, auto) ->
                    val options = settings.value
                    val monitor = options.automaticEnabled && options.autoKind == AutoDownloadKind.CAMERA_JPEG &&
                        options.controlAddress.isNotEmpty() && options.transferAddress.isNotEmpty() && controller.nikonStandbyAllowed.value
                    val idle = !state.connected && !state.connecting && !auto.checking && !auto.transferring &&
                        !ble.scanning && !ble.pairingInProgress && (state.manuallyDisconnected || (!monitor && !ble.authenticated))
                    if (idle) {
                        delay(1500)
                        idleStop = true
                        running = false
                        stopSelf()
                        return@collectLatest
                    }
                    val running = state.tasks.firstOrNull { it.status == DownloadStatus.RUNNING }
                    val text = running?.let {
                        val percent = if (it.expectedBytes > 0) {
                            "${(it.received.toDouble() / it.expectedBytes * 100).toInt().coerceIn(0, 99)}%"
                        } else "接收中"
                        "${it.photo.asset.name} · $percent · ${it.message}"
                    } ?: when {
                        state.recovering -> state.stage
                        auto.watching || auto.checking -> auto.message
                        state.connected || state.busy -> state.stage
                        ble.authenticated || ble.scanning -> ble.message
                        else -> state.stage
                    }
                    if (text != lastText) { notifications.notify(31, notification(text)); lastText = text }
                }
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        idleStop = false
        running = true
        if (intent == null && !CameraController.get(this).restoreNikonStandby()) {
            idleStop = true
            running = false
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val controller = CameraController.get(this)
        if (!controller.isSonyConnection()) {
            controller.transferServiceStopped()
            idleStop = true
            running = false
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        scope.cancel()
        running = false
        if (wakeLock?.isHeld == true) wakeLock?.release()
        if (!idleStop) CameraController.get(this).transferServiceStopped()
        super.onDestroy()
    }
    private fun notification(text: String): Notification {
        val open = taskNotificationIntent(this)
        return Notification.Builder(this, "camera").setSmallIcon(R.drawable.ic_notification).setContentTitle(getString(R.string.app_name))
            .setContentText(text).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).build()
    }
    companion object {
        @Volatile private var running = false
        fun start(context: Context) {
            if (!running) context.startForegroundService(Intent(context, CameraService::class.java))
        }
    }
}
