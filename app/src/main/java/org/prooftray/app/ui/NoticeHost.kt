package org.prooftray.app.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun NoticeSurface(
    state: LibraryUiState, actions: LibraryActions, showNotices: Boolean, onAction: (UiNotice) -> Unit, content: @Composable () -> Unit
) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            content()
            NoticeHost(state, actions, showNotices, onAction, Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
internal fun NoticeHost(
    state: LibraryUiState, actions: LibraryActions, showNotices: Boolean, onAction: (UiNotice) -> Unit,
    modifier: Modifier = Modifier, snackbar: SnackbarHostState = remember { SnackbarHostState() }, onTasks: Boolean = false
) {
    val consume by rememberUpdatedState(actions.onConsumeNotice)
    val undo by rememberUpdatedState(actions.onUndoEdit)
    val handleAction by rememberUpdatedState(onAction)
    val notice = state.notices.firstOrNull()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    // Nested sheets and system pickers have their own windows. Resume the queue once this host is visible again.
    if (showNotices && lifecycle == Lifecycle.State.RESUMED && LocalWindowInfo.current.isWindowFocused && notice != null) {
        LaunchedEffect(notice.id, snackbar, onTasks) {
            val remaining = notice.queueTimeLeft(SystemClock.elapsedRealtime(), onTasks)
            val result = if (remaining == null) {
                snackbar.showSnackbar(notice.message, notice.actionLabel,
                    duration = if (notice.action == null) SnackbarDuration.Short else SnackbarDuration.Long)
            } else withTimeoutOrNull(remaining) {
                snackbar.showSnackbar(notice.message, notice.actionLabel, duration = SnackbarDuration.Short)
            } ?: SnackbarResult.Dismissed
            if (result == SnackbarResult.ActionPerformed && notice.action == UiNoticeAction.UNDO_EDIT) {
                undo(notice.id)
            } else {
                consume(notice.id)
                if (result == SnackbarResult.ActionPerformed && notice.action != null) handleAction(notice)
            }
        }
    }
    SnackbarHost(snackbar, modifier)
}
