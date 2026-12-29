package org.prooftray.app.camera.sony

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject
import org.prooftray.app.camera.NativePtp
import org.prooftray.app.camera.PtpResponseException

private const val MTP_PROPERTIES = 0x9801
private const val MTP_DESCRIPTION = 0x9802
private const val MTP_LIST = 0x9805
private const val MTP_FOLDER = 0x3001
private const val MTP_NAME = 0xdc07
private const val SONY_SELECTED_SIZE = 0xd8af
internal const val SONY_VIRTUAL_MEDIA = 0xf10001L

/** Legacy Sony media-server mode. A group-16 property list is not the newer SDIO contents dataset. */
internal class SonyMtpCatalog(private val supported: Set<Int>, private val read: (Int, LongArray) -> ByteArray) {
    private var initialized = false
    private var lists = MTP_LIST in supported
    private val types = mutableMapOf<Int, Int>()
    private val relevant = setOf(0xdc01, 0xdc02, 0xdc04, MTP_NAME, 0xdc08, 0xdc0b, 0xdc87, 0xdc88, SONY_SELECTED_SIZE)

    private fun initialize() {
        if (initialized || !lists || MTP_PROPERTIES !in supported || MTP_DESCRIPTION !in supported) return
        initialized = true
        val descriptors = linkedMapOf<Int, Int>()
        for (format in listOf(MTP_FOLDER, 0x3801, 0xb101, 0xb110)) {
            val raw = try { read(MTP_PROPERTIES, longArrayOf(format.toLong())) }
            catch (error: PtpResponseException) {
                if (error.response == 0x2005) return
                if (error.response == 0x200b || error.response == 0x201d) continue
                throw error
            }
            val codes = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            if (codes.remaining() < 4) continue
            val count = codes.int
            if (count !in 0..codes.remaining() / 2) continue
            repeat(count) {
                val code = codes.short.toInt() and 65535
                if (code in relevant) descriptors.putIfAbsent(code, format)
            }
        }
        for ((code, format) in descriptors) {
            val raw = try { read(MTP_DESCRIPTION, longArrayOf(code.toLong(), format.toLong())) }
            catch (error: PtpResponseException) {
                if (error.response == 0x2005) break
                if (error.response in setOf(0xa801, 0xa802, 0x201d)) continue
                throw error
            }
            val data = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            if (data.remaining() >= 4 && (data.short.toInt() and 65535) == code) types[code] = data.short.toInt() and 65535
        }
    }

    private fun list(params: LongArray): Map<Long, Map<Int, Any>>? {
        if (!lists) return null
        return try {
            initialize()
            sonyObjectProperties(read(MTP_LIST, params), types)
        } catch (error: PtpResponseException) {
            if (error.response == 0x2005) lists = false
            if (error.response !in setOf(0x2005, 0x200a, 0x200b, 0x201d, 0xa801, 0xa802, 0xa805, 0xa806, 0xa807, 0xa808)) throw error
            null
        } catch (_: IllegalArgumentException) { null }
    }

    fun handles(storage: Long, multiple: Boolean = false): LongArray? {
        val folders = list(longArrayOf(0, MTP_FOLDER.toLong(), MTP_NAME.toLong(), 0, 1)) ?: return null
        if (folders.isEmpty() || folders.size > 4096) return null
        val handles = linkedSetOf<Long>()
        val candidates = if (storage == SONY_VIRTUAL_MEDIA) folders.keys.take(1) else folders.keys
        for (folder in candidates) {
            if (folder !in 1..0xffff_fffeL) continue
            if (multiple) {
                val group = list(longArrayOf(folder, 0, 0, 16, 0))?.get(folder) ?: return null
                val card = group[0xdc01] as? Long ?: return null
                if (card != storage) continue
            }
            val data = try { read(0x1007, longArrayOf(storage, 0, folder)) }
            catch (error: PtpResponseException) {
                if (error.response in setOf(0x2009, 0x2014, 0x201d)) return null
                throw error
            }
            handles.addAll(NativePtp.handles(data).asList())
        }
        return handles.takeIf { it.isNotEmpty() }?.toLongArray()
    }

    fun selectedSize(handle: Long, info: JSONObject): Int {
        if (info.has("sonySelectedSize")) return info.getInt("sonySelectedSize")
        if (0x9803 !in supported || SONY_SELECTED_SIZE !in types) return 0
        return try { read(0x9803, longArrayOf(handle, SONY_SELECTED_SIZE.toLong())).firstOrNull()?.toInt()?.and(255) ?: 0 }
        catch (error: PtpResponseException) {
            if (error.response !in setOf(0x2005, 0x200a, 0xa801, 0xa802)) throw error
            0
        }
    }

    fun info(handle: Long): JSONObject? {
        val values = list(longArrayOf(handle, 0, 0, 16, 0))?.get(handle) ?: return null
        val name = values[MTP_NAME] as? String ?: return null
        val size = values[0xdc04] as? Long ?: return null
        val storage = values[0xdc01] as? Long ?: return null
        val parent = values[0xdc0b] as? Long ?: return null
        if (name.isEmpty() || size < 0 || '/' in name || '\\' in name) return null
        return JSONObject().apply {
            put("name", name); put("size", size); put("storage", storage); put("parent", parent)
            put("captured", values[0xdc08] as? String ?: ""); put("format", values[0xdc02] ?: 0)
            put("width", values[0xdc87] ?: 0); put("height", values[0xdc88] ?: 0)
            (values[SONY_SELECTED_SIZE] as? Long)?.let { put("sonySelectedSize", it.toInt() and 255) }
        }
    }
}

internal fun sonyObjectProperties(bytes: ByteArray, types: Map<Int, Int> = emptyMap()): Map<Long, Map<Int, Any>> {
    val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val rows = linkedMapOf<Long, MutableMap<Int, Any>>()
    try {
        val count = data.int
        require(count in 0..minOf(100_000, data.remaining() / 9)) { "索尼对象属性数量无效" }
        repeat(count) {
            val handle = data.int.toLong() and 0xffff_ffffL
            val code = data.short.toInt() and 65535
            val type = data.short.toInt() and 65535
            require(types[code]?.let { it == type } != false) { "索尼对象属性类型已变化" }
            val value: Any = when (type) {
                2 -> data.get().toLong() and 255
                4 -> data.short.toLong() and 65535
                6 -> data.int.toLong() and 0xffff_ffffL
                8 -> data.long
                0xffff -> {
                    val length = (data.get().toInt() and 255) * 2
                    ByteArray(length).also { data.get(it) }.toString(Charsets.UTF_16LE).trimEnd('\u0000')
                }
                else -> { data.skipSonyValue(type); return@repeat }
            }
            rows.getOrPut(handle) { mutableMapOf() }[code] = value
        }
        require(!data.hasRemaining()) { "索尼对象属性尾部无效" }
        return rows
    } catch (failure: BufferUnderflowException) { throw IllegalArgumentException("索尼对象属性不完整", failure) }
}
