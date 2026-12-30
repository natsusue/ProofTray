package org.prooftray.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.prooftray.app.domain.ColorLookSettings
import org.prooftray.app.domain.ExportDestination
import org.prooftray.app.domain.ExportDialogDraft
import org.prooftray.app.domain.ExportEffects
import org.prooftray.app.domain.ExportFormat
import org.prooftray.app.domain.ExportOptions
import org.prooftray.app.domain.ExportPreferences
import org.prooftray.app.domain.FrameSnapshot
import org.prooftray.app.domain.FrameTemplate
import org.prooftray.app.domain.LogExportSettings
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PhotoEditTab
import org.prooftray.app.domain.canEdit
import org.prooftray.app.domain.defaultExportEffects
import org.prooftray.app.domain.initialExportDirectory
import org.prooftray.app.domain.previousEditWarning
import org.prooftray.app.domain.supportsRendering

@Composable
fun ExportDialog(
    assets: List<PhotoAsset>, look: ColorLookSettings, frame: FrameTemplate?, state: LibraryUiState, actions: LibraryActions,
    sessionPhotoIds: Set<String>, onChange: (PhotoEditTab, ExportDialogDraft) -> Unit,
    onExport: (ExportOptions, String?) -> Unit, onDismiss: () -> Unit, initial: ExportDialogDraft? = null,
    inheritedEffects: ExportEffects = ExportEffects(true, true)
) {
    val defaults = defaultExportEffects(look, frame, assets)
    val editable = assets.isNotEmpty() && assets.all { it.canEdit }
    val output = initial?.preferences ?: state.settings.exportPreferences
    var colorOverride by rememberSaveable { mutableStateOf(initial?.color) }
    var frameOverride by rememberSaveable { mutableStateOf(initial?.frame) }
    var format by rememberSaveable { mutableStateOf(output.format) }
    val original = format == ExportFormat.ORIGINAL
    val log = format == ExportFormat.TIFF
    var photoFormat by rememberSaveable { mutableStateOf(output.format.takeIf { it in photoFormats } ?: ExportFormat.JPEG) }
    var logEncoding by rememberSaveable {
        mutableStateOf(look.usage.input?.takeIf { it in LogExportSettings.encodings && output.format != ExportFormat.TIFF }?.name
            ?: output.logEncoding)
    }
    var logGain by rememberSaveable { mutableStateOf(initial?.logGainEv ?: if (look.usesLog) look.logGainEv else 0f) }
    val effects = ExportEffects(colorOverride ?: defaults.color, frameOverride ?: defaults.frame).forFormat(format)
    val applyLook = effects.color
    val applyFrame = effects.frame
    var destination by rememberSaveable { mutableStateOf(output.destination) }
    val target = if (log) ExportDestination.DIRECTORY else destination
    val lastDirectory = state.settings.lastExportDirectory
    val directoryName = state.exportDirectory?.takeIf { it.address == lastDirectory }?.displayName
    LaunchedEffect(lastDirectory) { actions.onRefreshExportDirectory() }
    var chosenDirectory by rememberSaveable { mutableStateOf(initialExportDirectory(initial, output, lastDirectory)) }
    val directory = chosenDirectory?.takeIf { it == lastDirectory && directoryName != null && target == ExportDestination.DIRECTORY }
    val checkingDirectory = target == ExportDestination.DIRECTORY && chosenDirectory != null &&
        chosenDirectory == lastDirectory && state.exportDirectory?.address != chosenDirectory
    var quality by rememberSaveable { mutableStateOf(output.jpegQuality.toFloat()) }
    var maxEdge by rememberSaveable { mutableStateOf(output.maxEdge) }
    fun change(tab: PhotoEditTab) {
        onChange(tab, ExportDialogDraft(ExportPreferences(format, quality.toInt(), maxEdge, target, logEncoding),
            colorOverride, frameOverride, logGain, chosenDirectory.takeIf { target == ExportDestination.DIRECTORY }))
    }
    val unavailable = look.usage.unavailableReason
    val compatible = !look.usesLog || assets.all { it.format == MediaFormat.RAW }
    val unsupported = assets.count { !it.format.supportsRendering }
    val requiresRaw = applyLook && !compatible
    val logCompatible = assets.all { it.format == MediaFormat.RAW }
    val options = ExportOptions(format, quality.toInt(), maxEdge, look.takeIf { applyLook && !it.isIdentity },
        target, frame?.takeIf { applyFrame }?.let(::FrameSnapshot),
        if (log) LogExportSettings(logEncoding, look.exposure, look.warmth, logGain, look.tint) else null)
    AppSheet(title = if (assets.size == 1) "导出照片" else "导出 ${assets.size} 张照片", onDismiss = onDismiss, compact = true,
        actions = {
            TextButton(onClick = onDismiss) { Text("取消") }
            Spacer(Modifier.weight(1f))
            val label = when {
                checkingDirectory -> "正在检查文件夹"
                target == ExportDestination.SHARE -> "导出并分享"
                target == ExportDestination.GALLERY -> "导出到相册"
                directory != null -> "导出到文件夹"
                else -> "选择文件夹"
            }
            PrimaryAction(label,
                enabled = !checkingDirectory && assets.isNotEmpty() && (original || unsupported == 0) && (!log || logCompatible) &&
                    !requiresRaw && (!applyLook || unavailable == null),
                onClick = {
                    if (directory != null && !actions.onCheckExportDirectory(directory)) return@PrimaryAction
                    onExport(options, directory)
                    onDismiss()
                }, glyph = AppGlyph.SHARE)
        }) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (assets.size == 1) Text(assets.single().name, Modifier.fillMaxWidth(), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val kind = when { log -> ExportKind.LOG; original -> ExportKind.ORIGINAL; else -> ExportKind.PHOTO }
            OptionRow("导出", ExportKind.entries, kind, { it.label }) { selected ->
                format = when (selected) {
                    ExportKind.PHOTO -> photoFormat
                    ExportKind.ORIGINAL -> ExportFormat.ORIGINAL
                    ExportKind.LOG -> ExportFormat.TIFF
                }
                if (selected == ExportKind.LOG && !log) maxEdge = 0
            }
            if (log) {
                LogExportControls(logEncoding, logGain, look, { logEncoding = it }, { logGain = it },
                    onEdit = { change(PhotoEditTab.COLOR) }, canEdit = editable && logCompatible)
            } else {
                ExportEffectRow("调色", if (look.isIdentity) "原图" else look.name, checked = applyLook && !look.isIdentity,
                    enabled = !original && !look.isIdentity && unavailable == null, editable = editable,
                    onCheckedChange = { colorOverride = it }, onEdit = { change(PhotoEditTab.COLOR) })
                ExportEffectRow("边框", frame?.name ?: "无", checked = applyFrame && frame != null,
                    enabled = !original && frame != null, editable = editable,
                    onCheckedChange = { frameOverride = it }, onEdit = { change(PhotoEditTab.FRAME) })
                val inherited = effects.intersect(inheritedEffects).intersect(defaults)
                previousEditWarning(look, frame, inherited, assets, sessionPhotoIds)?.let { notice ->
                    EditScopeBanner(notice, "关闭沿用") {
                        if (inherited.color) colorOverride = false
                        if (inherited.frame) frameOverride = false
                    }
                }
            }
            if (!original && !log) OptionRow("格式", photoFormats, format, { it.label() }) { format = it; photoFormat = it }
            if (log) Text("16 位 TIFF · 全范围", style = MaterialTheme.typography.bodySmall)
            if (original) Text("原件复制不应用调色和边框", style = MaterialTheme.typography.bodySmall)
            else OptionRow("长边", listOf(2048, 4096, 0), maxEdge, { if (it == 0) "原尺寸" else "$it px" }) { maxEdge = it }
            if (format == ExportFormat.JPEG) Row(verticalAlignment = Alignment.CenterVertically) {
                Text("质量 ${quality.toInt()}", Modifier.width(72.dp), style = MaterialTheme.typography.labelLarge)
                Slider(value = quality, onValueChange = { quality = it }, valueRange = 1f..100f, modifier = Modifier.weight(1f))
            }
            if (log) Text("保存到文件夹，供支持 Log 的软件继续调色。", style = MaterialTheme.typography.bodySmall)
            Column(Modifier.selectableGroup()) {
                Text("保存到", style = MaterialTheme.typography.labelLarge)
                if (!log) DestinationRow("系统相册", target == ExportDestination.GALLERY) {
                    destination = ExportDestination.GALLERY; chosenDirectory = null
                }
                directoryName?.let { name ->
                    DestinationRow("上次的文件夹 · $name", directory != null) {
                        destination = ExportDestination.DIRECTORY; chosenDirectory = lastDirectory
                    }
                }
                DestinationRow("选择文件夹", target == ExportDestination.DIRECTORY && directory == null && !checkingDirectory) {
                    destination = ExportDestination.DIRECTORY; chosenDirectory = null
                }
                if (!log) DestinationRow("分享", target == ExportDestination.SHARE) {
                    destination = ExportDestination.SHARE; chosenDirectory = null
                }
                if (target == ExportDestination.DIRECTORY && chosenDirectory != null && directory == null && !checkingDirectory) {
                    Text("上次的文件夹已无法访问，请重新选择", style = MaterialTheme.typography.bodySmall)
                }
            }
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("导出摘要", style = MaterialTheme.typography.titleSmall)
                    Text(exportSummaryLine(options, directoryName.takeIf { directory != null }, checkingDirectory),
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (!original && unsupported > 0) Text("$unsupported 张照片暂不支持转换，请选择原件复制。", color = MaterialTheme.colorScheme.error)
            if (requiresRaw) Text("Log 输入需要 RAW 原片", color = MaterialTheme.colorScheme.error)
            if (log && !logCompatible) Text("Log 直出需要 RAW 原片，请只选择 RAW 照片。", color = MaterialTheme.colorScheme.error)
            if (applyLook && unavailable != null) Text(unavailable, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun ExportEffectRow(
    label: String, name: String, checked: Boolean, enabled: Boolean, editable: Boolean, onCheckedChange: (Boolean) -> Unit, onEdit: () -> Unit
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 48.dp).clip(MaterialTheme.shapes.small)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange),
            verticalAlignment = Alignment.CenterVertically) {
            Text("$label · $name", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            Switch(checked = checked, enabled = enabled, onCheckedChange = null)
        }
        TextButton(onClick = onEdit, enabled = editable, modifier = Modifier.semantics { contentDescription = "更改$label" }) {
            Text("更改")
        }
    }
}

internal fun exportSummaryLine(options: ExportOptions, directoryName: String?, checkingDirectory: Boolean = false): String {
    val mode = when (options.format) {
        ExportFormat.JPEG -> "成片 JPEG（质量 ${options.jpegQuality}）"
        ExportFormat.PNG -> "成片 PNG"
        ExportFormat.TIFF -> "16 位 Log TIFF（${options.log?.encoding?.label ?: "请选择编码"}）"
        ExportFormat.ORIGINAL -> "原件复制"
    }
    val size = if (options.format == ExportFormat.ORIGINAL || options.maxEdge == 0) "原尺寸" else "长边 ${options.maxEdge} px"
    val effects = if (options.format == ExportFormat.TIFF) {
        buildList {
            options.log?.let { log ->
                if (log.gainEv != 0f) add(String.format(Locale.ROOT, "额外增益 %+.1f EV", log.gainEv))
                if (log.exposure != 0f) add(String.format(Locale.ROOT, "曝光 %+.1f EV", log.exposure))
                if (log.warmth != 0f) add(String.format(Locale.ROOT, "冷暖 %+.2f", log.warmth))
                if (log.tint != 0f) add(String.format(Locale.ROOT, "色调 %+.2f", log.tint))
            }
            add("不含 LUT 与边框")
        }.joinToString(" · ")
    } else {
        listOfNotNull(
            options.look?.let { "含调色「${it.name}」" },
            options.frame?.let { "含边框「${it.template.name}」" }
        ).joinToString(" · ").ifEmpty { "不应用调色和边框" }
    }
    val destination = when (options.destination) {
        ExportDestination.GALLERY -> "系统相册"
        ExportDestination.DIRECTORY -> when {
            checkingDirectory -> "正在检查文件夹"
            directoryName.isNullOrBlank() -> "选择文件夹"
            else -> "文件夹 · $directoryName"
        }
        ExportDestination.SHARE -> "系统分享"
    }
    return "$mode · $size\n$effects\n$destination"
}

private enum class ExportKind(val label: String) { PHOTO("成片"), LOG("Log"), ORIGINAL("原件复制") }
private val photoFormats = listOf(ExportFormat.JPEG, ExportFormat.PNG)

@Composable
private fun DestinationRow(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onSelect).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RadioButton(selected, onClick = null)
        Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> OptionRow(title: String, values: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.width(72.dp), style = MaterialTheme.typography.labelLarge)
        SingleChoiceSegmentedButtonRow(Modifier.weight(1f)) {
            values.forEachIndexed { index, value ->
                SegmentedButton(selected = value == selected, onClick = { onSelect(value) },
                    shape = SegmentedButtonDefaults.itemShape(index, values.size)) { Text(label(value), maxLines = 1) }
            }
        }
    }
}

internal fun ExportFormat.label(): String = when (this) {
    ExportFormat.ORIGINAL -> "原件复制"
    ExportFormat.JPEG -> "JPEG"
    ExportFormat.PNG -> "PNG"
    ExportFormat.TIFF -> "Log TIFF"
}
