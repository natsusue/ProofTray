package org.prooftray.app.camera.nikon

import java.io.IOException
import kotlinx.coroutines.TimeoutCancellationException
import org.prooftray.app.camera.bluetoothGattCode
import org.prooftray.app.camera.bluetoothGattReason
import org.prooftray.app.camera.cameraBluetoothName

/** Connection callbacks carry controller reasons. ATT callbacks use the same numbers for unrelated denials. */
internal enum class NikonGattStep {
    LINK, DISCOVERY, SUBSCRIPTION, AUTHENTICATION, ATTRIBUTE;

    fun retry(status: Int): Boolean {
        if (status < 0 || status == 0x05 || status == 0x89) return false
        return when (this) {
            LINK -> status != 0x02 && status != 0x06 && status != 0x16
            DISCOVERY -> status != 0
            // Only a new client can repair a stale handle or service database during setup.
            SUBSCRIPTION, AUTHENTICATION -> status == 0x01 || status == 0x0a || status == 0x12 || transportError(status)
            ATTRIBUTE -> transportError(status)
        }
    }

    private fun transportError(status: Int) = status == 0x85 || status == 0x8f || status == 0x93 || status == 0x101
}

internal class BleTransportException(
    message: String, val retryable: Boolean = true, val step: NikonGattStep? = null, val status: Int? = null
) : IOException(message) {
    constructor(status: Int, phase: String = "通道断开", step: NikonGattStep = NikonGattStep.LINK) : this(
        "BLE $phase · ${bluetoothGattCode(status)}。 ${bluetoothGattReason(status, step == NikonGattStep.LINK)}",
        step.retry(status), step, status
    )
}

internal fun retryableBleFailure(error: Throwable): Boolean =
    (error is BleTransportException && error.retryable) || error is TimeoutCancellationException

/** During connection, the Nikon library reports a platform link loss as DISCONNECT regardless of the controller code. */
internal fun retryableNikonOpening(error: Throwable): Boolean {
    if (error is BleTransportException && (error.step == NikonGattStep.LINK || error.step == NikonGattStep.DISCOVERY)) {
        return error.status?.let { it >= 0 } ?: error.retryable
    }
    return retryableBleFailure(error)
}

internal fun initializeCameraPairing(explicitRequest: Boolean, systemBondExists: Boolean): Boolean = explicitRequest || !systemBondExists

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
