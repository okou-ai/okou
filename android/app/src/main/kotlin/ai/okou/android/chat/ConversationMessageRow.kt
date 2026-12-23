package ai.okou.android.chat

import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.R
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatCardDefaults
import ai.okou.android.designsystem.components.content.ChatCardHeader
import ai.okou.android.designsystem.components.content.ChatCardSurface
import ai.okou.android.designsystem.components.statusandfeedback.OkouBannerAction
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberPendingInteraction
import ai.okou.android.rememberReducedMotion
import ai.okou.android.state.rememberEarlierRepliesExpanded
import ai.okou.android.state.rememberSlowSendShown
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal sealed interface ConversationTimelineRow {
    val key: String
    val turnActions: ConversationTurnActions?
        get() = null
}

internal data class ConversationMessage(
    val results: List<HistoryMessage>,
    val work: List<HistoryMessage> = emptyList(),
    val firstMessageId: String = results.first().id,
    private val replyAnchorId: String? = null,
    val preview: ComposerMessagePreview? = null,
    val summary: ReplySummary? = null,
    val feedbackHeaderPhase: ReplyPhase? = null,
    val failureEventIds: List<String> = emptyList(),
    override val turnActions: ConversationTurnActions? = null,
) : ConversationTimelineRow {
    constructor(message: HistoryMessage) : this(listOf(message))

    val message = results.last()

    override val key: String
        get() =
            failureEventIds.firstOrNull()
                ?: message.inputOriginId
                ?: replyAnchorId
                ?: firstMessageId

    fun includes(id: String?) =
        id != null &&
            (message.inputOriginId == id ||
                id in failureEventIds ||
                results.any { it.id == id } ||
                work.any { it.id == id })
}

