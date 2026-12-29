package org.prooftray.app.camera

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.prooftray.app.data.AppSettingsRepository
import org.prooftray.app.data.PhotoRepository

/** The push subscription stays alive when the user starts or changes a difference import. */
internal class SonyAutomation(
    private val host: SonyTransferHost, private val settings: AppSettingsRepository, private val repository: PhotoRepository,
    private val report: (Boolean, String) -> Unit
) {
    private val selection = SonySelectionReceiver(host, repository, ::pushStatus)
    private val legacy = CameraObjectReceiver(host, settings, repository, ::differenceStatus)
    private var receiving = false
    private var lastDifference: String? = null

    private fun pushStatus(watching: Boolean, message: String) {
        report(watching || settings.state.value.sonyDifferenceEnabled, message)
    }

    private fun differenceStatus(watching: Boolean, message: String) {
        lastDifference = message
        if (!receiving && host.camera.value.sonyBatch == null) report(watching || settings.state.value.sonyTransferNotifications, message)
    }

    suspend fun run(session: CameraBrowseSession) = coroutineScope {
        lastDifference = null
        launch {
            combine(settings.state, host.camera) { options, camera ->
                options.sonyTransferNotifications to camera.sonySelectionOnce
            }.distinctUntilChanged().collectLatest { (enabled, once) ->
                if (once) {
                    var failure: String? = null
                    try {
                        receiving = true
                        selection.listen(session, once = true)
                    } catch (stop: CancellationException) { throw stop }
                    catch (error: Exception) { failure = error.message ?: "接收机身选片失败" }
                    finally {
                        receiving = false
                        host.finishSelection(session.generation, failure)
                    }
                } else if (enabled) {
                    monitorSession(host, session, ::pushStatus) { selection.listen(session) }
                } else {
                    val difference = settings.state.value.sonyDifferenceEnabled
                    report(difference, if (difference) lastDifference ?: "等待差量导入" else "自动导入未开启")
                }
            }
        }
        settings.state.map { options ->
            options.sonyOptions.takeIf { options.sonyDifferenceEnabled }?.let { WifiImportPolicy(it.differenceSize, it.formats) }
        }.distinctUntilChanged().collectLatest { policy ->
            if (policy == null) {
                lastDifference = null
                if (!settings.state.value.sonyTransferNotifications) differenceStatus(false, "自动导入未开启")
                else if (host.camera.value.sonyBatch == null) pushStatus(true, "等待机身选片发送")
                return@collectLatest
            }
            val owner = host.camera.value.activeCameraId ?: session.sourceId
            val changes = session.link.sony.changes { media -> settings.sonyCompletedThrough(owner, media) }
            if (changes == null) legacy.run(session, policy)
            else monitorSession(host, session, ::differenceStatus) { differences(session, owner, changes, policy) }
        }
    }

    private suspend fun differences(session: CameraBrowseSession, owner: String, changes: SonyCatalogChanges, policy: WifiImportPolicy) {
        val link = session.link
        val failed = hashSetOf<String>()
        val busy = CatalogRetry()
        val incomplete = CatalogRetry()
        var refreshProperties = false
        var refreshedAt = link.userRefresh
        while (link.connected) {
            currentCoroutineContext().ensureActive()
            if (refreshedAt != link.userRefresh) {
                failed.clear()
                incomplete.reset()
                refreshedAt = link.userRefresh
            }
            val observed = link.catalogSequence
            val revision = link.catalogRevision
            differenceStatus(true, "正在检查机身待补传的照片")
            val files = try {
                link.protocol.browse {
                    if (refreshProperties) {
                        refreshProperties = false
                        link.sony.recheckCatalog()
                    }
                    host.handles(session, changes)
                }
                busy.reset()
                changes.files
            } catch (error: Exception) {
                if (!retryableCatalogError(error)) throw error
                val timeout = busy.next()
                differenceStatus(true, if (timeout != null) "等待机身写卡，准备补查" else "存储卡尚未就绪，等待通知或手动刷新")
                link.awaitCatalogChange(observed, timeout)
                if (link.catalogSequence != observed) busy.reset()
                else refreshProperties = error is SonyCatalogNotReady
                continue
            }
            if (revision != link.catalogRevision) continue
            val selected = files.mapNotNull { file ->
                val photo = cameraPhoto(file.info(), file.ref.id, session) { null }
                photo?.takeIf { it.asset.format in policy.formats }?.let { file.media to it }
            }
            val history = repository.importedKeys()
            val pending = selected.map { it.second }.filter {
                it.asset.sizeBytes > 0 && it.asset.id !in failed && !policy.imported(it.asset, history)
            }.distinctBy { policy.key(it.asset) ?: it.asset.id }
            if (pending.isNotEmpty()) {
                differenceStatus(true, "正在接收索尼差量照片")
                // One snapshot, one batch. The queue releases the mode only after this whole set finishes.
                host.enqueueWifi(session, pending, policy.variant)
                val ids = pending.mapTo(hashSetOf()) { it.asset.id }
                val result = host.camera.first { camera ->
                    camera.generation != session.generation || !camera.connected || camera.tasks.none {
                        it.photo.asset.id in ids && it.variant == policy.variant &&
                            (it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.RUNNING)
                    }
                }
                if (result.generation != session.generation || !result.connected) return
            }
            if (!link.connected || revision != link.catalogRevision) continue
            val saved = repository.importedKeys()
            failed.clear()
            for ((media, card) in selected.groupBy({ it.first }, { it.second })) {
                // An unfinished RAW can share its timestamp with a JPEG that was already transferred.
                val missing = card.filter { it.asset.sizeBytes == 0L || !policy.imported(it.asset, saved) }
                missing.filter { it.asset.sizeBytes > 0 }.mapTo(failed) { it.asset.id }
                val firstFailure = missing.minOfOrNull { it.asset.capturedAtMillis ?: Long.MIN_VALUE } ?: Long.MAX_VALUE
                card.mapNotNull { it.asset.capturedAtMillis }.lastOrNull { it < firstFailure }?.let {
                    settings.completeSonyDifference(owner, media, it)
                }
            }
            if (selected.any { it.second.asset.sizeBytes == 0L }) {
                val wait = incomplete.next()
                differenceStatus(true, if (wait == null) "机身仍在写入照片，等待通知或刷新" else "等待机身写完照片后补查")
                link.awaitCatalogChange(observed, wait)
            } else {
                incomplete.reset()
                differenceStatus(true, if (failed.isEmpty()) "差量导入已完成，等待机身通知" else "部分照片尚未保存，可刷新目录或重试")
                link.awaitCatalogChange(observed, null)
            }
        }
    }
}
