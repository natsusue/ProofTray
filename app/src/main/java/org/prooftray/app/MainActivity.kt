package org.prooftray.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.prooftray.app.ui.LibraryActions
import org.prooftray.app.ui.LibraryScreen
import org.prooftray.app.ui.TaskQueueActions
import org.prooftray.app.ui.TransferScreenActions
import org.prooftray.app.domain.ExportDestination
import org.prooftray.app.domain.photoMimeType
import org.prooftray.app.domain.ExportOptions
import org.prooftray.app.domain.AutoDownloadKind
import org.prooftray.app.camera.CameraLocationService

class MainActivity : ComponentActivity() {
    private val model: LibraryViewModel by viewModels()
    private var handledLaunchId: String? = null
    private var pendingLaunch by mutableStateOf<AppLaunch?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.appLaunch()?.let { pendingLaunch = it }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("handledLaunchId", handledLaunchId)
        pendingLaunch?.let {
            outState.putString("pendingTarget", it.target.name)
            outState.putString("pendingTargetId", it.id)
            outState.putString("pendingPhotoId", it.photoId)
        }
    }

    override fun onStart() {
        super.onStart()
        model.camera.setAppVisible(true)
        ImportFeedback.enter(this, model)
    }

    override fun onStop() {
        if (!isChangingConfigurations) model.camera.setAppVisible(false)
        ImportFeedback.leave(model)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        model.camera.restoreVisibleStandby()
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handledLaunchId = savedInstanceState?.getString("handledLaunchId")
        pendingLaunch = savedInstanceState?.let { saved ->
            AppTarget.entries.find { it.name == saved.getString("pendingTarget") }?.let {
                AppLaunch(it, saved.getString("pendingTargetId") ?: it.name, saved.getString("pendingPhotoId"))
            }
        } ?: intent.appLaunch()?.takeUnless { it.id == handledLaunchId }
        enableEdgeToEdge()
        setContent {
            val state by model.state.collectAsStateWithLifecycle()
            val sharePicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { model.finishShareHandoff() }
            LaunchedEffect(state.shareFiles) {
                if (state.shareFiles.isNotEmpty()) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    val files = model.takeShareFiles()
                    if (files.isNotEmpty()) openShareSheet(files) { sharePicker.launch(it) }
                }
            }
            val access = rememberCameraAccess(model)
            val deletePhotos = rememberPhotoDeletion(model)
            val editInSystem = rememberSystemEditor(model)
            val exportPreset = rememberPresetExport(model)
            fun startLocationSync() {
                try {
                    model.setLocationSync(true)
                    CameraLocationService.startFromForeground(this@MainActivity)
                } catch (error: Exception) {
                    model.setLocationSync(false)
                    model.showError("无法启动位置同步：${error.message}")
                }
            }
            val locationPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) startLocationSync()
                else model.showError("位置同步需要精确位置授权；未启动定位。", needsSettings = true)
            }
            val colorPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> model.importColor(uris) }
            val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
                model.importPhotos(uris)
            }
            val exportPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                model.exportTo(uri, fromPicker = true)
            }
            fun startExport(options: ExportOptions, directory: String?) {
                if (options.destination == ExportDestination.SHARE) model.exportForSharing()
                else if (options.destination == ExportDestination.GALLERY) model.exportToGallery()
                else if (directory != null) model.exportTo(Uri.parse(directory))
                else exportPicker.launch(null)
            }
            LibraryScreen(
                state,
                LibraryActions(
                    onImport = { importPicker.launch(arrayOf("*/*")) },
                    onFilterChange = model.browser::setFilter,
                    onSaveFilter = model::saveFilter,
                    onDeleteSavedFilter = model::deleteSavedFilter,
                    onToggleSelection = model.browser::toggleSelection,
                    onSelectRange = model.browser::selectRange,
                    onSelectVisible = model.browser::selectVisible,
                    onClearSelection = model.browser::clearSelection,
                    onGroupSelection = model::groupSelection,
                    onUngroupSelection = model::ungroupSelection,
                    onSetCollapseStacks = model.browser::setCollapseStacks,
                    onSetRating = model::setRating,
                    onSetPickState = model::setPickState,
                    onResolveImportedPhoto = model::resolveImportedPhoto,
                    onViewerOrder = model::setViewerOrder, onViewerAutoAdvance = model::setViewerAutoAdvance,
                    onReadPhotoMetadata = model::refreshCaptureMetadata,
                    onRatePhoto = { id, rating, applied -> model.setRating(rating, setOf(id), applied) },
                    onPickPhoto = { id, pick, applied -> model.setPickState(pick, setOf(id), applied) },
                    onEditTags = model::editTags,
                    onRefreshExportDirectory = model::refreshExportDirectory,
                    onCheckExportDirectory = model::checkExportDirectory,
                    onCancelShare = model::cancelShare,
                    onExportPhotos = { ids, options, directory -> if (model.prepareExport(options, ids)) startExport(options, directory) },
                    transfers = TransferScreenActions(
                        downloads = TaskQueueActions(model.camera::pause, model.camera::retry, model.camera::cancel,
                            model::clearDownloadHistory, model.camera::retryAll),
                        exports = TaskQueueActions(model::pauseExports, model::retryTask, model::cancelTask, model::clearExportHistory),
                        onOpenOutput = { openOutput(Uri.parse(it), model) }),
                    onShowNotice = { model.showNotice(it) }, onConsumeNotice = model::consumeNotice, onUndoEdit = model::undoPhotoEdit,
                    onDismissError = model::dismissError,
                    onConnectCamera = { config ->
                        val station = config.station(state.cameraEndpoints)
                        access.withPermissions(config.needsSonyControl(state.settings.sonySelected, station), wifi = true) {
                            access.withPhoneWifi { model.camera.connect(config) }
                        }
                    },
                    onDisconnectCamera = model::disconnectCamera,
                    onDisconnectWifi = model.camera::disconnectWifiSession,
                    onRetryConnection = {
                        if (state.camera.pairingTarget != null) access.withPermissions(true, scanning = true, action = model.camera::retryConnection)
                        else {
                            val bluetooth = state.camera.bluetoothAssisted
                            access.withPermissions(bluetooth, scanning = bluetooth, wifi = true) {
                                access.withPhoneWifi { model.camera.retryConnection() }
                            }
                        }
                    },
                    onRefreshCamera = model.camera::refresh,
                    onRefreshDiagnostics = model.camera::refreshDiagnostics,
                    onDiscoverCamera = { access.withPermissions(false) { model.camera.discoverSta() } },
                    onOpenWifi = access::openWifiPanel,
                    onScanBle = { access.withPermissions(true, scanning = true) { model.camera.scanBle() } },
                    onConnectBle = { camera -> access.withPermissions(true, scanning = true) { model.camera.connectBle(camera) } },
                    onDiscoverClassic = { access.withPermissions(true, scanning = true) { model.camera.discoverClassic() } },
                    onStopBleScan = model.camera::stopBleScan,
                    onSelectCamera = model::selectCamera,
                    onRemoveCamera = model::removeCamera,
                    onRenameCamera = model::renameCamera,
                    onRepairSelectedCamera = { access.withPermissions(true, scanning = true) { model.camera.repairSelectedCamera() } },
                    onWakeWifi = { access.switchToCameraWifi() },
                    onSonyReceive = { if (!model.camera.receiveSonyInSession()) access.switchToCameraWifi(receiveSelection = true) },
                    onCancelSonyBatch = model.camera::cancelSonyBatch,
                    onResumeSonyBatch = model.camera::resumeSonyBatch,
                    onSwitchToBluetooth = { access.withPermissions(true, scanning = true) { model.camera.switchToNikonBluetooth() } },
                    onDownloadSelection = model::downloadSelection,
                    onDownloadPhoto = model::downloadPhoto,
                    onRequestPreview = model.camera::requestPreview,
                    onInspectPhoto = model.camera::inspectPhoto,
                    onPreviewGeometry = model::updatePreviewGeometry,
                    onSetCollection = model.browser::setCollection,
                    onSetLibrarySection = model.browser::setLibrarySection,
                    onPromoteExports = model::promoteExports,
                    onSetImportVisibility = model.browser::setImportVisibility,
                    onSetOfflinePreviews = model.browser::setOfflinePreviews,
                    onSetBatchSize = model.camera::setCatalogBatchSize,
                    onLoadMoreCamera = model.camera::loadMore,
                    onAutoLoadMoreCamera = model.camera::autoLoadMore,
                    onStopCatalogRead = model.camera::stopCatalogRead,
                    onJumpToDay = model.camera::jumpToDay,
                    onClearImportList = model::clearImportList,
                    onClearImportHistory = model::clearImportHistory,
                    onRemoveFromImport = model::removeFromImport,
                    onRemoveFromLibrary = model::removeFromLibrary,
                    onDeletePhotos = deletePhotos,
                    onBeginRegistration = model.camera::beginRegistration,
                    onAnswerCameraPrompt = model.camera::answerCameraPrompt,
                    onSetSonyImports = { id, value ->
                        val before = state.settings.sonyOptions
                        if ((value.notifications && !before.notifications) || (value.difference && !before.difference)) {
                            access.withPermissions(bluetooth = true, scanning = true, wifi = true, notify = true) {
                                model.setSonyImports(id, value)
                            }
                        } else model.setSonyImports(id, value)
                    },
                    onSetAutoDownload = { enabled ->
                        if (enabled) {
                            val bluetooth = state.settings.sonySelected || state.settings.autoKind == AutoDownloadKind.CAMERA_JPEG
                            access.withPermissions(bluetooth, scanning = true, wifi = !bluetooth || state.settings.sonySelected, notify = true) {
                                model.setAutoDownload(true)
                            }
                        } else model.setAutoDownload(false)
                    },
                    onSetAutoKind = { kind ->
                        if (kind != state.settings.autoKind && state.settings.autoDownload) {
                            val bluetooth = state.settings.sonySelected || kind == AutoDownloadKind.CAMERA_JPEG
                            access.withPermissions(bluetooth, scanning = true, wifi = !bluetooth || state.settings.sonySelected, notify = true) {
                                model.setAutoKind(kind); model.camera.resumeAutomaticDownloads()
                            }
                        } else model.setAutoKind(kind)
                    },
                    onSetManualVariant = model::setManualVariant,
                    onSetNikonAuto8Mp = model::setNikonAuto8Mp,
                    onSetKeepCameraWifi = model::setKeepCameraWifi,
                    onSetNikonHotspotImport = model::setNikonHotspotImport,
                    onSetNikonStationLocation = model::setNikonStationLocation,
                    onSetPowerProfile = model::setPowerProfile,
                    onSetLocationSync = { enabled ->
                        if (!enabled) { model.setLocationSync(false); CameraLocationService.stop(this@MainActivity) }
                        else access.withPermissions(state.settings.sonySelected, wifi = false, notify = !state.settings.locationSync) {
                            if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) startLocationSync()
                            else locationPermissions.launch(
                                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                        }
                    },
                    onRefreshPairedDevices = { access.withPermissions(true) { model.refreshPairedDevices() } },
                    onChooseControlDevice = model::chooseControlDevice,
                    onChooseTransferDevice = model::chooseTransferDevice,
                    onSetBluetoothRole = model::setBluetoothRole,
                    onDisconnectControl = model.camera::disconnectControl,
                    onCheckWmuTransfers = model.camera::checkWmuTransfers,
                    onCheckBluetoothTransfers = { access.withPermissions(true, scanning = true) { model.camera.checkBluetoothTransfers() } },
                    onOpenBluetoothSettings = {
                        runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                            .onFailure { model.showError("无法直接打开蓝牙设置，请从手机设置中进入蓝牙设备列表") }
                    },
                    onOpenAppSettings = { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) },
                    onImportColor = { colorPicker.launch(arrayOf("*/*")) },
                    onSetLutDefault = model::setLutDefault,
                    onRenameLut = model::renameLut,
                    onSetLutRemoved = model::setLutRemoved,
                    onDeleteLut = model::deleteLut,
                    onDeleteColorPreset = model::deleteColorPreset,
                    onCommitEdit = model::commitEdit,
                    onSetEditor = model::setEditor,
                    onSetPairingTimeSync = model::setPairingTimeSync,
                    onSetRequestedTimeSync = model::setRequestedTimeSync,
                    onSetTagEditIds = model::setTagEditIds, onSetDeleteIds = model::setDeleteIds,
                    onSetExportSelection = model::setExportSelection,
                    onDeleteFrameTemplate = model::deleteFrameTemplate,
                    onSaveColorPreset = model::saveColorPreset,
                    onExportColorPreset = exportPreset,
                    onOpenColorSource = { url ->
                        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                        catch (_: ActivityNotFoundException) { model.showError("没有找到可以打开网页的浏览器。") }
                    },
                    onSystemEdit = {
                        val selected = state.assets.filter { it.id in state.selectedIds }
                        if (selected.size == 1) editInSystem(selected.single()) else model.showNotice("系统编辑目前一次处理一张照片。")
                    }
                ), launch = pendingLaunch, onLaunchHandled = { id ->
                    if (pendingLaunch?.id == id) { handledLaunchId = id; pendingLaunch = null }
                }
            )
        }
    }

    private fun openShareSheet(files: List<String>, launch: (Intent) -> Unit) {
        try {
            val uris = files.mapTo(ArrayList()) { Uri.parse(it) }
            val types = uris.map { uri ->
                photoMimeType(uri.lastPathSegment.orEmpty()) ?: contentResolver.getType(uri) ?: "application/octet-stream"
            }.distinct()
            val mime = types.singleOrNull() ?: if (types.all { it.startsWith("image/") }) "image/*" else "*/*"
            val send = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
                type = mime
                if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris.first()) else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                clipData = ClipData.newRawUri("导出照片", uris.first()).also { clip -> uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) } }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            launch(Intent.createChooser(send, "分享 ${uris.size} 张照片"))
        } catch (error: Exception) {
            model.finishShareHandoff(discard = true)
            model.showError("无法打开分享面板：${error.message ?: "没有可用的接收应用"}")
        }
    }

    private fun openOutput(uri: Uri, model: LibraryViewModel) {
        lifecycleScope.launch {
            try {
                val mime = withContext(Dispatchers.IO) { contentResolver.getType(uri) ?: "application/octet-stream" }
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    clipData = ClipData.newRawUri("导出文件", uri)
                }
                startActivity(Intent.createChooser(intent, "打开导出文件"))
            } catch (_: ActivityNotFoundException) {
                model.showError("未找到可以打开这种文件格式的应用。")
            } catch (error: SecurityException) {
                model.showError("无法访问导出文件：${error.message}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                model.showError("无法打开导出文件：${error.message ?: "文件提供方暂不可用"}")
            }
        }
    }
}
