package org.prooftray.app.camera

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.prooftray.app.data.AppSettingsRepository

/** Restore an opted-in, bonded Sony notification listener. Pairing and Wi-Fi always require the normal foreground route. */
class CameraStartupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (context.getSharedPreferences("camera-browser", Context.MODE_PRIVATE).getBoolean("disconnected", false)) return
        if (!SonyBleStandby.canScan(context)) return
        val options = AppSettingsRepository.get(context).state.value
        if (!options.sonyTransferNotifications || options.sonyAddress.isBlank()) return
        try { SonyStandbyService.start(context) }
        catch (error: RuntimeException) {
            Log.i("OpenBridge.Camera", "System deferred standby: ${error.javaClass.simpleName}")
        }
    }
}
