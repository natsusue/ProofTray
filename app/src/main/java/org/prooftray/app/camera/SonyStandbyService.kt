package org.prooftray.app.camera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.prooftray.app.R
import org.prooftray.app.data.AppSettingsRepository
import org.prooftray.app.taskNotificationIntent

/** Owns only the background BLE subscription. Wi-Fi can be stopped or restarted without closing this service. */
class SonyStandbyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val controller by lazy { CameraController.get(this) }
    private val settings by lazy { AppSettingsRepository.get(this).state }

    override fun onCreate() {
        super.onCreate()
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel("sony-standby", "索尼机身选片", NotificationManager.IMPORTANCE_LOW))
        startForeground(ID, notification("正在准备索尼蓝牙监听"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        running = true
        scope.launch {
            combine(settings, controller.state, controller.bleState, controller.sonyStandbyAllowed) { options, camera, ble, allowed ->
                when {
                    !options.sonyTransferNotifications || options.sonyAddress.isBlank() || camera.manuallyDisconnected || !allowed -> null
                    !ble.adapterEnabled -> "手机蓝牙已关闭，开启后恢复监听"
                    camera.standbyIssue != null -> camera.standbyIssue
                    camera.sonyTransferReady && !camera.connected && !camera.connecting -> "机身已选好照片，打开应用连接 Wi-Fi 接收"
                    camera.sonyBatch != null -> "正在接收机身选片"
                    camera.sonyPtpReady -> "机身已选好照片，返回应用后接收"
                    camera.sonyNotificationsActive -> "已连接，等待机身选片"
                    camera.connecting || ble.scanning -> "正在切换相机连接"
                    camera.sonyControlConnected -> "机身未开放选片通知，可手动连接 Wi-Fi"
                    else -> "正在通过蓝牙等待索尼相机"
                }
            }.distinctUntilChanged().collectLatest { status ->
                if (status != null) {
                    notifications.notify(ID, notification(status))
                } else {
                    delay(1000)
                    running = false
                    stopSelf()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val options = settings.value
        if (!options.sonyTransferNotifications || options.sonyAddress.isBlank() || !SonyBleStandby.canScan(this) ||
            controller.state.value.manuallyDisconnected || !controller.sonyStandbyAllowed.value) {
            running = false
            stopSelf(startId)
            return START_NOT_STICKY
        }
        running = true
        controller.setSonyStandbyRunning(true)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        running = false
        controller.setSonyStandbyRunning(false)
        super.onDestroy()
    }

    private fun notification(text: String): Notification = Notification.Builder(this, "sony-standby")
        .setSmallIcon(R.drawable.ic_notification).setContentTitle("索尼机身选片").setContentText(text)
        .setContentIntent(taskNotificationIntent(this)).setOngoing(true).setOnlyAlertOnce(true).build()

    companion object {
        private const val ID = 35
        @Volatile private var running = false

        fun start(context: Context) {
            if (!running) context.startForegroundService(Intent(context, SonyStandbyService::class.java))
        }
    }
}
