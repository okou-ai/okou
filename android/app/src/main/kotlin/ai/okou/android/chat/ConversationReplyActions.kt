package ai.okou.android.chat

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.OkouHaptic
import ai.okou.android.R
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.openWebLink
import ai.okou.android.rememberOkouHaptics
import ai.okou.android.rememberReducedMotion
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

private const val RUN_DEBUG_BASE_URL = "https://debug.okou.ai/runs"

internal fun runDebugUrl(runId: String): HttpUrl =
    RUN_DEBUG_BASE_URL.toHttpUrl().newBuilder().addPathSegment(runId).build()

// iOS `MessageActionBar`: 16dp glyphs in gray-600, 32dp apart, the first glyph on the reply's text
// edge.
private val ReplyActionIconSize = OkouIconSize.inline
private val ReplyActionStartInset =
    (IconButtonDefaults.extraSmallContainerSize().width - ReplyActionIconSize) / 2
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
internal val ReplyActionTopGap = OkouSpace.sm
private val ReplyActionWrappedRowGap = 4.dp

// 6dp lower inset inside the 32dp Extra Small container plus ~2dp optical glyph margin.
internal val ReplyActionEndInset = 8.dp

private enum class ReplyPanel {
    Share,
    Fork,
    Usage,
}

internal data class ResolvedTurnActions(
    val debugRunId: String? = null,
    val copyReply: List<HistoryMessage> = emptyList(),
    val shareReplyId: String? = null,
    val forkMessage: HistoryMessage? = null,
    val feedback: ReplyFeedback? = null,
    val usageRunId: String? = null,
    val usageResult: RunUsageResult? = null,
) {
    val activeDebugRunId: String?
        get() = debugRunId?.takeIf { it.isNotBlank() }

    val activeCopyReply: List<HistoryMessage>?
        get() = copyReply.takeIf { it.any(HistoryMessage::hasCopyableReplyText) }

    val credits: Long?
        get() = if (usageRunId != null) usageResult?.usage?.totalCredits else null

    val waitingForUsage: Boolean
        get() = usageRunId != null && usageResult == null

    val hasNonUsageActions: Boolean
        get() =
            activeDebugRunId != null ||
                activeCopyReply != null ||
                shareReplyId != null ||
                forkMessage != null ||
                feedback != null

    val isVisible: Boolean
        get() = hasNonUsageActions || credits != null || waitingForUsage

    fun withUsage(usageResult: RunUsageResult?): ResolvedTurnActions =
        if (this.usageResult == usageResult) this else copy(usageResult = usageResult)
}

internal fun resolveTurnActions(
    row: ConversationTimelineRow,
    transcript: HistoryTranscript?,
    usageAnchors: Map<Any, String>,
    usageResults: Map<String, RunUsageResult> = emptyMap(),
    debugRunLinksEnabled: Boolean,
    shareSelectionActive: Boolean,
    canShareReply: Boolean,
    canForkReply: Boolean,
    ratingModel: ResponseFeedbackModel? = null,
    ratings: ResponseFeedbackState? = null,
): ResolvedTurnActions? {
    if (shareSelectionActive) return null
    val turnActions = row.turnActions ?: return null
    val reply = turnActions.reply
    val debugRunId = if (debugRunLinksEnabled) turnActions.runId else null
    val shareReplyId =
        if (
            canShareReply &&
                reply != null &&
                reply.phase != ReplyPhase.Replying &&
                transcript != null &&
                reply.message.eligibleForConversationShare(transcript)
        ) {
            reply.message.id
        } else {
            null
        }
    val forkMessage = if (canForkReply) reply?.forkMessage else null
    val usageRunId = usageAnchors[row.key]
    val usageResult = usageRunId?.let { usageResults[it] }
    val run = turnActions.runId
    val feedback =
        if (
            turnActions.latestResponse &&
                run != null &&
                transcript != null &&
                run in transcript.responseRunIds &&
                ratingModel != null &&
                ratings != null
        ) {
            ReplyFeedback(run, ratings, ratingModel)
        } else null
    return ResolvedTurnActions(
        debugRunId = debugRunId,
        copyReply = reply?.results.orEmpty(),
        shareReplyId = shareReplyId,
        forkMessage = forkMessage,
        feedback = feedback,
        usageRunId = usageRunId,
        usageResult = usageResult,
    )
}

