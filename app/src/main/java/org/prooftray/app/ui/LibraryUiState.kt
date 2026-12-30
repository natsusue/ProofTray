package org.prooftray.app.ui

import org.prooftray.app.domain.CatalogResult
import org.prooftray.app.domain.ExportOptions
import org.prooftray.app.domain.ExportTask
import org.prooftray.app.domain.FilterSpec
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PickState
import org.prooftray.app.domain.SavedFilter
import org.prooftray.app.domain.ColorLookSettings
import org.prooftray.app.domain.FrameTemplate
import org.prooftray.app.domain.LutUsage
import org.prooftray.app.domain.ColorPreset
import org.prooftray.app.domain.LutAsset
import org.prooftray.app.domain.PhotoBrowserState
import org.prooftray.app.domain.PhotoCollection
import org.prooftray.app.domain.LibrarySection
import org.prooftray.app.domain.ImportVisibility
import org.prooftray.app.camera.BleCamera
import org.prooftray.app.camera.BleState
import org.prooftray.app.camera.CameraConnection
import org.prooftray.app.camera.CameraEndpoint
import org.prooftray.app.camera.CameraState
import org.prooftray.app.camera.manualImportChoice
import org.prooftray.app.camera.CameraCaptureDay
import org.prooftray.app.camera.AutoDownloadState
import org.prooftray.app.camera.LocationSyncState
import org.prooftray.app.domain.AppSettings
import org.prooftray.app.domain.PowerProfile
import org.prooftray.app.domain.BluetoothRole
import org.prooftray.app.domain.AutoDownloadKind
import org.prooftray.app.domain.SonyImportOptions
import org.prooftray.app.domain.DownloadVariant

enum class UiNoticeAction { VIEW_IMPORTS, VIEW_EXPORTS, VIEW_PHOTOS, UNDO_EDIT, VIEW_LOCATION }
data class UiNotice(
    val id: String, val message: String, val actionLabel: String? = null, val action: UiNoticeAction? = null, val photoId: String? = null,
    val queueExpiresAt: Long? = null
) {
    internal val targetsTasks: Boolean get() = action == UiNoticeAction.VIEW_IMPORTS || action == UiNoticeAction.VIEW_EXPORTS

    internal fun queueTimeLeft(now: Long, onTasks: Boolean): Long? =
        queueExpiresAt?.let { if (onTasks && targetsTasks) 0L else (it - now).coerceAtLeast(0L) }

    internal fun displayTimeoutMillis(now: Long, onTasks: Boolean): Long =
        queueTimeLeft(now, onTasks) ?: when (action) {
            null -> 1500L
            UiNoticeAction.UNDO_EDIT -> 4000L
            UiNoticeAction.VIEW_LOCATION -> 2500L
            else -> 2000L
        }
}

internal fun List<UiNotice>.withQueueConfirmation(notice: UiNotice) = filterNot { it.queueExpiresAt != null && it.targetsTasks } + notice
internal fun List<UiNotice>.withLocationNotice(notice: UiNotice) = filterNot { it.action == UiNoticeAction.VIEW_LOCATION } + notice

data class ExportDirectoryInfo(val address: String, val displayName: String?)

