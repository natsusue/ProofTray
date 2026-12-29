package org.prooftray.app.camera.nikon

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.companion.CompanionDeviceManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.camera.CameraPrompt
import org.prooftray.app.camera.cameraBluetoothName

/** Only the foreground repair flow can supply this confirmation. Never touch app records or other system bonds. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
internal suspend fun resetNikonBond(
    context: Context, adapter: BluetoothAdapter, device: BluetoothDevice, confirm: suspend (CameraPrompt, String) -> Unit,
    stillSelected: () -> Boolean
) {
    val name = cameraBluetoothName(device.name).filterNot(Char::isISOControl).take(64).ifBlank { "尼康相机" }
    val label = "$name（${device.address.takeLast(5)}）"
    confirm(CameraPrompt.NIKON_RESET_BOND, label)
    val caller = currentCoroutineContext()
    fun checkTarget() {
        caller.ensureActive()
        check(stillSelected()) { "所选相机或蓝牙记录已变化，已停止重新配对" }
        check(adapter.isEnabled) { "手机蓝牙已关闭，已停止重新配对" }
    }
    val changes = Channel<Unit>(Channel.CONFLATED)
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) == device) changes.trySend(Unit)
        }
    }
    suspend fun waitForRemoval(timeout: Long): Boolean = withTimeoutOrNull(timeout) {
        while (device.bondState != BluetoothDevice.BOND_NONE) {
            checkTarget()
            // Some Android stacks publish the broadcast before their bond cache has been updated.
            withTimeoutOrNull(1000) { changes.receive() }
        }
        checkTarget()
        true
    } == true

    val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
    if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
    else context.registerReceiver(receiver, filter)
    try {
        checkTarget()
        if (device.bondState == BluetoothDevice.BOND_NONE) return
        check(device.bondState == BluetoothDevice.BOND_BONDED) { "系统配对正在变化，请等待当前操作完成" }
        if (requestRemoval(context, device) && waitForRemoval(10_000)) return
        checkTarget()
        if (device.bondState == BluetoothDevice.BOND_NONE) return
        confirm(CameraPrompt.NIKON_BLUETOOTH_SETTINGS, label)
        check(waitForRemoval(120_000)) { "尚未解除所选相机的旧蓝牙配对，请在系统设置中核对后重试" }
    } finally {
        changes.close()
        runCatching { context.unregisterReceiver(receiver) }
    }
}

@SuppressLint("MissingPermission", "DiscouragedPrivateApi")
private fun requestRemoval(context: Context, device: BluetoothDevice): Boolean {
    if (Build.VERSION.SDK_INT >= 36) {
        val companion = context.getSystemService(CompanionDeviceManager::class.java)
        val association = runCatching {
            companion?.myAssociations?.singleOrNull { it.deviceMacAddress?.toString().equals(device.address, true) }
        }.getOrNull()
        if (companion != null && association != null) return runCatching { companion.removeBond(association.id) }.getOrDefault(false)
    }
    // Only use the method when the platform exposes it. Restricted devices continue in Bluetooth settings.
    return runCatching { BluetoothDevice::class.java.getMethod("removeBond").invoke(device) == true }.getOrDefault(false)
}
