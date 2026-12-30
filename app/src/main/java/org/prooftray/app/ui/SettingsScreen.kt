package org.prooftray.app.ui

import android.Manifest
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.prooftray.app.R
import org.prooftray.app.camera.BleCamera
import org.prooftray.app.camera.CatalogBatchSize
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.LocationSyncPhase
import org.prooftray.app.camera.LocationSyncState
import org.prooftray.app.camera.importHistoryBlockReason
import org.prooftray.app.domain.BluetoothRole
import org.prooftray.app.domain.PowerProfile
import org.prooftray.app.domain.AutoDownloadKind
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class SettingsSection(val title: String, val glyph: AppGlyph) {
    DEVICES("相机设备", AppGlyph.CAMERA), AUTO("自动导入", AppGlyph.REFRESH), IMPORT("导入", AppGlyph.DOWNLOAD),
    LOCATION("位置同步", AppGlyph.LOCATION), POWER("功耗与响应", AppGlyph.BATTERY)
}

@Composable
internal fun SettingsScreen(
    state: LibraryUiState, actions: LibraryActions, onCamera: (CameraPanel?) -> Unit, onAbout: () -> Unit, onManage: () -> Unit,
    openLocation: Boolean, onLocationOpened: () -> Unit
) {
    var section by rememberSaveable { mutableStateOf<SettingsSection?>(null) }
    LaunchedEffect(openLocation) {
        if (openLocation) { section = SettingsSection.LOCATION; onLocationOpened() }
    }
    val settings = state.settings
    val autoKind = settings.autoKind.takeUnless { it == AutoDownloadKind.SONY_SELECTED } ?: AutoDownloadKind.CAMERA_JPEG
    val connection = cameraConnectionSummary(state).title
    val locationInfo = locationSyncPresentation(settings.locationSync, state.location,
        formatLocationClock(state.location.lastSentMillis, withSeconds = false))
    LazyColumn(contentPadding = PaddingValues(bottom = 8.dp)) {
        item(key = "camera-header") { SettingsHeader("相机与导入") }
        item(key = "camera") {
            SettingsCardGroup(Modifier.padding(horizontal = 16.dp)) {
                SettingsSection.entries.forEachIndexed { index, option ->
                    if (index > 0) SettingsDivider()
                    val value = when (option) {
                        SettingsSection.DEVICES -> settings.selectedName.takeIf { it.isNotBlank() }?.let { "$it · $connection" }
                            ?: if (settings.cameras.isEmpty()) "未添加" else "待选择 · ${settings.cameras.size} 台相机"
                        SettingsSection.AUTO -> when {
                            !settings.automaticEnabled -> "关闭"
                            !settings.sonySelected -> autoKind.label()
                            settings.sonyTransferNotifications && settings.sonyDifferenceEnabled -> "机身选片和差量导入"
                            settings.sonyTransferNotifications -> "机身选片通知"
                            else -> "差量导入"
                        }
                        SettingsSection.IMPORT -> state.manualImport.variant.label()
                        SettingsSection.LOCATION -> locationInfo.settingsSummary
                        SettingsSection.POWER -> settings.powerProfile.label()
                    }
                    val valueColor = when (locationInfo.tone.takeIf { option == SettingsSection.LOCATION }) {
                        StatusTone.ERROR -> MaterialTheme.colorScheme.error
                        StatusTone.ACCENT -> MaterialTheme.colorScheme.primary
                        else -> Color.Unspecified
                    }
                    SettingsRow(option.title, option.glyph, value, valueColor) { section = option }
                }
            }
        }
        item(key = "general-header") { SettingsHeader("通用") }
        item(key = "general") {
            SettingsCardGroup(Modifier.padding(horizontal = 16.dp)) {
                val resources = "${state.luts.size + state.removedLuts.size} 个 LUT · ${state.colorPresets.size} 个预设"
                SettingsRow("调色与边框", AppGlyph.FRAME, resources, onClick = onManage)
                SettingsDivider()
                SettingsRow("关于 ${stringResource(R.string.app_name)}", AppGlyph.INFO, onClick = onAbout)
            }
        }
    }
    section?.let { selected ->
        val dismiss = { section = null }
        val manageCamera = { section = null; onCamera(null) }
        AppSheet(selected.title, dismiss, actions = { TextButton(onClick = dismiss) { Text("完成") } }, compact = true) {
            LibraryErrorNotice(state, actions)
            when (selected) {
                SettingsSection.DEVICES -> DevicesSettings(state, actions) { panel ->
                    section = null
                    onCamera(panel)
                }
                SettingsSection.AUTO -> {
                    if (settings.sonySelected) {
                        SonyTransferOptions(state, actions)
                    } else {
                        SettingSwitch("自动导入", settings.automaticEnabled, actions.onSetAutoDownload)
                        val kinds = AutoDownloadKind.entries.filterNot { it == AutoDownloadKind.SONY_SELECTED }
                        ChoiceRow(kinds, autoKind, AutoDownloadKind::label, actions.onSetAutoKind)
                        if (autoKind == AutoDownloadKind.CAMERA_JPEG) {
                            Text("局域网接收新拍 JPEG 和 HEIF 的 2MP 副本。普通热点仅手动导入，支持旧式 WMU 的机身可在前台接收 JPEG。",
                                style = MaterialTheme.typography.bodySmall)
                            SettingSwitch("蓝牙优先接收 8MP 副本", settings.nikonAuto8Mp, actions.onSetNikonAuto8Mp)
                            Text("机身需开启自动选择发送。尺寸取决于机型和固件，HLG 的 HEIF 副本使用 2MP。",
                                style = MaterialTheme.typography.bodySmall)
                            Text("无法生成副本时可接收不超过 16 MiB 的 JPEG 或 HEIF 原片。", style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = actions.onCheckBluetoothTransfers, enabled = !state.automatic.checking) { Text("检查待传照片") }
                        } else {
                            Text("仅自动导入连接后新拍的原片。", style = MaterialTheme.typography.bodySmall)
                            SettingSwitch("在尼康机身热点上也自动收原片", settings.nikonHotspotImport, actions.onSetNikonHotspotImport)
                        }
                    }
                    val status = when {
                        state.automatic.checking && state.ble.pairingInProgress -> state.ble.message
                        settings.sonyTransferNotifications && !state.camera.connected && !state.ble.adapterEnabled -> "蓝牙已关闭，无法监听机身选片"
                        settings.sonyTransferNotifications && state.camera.standbyIssue != null -> state.camera.standbyIssue
                        settings.sonyTransferNotifications && state.camera.sonyControlConnected &&
                            !state.camera.sonyNotificationsActive -> "机身未提供待传通知，可手动连接 Wi-Fi"
                        else -> state.automatic.message
                    }
                    val showStatus = settings.automaticEnabled || state.automatic.checking || state.automatic.transferring
                    if (showStatus) Text(status)
                    val result = state.automatic.lastCheckResult
                    if (!settings.sonySelected && !state.automatic.checking && result.isNotBlank() && (!showStatus || result != status)) {
                        Text(result, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = manageCamera) { Text("相机连接") }
                }
                SettingsSection.IMPORT -> {
                    Text("手机选片的导入尺寸", style = MaterialTheme.typography.labelLarge)
                    val choice = state.manualImport
                    if (choice.make == CameraMake.OTHER) {
                        Text("当前标准 PTP 连接仅支持原片", style = MaterialTheme.typography.bodySmall)
                    } else {
                        val sizes = if (choice.make == CameraMake.SONY) sonySizes else DownloadVariant.entries
                        ChoiceRow(sizes, choice.variant, DownloadVariant::label, actions.onSetManualVariant)
                        if (choice.temporary) Text("导入尺寸仅对本次连接生效", style = MaterialTheme.typography.bodySmall)
                    }
                    Text("每批加载与导入上限", style = MaterialTheme.typography.labelLarge)
                    CatalogBatchOptions(state.camera.catalogBatchSize, actions.onSetBatchSize)
                    ImportHistoryControl(state, actions.onClearImportHistory)
                }
                SettingsSection.LOCATION -> {
                    SettingSwitch("使用手机位置", settings.locationSync, actions.onSetLocationSync)
                    Text("仅用于之后拍摄的照片。", style = MaterialTheme.typography.bodySmall)
                    if (settings.sonySelected) {
                        Text("通过蓝牙同步，无需连接 Wi-Fi。请先关闭其他手机或 Creators’ App 的位置关联。",
                            style = MaterialTheme.typography.bodySmall)
                    } else if (settings.locationSync) {
                        SettingSwitch("允许通过尼康局域网同步位置", settings.nikonStationLocation, actions.onSetNikonStationLocation)
                    }
                    LocationSyncStatusCard(state, locationInfo, actions, manageCamera)
                }
                SettingsSection.POWER -> {
                    if (settings.sonySelected) SettingSwitch("后台保留索尼 Wi-Fi", settings.keepSonyWifi, actions.onSetKeepCameraWifi)
                    else SettingSwitch("后台保留尼康机身热点连接", settings.keepNikonHotspot, actions.onSetKeepCameraWifi)
                    Text("关闭时，切到后台会释放对应连接并保留断点。开启会增加耗电，仍受系统和机身休眠限制。", style = MaterialTheme.typography.bodySmall)
                    val profile = settings.powerProfile
                    ChoiceRow(PowerProfile.entries, profile, PowerProfile::label, actions.onSetPowerProfile)
                    val locationSeconds = if (settings.sonySelected) 10 else profile.locationSeconds
                    val transfer = if (settings.sonySelected) "按机身通知检查新照片" else "蓝牙传图按机身通知和连接结果重试"
                    Text("$transfer · 定位间隔约 $locationSeconds 秒", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = actions.onOpenAppSettings) { Text("系统权限与电池管理") }
                }
            }
        }
    }
}

internal data class LocationSyncPresentation(
    val badge: String, val cardBadge: String, val settingsSummary: String, val detail: String, val tone: StatusTone,
    val loading: Boolean = false, val isFailure: Boolean = false, val needsCamera: Boolean = false, val needsRestart: Boolean = false
)

internal fun locationSyncPresentation(enabled: Boolean, state: LocationSyncState, lastTime: String? = null): LocationSyncPresentation {
    if (!enabled) {
        if (state.phase == LocationSyncPhase.FAILED && !state.lastError.isNullOrBlank()) {
            return LocationSyncPresentation("启动失败", "定位失败", "关闭 · 上次启动失败", state.lastError, StatusTone.ERROR, isFailure = true)
        }
        return LocationSyncPresentation("未开启", "定位关闭", "关闭", "开启后将为后续拍摄的照片写入手机 GPS 坐标", StatusTone.NEUTRAL)
    }
    if (!state.running && state.phase == LocationSyncPhase.OFF) {
        return LocationSyncPresentation("未运行", "定位未运行", "未运行 · 点此恢复", "位置同步服务未在运行，请点击下方按钮重新启动",
            StatusTone.ERROR, isFailure = true, needsRestart = true)
    }
    return when (state.phase) {
        LocationSyncPhase.SYNCED -> LocationSyncPresentation("已同步", "定位已同步",
            listOfNotNull("已同步", state.lastRoute, lastTime).joinToString(" · "), state.message, StatusTone.ACCENT)
        LocationSyncPhase.LOCATING -> LocationSyncPresentation("定位中", "正在定位", "定位中…", state.message, StatusTone.NEUTRAL, loading = true)
        LocationSyncPhase.PAUSED -> LocationSyncPresentation("已暂停", "定位已暂停", "机身已暂停",
            state.lastError ?: state.message, StatusTone.ERROR, isFailure = true)
        LocationSyncPhase.FAILED -> LocationSyncPresentation("同步失败", "定位失败", "同步失败",
            state.lastError ?: state.message, StatusTone.ERROR, isFailure = true)
        LocationSyncPhase.WAITING, LocationSyncPhase.OFF -> {
            val waitingCamera = state.waitingForCamera
            if (waitingCamera) {
                LocationSyncPresentation("等待相机", "定位等相机", "等待相机连接", state.message, StatusTone.NEUTRAL, needsCamera = true)
            } else {
                LocationSyncPresentation("待机中", "定位待机", "已开启 · 待机中", state.message, StatusTone.NEUTRAL)
            }
        }
    }
}

private val locationClock = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
private val compactLocationClock = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

internal fun formatLocationClock(millis: Long, withSeconds: Boolean = true): String? {
    if (millis <= 0L) return null
    val time = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalTime()
    return time.format(if (withSeconds) locationClock else compactLocationClock)
}

internal fun locationSuccessCaption(state: LocationSyncState, lastTime: String?): String {
    val accuracy = state.accuracyMetres?.let { "约 ${it.toInt()} 米" }
    if (state.phase == LocationSyncPhase.SYNCED) {
        return listOfNotNull(state.lastRoute, accuracy).filterNot { state.message.contains(it) }.joinToString(" · ")
    }
    if (lastTime == null) return ""
    return listOfNotNull("上次成功：$lastTime", state.lastRoute, accuracy?.let { "精度$it" }).joinToString(" · ")
}

@Composable
private fun LocationSyncStatusCard(state: LibraryUiState, info: LocationSyncPresentation, actions: LibraryActions, manageCamera: () -> Unit) {
    val location = state.location
    val lastTime = formatLocationClock(location.lastSentMillis)
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = scheme.surfaceContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                StatusPill(info.badge, info.tone, dot = true)
                if (lastTime != null && location.phase == LocationSyncPhase.SYNCED) {
                    Text("上次 $lastTime", style = typography.labelSmall.copy(fontFeatureSettings = "tnum"), color = scheme.onSurfaceVariant)
                }
            }
            if (info.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (info.isFailure) ErrorNotice(info.detail) else Text(info.detail, style = typography.bodyMedium)
            val caption = locationSuccessCaption(location, lastTime)
            if (caption.isNotEmpty()) Text(caption, style = typography.bodySmall, color = scheme.onSurfaceVariant)
            if (state.settings.locationSync) {
                LocationNotificationNotice(actions.onOpenAppSettings)
                val label = when {
                    info.loading -> "定位中…"
                    info.isFailure && !info.needsRestart && location.phase == LocationSyncPhase.FAILED -> "重试同步"
                    info.isFailure || info.needsRestart || state.settings.sonySelected -> "恢复同步"
                    else -> "立即同步"
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { actions.onSetLocationSync(true) }, enabled = !info.loading) { Text(label) }
                    if (info.needsCamera) TextButton(onClick = manageCamera) { Text("相机连接") }
                }
            }
        }
    }
}

