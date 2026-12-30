package org.prooftray.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.prooftray.app.domain.FrameTemplate
import org.prooftray.app.frame.FrameRendered
import org.prooftray.app.frame.FrameRenderSession
import org.prooftray.app.frame.FrameRepository

private const val PREVIEW_EDGE = 1200

private class FramePreviewOwner { var resources: EditResources? = null }

internal data class FramePreviewRequest(val source: EditBitmap?, val template: FrameTemplate, val metadata: Map<String, String>, val revision: Int)
internal data class FramePreviewResult(val request: FramePreviewRequest? = null, val rendered: FrameRendered? = null,
    val image: EditBitmap? = null, val error: String? = null)

@Composable
private fun rememberFrameSession(source: EditBitmap, repository: FrameRepository): FrameRenderSession =
    remember(source, repository) {
        val lease = source.retain()
        try {
            val session = FrameRenderSession(lease.bitmap, repository)
            RememberedEditResource(session) {
                // Closing the synchronized session can wait for an in-flight render.
                CoroutineScope(Dispatchers.Default).launch {
                    try { session.close() } finally { lease.close() }
                }
            }
        } catch (error: Throwable) {
            lease.close()
            throw error
        }
    }.value

@Composable
internal fun rememberFramePreview(request: FramePreviewRequest, repository: FrameRepository, enabled: Boolean): FramePreviewResult {
    val source = request.source ?: return FramePreviewResult()
    if (!enabled) return FramePreviewResult()
    return key(source, repository) {
        val session = rememberFrameSession(source, repository)
        val latestRequest by rememberUpdatedState(request)
        val owner = remember { FramePreviewOwner() }
        DisposableEffect(session) {
            onDispose {
                owner.resources?.close()
                owner.resources = null
            }
        }
        val preview by produceState(FramePreviewResult(), session) {
            // Finish one render at a time, skipping intermediate positions but always drawing the final request.
            snapshotFlow { latestRequest }.conflate().collect { next ->
                val resources = EditResources()
                try {
                    val result = renderOrMessage("边框预览内存不足", "无法绘制边框", { FramePreviewResult(error = it) }) {
                        withContext(editRenderDispatcher) {
                            val snapshot = repository.snapshot(next.template, next.metadata)
                            val rendered = session.render(snapshot, PREVIEW_EDGE, cancelled = { coroutineContext.ensureActive() })
                            FramePreviewResult(next, rendered, resources.own(rendered.bitmap))
                        }
                    }
                    coroutineContext.ensureActive()
                    val previous = owner.resources
                    value = result
                    owner.resources = resources
                    previous?.close()
                } finally {
                    if (owner.resources !== resources) resources.close()
                }
            }
        }
        preview
    }
}
