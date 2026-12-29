package org.prooftray.app.camera

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.domain.AppSettings
import org.prooftray.app.domain.AutoDownloadKind
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.NewObjectTracker
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.jpegRepresentationKey
import org.prooftray.app.domain.representationKey

internal fun AppSettings.originalWifiPolicy(): WifiImportPolicy? {
    if (!automaticEnabled) return null
    val formats = when (autoKind) {
        AutoDownloadKind.RAW -> setOf(MediaFormat.RAW)
        AutoDownloadKind.JPEG -> setOf(MediaFormat.JPEG)
        AutoDownloadKind.BOTH -> setOf(MediaFormat.JPEG, MediaFormat.RAW)
        else -> return null
    }
    return WifiImportPolicy(DownloadVariant.ORIGINAL, formats)
}

internal data class WifiImportPolicy(val variant: DownloadVariant, val formats: Set<MediaFormat>) {
    fun key(asset: PhotoAsset): String? =
        if (variant == DownloadVariant.ORIGINAL) asset.cameraFileKey else jpegRepresentationKey(asset, variant)

    fun imported(asset: PhotoAsset, history: Set<String>) = key(asset) in history ||
        asset.cameraContentKey?.let { representationKey(it, variant) in history } == true
}

/** Standard PTP event enumeration. The protocol owner specifies which events carry complete handle deltas. */
internal class CameraObjectReceiver(
    private val host: AutomaticTransferHost, private val repository: PhotoRepository, private val report: (Boolean, String) -> Unit,
    private val incrementalEvents: Boolean = false, private val retryable: (Exception) -> Boolean = Exception::busyBeforeData,
    private val pollInterval: () -> Long? = { null }
) {
    suspend fun run(session: CameraBrowseSession, policy: WifiImportPolicy) {
        val link = session.link
        val tracker = NewObjectTracker()
        link.captureObjectEvents = true
        try {
            monitorSession(host, session, report) { watchObjects(session, policy, tracker) }
        } finally {
            link.captureObjectEvents = false
            link.catalogInbox.reset(reload = false)
        }
    }

    private suspend fun watchObjects(session: CameraBrowseSession, policy: WifiImportPolicy, tracker: NewObjectTracker) {
        val link = session.link
        val attempts = mutableMapOf<Long, CatalogRetry>()
        val degraded = CatalogRetry()
        val reconnect = CatalogRetry()
        var lastRefresh = link.userRefresh
        val busy = CatalogRetry()
        var observed = link.catalogSequence
        var revision = link.catalogRevision
        var initial = true
        var retryFile: Long? = null
        var addedDuringRead = false
        val pollMillis = pollInterval()
        report(true, "正在确认已有照片，保留本次连接后到达的新拍通知")
        while (link.connected) {
            currentCoroutineContext().ensureActive()
            var fallback = false
            if (!link.protocol.catalogDegraded || link.userRefresh != lastRefresh) {
                degraded.reset()
                reconnect.reset()
                lastRefresh = link.userRefresh
            }
            if (!initial && (retryFile != null || !tracker.hasPending) && observed == link.catalogSequence) {
                val timeout = when {
                    retryFile != null -> retryFile
                    link.protocol.catalogDegraded -> degraded.next()
                    else -> pollMillis
                }
                if (timeout == null && link.protocol.catalogDegraded) {
                    val caller = currentCoroutineContext()
                    fun idle(camera: CameraState, tasks: List<TransferTask>) = !camera.busy && !camera.paused && tasks.none {
                        it.channel == DownloadChannel.WIFI && it.status == DownloadStatus.RUNNING
                    }
                    combine(host.camera, host.transfers) { camera, tasks ->
                        camera.generation != session.generation || !camera.connected || camera.connecting || idle(camera, tasks)
                    }.first { it }
                    if (host.wifiSession()?.link !== link) return
                    report(true, "正在恢复机身事件通道")
                    if (link.protocol.restoreEvents {
                        caller.isActive && idle(host.camera.value, host.transfers.value) && host.wifiSession()?.link === link
                    }) {
                        degraded.reset()
                        reconnect.reset()
                        continue
                    }
                    if (link.protocol.catalogDegraded) {
                        val wait = reconnect.next()
                        if (wait != null) {
                            report(true, "机身事件通道暂不可用，空闲时重新连接")
                            link.awaitCatalogChange(observed, wait)
                            continue
                        }
                        report(false, "机身事件通道不可用，可继续手动导入，请刷新目录或重新连接")
                    }
                }
                link.awaitCatalogChange(observed, timeout)
                fallback = retryFile == null && observed == link.catalogSequence
            }
            retryFile = null
            if (!link.connected) return
            val capacity = awaitWifiCapacity(session)
            if (capacity == 0) return
            if (initial || fallback || link.catalogSequence != observed || revision != link.catalogRevision) {
                if (!initial && !fallback) delay(350)
                val before = link.catalogRevision
                observed = link.catalogSequence
                val delta = link.catalogInbox.drain()
                val enumerate = initial || fallback || revision != before || delta.enumerate || !incrementalEvents
                var includeKnown = initial || addedDuringRead
                if (enumerate) {
                    while (link.connected) {
                        val sequence = link.catalogSequence
                        val card = link.catalogRevision
                        val snapshot = try { link.protocol.browse { host.handles(session) } }
                        catch (error: Exception) {
                            if (!retryable(error)) throw error
                            val delayMillis = busy.next()
                            report(true, if (delayMillis != null) "机身正在写卡，准备复核目录" else "机身目录仍忙，等待通知或手动刷新")
                            link.awaitCatalogChange(sequence, delayMillis)
                            if (link.catalogSequence != sequence) busy.reset()
                            continue
                        }
                        if (card != link.catalogRevision) continue
                        busy.reset()
                        revision = card
                        tracker.observe(snapshot.handles, snapshot.revision)
                        if (tracker.baselineReset) { attempts.clear(); includeKnown = true }
                        initial = false
                        break
                    }
                }
                if (!link.connected) return
                if (before == revision && revision == link.catalogRevision) {
                    delta.removed.forEach { tracker.removed(it); attempts.remove(it) }
                    delta.added.forEach { tracker.added(it, duringBaseline = includeKnown) }
                }
                addedDuringRead = enumerate && link.catalogSequence != observed
            }
            if (revision != link.catalogRevision || host.camera.value.paused) continue
            if (!tracker.hasPending) {
                report(true, "等待本次连接后新拍的照片")
                continue
            }
            val history = repository.importedKeys()
            val batch = mutableListOf<RemotePhoto>()
            fun awaitFile(handle: Long) {
                val wait = attempts.getOrPut(handle) { CatalogRetry() }.next()
                if (wait == null) {
                    tracker.removed(handle)
                    attempts.remove(handle)
                    report(true, "机身尚未提供新照片信息，下次刷新时重新检查")
                } else retryFile = minOf(retryFile ?: wait, wait)
            }
            for (handle in tracker.nextBatch(minOf(10, capacity))) {
                if (revision != link.catalogRevision || host.camera.value.paused) break
                val photo = try { link.protocol.browse { host.photo(session, handle) } }
                catch (error: PtpResponseException) {
                    if (error.receivedBytes > 0 || error.response !in setOf(0x2019, 0x2013, 0x2009)) throw error
                    awaitFile(handle)
                    continue
                }
                if (photo != null && photo.asset.sizeBytes == 0L) { awaitFile(handle); continue }
                attempts.remove(handle)
                if (photo != null && photo.asset.sizeBytes > 0 && photo.asset.format in policy.formats &&
                    !policy.imported(photo.asset, history)) batch += photo
                else tracker.acknowledge(handle)
            }
            if (revision != link.catalogRevision || host.camera.value.paused) continue
            if (batch.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val added = host.enqueueWifi(session, batch, policy.variant)
                batch.forEach { tracker.acknowledge(it.handle) }
                report(true, if (added > 0) "新增 $added 项已加入导入队列" else "照片已有对应任务，等待新拍摄")
            } else if (retryFile != null) report(true, "相机正在写入新照片，稍后重试")
        }
    }

    private suspend fun awaitWifiCapacity(session: CameraBrowseSession): Int {
        fun remaining(tasks: List<TransferTask>) = 100 - tasks.count {
            it.owner.sourceId == session.sourceId && (it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.RUNNING)
        }
        if (host.camera.value.paused) report(true, "自动导入已暂停")
        else if (remaining(host.transfers.value) <= 0) report(true, "已有 100 项待处理，等待队列腾出空间")
        return combine(host.camera, host.transfers) { camera, tasks ->
            when {
                camera.generation != session.generation || !camera.connected || camera.connecting || !session.link.connected -> 0
                camera.paused -> null
                else -> remaining(tasks).takeIf { it > 0 }
            }
        }.filterNotNull().first()
    }
}
