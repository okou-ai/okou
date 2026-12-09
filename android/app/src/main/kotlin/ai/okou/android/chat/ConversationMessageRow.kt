package ai.okou.android.chat

import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.R
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.copyPlainText
import ai.okou.android.hasSystemClipboardFeedback
import ai.okou.android.state.rememberEarlierRepliesExpanded
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutBoundsHolder
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboard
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface ConversationTimelineRow {
    val key: String
}

internal data class ConversationMessage(
    val message: HistoryMessage,
    val earlier: List<HistoryMessage> = emptyList(),
    val preview: ComposerMessagePreview? = null,
    val summary: ReplySummary? = null,
    val feedbackHeaderPhase: ReplyPhase? = null,
    val failureEventIds: List<String> = emptyList(),
) : ConversationTimelineRow {
    override val key: String
        get() =
            failureEventIds.firstOrNull()
                ?: earlier.firstOrNull()?.id
                ?: message.inputOriginId
                ?: message.id

    fun includes(id: String?) =
        id != null &&
            (message.id == id ||
                message.inputOriginId == id ||
                id in failureEventIds ||
                earlier.any { it.id == id })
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
    animateAvatarIn: LayoutBoundsHolder? = null,
    beforeEarlierRepliesResize: () -> Unit = {},
    beforeDiagramResize: () -> Unit = {},
    alignStoppedTail: Boolean = false,
    motion: ConversationMotion = ConversationMotion.Immediate,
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
                val belowHeader = motion.entrance(entry, ConversationEntrance.ReplyBelowHeader)
                ConversationReplyHeader(
                    message,
                    artifactActions,
                    animateAvatarIn,
                    phase = entry.summary?.phase,
                    onCopyFeedback = code?.feedback,
                )
                if (entry.summary != null) {
                    var expanded by rememberEarlierRepliesExpanded()
                    if (findHighlight?.reveal != null) {
                        val targetId = findHighlight.messageId
                        LaunchedEffect(targetId) {
                            if (entry.earlier.any { it.id == targetId }) expanded = true
                        }
                    }
                    val returningReply =
                        imageFocusReply(artifactActions?.restoreKey ?: links?.restoreKey)
                            ?: markdownLinkFocusReply(links?.restoreKey)
                            ?: code?.returning?.target?.messageId
                    if (returningReply != null) {
                        LaunchedEffect(returningReply, entry.earlier) {
                            if (entry.earlier.any { it.id == returningReply }) expanded = true
                        }
                    }
                    ConversationReplySummary(
                        entry.summary,
                        entry.earlier.size,
                        expanded,
                        Modifier.conversationEntrance(belowHeader),
                    ) {
                        beforeEarlierRepliesResize()
                        expanded = !expanded
                    }
                    if (expanded && entry.earlier.isNotEmpty()) {
                        ConversationReplyTimeline {
                            for (earlier in entry.earlier) {
                                key(earlier.id) {
                                    Column(Modifier.testTag("message_${earlier.id}")) {
                                        MessageBody(
                                            earlier,
                                            earlierReply = true,
                                            artifactActions = artifactActions,
                                            findHighlight =
                                                findHighlight?.takeIf {
                                                    it.messageId == earlier.id
                                                },
                                            links = links,
                                            beforeParsedLayout = beforeEarlierRepliesResize,
                                            code = codeActions,
                                            actionContext = actionContext,
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        Spacer(Modifier.height(8.dp))
                    }
                }
                var restoreTurnCardOnLatest by
                    remember(entry.key, artifactActions?.restoreKey) { mutableStateOf(false) }
                val expectsEarlierTurnCard =
                    artifactActions != null &&
                        artifactActions.openPreview != null &&
                        artifactActions.images != null &&
                        artifactCardFocusTurn(artifactActions.restoreKey) == entry.key
                if (expectsEarlierTurnCard && entry.earlier.isEmpty()) {
                    LaunchedEffect(artifactActions.restoreKey) { restoreTurnCardOnLatest = true }
                }
                MessageBody(
                    message,
                    artifactActions = artifactActions,
                    artifactTurnKey = entry.key,
                    findHighlight = findHighlight?.takeIf { it.messageId == message.id },
                    links = links,
                    code = codeActions,
                    actionContext = actionContext,
                    restoreTurnCardFocus = restoreTurnCardOnLatest,
                    modifier =
                        Modifier.conversationEntrance(
                            belowHeader ?: motion.entrance(entry, ConversationEntrance.LatestBody),
                            lift = belowHeader != null,
                        ),
                )
                if (entry.earlier.isNotEmpty() && artifactActions != null) {
                    EarlierReplyArtifacts(
                        entry,
                        artifactActions,
                        interactiveLinks = links != null,
                        actionContext = actionContext,
                        onMissingRestoreFocus = {
                            if (expectsEarlierTurnCard) restoreTurnCardOnLatest = true
                        },
                    )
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
                entry.preview?.sending == true -> stringResource(R.string.composer_sending)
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
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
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

private data class EarlierReplyLayoutInput(
    val earlier: List<ReplyArtifact>,
    val blocks: List<HistoryBlock>,
    val interactiveLinks: Boolean,
    val requireUrlTerminator: Boolean,
    val actionContext: ConversationActionContext?,
)

@Composable
private fun EarlierReplyArtifacts(
    entry: ConversationMessage,
    actions: ChatArtifactActions,
    interactiveLinks: Boolean,
    actionContext: ConversationActionContext?,
    onMissingRestoreFocus: () -> Unit = {},
) {
    // Reuse the earlier replies' parsed results across chunks of the latest reply.
    val candidates = remember(entry.earlier) { earlierReplyArtifacts(entry.earlier) }
    val restoreKey = actions.restoreKey?.takeIf { it.startsWith("${entry.key}/artifact/") }
    if (candidates.isEmpty()) {
        if (restoreKey != null) {
            LaunchedEffect(restoreKey) { onMissingRestoreFocus() }
        }
        return
    }
    val (group, groupCurrent) =
        rememberCurrentMarkdownLayout(
            EarlierReplyLayoutInput(
                candidates,
                entry.message.blocks,
                interactiveLinks,
                entry.message.streaming,
                actionContext,
            ),
        ) { input ->
            input.earlier.afterLatestReply(
                input.blocks,
                input.interactiveLinks,
                input.requireUrlTerminator,
                input.actionContext,
            )
        }
    if (restoreKey != null && groupCurrent) {
        LaunchedEffect(restoreKey, group.cards) {
            if (group.cards.none { "${entry.key}/artifact/${it.link.hashCode()}" == restoreKey }) {
                onMissingRestoreFocus()
            }
        }
    }
    val renderedActions = if (groupCurrent) actions else actions.copy(restoreKey = null)
    if (group.cards.isNotEmpty()) {
        val spacing =
            if (group.followsCard) MessageArtifactCardSpacing else HistoryMarkdownBlockSpacing
        Column(
            Modifier.padding(top = spacing),
            verticalArrangement = Arrangement.spacedBy(MessageArtifactCardSpacing),
        ) {
            for (card in group.cards) {
                key(card.link) {
                    MessageArtifactCard(card.title, card.link, entry.key, renderedActions)
                }
            }
        }
    }
}

internal val ReplyHeaderMinimumHeight = 48.dp
internal val ReplyHeaderItemSpacing = 8.dp
internal val ReplyHeaderBodyGap = 4.dp

@Composable
internal fun ConversationReplyHeader(
    message: HistoryMessage? = null,
    artifacts: ChatArtifactActions? = null,
    animateAvatarIn: LayoutBoundsHolder? = null,
    phase: ReplyPhase? = null,
    onCopyFeedback: ((Int) -> Unit)? = null,
) {
    var menuMessage by remember { mutableStateOf<HistoryMessage?>(null) }
    val focus = remember { FocusRequester() }
    var keyboardFocused by remember { mutableStateOf(false) }
    var restoreFocus by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val label = stringResource(R.string.conversation_reply_actions)
    val imageLabel = stringResource(R.string.artifact_image)
    val copyableReply = message?.takeIf {
        it.blocks.any { block -> block.kind == HistoryBlockKind.Text && block.text.isNotBlank() }
    }
    val openMenu by rememberUpdatedState {
        restoreFocus = keyboardFocused
        menuMessage = copyableReply
    }
    Box(Modifier.fillMaxWidth().padding(bottom = ReplyHeaderBodyGap)) {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = ReplyHeaderMinimumHeight)
                .testTag("conversation_reply_header")
                .then(
                    if (copyableReply == null) Modifier
                    else
                        Modifier.pointerInput(copyableReply.id) {
                            detectTapGestures(onLongPress = { openMenu() })
                        },
                ),
            horizontalArrangement = Arrangement.spacedBy(ReplyHeaderItemSpacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ConversationReplyAvatar(phase, animateAvatarIn)
            Text(
                stringResource(R.string.app_name),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
            // Keep an opened menu anchored while the next reply's first chunks arrive.
            if (copyableReply != null || menuMessage != null) {
                Box {
                    IconButton(
                        onClick = openMenu,
                        modifier =
                            Modifier.focusRequester(focus).onFocusChanged {
                                keyboardFocused = it.isFocused
                            },
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_more_vert),
                            label,
                            Modifier.size(24.dp),
                        )
                    }
                    menuMessage?.let { selected ->
                        WorkspaceMenu(
                            items =
                                listOf(
                                    WorkspaceMenuItem(
                                        stringResource(R.string.conversation_copy_reply),
                                        R.drawable.ic_content_copy,
                                    ) {
                                        menuMessage = null
                                        scope.launch {
                                            val copy = selected.copyText(imageLabel, artifacts)
                                            clipboard.copyPlainText(copy)
                                            if (!hasSystemClipboardFeedback)
                                                onCopyFeedback?.invoke(
                                                    R.string.conversation_reply_copied,
                                                )
                                        }
                                    },
                                ),
                            close = { menuMessage = null },
                        )
                    }
                }
            }
        }
    }
    LaunchedEffect(menuMessage) {
        if (menuMessage == null && restoreFocus) {
            restoreFocus = false
            if (copyableReply != null) focus.requestFocus()
        }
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

private val ActivityIndicatorSize = 16.dp

@Composable
internal fun ConversationActivity(
    label: String,
    modifier: Modifier = Modifier,
    queued: Boolean = false,
    stopped: Boolean = false,
    runningFrame: LongState? = null,
    controls: ConversationRunControls? = null,
    stopPlacement: ConversationStopPlacement? = null,
    alignTail: Boolean = false,
) {
    val color = MaterialTheme.colorScheme.primary
    val metaFontSize = MaterialTheme.typography.bodySmall.fontSize
    val endSpace =
        if (alignTail) {
            // The circular Material symbols paint 800 of their 960 viewport units.
            val artworkHeight =
                when {
                    controls?.canStop == true && stopPlacement != null ->
                        ConversationStopGlyphSize * (5f / 6f)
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
                    painterResource(if (queued) R.drawable.ic_schedule else R.drawable.ic_stop),
                    null,
                    Modifier.size(ActivityIndicatorSize),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (runningFrame != null) {
                Canvas(Modifier.size(14.dp)) {
                    drawRunningWave(color, runningFrame.longValue, row = 0)
                }
            } else {
                Box(Modifier.size(8.dp).background(color, CircleShape))
            }
        }
        ConversationMeta(label, Modifier.weight(1f), maxLines = 1)
        if (controls?.currentRunId != null && stopPlacement != null) {
            DisposableEffect(stopPlacement) {
                onDispose { stopPlacement.reportInlineSlot(null) }
            }
            Box(
                Modifier.size(ConversationStopTouchSize).onGloballyPositioned { slot ->
                    val bounds = slot.boundsInRoot()
                    stopPlacement.reportInlineSlot(
                        bounds.takeIf {
                            bounds.width >= slot.size.width - 0.5f &&
                                bounds.height >= slot.size.height - 0.5f
                        },
                    )
                },
            ) {
                ConversationStopButton(controls, stopPlacement, inline = true)
            }
        } else {
            Spacer(Modifier.width(ConversationStopTouchSize))
        }
    }
}

@Composable
private fun ConversationMeta(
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
    artifactActions: ChatArtifactActions? = null,
    artifactTurnKey: String = message.id,
    findHighlight: ConversationFindHighlight? = null,
    links: ConversationLinkActions? = null,
    beforeParsedLayout: (() -> Unit)? = null,
    code: ConversationCodeActions? = null,
    fillBubbleWidth: Boolean = false,
    actionContext: ConversationActionContext? = null,
    restoreTurnCardFocus: Boolean = false,
) {
    val typography = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    val markdownHighlight = findHighlight?.takeIf { message.role == HistoryRole.Assistant }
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
    if (restoreTurnCardFocus) {
        LaunchedEffect(restoreTurnCardFocus, artifactActions?.restoreKey) {
            if (
                artifactActions?.restoreKey != null && (!keyboardMode || replyFocus.requestFocus())
            ) {
                artifactActions.restored()
            }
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
    var requestedImage by remember(message.id) { mutableStateOf<ReplyMediaOpen?>(null) }
    val openPreview = returnActions?.openPreview
    val images = returnActions?.images
    val replyArtifacts =
        if (openPreview != null && images != null && message.role == HistoryRole.Assistant)
            returnActions.copy(
                openInlineImage = { source, key ->
                    requestedImage = ReplyMediaOpen(source, key, autoPlay = false)
                },
                openInlineVideo = { source, key ->
                    requestedImage = ReplyMediaOpen(source, key, autoPlay = true)
                },
            )
        else returnActions
    val imageRequest = requestedImage
    if (imageRequest != null && openPreview != null && images != null) {
        val threadId = returnActions.threadId
        val interactiveLinks = links != null
        val showCode = code != null
        LaunchedEffect(
            message,
            imageRequest,
            images,
            threadId,
            interactiveLinks,
            showCode,
            actionContext,
        ) {
            val (source, key, autoPlay) = imageRequest
            val candidates =
                withContext(Dispatchers.Default) {
                    message.replyPreviewPages(interactiveLinks, showCode, actionContext)
                }
            val unavailable = images.unavailableSources(threadId)
            val pages = candidates.filter { (focus, page) ->
                focus == key ||
                    (page.source !in unavailable &&
                        (inlineImageSource(page.source) ?: page.source) !in unavailable)
            }
            val start = pages.indexOfFirst { (focus, page) ->
                focus == key && page.source == source
            }
            requestedImage = null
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
                    ArtifactPreviewVisit(threadId, gallery, start, autoPlayInitial = autoPlay),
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
            if (fillBubbleWidth) Modifier.fillMaxWidth() else Modifier.width(IntrinsicSize.Max)
        } else Modifier
    SelectionContainer {
        Column(
            modifier
                .then(multiQuoteSizing)
                .conversationFindHighlight(bodyHighlight)
                .then(
                    if (
                        imageRestore ||
                            linkRestore ||
                            restoreTurnCardFocus ||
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
                for ((index, block) in message.blocks.withIndex()) {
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
                        HistoryBlockKind.Attachment -> Unit
                        HistoryBlockKind.Error ->
                            Text(block.text, style = style, color = foreground)
                        HistoryBlockKind.Text ->
                            if (message.role == HistoryRole.Assistant)
                                HistoryMarkdown(
                                    block.text,
                                    style,
                                    replyArtifacts,
                                    "${message.id}/$index",
                                    artifactTurnKey,
                                    markdownHighlight?.takeIf {
                                        it.target.bodyIndex == null || it.target.bodyIndex == index
                                    },
                                    links,
                                    compactReply = earlierReply,
                                    beforeParsedLayout = beforeParsedLayout,
                                    code =
                                        code?.let {
                                            ConversationCodeBody(
                                                it,
                                                message.id,
                                                index,
                                                restoreCodeReply,
                                            )
                                        },
                                    requireUrlTerminator = message.streaming,
                                    actionContext = actionContext,
                                    restoreLinkReply = restoreLinkReply,
                                )
                            else Text(block.text, style = style, color = foreground)
                    }
                }
            }
        }
    }
}

@Composable
private fun UserMessageBlocks(
    blocks: List<HistoryBlock>,
    style: TextStyle,
    foreground: Color,
    mutedForeground: Color,
    quoteBorderColor: Color,
    trigger: HistoryTrigger?,
) {
    // Attachments render together in ChatMessageAttachments below the text body, so omit them here
    // to match Web's bodyParts grouping across inline runs and consecutive feedback quotes.
    val visible = blocks.filterNot { it.kind == HistoryBlockKind.Attachment }
    var index = 0
    while (index < visible.size) {
        val block = visible[index]
        when {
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
                    bodyStyle = style,
                    foreground = foreground,
                    mutedForeground = mutedForeground,
                    borderColor = quoteBorderColor,
                )
                index = next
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
            block.kind == HistoryBlockKind.Error -> {
                Text(block.text, style = style, color = foreground)
                index += 1
            }
        }
    }
}

@Composable
private fun UserFeedbackGroup(
    items: List<HistoryFeedback>,
    bodyStyle: TextStyle,
    foreground: Color,
    mutedForeground: Color,
    borderColor: Color,
) {
    val heading = feedbackGroupHeading(items)
    val headingStyle = MaterialTheme.typography.bodySmall
    val quoteStyle = MaterialTheme.typography.bodyMedium
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(heading, style = headingStyle, color = mutedForeground)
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
                Text(item.displayQuote, style = quoteStyle, color = mutedForeground)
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

private data class ReplyMediaOpen(val source: String, val focusKey: String, val autoPlay: Boolean)

internal data class ConversationFindHighlight(
    val target: ConversationFindTarget,
    val reveal: (suspend (LayoutCoordinates) -> Unit)?,
    val messageId: String = target.id,
)

@Composable
internal fun Modifier.conversationFindHighlight(
    highlight: ConversationFindHighlight?,
    contentPadding: PaddingValues? = null,
): Modifier {
    if (highlight == null) return this
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val reveal = highlight.reveal
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    if (reveal != null) {
        LaunchedEffect(highlight.target) {
            val bounds = snapshotFlow {
                coordinates?.takeIf { it.isAttached }
            }
                .filterNotNull()
                .first()
            reveal(bounds)
            if (bounds.isAttached) focus.requestFocus()
        }
    }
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
        .then(if (reveal != null) Modifier.onGloballyPositioned { coordinates = it } else Modifier)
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
                        .indication(interactions, ripple(bounded = false)),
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
