package org.prooftray.app.camera.sony

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/** Retained only for the selected camera session. The fingerprint comes from the bonded camera or its own display. */
class SonyAccess internal constructor(internal val user: String, internal val password: String, fingerprint: String) {
    private val expected = parseFingerprint(fingerprint)
    internal val cameraKey: String get() = "sony:ssh:" + Base64.getEncoder().withoutPadding().encodeToString(expected)

    init { require(user.isNotBlank() && password.isNotEmpty()) { "相机未提供完整的访问认证信息" } }

    internal fun accepts(key: ByteArray): Boolean = MessageDigest.isEqual(expected, MessageDigest.getInstance("SHA-256").digest(key))
    override fun toString() = "SonyAccess"

    private fun parseFingerprint(value: String): ByteArray {
        val body = value.trim().replaceFirst(Regex("^SHA256:", RegexOption.IGNORE_CASE), "")
        val hex = body.replace(":", "")
        val bytes = if (hex.matches(Regex("[0-9a-fA-F]{64}"))) hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            else runCatching { Base64.getDecoder().decode(body) }.getOrNull()
        return requireNotNull(bytes?.takeIf { it.size == 32 }) { "相机的 SSH 指纹不是有效的 SHA-256 指纹" }
    }
}

internal fun UUID.isSonyDeviceId(): Boolean = this != UUID(0, 0) && this != UUID(-1, -1)

internal object SonyControlData {
    const val COMPANY_ID = 0x012d
    const val MEDIA_INFO = 0
    const val BATTERY_INFO = 1
    const val LENS_INFO = 15
    const val SSH_INFO = 8
    const val ACCESS_POINT = 10
    const val SMARTPHONE_CONTROL = 11
    const val WIFI_BAND = 16
    val controlService: UUID = UUID.fromString("8000cc00-cc00-ffff-ffff-ffffffffffff")
    val pairingService: UUID = UUID.fromString("8000ee00-ee00-ffff-ffff-ffffffffffff")

    fun pushReady(data: ByteArray): Boolean? {
        if (data.size != 4 || data[1] != 0.toByte() || data[2] != 0.toByte()) return null
        return when (data[3].toInt()) {
            1 -> false
            2 -> true
            else -> null
        }
    }

    data class Advertisement(val powered: Boolean?, val backgroundTransfer: Boolean?)

    fun advertisement(data: ByteArray?): Advertisement? {
        if (data == null || data.size < 9 || data[0] != 3.toByte() || data[1] != 0.toByte()) return null
        var powered: Boolean? = null
        var backgroundTransfer: Boolean? = null
        for (offset in 6..data.size - 3 step 3) {
            when (data[offset].toInt() and 255) {
                0 -> break
                0x21 -> powered = data[offset + 1].toInt() and 0x40 != 0
                0x23 -> backgroundTransfer = data[offset + 2].toInt() and 0x80 != 0
            }
        }
        return Advertisement(powered, backgroundTransfer)
    }

    /** Android strips the company ID. The six-byte camera header is followed by three-byte function records. */
    fun advertisesPairing(data: ByteArray?, pairingServicePresent: Boolean): Boolean {
        if (data == null || data.size < 9 || data[0] != 3.toByte() || data[1] != 0.toByte()) return pairingServicePresent
        if (data[4] != 'U'.code.toByte() || (data[5] != '0'.code.toByte() && data[5] != '1'.code.toByte())) return false
        for (offset in 6..data.size - 3 step 3) {
            if (data[offset] == 0.toByte()) break
            if (data[offset] == 0x22.toByte()) return data[offset + 1].toInt() and 0xc0 == 0xc0
        }
        return pairingServicePresent
    }

    fun supportedFunctions(data: ByteArray): Set<Int> {
        require(data.size >= 4) { "机身蓝牙功能列表（CC0D）不完整" }
        return buildSet {
            for (offset in 1..data.size - 3 step 3) {
                val id = ((data[offset].toInt() and 255) shl 8) or (data[offset + 1].toInt() and 255)
                if (data[offset + 2] == 1.toByte()) add(id)
            }
            require(isNotEmpty()) { "机身未报告可用的蓝牙功能（CC0D）" }
        }
    }

    fun wifiText(value: ByteArray): String {
        require(value.size in 3..67) { "相机热点数据长度异常" }
        return value.copyOfRange(3, value.size).toString(Charsets.UTF_8).trimEnd('\u0000')
    }

    /** CCA1 describes the infrastructure network, separate from the camera's own CC06 hotspot. */
    fun networkSsid(value: ByteArray): String? {
        if (value.size < 6 || value[1] != 0.toByte() || value[2] != 0.toByte() || value[4] != 2.toByte()) return null
        val end = (value[0].toInt() and 255) + 1
        val length = value[5].toInt() and 255
        if (length !in 1..32 || end !in (6 + length)..value.size) return null
        val bytes = value.copyOfRange(6, 6 + length)
        val ssid = bytes.toString(Charsets.UTF_8)
        return ssid.takeIf { it.isNotBlank() && '\u0000' !in it && it.toByteArray().contentEquals(bytes) }
    }

