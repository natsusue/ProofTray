package org.prooftray.app.camera.sony

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import org.prooftray.app.camera.PtpInitFailure

internal class SonyInitiatorRejected(message: String = "相机未接受这台手机的 Wi-Fi 登记，请在机身开启智能手机连接后重新配对") :
    PtpInitFailure(message)

internal enum class SonyWifiRegistration { UNKNOWN, REGISTERED, REJECTED }
internal enum class SonyWifiRecovery { STOP, REDISCOVER, RENEW }

internal fun sonyResponderId(ack: ByteArray, initiator: UUID): UUID? {
    if (ack.size < 20) return null
    val data = ByteBuffer.wrap(ack, 4, 16).order(ByteOrder.LITTLE_ENDIAN)
    return UUID(data.long, data.long).takeUnless { it == initiator || !it.isSonyDeviceId() }
}

/** BLE and UPnP may use different UUID namespaces for the same nonzero interface ID. */
internal fun sonyWifiKey(device: UUID): String {
    val suffix = device.toString().takeLast(12)
    val id = if (suffix == "000000000000") device.toString() else suffix
    return "sony.wifi.$id"
}

/** One registration attempt, including a DID obtained after the command and event channels are initialized. */
internal class SonyWifiPairing(
    initialId: UUID?, private val restoring: Boolean, private val registration: (UUID) -> SonyWifiRegistration,
    private val remember: (UUID, Boolean) -> Unit
) {
    var id = initialId
        private set
    private var confirmed = false
    var description: SonyDescription? = null
        private set

    suspend fun authorize(info: SonyDescription, repair: Boolean = false, confirm: suspend (Boolean) -> Unit) {
        info.deviceId?.let { discovered ->
            val expected = id
            check(expected == null || sonyNetworkMatches(expected, discovered)) { "局域网发现的机身与传图设备不一致" }
            id = discovered
        }
        description = description?.merge(info) ?: info
        if (description?.pairingRequired != true || confirmed) return
        val state = id?.let(registration)
        val renew = repair || state == SonyWifiRegistration.REJECTED
        if (!renew && state == SonyWifiRegistration.REGISTERED) return
        check(!restoring) { "索尼机身要求重新登记，请在前台连接并确认" }
        confirm(renew)
        confirmed = true
    }

    fun accepted() {
        if (confirmed && description?.pairingRequired == true) id?.let { remember(it, true) }
    }

    fun rejected(): SonyWifiRecovery {
        val device = id
        val required = description?.pairingRequired
        if (device != null && required == true) remember(device, false)
        return when {
            restoring || confirmed || required == false -> SonyWifiRecovery.STOP
            device != null && required == true -> SonyWifiRecovery.RENEW
            else -> SonyWifiRecovery.REDISCOVER
        }
    }
}