data class LibraryUiState(
    val assets: List<PhotoAsset> = emptyList(),
    val catalog: CatalogResult = CatalogResult(emptyList(), 0, 0),
    val browser: PhotoBrowserState = PhotoBrowserState(),
    val savedFilters: List<SavedFilter> = emptyList(),
    val selectedIds: Set<String> = emptySet(),
    val collapseStacks: Boolean = true,
    val tasks: List<ExportTask> = emptyList(),
    val isLoading: Boolean = false,
    val notices: List<UiNotice> = emptyList(),
    val errorMessage: String? = null,
    val errorNeedsSettings: Boolean = false,
    val importHistoryCount: Long = 0, val clearingImportHistory: Boolean = false,
    val exportPaused: Boolean = false,
    val camera: CameraState = CameraState(), val sessionImportVariant: DownloadVariant? = null,
    val ble: BleState = BleState(),
    val cameraEndpoints: List<CameraEndpoint> = emptyList(),
    val look: ColorLookSettings = ColorLookSettings(),
    val frame: FrameTemplate? = null,
    val sessionPhotoIds: Set<String> = emptySet(),
    val editor: PhotoEditorState? = null,
    val viewerIds: List<String> = emptyList(),
    val shareProgress: String? = null, val shareFiles: List<String> = emptyList(),
    val exportIds: List<String>? = null,
    val tagEditIds: Set<String>? = null, val deleteIds: Set<String>? = null,
    val exportDirectory: ExportDirectoryInfo? = null,
    val deletedFrameTemplateIds: Set<String> = emptySet(),
    val luts: List<LutAsset> = emptyList(),
    val removedLuts: List<LutAsset> = emptyList(),
    val colorPresets: List<ColorPreset> = emptyList(),
    val colorBusy: Boolean = false,
    val colorImportRevision: Long = 0, val importedLookKey: String? = null,
    val settings: AppSettings = AppSettings(), val automatic: AutoDownloadState = AutoDownloadState(),
    val location: LocationSyncState = LocationSyncState(), val pairedDevices: List<BleCamera> = emptyList()
) {
    val filter: FilterSpec get() = browser.filter
    internal val manualImport get() = camera.manualImportChoice(settings, sessionImportVariant)

    internal fun withEditSession(look: ColorLookSettings, frame: FrameTemplate?, ids: Set<String> = sessionPhotoIds) =
        copy(look = look, frame = frame, sessionPhotoIds = if (look.isIdentity && frame == null) emptySet() else ids)

    fun finishColorImport(firstImportedId: String?): LibraryUiState {
        val key = luts.firstOrNull { it.id == firstImportedId && it.defaultUsage.unavailableReason == null }?.look()?.lutKey
            ?: colorPresets.firstOrNull { it.id == firstImportedId && it.look.usage.unavailableReason == null }?.let { "preset:${it.id}" }
        return copy(colorBusy = false, colorImportRevision = colorImportRevision + 1, importedLookKey = key)
    }
}

