package org.prooftray.app.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.prooftray.app.domain.FrameFieldFormat
import org.prooftray.app.frame.FrameTextFormatter
import org.prooftray.app.domain.PhotoAsset

@Composable
internal fun PhotoInfoSheet(photo: PhotoAsset, onDismiss: () -> Unit) {
    val context = LocalContext.current
    AppSheet("照片信息", onDismiss, actions = { TextButton(onClick = onDismiss) { Text("关闭") } }, compact = true) {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(photo.name, style = MaterialTheme.typography.titleMedium)
                photo.capturedAtMillis?.let {
                    val date = Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                    Text("拍摄时间  $date")
                }
                if (photo.camera.isNotBlank()) Text("相机  ${photo.camera}")
                if (photo.lens.isNotBlank()) Text("镜头  ${photo.lens}")
                val exposure = listOfNotNull(photo.aperture?.let { "ƒ/$it" }, photo.exposureSeconds?.takeIf { it > 0 }?.let {
                    FrameTextFormatter.shutter(it, FrameFieldFormat.DEFAULT)
                }, photo.iso?.let { "ISO $it" }, photo.focalLengthMm?.let { String.format(Locale.ROOT, "%.1f mm", it) })
                if (exposure.isNotEmpty()) Text(exposure.joinToString(" · "))
                else if (photo.camera.isBlank() && photo.lens.isBlank() && photo.capturedAtMillis == null) {
                    Text("暂无拍摄信息", style = MaterialTheme.typography.bodySmall)
                }
                val file = listOfNotNull(photo.format.label(), photo.width?.let { w -> photo.height?.let { h -> "$w × $h" } },
                    photo.sizeBytes.takeIf { it > 0 }?.let { Formatter.formatShortFileSize(context, it) })
                Text(file.joinToString(" · "))
                Text("标签  " + photo.tags.joinToString("、").ifEmpty { "无" })
            }
        }
    }
}