@Composable
internal fun ConversationMessageRow(
    entry: ConversationMessage,
    artifactActions: ChatArtifactActions? = null,
    retryRejectedSend: (() -> Unit)? = null,
    findHighlight: ConversationFindHighlight? = null,
    links: ConversationLinkActions? = null,
    code: ConversationCodeActions? = null,
    actionContext: ConversationActionContext? = null,
    avatarPlayback: ReplyAvatarPlayback? = null,
    beforeEarlierRepliesResize: () -> Unit = {},
    beforeDiagramResize: () -> Unit = {},
    motion: ConversationMotion = ConversationMotion.Immediate,
    onQuoteSelection: ((ComposerFeedbackSelection) -> Boolean)? = null,
    onForkSelection: ((HistoryMessage, ComposerFeedbackSelection) -> Boolean)? = null,
    avatarInset: Dp = 0.dp,
    optionsText: OptionsText? = null,
    failureContent: @Composable (HistoryMessage) -> Unit = { ConversationFailureCard(it) },
) {
    val message = entry.message
    val codeActions = code?.copy(beforeDiagramResize = beforeDiagramResize)
    when {
        message.role == HistoryRole.User ->
            Box(
                Modifier.fillMaxWidth().testTag("message_${message.id}"),
                contentAlignment = Alignment.CenterEnd,
            ) {
                val attachments = message.blocks.mapNotNull { it.attachment }
                Column(
                    Modifier.fillMaxWidth(.85f),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    message.trigger?.let { ConversationTriggerSource(message.id, it.origin, links) }
                    if (message.trigger != null && message.blocks.isEmpty()) return@Column
                    OutgoingMessageBubble(entry, attachments, artifactActions, findHighlight, links)
                    if (message.rejected) DeliveryFailure(retryRejectedSend)
                }
            }
        message.hasReplyBody() ->
            Column(Modifier.fillMaxWidth().testTag("message_${message.id}")) {
                val replyActions = artifactActions?.withReplyCardFocus(entry)
                val belowHeader = motion.entrance(entry, ConversationEntrance.ReplyBelowHeader)
                val summary = entry.summary
                val work = entry.work
                val shownSummary = summary?.takeIf { it.hasContent(work.size) }
                var expanded by rememberEarlierRepliesExpanded()
                // Search and returning from a page show the work at once; only the reader's own
                // tap unfolds it, on the chevron's motion.
                var unfolds by remember { mutableStateOf(false) }
                // iOS: the avatar shares the work summary's line instead of taking its own.
                ConversationReplyHeader(
                    avatarPlayback,
                    phase = summary?.phase,
                    startInset = avatarInset,
                    trailing =
                        shownSummary?.let {
                            {
                                ConversationReplySummary(
                                    it,
                                    work.size,
                                    expanded,
                                    Modifier.weight(1f, fill = false)
                                        .conversationEntrance(belowHeader),
                                ) {
                                    beforeEarlierRepliesResize()
                                    unfolds = true
                                    expanded = !expanded
                                }
                            }
                        },
                )
                if (summary != null) {
                    if (findHighlight?.reveal != null) {
                        val targetId = findHighlight.messageId
                        LaunchedEffect(targetId) {
                            if (work.any { it.id == targetId }) expanded = true
                        }
                    }
                    val returningReply =
                        imageFocusReply(replyActions?.restoreKey ?: links?.restoreKey)
                            ?: markdownLinkFocusReply(links?.restoreKey)
                            ?: code?.returning?.target?.messageId
                    if (returningReply != null) {
                        LaunchedEffect(returningReply, work) {
                            if (work.any { it.id == returningReply }) expanded = true
                        }
                    }
                    if (work.isNotEmpty())
                        WorkDisclosure(
                            expanded,
                            animate = unfolds,
                            beforeResize = beforeEarlierRepliesResize,
                        ) {
                            ConversationReplyTimeline {
                                for (earlier in work) {
                                    key(earlier.id) {
                                        Column(Modifier.testTag("message_${earlier.id}")) {
                                            MessageBody(
                                                earlier,
                                                earlierReply = true,
                                                artifactActions = replyActions,
                                                findHighlight =
                                                    findHighlight?.takeIf {
                                                        it.messageId == earlier.id
                                                    },
                                                links = links,
                                                beforeParsedLayout = beforeEarlierRepliesResize,
                                                code = codeActions,
                                                actionContext = actionContext,
                                                optionsText = optionsText,
                                                onQuoteSelection = onQuoteSelection,
                                                onForkSelection = onForkSelection,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                }
                val entrance =
                    belowHeader ?: motion.entrance(entry, ConversationEntrance.LatestBody)
                // A tap belongs to the reply even if a new result moves the artifact to the footer.
                val pendingMedia = rememberPendingInteraction<ReplyMediaOpen>(entry.key)
                Column(Modifier.fillMaxWidth().padding(start = ReplyBodyInset)) {
                    for ((index, result) in entry.results.withIndex()) {
                        val last = result === message
                        key(result.id) {
                            MessageBody(
                                result,
                                followsCard = index > 0,
                                artifactActions = if (last) replyActions else null,
                                artifactTurnKey = entry.key,
                                pendingMedia = pendingMedia,
                                earlier = if (last) entry.work else emptyList(),
                                findHighlight = findHighlight?.takeIf { it.messageId == result.id },
                                links = links,
                                code = codeActions,
                                actionContext = actionContext,
                                optionsText = optionsText,
                                onQuoteSelection = onQuoteSelection,
                                onForkSelection = onForkSelection,
                                modifier =
                                    if (last)
                                        Modifier.conversationEntrance(
                                            entrance,
                                            lift = belowHeader != null,
                                        )
                                    else Modifier.testTag("message_${result.id}"),
                            )
                        }
                    }
                }
            }
        else ->
            Column(Modifier.fillMaxWidth().testTag("message_${message.id}")) {
                // iOS keeps the failure card or stopped status 8dp under the avatar, the header's
                // own gap.
                if (entry.feedbackHeaderPhase != null) {
                    ConversationReplyHeader(phase = entry.feedbackHeaderPhase)
                }
                when (message.status) {
                    "run.failed",
                    "output.error" -> failureContent(message)
                    else -> {
                        MessageStatus(message)
                        if (message.blocks.isNotEmpty()) MessageBody(message, compact = true)
                    }
                }
            }
    }
}

@Composable
private fun OutgoingMessageBubble(
    entry: ConversationMessage,
    attachments: List<ChatAttachmentReference>,
    artifactActions: ChatArtifactActions?,
    findHighlight: ConversationFindHighlight?,
    links: ConversationLinkActions?,
) {
    val message = entry.message
    val colors = MaterialTheme.colorScheme
    val slowSend = entry.preview != null && rememberSlowSend(message.id)
    val showsSending = slowSend && entry.preview.sending && !message.rejected
    Box(Modifier.wrapContentWidth(Alignment.End)) {
        val status =
            when {
                message.rejected -> stringResource(R.string.history_rejected)
                showsSending -> stringResource(UiR.string.composer_sending)
                else -> null
            }
        val returnKey = artifactActions?.restoreKey
        val missingAttachment =
            attachmentFocusMessage(returnKey) == entry.key &&
                attachments.withIndex().none { (index, attachment) ->
                    attachment.matchesAttachmentFocus(returnKey, entry.key, index)
                }
        val keyboardMode = LocalInputModeManager.current.inputMode == InputMode.Keyboard
        val messageFocus = remember { FocusRequester() }
        val hasBody = message.blocks.any { it.kind != HistoryBlockKind.Attachment }
        // iOS `UserMessageView`: attachments stand on their own above the text, without a fill,
        // 8dp over a gray-200 bubble at the chat radius with a 14dp inset.
        Column(
            modifier =
                Modifier.testTag("message_body_${message.id}")
                    .then(
                        if (status == null) Modifier
                        else Modifier.semantics { stateDescription = status },
                    )
                    .then(
                        if (missingAttachment)
                            Modifier.focusRequester(messageFocus).focusable().onGloballyPositioned {
                                if (!keyboardMode || messageFocus.requestFocus())
                                    artifactActions?.restored?.invoke()
                            }
                        else Modifier,
                    ),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        ) {
            if (attachments.isNotEmpty())
                ChatMessageAttachments(
                    entry.key,
                    attachments,
                    artifactActions,
                    entry.preview?.attachmentFiles.orEmpty(),
                )
            if (hasBody) {
                Surface(
                    Modifier.sendDestination(LocalSendMotion.current, message.sendIdentity),
                    shape = RoundedCornerShape(OkouRadius.chat),
                    color = LocalOkouColors.current.tokens.gray200,
                    contentColor = colors.onSurface,
                ) {
                    Column(
                        Modifier.padding(UserBubbleInset),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        MessageBody(message, findHighlight = findHighlight, links = links)
                        MessageStatus(message)
                    }
                }
            } else {
                MessageStatus(message)
            }
        }
        if (showsSending) {
            // iOS keeps the sending mark 8dp before the bubble, on its first line.
            val lineHeight =
                with(LocalDensity.current) { MaterialTheme.typography.bodyLarge.lineHeight.toDp() }
            SendingIndicator(
                Modifier.align(Alignment.TopStart)
                    .offset(
                        x = -(DeliveryIndicatorSize + OkouSpace.sm),
                        y =
                            if (hasBody) UserBubbleInset + (lineHeight - DeliveryIndicatorSize) / 2
                            else 0.dp,
                    ),
            )
        }
    }
}

private fun replyBlockSpacing(betweenCards: Boolean) =
    if (betweenCards) MarkdownCardSpacing else MarkdownBlockSpacing

internal val UserBubbleInset = 14.dp
private val DeliveryIndicatorSize = 16.dp

// iOS draws Okou's avatar alone on the line above the reply, 8dp over its text; the avatar names
// the speaker, so no name label sits beside it.
internal val ReplyHeaderMinimumHeight = ReplyAvatarSize
internal val ReplyHeaderItemSpacing = 8.dp
internal val ReplyHeaderBodyGap = 8.dp
// iOS `assistantLeadingInset`: reply text, its actions and the finish line sit a step inside the
// avatar's edge; cards and the avatar keep the page margin.
internal val ReplyBodyInset = OkouSpace.six
// A 48dp touch target may reach this far above and below the 28dp avatar line.
private val ReplyLineTouchOverflow = (OkouControl.minimumTarget - ReplyHeaderMinimumHeight) / 2

/** Unfolds the work under its summary, keeping the reply's top in place on every frame. */
@Composable
private fun WorkDisclosure(
    expanded: Boolean,
    animate: Boolean,
    beforeResize: () -> Unit,
    content: @Composable () -> Unit,
) {
    val state = remember { MutableTransitionState(expanded) }
    state.targetState = expanded
    val motion = animate && !rememberReducedMotion()
    if (motion && !state.isIdle) {
        val resize by rememberUpdatedState(beforeResize)
        LaunchedEffect(Unit) { while (true) withFrameNanos { resize() } }
    }
    AnimatedVisibility(
        state,
        enter =
            if (motion)
                expandVertically(OkouMotion.disclosure(), Alignment.Top) +
                    fadeIn(OkouMotion.disclosure())
            else EnterTransition.None,
        exit =
            if (motion)
                shrinkVertically(OkouMotion.disclosure(), Alignment.Top) +
                    fadeOut(OkouMotion.disclosure())
            else ExitTransition.None,
        label = "Work steps",
    ) {
        content()
    }
}

/**
 * Centres a control on the avatar's line without growing it: its touch padding overflows the line
 * by up to [ReplyLineTouchOverflow] on each side, so the avatar keeps one position whether it
 * stands alone or shares its line with the work summary or the activity row.
 */
internal fun Modifier.onReplyLine(): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minHeight = 0))
    val visible = placeable.height - 2 * ReplyLineTouchOverflow.roundToPx()
    val line = maxOf(visible, ReplyHeaderMinimumHeight.roundToPx(), constraints.minHeight)
    val height = minOf(line, placeable.height)
    layout(placeable.width, height) { placeable.placeRelative(0, (height - placeable.height) / 2) }
}

@Composable
internal fun ConversationReplyHeader(
    avatarPlayback: ReplyAvatarPlayback? = null,
    phase: ReplyPhase? = null,
    inline: Boolean = false,
    startInset: Dp = 0.dp,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        (if (inline) Modifier else Modifier.fillMaxWidth().padding(bottom = ReplyHeaderBodyGap))
            .padding(start = startInset)
            .heightIn(min = ReplyHeaderMinimumHeight)
            .testTag("conversation_reply_header"),
        horizontalArrangement = Arrangement.spacedBy(ReplyHeaderItemSpacing),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The avatar names the speaker for TalkBack, as the visible "Okou" label used to.
        ConversationReplyAvatar(phase, avatarPlayback, stringResource(UiR.string.app_name))
        if (trailing != null) {
            Row(
                Modifier.weight(1f, fill = false).onReplyLine(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                trailing()
            }
        }
    }
}

private val ActivityIndicatorSize = OkouIconSize.inline

@Composable
internal fun ConversationActivity(
    label: String,
    modifier: Modifier = Modifier,
    runningFrame: LongState? = null,
    alignTail: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
) {
    val metaFontSize = MaterialTheme.typography.bodyMedium.fontSize
    val endSpace =
        if (alignTail) {
            Modifier.layout { measurable, constraints ->
                val row = measurable.measure(constraints)
                val visibleHeight = maxOf(ActivityIndicatorSize.toPx(), metaFontSize.toPx())
                val belowContent = ((row.height - visibleHeight) / 2).roundToInt()
                val space =
                    (ConversationTaskEndSpace.roundToPx() -
                            ConversationActivityEndInset.roundToPx() -
                            belowContent)
                        .coerceAtLeast(0)
                layout(row.width, constraints.constrainHeight(row.height + space)) {
                    row.placeRelative(0, 0)
                }
            }
        } else Modifier
    Row(
        endSpace
            .then(modifier)
            .fillMaxWidth()
            .padding(start = if (leading == null) ReplyBodyInset else 0.dp)
            .heightIn(min = if (leading != null) ReplyHeaderMinimumHeight else OkouSpace.xxl),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading?.invoke()
        Box(Modifier.size(ActivityIndicatorSize), contentAlignment = Alignment.Center) {
            // iOS `OkouThinkingMark`, queued or running; it holds still without a running clock.
            ConversationThinkingMark(runningFrame)
        }
        // iOS activity line: subheadline in muted-foreground.
        ConversationMeta(
            label,
            Modifier.weight(1f),
            maxLines = 1,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
internal fun ConversationMeta(
    text: String,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    style: TextStyle = MaterialTheme.typography.bodySmall,
) {
    Text(
        text,
        modifier,
        style = style,
        color = color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun MessageBody(
    message: HistoryMessage,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    earlierReply: Boolean = false,
    followsCard: Boolean = false,
    artifactActions: ChatArtifactActions? = null,
    artifactTurnKey: String = message.id,
    pendingMedia: MutableState<ReplyMediaOpen?> = rememberPendingInteraction(artifactTurnKey),
    earlier: List<HistoryMessage> = emptyList(),
    findHighlight: ConversationFindHighlight? = null,
    links: ConversationLinkActions? = null,
    beforeParsedLayout: (() -> Unit)? = null,
    code: ConversationCodeActions? = null,
    fillBubbleWidth: Boolean = false,
    actionContext: ConversationActionContext? = null,
    optionsText: OptionsText? = null,
    onQuoteSelection: ((ComposerFeedbackSelection) -> Boolean)? = null,
    onForkSelection: ((HistoryMessage, ComposerFeedbackSelection) -> Boolean)? = null,
) {
    val typography = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    val markdownHighlight = findHighlight?.takeIf {
        message.role == HistoryRole.Assistant && !message.isWorkflowRecap
    }
    val bodyHighlight = findHighlight.takeUnless { markdownHighlight != null }
    val sourceFocus = artifactActions?.restoreKey ?: links?.restoreKey
    val imageRestore = imageFocusReply(sourceFocus) == message.id
    val linkRestore = markdownLinkFocusReply(links?.restoreKey) == message.id
    val codeRestore = code?.returning?.takeIf { it.target.messageId == message.id }
    val replyFocus = remember { FocusRequester() }
    val keyboardMode = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    var restoredReplyFocus by remember { mutableStateOf(false) }
    val restoreCodeReply: () -> Unit = {
        if (code != null && codeRestore != null && (!keyboardMode || replyFocus.requestFocus())) {
            code.restored(codeRestore)
        }
    }
    if (codeRestore != null) {
        LaunchedEffect(codeRestore, message.blocks) {
            if (
                message.blocks.getOrNull(codeRestore.target.bodyIndex)?.kind !=
                    HistoryBlockKind.Text
            )
                restoreCodeReply()
        }
    }
    val restoreLinkReply: () -> Unit = {
        if (links != null && linkRestore && (!keyboardMode || replyFocus.requestFocus())) {
            links.restored()
        }
    }
    if (linkRestore) {
        LaunchedEffect(links?.restoreKey, message.blocks) {
            val section =
                links
                    ?.restoreKey
                    ?.substringAfter("${message.id}/", "")
                    ?.substringBefore('/')
                    ?.toIntOrNull()
            if (
                section == null ||
                    message.role != HistoryRole.Assistant ||
                    message.blocks.getOrNull(section)?.kind != HistoryBlockKind.Text
            ) {
                restoreLinkReply()
            }
        }
    }
    val (markdown, layoutCurrent) =
        if (message.role == HistoryRole.Assistant)
            rememberReplyMarkdown(
                message.id,
                message.blocks,
                earlier,
                artifactActions,
                links != null,
                code != null,
                message.streaming,
                actionContext,
                beforeParsedLayout,
                readOnlyOptions = optionsText,
            )
        else null to true
    if (followsCard) {
        Spacer(Modifier.height(replyBlockSpacing(markdown?.startsWithCard == true)))
    }
    val group = markdown?.footer ?: ReplyArtifactGroup()
    val missingTurnCard = artifactActions?.takeIf { actions ->
        !earlierReply &&
            layoutCurrent &&
            actions.openPreview != null &&
            actions.images != null &&
            artifactCardFocusTurn(actions.restoreKey) == artifactTurnKey &&
            group.cards.none {
                it.turnFocusKey(artifactTurnKey) == actions.restoreKey
            }
    }
    if (missingTurnCard != null) {
        LaunchedEffect(missingTurnCard.restoreKey) {
            if (!keyboardMode || replyFocus.requestFocus()) missingTurnCard.restored()
        }
    }
    val returnActions =
        if (!imageRestore) artifactActions
        else
            artifactActions?.let { actions ->
                actions.copy(
                    restoreReply = {
                        if (!keyboardMode || replyFocus.requestFocus()) {
                            if (actions.restoreKey != null) actions.restored()
                            else links?.restored?.invoke()
                        }
                    },
                )
            }
    if (imageRestore && returnActions != null) {
        LaunchedEffect(sourceFocus, message.blocks) {
            val section =
                sourceFocus
                    ?.substringAfter("image/${message.id}/")
                    ?.substringBefore('/')
                    ?.toIntOrNull()
            if (section == null || message.blocks.getOrNull(section)?.kind != HistoryBlockKind.Text)
                returnActions.restoreReply()
        }
    }
    var request by pendingMedia
    val openPreview = returnActions?.openPreview
    val images = returnActions?.images
    val replyArtifacts =
        if (openPreview != null && images != null && markdown != null)
            returnActions.copy(
                openInlineImage = { source, key ->
                    request = ReplyMediaOpen(message.id, markdown, source, key, autoPlay = false)
                },
                openInlineVideo = { source, key ->
                    request = ReplyMediaOpen(message.id, markdown, source, key, autoPlay = true)
                },
            )
        else returnActions
    val openReplyItem = replyArtifacts?.openInlineImage
    val replyLinks =
        if (links != null && openReplyItem != null) {
            links.copy(
                open = { link, key ->
                    val artifact = link.replyArtifact()
                    if (artifact != null) openReplyItem(artifact.previewLink, "link/$key")
                    else links.open(link, key)
                },
            )
        } else links
    val opening = request
    if (opening != null && openPreview != null && images != null) {
        val threadId = returnActions.threadId
        LaunchedEffect(opening, images, threadId, links?.canOpenNonMail) {
            val candidates =
                withContext(Dispatchers.Default) {
                    opening.orderedPages(artifactTurnKey) { links?.canOpen(it) == true }
                }
            if (request !== opening) return@LaunchedEffect
            val key = opening.focusKey
            val unavailable = images.unavailableSources(threadId)
            val pages = candidates.filter { (focus, page) ->
                focus == key ||
                    (page.source !in unavailable &&
                        (inlineImageSource(page.source) ?: page.source) !in unavailable)
            }
            val start = pages.indexOfFirst { (focus, page) ->
                focus == key && page.source == opening.source
            }
            request = null
            if (start >= 0) {
                val names = images.authorizedNames(threadId)
                val gallery = pages.map { (_, page) ->
                    val description = page.description.ifBlank { names[page.source].orEmpty() }
                    val item =
                        if (page.item == null && images.isKnownVideo(threadId, page.source)) {
                            ArtifactItem(page.source, description, ArtifactKind.Video, null)
                        } else page.item
                    page.copy(description = description, item = item)
                }
                openPreview(
                    ArtifactPreviewVisit(
                        threadId,
                        gallery,
                        start,
                        autoPlayInitial = opening.autoPlay,
                        scopeTitleRes = R.string.artifact_scope_reply_content,
                    ),
                    key,
                )
            }
        }
    }
    val highlighted = bodyHighlight?.target?.highlighted == true
    val foreground =
        when {
            highlighted -> colors.onSecondaryContainer
            compact -> colors.onSurfaceVariant
            else -> colors.onSurface
        }
    val mutedForeground = if (highlighted) colors.onSecondaryContainer else colors.onSurfaceVariant
    val quoteBorderColor = if (highlighted) colors.onSecondaryContainer else colors.outlineVariant
    val style =
        when {
            earlierReply -> typography.bodyMedium.copy(color = colors.onSurfaceVariant)
            compact -> typography.bodyMedium
            else -> typography.bodyLarge
        }
    val multiQuoteSizing =
        if (
            message.role == HistoryRole.User &&
                message.blocks.count { it.kind == HistoryBlockKind.Feedback } > 1
        ) {
            // Inline math needs the actual viewport to cap its placeholder width.
            if (fillBubbleWidth || message.blocks.any { it.feedback?.mayRenderMath() == true })
                Modifier.fillMaxWidth()
            else Modifier.width(IntrinsicSize.Max)
        } else Modifier
    val bodyContent: @Composable () -> Unit = {
        Column(
            modifier
                .then(multiQuoteSizing)
                .conversationFindHighlight(bodyHighlight)
                .then(
                    if (
                        imageRestore ||
                            linkRestore ||
                            missingTurnCard != null ||
                            codeRestore != null ||
                            restoredReplyFocus
                    )
                        Modifier.focusRequester(replyFocus)
                            .onFocusChanged { restoredReplyFocus = it.isFocused }
                            .focusable()
                    else Modifier,
                ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (message.role == HistoryRole.User) {
                UserMessageBlocks(
                    blocks = message.blocks,
                    style = style,
                    foreground = foreground,
                    mutedForeground = mutedForeground,
                    quoteBorderColor = quoteBorderColor,
                    trigger = message.trigger,
                    links = links,
                    linkKey = message.id,
                )
            } else {
                for ((index, block) in (markdown?.blocks ?: message.blocks).withIndex()) {
                    when (block.kind) {
                        HistoryBlockKind.Unsupported ->
                            ConversationMeta(
                                stringResource(R.string.history_unsupported),
                                color = mutedForeground,
                            )
                        HistoryBlockKind.Reference,
                        HistoryBlockKind.Feedback ->
                            ConversationMeta(
                                block.title ?: stringResource(R.string.history_reference),
                                color = mutedForeground,
                            )
                        HistoryBlockKind.QuestionAnswer ->
                            UserQuestionAnswerBlock(
                                answer = checkNotNull(block.questionAnswer),
                                bodyStyle = style,
                                foreground = foreground,
                                mutedForeground = mutedForeground,
                            )
                        HistoryBlockKind.Voice -> VoiceMessagePlayer(block.voiceClipIds)
                        HistoryBlockKind.WorkflowRecap ->
                            WorkflowRecapCard(checkNotNull(block.workflowRecap), message.id, links)
                        HistoryBlockKind.Attachment -> Unit
                        HistoryBlockKind.Error ->
                            Text(block.text, style = style, color = foreground)
                        HistoryBlockKind.Text ->
                            if (markdown != null)
                                markdown.Content(
                                    index,
                                    layoutCurrent,
                                    style,
                                    replyArtifacts,
                                    "${message.id}/$index",
                                    artifactTurnKey,
                                    markdownHighlight?.takeIf {
                                        it.target.bodyIndex == null || it.target.bodyIndex == index
                                    },
                                    replyLinks,
                                    compactReply = earlierReply,
                                    code =
                                        code?.let {
                                            ConversationCodeBody(
                                                it,
                                                message.id,
                                                index,
                                                restoreCodeReply,
                                            )
                                        },
                                    restoreLinkReply = restoreLinkReply,
                                )
                            else Text(block.text, style = style, color = foreground)
                    }
                }
            }
        }
    }
    val selectableReply = message.canQuoteSelection()
    val canQuote = onQuoteSelection != null && selectableReply
    val canFork = onForkSelection != null && selectableReply && message.canFork()
    val selectionState = remember(message.id) { SelectionState() }
    val context = LocalContext.current
    val inputModeManager = LocalInputModeManager.current
    val selectAllLabel =
        if (canQuote || canFork) stringResource(android.R.string.selectAll) else null
    val quoteLabel = if (canQuote) stringResource(R.string.conversation_selection_quote) else null
    val forkLabel = if (canFork) stringResource(R.string.conversation_selection_fork) else null
    SelectionContainer(
        state = selectionState,
        modifier =
            if ((canQuote || canFork) && selectAllLabel != null) {
                Modifier.conversationSelectionContextMenu(
                    selectionState = selectionState,
                    context = context,
                    selectAllLabel = selectAllLabel,
                    inputModeManager = inputModeManager,
                    quoteLabel = quoteLabel,
                    forkLabel = forkLabel,
                    eventId = message.id,
                    onQuote = if (canQuote) onQuoteSelection else null,
                    onFork =
                        if (canFork) {
                            { selection -> onForkSelection(message, selection) }
                        } else null,
                )
            } else Modifier,
        content = bodyContent,
    )
    if (replyArtifacts != null && group.cards.isNotEmpty()) {
        RemainingReplyArtifacts(
            group.cards,
            artifactTurnKey,
            if (layoutCurrent) replyArtifacts else replyArtifacts.copy(restoreKey = null),
            Modifier.padding(top = replyBlockSpacing(group.followsCard)),
        )
    }
}

@Composable
internal fun UserMessageBlocks(
    blocks: List<HistoryBlock>,
    style: TextStyle,
    foreground: Color,
    mutedForeground: Color,
    quoteBorderColor: Color,
    trigger: HistoryTrigger?,
    forShare: Boolean = false,
    links: ConversationLinkActions? = null,
    linkKey: String = "",
) {
    // Attachments render together in ChatMessageAttachments below the text body, so omit them here
    // to match Web's bodyParts grouping across inline runs and consecutive feedback quotes.
    val visible = blocks.filterNot { it.kind == HistoryBlockKind.Attachment }
    var index = 0
    while (index < visible.size) {
        val block = visible[index]
        when {
            block.kind == HistoryBlockKind.Voice -> {
                if (forShare)
                    ConversationMeta(
                        stringResource(R.string.voice_message),
                        color = mutedForeground,
                    )
                else VoiceMessagePlayer(block.voiceClipIds)
                index += 1
            }
            block.kind == HistoryBlockKind.Feedback -> {
                val first = checkNotNull(block.feedback)
                val group = mutableListOf(first)
                var next = index + 1
                while (next < visible.size) {
                    val candidate =
                        visible[next].takeIf { it.kind == HistoryBlockKind.Feedback }?.feedback
                    if (
                        candidate == null ||
                            candidate.source != first.source ||
                            candidate.forwardedChatTitle != first.forwardedChatTitle
                    )
                        break
                    group += candidate
                    next += 1
                }
                UserFeedbackGroup(
                    items = group,
                    forShare = forShare,
                    bodyStyle = style,
                    foreground = foreground,
                    mutedForeground = mutedForeground,
                    borderColor = quoteBorderColor,
                    links = links,
                    linkKey = "$linkKey/quote-$index",
                )
                index = next
            }
            block.kind == HistoryBlockKind.QuestionAnswer -> {
                UserQuestionAnswerBlock(
                    answer = checkNotNull(block.questionAnswer),
                    bodyStyle = style,
                    foreground = foreground,
                    mutedForeground = mutedForeground,
                )
                index += 1
            }
            block.isInlineUserContent() -> {
                val run = mutableListOf(block)
                var next = index + 1
                while (next < visible.size && visible[next].isInlineUserContent()) {
                    run += visible[next]
                    next += 1
                }
                if (
                    trigger?.singleLine == true &&
                        run.size == 1 &&
                        run.single().kind == HistoryBlockKind.Text
                ) {
                    ConversationTriggerBody(
                        run.single().text,
                        trigger.template,
                        style,
                        foreground,
                        wrap = forShare,
                    )
                } else {
                    UserMessageText(
                        run,
                        style.copy(color = foreground),
                        "$linkKey/user-$index",
                        links,
                    )
                }
                index = next
            }
            block.kind == HistoryBlockKind.Reference -> {
                ConversationMeta(
                    block.title ?: stringResource(R.string.history_reference),
                    color = mutedForeground,
                )
                index += 1
            }
            block.kind == HistoryBlockKind.Unsupported -> {
                ConversationMeta(
                    stringResource(R.string.history_unsupported),
                    color = mutedForeground,
                )
                index += 1
            }
            block.kind == HistoryBlockKind.Error -> index += 1
        }
    }
}

@Composable
private fun UserFeedbackGroup(
    items: List<HistoryFeedback>,
    forShare: Boolean,
    bodyStyle: TextStyle,
    foreground: Color,
    mutedForeground: Color,
    borderColor: Color,
    links: ConversationLinkActions?,
    linkKey: String,
) {
    val first = items.first()
    val heading =
        when {
            !forShare -> feedbackGroupHeading(items)
            items.any { it.suggestionTitle != null } ->
                stringResource(R.string.conversation_feedback_suggestion)
            first.source == HistoryFeedbackSource.Reply && first.forwardedChatTitle == null ->
                feedbackGroupHeading(items)
            else -> null
        }
    val headingStyle = MaterialTheme.typography.bodySmall
    val quoteStyle = MaterialTheme.typography.bodyMedium
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (heading != null) Text(heading, style = headingStyle, color = mutedForeground)
        for ((index, item) in items.withIndex()) {
            if (index > 0) HorizontalDivider(color = borderColor)
            Box(
                Modifier.drawBehind {
                        val width = 2.dp.toPx()
                        val x =
                            if (layoutDirection == LayoutDirection.Ltr) width / 2f
                            else size.width - width / 2f
                        drawLine(borderColor, Offset(x, 0f), Offset(x, size.height), width)
                    }
                    .padding(start = 12.dp),
            ) {
                if (forShare && item.suggestionTitle != null) {
                    Text(item.sharedQuote, style = quoteStyle, color = mutedForeground)
                } else if (item.mayRenderMath()) {
                    QuotedMathText(item.displayQuote, quoteStyle.copy(color = mutedForeground))
                } else {
                    Text(item.displayQuote, style = quoteStyle, color = mutedForeground)
                }
            }
            if (item.note.any { it.kind != HistoryBlockKind.Text || it.text.isNotEmpty() }) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    UserMessageBlocks(
                        blocks = item.note,
                        style = bodyStyle,
                        foreground = foreground,
                        mutedForeground = mutedForeground,
                        quoteBorderColor = borderColor,
                        trigger = null,
                        links = links,
                        linkKey = "$linkKey-$index",
                    )
                }
            }
        }
    }
}

private fun HistoryFeedback.mayRenderMath(): Boolean =
    source !is HistoryFeedbackSource.Suggestion && displayQuote.mayContainMarkdownMath()

@Composable
private fun UserQuestionAnswerBlock(
    answer: HistoryQuestionAnswer,
    bodyStyle: TextStyle,
    foreground: Color,
    mutedForeground: Color,
) {
    val questionStyle = MaterialTheme.typography.bodySmall
    val answerStyle = bodyStyle.copy(fontWeight = FontWeight.Medium)
    Column(
        modifier = Modifier.testTag("user_question_answer"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        for (item in answer.items) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(item.question, style = questionStyle, color = mutedForeground)
                Text(
                    item.answers.joinToString("\n"),
                    style = answerStyle,
                    color = foreground,
                )
            }
        }
    }
}

@Composable
private fun feedbackGroupHeading(items: List<HistoryFeedback>): String {
    val first = items.first()
    val count = items.size
    val forwarded = first.forwardedChatTitle
    return when (val source = first.source) {
        is HistoryFeedbackSource.Suggestion ->
            stringResource(R.string.conversation_feedback_suggestion)
        is HistoryFeedbackSource.Artifact ->
            if (count == 1)
                stringResource(R.string.conversation_feedback_source_one, source.filename)
            else
                pluralStringResource(
                    R.plurals.conversation_feedback_source_many,
                    count,
                    count,
                    source.filename,
                )
        is HistoryFeedbackSource.Mail -> {
            if (forwarded != null) return forwardedFeedbackHeading(count, forwarded)
            val description =
                stringResource(
                    when (source.status) {
                        HistoryFeedbackSource.Mail.MailStatus.Draft ->
                            R.string.conversation_feedback_email_draft
                        HistoryFeedbackSource.Mail.MailStatus.Sent ->
                            R.string.conversation_feedback_sent_email
                    },
                )
            if (count == 1) stringResource(R.string.conversation_feedback_source_one, description)
            else
                pluralStringResource(
                    R.plurals.conversation_feedback_source_many,
                    count,
                    count,
                    description,
                )
        }
        HistoryFeedbackSource.Reply ->
            if (forwarded != null) forwardedFeedbackHeading(count, forwarded)
            else if (count == 1) stringResource(R.string.conversation_feedback_reply_one)
            else pluralStringResource(R.plurals.conversation_feedback_reply_many, count, count)
    }
}

@Composable
private fun forwardedFeedbackHeading(count: Int, title: String): String =
    if (count == 1) stringResource(R.string.conversation_feedback_forward_one, title)
    else pluralStringResource(R.plurals.conversation_feedback_forward_many, count, count, title)

private class ReplyMediaOpen(
    val messageId: String,
    val markdown: ReplyMarkdown,
    val source: String,
    val focusKey: String,
    val autoPlay: Boolean,
) {
    fun orderedPages(
        turnKey: String,
        canOpenLink: (ConversationLink) -> Boolean,
    ): List<Pair<String, ArtifactPreviewEntry>> {
        val inlineMedia = mutableSetOf<String>()
        val pages = linkedMapOf<String, Pair<String, ArtifactPreviewEntry>>()
        for ((focus, page) in markdown.previewPages(messageId, turnKey, canOpenLink)) {
            val identity = replyArtifactIdentity(page.source) ?: focus
            // Only links and cards carry an item. Keep each inline tile's own alt text.
            if (page.item == null && !inlineMedia.add(identity)) {
                pages[focus] = focus to page
                continue
            }
            // Keep the first position, but use the tapped destination and return control.
            if (focus == focusKey && page.source == source) {
                pages[identity] = focus to page
            } else {
                pages.putIfAbsent(identity, focus to page)
            }
        }
        return pages.values.toList()
    }
}

internal data class ConversationFindHighlight(
    val target: ConversationFindTarget,
    val reveal: (suspend (LayoutCoordinates) -> Unit)?,
    val messageId: String = target.id,
)

@Composable
internal fun Modifier.revealFindHit(
    highlight: ConversationFindHighlight?,
    focus: FocusRequester,
): Modifier {
    if (highlight == null) return this
    val input = LocalInputModeManager.current
    val bringIntoView = remember { BringIntoViewRequester() }
    val currentReveal by rememberUpdatedState(highlight.reveal)
    var coordinates by remember(highlight.target) { mutableStateOf<LayoutCoordinates?>(null) }
    LaunchedWhileInteractive(highlight.target) {
        // An underlay can be composed before it is allowed to reveal its match.
        if (highlight.target.positioned) return@LaunchedWhileInteractive
        val (reveal, bounds) =
            snapshotFlow {
                val request = currentReveal ?: return@snapshotFlow null
                coordinates?.takeIf { it.isAttached }?.let { request to it }
            }
                .filterNotNull()
                .first()
        reveal(bounds)
        if (!bounds.isAttached) return@LaunchedWhileInteractive
        // Finish positioning the timeline before a cancellable scroll inside a table.
        // Keep this effect alive for the target even after reveal has been consumed.
        if (input.inputMode == InputMode.Keyboard) focus.requestFocus()
        else bringIntoView.bringIntoView()
    }
    return bringIntoViewRequester(bringIntoView)
        .then(
            if (highlight.reveal != null) Modifier.onGloballyPositioned { coordinates = it }
            else Modifier,
        )
}

@Composable
internal fun Modifier.conversationFindHighlight(
    highlight: ConversationFindHighlight?,
    contentPadding: PaddingValues? = null,
): Modifier {
    if (highlight == null) return this
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    return drawBehind {
            if (highlight.target.highlighted) {
                val edge = 2.dp.toPx()
                val left = contentPadding?.calculateLeftPadding(layoutDirection)?.roundToPx() ?: 0
                val right = contentPadding?.calculateRightPadding(layoutDirection)?.roundToPx() ?: 0
                val top = contentPadding?.calculateTopPadding()?.roundToPx() ?: 0
                val bottom = contentPadding?.calculateBottomPadding()?.roundToPx() ?: 0
                drawRoundRect(
                    colors.secondaryContainer,
                    topLeft = Offset(left - edge, top - edge),
                    size =
                        Size(
                            size.width - left - right + 2 * edge,
                            size.height - top - bottom + 2 * edge,
                        ),
                    cornerRadius = CornerRadius(4.dp.toPx() + edge),
                )
            }
        }
        .revealFindHit(highlight, focus)
        .focusRequester(focus)
        .focusable()
        .semantics(mergeDescendants = true) {}
        .testTag("conversation_find_hit")
}

@Composable
private fun MessageStatus(message: HistoryMessage) {
    if (message.status == "run.cancelled") RunPausedCard()
}

/** iOS `run-paused-card`: a stopped run is a state the reader can continue from, not a failure. */
@Composable
private fun RunPausedCard() {
    ChatCardSurface(Modifier.fillMaxWidth().testTag("conversation_stopped")) {
        ChatCardHeader(
            stringResource(R.string.conversation_run_paused),
            UiR.drawable.okou_ic_circle_pause,
            Modifier.padding(ChatCardDefaults.contentPadding),
        )
    }
}

@Composable
internal fun ConversationFailureCard(
    message: HistoryMessage,
    content: @Composable () -> Unit = {},
) {
    if (message.status == "output.error") LegacyFailureCard(message, content)
    else AssistantFailureCard(message.failureReason, content)
}

@Composable
private fun LegacyFailureCard(message: HistoryMessage, content: @Composable () -> Unit = {}) {
    val copy = message.failureReason?.let(::assistantRunFailureCopy)
    val description = copy?.description?.takeIf { message.blocks.isEmpty() }
    val error = message.blocks.firstOrNull { it.kind == HistoryBlockKind.Error }?.text
    FailureFeedbackCard(
        title = copy?.title ?: R.string.history_run_failed,
        description = description,
        resumes = remember(error) { error != null && classifyOutputFailure(error, null).resumes },
    ) {
        if (message.blocks.isNotEmpty()) {
            Column(Modifier.padding(top = 4.dp)) { MessageBody(message, compact = true) }
        }
        content()
    }
}

/** Most sends are confirmed at once, so only a slow one says that it is still on its way. */
@Composable
private fun rememberSlowSend(messageId: String): Boolean {
    var slow by rememberSlowSendShown(messageId)
    LaunchedEffect(messageId) {
        delay(OkouMotion.sendingIndicatorDelayMillis.toLong())
        slow = true
    }
    return slow
}

@Composable
private fun SendingIndicator(modifier: Modifier) {
    Box(
        modifier
            .size(DeliveryIndicatorSize)
            .testTag("message_delivery_indicator")
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        OkouCircularProgressIndicator(
            Modifier.size(14.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            strokeWidth = 2.dp,
        )
    }
}

/** iOS `deliveryFailure`: what happened and the way out, in captions under the bubble. */
@Composable
private fun DeliveryFailure(retry: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    val caption = MaterialTheme.typography.labelMedium
    Row(
        Modifier.testTag("message_delivery_failure"),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The bubble's state already says this to TalkBack.
        Text(
            stringResource(R.string.history_rejected),
            Modifier.clearAndSetSemantics {},
            color = colors.onSurfaceVariant,
            style = caption,
        )
        if (retry != null) {
            CompositionLocalProvider(
                LocalContentColor provides colors.onSurface,
                LocalTextStyle provides caption,
            ) {
                OkouBannerAction(stringResource(R.string.conversation_delivery_retry), retry)
            }
        }
    }
}
