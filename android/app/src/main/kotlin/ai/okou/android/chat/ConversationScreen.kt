package ai.okou.android.chat

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentReadFeedback
import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.PaneFeedbackRetry
import ai.okou.android.R
import ai.okou.android.ScopedEntryLifecycleOwner
import ai.okou.android.ScrollUnderBar
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingIconButton
import ai.okou.android.designsystem.components.statusandfeedback.OkouChatSkeleton
import ai.okou.android.designsystem.components.statusandfeedback.OkouEmptyState
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.isKeyboardFocus
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.rememberReducedMotion
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.state.ConversationSharePosition
import ai.okou.android.state.rememberConversationSharePosition
import ai.okou.android.underFloatingBars
import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val ConversationContentMaxWidth = 760.dp
private const val TimelineEnd = "conversation_end"
private const val TimelineStart = "conversation_start"
private const val TimelineInitial = "conversation_initial"
private const val TimelineActivity = "conversation_activity"
private val DefaultTimelineEndClearance = 16.dp
/** iOS `messageHorizontalInset`, the page's one side margin: the header's controls keep it too. */
internal val ConversationPageInset = OkouSpace.xl
private val TurnGap = OkouSpace.xxl
private val ContinuedRowGap = OkouSpace.sm
private val ReadingEdgeFadeHeight = 24.dp
internal val LocalConversationOverlayEpoch = compositionLocalOf { 0 }

/** Conversation panels cover the transcript and the input together, even before the next frame. */
internal class ConversationInteraction(
    val threadId: String?,
    private val feedback: ResponseFeedbackModel?,
    private val cards: ConversationActionCards?,
    private val isCurrentDestination: () -> Boolean,
) {
    var usageRunId by mutableStateOf<String?>(null)

    fun canAct(): Boolean {
        if (!isCurrentDestination() || usageRunId != null || cards?.hasOpenPanel == true)
            return false
        val rating = feedback?.state?.value
        return rating?.threadId != threadId || rating?.draft == null
    }
}

@Composable
internal fun rememberConversationInteraction(
    threadId: String?,
    overlayDismissEpoch: Int,
    feedback: ResponseFeedbackModel?,
    isCurrentDestination: () -> Boolean = { true },
): ConversationInteraction {
    val cards = LocalConversationActionCards.current
    return key(threadId, overlayDismissEpoch, feedback, cards) {
        val current by rememberUpdatedState(isCurrentDestination)
        remember { ConversationInteraction(threadId, feedback, cards) { current() } }
    }
}

internal data class ConversationActivityRow(
    @StringRes val label: Int,
    val showHeader: Boolean,
    val runId: String?,
) : ConversationTimelineRow {
    override val key = TimelineActivity
    override val turnActions: ConversationTurnActions? =
        runId?.takeIf { showHeader && it.isNotBlank() }?.let { ConversationTurnActions(runId = it) }
}

