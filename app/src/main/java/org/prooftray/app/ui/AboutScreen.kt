package org.prooftray.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.prooftray.app.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    state: LibraryUiState, actions: LibraryActions, showNotices: Boolean, onNoticeAction: (UiNotice) -> Unit, onBack: () -> Unit
) {
    val context = LocalContext.current
    val appName = stringResource(R.string.app_name)
    val info = remember(context) { context.packageManager.getPackageInfo(context.packageName, 0) }
    val version = info.versionName.orEmpty()
    var licenses by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    BackHandler(onBack = onBack)
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(title = { Text("关于") }, navigationIcon = {
                IconButton(onClick = onBack) { AppIcon(AppGlyph.BACK, "返回设置") }
            }, colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background))
        },
        snackbarHost = { NoticeHost(state, actions, showNotices, onNoticeAction) }
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)) {
            item {
                Column(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    BrandIcon(Modifier.size(108.dp))
                    Text(appName, style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold, letterSpacing = (-0.8).sp)
                    Text("v$version", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AboutAction("快速上手", AppGlyph.PHOTOS) { help = true }
                    AboutAction("开源与许可", AppGlyph.INFO) { licenses = true }
                    FilledTonalButton(onClick = {
                        val details = "$appName $version (build ${info.longVersionCode})\n" +
                            "Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}\n" +
                            "${Build.MANUFACTURER} ${Build.MODEL}\nABI: ${Build.SUPPORTED_ABIS.joinToString()}\n${context.packageName}"
                        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("$appName 应用信息", details))
                        actions.onShowNotice("应用信息已复制")
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text("复制应用信息")
                    }
                }
            }
        }
    }
    if (licenses) LicenseSheet { licenses = false }
    if (help) QuickStartSheet { help = false }
}

@Composable
internal fun BrandIcon(modifier: Modifier = Modifier) {
    Surface(modifier, color = colorResource(R.color.launcher_background), shape = RoundedCornerShape(22)) {
        Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null,
            modifier = Modifier.fillMaxSize().graphicsLayer { scaleX = 1.5f; scaleY = 1.5f })
    }
}

@Composable
private fun AboutDetail(glyph: AppGlyph, title: String, detail: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Top) {
        AppIcon(glyph, tint = MaterialTheme.colorScheme.primary)
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun AboutAction(title: String, glyph: AppGlyph, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            AppIcon(glyph, tint = MaterialTheme.colorScheme.primary)
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            AppIcon(AppGlyph.FORWARD, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun QuickStartSheet(onDismiss: () -> Unit) {
    AppSheet("快速上手", onDismiss, actions = { TextButton(onClick = onDismiss) { Text("知道了") } }, compact = true) {
        AboutDetail(AppGlyph.CAMERA, "连接", "在“导入”页添加相机；首次连接需在机身上核对配对码。")
        AboutDetail(AppGlyph.DOWNLOAD, "导入", "长按首张，再长按同屏末张可选中这段照片。首张滑出屏幕后，长按只切换当前照片。导入完成后，点通知可在图库查看。")
        AboutDetail(AppGlyph.PHOTOS, "图库", "双指缩放调整网格密度，拖动右侧滚动条可跳到其他日期。大图中单击切换控件，下滑关闭。")
        AboutDetail(AppGlyph.STAR, "选片", "在大图的照片操作菜单中可查看 EXIF 和标签，也可开启评分或标记后自动下一张。")
        AboutDetail(AppGlyph.TASKS, "任务", "导入与导出在后台排队，可在“任务”页暂停、取消或重试。")
    }
}