@Composable
internal fun ConversationReplyActions(
    actions: ResolvedTurnActions,
    optionsText: () -> OptionsText? = { null },
    artifacts: ChatArtifactActions? = null,
    onCopyFeedback: (CopyFeedbackNotice) -> Unit = {},
    canInvoke: () -> Boolean = { true },
    onShare: (String) -> Boolean = { false },
    shareOpened: Boolean = false,
    onFork: (HistoryMessage) -> Boolean = { false },
    forkOpened: Boolean = false,
    onUsage: (String) -> Unit = {},
    usageOpened: Boolean = false,
    active: Boolean = true,
    topGap: Dp = ReplyActionTopGap,
    htmlPreviewEnabled: Boolean = false,
) {
    val debugRun = actions.activeDebugRunId
    val copy = actions.activeCopyReply
    val shareId = actions.shareReplyId
    val forkTarget = actions.forkMessage
    val usageRunId = actions.usageRunId
    val credits = actions.credits
    val waiting = actions.waitingForUsage
    // An empty result can hide the whole toolbar until a refresh supplies the first total.
    val usageModifier =
        key(usageRunId) {
            if (usageRunId == null || rememberReducedMotion()) Modifier
            else {
                val opacity by
                    animateFloatAsState(
                        if (credits == null) 0f else 1f,
                        OkouMotion.press(),
                        label = "reply-credit-usage",
                    )
                Modifier.graphicsLayer { alpha = opacity }
            }
        }
    if (!actions.isVisible) return

    val moreFocus = remember { FocusRequester() }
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
            ReplyPanel.Fork -> if (forkTarget != null) moreFocus.requestFocus()
            ReplyPanel.Share -> if (shareId != null) shareFocus.requestFocus()
            ReplyPanel.Usage -> if (credits != null) usageFocus.requestFocus()
            null -> Unit
        }
        returnFocus = null
    }

    // Compact reply toolbar exception: keep 32dp horizontal pitch while Compose retains 48dp
    // vertical pointer expansion.
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        FlowRow(
            Modifier.padding(start = ReplyBodyInset, top = topGap)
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
            if (copy != null) {
                val scope = rememberCoroutineScope()
                val copyJob = rememberConversationCopyJob()
                val clipboard = LocalClipboard.current
                val haptics = rememberOkouHaptics()
                val imageLabel = stringResource(ArtifactsR.string.artifact_image)
                val timeFormat = LocalMarkdownTimeFormat.current
                val currentOnCopyFeedback by rememberUpdatedState(onCopyFeedback)
                // As on iOS, a copied reply confirms in place: the glyph is a check for a moment.
                var copiedAt by remember { mutableStateOf<Long?>(null) }
                copiedAt?.let { stamp ->
                    LaunchedEffect(stamp) {
                        delay(OkouMotion.confirmationMillis.toLong())
                        copiedAt = null
                    }
                }
                ReplyIconButton(
                    if (copiedAt != null) UiR.drawable.okou_ic_check
                    else UiR.drawable.okou_ic_content_copy,
                    R.string.conversation_copy_reply,
                    canInvoke,
                ) {
                    copyJob.launch(scope) {
                        val text =
                            copy.copyText(
                                imageLabel,
                                artifacts,
                                timeFormat,
                                optionsText(),
                                htmlPreviewEnabled,
                            )
                        if (text.isEmpty()) {
                            currentOnCopyFeedback(
                                CopyFeedbackNotice(
                                    R.string.conversation_reply_copy_failed,
                                    isError = true,
                                ),
                            )
                            return@launch
                        }
                        val notice =
                            clipboard.copyPlainTextWithFeedback(
                                text,
                                R.string.conversation_reply_copied,
                                R.string.conversation_reply_copy_failed,
                            )
                        if (notice?.isError != true) {
                            copiedAt = System.nanoTime()
                            haptics(OkouHaptic.Success)
                        }
                        notice?.let(currentOnCopyFeedback)
                    }
                }
            }
            if (shareId != null) {
                ReplyIconButton(
                    UiR.drawable.okou_ic_share,
                    R.string.conversation_share_reply,
                    canInvoke,
                    Modifier.focusRequester(shareFocus).onFocusChanged {
                        if (it.isFocused) focused = ReplyPanel.Share
                        else if (focused == ReplyPanel.Share) focused = null
                    },
                ) {
                    val restore =
                        focused == ReplyPanel.Share && inputMode.inputMode == InputMode.Keyboard
                    if (onShare(shareId) && restore) returnFocus = ReplyPanel.Share
                }
            }
            actions.feedback?.let { ReplyFeedbackButtons(it, active, canInvoke) }
            if (debugRun != null || forkTarget != null) {
                ReplyMoreMenu(
                    debugRun,
                    canInvoke,
                    active,
                    Modifier.focusRequester(moreFocus).onFocusChanged {
                        if (it.isFocused) focused = ReplyPanel.Fork
                        else if (focused == ReplyPanel.Fork) focused = null
                    },
                    onFork =
                        forkTarget?.let { target ->
                            {
                                val keyboard = inputMode.inputMode == InputMode.Keyboard
                                if (onFork(target) && keyboard) returnFocus = ReplyPanel.Fork
                            }
                        },
                )
            }
            val usageTextStyle =
                MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")
            if (credits != null) {
                val label = stringResource(UiR.string.okou_credit_usage)
                val total = formatRunCredits(credits)
                TextButton(
                    onClick = {
                        if (!canInvoke()) return@TextButton
                        if (
                            focused == ReplyPanel.Usage && inputMode.inputMode == InputMode.Keyboard
                        ) {
                            returnFocus = ReplyPanel.Usage
                        }
                        if (usageRunId != null) onUsage(usageRunId)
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
                    // `coins` and tabular digits, in the same grey as the actions beside them.
                    colors =
                        ButtonDefaults.textButtonColors(
                            contentColor = LocalOkouColors.current.placeholder,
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
                            Modifier.size(ReplyActionIconSize),
                        )
                        Text(total, style = usageTextStyle)
                    }
                }
            } else if (usageRunId != null) {
                // Compose scales line height relative to the font size at large font scales.
                // Measure a digit and round the padding separately, as the button does.
                val measurer =
                    LocalMarkdownTextMeasurer.current ?: rememberTextMeasurer(cacheSize = 1)
                val digit = measurer.measure("0", usageTextStyle, maxLines = 1)
                val lineHeight = with(LocalDensity.current) { digit.size.height.toDp() }
                Spacer(
                    Modifier.width(if (waiting) UsageSlotWidth else 0.dp)
                        .heightIn(min = ButtonDefaults.ExtraSmallContainerHeight)
                        .padding(vertical = UsageVerticalPadding)
                        .height(maxOf(ReplyActionIconSize, lineHeight)),
                )
            }
        }
    }
}

