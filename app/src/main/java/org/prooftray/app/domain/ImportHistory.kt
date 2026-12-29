package org.prooftray.app.domain

internal fun isCameraSource(source: String): Boolean = source.isNotBlank() && source != "local" && !source.startsWith("document:")

/** Older catalogs record a removed candidate only by clearing inImportList. Its remote row still owns the preview. */
internal fun PhotoAsset.matchesImportCleanup(source: String?, ids: Set<String>?): Boolean {
    if ((source != null && source != sourceId) || (ids != null && id !in ids)) return false
    val hiddenCandidate = downloadState != DownloadState.DOWNLOADED && isCameraSource(sourceId) && derivedFromId == null && companionOfId == null
    return inImportList || hiddenCandidate
}

/** Clearing the ledger never changes local files/rows. Orphan queued candidates become remote once no imports are active. */
internal fun resetImportHistory(assets: List<PhotoAsset>, importsActive: Boolean): List<PhotoAsset> {
    check(!importsActive) { "请先完成或取消导入任务，再清除导入历史" }
    return assets.map { asset ->
        if (asset.downloadState == DownloadState.DOWNLOADED) asset
        else asset.copy(importedAtMillis = null, jpegCopyImportedAtMillis = null, jpeg8MpImportedAtMillis = null,
            downloadState = DownloadState.REMOTE)
    }
}
