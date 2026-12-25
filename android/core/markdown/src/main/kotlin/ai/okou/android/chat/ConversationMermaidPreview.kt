package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.core.markdown.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.components.listsandrows.okouFoldTurn
import ai.okou.android.designsystem.components.statusandfeedback.OkouRunningSpinner
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.okouAnimateContentSize
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.restoreFocusIfKeyboard
import android.graphics.Bitmap
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics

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

/**
 * iOS `MessageMermaidView`: a "Diagram" caption with its copy glyph, the chart in a 4:3 frame that
 * opens it full screen, and the source behind a disclosure. Without a [bitmap] yet the frame shows
 * progress.
 */
@Composable
internal fun ConversationDiagram(
    bitmap: Bitmap?,
    renderer: ConversationMermaidRenderer,
    request: MermaidRenderRequest,
    target: ConversationCodeTarget,
    preview: MermaidPreviewActions?,
    onCopySource: (() -> Unit)?,
    copiedSource: Boolean = false,
    sourceExpanded: Boolean,
    onToggleSource: () -> Unit,
    animateSource: Boolean,
    modifier: Modifier = Modifier,
    source: @Composable ColumnScope.() -> Unit,
) {
    val caption = MaterialTheme.typography.labelMedium
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val interactive = LocalDestinationInteractive.current
    Column(
        modifier.fillMaxWidth().padding(vertical = OkouSpace.sm).testTag("conversation_diagram"),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        DisableSelection {
            Row(
                Modifier.fillMaxWidth().heightIn(min = OkouControl.codeHeaderHeight),
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.six),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_account_tree),
                    null,
                    Modifier.size(OkouIconSize.inline),
                    tint = muted,
                )
                Text(
                    stringResource(R.string.conversation_mermaid_caption),
                    Modifier.weight(1f),
                    color = muted,
                    style = caption,
                )
                if (onCopySource != null)
                    ConversationCodeCopyButton(
                        R.string.conversation_mermaid_copy_source,
                        onCopySource,
                        copiedSource,
                    )
            }
        }
        DiagramFrame(bitmap, renderer, request, target, preview)
        Column(
            Modifier.okouAnimateContentSize(
                animationSpec = if (animateSource) OkouMotion.disclosure() else snap(),
            ),
        ) {
            DisableSelection {
                Row(
                    Modifier.fillMaxWidth()
                        .heightIn(min = OkouControl.minimumTarget)
                        .focusProperties { if (!interactive) canFocus = false }
                        .clickable(role = Role.Button, onClick = onToggleSource)
                        .semantics {
                            val toggle = {
                                onToggleSource()
                                true
                            }
                            if (sourceExpanded) collapse(action = toggle)
                            else expand(action = toggle)
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.conversation_mermaid_source),
                        Modifier.weight(1f),
                        color = muted,
                        style = caption,
                    )
                    OkouRowChevron(Modifier.okouFoldTurn(sourceExpanded))
                }
            }
            if (sourceExpanded) source()
        }
    }
}

@Composable
private fun DiagramFrame(
    bitmap: Bitmap?,
    renderer: ConversationMermaidRenderer,
    request: MermaidRenderRequest,
    target: ConversationCodeTarget,
    preview: MermaidPreviewActions?,
) {
    val description = stringResource(R.string.conversation_mermaid_diagram)
    val openLabel = stringResource(R.string.conversation_mermaid_open)
    val shape = RoundedCornerShape(OkouRadius.control)
    val focusKey = mermaidFocusKey("${target.messageId}/${target.bodyIndex}", target.path)
    val inputMode = LocalInputModeManager.current
    val focus = remember { FocusRequester() }
    val interactive = LocalDestinationInteractive.current
    val resumed = rememberDestinationResumed()
    val latestInteractive by rememberUpdatedState(interactive)
    val openPreview = preview?.open?.takeIf { bitmap != null }
    val restoration =
        if (bitmap != null && preview?.restoreKey == focusKey && resumed)
            Modifier.focusRequester(focus).onGloballyPositioned {
                if (latestInteractive && focus.restoreFocusIfKeyboard(inputMode)) preview.restored()
            }
        else Modifier
    val interaction =
        if (openPreview != null && bitmap != null)
            Modifier.focusProperties { if (!interactive) canFocus = false }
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
    Box(
        Modifier.fillMaxWidth()
            .aspectRatio(4f / 3f)
            .clip(shape)
            .background(LocalOkouColors.current.fillHover)
            .testTag(
                if (bitmap != null) "conversation_mermaid_preview"
                else "conversation_mermaid_loading",
            )
            .then(interaction)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap == null) {
            OkouRunningSpinner()
        } else {
            Image(
                remember(bitmap) { bitmap.asImageBitmap() },
                null,
                Modifier.fillMaxSize().padding(OkouSpace.sm),
            )
            if (openPreview != null)
                Icon(
                    painterResource(UiR.drawable.okou_ic_fullscreen),
                    null,
                    Modifier.align(Alignment.BottomEnd)
                        .padding(OkouSpace.sm)
                        .size(OkouIconSize.toolbar),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
        }
    }
}