    /** CC0E is shared by several camera settings. Only type 11 confirms the CCA3 request. */
    fun smartphoneControlResult(value: ByteArray): Boolean? {
        if (value.size < 8 || value[0] != 7.toByte() || value[1] != 0.toByte() || value[2] != 11.toByte()) return null
        return value[3] == 1.toByte()
    }

    fun requires5GHz(value: ByteArray): Boolean = value.size >= 5 && value[0] == 4.toByte() && value[1] == 0.toByte() &&
        value[2] == 0.toByte() && value[3] == 2.toByte() && (value[4].toInt() and 3) != 1

    fun bssid(value: ByteArray): String? {
        val text = value.toString(Charsets.US_ASCII).trimEnd('\u0000')
        if (!text.matches(Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}")) || text == "00:00:00:00:00:00" || text == "02:00:00:00:00:00") return null
        return text.takeIf { it.substring(0, 2).toInt(16) and 1 == 0 }
    }

    data class WifiStatus(val state: Int, val error: Int) {
        val ready get() = state == 2
        val launching get() = state == 1
        val terminating get() = state == 3
        val terminated get() = state == 0
    }

    data class CameraStatus(val wifi: WifiStatus? = null, val imageTransfer: Boolean? = null, val backgroundTransfer: Boolean? = null) {
        fun merge(newer: CameraStatus) = CameraStatus(newer.wifi ?: wifi, newer.imageTransfer ?: imageTransfer,
            newer.backgroundTransfer ?: backgroundTransfer)

        fun permitsImport(backgroundSupported: Boolean): Boolean =
            (if (backgroundSupported) backgroundTransfer else imageTransfer) != false
    }

    /** CC09 notifications may update only a subset of the fields in the initial read. */
    fun cameraStatus(data: ByteArray): CameraStatus {
        var status = CameraStatus()
        var offset = 0
        while (offset + 3 <= data.size) {
            val size = data[offset].toInt() and 255
            if (size < 2 || size >= data.size - offset) break
            if (size >= 3 && data[offset + 1] == 0.toByte()) {
                val value = data[offset + 3].toInt() and 255
                when (data[offset + 2].toInt()) {
                    1 -> if (size >= 4 && value in 0..3) status = status.copy(wifi = WifiStatus(value, data[offset + 4].toInt() and 255))
                    2 -> status = status.copy(imageTransfer = value == 1)
                    10 -> status = status.copy(backgroundTransfer = value == 1)
                }
            }
            offset += size + 1
        }
        return status
    }

    fun wifiStatus(data: ByteArray): WifiStatus? = cameraStatus(data).wifi

    /** The two-byte type is followed by access state, then three length-prefixed ASCII fields. */
    fun access(value: ByteArray): SonyAccess? {
        require(value.size >= 4 && value[1] == 0.toByte() && value[2] == 0.toByte()) { "相机访问认证数据无效" }
        val end = (value[0].toInt() and 255) + 1
        require(end in 4..value.size) { "相机访问认证数据不完整" }
        if (value[3] == 1.toByte()) return null
        check(value[3] == 2.toByte()) { "相机尚未报告访问认证状态，请在机身确认" }
        var offset = 4
        fun next(): String {
            require(offset < end) { "相机访问认证字段缺失" }
            val size = value[offset++].toInt() and 255
            require(size > 0 && size <= end - offset) { "相机访问认证字段长度异常" }
            val start = offset
            offset += size
            return value.copyOfRange(start, offset).toString(Charsets.US_ASCII)
        }
        val access = SonyAccess(next(), next(), next())
        require(offset == end) { "相机访问认证数据有未知字段" }
        return access
    }

    data class PairingReply(val diagnostic: String, val failure: String? = null)

    /** EE03 has distinct state and result code spaces. Ordinary progress does not complete the exchange. */
    fun pairResult(value: ByteArray): PairingReply? {
        if (value.size < 8 || value[0] != 7.toByte() || value[1] != 0.toByte() || value[2] != 0.toByte()) return null
        val code = ByteBuffer.wrap(value, 4, 4).order(ByteOrder.BIG_ENDIAN).int
        if (value[3] == 1.toByte()) {
            val failure = when (code) {
                3 -> "机身拒绝了低功耗蓝牙配对。"
                7 -> "机身拒绝了经典蓝牙配对。"
                9 -> "本次配对已取消。"
                else -> return null
            }
            return PairingReply("机身配对进度（EE03）· $code", failure)
        }
        if (value[3] != 2.toByte()) return null
        val failure = when (code) {
            1 -> null
            2 -> "机身拒绝了低功耗蓝牙配对。"
            3 -> "低功耗蓝牙配对失败，请核对手机和机身的配对状态。"
            4 -> "机身拒绝了经典蓝牙配对。"
            5 -> "经典蓝牙配对失败，请查看手机和机身的配对提示。"
            6 -> "本次配对已取消。"
            7 -> "机身尚未准备好配对，请打开机身的「智能手机连接」并保持在等待连接画面。"
            8 -> "机身报告 MFi 认证失败。"
            9 -> "双方配对校验值不一致，请重新配对并核对两端的确认提示。"
            10 -> "机身未能登记这台手机，请检查机身的已配对设备列表。"
            else -> "机身返回了未识别的配对结果（$code）。"
        }
        return PairingReply("机身配对结果（EE03）· $code", failure)
    }
}
