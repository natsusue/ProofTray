package org.prooftray.app.camera

import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.prooftray.app.util.sha256Hex
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.xml.parsers.SAXParserFactory
import org.json.JSONObject
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

internal const val SONY_DATES = 0x923b
internal const val SONY_LIST = 0x923c
internal const val SONY_FILE = 0x923d
internal const val SONY_PREVIEW = 0x923e
internal const val SONY_CONTENTS_CHANGED = 0xc234
internal const val SONY_PROPERTIES_CHANGED = 0xc203
internal const val SONY_TRANSFER_EVENT = 0xc20d
internal const val SONY_TRANSFER_ENABLED = 0xd295
internal const val SONY_SLOT_ONE = 0xd1d4
internal const val SONY_SLOT_TWO = 0xd1d5
internal const val SONY_CONTENT_VERSION = 0xe116
internal const val SONY_CHUNK = 3 * 1024 * 1024
internal const val SONY_THUMB_PROP = 0xd8b1
internal const val SONY_SCREEN_PROP = 0xd8b0

internal data class SonyDescription(
    val server: Double? = null, val transfer: String? = null, val mediaServer: String? = null, val ssh: String? = null
) {
    val contentsMode: Boolean get() = (server ?: 0.0) >= 4.0

    fun checkImport(access: SonyAccess?) {
        check(!ssh.equals("Enable", true) || access != null) { "机身需要访问认证，请通过已配对的蓝牙连接或输入机身认证信息" }
        val supported = if (contentsMode) transfer else mediaServer
        check(!supported.equals("Disable", true)) { "机身当前未开放照片传输，请检查智能手机连接设置" }
    }

    fun usesSdioOpen(operations: Set<Int>): Boolean = contentsMode || when {
        mediaServer.equals("Enable", true) -> true
        mediaServer.equals("Disable", true) -> false
        else -> 0x9210 in operations
    }
}

internal fun sonyDescription(bytes: ByteArray): SonyDescription {
    require(bytes.size <= 1024 * 1024) { "机身描述过大" }
    val xml = bytes.toString(Charsets.UTF_8).trim('\u0000', '\uFEFF', ' ', '\t', '\r', '\n')
    if (xml.isEmpty()) return SonyDescription()
    require(!xml.contains("<!DOCTYPE", true)) { "机身描述包含无效声明" }
    var server: Double? = null
    var transfer: String? = null
    var mediaServer: String? = null
    var ssh: String? = null
    var target = ""
    val value = StringBuilder()
    val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
    reader.setEntityResolver { _, _ -> throw SAXException("机身描述引用了外部资源") }
    reader.contentHandler = object : DefaultHandler() {
        override fun startElement(uri: String?, local: String, name: String?, attrs: Attributes?) {
            target = local
            value.setLength(0)
        }
        override fun characters(chars: CharArray, start: Int, length: Int) {
            if (target == "X_ServerVersion" || target == "X_PTP_ContentsTransferSupport" ||
                target == "X_PTP_MediaServerSupport" || target == "X_SSH_Support") {
                value.append(chars, start, length)
            }
        }
        override fun endElement(uri: String?, local: String, name: String?) {
            if (local == target) when (local) {
                "X_ServerVersion" -> server = value.toString().trim().toDoubleOrNull()
                "X_PTP_ContentsTransferSupport" -> transfer = value.toString().trim()
                "X_PTP_MediaServerSupport" -> mediaServer = value.toString().trim()
                "X_SSH_Support" -> ssh = value.toString().trim()
            }
            target = ""
        }
    }
    reader.parse(InputSource(StringReader(xml)))
    return SonyDescription(server, transfer, mediaServer, ssh)
}

internal data class SonyFileRef(val slot: Int, val content: Long, val file: Int) {
    init { require(slot in 1..2 && content in 0..0xffff_ffffL && file in 0..0xffff) }
    val selector: Long get() = (slot.toLong() shl 24) or file.toLong()
    val id: Long get() = (selector shl 32) or content
    fun preview(detail: Boolean) = longArrayOf(content, selector, if (detail) 2 else 1)
    fun chunk(offset: Long, count: Int, reportSize: Boolean): LongArray {
        require(offset >= 0 && count in 1..SONY_CHUNK)
        return longArrayOf(content, selector or (if (reportSize) 0x10000L else 0L), offset and 0xffff_ffffL, offset ushr 32, count.toLong())
    }
    fun finish() = longArrayOf(content, selector, 0, 0, 0x8000_0001L)
}

private val ptpTime = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss", Locale.ROOT).withZone(ZoneOffset.UTC)

/** Both Sony list formats carry the same 32-byte UMID. Unassigned fields must never collapse unrelated photos. */
internal fun ByteBuffer.sonyMaterialId(): String? {
    val bytes = ByteArray(32).also { get(it) }
    return if (bytes.all { it == bytes[0] }) null else bytes.sha256Hex()
}

