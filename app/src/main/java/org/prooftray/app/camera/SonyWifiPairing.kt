package org.prooftray.app.camera

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

internal class SonyInitiatorRejected : IOException("相机未接受这台手机的 Wi-Fi 登记，请在机身开启智能手机连接后重新配对")

internal fun sonyResponderId(ack: ByteArray, initiator: UUID): UUID? {
    if (ack.size < 20) return null
    val data = ByteBuffer.wrap(ack, 4, 16).order(ByteOrder.LITTLE_ENDIAN)
    return UUID(data.long, data.long).takeUnless { it == initiator || it == UUID(0, 0) || it == UUID(-1, -1) }
}

/** BLE and UPnP may use different UUID namespaces for the same nonzero interface ID. */
internal fun sonyWifiKey(device: UUID): String {
    val suffix = device.toString().takeLast(12)
    val id = if (suffix == "000000000000") device.toString() else suffix
    return "sony.wifi.$id"
}

/** One registration attempt, including a DID obtained after the command and event channels are initialized. */
internal class SonyWifiPairing(
    initialId: UUID?, private val restoring: Boolean, private val registered: (UUID) -> Boolean,
    private val remember: (UUID, Boolean) -> Unit
) {
    var id = initialId
        private set
    private var confirmed = false
    private var required = false

    suspend fun authorize(info: SonyDescription, confirm: suspend () -> Unit) {
        info.deviceId?.let { discovered ->
            val expected = id
            check(expected == null || sonyNetworkMatches(expected, discovered)) { "局域网发现的机身与传图设备不一致" }
            id = discovered
        }
        if (info.pairingRequired == true) required = true
        if (!required || confirmed || id?.let(registered) == true) return
        check(!restoring) { "索尼机身要求重新登记，请在前台连接并确认" }
        confirm()
        confirmed = true
    }

    fun accepted() {
        if (required && confirmed) id?.let { remember(it, true) }
    }

    fun rejected() {
        id?.takeIf(registered)?.let { remember(it, false) }
    }
}
