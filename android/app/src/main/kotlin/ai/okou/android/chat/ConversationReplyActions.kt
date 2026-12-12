package ai.okou.android.chat

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.OkouMotion
import ai.okou.android.R
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.openWebLink
import ai.okou.android.rememberReducedMotion
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

private const val RUN_DEBUG_BASE_URL = "https://debug.okou.ai/runs"

internal fun runDebugUrl(runId: String): HttpUrl =
    RUN_DEBUG_BASE_URL.toHttpUrl().newBuilder().addPathSegment(runId).build()

private val ReplyActionStartInset =
    (IconButtonDefaults.extraSmallContainerSize().width - IconButtonDefaults.extraSmallIconSize) / 2
private val UsageEndPadding = 10.dp
private val UsageVerticalPadding = ButtonDefaults.ExtraSmallContentPadding.calculateTopPadding()
private val UsageContentPadding =
    PaddingValues(
        start = ReplyActionStartInset,
        top = UsageVerticalPadding,
        end = UsageEndPadding,
        bottom = UsageVerticalPadding,
    )
private val UsageSlotWidth = 72.dp
private val ReplyActionTopGap = 4.dp
private val ReplyActionWrappedRowGap = 4.dp

// 6dp lower inset inside the 32dp Extra Small container plus ~2dp optical glyph margin.
internal val ReplyActionEndInset = 8.dp

private enum class ReplyPanel {
    Share,
    Fork,
    Usage,
}

internal fun HistoryMessage.hasCopyableReplyText(): Boolean = blocks.any { block ->
    block.kind == HistoryBlockKind.Text && block.text.isNotBlank()
}

internal fun hasVisibleReplyActions(
    reply: HistoryMessage?,
    canShare: Boolean,
    usageRunId: String?,
    usageResult: RunUsageResult?,
    debugRunId: String? = null,
    canFork: Boolean = false,
): Boolean {
    val debugRun = debugRunId?.takeIf { it.isNotBlank() }
    val credits = usageResult?.usage?.totalCredits
    val waiting = usageRunId != null && usageResult == null
    return debugRun != null ||
        reply?.hasCopyableReplyText() == true ||
        canShare ||
        canFork ||
        credits != null ||
        waiting
}

