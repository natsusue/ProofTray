package org.prooftray.app.camera.sony

import java.io.StringReader
import java.util.UUID
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

internal enum class SonyEntry { PAIRED, ONE_TIME, MANUAL }
internal enum class SonyDescriptionFile(val code: Long) { DEVICE(1), IMAGING(2) }
internal enum class SonyFunction(val code: Long) {
    REMOTE(0), TRANSFER(1), COMBINED(2);

    fun supports(requested: SonyFunction) = this == requested || this == COMBINED
}

/** DD provides the UPnP identity. DID supplies capabilities. Either may already be available before PTP/IP. */
data class SonyDescription(
    val server: Double? = null, val transfer: String? = null, val mediaServer: String? = null, val ssh: String? = null,
    val deviceId: UUID? = null, val pairingRequired: Boolean? = null, val remoteControl: String? = null, val ptpVersions: String? = null,
    val hasDevice: Boolean = server != null, val hasImaging: Boolean = server != null, val imagingPath: String? = null
) {
    val contentsMode: Boolean get() = (server ?: 0.0) >= 4.0
    internal fun function(requested: SonyFunction): SonyFunction = if (contentsMode) SonyFunction.COMBINED else requested

    fun merge(info: SonyDescription): SonyDescription {
        if (deviceId != null && info.deviceId != null) {
            check(sonyNetworkMatches(deviceId, info.deviceId)) { "索尼设备描述与已发现的机身不一致" }
        }
        return copy(server = info.server ?: server, transfer = info.transfer ?: transfer, mediaServer = info.mediaServer ?: mediaServer,
            ssh = info.ssh ?: ssh, deviceId = deviceId ?: info.deviceId, pairingRequired = info.pairingRequired ?: pairingRequired,
            remoteControl = info.remoteControl ?: remoteControl, ptpVersions = info.ptpVersions ?: ptpVersions,
            hasDevice = hasDevice || info.hasDevice, hasImaging = hasImaging || info.hasImaging, imagingPath = info.imagingPath ?: imagingPath)
    }

    private val importSupport: String? get() = if (contentsMode) transfer else mediaServer

    /** An incomplete control model can be retried at discovery. It must not claim the active route yet. */
    internal val supportsControl: Boolean? get() = when {
        server == null -> null
        server < 3.0 -> false
        !contentsMode && mediaServer.equals("Disable", true) -> false
        ptpVersions.isNullOrBlank() -> null
        contentsMode || mediaServer.equals("Enable", true) -> true
        else -> null
    }

    internal fun needsImaging(entry: SonyEntry): Boolean = !hasImaging || server == null || importSupport.isNullOrBlank() ||
        (entry != SonyEntry.MANUAL && ptpVersions.isNullOrBlank())

    internal fun complete(entry: SonyEntry = SonyEntry.PAIRED, read: (SonyDescriptionFile) -> ByteArray): SonyDescription {
        var result = this
        if (!result.hasDevice) result = result.merge(sonyDescription(read(SonyDescriptionFile.DEVICE), SonyDescriptionFile.DEVICE))
        if (result.needsImaging(entry)) result = result.merge(sonyDescription(read(SonyDescriptionFile.IMAGING), SonyDescriptionFile.IMAGING))
        return result
    }

    /** Partial DD/DID can still be completed over the camera's HTTP service or PTP before OpenSession. */
    internal fun checkImport(access: SonyAccess?, entry: SonyEntry = SonyEntry.MANUAL, finalCheck: Boolean = true) {
        check(!ssh.equals("Enable", true) || access != null) { "机身需要访问认证，请通过已配对的蓝牙连接或输入机身认证信息" }
        if (server != null || finalCheck) {
            check(!importSupport.equals("Disable", true)) { "机身当前未开放照片传输，请检查智能手机连接设置" }
        }
        if (entry == SonyEntry.MANUAL) return
        check(supportsControl != false) { "机身不支持当前索尼连接方式，请尝试手动连接" }
        if (entry == SonyEntry.PAIRED && server != null) {
            check(server >= 3.01) { "机身不支持当前索尼连接方式（UXP 需要服务器版本 3.01 或以上）" }
        }
        if (!finalCheck) return
        check(hasImaging && server != null) { "未能取得完整的索尼影像设备描述（DID），请重新连接" }
        check(!ptpVersions.isNullOrBlank()) { "机身没有报告可用的索尼 PTP 版本，请检查智能手机连接设置" }
        check(importSupport.equals("Enable", true)) { "机身未报告可用的照片传输功能，请检查智能手机连接设置" }
    }

    fun usesSdioOpen(operations: Set<Int>): Boolean = contentsMode || when {
        mediaServer.equals("Enable", true) -> true
        mediaServer.equals("Disable", true) -> false
        else -> 0x9210 in operations
    }
}

internal fun sonyDescription(bytes: ByteArray, source: SonyDescriptionFile? = null): SonyDescription {
    require(bytes.size <= 1024 * 1024) { "机身描述过大" }
    val xml = bytes.toString(Charsets.UTF_8).trim('\u0000', '\uFEFF', ' ', '\t', '\r', '\n')
    if (xml.isEmpty()) return SonyDescription()
    require(!xml.contains("<!DOCTYPE", true)) { "机身描述包含无效声明" }
    val fields = mutableMapOf<String, String>()
    var device = false
    var imaging = false
    var target = ""
    val value = StringBuilder()
    val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
    reader.setEntityResolver { _, _ -> throw SAXException("机身描述引用了外部资源") }
    reader.contentHandler = object : DefaultHandler() {
        override fun startElement(uri: String?, local: String, name: String?, attrs: Attributes?) {
            if (source != SonyDescriptionFile.IMAGING && (local == "device" || local == "UDN")) device = true
            if (local == "X_DigitalImagingDeviceInfo" || local == "X_PTP_Information") imaging = true
            target = when (local) {
                "UDN", "X_ServerVersion", "X_PTP_ContentsTransferSupport", "X_PTP_MediaServerSupport", "X_SSH_Support",
                "X_PTP_RemoteControlSupport", "X_PTP_PairingNecessity", "X_PTP_Versions" -> local
                else -> ""
            }
            value.setLength(0)
        }

        override fun characters(chars: CharArray, start: Int, length: Int) {
            if (target.isNotEmpty()) value.append(chars, start, length)
        }

        override fun endElement(uri: String?, local: String, name: String?) {
            if (local == target) {
                val field = value.toString().trim()
                if (field.isNotEmpty()) fields.putIfAbsent(local, field)
            }
            target = ""
        }
    }
    reader.parse(InputSource(StringReader(xml)))
    val id = fields["UDN"]?.takeIf { it.startsWith("uuid:", true) }?.let { UUID.fromString(it.substring(5)) }
        ?.takeIf(UUID::isSonyDeviceId)
    val server = fields["X_ServerVersion"]?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
    val pairing = fields["X_PTP_PairingNecessity"]?.let {
        when {
            it.equals("Necessary", true) -> true
            it.equals("Unnecessary", true) -> false
            else -> null
        }
    }
    if (fields.keys.any { it.startsWith("X_PTP_") } || server != null) imaging = true
    return SonyDescription(server, fields["X_PTP_ContentsTransferSupport"], fields["X_PTP_MediaServerSupport"], fields["X_SSH_Support"],
        id, pairing, fields["X_PTP_RemoteControlSupport"], fields["X_PTP_Versions"], device, imaging)
}