@Composable
private fun LocationNotificationNotice(onOpenAppSettings: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    fun notificationsEnabled(): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        val channel = manager.getNotificationChannel("location-status")
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    var enabled by remember(context) { mutableStateOf(notificationsEnabled()) }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) enabled = notificationsEnabled()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    if (!enabled) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("系统通知未开启，后台同步结果不会显示在通知栏", Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = onOpenAppSettings) { Text("去开启") }
        }
    }
}

private val sonySizes = listOf(DownloadVariant.CAMERA_JPEG, DownloadVariant.ORIGINAL)

@Composable
private fun SonyTransferOptions(state: LibraryUiState, actions: LibraryActions) {
    val id = state.settings.selectedCameraId ?: return
    val options = state.settings.sonyOptions
    Text("仅用于 ${state.settings.selectedName}", style = MaterialTheme.typography.labelLarge)
    SettingSwitch("机身选片通知", options.notifications) { actions.onSetSonyImports(id, options.copy(notifications = it)) }
    Text("机身选片的发送尺寸由相机决定。可同时开启差量导入。", style = MaterialTheme.typography.bodySmall)
    SettingSwitch("差量导入", options.difference) { actions.onSetSonyImports(id, options.copy(difference = it)) }
    if (options.difference) {
        Text("按存储卡记住进度，补传开启后拍摄的照片。", style = MaterialTheme.typography.bodySmall)
        ChoiceRow(sonySizes, options.differenceSize, DownloadVariant::label) { actions.onSetSonyImports(id, options.copy(differenceSize = it)) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(MediaFormat.JPEG, MediaFormat.HEIF, MediaFormat.RAW).forEach { format ->
                val checked = format in options.formats
                FilterChip(selected = checked, enabled = !checked || options.formats.size > 1, onClick = {
                    val formats = if (checked) options.formats - format else options.formats + format
                    actions.onSetSonyImports(id, options.copy(formats = formats))
                }, label = { Text(format.name) })
            }
        }
    }
}

