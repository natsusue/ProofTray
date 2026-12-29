package org.prooftray.app.camera.nikon

import java.util.Locale
import org.prooftray.app.camera.PtpResponseException
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat

private const val COMMAND_FEATURE = 0x944c
private const val GET_DEVICE_PROPERTY_EX = 0x943b
private const val TONE_MODE = 0x1d01cL

/** A saved NEF may predate the current tone setting. A rendered HEIF from an NEF is a 2MP download. */
internal fun nikonDeliveredSize(requested: DownloadVariant, source: MediaFormat, delivered: MediaFormat): DownloadVariant =
    if (requested == DownloadVariant.CAMERA_JPEG_8MP && source == MediaFormat.RAW && delivered == MediaFormat.HEIF) {
        DownloadVariant.CAMERA_JPEG
    } else requested

/** A positive command feature is more reliable than the marketing name. The fallback is for pre-feature firmware. */
internal class NikonImageProfile(
    model: String, firmware: String, private val read: (Int, LongArray) -> ByteArray
) {
    private val camera = model.uppercase(Locale.ROOT).removePrefix("NIKON").filter(Char::isLetterOrDigit)
    private val major = Regex("""(\d+)\.\d+""").find(firmware)?.groupValues?.get(1)?.toIntOrNull()
    private val support = mutableMapOf<Int, Boolean?>()
    private var tone: Int? = null
    private var toneChecked = false

    fun newBatch() {
        toneChecked = false
        tone = null
    }

    private fun supportedByModel() = when (camera) {
        "Z9" -> major != null && major >= 2
        "Z8", "Z6III", "Z5II", "Z5IIC", "ZF", "Z50II", "Z70", "ZR" -> true
        else -> false
    }

    private fun reportsEight(operation: Int, operations: Set<Int>): Boolean? {
        if (operation in support) return support[operation]
        if (COMMAND_FEATURE !in operations) return null
        val bytes = try { read(COMMAND_FEATURE, longArrayOf(operation.toLong(), 0, 0)) }
        catch (error: PtpResponseException) {
            if (error.receivedBytes > 0L || error.response in setOf(0x2019, 0x2013)) throw error
            null
        }
        val result = bytes?.takeIf { it.size >= 32 }?.let { it[4] == 1.toByte() }
        support[operation] = result
        return result
    }

    fun supportsEight(operation: Int, operations: Set<Int>): Boolean {
        if (camera == "Z9" && major != null && major < 2) return false
        return operation in operations && (reportsEight(operation, operations) ?: supportedByModel())
    }

    fun choose(requested: DownloadVariant, format: MediaFormat, operations: Set<Int>): DownloadVariant {
        if (requested != DownloadVariant.CAMERA_JPEG_8MP) return requested
        val small = DownloadVariant.CAMERA_JPEG
        if (format == MediaFormat.RAW && camera != "Z9") {
            if (camera in setOf("Z8", "Z6III", "Z5II", "Z5IIC", "Z50II", "Z70", "ZR")) return small
            // The in-camera 8MP setting does not override the HLG NEF -> 2MP HEIF rule.
            if (GET_DEVICE_PROPERTY_EX in operations && !toneChecked) {
                tone = try { read(GET_DEVICE_PROPERTY_EX, longArrayOf(TONE_MODE)).firstOrNull()?.toInt() }
                catch (error: PtpResponseException) {
                    if (error.receivedBytes > 0L || error.response in setOf(0x2019, 0x2013)) throw error
                    null
                }
                toneChecked = true
            }
            if (tone == 2 || (camera == "ZF" && tone == null)) return small
        }
        if (!supportsEight(GET_LSS_IMAGE, operations) && !supportsEight(GET_PARTIAL_SPECIFIC_THUMB, operations)) return small
        return requested
    }
}