data class LibraryActions(
    val onImport: () -> Unit,
    val onFilterChange: (FilterSpec) -> Unit,
    val onSaveFilter: (String) -> Unit,
    val onDeleteSavedFilter: (String) -> Unit,
    val onToggleSelection: (String) -> Unit,
    val onSelectRange: (String, String) -> Int,
    val onSelectVisible: () -> Unit,
    val onClearSelection: () -> Unit,
    val onGroupSelection: () -> Unit,
    val onUngroupSelection: () -> Unit,
    val onSetCollapseStacks: (Boolean) -> Unit,
    val onSetRating: (Int) -> Unit,
    val onSetPickState: (PickState) -> Unit,
    val onResolveImportedPhoto: suspend (String) -> Boolean,
    val onViewerOrder: (List<String>) -> Unit,
    val onReadPhotoMetadata: (PhotoAsset) -> Unit,
    val onViewerAutoAdvance: (Boolean) -> Unit,
    val onRatePhoto: (String, Int, () -> Unit) -> Unit,
    val onPickPhoto: (String, PickState, () -> Unit) -> Unit,
    val onEditTags: (ids: Set<String>, add: Set<String>, remove: Set<String>) -> Unit,
    val onCancelShare: () -> Unit,
    val onExportPhotos: (Set<String>, ExportOptions, String?) -> Unit,
    val onRefreshExportDirectory: suspend () -> Unit,
    val onCheckExportDirectory: (String) -> Boolean,
    val transfers: TransferScreenActions,
    val onShowNotice: (String) -> Unit,
    val onConsumeNotice: (String) -> Unit,
    val onUndoEdit: (String) -> Unit,
    val onDismissError: () -> Unit,
    val onConnectCamera: (CameraConnection) -> Unit,
    val onDisconnectCamera: () -> Unit,
    val onDisconnectWifi: () -> Unit,
    val onRetryConnection: () -> Unit,
    val onRefreshCamera: () -> Unit,
    val onRefreshDiagnostics: () -> Unit,
    val onDiscoverCamera: () -> Unit,
    val onOpenWifi: () -> Unit,
    val onScanBle: () -> Unit,
    val onStopBleScan: () -> Unit,
    val onConnectBle: (BleCamera) -> Unit,
    val onSelectCamera: (String) -> Unit,
    val onRemoveCamera: (String) -> Unit,
    val onRenameCamera: (String, String) -> Unit,
    val onRepairSelectedCamera: () -> Unit,
    val onDiscoverClassic: () -> Unit,
    val onWakeWifi: () -> Unit,
    val onSonyReceive: () -> Unit,
    val onCancelSonyBatch: (Int, Int) -> Unit,
    val onResumeSonyBatch: (Int, String) -> Unit,
    val onSwitchToBluetooth: () -> Unit,
    val onDownloadSelection: () -> Unit,
    val onDownloadPhoto: (String) -> Unit,
    val onRequestPreview: (String, Boolean) -> (() -> Unit),
    val onInspectPhoto: suspend (PhotoAsset, Int, suspend (String) -> Unit) -> Unit,
    val onPreviewGeometry: (PhotoAsset) -> Unit,
    val onSetCollection: (PhotoCollection) -> Unit,
    val onSetLibrarySection: (LibrarySection, String?) -> Unit,
    val onPromoteExports: (Set<String>) -> Unit,
    val onSetImportVisibility: (ImportVisibility) -> Unit,
    val onSetOfflinePreviews: (Boolean) -> Unit,
    val onSetBatchSize: (Int?) -> Unit,
    val onLoadMoreCamera: () -> Unit,
    val onAutoLoadMoreCamera: (Long) -> Unit,
    val onStopCatalogRead: () -> Unit,
    val onJumpToDay: (CameraCaptureDay) -> Unit,
    val onClearImportList: () -> Unit,
    val onClearImportHistory: () -> Unit,
    val onRemoveFromImport: () -> Unit,
    val onRemoveFromLibrary: (Boolean) -> Unit,
    val onDeletePhotos: (List<PhotoAsset>) -> Unit,
    val onBeginRegistration: () -> Unit,
    val onAnswerCameraPrompt: (String, Boolean, Boolean) -> Unit,
    val onSystemEdit: () -> Unit,
    val onImportColor: () -> Unit,
    val onSetLutDefault: (String, LutUsage) -> Unit,
    val onRenameLut: (String, String) -> Unit,
    val onSetLutRemoved: (String, Boolean) -> Unit,
    val onDeleteLut: (String, Set<String>) -> Unit,
    val onDeleteColorPreset: (String) -> Unit,
    val onCommitEdit: (ColorLookSettings, FrameTemplate?, Set<String>) -> Unit,
    val onSetEditor: (PhotoEditorState?) -> Unit,
    val onSetTagEditIds: (Set<String>?) -> Unit,
    val onSetDeleteIds: (Set<String>?) -> Unit,
    val onSetExportSelection: (List<String>?) -> Unit,
    val onDeleteFrameTemplate: (String) -> Unit,
    val onSaveColorPreset: (String, ColorLookSettings) -> Unit,
    val onExportColorPreset: (ColorPreset) -> Unit,
    val onOpenColorSource: (String) -> Unit,
    val onSetSonyImports: (String, SonyImportOptions) -> Unit,
    val onSetAutoDownload: (Boolean) -> Unit,
    val onSetAutoKind: (AutoDownloadKind) -> Unit,
    val onSetNikonAuto8Mp: (Boolean) -> Unit,
    val onSetKeepCameraWifi: (Boolean) -> Unit,
    val onSetNikonHotspotImport: (Boolean) -> Unit,
    val onSetManualVariant: (DownloadVariant) -> Unit,
    val onSetPowerProfile: (PowerProfile) -> Unit,
    val onSetLocationSync: (Boolean) -> Unit,
    val onSetNikonStationLocation: (Boolean) -> Unit,
    val onSetPairingTimeSync: (Boolean) -> Unit,
    val onSetRequestedTimeSync: (Boolean) -> Unit,
    val onRefreshPairedDevices: () -> Unit,
    val onChooseControlDevice: (String) -> Unit,
    val onChooseTransferDevice: (String) -> Unit,
    val onSetBluetoothRole: (BluetoothRole) -> Unit,
    val onDisconnectControl: () -> Unit,
    val onCheckBluetoothTransfers: () -> Unit,
    val onCheckWmuTransfers: (Int) -> Unit,
    val onOpenBluetoothSettings: () -> Unit,
    val onOpenAppSettings: () -> Unit
)