@Composable
internal fun ConversationRoute(
    model: ConversationHistoryModel,
    threadId: String,
    listState: State<ChatListUiState>,
    modifier: Modifier = Modifier,
    visible: Boolean = true,
    localMessages: List<ComposerMessagePreview> = emptyList(),
    onRetryRejectedSend: ((String) -> Unit)? = null,
    historyAvailable: Boolean = true,
    controls: ConversationRunControls? = null,
    workflowOpen: Boolean = false,
    feedback: SnackbarHostState? = null,
    feedbackBottomPadding: Dp = 8.dp,
    restorePaneFocus: (() -> Unit)? = null,
    queueOpen: Boolean = false,
    queueOpenedFromKeyboard: Boolean = false,
    queuePosition: LazyListState? = null,
    dismissQueue: () -> Unit = {},
    codeReading: ConversationCodeReading? = null,
    readVisit: State<ConversationReadSession?>? = null,
    artifactActions: ChatArtifactActions? = null,
    findTarget: ConversationFindTarget? = null,
    linkPosition: ConversationLinkPosition? = null,
    onLink: ((ConversationLink, ConversationLinkSource) -> Unit)? = null,
    onBrowserUnavailable: ((String) -> Unit)? = null,
    onCopyFeedback: ((CopyFeedbackNotice) -> Unit)? = null,
    canOpenTriggerLink: (ConversationLink) -> Boolean = { true },
    canOpenUserReference: (HistoryInlineReference) -> Boolean = { false },
    onLinkFocusRestored: () -> Unit = {},
    linkFocusKey: String? = null,
    onLinkUnavailable: ((confirmed: Boolean) -> Unit)? = null,
    onNotificationRunUnavailable: (() -> Unit)? = null,
    searchMessageAnchor: SearchMessageAnchor? = null,
    onSearchMessageResolved: (SearchMessageAnchor, Boolean) -> Unit = { _, _ -> },
    onFollowup: ((String) -> Unit)? = null,
    onPickAttachment: (() -> Unit)? = null,
    modelOptions: DefaultModelOptions? = null,
    actionOrgId: String? = null,
    actionUserId: String? = null,
    shareVisit: ConversationShareVisit? = null,
    onShareReply: ((String) -> Boolean)? = null,
    onForkReply: ((HistoryMessage, ComposerFeedbackSelection?) -> Boolean)? = null,
    onQuoteSelection: ((ComposerFeedbackSelection) -> Boolean)? = null,
    forkReplyId: String? = null,
    shareReplyId: String? = null,
    remoteAccessVerified: Boolean = true,
    debugRunLinksEnabled: Boolean = false,
    htmlPreviewEnabled: Boolean = false,
    chatFormsEnabled: Boolean = false,
    overlayDismissEpoch: Int = 0,
    /** The height of the title in the floating bar over the transcript, and a composer below it. */
    titleHeight: Dp? = null,
    underComposer: Boolean = false,
    interaction: ConversationInteraction =
        rememberConversationInteraction(threadId, overlayDismissEpoch, model.responseFeedback),
    recovery: @Composable (HistoryMessage) -> Unit = { ConversationFailureCard(it) },
) {
    // Deferred work must acknowledge this composition's confirmation, never a newer State.value.
    val interactive = visible && LocalDestinationInteractive.current
    ScopedEntryLifecycleOwner(
        if (interactive) Lifecycle.State.RESUMED else Lifecycle.State.STARTED,
    ) {
        CompositionLocalProvider(
            LocalDestinationInteractive provides interactive,
            LocalConversationFollowup provides onFollowup.takeIf { shareVisit == null },
            LocalConversationAttachmentPicker provides
                onPickAttachment.takeIf { shareVisit == null },
        ) {
            // Activity and rows must advance together when history claims a waiting input.
            val state =
                controls?.history
                    ?: key(model, threadId) {
                        remember { model.observe(threadId) }.collectAsStateWithLifecycle().value
                    }
            val actionCards = LocalConversationActionCards.current
            val linkHost =
                rememberConversationLinkHost(threadId, historyAvailable, overlayDismissEpoch)
            var handledDismissEpoch by
                remember(actionCards) { mutableIntStateOf(overlayDismissEpoch) }
            if (overlayDismissEpoch != handledDismissEpoch) {
                LaunchedEffect(actionCards, overlayDismissEpoch) {
                    handledDismissEpoch = overlayDismissEpoch
                    actionCards?.dismissOverlays()
                    model.responseFeedback?.dismiss()
                }
            }
            val sharing = shareVisit?.state?.collectAsStateWithLifecycle()?.value
            val shareOptionsText =
                remember(shareVisit, actionCards, chatFormsEnabled) {
                    shareVisit?.let {
                        actionCards?.optionsActions.textFor(it.threadId, chatFormsEnabled)
                    }
                }
            val output = controls?.output ?: model.output.state.collectAsStateWithLifecycle().value
            val thread = state.thread?.takeIf { historyAvailable && it.id == threadId }
            val missing = historyAvailable && state.phase == HistoryPhase.Missing
            val transcript = state.transcript.takeIf { thread != null && !missing }
            val presentation =
                if (missing) null
                else
                    controls?.presentation
                        ?: rememberConversationContent(transcript, output, threadId, localMessages)
            val content = presentation?.messages.orEmpty()
            val queue = presentation?.queue.orEmpty()
            val hasContent = transcript != null || content.isNotEmpty() || queue.isNotEmpty()
            val firstReadFailed = !hasContent && thread != null && state.initialReadFailed
            val waitingForHistory = historyAvailable && !hasContent && !firstReadFailed && !missing
            val visit =
                if (!interactive) null
                else
                    (readVisit
                            ?: rememberConversationReadVisit(
                                model,
                                threadId,
                                state.generation,
                                interactive && historyAvailable,
                            ))
                        .value
            val activeRun = if (controls == null) transcript?.activeRunId else controls.currentRunId
            val execution =
                when {
                    transcript?.execution == HistoryExecution.Running && activeRun != null ->
                        HistoryExecution.Running
                    presentation?.waitingToStart == true -> HistoryExecution.Queued
                    else -> null
                }
            val activeMessage =
                remember(content, activeRun, execution) {
                    if (execution == null) null
                    else
                        content.lastOrNull {
                            it.message.isUnclaimedPrompt() ||
                                (execution == HistoryExecution.Running &&
                                    it.message.runId == activeRun &&
                                    (it.message.isOutputReply() ||
                                        it.message.role == HistoryRole.User))
                        }
                }
            val replying = activeMessage?.message?.isOutputReply() == true
            val activity =
                when (execution) {
                    HistoryExecution.Running -> R.string.conversation_processing
                    HistoryExecution.Queued -> R.string.conversation_run_queued
                    else -> null
                }
            val summarizeRun = activeRun.takeIf { execution == HistoryExecution.Running }
            LaunchedWhenInteractive(visit, summarizeRun) { visit?.showRunActivity(summarizeRun) }
            val activityText =
                visit?.activityText?.collectAsStateWithLifecycle()?.value?.takeIf {
                    it.runId == summarizeRun
                }
            val conversationRow by rememberConversationRow(listState, threadId)
            val gmailActionsEnabled = thread != null && !missing && shareVisit == null
            val gmailAttachmentsEnabled =
                gmailActionsEnabled &&
                    actionCards
                        ?.gmailAttachments
                        ?.switches
                        ?.collectAsStateWithLifecycle()
                        ?.value
                        ?.get(GmailReviewSwitch) == true
            val gmailTriggersEnabled =
                gmailActionsEnabled &&
                    remoteAccessVerified &&
                    onFollowup != null &&
                    actionCards
                        ?.gmailTriggers
                        ?.switches
                        ?.collectAsStateWithLifecycle()
                        ?.value
                        ?.get(GmailReviewSwitch) == true
            val rowActionContext =
                remember(
                    threadId,
                    actionOrgId,
                    actionUserId,
                    htmlPreviewEnabled,
                    chatFormsEnabled,
                    gmailAttachmentsEnabled,
                    gmailTriggersEnabled,
                ) {
                    ConversationActionContext(
                        threadId = threadId,
                        orgId = actionOrgId,
                        userId = actionUserId,
                        htmlPreviewEnabled = htmlPreviewEnabled,
                        chatFormsEnabled = chatFormsEnabled,
                        gmailAttachmentsEnabled = gmailAttachmentsEnabled,
                        gmailTriggersEnabled = gmailTriggersEnabled,
                    )
                }
            val completion = presentation?.completion?.takeIf { activity == null }
            val candidate = completion?.takeIf {
                it.followupKey != null && onFollowup != null && shareVisit == null
            }
            val interactiveLinks = onLink != null || linkHost.hasNativeLinks
            val artifactCards = artifactActions != null
            val inlineImages = artifactActions?.images != null
            val markdownTimeFormat = rememberMarkdownTimeFormat()
            // A fixed suggestion can contradict a preview the reader can still change.
            val hasOptions =
                remember(
                    candidate,
                    rowActionContext,
                    interactiveLinks,
                    artifactCards,
                    inlineImages,
                    markdownTimeFormat,
                ) {
                    candidate?.replies?.any {
                        it.hasOptionsCard(
                            rowActionContext,
                            interactiveLinks = interactiveLinks,
                            artifactCards = artifactCards,
                            inlineImages = inlineImages,
                            timeFormat = markdownTimeFormat,
                        )
                    } == true
                }
            val followupKey = candidate?.followupKey.takeUnless { hasOptions }
            LaunchedWhenInteractive(visit, followupKey, hasOptions) {
                if (hasOptions) visit?.clearFollowup() else visit?.showFollowup(followupKey)
            }
            // A cached transcript can be laid out before the foreground read visit attaches.
            val followupResult =
                visit?.followup?.collectAsStateWithLifecycle()?.value?.takeIf {
                    it.key == followupKey
                } ?: followupKey?.let { model.cachedFollowup(threadId, state.generation, it) }
            // The composer below offers the suggestion and the stop control.
            val composerLink = LocalConversationComposerLink.current
            if (composerLink != null) {
                val suggested = followupResult?.followup?.prompt
                // Output can still list a run the transcript has finished; only a run shown as
                // working takes the Send slot.
                val stoppable = controls.takeIf { execution == HistoryExecution.Running }
                SideEffect { composerLink.publish(stoppable, suggested) }
                DisposableEffect(composerLink) { onDispose { composerLink.publish(null, null) } }
            }
            val incomingTimeline =
                remember(content, activity, activeMessage, replying, completion, summarizeRun) {
                    conversationTimeline(
                        content = content,
                        activity = activity,
                        activeMessage = activeMessage,
                        replying = replying,
                        completion = completion,
                        summarizeRun = summarizeRun,
                    )
                }
            // A read behind content that is already there stays silent until it keeps failing.
            val syncFailing =
                hasContent &&
                    !missing &&
                    (state.phase == HistoryPhase.Failed || state.consecutiveReadFailures >= 3)
            if (syncFailing && feedback != null) {
                var acknowledged by remember(model, threadId) { mutableStateOf(false) }
                val streak = remember(model, threadId) { Any() }
                if (!acknowledged) {
                    PaneFeedbackRetry(
                        feedback,
                        streak,
                        stringResource(R.string.chat_sync_failed),
                        retry = model::retry,
                        onDismissed = { acknowledged = true },
                    )
                }
            }
            val linkTarget = linkPosition?.destination
            val searchMessage =
                remember(transcript, searchMessageAnchor) {
                    searchMessageAnchor?.let { transcript?.searchMessage(it.sequence) }
                }
            val requestedSearchTarget =
                if (searchMessage != null && searchMessageAnchor != null) {
                    key(searchMessageAnchor, searchMessage, inlineImages) {
                        val target by
                            produceState<ConversationFindTarget?>(null) {
                                value =
                                    withContext(Dispatchers.Default) {
                                        searchMessage.workspaceSearchTarget(
                                            searchMessageAnchor.range,
                                            inlineImages,
                                        )
                                    }
                            }
                        target
                    }
                } else null
            var revealedSearchTarget by
                remember(model, threadId) { mutableStateOf<ConversationFindTarget?>(null) }
            val searchTarget =
                if (searchMessageAnchor == null) revealedSearchTarget else requestedSearchTarget
            val readingTarget = findTarget ?: linkTarget ?: searchTarget
            // Keep cached history usable while a failed lookup awaits a retry.
            val waitingForSearch =
                searchMessageAnchor != null &&
                    searchTarget == null &&
                    !missing &&
                    state.phase != HistoryPhase.Failed
            LaunchedWhenInteractive(model, thread?.id, searchMessageAnchor) {
                val anchor = searchMessageAnchor ?: return@LaunchedWhenInteractive
                if (thread != null && model.searchMessageIsMissing(threadId, anchor.sequence)) {
                    revealedSearchTarget = null
                    onSearchMessageResolved(anchor, false)
                }
            }
            val searchPositioned = requestedSearchTarget?.positioned == true
            LaunchedWhenInteractive(searchMessageAnchor, requestedSearchTarget, searchPositioned) {
                if (
                    searchMessageAnchor != null && requestedSearchTarget != null && searchPositioned
                ) {
                    revealedSearchTarget = requestedSearchTarget
                    onSearchMessageResolved(searchMessageAnchor, true)
                }
            }
            val targetMessageId =
                remember(readingTarget, content) {
                    when {
                        readingTarget == null -> null
                        !readingTarget.isRun -> readingTarget.id
                        else ->
                            content
                                .firstOrNull { it.message.runId == readingTarget.id }
                                ?.firstMessageId
                    }
                }
            key(model, threadId) {
                val position = rememberLazyListState()
                val sendMotion = LocalSendMotion.current.takeIf { interactive }
                val timelineFocus = remember { FocusRequester() }
                val returningCode = codeReading?.returning?.takeIf { it.threadId == threadId }
                val inputMode = LocalInputModeManager.current
                var returnFromKeyboardQueue by remember { mutableStateOf(false) }
                LaunchedWhenInteractive(queueOpen) {
                    if (
                        !queueOpen &&
                            queue.isEmpty() &&
                            inputMode.inputMode.isKeyboardFocus(returnFromKeyboardQueue)
                    )
                        timelineFocus.requestFocus()
                    returnFromKeyboardQueue = queueOpen && queueOpenedFromKeyboard
                }
                // Defer status changes that would resize the row under an active reading gesture.
                val committed = remember { ConversationBookkeeping(incomingTimeline) }
                val completionAnchor = completion?.anchorKey
                val holdTimeline by
                    remember(position, completionAnchor, incomingTimeline) {
                        derivedStateOf(structuralEqualityPolicy()) {
                            position.isScrollInProgress &&
                                position.canScrollBackward &&
                                (position.firstVisibleRowIsStatus() ||
                                    position.firstVisibleMessage()?.let { message ->
                                        committed.timeline.finishChangedFor(
                                            message,
                                            completionAnchor,
                                        )
                                    } == true)
                        }
                    }
                val shareRows = sharing?.rows
                val shareReady =
                    sharing != null && sharing.progress != ConversationShareProgress.Preparing
                val timeline =
                    if (shareReady) shareRows.orEmpty().asReversed()
                    else if (holdTimeline && !missing) committed.timeline else incomingTimeline
                var originalSharePosition by rememberConversationSharePosition()
                val restoringSharePosition = shareVisit == null && originalSharePosition != null
                SideEffect {
                    if (shareVisit != null) {
                        val original =
                            originalSharePosition
                                ?: position.captureSharePosition().also {
                                    originalSharePosition = it
                                }
                        if (shareReady && !original.selectionPresented) {
                            position.restoreSharePosition(timeline, original, incomingTimeline)
                            originalSharePosition = original.copy(selectionPresented = true)
                        }
                    } else if (
                        originalSharePosition != null && (incomingTimeline.isNotEmpty() || missing)
                    ) {
                        position.restoreSharePosition(
                            incomingTimeline,
                            checkNotNull(originalSharePosition),
                        )
                        originalSharePosition = null
                    }
                }
                val runningRows =
                    if (execution == HistoryExecution.Running) setOf(TimelineActivity)
                    else emptySet()
                val runningFrame = rememberRunningWaveFrame(position, runningRows)
                val scope = rememberCoroutineScope()
                var initialReadingPosition by
                    remember(linkPosition) {
                        mutableStateOf<ReadingPosition?>(null)
                    }
                var positioned by remember(linkPosition, searchTarget) { mutableStateOf(false) }
                var transcriptShown by remember { mutableStateOf(false) }
                var findViewport by remember { mutableStateOf<LayoutCoordinates?>(null) }
                val previewId = content.lastOrNull()?.preview?.eventId
                var lastPreviewId by remember { mutableStateOf(previewId) }
                val newestReply =
                    remember(content) {
                        content
                            .lastOrNull {
                                it.message.role == HistoryRole.Assistant &&
                                    it.message.blocks.isNotEmpty()
                            }
                            ?.message
                            ?.id
                    }
                val atEnd by
                    remember(position, sendMotion) {
                        derivedStateOf {
                            position.layoutInfo.totalItemsCount > 0 &&
                                (!position.canScrollBackward || sendMotion?.movesList == true)
                        }
                    }
                val density = LocalDensity.current
                val showQueue = queueOpen && !missing
                val jumpDistance = with(density) { 80.dp.roundToPx() }
                // Measure the tail and the nearest four rows, including their message spacing.
                val recentKeys =
                    remember(timeline) { listOf(TimelineEnd) + timeline.take(4).map { it.key } }
                val recentSizes = remember(position) { mutableStateMapOf<String, Int>() }
                val pastJumpThreshold by
                    remember(position, jumpDistance, recentKeys) {
                        derivedStateOf { position.pastEnd(jumpDistance, recentKeys, recentSizes) }
                    }
                SideEffect { recentSizes.keys.retainAll(recentKeys.toSet()) }
                LaunchedEffect(model, threadId, linkPosition, returningCode) {
                    val source = linkPosition?.source
                    initialReadingPosition =
                        ReadingPosition(
                            when {
                                returningCode != null -> returningCode.anchor
                                source != null -> source.anchor
                                else -> model.restoreReadingAnchor(threadId)
                            },
                        )
                }
                val foundIndex =
                    remember(targetMessageId, timeline) {
                        if (targetMessageId == null) -1
                        else
                            timeline.indexOfFirst {
                                it is ConversationMessage && it.includes(targetMessageId)
                            }
                    }
                val pendingFind = readingTarget?.takeUnless { it.positioned }
                val restored = initialReadingPosition
                val restoredAnchor = restored?.anchor.takeUnless { positioned }
                val restoredIndex =
                    remember(restoredAnchor, timeline) {
                        restoredAnchor?.let { anchor ->
                            timeline.indexOfFirst {
                                it is ConversationMessage &&
                                    (it.key == anchor.eventId || it.includes(anchor.eventId))
                            }
                        } ?: -1
                    }
                // Keep cached rows readable while an absent target waits for catch-up.
                val waitingForAnchor =
                    (pendingFind != null && foundIndex < 0 ||
                        restoredAnchor != null && restoredIndex < 0) &&
                        state.phase == HistoryPhase.Loading
                val canPosition =
                    restored != null &&
                        !positioned &&
                        !waitingForAnchor &&
                        !waitingForSearch &&
                        (hasContent || missing)
                val positionOnFirstMeasure =
                    canPosition && hasContent && !missing && !transcriptShown && pendingFind == null
                val showTimeline =
                    !hasContent ||
                        missing ||
                        pendingFind != null ||
                        transcriptShown ||
                        positioned ||
                        positionOnFirstMeasure ||
                        restored != null && (waitingForAnchor || waitingForSearch)
                val visibleTimeline = if (showTimeline) timeline else emptyList()
                val ratingModel =
                    model.responseFeedback?.takeIf {
                        thread != null && !missing && remoteAccessVerified
                    }
                val ratings =
                    ratingModel?.state?.collectAsStateWithLifecycle()?.value?.takeIf {
                        it.threadId == threadId
                    }
                LaunchedWhenInteractive(
                    ratingModel,
                    visit,
                    enabled =
                        ratingModel != null &&
                            visit != null &&
                            !transcript?.responseRunIds.isNullOrEmpty() &&
                            shareVisit == null,
                ) {
                    visit?.showResponseFeedback()
                }
                val usageStore = model.runUsage
                val terminatedRuns =
                    transcript
                        ?.terminatedRunIds
                        ?.takeIf { usageStore != null && remoteAccessVerified && !missing }
                        .orEmpty()
                val usageAnchors =
                    remember(visibleTimeline, terminatedRuns, shareVisit) {
                        if (terminatedRuns.isEmpty() || shareVisit != null) emptyMap()
                        else runUsageAnchors(visibleTimeline, terminatedRuns)
                    }
                val latestUsageAnchors by rememberUpdatedState(usageAnchors)
                val lifecycle = LocalLifecycleOwner.current.lifecycle
                LaunchedWhileInteractive(
                    usageStore,
                    threadId,
                    position,
                    lifecycle,
                    remoteAccessVerified,
                    shareVisit,
                ) {
                    if (usageStore == null || !remoteAccessVerified || shareVisit != null)
                        return@LaunchedWhileInteractive
                    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        val viewport = Any()
                        try {
                            snapshotFlow {
                                if (latestUsageAnchors.isEmpty()) emptyList()
                                else
                                    position.layoutInfo.visibleItemsInfo.mapNotNull {
                                        latestUsageAnchors[it.key]
                                    }
                            }
                                .collect { usageStore.show(threadId, viewport, it) }
                        } finally {
                            usageStore.hide(viewport)
                        }
                    }
                }
                val usageResults =
                    usageStore
                        ?.state
                        ?.collectAsStateWithLifecycle()
                        ?.value
                        ?.takeIf { it.threadId == threadId && remoteAccessVerified && !missing }
                        ?.results
                        .orEmpty()
                val selectedUsage =
                    interaction.usageRunId
                        ?.takeIf { interactive && it in terminatedRuns && shareVisit == null }
                        ?.let { usageResults[it]?.usage }
                LaunchedEffect(interaction, interaction.usageRunId, selectedUsage) {
                    if (selectedUsage == null) interaction.usageRunId = null
                }
                val canInvokeReplyAction = { interactive && interaction.canAct() }
                val onForkSelection: ((HistoryMessage, ComposerFeedbackSelection) -> Boolean)? =
                    if (onForkReply != null && shareVisit == null && shareReplyId == null) {
                        { message, selection ->
                            canInvokeReplyAction() && onForkReply(message, selection)
                        }
                    } else null
                fun turnActionsFor(row: ConversationTimelineRow): ResolvedTurnActions? =
                    resolveTurnActions(
                        row = row,
                        transcript = transcript,
                        usageAnchors = usageAnchors,
                        usageResults = usageResults,
                        debugRunLinksEnabled = debugRunLinksEnabled,
                        shareSelectionActive = shareVisit != null,
                        canShareReply = onShareReply != null,
                        canForkReply = onForkReply != null,
                        ratingModel = ratingModel,
                        ratings = ratings,
                    )
                val tail = timeline.firstOrNull()
                val tailHasTurnActions = tail != null && turnActionsFor(tail)?.isVisible == true
                // Reserve end space in the stable item so the reverse list's origin stays fixed.
                val endSpacerHeight =
                    when {
                        tail is ConversationCompletion ->
                            ConversationTaskEndSpace - ConversationCompletionEndInset
                        // Read confirmation requires the end item to be visible at the viewport
                        // edge.
                        tail is ConversationActivityRow -> ConversationActivityEndInset
                        tailHasTurnActions -> ConversationTaskEndSpace - ReplyActionEndInset
                        tail is ConversationMessage && tail.message.isTurnFeedback() ->
                            ConversationTaskEndSpace
                        else -> DefaultTimelineEndClearance
                    }
                val endSpacerPx = with(density) { endSpacerHeight.roundToPx() }
                val currentTimeline by rememberUpdatedState(timeline)
                val currentEndSpacerPx by rememberUpdatedState(endSpacerPx)
                val scrollItemHeight: (Int) -> Int? =
                    remember(recentSizes) {
                        { lazyIndex ->
                            if (lazyIndex == 0) {
                                currentEndSpacerPx
                            } else {
                                currentTimeline.getOrNull(lazyIndex - 1)?.key?.let(recentSizes::get)
                            }
                        }
                    }
                val waitingForTimeline = waitingForHistory || !showTimeline
                val showSkeleton =
                    waitingForTimeline &&
                        thread != null &&
                        key(threadId) {
                            rememberContentPresentationSkeleton(
                                state.readRound,
                                preparing = !showTimeline,
                                readScope = Unit,
                            )
                        }
                val jumpIndex = if (pendingFind == null) -1 else foundIndex
                val row = (if (jumpIndex >= 0) jumpIndex else restoredIndex) + 1
                val offset =
                    if (jumpIndex < 0 && restoredIndex >= 0 && restoredAnchor != null)
                        with(density) {
                            restoredAnchor.offsetDp.dp.roundToPx() -
                                DefaultTimelineEndClearance.roundToPx()
                        }
                    else 0
                if (showTimeline && hasContent && !missing && !transcriptShown) {
                    SideEffect {
                        if (positionOnFirstMeasure) {
                            // Set the scroll request as the transcript replaces the loading rows.
                            position.requestScrollToItem(row, offset)
                            positioned = true
                        }
                        transcriptShown = true
                    }
                }
                LaunchedEffect(
                    linkPosition,
                    searchTarget,
                    canPosition,
                    positionOnFirstMeasure,
                    pendingFind,
                    jumpIndex,
                    row,
                    offset,
                ) {
                    if (!canPosition || positionOnFirstMeasure) return@LaunchedEffect
                    if (pendingFind == null) {
                        position.scrollToItem(row, offset)
                    } else {
                        // A reader's gesture can cancel the scroll without cancelling this entry.
                        coroutineScope { launch { position.scrollToItem(row, offset) }.join() }
                        if (interactive && jumpIndex < 0) pendingFind.finishPositioning()
                    }
                    positioned = true
                }
                if (interactive && positioned && pendingFind != null && jumpIndex < 0) {
                    LaunchedEffect(pendingFind) { pendingFind.finishPositioning() }
                }
                if (onLinkUnavailable != null) {
                    val missingLinkTarget =
                        positioned &&
                            linkTarget != null &&
                            readingTarget === linkTarget &&
                            foundIndex < 0
                    val linkUnavailable = missing || firstReadFailed || missingLinkTarget
                    val confirmedUnavailable =
                        missing ||
                            missingLinkTarget &&
                                state.phase == HistoryPhase.Ready &&
                                state.source == ChatListSource.Network
                    LaunchedWhenInteractive(linkUnavailable, confirmedUnavailable, linkPosition) {
                        if (linkUnavailable) onLinkUnavailable(confirmedUnavailable)
                    }
                }
                if (onNotificationRunUnavailable != null && linkTarget != null) {
                    // Share selection and deferred layout can omit rows from the conversation
                    // history.
                    val latestTimelineHistory = rememberUpdatedState(state)
                    val latestMissing = rememberUpdatedState(missing)
                    val latestReadingTarget = rememberUpdatedState(readingTarget)
                    val latestTargetMessageId = rememberUpdatedState(targetMessageId)
                    val latestOnNotificationRunUnavailable =
                        rememberUpdatedState(onNotificationRunUnavailable)
                    LaunchedWhileInteractive(model, thread?.id, linkTarget) {
                        if (thread == null) return@LaunchedWhileInteractive
                        val confirmed =
                            model.awaitConfirmedHistory(threadId) ?: return@LaunchedWhileInteractive
                        val hasRun = snapshotFlow {
                            val history = latestTimelineHistory.value
                            when {
                                latestMissing.value -> true
                                latestReadingTarget.value !== linkTarget -> null
                                history.generation == confirmed.generation &&
                                    (history.confirmation?.revision ?: 0L) >= confirmed.revision &&
                                    history.phase == HistoryPhase.Ready &&
                                    history.source == ChatListSource.Network ->
                                    latestTargetMessageId.value != null
                                else -> null
                            }
                        }
                            .filterNotNull()
                            .first()
                        if (!hasRun) latestOnNotificationRunUnavailable.value()
                    }
                }
                val awaitingFindPosition = foundIndex >= 0 && pendingFind != null
                val revealTarget = pendingFind?.takeIf {
                    interactive && positioned && foundIndex >= 0
                }
                if (revealTarget != null) {
                    val findRowKey = timeline[foundIndex].key
                    LaunchedEffect(position, findRowKey) {
                        // A folded reply may still be laying out when the reader scrolls away.
                        snapshotFlow {
                            !position.shows(findRowKey)
                        }
                            .first { it }
                        revealTarget.finishPositioning()
                    }
                }
                val revealFindHit: (suspend (LayoutCoordinates) -> Unit)? =
                    if (revealTarget != null) {
                        { hit ->
                            try {
                                val viewport = snapshotFlow {
                                    findViewport?.takeIf { it.isAttached }
                                }
                                    .filterNotNull()
                                    .first()
                                if (hit.isAttached) {
                                    val bounds =
                                        viewport.localBoundingBoxOf(hit, clipBounds = false)
                                    val targetTop =
                                        (viewport.size.height - bounds.height).coerceAtLeast(0f) /
                                            2f
                                    // The timeline scrolls in reverse layout order.
                                    position.scrollBy(targetTop - bounds.top)
                                }
                            } finally {
                                revealTarget.finishPositioning()
                            }
                        }
                    } else null
                LaunchedWhileInteractive(readingTarget, pendingFind) {
                    if (pendingFind == null) readingTarget?.expireHighlight()
                }
                val readingReady = positioned && !awaitingFindPosition && !waitingForSearch
                val sendArrives = shareVisit == null && sendMotion?.carries(previewId) == true
                if (sendMotion != null) SideEffect { sendMotion.shownMessageId = previewId }
                if (sendArrives && previewId != null) {
                    val sentRow = timeline.indexOfFirst {
                        it is ConversationMessage && it.message.sendIdentity == previewId
                    }
                    val rowAbove = timeline.getOrNull(sentRow + 1)?.key
                    SideEffect {
                        if (
                            sendMotion.claim(previewId) &&
                                positioned &&
                                previewId != lastPreviewId &&
                                sentRow >= 0 &&
                                rowAbove != null
                        )
                            position.holdRowsAbove( // The end spacer comes before the newest row.
                                sentRow + 2,
                                rowAbove,
                                with(density) { DefaultTimelineEndClearance.roundToPx() },
                            )
                    }
                }
                LaunchedEffect(positioned, previewId) {
                    // A newly submitted local preview is an action in this chat. A restored preview
                    // belongs to the original attempt and should leave the restored reading
                    // position.
                    if (sendArrives && positioned) {
                        pendingFind?.finishPositioning()
                        // The confirmed copy can replace the preview while the text is in the air.
                        scope.launch { position.moveWithSend(sendMotion, scrollItemHeight) }
                    } else if (
                        shareVisit == null &&
                            positioned &&
                            previewId != null &&
                            previewId != lastPreviewId
                    ) {
                        pendingFind?.finishPositioning()
                        position.scrollToItem(0)
                    }
                    lastPreviewId = previewId
                }
                val latestConfirmed =
                    remember(transcript, content) {
                        val id =
                            transcript
                                ?.messages
                                ?.lastOrNull {
                                    it.visibleInConversation() &&
                                        it.id !in transcript.pendingInputIds
                                }
                                ?.id
                        content.lastOrNull { it.includes(id) }?.key
                    }
                val completingReply = latestConfirmed?.takeIf { it == completionAnchor }
                val latestAtReadingEdge by
                    remember(position, latestConfirmed, completionAnchor) {
                        derivedStateOf {
                            val laidOut = position.layoutInfo.visibleItemsInfo
                            val latest = laidOut.firstOrNull { it.key == latestConfirmed }
                            when {
                                latest == null && latestConfirmed != null -> false
                                atEnd ->
                                    position.firstVisibleItemIndex == 0 &&
                                        laidOut.any { it.key == TimelineEnd }
                                latest != null && latest.key == completionAnchor ->
                                    // Suggestions can fill a short viewport below the newest reply.
                                    position.firstVisibleItemIndex < latest.index ||
                                        position.firstVisibleItemIndex == latest.index &&
                                            position.firstVisibleItemScrollOffset == 0
                                else -> false
                            }
                        }
                    }
                val destinationResumed = rememberDestinationResumed()
                val displayedConfirmation =
                    when {
                        !destinationResumed || shareVisit != null -> null
                        !readingReady || latestConfirmed == null || !latestAtReadingEdge -> null
                        state.confirmation != null -> state.confirmation
                        else ->
                            state.cachedConfirmation?.let { cached ->
                                val canConfirm by
                                    remember(listState, threadId, cached.readBoundary) {
                                        derivedStateOf(structuralEqualityPolicy()) {
                                            listState.value.canConfirmCachedRead(
                                                threadId,
                                                cached.readBoundary,
                                            )
                                        }
                                    }
                                cached.takeIf { canConfirm }
                            }
                    }
                LaunchedEffect(visit, displayedConfirmation) {
                    displayedConfirmation?.let { visit?.confirmDisplayed(it) }
                }
                val trackReply = readingReady && shareVisit == null && !restoringSharePosition
                val replyBadge =
                    committed.replyBadge(
                        trackReply && interactive && latestAtReadingEdge,
                        trackReply && (!atEnd || completingReply != null),
                        newestReply,
                    )
                SideEffect {
                    if (trackReply) {
                        // At the end, the reverse list stays anchored as the completion row grows.
                        if (!atEnd) {
                            position.keepMessageWhenStatusMoves(
                                committed.timeline,
                                timeline,
                                completionAnchor,
                            )
                        }
                    }
                    committed.timeline = timeline
                    committed.commitReply(newestReply, replyBadge)
                }
                LaunchedWhileInteractive(
                    model,
                    thread?.id,
                    position,
                    readingReady,
                    density,
                    shareVisit,
                ) {
                    if (!readingReady || thread == null || shareVisit != null)
                        return@LaunchedWhileInteractive
                    snapshotFlow {
                        when {
                            position.isScrollInProgress -> null
                            !position.canScrollBackward -> ReadingPosition(null)
                            else ->
                                position.firstVisibleMessage()?.let {
                                    ReadingPosition(it.readingAnchor(density))
                                }
                        }
                    }
                        .filterNotNull()
                        .collect { model.rememberReadingAnchor(threadId, it.anchor) }
                }
                val revealHiddenReply = atEnd && completingReply != null && !latestAtReadingEdge
                val newReplyUnseen =
                    replyBadge.newReply || (!replyBadge.hasSeenLatest && conversationRow.unread)
                val jump =
                    when {
                        workflowOpen || sendMotion?.movesList == true -> null
                        shareVisit != null -> null
                        missing || !readingReady -> null
                        newReplyUnseen && (position.canScrollBackward || revealHiddenReply) ->
                            R.string.conversation_new_reply
                        atEnd || !position.canScrollBackward -> null
                        !pastJumpThreshold -> null
                        activity != null -> R.string.conversation_view_progress
                        else -> R.string.conversation_jump_latest
                    }
                val restoringLink = linkHost.restoreKey ?: linkFocusKey
                val linkRestored = {
                    if (linkHost.restoreKey != null) linkHost.restored() else onLinkFocusRestored()
                }
                val links =
                    if (interactiveLinks) {
                        linkHost.actions(
                            onLink = onLink,
                            readingAnchor = {
                                position
                                    .firstVisibleMessage()
                                    ?.takeIf { position.canScrollBackward }
                                    ?.readingAnchor(density)
                            },
                            restoreKey =
                                restoringLink.takeIf { destinationResumed && readingReady },
                            restored = linkRestored,
                            canOpenTrigger = canOpenTriggerLink,
                        )
                    } else null
                val browserUnavailable =
                    remember(onBrowserUnavailable, threadId) {
                        onBrowserUnavailable?.let { report -> { report(threadId) } }
                    }
                val sourceFocus = artifactActions?.restoreKey ?: restoringLink
                val imageReply = imageFocusReply(sourceFocus)
                val attachmentMessage = attachmentFocusMessage(sourceFocus)
                val artifactTurn = artifactCardFocusTurn(sourceFocus)
                val returnMessage =
                    imageReply
                        ?: attachmentMessage
                        ?: artifactTurn
                        ?: triggerFocusMessage(restoringLink)
                        ?: markdownLinkFocusReply(restoringLink)
                if (destinationResumed && returnMessage != null && readingReady) {
                    LaunchedEffect(sourceFocus, visibleTimeline) {
                        val index = visibleTimeline.indexOfFirst {
                            it is ConversationMessage &&
                                (it.key == artifactTurn || it.includes(returnMessage))
                        }
                        val keyboardMode = inputMode.inputMode == InputMode.Keyboard
                        if (index < 0 && (!keyboardMode || timelineFocus.requestFocus())) {
                            if (artifactActions?.restoreKey != null) artifactActions.restored()
                            else linkRestored()
                        } else if (index >= 0 && !position.shows(visibleTimeline[index].key)) {
                            position.scrollToItem(index + 1)
                        }
                    }
                }
                val visibleArtifacts =
                    if (!destinationResumed || (returnMessage != null && !readingReady)) {
                        artifactActions?.copy(restoreKey = null)
                    } else artifactActions
                val userActions =
                    if (
                        links != null &&
                            onLink != null &&
                            thread != null &&
                            !missing &&
                            remoteAccessVerified &&
                            shareVisit == null &&
                            shareReplyId == null
                    ) {
                        UserMessageActions(
                            rowActionContext,
                            links,
                            visibleArtifacts,
                            canInvoke = canInvokeReplyAction,
                            canOpenReference = canOpenUserReference,
                        )
                    } else null
                if (
                    destinationResumed &&
                        codeReading != null &&
                        returningCode != null &&
                        readingReady
                ) {
                    LaunchedEffect(returningCode, timeline) {
                        val index = timeline.indexOfFirst {
                            it is ConversationMessage && it.includes(returningCode.target.messageId)
                        }
                        if (index < 0) {
                            val keyboardMode = inputMode.inputMode == InputMode.Keyboard
                            if (!keyboardMode || timelineFocus.requestFocus())
                                codeReading.restored(returningCode)
                        } else if (!position.shows(timeline[index].key)) {
                            position.scrollToItem(index + 1)
                        }
                    }
                }
                val codeFocus = LocalFocusManager.current
                val codeKeyboard = LocalSoftwareKeyboardController.current
                // Pending formatting must not overwrite a later copy.
                val currentCopyFeedback by rememberUpdatedState(onCopyFeedback)
                val copyActions =
                    remember(threadId) {
                        ConversationCopyActions { currentCopyFeedback?.invoke(it) }
                    }
                val replyActionBar: @Composable (ResolvedTurnActions, Dp) -> Unit =
                    { actions, topGap ->
                        ConversationReplyActions(
                            actions = actions,
                            htmlPreviewEnabled = htmlPreviewEnabled,
                            optionsText = {
                                actionCards?.optionsActions.textFor(threadId, chatFormsEnabled)
                            },
                            artifacts = visibleArtifacts,
                            onCopyFeedback = copyActions.feedback,
                            canInvoke = canInvokeReplyAction,
                            onShare = { id -> onShareReply?.invoke(id) == true },
                            shareOpened =
                                shareReplyId != null && shareReplyId == actions.shareReplyId,
                            onFork = { output -> onForkReply?.invoke(output, null) == true },
                            forkOpened =
                                forkReplyId != null && forkReplyId == actions.forkMessage?.id,
                            onUsage = { interaction.usageRunId = it },
                            usageOpened =
                                actions.usageRunId != null &&
                                    actions.usageRunId == interaction.usageRunId,
                            active = interactive,
                            topGap = topGap,
                        )
                    }
                val activeCodeReturn = returningCode.takeIf { destinationResumed && readingReady }
                val code = codeReading?.let { reading ->
                    ConversationCodeActions(
                        open = { target, previewOffsetPx ->
                            val anchor = position.firstVisibleMessage()?.readingAnchor(density)
                            codeFocus.clearFocus()
                            codeKeyboard?.hide()
                            reading.open(threadId, target, anchor, previewOffsetPx)
                        },
                        returning =
                            activeCodeReturn?.let {
                                ConversationCodeReturn(it.target, it.previewOffsetPx)
                            },
                        restored = { activeCodeReturn?.let(reading::restored) },
                        feedback = copyActions.feedback,
                        mermaid = reading.mermaid,
                    )
                }
                val settledForMotion =
                    interactive &&
                        visit != null &&
                        !missing &&
                        showTimeline &&
                        readingReady &&
                        sourceFocus == null &&
                        returningCode == null
                val reducedMotion = rememberReducedMotion()
                val motion =
                    if (settledForMotion) {
                        key(visit) {
                            rememberConversationMotion(
                                ConversationMotionFrame(
                                    visibleTimeline,
                                    transcript,
                                    state.liveHistoryAfter,
                                    output,
                                    previewId,
                                    sendCarried = sendArrives || sendMotion?.movesList == true,
                                ),
                                following = !reducedMotion && atEnd && !position.isScrollInProgress,
                                send = sendMotion,
                            )
                        }
                    } else ConversationMotion(emptyList(), null, sendMotion)
                // Let the restored viewport and its initial jump label lay out before enabling its
                // fade.
                var animateJump by
                    remember(visit, settledForMotion, reducedMotion) { mutableStateOf(false) }
                LaunchedEffect(visit, settledForMotion, reducedMotion) {
                    if (settledForMotion && !reducedMotion) {
                        withFrameNanos {}
                        animateJump = true
                    }
                }
                val contentWidth = Modifier.widthIn(max = ConversationContentMaxWidth)
                // iOS keeps the newest avatar moving after its run ends and holds the older ones.
                val liveAvatarRow =
                    timeline
                        .takeIf { interactive && shareVisit == null }
                        ?.liveAvatarRow { turnActionsFor(it)?.isVisible == true }
                val avatarPlayback =
                    if (liveAvatarRow != null && !reducedMotion) rememberReplyAvatarPlayback()
                    else null
                val htmlViewport =
                    if (htmlPreviewEnabled) {
                        val context = LocalContext.current
                        remember(
                            position,
                            context,
                            actionOrgId,
                            actionUserId,
                            density,
                            MaterialTheme.colorScheme.onSurface,
                        ) {
                            ConversationHtmlViewport(position) { startChatWebView(context) }
                        }
                    } else null
                val tableWidthCache = remember(model, threadId) { MarkdownTableWidthCache() }
                DisposableEffect(tableWidthCache) { onDispose { tableWidthCache.clear() } }
                val tableTextMeasurer = rememberTextMeasurer()
                Column(modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    BoxWithConstraints(
                        Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        val emptyViewport =
                            (maxHeight - ConversationPageInset - DefaultTimelineEndClearance)
                                .coerceAtLeast(0.dp)
                        CompositionLocalProvider(
                            LocalConversationBrowserUnavailable provides browserUnavailable,
                            LocalConversationOverlayEpoch provides overlayDismissEpoch,
                            LocalHtmlViewport provides htmlViewport,
                            LocalMarkdownTableWidthCache provides tableWidthCache,
                            LocalMarkdownTextMeasurer provides tableTextMeasurer,
                        ) {
                            val dayLabels =
                                rememberConversationDayLabels(
                                    content,
                                    incomingTimeline,
                                    visibleTimeline,
                                    rememberLocalActivityDates(),
                                )
                            val pageGround = MaterialTheme.colorScheme.background
                            LazyColumn(
                                contentWidth
                                    .fillMaxSize()
                                    .testTag("conversation")
                                    .focusRequester(timelineFocus)
                                    .focusable()
                                    .then(
                                        if (avatarPlayback != null)
                                            Modifier.layoutBounds(avatarPlayback.viewport)
                                        else Modifier,
                                    )
                                    .then(
                                        if (awaitingFindPosition)
                                            Modifier.onGloballyPositioned { findViewport = it }
                                        else Modifier,
                                    )
                                    .underFloatingBars(
                                        { pageGround },
                                        title = titleHeight,
                                        below =
                                            if (underComposer) ({ position.scrolledFromEnd() })
                                            else null,
                                    )
                                    .then(
                                        if (htmlViewport == null) Modifier
                                        else Modifier.layoutBounds(htmlViewport.bounds),
                                    ),
                                state = position,
                                reverseLayout = true,
                                contentPadding =
                                    PaddingValues(
                                        start = ConversationPageInset,
                                        end = ConversationPageInset,
                                        top =
                                            ConversationPageInset +
                                                if (titleHeight == null) 0.dp else ScrollUnderBar,
                                        bottom = if (underComposer) ScrollUnderBar else 0.dp,
                                    ),
                                verticalArrangement = Arrangement.spacedBy(0.dp, Alignment.Top),
                            ) {
                                // A stable last item anchors the viewport even when a stream grows
                                // or the IME resizes it.
                                item(key = TimelineEnd) {
                                    Box(
                                        Modifier.fillMaxWidth()
                                            .height(endSpacerHeight)
                                            .onSizeChanged { recentSizes[TimelineEnd] = it.height },
                                    )
                                }
                                itemsIndexed(visibleTimeline, key = { _, entry -> entry.key }) {
                                    index,
                                    entry ->
                                    val trackSize =
                                        Modifier.animateItem(null, motion.placement, null)
                                            .then(
                                                if (index < 4)
                                                    Modifier.onSizeChanged {
                                                        recentSizes[entry.key] = it.height
                                                    }
                                                else Modifier,
                                            )
                                    val entrance = motion.entrance(entry, ConversationEntrance.Row)
                                    val rowActions = turnActionsFor(entry)
                                    when (entry) {
                                        is ConversationCompletion -> {
                                            if (rowActions != null) {
                                                val hasActions = rowActions.isVisible
                                                Column(
                                                    trackSize
                                                        .fillMaxWidth()
                                                        .padding(
                                                            top =
                                                                if (
                                                                    hasActions &&
                                                                        index < timeline.lastIndex
                                                                )
                                                                    TurnGap
                                                                else 0.dp,
                                                        )
                                                        .conversationEntrance(entrance),
                                                ) {
                                                    if (hasActions) {
                                                        ConversationReplyHeader(
                                                            avatarPlayback.takeIf {
                                                                entry.key == liveAvatarRow
                                                            },
                                                            phase = ReplyPhase.Completed,
                                                        )
                                                    }
                                                    replyActionBar(rowActions, 0.dp)
                                                    ConversationCompletionRow(
                                                        entry.completedAtMillis,
                                                        entry.phraseSeed,
                                                        Modifier.padding(top = OkouSpace.md),
                                                    )
                                                }
                                            } else {
                                                ConversationCompletionRow(
                                                    entry.completedAtMillis,
                                                    entry.phraseSeed,
                                                    trackSize
                                                        .padding(top = OkouSpace.md)
                                                        .conversationEntrance(entrance),
                                                )
                                            }
                                        }
                                        is ConversationActivityRow -> {
                                            Column(
                                                trackSize
                                                    .fillMaxWidth()
                                                    .padding(
                                                        top =
                                                            when {
                                                                index == timeline.lastIndex -> 0.dp
                                                                entry.showHeader -> TurnGap
                                                                else -> OkouSpace.md
                                                            },
                                                    )
                                                    .conversationEntrance(entrance),
                                            ) {
                                                val headerPlayback = avatarPlayback.takeIf {
                                                    entry.key == liveAvatarRow
                                                }
                                                // iOS `ConversationFooterView`: the avatar shares
                                                // the activity line unless actions sit between.
                                                val inlineHeader =
                                                    entry.showHeader &&
                                                        rowActions?.isVisible != true
                                                if (entry.showHeader && !inlineHeader) {
                                                    ConversationReplyHeader(
                                                        avatarPlayback = headerPlayback,
                                                    )
                                                }
                                                if (rowActions != null) {
                                                    replyActionBar(rowActions, 0.dp)
                                                    if (rowActions.isVisible)
                                                        Spacer(Modifier.height(OkouSpace.md))
                                                }
                                                ConversationActivity(
                                                    activityText
                                                        ?.takeIf { it.runId == entry.runId }
                                                        ?.text ?: stringResource(entry.label),
                                                    runningFrame = runningFrame,
                                                    alignTail = index == 0,
                                                    leading =
                                                        if (inlineHeader) {
                                                            {
                                                                ConversationReplyHeader(
                                                                    avatarPlayback = headerPlayback,
                                                                    inline = true,
                                                                )
                                                            }
                                                        } else null,
                                                )
                                            }
                                        }
                                        is ConversationMessage -> {
                                            val entryKey = entry.key
                                            val awaitingFind by
                                                rememberUpdatedState(awaitingFindPosition)
                                            val beforeRichContentResize =
                                                remember(position, entryKey) {
                                                    {
                                                        if (
                                                            !awaitingFind &&
                                                                position.canScrollBackward &&
                                                                !position.isScrollInProgress
                                                        ) {
                                                            position.keepReplyTop(entryKey)
                                                        }
                                                    }
                                                }
                                            if (sharing != null && shareReady) {
                                                val message = entry.message
                                                CompositionLocalProvider(
                                                    LocalMarkdownTimeFormat provides
                                                        markdownTimeFormat,
                                                    LocalBeforeRichContentResize provides
                                                        beforeRichContentResize,
                                                ) {
                                                    Column {
                                                        dayLabels[entry.key]?.let {
                                                            ConversationDayDivider(
                                                                it,
                                                                Modifier.dayTop(
                                                                    index == timeline.lastIndex,
                                                                ),
                                                            )
                                                        }
                                                        ConversationShareChoice(
                                                            message,
                                                            entry = entry,
                                                            optionsText = shareOptionsText,
                                                            artifactActions = visibleArtifacts,
                                                            enabled = sharing.canChoose,
                                                            selected =
                                                                message.id in sharing.selected,
                                                            onClick = {
                                                                shareVisit.toggle(message.id)
                                                            },
                                                            modifier =
                                                                Modifier.padding(
                                                                    top =
                                                                        messageTop(
                                                                            timeline,
                                                                            index,
                                                                            dayLabels[entry.key] !=
                                                                                null,
                                                                        ),
                                                                ),
                                                        )
                                                    }
                                                }
                                                return@itemsIndexed
                                            }
                                            val highlight =
                                                readingTarget
                                                    ?.takeIf {
                                                        positioned &&
                                                            entry.includes(targetMessageId)
                                                    }
                                                    ?.let {
                                                        ConversationFindHighlight(
                                                            it,
                                                            revealFindHit,
                                                            checkNotNull(targetMessageId),
                                                        )
                                                    }
                                            val dayLabel = dayLabels[entry.key]
                                            val followedByFinish =
                                                (timeline.getOrNull(index - 1)
                                                        as? ConversationCompletion)
                                                    ?.anchorKey == entry.key
                                            // Keep a message's lower edge independent of a new
                                            // reply below it.
                                            Column(trackSize.conversationEntrance(entrance)) {
                                                if (dayLabel != null) {
                                                    ConversationDayDivider(
                                                        dayLabel,
                                                        Modifier.dayTop(
                                                            index == timeline.lastIndex,
                                                        ),
                                                    )
                                                }
                                                Spacer(
                                                    Modifier.height(
                                                        messageTop(
                                                            timeline,
                                                            index,
                                                            dayLabel != null,
                                                        ) {
                                                            turnActionsFor(it)?.isVisible == true
                                                        },
                                                    ),
                                                )
                                                entry.message.modelChange?.let {
                                                    ConversationModelNotice(
                                                        conversationModelNoticeLabel(
                                                            it,
                                                            modelOptions,
                                                        ),
                                                        Modifier.padding(bottom = OkouSpace.sm),
                                                    )
                                                }
                                                CompositionLocalProvider(
                                                    LocalConversationCopy provides copyActions,
                                                    LocalMarkdownTimeFormat provides
                                                        markdownTimeFormat,
                                                    LocalBeforeRichContentResize provides
                                                        beforeRichContentResize,
                                                ) {
                                                    val hasTurnActions =
                                                        rowActions?.isVisible == true
                                                    val spaceFinalFrame =
                                                        hasTurnActions ||
                                                            followedByFinish ||
                                                            (index == 0 &&
                                                                !entry.message.isTurnFeedback())
                                                    Box(
                                                        if (spaceFinalFrame)
                                                            Modifier.spaceAfterFinalFrame()
                                                        else Modifier,
                                                    ) {
                                                        ConversationMessageRow(
                                                            entry,
                                                            artifactActions = visibleArtifacts,
                                                            retryRejectedSend =
                                                                if (
                                                                    entry.preview?.rejectedSend !=
                                                                        null &&
                                                                        onRetryRejectedSend != null
                                                                ) {
                                                                    {
                                                                        onRetryRejectedSend(
                                                                            entry.message.id,
                                                                        )
                                                                    }
                                                                } else null,
                                                            findHighlight = highlight,
                                                            links = links,
                                                            userActions = userActions,
                                                            code = code,
                                                            actionContext = rowActionContext,
                                                            avatarPlayback =
                                                                avatarPlayback.takeIf {
                                                                    entry.key == liveAvatarRow
                                                                },
                                                            beforeEarlierRepliesResize = {
                                                                if (
                                                                    !awaitingFindPosition &&
                                                                        !position.isScrollInProgress
                                                                )
                                                                    position.keepReplyTop(entry.key)
                                                            },
                                                            beforeDiagramResize =
                                                                beforeRichContentResize,
                                                            onQuoteSelection =
                                                                if (shareVisit == null)
                                                                    onQuoteSelection
                                                                else null,
                                                            onForkSelection = onForkSelection,
                                                            failureContent = recovery,
                                                            motion = motion,
                                                        )
                                                    }
                                                    if (rowActions != null) {
                                                        val isUserTurnActions =
                                                            entry.message.role == HistoryRole.User
                                                        if (isUserTurnActions && hasTurnActions) {
                                                            Spacer(Modifier.height(TurnGap))
                                                            ConversationReplyHeader(
                                                                avatarPlayback.takeIf {
                                                                    entry.key == liveAvatarRow
                                                                },
                                                                phase = ReplyPhase.Completed,
                                                            )
                                                        }
                                                        replyActionBar(
                                                            rowActions,
                                                            if (isUserTurnActions) 0.dp
                                                            else ReplyActionTopGap,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                if (visibleTimeline.isEmpty() && !shareReady) {
                                    item(key = TimelineInitial) {
                                        when {
                                            missing ->
                                                ContentReadFeedback(UiR.string.history_missing)
                                            waitingForTimeline ->
                                                if (showSkeleton)
                                                    OkouChatSkeleton(
                                                        contentDescription =
                                                            stringResource(
                                                                R.string.history_loading,
                                                            ),
                                                    )
                                            firstReadFailed ->
                                                ConversationLoadFailure(
                                                    model::retry,
                                                    Modifier.height(emptyViewport),
                                                )
                                            transcript != null && queue.isEmpty() ->
                                                ContentEmpty(
                                                    R.string.history_empty,
                                                    emptyViewport,
                                                    icon = UiR.drawable.okou_ic_chat_bubble,
                                                )
                                        }
                                    }
                                } else {
                                    // Keep an anchor above the oldest reply, too.
                                    item(key = TimelineStart) {}
                                }
                            }
                        }
                        if (!underComposer && positioned && !atEnd && position.canScrollBackward) {
                            val background = MaterialTheme.colorScheme.background
                            Box(
                                contentWidth
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .height(ReadingEdgeFadeHeight)
                                    .testTag("conversation_reading_fade")
                                    .background(
                                        Brush.verticalGradient(
                                            listOf(Color.Transparent, background),
                                        ),
                                    ),
                            )
                        }
                        // The jump and feedback float over the transcript to preserve its reading
                        // viewport.
                        Column(
                            contentWidth.align(Alignment.BottomCenter).fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            ConversationJumpOverlay(jump, animate = animateJump && !workflowOpen) {
                                selected ->
                                scope.launch {
                                    if (reducedMotion) position.scrollToItem(0)
                                    else position.glideTo(0, scrollItemHeight)
                                    if (
                                        selected == R.string.conversation_new_reply &&
                                            completingReply != null &&
                                            !latestAtReadingEdge
                                    ) {
                                        val replyIndex = timeline.indexOfFirst {
                                            it.key == completingReply
                                        }
                                        if (replyIndex >= 0) {
                                            if (reducedMotion) position.scrollToItem(replyIndex + 1)
                                            else position.glideTo(replyIndex + 1, scrollItemHeight)
                                        }
                                    }
                                    timelineFocus.restoreFocusIfKeyboard(inputMode)
                                }
                            }
                            if (feedback != null && !showQueue) {
                                WorkspaceFeedbackHost(
                                    feedback,
                                    Modifier.padding(bottom = feedbackBottomPadding)
                                        .testTag("conversation_feedback"),
                                    manageTimeout = false,
                                    restorePaneFocus =
                                        restorePaneFocus?.let { restore -> { restore() } },
                                )
                            }
                        }
                        if (positioned && findTarget != null && foundIndex < 0) {
                            Text(
                                stringResource(R.string.conversation_find_unavailable),
                                contentWidth
                                    .align(Alignment.TopCenter)
                                    .background(MaterialTheme.colorScheme.surface)
                                    .padding(horizontal = 16.dp, vertical = 8.dp)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
                if (showQueue)
                    ConversationQueueModal(
                        queue,
                        controls,
                        feedback,
                        queuePosition ?: rememberLazyListState(),
                        dismissQueue,
                    )
                if (selectedUsage != null) {
                    ConversationUsagePanel(
                        selectedUsage,
                        onDismiss = { interaction.usageRunId = null },
                    )
                }
                if (interactive && shareVisit == null && ratingModel != null && ratings != null) {
                    ResponseFeedbackSheet(ratings, ratingModel)
                }
                linkHost.Overlay(
                    missing = missing,
                    onLink = onLink,
                    onQuoteSelection = onQuoteSelection.takeIf { shareVisit == null },
                )
            }
        }
    }
}

private val TimelineFixedKeys =
    setOf(TimelineEnd, TimelineStart, TimelineInitial, TimelineActivity, ConversationCompletionKey)

internal fun conversationTimeline(
    content: List<ConversationMessage>,
    @StringRes activity: Int?,
    activeMessage: ConversationMessage?,
    replying: Boolean,
    completion: ConversationCompletion?,
    summarizeRun: String?,
): List<ConversationTimelineRow> {
    val messages = content.asReversed()
    return buildList {
        addAll(messages)
        if (completion != null) {
            val index = messages.indexOfFirst { it.key == completion.anchorKey }
            add(index.coerceAtLeast(0), completion)
        }
        if (activity != null) {
            // Reverse layout places the status below its owning message.
            val anchorIndex = indexOfFirst { row ->
                row is ConversationMessage &&
                    (row.key == activeMessage?.key ||
                        (summarizeRun != null &&
                            row.message.runId == summarizeRun &&
                            row.message.isTurnFeedback()))
            }
            val anchor = getOrNull(anchorIndex) as? ConversationMessage
            val activityRow =
                ConversationActivityRow(
                    activity,
                    showHeader = !replying && anchor?.feedbackHeaderPhase == null,
                    summarizeRun,
                )
            add(anchorIndex.coerceAtLeast(0), activityRow)
        }
    }
}

/** The timeline is newest first, including any status or completion row at the end of a turn. */
internal fun runUsageAnchors(
    timeline: List<ConversationTimelineRow>,
    terminatedRuns: Set<String>,
): Map<Any, String> = buildMap {
    val anchored = hashSetOf<String>()
    for (row in timeline) {
        if (row is ConversationActivityRow) continue
        val run = row.turnActions?.runId ?: continue
        if (run in terminatedRuns && anchored.add(run)) put(row.key, run)
    }
}

/** iOS marks the avatar of the newest answer; a prompt after it leaves none to animate. */
private fun List<ConversationTimelineRow>.liveAvatarRow(
    showsTurnActions: (ConversationTimelineRow) -> Boolean,
): String? {
    for (row in this) {
        when (row) {
            is ConversationCompletion ->
                if (row.turnActions != null && showsTurnActions(row)) return row.key
            is ConversationActivityRow -> if (row.showHeader) return row.key
            is ConversationMessage ->
                when {
                    row.message.role == HistoryRole.User ->
                        return row.key.takeIf { showsTurnActions(row) }
                    row.message.hasReplyBody() || row.feedbackHeaderPhase != null -> return row.key
                }
        }
    }
    return null
}

private fun Modifier.dayTop(oldest: Boolean) =
    padding(top = if (oldest) 0.dp else ConversationPageInset)

/**
 * iOS `ConversationRowProjection`: turns stand 24dp apart, and a row that carries on the one above
 * it (the same sender without a date, a model change or the turn's actions between) 8dp.
 */
private fun messageTop(
    timeline: List<ConversationTimelineRow>,
    index: Int,
    opensDay: Boolean,
    showsTurnActions: (ConversationTimelineRow) -> Boolean = { false },
): Dp {
    val row = timeline[index] as ConversationMessage
    val above =
        timeline.getOrNull(index + 1) ?: return if (opensDay) ConversationPageInset else 0.dp
    if (opensDay || above !is ConversationMessage || showsTurnActions(above)) return TurnGap
    return if (row.continues(above)) ContinuedRowGap else TurnGap
}

private fun ConversationMessage.continues(above: ConversationMessage): Boolean =
    if (message.role == HistoryRole.User)
        above.message.role == HistoryRole.User &&
            message.modelChange == null &&
            message.trigger == null
    else
        feedbackHeaderPhase == null &&
            message.isTurnFeedback() &&
            message.runId != null &&
            message.runId == above.message.runId &&
            above.message.hasReplyBody()

private data class ReadingPosition(val anchor: ConversationAnchor?)

private fun LazyListState.captureSharePosition(): ConversationSharePosition {
    val index = firstVisibleItemIndex
    return ConversationSharePosition(
        layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.key as? String,
        index,
        firstVisibleItemScrollOffset,
    )
}

private fun LazyListState.restoreSharePosition(
    rows: List<ConversationTimelineRow>,
    position: ConversationSharePosition,
    source: List<ConversationTimelineRow>? = null,
) {
    // A grouped reply can split into several choices. The reverse list anchors its bottom edge.
    val anchorKeys = buildSet {
        add(position.key)
        val anchor = source?.firstOrNull { it.key == position.key }
        if (anchor is ConversationMessage) anchor.results.mapTo(this) { it.id }
    }
    val index = rows.indexOfFirst { it.key in anchorKeys }
    if (index >= 0) {
        requestScrollToItem(index + 1, position.offset)
        return
    }
    if (position.index > 0 && source != null) {
        val rowIndices = rows.withIndex().associate { it.value.key to it.index }
        val sourceIndex = (position.index - 1).coerceAtMost(source.size)
        val next = source.asSequence().drop(sourceIndex).firstNotNullOfOrNull { rowIndices[it.key] }
        val previous =
            next
                ?: source.subList(0, sourceIndex).asReversed().firstNotNullOfOrNull {
                    rowIndices[it.key]
                }
        requestScrollToItem(previous?.plus(1) ?: 0)
        return
    }
    requestScrollToItem(position.index.coerceAtMost(rows.size), position.offset)
}

private fun LazyListState.keepReplyTop(key: String) {
    val reply = layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
    // The next item in reverse order starts at the reply's top edge.
    requestScrollToItem(reply.index + 1, -(reply.offset + reply.size))
}

private fun LazyListItemInfo.readingAnchor(
    density: Density,
): ConversationAnchor = // The saved offset is relative to the original 16dp reference, including
    // across upgrades.
    ConversationAnchor(
        key as String,
        with(density) { (DefaultTimelineEndClearance.roundToPx() - offset).toDp().value },
    )

internal data class ConversationRow(
    val chat: ConfirmedChat?,
    val modelEdits: ConversationModelEdits?,
    val unread: Boolean,
)

@Composable
internal fun rememberListedChat(list: State<ChatListUiState>, threadId: String?) =
    remember(list, threadId) {
        // Indicator and pending-action updates reuse the same immutable list.
        val threads by derivedStateOf(referentialEqualityPolicy()) { list.value.threads }
        derivedStateOf(structuralEqualityPolicy()) {
            threadId?.let { id -> threads.firstOrNull { it.id == id } }
        }
    }

@Composable
internal fun rememberConversationRow(
    list: State<ChatListUiState>,
    threadId: String,
): State<ConversationRow> {
    val chat by rememberListedChat(list, threadId)
    return remember(list, threadId) {
        derivedStateOf(structuralEqualityPolicy()) {
            val state = list.value
            ConversationRow(chat, state.conversationModelEdits[threadId], state.isUnread(threadId))
        }
    }
}

internal data class ConversationReplyBadge(
    val hasSeenLatest: Boolean = false,
    val newReply: Boolean = false,
) {
    fun updated(atReadingEdge: Boolean, receivedReply: Boolean): ConversationReplyBadge =
        when {
            atReadingEdge -> if (hasSeenLatest && !newReply) this else ConversationReplyBadge(true)
            receivedReply && !newReply -> copy(newReply = true)
            else -> this
        }
}

internal class ConversationBookkeeping(var timeline: List<ConversationTimelineRow>) {
    private var lastReply: String? = null
    private var committedBadge = ConversationReplyBadge()

    fun replyBadge(atReadingEdge: Boolean, trackIncoming: Boolean, newestReply: String?) =
        committedBadge.updated(
            atReadingEdge,
            trackIncoming && newestReply != null && newestReply != lastReply,
        )

    fun commitReply(newestReply: String?, badge: ConversationReplyBadge) {
        lastReply = newestReply
        committedBadge = badge
    }
}

private fun LazyListState.shows(key: Any): Boolean =
    layoutInfo.visibleItemsInfo.any { it.key == key && it.index >= firstVisibleItemIndex }

/** The newest message at the reading edge. Those after it may still pass behind the composer. */
private fun LazyListState.firstVisibleMessage(): LazyListItemInfo? =
    layoutInfo.visibleItemsInfo.firstOrNull {
        it.index >= firstVisibleItemIndex && it.key !in TimelineFixedKeys
    }

/** How much of the transcript lies below the reading edge, as far as its first row tells. */
private fun LazyListState.scrolledFromEnd(): Int =
    if (firstVisibleItemIndex > 0) Int.MAX_VALUE else firstVisibleItemScrollOffset

private fun LazyListState.firstVisibleRowIsStatus(): Boolean {
    val index = firstVisibleItemIndex
    return layoutInfo.visibleItemsInfo.any { it.index == index && it.key in TimelineFixedKeys }
}

private fun List<ConversationTimelineRow>.finishChangedFor(
    message: LazyListItemInfo,
    completionAnchor: String?,
): Boolean {
    // Convert the lazy index past the end spacer and inspect the next row toward the end.
    val previousFinish = getOrNull(message.index - 2) as? ConversationCompletion
    return (previousFinish?.anchorKey == message.key) != (completionAnchor == message.key)
}

private fun LazyListState.keepMessageWhenStatusMoves(
    previousTimeline: List<ConversationTimelineRow>,
    timeline: List<ConversationTimelineRow>,
    completionAnchor: String?,
) {
    if (isScrollInProgress) return
    val statusAtAnchor = firstVisibleRowIsStatus()
    if (!statusAtAnchor && previousTimeline === timeline) return
    val message = firstVisibleMessage() ?: return
    val finishChanged = previousTimeline.finishChangedFor(message, completionAnchor)
    if (!statusAtAnchor && !finishChanged) return
    val newIndex = timeline.indexOfFirst { it.key == message.key } + 1
    if (newIndex == 0) return
    if (finishChanged) {
        // A finish can add or remove space below a trailing frame. Keep the reply's top fixed.
        requestScrollToItem(newIndex + 1, -(message.offset + message.size))
    } else if (newIndex != message.index) {
        requestScrollToItem(newIndex, -message.offset)
    }
}

private fun LazyListState.pastEnd(
    threshold: Int,
    newestKeys: List<String>,
    measured: Map<String, Int>,
): Boolean {
    val first = firstVisibleItemIndex
    if (first >= newestKeys.size) return true
    var distance = firstVisibleItemScrollOffset
    for (index in 0 until first) {
        distance += measured[newestKeys[index]] ?: return true
    }
    return distance > threshold
}

@Composable
internal fun rememberConversationReadVisit(
    model: ConversationHistoryModel,
    threadId: String,
    generation: Long,
    visible: Boolean,
): State<ConversationReadSession?> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state =
        remember(model, threadId, generation) { mutableStateOf<ConversationReadSession?>(null) }
    var visit by state
    DisposableEffect(model, threadId, generation, lifecycle, visible) {
        fun update() {
            if (visible && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                if (visit == null) visit = model.beginVisit(threadId, generation)
            } else {
                visit?.let(model::endVisit)
                visit = null
            }
        }
        val observer = LifecycleEventObserver { _, _ -> update() }
        lifecycle.addObserver(observer)
        update()
        onDispose {
            lifecycle.removeObserver(observer)
            visit?.let(model::endVisit)
            visit = null
        }
    }
    return state
}

/** iOS `scroll-to-bottom`: the header's round control, 8dp over the composer. */
@Composable
private fun ConversationJumpOverlay(
    @StringRes labelId: Int?,
    animate: Boolean,
    onClick: (Int) -> Unit,
) {
    val present = labelId != null
    val layer: Modifier
    val displayed: Int?
    if (animate) {
        val shown = remember { Animatable(if (present) 1f else 0f) }
        val visible by remember { derivedStateOf { shown.value > 0f } }
        var lastLabel by remember { mutableStateOf(labelId) }
        SideEffect { if (labelId != null) lastLabel = labelId }
        LaunchedEffect(present) {
            val target = if (present) 1f else 0f
            if (shown.value != target) shown.animateTo(target, OkouMotion.press())
        }
        layer = Modifier.graphicsLayer {
            alpha = shown.value
            scaleX = lerp(JumpHiddenScale, 1f, shown.value)
            scaleY = scaleX
        }
        displayed = labelId ?: lastLabel.takeIf { visible }
    } else {
        layer = Modifier
        displayed = labelId
    }
    if (displayed == null) return
    OkouFloatingIconButton(
        UiR.drawable.okou_ic_arrow_downward,
        stringResource(displayed),
        onClick = { onClick(displayed) },
        enabled = present,
        modifier =
            Modifier.padding(bottom = OkouSpace.sm)
                .then(layer)
                .then(
                    if (present)
                        Modifier.semantics {
                                if (displayed == R.string.conversation_new_reply)
                                    liveRegion = LiveRegionMode.Polite
                            }
                            .testTag("conversation_jump")
                    else Modifier.clearAndSetSemantics { hideFromAccessibility() },
                ),
    )
}

private const val JumpHiddenScale = 0.8f

@Composable
private fun ConversationLoadFailure(retry: () -> Unit, modifier: Modifier) {
    OkouEmptyState(
        stringResource(R.string.conversation_load_failed),
        UiR.drawable.okou_ic_message_circle_warning,
        modifier,
        description = stringResource(R.string.conversation_load_failed_detail),
        announce = true,
    ) {
        OkouActionButton(
            label = stringResource(UiR.string.okou_retry),
            onClick = retry,
            treatment = OkouActionTreatment.Outline,
            isCapsule = false,
        )
    }
}