internal data class SonyMediaFile(
    val ref: SonyFileRef, val path: String, val size: Long, val format: Long, val directory: Long,
    val createdUtc: Long, val createdLocal: Long, val modifiedUtc: Long, val media: String, val width: Int, val height: Int,
    val materialId: String? = null, val managementVersion: Int? = null
) {
    fun info(): JSONObject = JSONObject().apply {
        put("name", path.substringAfterLast('/')); put("size", size); put("format", format); put("parent", directory)
        put("storage", ref.slot); put("width", width); put("height", height)
        put("captured", if (createdLocal > 0) ptpTime.format(Instant.ofEpochMilli(createdLocal)) else "")
        if (createdUtc > 0) put("sonyTime", createdUtc)
        put("sonyMedia", media); put("sonyPath", path); put("sonyModified", modifiedUtc)
        materialId?.let { put("sonyMaterial", it) }
        managementVersion?.let { put("sonyVersion", it) }
    }
}

internal data class SonyContentEntry(val localTime: Long, val utc: Long, val files: List<SonyMediaFile>)
internal data class SonyContentPage(val media: String, val entries: List<SonyContentEntry>)

private fun ByteBuffer.u32() = int.toLong() and 0xffff_ffffL
private fun ByteBuffer.skipBytes(n: Int) { require(n in 0..remaining()) { "索尼目录记录不完整" }; position(position() + n) }
private fun ByteBuffer.length(limit: Int): Int = u32().also { require(it <= limit) { "索尼目录字段长度无效" } }.toInt()
private fun ByteBuffer.bytes(count: Int) = ByteArray(count).also { get(it) }

internal data class SonyExtendedCodes(val properties: Set<Int> = emptySet(), val controls: Set<Int> = emptySet())

internal fun sonyExtendedCodes(bytes: ByteArray): SonyExtendedCodes {
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    require(b.remaining() >= 10) { "索尼扩展能力描述不完整" }
    b.short // protocol version
    val count = b.length((b.remaining() - 8) / 2)
    val properties = buildSet { repeat(count) { add(b.short.toInt() and 0xffff) } }
    val controlCount = b.length((b.remaining() - 4) / 2)
    val controls = buildSet { repeat(controlCount) { add(b.short.toInt() and 0xffff) } }
    return SonyExtendedCodes(properties, controls)
}

internal data class SonyScalar(val enabled: Int, val value: Long) {
    // ContentsInfoListEnableStatus uses wire value 1 in the low byte; 3 is the official client's internal enum index.
    val contentsReadable: Boolean get() = enabled in 1..2 && (value and 0xffL) == 1L
    val supportsFileSizeReport: Boolean get() = enabled == 1 && (value and 0xffff_ffffL).toInt() >= 101
}

internal fun sonyScalar(bytes: ByteArray, code: Int): SonyScalar? {
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    require(b.remaining() >= 6 && (b.short.toInt() and 0xffff) == code) { "索尼属性描述不匹配" }
    val type = b.short.toInt() and 0xffff
    b.get() // writable
    val enabled = b.get().toInt() and 255
    return if (type in 1..8) b.readScalar(type, enabled) else null
}

/** Read the phone-selection status out of a full or changed SDIO_GetAllExtDevicePropInfo list. */
internal fun sonyTransferModeStatus(bytes: ByteArray, controls: Set<Int>): Long? {
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    require(b.remaining() >= 8) { "索尼属性表不完整" }
    val count = b.long
    require(count in 0..(b.remaining() / 7).toLong()) { "索尼属性表长度无效" }
    var status: Long? = null
    repeat(count.toInt()) {
        val code = b.short.toInt() and 0xffff
        val type = b.short.toInt() and 0xffff
        b.get()
        val enabled = b.get().toInt() and 255
        if (code in controls) {
            b.skipBytes(5) // Four reserved bytes and the control descriptor's form flag.
        } else {
            if (code == 0xd295 && type in 1..8) status = b.readScalar(type, enabled).value
            else repeat(2) { b.skipSonyValue(type) }
            when (b.get().toInt() and 255) {
                0 -> Unit
                1 -> repeat(3) { b.skipSonyValue(type) }
                2 -> repeat(2) { repeat(b.short.toInt() and 0xffff) { b.skipSonyValue(type) } }
                else -> error("无法识别索尼属性描述格式")
            }
        }
    }
    return status
}

private fun ByteBuffer.readScalar(type: Int, enabled: Int): SonyScalar {
    val width = 1 shl ((type - 1) / 2)
    skipBytes(width) // default value precedes the current value
    require(remaining() >= width) { "索尼属性值不完整" }
    val value = when (type) {
        1 -> get().toLong(); 2 -> get().toLong() and 255
        3 -> short.toLong(); 4 -> short.toLong() and 0xffff
        5 -> int.toLong(); 6 -> u32()
        else -> long
    }
    return SonyScalar(enabled, value)
}