@Composable
internal fun ConversationReplyActions(
    reply: HistoryMessage?,
    artifacts: ChatArtifactActions?,
    onCopyFeedback: (CopyFeedbackNotice) -> Unit,
    onShare: (() -> Boolean)?,
    shareOpened: Boolean,
    usageRunId: String?,
    usageResult: RunUsageResult?,
    onUsage: () -> Unit,
    usageOpened: Boolean,
    active: Boolean = true,
    debugRunId: String? = null,
    onFork: (() -> Boolean)? = null,
    forkOpened: Boolean = false,
) {
    val debugRun = debugRunId?.takeIf { it.isNotBlank() }
    val copy = reply?.takeIf { it.hasCopyableReplyText() }
    val credits = usageResult?.usage?.totalCredits
    val waiting = usageRunId != null && usageResult == null
    // An empty result can hide the whole toolbar until a refresh supplies the first total.
    val usageModifier =
        key(usageRunId) {
            if (usageRunId == null || rememberReducedMotion()) Modifier
            else {
                val opacity by
                    animateFloatAsState(
                        if (credits == null) 0f else 1f,
                        tween(OkouMotion.Short3, easing = OkouMotion.Enter),
                        label = "reply-credit-usage",
                    )
                Modifier.graphicsLayer { alpha = opacity }
            }
        }
    if (
        debugRun == null &&
            copy == null &&
            onShare == null &&
            onFork == null &&
            credits == null &&
            !waiting
    )
        return

    val forkFocus = remember { FocusRequester() }
    val shareFocus = remember { FocusRequester() }
    val usageFocus = remember { FocusRequester() }
    var focused by remember { mutableStateOf<ReplyPanel?>(null) }
    var returnFocus by
        remember(LocalConversationOverlayEpoch.current) { mutableStateOf<ReplyPanel?>(null) }
    val inputMode = LocalInputModeManager.current
    LaunchedEffect(shareOpened, forkOpened, usageOpened, active) {
        if (!active) {
            returnFocus = null
            return@LaunchedEffect
        }
        if (shareOpened || forkOpened || usageOpened) return@LaunchedEffect
        when (returnFocus) {
            ReplyPanel.Fork -> if (onFork != null) forkFocus.requestFocus()
            ReplyPanel.Share -> if (onShare != null) shareFocus.requestFocus()
            ReplyPanel.Usage -> if (credits != null) usageFocus.requestFocus()
            null -> Unit
        }
        returnFocus = null
    }

    // Compact reply toolbar exception: keep 32dp horizontal pitch while Compose retains 48dp
    // vertical pointer expansion.
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        FlowRow(
            Modifier.padding(top = ReplyActionTopGap)
                .testTag("conversation_reply_actions")
                .layout { measurable, constraints ->
                    // Use the timeline's side inset to align the glyph without clipping its
                    // container.
                    val inset = ReplyActionStartInset.roundToPx()
                    val actions = measurable.measure(constraints.offset(horizontal = inset))
                    layout(constraints.constrainWidth(actions.width - inset), actions.height) {
                        actions.placeRelative(-inset, 0)
                    }
                }
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(ReplyActionWrappedRowGap),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (debugRun != null) {
                val context = LocalContext.current
                val currentDebugRunId by rememberUpdatedState(debugRun)
                val currentBrowserUnavailable by
                    rememberUpdatedState(LocalConversationBrowserUnavailable.current)
                ReplyIconButton(R.drawable.ic_monitoring, R.string.conversation_view_run_logs) {
                    if (!openWebLink(context, runDebugUrl(currentDebugRunId))) {
                        currentBrowserUnavailable?.invoke()
                    }
                }
            }
            if (copy != null) {
                val scope = rememberCoroutineScope()
                val clipboard = LocalClipboard.current
                val imageLabel = stringResource(R.string.artifact_image)
                val timeFormat = LocalMarkdownTimeFormat.current
                val currentOnCopyFeedback by rememberUpdatedState(onCopyFeedback)
                ReplyIconButton(R.drawable.ic_content_copy, R.string.conversation_copy_reply) {
                    scope.launch {
                        val text = copy.copyText(imageLabel, artifacts, timeFormat)
                        clipboard
                            .copyPlainTextWithFeedback(
                                text,
                                R.string.conversation_reply_copied,
                                R.string.conversation_reply_copy_failed,
                            )
                            ?.let(currentOnCopyFeedback)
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
            if (onFork != null) {
                ReplyIconButton(
                    R.drawable.ic_fork_right,
                    R.string.conversation_fork_here,
                    Modifier.focusRequester(forkFocus).onFocusChanged {
                        if (it.isFocused) focused = ReplyPanel.Fork
                        else if (focused == ReplyPanel.Fork) focused = null
                    },
                ) {
                    val restore =
                        focused == ReplyPanel.Fork && inputMode.inputMode == InputMode.Keyboard
                    if (onFork() && restore) returnFocus = ReplyPanel.Fork
                }
            }
            val usageTextStyle =
                MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")
            if (credits != null) {
                val label = stringResource(R.string.conversation_credit_usage)
                val total = formatRunCredits(credits)
                TextButton(
                    onClick = {
                        if (
                            focused == ReplyPanel.Usage && inputMode.inputMode == InputMode.Keyboard
                        ) {
                            returnFocus = ReplyPanel.Usage
                        }
                        onUsage()
                    },
                    modifier =
                        usageModifier
                            .heightIn(min = ButtonDefaults.ExtraSmallContainerHeight)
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
                    contentPadding = UsageContentPadding,
                ) {
                    Row(
                        Modifier.widthIn(
                            min = UsageSlotWidth - ReplyActionStartInset - UsageEndPadding,
                        ),
                        horizontalArrangement =
                            Arrangement.spacedBy(ButtonDefaults.ExtraSmallIconSpacing),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_paid),
                            null,
                            Modifier.size(ButtonDefaults.ExtraSmallIconSize),
                        )
                        Text(total, style = usageTextStyle)
                    }
                }
            } else if (usageRunId != null) {
                // Compose scales line height relative to the font size at large font scales.
                // Measure a digit and round the padding separately, as the button does.
                val measurer = rememberTextMeasurer(cacheSize = 1)
                val digit = measurer.measure("0", usageTextStyle, maxLines = 1)
                val lineHeight = with(LocalDensity.current) { digit.size.height.toDp() }
                Spacer(
                    Modifier.width(if (waiting) UsageSlotWidth else 0.dp)
                        .heightIn(min = ButtonDefaults.ExtraSmallContainerHeight)
                        .padding(vertical = UsageVerticalPadding)
                        .height(maxOf(ButtonDefaults.ExtraSmallIconSize, lineHeight)),
                )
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
        modifier = modifier.size(IconButtonDefaults.extraSmallContainerSize()),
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
    timeFormat: MarkdownTimeFormat?,
): String =
    withCurrentCopyImages(artifacts) { authorized ->
        blocks
            .filter { it.kind == HistoryBlockKind.Text }
            .joinToString("\n\n") { block ->
                conversationMarkdownForCopy(
                    block.text,
                    imageLabel,
                    authorized,
                    timeFormat?.takeIf { block.text.mayContainMarkdownTime() },
                )
            }
    }

internal suspend fun <T> withCurrentCopyImages(
    artifacts: ChatArtifactActions?,
    format: (Map<String, String>) -> T,
): T {
    fun authorizedImages() = artifacts?.images?.authorizedNames(artifacts.threadId).orEmpty()

    var authorized: Map<String, String>
    var copy: T
    do {
        authorized = authorizedImages()
        copy = withContext(Dispatchers.Default) { format(authorized) }
        // An image can lose access while the reply is formatted off the main thread.
    } while (authorized != authorizedImages())
    return copy
}
