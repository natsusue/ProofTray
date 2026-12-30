package org.prooftray.app.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.prooftray.app.domain.FrameFieldFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.frame.FrameTextFormatter

@Composable
internal fun PhotoInfoSheet(photo: PhotoAsset, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val captured = photo.capturedAtMillis?.let {
        Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
    }
    val file = listOfNotNull(photo.format.label(), photo.width?.let { w -> photo.height?.let { h -> "$w × $h" } },
        photo.sizeBytes.takeIf { it > 0 }?.let { Formatter.formatShortFileSize(context, it) })
    AppSheet("照片信息", onDismiss, actions = { TextButton(onClick = onDismiss) { Text("关闭") } }, compact = true) {
        SelectionContainer {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(photo.name, style = MaterialTheme.typography.titleMedium)
                ExposureStrip(photo)
                SettingsCardGroup {
                    PhotoInfoRow("拍摄时间", captured.orEmpty())
                    PhotoInfoRow("相机", photo.camera)
                    PhotoInfoRow("镜头", photo.lens)
                    PhotoInfoRow("文件", file.joinToString(" · "))
                    PhotoInfoRow("标签", photo.tags.joinToString("、").ifEmpty { "无" })
                }
            }
        }
    }
}

@Composable
private fun ExposureStrip(photo: PhotoAsset) {
    val exposure = listOfNotNull(
        photo.aperture?.let { "光圈" to FrameTextFormatter.format("aperture", it.toString()) },
        photo.exposureSeconds?.let { "快门" to FrameTextFormatter.shutter(it, FrameFieldFormat.DEFAULT) },
        photo.iso?.let { "ISO" to FrameTextFormatter.format("iso", it.toString(), FrameFieldFormat.VALUE) },
        photo.focalLengthMm?.let { "焦距" to FrameTextFormatter.format("focal", it.toString()) }
    ).filter { it.second.isNotBlank() }
    if (exposure.isEmpty()) return
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 12.dp)) {
            exposure.forEach { (label, value) ->
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(value, style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"), textAlign = TextAlign.Center)
                    Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun PhotoInfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, Modifier.width(76.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value.ifBlank { "—" }, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}