/** Retain scalar camera state across partial updates. Variable-size fields still need full descriptor validation. */
internal fun sonyTransferProperties(bytes: ByteArray, controls: Set<Int>): Map<Int, SonyScalar> {
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    require(b.remaining() >= 8) { "索尼属性表不完整" }
    val count = b.long
    require(count in 0..(b.remaining() / 7).toLong()) { "索尼属性表长度无效" }
    val properties = mutableMapOf<Int, SonyScalar>()
    repeat(count.toInt()) {
        val code = b.short.toInt() and 0xffff
        val type = b.short.toInt() and 0xffff
        b.get()
        val enabled = b.get().toInt() and 255
        if (code in controls) {
            b.skipBytes(5) // Four reserved bytes and the control descriptor's form flag.
        } else {
            if (type in 1..8) properties[code] = b.readScalar(type, enabled)
            else repeat(2) { b.skipSonyValue(type) }
            when (b.get().toInt() and 255) {
                0 -> Unit
                1 -> repeat(3) { b.skipSonyValue(type) }
                2 -> repeat(2) { repeat(b.short.toInt() and 0xffff) { b.skipSonyValue(type) } }
                else -> throw IllegalArgumentException("无法识别索尼属性描述格式")
            }
        }
    }
    require(!b.hasRemaining()) { "索尼属性表包含未解析的数据" }
    return properties
}

internal fun ByteBuffer.skipSonyValue(type: Int) {
    if (type == 0xffff) {
        skipBytes((get().toInt() and 255) * 2)
        return
    }
    val array = type in 0x4001..0x400a
    val element = if (array) type - 0x4000 else type
    require(element in 1..10) { "无法识别索尼属性数据类型" }
    val width = 1 shl ((element - 1) / 2)
    val count = if (array) u32() else 1L
    require(count <= remaining() / width) { "索尼属性值不完整" }
    skipBytes(count.toInt() * width)
}

internal fun validateSonyReadMetadata(params: LongArray, expectedSize: Long, previousStamp: Long, reportSize: Boolean): Long? {
    if (params.size < 2) return null
    fun longParam(index: Int) = params[index] or (params[index + 1] shl 32)
    val stamp = longParam(0)
    // A first-chunk size report validates the expected size; later replies validate the previous modification timestamp.
    if (reportSize && params.size >= 4) {
        check(longParam(2) == expectedSize) { "机身文件大小已变化，请刷新后重新选择原片" }
    } else check(previousStamp <= 0 || stamp <= previousStamp) { "传输期间机身上的文件已修改，请刷新后重新选择原片" }
    return stamp.takeIf { it > 0 }
}

internal fun sonyDates(data: ByteArray): List<Long> {
    val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    require(buf.remaining() >= 4) { "索尼拍摄日期列表不完整" }
    val n = buf.length(buf.remaining() / 8)
    require(buf.remaining() >= n * 8) { "索尼拍摄日期列表不完整" }
    return List(n) { buf.long }.distinct()
}

/** A page groups the files of a capture; JPEG and ARW may have the same content ID and different file IDs. */
internal fun sonyContentPage(data: ByteArray, slot: Int): SonyContentPage {
    val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    require(b.remaining() >= 148) { "索尼照片目录不完整" }
    val version = b.short.toInt() and 0xffff
    b.skipBytes(10) // reserved bytes and database update time
    val media = b.bytes(128).sha256Hex()
    val reportedSlot = b.u32()
    require(reportedSlot == 0L || reportedSlot == slot.toLong()) { "机身返回了另一卡槽的照片目录" }
    return try {
        val entries = List(b.length(100)) {
            b.skipBytes(4)
            val content = b.u32()
            val directory = b.u32()
            b.skipBytes(16) // file number, group type, group ID and representative flag
            val utc = b.long
            val modified = b.long
            val local = b.long
            b.skipBytes(16) // local modification time, rating and protection
            val dummy = b.int != 0
            b.skipBytes(b.length(b.remaining()))
            val fileCount = b.length(4096)
            val files = buildList {
                repeat(fileCount) {
                    val file = b.short.toInt() and 0xffff
                    b.skipBytes(2)
                    val path = b.bytes(b.length(minOf(16384, b.remaining()))).toString(Charsets.UTF_8).trimEnd('\u0000').replace('\\', '/')
                    val format = b.u32()
                    val size = b.long
                    val material = b.sonyMaterialId()
                    val image = b.int != 0
                    val width = if (image) b.int else 0
                    val height = if (image) b.int else 0
                    if (b.int != 0) b.skipBytes(76)
                    if (b.int != 0) b.skipBytes(16)
                    if (!dummy && size >= 0 && path.substringAfterLast('/').isNotBlank()) {
                        val ref = SonyFileRef(slot, content, file)
                        add(SonyMediaFile(ref, path, size, format, directory, utc, local, modified, media, width, height, material, version))
                    }
                }
            }
            SonyContentEntry(local, utc, files)
        }
        SonyContentPage(media, entries)
    } catch (failure: java.nio.BufferUnderflowException) { throw IllegalArgumentException("索尼照片目录记录被截断", failure) }
}

/** MTP object properties containing previews use an AUINT8 dataset: four-byte count, then exactly that many image bytes. */
internal fun sonyPreviewProperty(data: ByteArray): ByteArray? {
    if (data.size < 4 || ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).u32() != (data.size - 4).toLong()) return null
    return data.copyOfRange(4, data.size)
}
