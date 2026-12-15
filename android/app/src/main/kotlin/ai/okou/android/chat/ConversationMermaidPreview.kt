package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactExportFeedback
import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewState
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.artifacts.ImageViewerGroup
import ai.okou.android.artifacts.ImageViewerPage
import ai.okou.android.artifacts.ImageViewerToolbar
import ai.okou.android.artifacts.shareOriginalFile
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.state.rememberImageViewerExpanded
import ai.okou.android.updateFocusOutline
import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val MermaidChatImageSource = "mermaid-preview"

internal fun mermaidFocusKey(messageBlock: String, path: String) =
    "image/$messageBlock/$path/mermaid"

@Composable
internal fun ConversationMermaidPreview(
    bitmap: Bitmap,
    renderer: ConversationMermaidRenderer,
    request: MermaidRenderRequest,
    target: ConversationCodeTarget,
    artifacts: ChatArtifactActions?,
) {
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    val description = stringResource(R.string.conversation_mermaid_diagram)
    val openLabel = stringResource(R.string.conversation_mermaid_open)
    val shape = RoundedCornerShape(8.dp)
    val focusKey = mermaidFocusKey("${target.messageId}/${target.bodyIndex}", target.path)
    val focus = remember { FocusRequester() }
    val interactive = LocalDestinationInteractive.current
    val resumed = rememberDestinationResumed()
    val latestInteractive by rememberUpdatedState(interactive)
    val openPreview = artifacts?.openPreview
    val restoration =
        if (artifacts?.restoreKey == focusKey && resumed)
            Modifier.focusRequester(focus).onGloballyPositioned {
                if (focus.requestFocus()) artifacts.restored()
            }
        else Modifier
    val interaction =
        if (openPreview != null)
            Modifier.clip(shape)
                .focusProperties { canFocus = interactive }
                .then(restoration)
                .updateFocusOutline(shape, MaterialTheme.colorScheme.onSurface, keyboardOnly = true)
                .clickable(onClickLabel = openLabel, role = Role.Button) {
                    if (!latestInteractive) return@clickable
                    val page =
                        ArtifactPreviewEntry(
                            MermaidChatImageSource,
                            description,
                            diagram = MermaidDiagramVisit(bitmap, renderer, request),
                        )
                    openPreview(ArtifactPreviewVisit(artifacts.threadId, listOf(page), 0), focusKey)
                }
        else Modifier
    BoxWithConstraints(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        val ratio = bitmap.width.toFloat() / bitmap.height
        val width = minOf(maxWidth, 480.dp, 240.dp * ratio)
        val height = width / ratio
        Box(
            Modifier.size(maxOf(width, 48.dp).coerceAtMost(maxWidth), maxOf(height, 48.dp))
                .testTag("conversation_mermaid_preview")
                .then(interaction)
                .semantics { contentDescription = description },
            contentAlignment = Alignment.Center,
        ) {
            Image(image, null, Modifier.size(width, height))
        }
    }
}

// Only an open visit retains a full-size raster, including while the document picker is on top.
internal class MermaidDiagramVisit(
    val preview: Bitmap,
    private val renderer: ConversationMermaidRenderer,
    private val request: MermaidRenderRequest,
) {
    var image by mutableStateOf<Bitmap?>(null)
        private set

    var picking by mutableStateOf(false)
        private set

    fun launchPicker(launch: () -> Unit): Boolean {
        picking = true
        try {
            launch()
            return true
        } catch (_: ActivityNotFoundException) {
            picking = false
        } catch (_: SecurityException) {
            picking = false
        }
        return false
    }

    fun finishPicker(): Bitmap? {
        if (!picking) return null
        picking = false
        return image
    }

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
internal fun ChatDiagramViewer(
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

    val bitmap = diagram.image ?: diagram.preview
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var sharing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<String, ArtifactSaveResult>?>(null) }
    var failure by remember { mutableStateOf<FeedbackReceipt<Int>?>(null) }
    ArtifactExportFeedback(
        snackbar,
        failure,
        dismissFailure = { if (failure === it) failure = null },
        saveResult = result,
        dismissSaved = { if (result === it) result = null },
        copyResult = null,
        dismissCopied = {},
    )
    fun enabled() =
        diagram.image != null &&
            !diagram.picking &&
            !sharing &&
            result?.second != ArtifactSaveResult.Saving &&
            canExport()

    val save =
        rememberLauncherForActivityResult(CreateDocument(PngType)) { uri ->
            val selected = diagram.finishPicker() ?: return@rememberLauncherForActivityResult
            if (uri == null || !canExport()) return@rememberLauncherForActivityResult
            result = MermaidChatImageSource to ArtifactSaveResult.Saving
            scope.launch {
                val outcome = selected.writeDiagram {
                    if (uri.scheme == "content") context.contentResolver.openOutputStream(uri, "wt")
                    else null
                }
                if (current()) result = MermaidChatImageSource to outcome
            }
        }
    fun saveImage() {
        if (!enabled()) return
        result = null
        if (!diagram.launchPicker { save.launch(DiagramFile) }) {
            result = MermaidChatImageSource to ArtifactSaveResult.Failed
        }
    }
    fun shareImage() {
        if (!enabled()) return
        val selected = diagram.image ?: return
        result = null
        sharing = true
        scope.launch {
            val outcome =
                try {
                    shareOriginalFile(context, DiagramFile, PngType) { file ->
                        val written = selected.writeDiagram { file.outputStream() }
                        if (canExport()) written else ArtifactSaveResult.Denied
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    ArtifactSaveResult.Failed
                } finally {
                    sharing = false
                }
            if (outcome != ArtifactSaveResult.Saved && canExport())
                failure = FeedbackReceipt(R.string.artifact_share_failed)
        }
    }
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
        onBack,
        activeUnavailable = false,
        expandedState = rememberImageViewerExpanded(initiallyExpanded),
        toolbar = { expanded, toggle ->
            ImageViewerToolbar(
                R.string.back,
                onBack,
                wide,
                expanded,
                toggle,
                saveEnabled = enabled(),
                onSave = ::saveImage,
                onShare = ::shareImage,
                onSource = null,
                links = null,
            )
        },
    ) { _, zoom, viewer, _, modifier, animationScale ->
        ImageViewerPage(
            preview,
            null,
            description,
            zoom,
            viewer,
            modifier,
            animationScale,
            saveResult = result?.second,
            sharing = sharing,
            shareSnackbar = snackbar,
        )
    }
}
