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
import ai.okou.android.rememberPendingInteraction
import ai.okou.android.state.rememberEarlierRepliesExpanded
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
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
    alignStoppedTail: Boolean = false,
    motion: ConversationMotion = ConversationMotion.Immediate,
    onQuoteSelection: ((ComposerFeedbackSelection) -> Boolean)? = null,
    onForkSelection: ((HistoryMessage, ComposerFeedbackSelection) -> Boolean)? = null,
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
                    OutgoingMessageBubble(
                        entry,
                        attachments,
                        artifactActions,
                        findHighlight,
                        retryRejectedSend,
                    )
                }
            }
        message.hasReplyBody() ->
            Column(Modifier.fillMaxWidth().testTag("message_${message.id}")) {
                val replyActions = artifactActions?.withReplyCardFocus(entry)
                val belowHeader = motion.entrance(entry, ConversationEntrance.ReplyBelowHeader)
                ConversationReplyHeader(
                    avatarPlayback,
                    phase = entry.summary?.phase,
                )
                if (entry.summary != null) {
                    val work = entry.work
                    var expanded by rememberEarlierRepliesExpanded()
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
                    ConversationReplySummary(
                        entry.summary,
                        work.size,
                        expanded,
                        Modifier.conversationEntrance(belowHeader),
                    ) {
                        beforeEarlierRepliesResize()
                        expanded = !expanded
                    }
                    if (expanded && work.isNotEmpty()) {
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
                                            onQuoteSelection = onQuoteSelection,
                                            onForkSelection = onForkSelection,
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        Spacer(Modifier.height(8.dp))
                    }
                }
                val entrance =
                    belowHeader ?: motion.entrance(entry, ConversationEntrance.LatestBody)
                // A tap belongs to the reply even if a new result moves the artifact to the footer.
                val pendingMedia = rememberPendingInteraction<ReplyMediaOpen>(entry.key)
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
        else ->
            Column(Modifier.fillMaxWidth().testTag("message_${message.id}")) {
                if (entry.feedbackHeaderPhase != null) {
                    ConversationReplyHeader(phase = entry.feedbackHeaderPhase)
                    Spacer(Modifier.height(4.dp))
                }
                when (message.status) {
                    "run.failed",
                    "output.error" -> failureContent(message)
                    else -> {
                        MessageStatus(message, alignStoppedTail && message.blocks.isEmpty())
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
    retryRejectedSend: (() -> Unit)?,
) {
    val message = entry.message
    val colors = MaterialTheme.colorScheme
    Box(Modifier.wrapContentWidth(Alignment.End)) {
        val status =
            when {
                message.rejected -> stringResource(R.string.history_rejected)
                entry.preview?.sending == true -> stringResource(UiR.string.composer_sending)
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
        Surface(
            modifier =
                (if (attachments.isEmpty()) Modifier else Modifier.widthIn(max = 292.dp))
                    .testTag("message_body_${message.id}")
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
            shape = RoundedCornerShape(16.dp),
            color = colors.surfaceContainerHigh,
            contentColor = colors.onSurface,
        ) {
            val voiceOnly = message.blocks.singleOrNull()?.kind == HistoryBlockKind.Voice
            Column(
                if (voiceOnly) Modifier else Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (message.blocks.any { it.kind != HistoryBlockKind.Attachment })
                    MessageBody(
                        message,
                        findHighlight = findHighlight,
                        fillBubbleWidth = attachments.isNotEmpty(),
                    )
                if (attachments.isNotEmpty())
                    ChatMessageAttachments(
                        entry.key,
                        attachments,
                        artifactActions,
                        entry.preview?.attachmentFiles.orEmpty(),
                    )
                MessageStatus(message)
            }
        }
        if (status != null) {
            DeliveryIndicator(
                message.rejected,
                Modifier.align(Alignment.CenterStart).offset(x = (-24).dp),
                retryRejectedSend,
            )
        }
    }
}

private fun replyBlockSpacing(betweenCards: Boolean) =
    if (betweenCards) MarkdownCardSpacing else MarkdownBlockSpacing

@Composable
private fun EarlierReplyArtifacts(
    group: ReplyArtifactGroup,
    turnKey: String,
    actions: ChatArtifactActions,
) {
    Column(
        Modifier.padding(top = replyBlockSpacing(group.followsCard)),
        verticalArrangement = Arrangement.spacedBy(MarkdownCardSpacing),
    ) {
        for (card in group.cards) {
            key(card.identity) {
                MessageArtifactCard(card, turnKey, actions)
            }
        }
    }
}

internal val ReplyHeaderMinimumHeight = 48.dp
internal val ReplyHeaderItemSpacing = 8.dp
internal val ReplyHeaderBodyGap = 4.dp

@Composable
internal fun ConversationReplyHeader(
    avatarPlayback: ReplyAvatarPlayback? = null,
    phase: ReplyPhase? = null,
) {
    Row(
        Modifier.fillMaxWidth()
            .padding(bottom = ReplyHeaderBodyGap)
            .heightIn(min = ReplyHeaderMinimumHeight)
            .testTag("conversation_reply_header"),
        horizontalArrangement = Arrangement.spacedBy(ReplyHeaderItemSpacing),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ConversationReplyAvatar(phase, avatarPlayback)
        Text(
            stringResource(UiR.string.app_name),
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

private val ActivityIndicatorSize = 16.dp

@Composable
internal fun ConversationActivity(
    label: String,
    modifier: Modifier = Modifier,
    queued: Boolean = false,
    stopped: Boolean = false,
    runningFrame: LongState? = null,
    controls: ConversationRunControls? = null,
    alignTail: Boolean = false,
) {
    val color = MaterialTheme.colorScheme.primary
    val metaFontSize = MaterialTheme.typography.bodySmall.fontSize
    val endSpace =
        if (alignTail) {
            // The circular Material symbols paint 800 of their 960 viewport units.
            val artworkHeight =
                when {
                    controls?.canStop == true -> ConversationStopGlyphSize * (5f / 6f)
                    queued -> ActivityIndicatorSize * (5f / 6f)
                    stopped -> ActivityIndicatorSize / 2
                    else -> 14.dp
                }
            Modifier.layout { measurable, constraints ->
                val row = measurable.measure(constraints)
                val visibleHeight = maxOf(artworkHeight.toPx(), metaFontSize.toPx())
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
            .heightIn(min = if (stopped) 24.dp else ConversationStopTouchSize),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(ActivityIndicatorSize), contentAlignment = Alignment.Center) {
            if (queued || stopped) {
                Icon(
                    painterResource(
                        if (queued) UiR.drawable.okou_ic_schedule else R.drawable.ic_stop,
                    ),
                    null,
                    Modifier.size(ActivityIndicatorSize),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (runningFrame != null) {
                ConversationRunningMark(runningFrame)
            } else {
                Box(Modifier.size(8.dp).background(color, CircleShape))
            }
        }
        ConversationMeta(label, Modifier.weight(1f), maxLines = 1)
        if (controls?.currentRunId != null) {
            ConversationStopButton(controls)
        } else {
            Spacer(Modifier.width(ConversationStopTouchSize))
        }
    }
}

@Composable
internal fun ConversationMeta(
    text: String,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Text(
        text,
        modifier,
        style = MaterialTheme.typography.bodySmall,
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
        EarlierReplyArtifacts(
            group,
            artifactTurnKey,
            if (layoutCurrent) replyArtifacts else replyArtifacts.copy(restoreKey = null),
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
                else VoiceMessagePlayer(block.voiceClipIds, standalone = blocks.size == 1)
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
                } else if (run.size == 1 && run.single().kind == HistoryBlockKind.Text) {
                    Text(run.single().text, style = style, color = foreground)
                } else {
                    val inlineText =
                        remember(run) {
                            buildAnnotatedString {
                                for (part in run) {
                                    if (part.kind == HistoryBlockKind.Text) append(part.text)
                                    else
                                        withStyle(SpanStyle(fontWeight = FontWeight.Medium)) {
                                            append(part.title.orEmpty())
                                        }
                                }
                            }
                        }
                    Text(inlineText, style = style, color = foreground)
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
private fun MessageStatus(message: HistoryMessage, alignTail: Boolean = false) {
    when (message.status) {
        "run.cancelled" ->
            ConversationActivity(
                stringResource(R.string.history_cancelled),
                modifier = Modifier.testTag("conversation_stopped"),
                stopped = true,
                alignTail = alignTail,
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
    FailureFeedbackCard(
        title = copy?.title ?: R.string.history_run_failed,
        description = description,
    ) {
        if (message.blocks.isNotEmpty()) {
            Column(Modifier.padding(top = 4.dp)) { MessageBody(message, compact = true) }
        }
        content()
    }
}

@Composable
private fun DeliveryIndicator(rejected: Boolean, modifier: Modifier, retry: (() -> Unit)?) {
    Box(
        modifier.size(16.dp).testTag("message_delivery_indicator"),
        contentAlignment = Alignment.Center,
    ) {
        if (retry != null) {
            val label = stringResource(R.string.composer_retry)
            val interactions = remember { MutableInteractionSource() }
            // Shift the hit area away from the bubble while leaving the glyph in its 16dp slot.
            Box(
                Modifier.offset(x = (-8).dp)
                    .requiredSize(48.dp)
                    .clickable(
                        interactionSource = interactions,
                        indication = null,
                        role = Role.Button,
                        onClick = retry,
                    )
                    .semantics { contentDescription = label },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.offset(x = 8.dp)
                        .size(16.dp)
                        .clip(CircleShape)
                        .indication(
                            interactions,
                            ripple(bounded = false, focusRingShape = CircleShape),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    RejectedDeliveryIcon()
                }
            }
        } else {
            Box(Modifier.clearAndSetSemantics {}) {
                if (rejected) RejectedDeliveryIcon()
                else OkouCircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            }
        }
    }
}

@Composable
private fun RejectedDeliveryIcon() {
    Icon(
        painterResource(R.drawable.ic_error),
        contentDescription = null,
        modifier = Modifier.size(14.dp),
        tint = MaterialTheme.colorScheme.error,
    )
}
