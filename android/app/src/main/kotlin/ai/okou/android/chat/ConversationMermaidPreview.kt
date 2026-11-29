package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewState
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ImageViewerGroup
import ai.okou.android.artifacts.ImageViewerPage
import ai.okou.android.artifacts.ImageViewerToolbar
import ai.okou.android.updates.updateFocusOutline
import android.graphics.Bitmap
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal const val MermaidChatImageSource = "mermaid-preview"

internal fun mermaidFocusKey(messageBlock: String, path: String) =
    "image/$messageBlock/$path/mermaid"

@Composable
internal fun ConversationMermaidPreview(
    bitmap: Bitmap,
    target: ConversationCodeTarget,
    artifacts: ChatArtifactActions?,
) {
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    val description = stringResource(R.string.conversation_mermaid_diagram)
    val openLabel = stringResource(R.string.conversation_mermaid_open)
    val shape = RoundedCornerShape(8.dp)
    val focusKey = mermaidFocusKey("${target.messageId}/${target.bodyIndex}", target.path)
    val focus = remember { FocusRequester() }
    val openPreview = artifacts?.openPreview
    val restoration =
        if (artifacts?.restoreKey == focusKey)
            Modifier.focusRequester(focus).onGloballyPositioned {
                if (focus.requestFocus()) artifacts.restored()
            }
        else Modifier
    val interaction =
        if (openPreview != null)
            Modifier.clip(shape)
                .focusProperties { canFocus = true }
                .then(restoration)
                .updateFocusOutline(shape, MaterialTheme.colorScheme.onSurface, keyboardOnly = true)
                .clickable(onClickLabel = openLabel, role = Role.Button) {
                    val page =
                        ArtifactPreviewEntry(
                            MermaidChatImageSource,
                            description,
                            localBitmap = bitmap,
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

@Composable
internal fun ChatDiagramViewer(
    bitmap: Bitmap,
    description: String,
    wide: Boolean,
    onBack: () -> Unit,
) {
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
        toolbar = { _, expanded, toggle ->
            ImageViewerToolbar(
                R.string.back,
                onBack,
                wide,
                expanded,
                toggle,
                saveEnabled = false,
                onSave = null,
                onShare = null,
                sharing = false,
                onSource = null,
                links = null,
            )
        },
    ) { _, zoom, viewer, _, modifier ->
        ImageViewerPage(preview, null, description, zoom, viewer, modifier)
    }
}