@Composable
private fun ImportHistoryControl(state: LibraryUiState, onClear: () -> Unit) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    val reason = if (state.clearingImportHistory) "正在清除导入历史"
        else importHistoryBlockReason(state.camera.tasks.asSequence().map { it.status }, state.automatic)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { confirming = true }, enabled = reason == null,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("清除导入历史") }
        Text("${state.importHistoryCount} 条", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.End)
    }
    if (reason != null) Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (confirming) AlertDialog(onDismissRequest = { confirming = false }, title = { Text("清除 ${state.importHistoryCount} 条导入历史？") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("不在手机上的相机照片会重新显示为未导入，再次导入可能产生重复文件。")
            Text("手机文件、图库条目和相机文件都不会删除。此操作无法撤销。")
            if (reason != null) Text(reason, color = MaterialTheme.colorScheme.error)
        } }, confirmButton = {
            TextButton(onClick = { confirming = false; onClear() }, enabled = reason == null,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("清除历史") }
        }, dismissButton = { TextButton(onClick = { confirming = false }) { Text("取消") } })
}

@Composable
private fun SettingsHeader(title: String) {
    Text(title, Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp), style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(Modifier.padding(start = 56.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
}

@Composable
private fun SettingsRow(title: String, glyph: AppGlyph, value: String? = null, valueColor: Color = Color.Unspecified, onClick: () -> Unit) {
    ListItem(modifier = Modifier.clickable(onClick = onClick), headlineContent = { Text(title) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        supportingContent = value?.let { { Text(it, color = valueColor, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        leadingContent = { AppIcon(glyph, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
        trailingContent = { AppIcon(AppGlyph.FORWARD, tint = MaterialTheme.colorScheme.onSurfaceVariant) })
}

@Composable
private fun DevicesSettings(state: LibraryUiState, actions: LibraryActions, onCamera: (CameraPanel?) -> Unit) {
    val settings = state.settings
    var advanced by rememberSaveable(settings.selectedCameraId) { mutableStateOf(false) }
    val hasCameras = settings.cameras.isNotEmpty()
    val addReason = state.addCameraBlockReason()
    val switcher = rememberCameraSwitcher(state, actions, onSelected = {})
    CameraDeviceList(state, actions, addReason, switcher, onRepair = { onCamera(null); actions.onRepairSelectedCamera() })
    TextButton(onClick = { onCamera(CameraPanel.SEARCH) }, enabled = addReason == null) { Text("添加新相机") }
    if (settings.sonySelected || (hasCameras && settings.selectedCameraId == null)) return
    val otherDevices = settings.cameras.filter { it.id != settings.selectedCameraId }
    fun available(device: BleCamera) = device.make != CameraMake.SONY && otherDevices.none {
        device.address.equals(it.controlAddress, true) || device.address.equals(it.transferAddress, true)
    }
    val devices = (state.ble.cameras + state.pairedDevices).filter(::available).distinctBy { it.address }
    TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起高级设置" else "高级设置") }
    AnimatedVisibility(advanced) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingSwitch("配对时同步时间", state.settings.pairingTimeSync, actions.onSetPairingTimeSync)
            Text("配对时主动同步；相机请求时的同步看下面的开关", style = MaterialTheme.typography.bodySmall)
            SettingSwitch("相机请求时同步时间", state.settings.requestedTimeSync, actions.onSetRequestedTimeSync)
            TextButton(onClick = actions.onRefreshPairedDevices) { Text("读取系统配对设备") }
            DeviceChoices("蓝牙控制设备", devices, state.settings.controlAddress, actions.onChooseControlDevice)
            val transfers = state.pairedDevices.filter { it.classic && available(it) }
            DeviceChoices("蓝牙传图设备", transfers, settings.transferAddress, actions.onChooseTransferDevice)
            Text("连接方向", style = MaterialTheme.typography.labelLarge)
            ChoiceRow(BluetoothRole.entries, state.settings.bluetoothRole, { when (it) {
                BluetoothRole.AUTOMATIC -> "自动"
                BluetoothRole.CONNECT_TO_CAMERA -> "手机连接相机"
                BluetoothRole.WAIT_FOR_CAMERA -> "相机连接手机"
            } }, actions.onSetBluetoothRole)
            if (state.ble.authenticated) Text("控制地址：${state.ble.connectedAddress}", style = MaterialTheme.typography.bodySmall)
            if (state.ble.serialNumber.isNotBlank()) Text("机身序列号：${state.ble.serialNumber}", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = actions.onOpenBluetoothSettings) { Text("系统蓝牙设置") }
            TextButton(onClick = actions.onDisconnectControl) { Text("断开蓝牙") }
        }
    }
}

@Composable
private fun DeviceChoices(title: String, devices: List<BleCamera>, selected: String, onSelect: (String) -> Unit) {
    Text(title, style = MaterialTheme.typography.titleSmall)
    if (devices.isEmpty()) Text(if (selected.isBlank()) "尚未读取或发现设备" else "已保存地址：$selected", style = MaterialTheme.typography.bodySmall)
    devices.forEach { device ->
        FilterChip(selected = device.address == selected, onClick = { onSelect(device.address) },
            label = { Text("${device.name} · ${device.address.takeLast(8)}") }, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(MaterialTheme.shapes.small)
        .toggleable(value = checked, role = Role.Switch, onValueChange = onChecked), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun CatalogBatchOptions(size: Int?, onChange: (Int?) -> Unit) {
    var draft by rememberSaveable { mutableStateOf<String?>(null) }
    val custom = size != null && size !in CatalogBatchSize.presets
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CatalogBatchSize.presets.forEach { count ->
            FilterChip(selected = size == count, onClick = { onChange(count) }, label = { Text("$count 张") })
        }
        FilterChip(selected = custom, onClick = { draft = size?.toString().orEmpty() },
            label = { Text(if (custom) "自定义 · $size" else "自定义") })
        FilterChip(selected = size == null, onClick = { onChange(null) }, label = { Text("不限") })
    }
    draft?.let { input ->
        val number = input.trim().toIntOrNull()
        val valid = number != null && CatalogBatchSize.valid(number)
        AlertDialog(onDismissRequest = { draft = null }, title = { Text("自定义每批数量") }, text = {
            OutlinedTextField(input, { draft = it }, singleLine = true, isError = !valid, label = { Text("张数") },
                supportingText = { if (!valid) Text("请输入 1–5000 的整数") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        }, confirmButton = {
            TextButton(enabled = valid, onClick = { if (valid) { onChange(number); draft = null } }) { Text("保存") }
        }, dismissButton = { TextButton(onClick = { draft = null }) { Text("取消") } })
    }
}

@Composable
private fun <T> ChoiceRow(values: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        values.forEach { value -> FilterChip(selected = selected == value, onClick = { onSelect(value) }, label = { Text(label(value)) }) }
    }
}

internal fun AutoDownloadKind.label(): String = when (this) {
    AutoDownloadKind.SONY_SELECTED -> "机身选片发送 · Wi-Fi"
    AutoDownloadKind.CAMERA_JPEG -> "自动副本 · 蓝牙与局域网"
    AutoDownloadKind.JPEG -> "JPEG 原片 · Wi-Fi"
    AutoDownloadKind.RAW -> "RAW 原片 · Wi-Fi"
    AutoDownloadKind.BOTH -> "RAW + JPEG · Wi-Fi"
}
internal fun DownloadVariant.label(): String = when (this) {
    DownloadVariant.ORIGINAL -> "所选原格式"
    DownloadVariant.CAMERA_JPEG -> "机身副本（约 2MP）"
    DownloadVariant.CAMERA_JPEG_8MP -> "8MP 副本（需机身支持）"
}
private fun PowerProfile.label(): String = when (this) {
    PowerProfile.SAVER -> "省电"
    PowerProfile.BALANCED -> "均衡"
    PowerProfile.RESPONSIVE -> "及时"
}
