package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.copyPlainText
import ai.okou.android.hasSystemClipboardFeedback
import ai.okou.android.rememberPreparationSkeleton
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val ReplyActionTouchSize = 48.dp
internal val ReplyActionTouchInset =
    (ReplyActionTouchSize - ButtonDefaults.ExtraSmallContainerHeight) / 2
private val ReplyIconButtonStartInset =
    (ReplyActionTouchSize - IconButtonDefaults.extraSmallIconSize) / 2
private val UsageHorizontalPadding =
    ButtonDefaults.ExtraSmallContentPadding.calculateStartPadding(LayoutDirection.Ltr)
private val UsageSlotWidth = 88.dp

private enum class ReplyPanel {
    Share,
    Usage,
}

internal fun HistoryMessage.hasCopyableReplyText(): Boolean = blocks.any { block ->
    block.kind == HistoryBlockKind.Text && block.text.isNotBlank()
}

internal fun hasVisibleReplyActions(
    reply: HistoryMessage?,
    canShare: Boolean,
    usageHint: String?,
    usageResult: RunUsageResult?,
): Boolean {
    val credits = usageResult?.usage?.totalCredits
    val waiting = usageHint != null && usageHint != usageResult?.hint && credits == null
    return reply?.hasCopyableReplyText() == true || canShare || credits != null || waiting
}

@Composable
internal fun ConversationReplyActions(
    reply: HistoryMessage?,
    artifacts: ChatArtifactActions?,
    onCopyFeedback: (Int) -> Unit,
    onShare: (() -> Boolean)?,
    shareOpened: Boolean,
    usageHint: String?,
    usageResult: RunUsageResult?,
    onUsage: () -> Unit,
    usageOpened: Boolean,
    active: Boolean = true,
) {
    val copy = reply?.takeIf { it.hasCopyableReplyText() }
    val credits = usageResult?.usage?.totalCredits
    val waiting = usageHint != null && usageHint != usageResult?.hint && credits == null
    if (copy == null && onShare == null && credits == null && !waiting) return

    val shareFocus = remember { FocusRequester() }
    val usageFocus = remember { FocusRequester() }
    var focused by remember { mutableStateOf<ReplyPanel?>(null) }
    var returnFocus by remember { mutableStateOf<ReplyPanel?>(null) }
    val inputMode = LocalInputModeManager.current
    LaunchedEffect(shareOpened, usageOpened, active) {
        if (!active) {
            returnFocus = null
            return@LaunchedEffect
        }
        if (shareOpened || usageOpened) return@LaunchedEffect
        when (returnFocus) {
            ReplyPanel.Share -> if (onShare != null) shareFocus.requestFocus()
            ReplyPanel.Usage -> if (credits != null) usageFocus.requestFocus()
            null -> Unit
        }
        returnFocus = null
    }

    val leadingInset =
        if (copy != null || onShare != null) ReplyIconButtonStartInset else UsageHorizontalPadding
    FlowRow(
        Modifier.testTag("conversation_reply_actions")
            .layout { measurable, constraints ->
                // Use the timeline's side inset to align the glyph without reducing the touch
                // target.
                val inset = leadingInset.roundToPx()
                val actions = measurable.measure(constraints.offset(horizontal = inset))
                layout(constraints.constrainWidth(actions.width - inset), actions.height) {
                    actions.placeRelative(-inset, 0)
                }
            }
            .fillMaxWidth(),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (copy != null) {
            val scope = rememberCoroutineScope()
            val clipboard = LocalClipboard.current
            val imageLabel = stringResource(R.string.artifact_image)
            ReplyIconButton(R.drawable.ic_content_copy, R.string.conversation_copy_reply) {
                scope.launch {
                    clipboard.copyPlainText(copy.copyText(imageLabel, artifacts))
                    if (!hasSystemClipboardFeedback) {
                        onCopyFeedback(R.string.conversation_reply_copied)
                    }
                }
            }
        }
        if (onShare != null) {
            ReplyIconButton(
                R.drawable.ic_share,
                R.string.conversation_share_reply,
                Modifier.focusRequester(shareFocus).onFocusChanged {
                    if (it.isFocused) focused = ReplyPanel.Share
                    else if (focused == ReplyPanel.Share) focused = null
                },
            ) {
                val restore =
                    focused == ReplyPanel.Share && inputMode.inputMode == InputMode.Keyboard
                if (onShare() && restore) returnFocus = ReplyPanel.Share
            }
        }
        if (credits != null) {
            val label = stringResource(R.string.conversation_credit_usage)
            val total = formatRunCredits(credits)
            TextButton(
                onClick = {
                    if (focused == ReplyPanel.Usage && inputMode.inputMode == InputMode.Keyboard) {
                        returnFocus = ReplyPanel.Usage
                    }
                    onUsage()
                },
                modifier =
                    Modifier.heightIn(min = ButtonDefaults.ExtraSmallContainerHeight)
                        .widthIn(min = UsageSlotWidth)
                        .focusRequester(usageFocus)
                        .onFocusChanged {
                            if (it.isFocused) focused = ReplyPanel.Usage
                            else if (focused == ReplyPanel.Usage) focused = null
                        }
                        .semantics {
                            contentDescription = label
                            stateDescription = total
                        },
                colors =
                    ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                contentPadding = ButtonDefaults.ExtraSmallContentPadding,
            ) {
                Row(
                    Modifier.widthIn(min = UsageSlotWidth - UsageHorizontalPadding * 2),
                    horizontalArrangement =
                        Arrangement.spacedBy(ButtonDefaults.ExtraSmallIconSpacing),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painterResource(R.drawable.ic_paid),
                        null,
                        Modifier.size(ButtonDefaults.ExtraSmallIconSize),
                    )
                    Text(
                        total,
                        style =
                            MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    )
                }
            }
        } else if (waiting) {
            Box(
                Modifier.size(width = UsageSlotWidth, height = ReplyActionTouchSize)
                    .padding(start = UsageHorizontalPadding),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (rememberPreparationSkeleton(true, usageHint)) {
                    ChatSkeletonBlock(
                        Modifier.width(UsageSlotWidth - UsageHorizontalPadding * 2)
                            .height(ButtonDefaults.ExtraSmallIconSize)
                            .testTag("conversation_usage_loading"),
                    )
                }
            }
        }
    }
}

@Composable
private fun ReplyIconButton(
    @DrawableRes icon: Int,
    @StringRes label: Int,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .size(IconButtonDefaults.extraSmallContainerSize()),
        colors =
            IconButtonDefaults.iconButtonColors(
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
    ) {
        Icon(
            painterResource(icon),
            stringResource(label),
            Modifier.size(IconButtonDefaults.extraSmallIconSize),
        )
    }
}

private suspend fun HistoryMessage.copyText(
    imageLabel: String,
    artifacts: ChatArtifactActions?,
): String {
    fun authorizedImages() = artifacts?.images?.authorizedNames(artifacts.threadId).orEmpty()

    val text = blocks.filter { it.kind == HistoryBlockKind.Text }
    var authorized: Map<String, String>
    var copy: String
    do {
        authorized = authorizedImages()
        copy =
            withContext(Dispatchers.Default) {
                text.joinToString("\n\n") {
                    conversationMarkdownForCopy(it.text, imageLabel, authorized)
                }
            }
        // An image can lose access while the reply is formatted off the main thread.
    } while (authorized != authorizedImages())
    return copy
}