/** The occasional actions of a turn, kept out of the row the reader uses on every reply. */
@Composable
private fun ReplyMoreMenu(
    debugRunId: String?,
    canInvoke: () -> Boolean,
    active: Boolean,
    modifier: Modifier,
    onFork: (() -> Unit)?,
) {
    var open by remember(LocalConversationOverlayEpoch.current) { mutableStateOf(false) }
    Box {
        ReplyIconButton(
            UiR.drawable.okou_ic_more_vert,
            R.string.conversation_reply_more,
            canInvoke,
            modifier,
        ) {
            open = true
        }
        val context = LocalContext.current
        val browserUnavailable = LocalConversationBrowserUnavailable.current
        val items =
            if (!open || !active) emptyList()
            else
                listOfNotNull(
                    onFork?.let { fork ->
                        WorkspaceMenuItem(
                            stringResource(R.string.conversation_fork_here),
                            R.drawable.ic_fork_right,
                        ) {
                            open = false
                            if (canInvoke()) fork()
                        }
                    },
                    debugRunId?.let { run ->
                        WorkspaceMenuItem(
                            stringResource(R.string.conversation_view_run_logs),
                            UiR.drawable.okou_ic_monitoring,
                        ) {
                            open = false
                            if (canInvoke() && !openWebLink(context, runDebugUrl(run)))
                                browserUnavailable?.invoke()
                        }
                    },
                )
        WorkspaceMenu(
            open,
            items,
            close = { open = false },
            alignment = Alignment.Start,
        )
    }
}

@Composable
private fun ReplyIconButton(
    @DrawableRes icon: Int,
    @StringRes label: Int,
    canInvoke: () -> Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = { if (canInvoke()) onClick() },
        modifier = modifier.size(IconButtonDefaults.extraSmallContainerSize()),
        colors =
            IconButtonDefaults.iconButtonColors(contentColor = LocalOkouColors.current.placeholder),
    ) {
        Icon(painterResource(icon), stringResource(label), Modifier.size(ReplyActionIconSize))
    }
}

internal suspend fun List<HistoryMessage>.copyText(
    imageLabel: String,
    artifacts: ChatArtifactActions?,
    timeFormat: MarkdownTimeFormat?,
    optionsText: OptionsText? = null,
    htmlPreviewEnabled: Boolean = false,
): String =
    withCurrentCopyImages(artifacts) { authorized ->
        flatMap { message ->
                message.blocks.mapIndexedNotNull { index, block ->
                    when (block.kind) {
                        HistoryBlockKind.WorkflowRecap -> block.text
                        HistoryBlockKind.Text ->
                            conversationMarkdownForCopy(
                                    block.text,
                                    imageLabel,
                                    authorized,
                                    timeFormat?.takeIf { block.text.mayContainMarkdownTime() },
                                    messageKey = optionsText?.let { "${message.id}/$index" },
                                    optionsText =
                                        optionsText.takeIf {
                                            message.role == HistoryRole.Assistant
                                        },
                                    streaming = message.streaming,
                                    htmlPreviewEnabled =
                                        htmlPreviewEnabled && message.role == HistoryRole.Assistant,
                                )
                                .takeIf { it.isNotEmpty() }
                        else -> null
                    }
                }
            }
            .joinToString("\n\n")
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
