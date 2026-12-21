package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactDiagramVisit
import ai.okou.android.artifacts.ArtifactPreviewState
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.artifacts.ImageViewerGroup
import ai.okou.android.artifacts.ImageViewerPage
import ai.okou.android.artifacts.ImageViewerToolbar
import ai.okou.android.artifacts.ViewerMediaSource
import ai.okou.android.artifacts.ViewerPageChrome
import ai.okou.android.artifacts.openDocumentOutputStream
import ai.okou.android.artifacts.rememberLocalPreviewExport
import ai.okou.android.artifacts.shareOriginalFile
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.state.rememberImageViewerExpanded
import android.graphics.Bitmap
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Only an open visit retains a full-size raster, including while the document picker is on top.
class MermaidDiagramVisit(
    val preview: Bitmap,
    private val renderer: ConversationMermaidRenderer,
    private val request: MermaidRenderRequest,
) : ArtifactDiagramVisit {
    var image by mutableStateOf<Bitmap?>(null)
        private set

    internal val pickerTarget: MutableState<String?> = mutableStateOf(null)

    val picking: Boolean
        get() = pickerTarget.value != null

    suspend fun prepare() {
        if (image == null) image = renderer.renderViewer(request) ?: preview
    }
}

private const val DiagramFile = "diagram.png"
private const val PngType = "image/png"

private suspend fun Bitmap.writeDiagram(open: () -> OutputStream?): ArtifactSaveResult =
    withContext(Dispatchers.IO) {
        try {
            if (open()?.use { compress(Bitmap.CompressFormat.PNG, 100, it) } == true)
                ArtifactSaveResult.Saved
            else ArtifactSaveResult.Failed
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ArtifactSaveResult.Failed
        }
    }

@Composable
fun ChatDiagramViewer(
    diagram: MermaidDiagramVisit,
    description: String,
    wide: Boolean,
    onBack: () -> Unit,
    current: () -> Boolean,
    initiallyExpanded: Boolean = false,
) {
    LaunchedWhenInteractive(diagram) { diagram.prepare() }
    val interactive by rememberUpdatedState(LocalDestinationInteractive.current)
    fun canExport() = interactive && current()
    fun canExportImage() = diagram.image != null && canExport()

    val bitmap = diagram.image ?: diagram.preview
    val context = LocalContext.current
    val export =
        rememberLocalPreviewExport(
            activeKey = MermaidChatImageSource,
            pickerTarget = diagram.pickerTarget,
            canStartExport = { canExportImage() },
            acceptSaveDestination = { canExportImage() },
            writeSave = { _, uri ->
                val selected = diagram.image
                if (selected == null) {
                    ArtifactSaveResult.Failed
                } else {
                    selected.writeDiagram { context.contentResolver.openDocumentOutputStream(uri) }
                }
            },
            shouldPublishSaveResult = { _, _ -> current() },
            shouldReportShareFailure = { canExport() },
        )
    val preview =
        remember(bitmap) {
            ArtifactPreviewState(
                MermaidChatImageSource,
                item = null,
                content = ArtifactContent.Image(bitmap),
            )
        }
    ImageViewerGroup(
        rememberPagerState { 1 },
        wide,
        activeUnavailable = false,
        expandedState = rememberImageViewerExpanded(initiallyExpanded),
        toolbar = { expanded, toggle ->
            ImageViewerToolbar(
                UiR.string.okou_back,
                onBack,
                wide,
                expanded,
                toggle,
                saveEnabled = export.enabled && canExportImage(),
                onSave = { export.save(MermaidChatImageSource, DiagramFile, PngType) },
                onShare = {
                    val selected = diagram.image
                    if (selected != null) {
                        export.share(MermaidChatImageSource) {
                            shareOriginalFile(context, DiagramFile, PngType) { file ->
                                val written = selected.writeDiagram { file.outputStream() }
                                if (canExport()) written else ArtifactSaveResult.Denied
                            }
                        }
                    }
                },
                onSource = null,
                links = null,
                scopeTitle = description.takeIf { it.isNotBlank() },
            )
        },
    ) { _, zoom, viewer, _, modifier, animationScale ->
        ImageViewerPage(
            source = ViewerMediaSource.Artifact(preview = preview, model = null),
            description = description,
            zoom = zoom,
            viewer = viewer,
            modifier = modifier,
            animationScale = animationScale,
            chrome =
                ViewerPageChrome(
                    saveResult = export.saveResultFor(MermaidChatImageSource),
                    sharing = export.isSharing(MermaidChatImageSource),
                    shareSnackbar = export.snackbar,
                ),
        )
    }
}
