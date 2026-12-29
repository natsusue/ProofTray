package org.prooftray.app.camera.sony

import java.io.IOException
import org.prooftray.app.camera.CameraCaptureDay
import org.prooftray.app.camera.CameraFileChanged
import org.prooftray.app.camera.CameraObjectSnapshot
import org.prooftray.app.camera.CatalogDirection
import org.prooftray.app.camera.PtpResponseException
import org.prooftray.app.camera.RemotePhoto
import org.prooftray.app.camera.busyBeforeData
import org.prooftray.app.camera.cameraObjectId
import org.prooftray.app.camera.orderedCameraDates

internal fun sonyCatalogBusy(error: Exception) = error is SonyCatalogNotReady || error.busyBeforeData()

internal class SonyCatalogNotReady : IllegalStateException("相机照片目录暂不可读，请等待机身完成存储卡准备后刷新")

/** A Sony difference request uses UTC on every page, including the first page after reconnecting. */
internal class SonyCatalogChanges(
    private val completedThrough: (String) -> Long, private val remember: (Int, Collection<SonyMediaFile>) -> Unit
) {
    var files: List<SonyMediaFile> = emptyList()
        private set

    suspend fun snapshot(
        slots: List<Int>, cardRevision: Int, page: suspend (slot: Int, time: Long, count: Int, local: Boolean) -> SonyContentPage
    ): CameraObjectSnapshot {
        if (slots.isEmpty()) throw SonyCatalogNotReady()
        val cards = slots.associateWith { page(it, 0, 1, false).media }
        val additions = linkedMapOf<Long, SonyMediaFile>()
        for ((slot, media) in cards) {
            val start = Math.addExact(completedThrough(media), 1L)
            var cursor = start
            while (true) {
                val result = page(slot, cursor, 100, false)
                if (result.media != media) throw SonyCatalogNotReady()
                val entries = result.entries
                for (entry in entries) {
                    if (entry.utc < start) continue
                    for (file in entry.files) additions[file.ref.id] = file
                }
                if (entries.size < 100) break
                val last = entries.last().utc
                val next = if (entries.first().utc == last) Math.addExact(last, 1L) else last
                check(next > cursor) { "机身 UTC 目录分页未推进" }
                cursor = next
            }
        }
        val revision = cards.entries.joinToString(prefix = "$cardRevision:") { "${it.key}=${it.value}" }
        files = additions.values.sortedBy { it.createdUtc }
        remember(cardRevision, files)
        return CameraObjectSnapshot(additions.keys.toSet(), revision)
    }
}

internal class SonyContentsCatalog(private val read: (Int, LongArray) -> ByteArray, private val slots: () -> List<Int>) {
    private val files = mutableMapOf<Long, SonyMediaFile>()

    inner class Cursor internal constructor(val dates: List<CameraCaptureDay>, startAt: CameraCaptureDay?) {
        private var dateIndex = if (startAt == null) 0 else dates.indexOf(startAt).also {
            require(it >= 0) { "所选卡槽的拍摄日期已变化，请刷新目录" }
        }
        private var start = dates.getOrNull(dateIndex)?.localMillis ?: 0L
        private val seen = hashSetOf<Long>()
        val hasMore: Boolean get() = dateIndex < dates.size

        fun next(): List<Long> {
            if (!hasMore) return emptyList()
            val day = dates[dateIndex]
            val entries = page(day.slot, start, 100).entries
            val todays = entries.takeWhile { day.containsTime(it.localTime) }
            if (entries.size < 100 || todays.size != entries.size) {
                dateIndex++
                start = dates.getOrNull(dateIndex)?.localMillis ?: 0
            } else {
                val last = entries.last().localTime
                // Sony's page boundary is inclusive. Advance one millisecond if the entire page shares that timestamp.
                val next = if (entries.first().localTime == last) Math.addExact(last, 1) else last
                check(next > start) { "机身目录分页未推进，请刷新照片列表" }
                start = next
            }
            return buildList {
                for (entry in todays) for (file in entry.files) {
                    if (seen.add(file.ref.id)) {
                        files[file.ref.id] = file
                        add(file.ref.id)
                    }
                }
            }
        }
    }

    fun cursor(onlySlot: Int? = null, direction: CatalogDirection = CatalogDirection.NEWEST, startAt: CameraCaptureDay? = null): Cursor {
        val dates = mutableListOf<CameraCaptureDay>()
        var readable = false
        for (slot in onlySlot?.let { listOf(it) } ?: slots()) {
            val values = try { sonyDates(read(SONY_DATES, longArrayOf(slot.toLong()))) }
            catch (error: PtpResponseException) {
                if (error.response == 0x2013 || error.response == 0x201d) continue // empty/absent slot, only for GetCapturedDateList
                throw error
            }
            readable = true
            dates += values.map { CameraCaptureDay(slot, it) }
        }
        if (!readable && onlySlot == null) throw SonyCatalogNotReady()
        return Cursor(orderedCameraDates(dates, direction), startAt)
    }

    fun page(slot: Int, time: Long, limit: Int, local: Boolean = true): SonyContentPage {
        val args = longArrayOf(time and 0xffff_ffffL, time ushr 32, limit.toLong(), slot.toLong(), if (local) 1 else 0)
        return sonyContentPage(read(SONY_LIST, args), slot)
    }

    fun remember(changes: Collection<SonyMediaFile>) {
        for (file in changes) files[file.ref.id] = file
    }

    fun recover(photo: RemotePhoto, hasCheckpoint: Boolean = true): SonyMediaFile {
        val slot = photo.storage.toInt()
        if (slot !in slots()) throw SonyCatalogNotReady()
        val utc = photo.asset.capturedAtMillis ?: throw CameraFileChanged("索尼照片缺少拍摄时间，无法安全续传")
        val candidates = page(slot, utc, 100, local = false).entries
        val file = candidates.asSequence().filter { it.utc == utc }.flatMap { it.files.asSequence() }.singleOrNull {
            cameraObjectId(it.info(), photo.cameraIdentity) == photo.asset.id
        } ?: throw CameraFileChanged("未能在原存储卡的拍摄时间找到同一文件，请确认后重试")
        // An old journal with zero bytes can start from scratch. Unknown versions never authorize reusing a partial file.
        if ((photo.catalogVersion == null && hasCheckpoint) || (photo.catalogVersion != null && photo.catalogVersion != file.managementVersion)) {
            throw CameraFileChanged("索尼目录管理版本缺失或变化，请重新选片")
        }
        files[file.ref.id] = file
        return file
    }

    fun file(handle: Long): SonyMediaFile = files[handle] ?: throw IOException("本次连接尚未确认这张照片，请刷新导入列表")

    fun verify(handle: Long): SonyMediaFile {
        val old = file(handle)
        fun match(entries: List<SonyContentEntry>) = entries.asSequence().flatMap { it.files.asSequence() }.firstOrNull { it.ref == old.ref }
        val entries = page(old.ref.slot, old.createdLocal, 10).entries
        val fresh = match(entries) ?: if (entries.size == 10) match(page(old.ref.slot, old.createdLocal, 100).entries) else null
        check(fresh != null && fresh.media == old.media && fresh.path == old.path && fresh.size == old.size &&
            fresh.modifiedUtc == old.modifiedUtc && fresh.createdUtc == old.createdUtc && fresh.materialId == old.materialId &&
            fresh.managementVersion == old.managementVersion) {
            "相机中的文件或存储卡已变化，请刷新后重新选择原片"
        }
        files[handle] = fresh
        return fresh
    }

}
