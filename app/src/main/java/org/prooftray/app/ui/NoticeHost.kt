package org.prooftray.app.ui

import android.os.SystemClock
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class NoticeVisuals(
    override val message: String, override val actionLabel: String?, val timeoutMillis: Long,
    val queueExpiresAt: Long? = null, val suppressOnTasks: Boolean = false, val maxTimeoutMillis: Long
) : SnackbarVisuals {
    override val withDismissAction: Boolean = false
    override val duration: SnackbarDuration = SnackbarDuration.Indefinite
}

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
            val timeout = notice.displayTimeoutMillis(SystemClock.elapsedRealtime(), onTasks)
            if (timeout <= 0L) {
                consume(notice.id)
                return@LaunchedEffect
            }
            val visuals = NoticeVisuals(
                notice.message, notice.actionLabel, timeout, notice.queueExpiresAt, suppressOnTasks = onTasks && notice.targetsTasks,
                maxTimeoutMillis = if (notice.action == UiNoticeAction.UNDO_EDIT) 8000L else 5000L
            )
            val result = snackbar.showSnackbar(visuals)
            if (result == SnackbarResult.ActionPerformed && notice.action == UiNoticeAction.UNDO_EDIT) {
                undo(notice.id)
            } else {
                consume(notice.id)
                if (result == SnackbarResult.ActionPerformed && notice.action != null) handleAction(notice)
            }
        }
    }
    SnackbarHost(snackbar, modifier) { data ->
        key(data) { SwipeableSnackbar(data) }
    }
}

@Composable
private fun SwipeableSnackbar(data: SnackbarData) {
    var offsetPx by remember { mutableFloatStateOf(0f) }
    var settleJob by remember { mutableStateOf<Job?>(null) }
    var dismissing by remember { mutableStateOf(false) }
    var widthPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val dismissLimitPx = with(density) { 88.dp.toPx() }
    val flickVelocityPx = with(density) { 600.dp.toPx() }
    val fadeDistance = maxOf(widthPx * 0.6f, 1f)
    val scope = rememberCoroutineScope()
    val dragState = rememberDraggableState { delta ->
        if (!dismissing) offsetPx += delta
    }

    // Start the timer after any frame snackbar ahead of this notice has finished.
    val visuals = data.visuals as? NoticeVisuals
    if (visuals != null) {
        val accessibilityManager = LocalAccessibilityManager.current
        LaunchedEffect(data) {
            val base = visuals.queueExpiresAt?.let {
                if (visuals.suppressOnTasks) 0L else (it - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            } ?: visuals.timeoutMillis
            if (base <= 0L) {
                data.dismiss()
                return@LaunchedEffect
            }
            val recommended = accessibilityManager?.calculateRecommendedTimeoutMillis(
                base, containsIcons = false, containsText = true, containsControls = visuals.actionLabel != null
            ) ?: base
            val effective = recommended.coerceIn(base, visuals.maxTimeoutMillis)
            delay(effective)
            if (!dismissing) data.dismiss()
        }
    }

    Snackbar(
        snackbarData = data,
        modifier = Modifier
            .onSizeChanged { widthPx = it.width }
            .offset { IntOffset(offsetPx.roundToInt(), 0) }
            .graphicsLayer { alpha = 1f - (abs(offsetPx) / fadeDistance).coerceIn(0f, 0.75f) }
            .draggable(
                state = dragState, orientation = Orientation.Horizontal, enabled = !dismissing,
                reverseDirection = layoutDirection == LayoutDirection.Rtl,
                startDragImmediately = settleJob != null,
                onDragStarted = {
                    if (!dismissing) {
                        settleJob?.cancel()
                        settleJob = null
                    }
                },
                onDragStopped = { velocity ->
                    if (dismissing) return@draggable
                    val threshold = minOf(widthPx * 0.28f, dismissLimitPx).coerceAtLeast(1f)
                    val fastFlick = abs(velocity) >= flickVelocityPx && (offsetPx == 0f || offsetPx * velocity >= 0f)
                    if (abs(offsetPx) >= threshold || fastFlick) {
                        dismissing = true
                        settleJob = scope.launch {
                            try {
                                val sign = when {
                                    offsetPx != 0f -> offsetPx.sign
                                    velocity != 0f -> velocity.sign
                                    else -> 1f
                                }
                                val target = sign * maxOf(widthPx.toFloat(), dismissLimitPx * 2f)
                                animate(offsetPx, target, animationSpec = tween(140)) { value, _ -> offsetPx = value }
                            } finally {
                                data.dismiss()
                            }
                        }
                    } else {
                        settleJob = scope.launch {
                            animate(offsetPx, 0f, animationSpec = spring()) { value, _ -> offsetPx = value }
                            settleJob = null
                        }
                    }
                }
            )
    )
}
