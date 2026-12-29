package org.prooftray.app.camera

import java.io.IOException
import kotlinx.coroutines.TimeoutCancellationException

internal class BleTransportException(message: String, val retryable: Boolean = true) : IOException(message) {
    constructor(status: Int, phase: String = "通道断开") : this("BLE $phase · ${bluetoothGattCode(status)}。 ${bluetoothGattReason(status, true)}",
        status in setOf(0, 8, 19, 62, 133, 147, 257))
}

internal fun retryableBleFailure(error: Throwable): Boolean =
    (error is BleTransportException && error.retryable) || error is TimeoutCancellationException

internal fun initializeCameraPairing(explicitRequest: Boolean, systemBondExists: Boolean): Boolean = explicitRequest || !systemBondExists

internal fun cameraBluetoothName(name: String?): String = name.orEmpty().substringBefore('\u0000').trim()

// These models keep GATT when switching to Wi-Fi or classic Bluetooth. Use the Device Information model number.
private val simultaneousBleModels = setOf("A300", "A900", "B500", "B700", "KeyMission 80", "P1000", "P1100", "W100", "W300", "W300s")

internal fun needsBluetoothHandoff(modelNumber: String): Boolean = modelNumber !in simultaneousBleModels

internal fun isNikonCameraName(name: String): Boolean = name.contains("Nikon", ignoreCase = true) ||
    Regex("Z[ _-]?[0-9fF].*", RegexOption.IGNORE_CASE).matches(name.trim())

internal fun matchesCameraName(name: String?, expected: Set<String>): Boolean {
    val target = cameraBluetoothName(name)
    if (target.isBlank() || target in setOf("Nikon 相机", "已配对设备", "已保存相机")) return false
    return expected.any { target.equals(cameraBluetoothName(it), ignoreCase = true) }
}
