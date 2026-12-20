package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.core.markdown.R
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.restoreFocusIfKeyboard
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

const val MermaidChatImageSource = "mermaid-preview"

fun mermaidFocusKey(messageBlock: String, path: String) = "image/$messageBlock/$path/mermaid"

data class MermaidPreviewSelection(
    val bitmap: Bitmap,
    val renderer: ConversationMermaidRenderer,
    val request: MermaidRenderRequest,
    val description: String,
    val focusKey: String,
)

data class MermaidPreviewActions(
    val open: ((MermaidPreviewSelection) -> Unit)?,
    val restoreKey: String?,
    val restored: () -> Unit,
    val restoreReply: () -> Unit = restored,
)

@Composable
fun ConversationMermaidPreview(
    bitmap: Bitmap,
    renderer: ConversationMermaidRenderer,
    request: MermaidRenderRequest,
    target: ConversationCodeTarget,
    preview: MermaidPreviewActions?,
) {
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    val description = stringResource(R.string.conversation_mermaid_diagram)
    val openLabel = stringResource(R.string.conversation_mermaid_open)
    val shape = RoundedCornerShape(8.dp)
    val focusKey = mermaidFocusKey("${target.messageId}/${target.bodyIndex}", target.path)
    val inputMode = LocalInputModeManager.current
    val focus = remember { FocusRequester() }
    val interactive = LocalDestinationInteractive.current
    val resumed = rememberDestinationResumed()
    val latestInteractive by rememberUpdatedState(interactive)
    val openPreview = preview?.open
    val restoration =
        if (preview?.restoreKey == focusKey && resumed)
            Modifier.focusRequester(focus).onGloballyPositioned {
                if (latestInteractive && focus.restoreFocusIfKeyboard(inputMode)) preview.restored()
            }
        else Modifier
    val interaction =
        if (openPreview != null)
            Modifier.clip(shape)
                .focusProperties { if (!interactive) canFocus = false }
                .then(restoration)
                .clickable(
                    interactionSource = null,
                    indication = ripple(focusRingShape = shape),
                    onClickLabel = openLabel,
                    role = Role.Button,
                ) {
                    if (!latestInteractive) return@clickable
                    openPreview(
                        MermaidPreviewSelection(bitmap, renderer, request, description, focusKey),
                    )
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
