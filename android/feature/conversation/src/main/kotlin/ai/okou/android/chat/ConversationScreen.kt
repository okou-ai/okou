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
import ai.okou.android.ScopedEntryLifecycleOwner
import ai.okou.android.ScrollUnderBar
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingIconButton
import ai.okou.android.designsystem.components.statusandfeedback.OkouChatSkeleton
import ai.okou.android.designsystem.components.statusandfeedback.OkouEmptyState
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.conversation.R
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.rememberReducedMotion
import ai.okou.android.restoreFocusIfKeyboard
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.nestedscroll.nestedScroll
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

val ConversationContentMaxWidth = 760.dp
private const val TimelineEnd = "conversation_end"
private const val TimelineStart = "conversation_start"
private const val TimelineInitial = "conversation_initial"
private const val TimelineActivity = "conversation_activity"
private val DefaultTimelineEndClearance = 16.dp
/** iOS `messageHorizontalInset`, the page's one side margin: the header's controls keep it too. */
val ConversationPageInset = OkouSpace.xl
private val TurnGap = OkouSpace.xxl
private val ContinuedRowGap = OkouSpace.sm
private val ReadingEdgeFadeHeight = 24.dp
internal val LocalConversationOverlayEpoch = compositionLocalOf { 0 }
internal val LocalShowReplyAvatars = compositionLocalOf { true }

/** Conversation panels cover the transcript and the input together, even before the next frame. */
class ConversationInteraction(
    val threadId: String?,
    private val feedback: ResponseFeedbackModel?,
    private val builtInCards: ConversationBuiltInCards?,
    private val isCurrentDestination: () -> Boolean,
) {
    var usageRunId by mutableStateOf<String?>(null)

    fun canAct(): Boolean {
        if (
            !isCurrentDestination() ||
                usageRunId != null ||
                builtInCards?.overlays?.hasOpenPanel == true
        )
            return false
        val rating = feedback?.state?.value
        return rating?.threadId != threadId || rating?.draft == null
    }
}

@Composable
fun rememberConversationInteraction(
    threadId: String?,
    overlayDismissEpoch: Int,
    feedback: ResponseFeedbackModel?,
    isCurrentDestination: () -> Boolean = { true },
): ConversationInteraction {
    val builtInCards = LocalConversationBuiltInCards.current
    return key(threadId, overlayDismissEpoch, feedback, builtInCards) {
        val current by rememberUpdatedState(isCurrentDestination)
        remember { ConversationInteraction(threadId, feedback, builtInCards) { current() } }
    }
}

data class ConversationActivityRow(
    @StringRes val label: Int,
    val showHeader: Boolean,
    val runId: String?,
) : ConversationTimelineRow {
    override val key = TimelineActivity
    override val turnActions: ConversationTurnActions? =
        runId?.takeIf { showHeader && it.isNotBlank() }?.let { ConversationTurnActions(runId = it) }
}

@Composable
fun ConversationRoute(
    model: ConversationHistoryModel,
    threadId: String,
    threadState: ConversationThreadState,
    modifier: Modifier = Modifier,
    visible: Boolean = true,
    localMessages: List<ConversationLocalMessage> = emptyList(),
    onRetryRejectedSend: ((String) -> Unit)? = null,
    historyAvailable: Boolean = true,
    controls: ConversationRunControls? = null,
    runControlHost: ConversationRunControlHost? = null,
    workflowOpen: Boolean = false,
    feedback: SnackbarHostState? = null,
    feedbackInOverlay: Boolean = false,
    feedbackBottomPadding: Dp = 8.dp,
    restorePaneFocus: (() -> Unit)? = null,
    queueOpen: Boolean = false,
    onEmptyQueueFocusRestored: (() -> Unit)? = null,
    queuePosition: LazyListState? = null,
    dismissQueue: () -> Unit = {},
    codeReading: ConversationCodeReading? = null,
    readVisit: State<ConversationReadSession?>? = null,
    artifacts: ConversationArtifactPresentation? = null,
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
    modelLabels: Map<String, String> = emptyMap(),
    actionOrgId: String? = null,
    actionUserId: String? = null,
    shareVisit: ConversationShareVisit? = null,
    onShareReply: ((String) -> Boolean)? = null,
    onForkReply: ((HistoryMessage, ConversationSelectionQuote?) -> Boolean)? = null,
    onQuoteSelection: ((ConversationSelectionQuote) -> Boolean)? = null,
    forkReplyId: String? = null,
    shareReplyId: String? = null,
    remoteAccessVerified: Boolean = true,
    onRetryLoad: () -> Unit = model::retry,
    debugRunLinksEnabled: Boolean = false,
    chatFormsEnabled: Boolean = false,
    showReplyAvatars: Boolean = true,
    overlayDismissEpoch: Int = 0,
    /** The height of the title in the floating bar over the transcript, and a composer below it. */
    titleHeight: Dp? = null,
    underComposer: Boolean = false,
    interaction: ConversationInteraction =
        rememberConversationInteraction(threadId, overlayDismissEpoch, model.responseFeedback),
    externalActions: ConversationExternalActions? = null,
    externalLinks: ConversationExternalLinkHost? = null,
    formatUsageRows: ConversationUsageRowsFormatter = ::defaultConversationUsageRows,
    recovery: @Composable (HistoryMessage) -> Unit = { ConversationFailureCard(it) },
) {
    // Deferred work must acknowledge this composition's confirmation, never a newer State.value.
    val interactive = visible && LocalDestinationInteractive.current
    val latestInteractive by rememberUpdatedState(interactive)
    val latestOnFollowup by rememberUpdatedState(onFollowup)
    val latestOnPickAttachment by rememberUpdatedState(onPickAttachment)
    val latestOnRetryRejectedSend by rememberUpdatedState(onRetryRejectedSend)
    val canInvokeReplyAction = { latestInteractive && interaction.canAct() }
    val hasFollowup = onFollowup != null && shareVisit == null
    val hasPickAttachment = onPickAttachment != null && shareVisit == null
    val guardedFollowup =
        remember(hasFollowup, interaction) {
            if (hasFollowup) {
                { prompt: String ->
                    if (latestInteractive && interaction.canAct()) {
                        latestOnFollowup?.invoke(prompt)
                    }
                }
            } else null
        }
    val guardedPickAttachment =
        remember(hasPickAttachment, interaction) {
            if (hasPickAttachment) {
                {
                    if (latestInteractive && interaction.canAct()) {
                        latestOnPickAttachment?.invoke()
                    }
                }
            } else null
        }
    val hasRetryRejectedSend = onRetryRejectedSend != null
    val guardedRetryRejectedSend =
        remember(hasRetryRejectedSend, interaction) {
            if (hasRetryRejectedSend) {
                { eventId: String ->
                    if (latestInteractive && interaction.canAct()) {
                        latestOnRetryRejectedSend?.invoke(eventId)
                    }
                }
            } else null
        }
    ScopedEntryLifecycleOwner(
        if (interactive) Lifecycle.State.RESUMED else Lifecycle.State.STARTED,
    ) {
        CompositionLocalProvider(
            LocalDestinationInteractive provides interactive,
            LocalConversationFollowup provides guardedFollowup,
            LocalConversationAttachmentPicker provides guardedPickAttachment,
        ) {
            // Activity and rows must advance together when history claims a waiting input.
            val state =
                controls?.history
                    ?: key(model, threadId) {
                        remember { model.observe(threadId) }.collectAsStateWithLifecycle().value
                    }
            val builtInCards = LocalConversationBuiltInCards.current
            var handledDismissEpoch by
                remember(builtInCards) { mutableIntStateOf(overlayDismissEpoch) }
            if (overlayDismissEpoch != handledDismissEpoch) {
                LaunchedEffect(builtInCards, overlayDismissEpoch) {
                    handledDismissEpoch = overlayDismissEpoch
                    builtInCards?.overlays?.dismissOverlays()
                    model.responseFeedback?.dismiss()
                }
            }
            val sharing = shareVisit?.state?.collectAsStateWithLifecycle()?.value
            val shareOptionsText =
                remember(shareVisit, builtInCards, chatFormsEnabled) {
                    shareVisit?.let {
                        builtInCards?.optionsActions.textFor(it.threadId, chatFormsEnabled)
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
            val structuralContent = content.structuralMessages()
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
                remember(structuralContent, activeRun, execution) {
                    if (execution == null) null
                    else
                        structuralContent.lastOrNull {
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
            val rowActionContext =
                remember(threadId, chatFormsEnabled) {
                    ConversationActionContext(threadId, chatFormsEnabled = chatFormsEnabled)
                }
            val completion = presentation?.completion?.takeIf { activity == null }
            val candidate = completion?.takeIf {
                it.followupKey != null && onFollowup != null && shareVisit == null
            }
            val interactiveLinks = onLink != null || externalLinks?.hasNativeLinks == true
            val artifactCards = artifacts != null
            val inlineImages = artifacts?.hasInlineImages == true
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
                    artifacts?.parser,
                    externalActions,
                ) {
                    candidate?.replies?.any {
                        it.hasOptionsCard(
                            rowActionContext,
                            interactiveLinks = interactiveLinks,
                            artifactCards = artifactCards,
                            inlineImages = inlineImages,
                            timeFormat = markdownTimeFormat,
                            artifactParser = artifacts?.parser,
                            externalActions = externalActions,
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
            if (runControlHost != null) {
                val suggested = followupResult?.followup?.prompt
                // Output can still list a run the transcript has finished; only a run shown as
                // working takes the Send slot.
                val stoppable = controls.takeIf { execution == HistoryExecution.Running }
                SideEffect { runControlHost.publish(stoppable, suggested) }
                DisposableEffect(runControlHost) {
                    onDispose { runControlHost.publish(null, null) }
                }
            }
            val saved = transcript?.savedConversation?.takeIf { it.content === presentation }
            val incomingTimeline =
                saved?.timeline
                    ?: rememberConversationTimeline(
                        content = content,
                        activity = activity,
                        activeMessage = activeMessage,
                        replying = replying,
                        completion = completion,
                        summarizeRun = summarizeRun,
                    )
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
                        stringResource(UiR.string.chat_sync_failed),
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
                remember(readingTarget, structuralContent) {
                    when {
                        readingTarget == null -> null
                        !readingTarget.isRun -> readingTarget.id
                        else ->
                            structuralContent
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
                if (onEmptyQueueFocusRestored != null) {
                    LaunchedWhenInteractive(timelineFocus) {
                        onEmptyQueueFocusRestored()
                        timelineFocus.restoreFocusIfKeyboard(inputMode)
                    }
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
                    remember(linkPosition, returningCode) {
                        val source = linkPosition?.source
                        mutableStateOf(
                            when {
                                returningCode != null -> ReadingPosition(returningCode.anchor)
                                source != null -> ReadingPosition(source.anchor)
                                else ->
                                    if (entryDisplayVariant == 0) null
                                    else model.cachedReadingPosition(threadId)
                            },
                        )
                    }
                if (initialReadingPosition == null) {
                    LaunchedEffect(model, threadId, linkPosition, returningCode) {
                        initialReadingPosition =
                            ReadingPosition(model.restoreReadingAnchor(threadId))
                    }
                }
                var positioned by remember(linkPosition, searchTarget) { mutableStateOf(false) }
                var transcriptShown by remember { mutableStateOf(false) }
                var findViewport by remember { mutableStateOf<LayoutCoordinates?>(null) }
                val previewId = content.lastOrNull()?.preview?.eventId
                var lastPreviewId by remember { mutableStateOf(previewId) }
                val newestReply =
                    remember(structuralContent) {
                        structuralContent
                            .lastOrNull {
                                it.message.role == HistoryRole.Assistant &&
                                    it.message.blocks.isNotEmpty()
                            }
                            ?.message
                            ?.id
                    }
                val atEndState =
                    remember(position, sendMotion) {
                        derivedStateOf {
                            position.layoutInfo.totalItemsCount > 0 &&
                                (!position.canScrollBackward || sendMotion?.movesList == true)
                        }
                    }
                val atEnd by atEndState
                val density = LocalDensity.current
                val showQueue = queueOpen && !missing
                // Keep the sync failure and its dismissal mounted when a modal hosts the Snackbar.
                val paneFeedback = feedback.takeUnless { feedbackInOverlay }
                val jumpDistance = with(density) { 80.dp.roundToPx() }
                val structuralTimeline = timeline.structuralTimeline()
                // Measure the tail and the nearest four rows, including their message spacing.
                val recentKeys =
                    remember(structuralTimeline) {
                        listOf(TimelineEnd) + structuralTimeline.take(4).map { it.key }
                    }
                val recentSizes = remember(position) { mutableStateMapOf<String, Int>() }
                val pastJumpThresholdState =
                    remember(position, jumpDistance, recentKeys) {
                        derivedStateOf { position.pastEnd(jumpDistance, recentKeys, recentSizes) }
                    }
                SideEffect { recentSizes.keys.retainAll(recentKeys.toSet()) }
                val foundIndex =
                    remember(targetMessageId, structuralTimeline) {
                        if (targetMessageId == null) -1
                        else
                            structuralTimeline.indexOfFirst {
                                it is ConversationMessage && it.includes(targetMessageId)
                            }
                    }
                val pendingFind = readingTarget?.takeUnless { it.positioned }
                // Trial 2 moves ready rows to the next callback during the offscreen slide setup.
                var staging by remember { mutableStateOf(entryDisplayVariant == 2) }
                if (staging) SideEffect { staging = false }
                val restored = initialReadingPosition.takeUnless { staging }
                val restoredAnchor = restored?.anchor.takeUnless { positioned }
                val restoredIndex =
                    remember(restoredAnchor, structuralTimeline) {
                        restoredAnchor?.let { anchor ->
                            structuralTimeline.indexOfFirst {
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
                val showTimeline =
                    !hasContent ||
                        missing ||
                        pendingFind != null ||
                        transcriptShown ||
                        positioned ||
                        restored != null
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
                val shareSelectionActive = shareVisit != null
                val usageStore = model.runUsage
                val terminatedRuns =
                    transcript
                        ?.terminatedRunIds
                        ?.takeIf { usageStore != null && remoteAccessVerified && !missing }
                        .orEmpty()
                val usageAnchors =
                    rememberRunUsageAnchors(
                        visibleTimeline = visibleTimeline,
                        terminatedRuns = terminatedRuns,
                        shareSelectionActive = shareSelectionActive,
                        saved = saved,
                    )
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
                val usageState = usageStore?.state?.collectAsStateWithLifecycle()
                val onTranscriptQuoteSelection: ((ConversationSelectionQuote) -> Boolean)? =
                    if (onQuoteSelection != null && shareVisit == null) {
                        { selection -> canInvokeReplyAction() && onQuoteSelection(selection) }
                    } else null
                val onForkSelection: ((HistoryMessage, ConversationSelectionQuote) -> Boolean)? =
                    if (onForkReply != null && shareVisit == null && shareReplyId == null) {
                        { message, selection ->
                            canInvokeReplyAction() && onForkReply(message, selection)
                        }
                    } else null
                val canShareReply = onShareReply != null
                val canForkReply = onForkReply != null
                val baseTurnActionsFor: (ConversationTimelineRow) -> ResolvedTurnActions? =
                    remember(
                        transcript,
                        usageAnchors,
                        debugRunLinksEnabled,
                        shareSelectionActive,
                        canShareReply,
                        canForkReply,
                        ratingModel,
                        ratings,
                    ) {
                        { row ->
                            resolveTurnActions(
                                row = row,
                                transcript = transcript,
                                usageAnchors = usageAnchors,
                                debugRunLinksEnabled = debugRunLinksEnabled,
                                shareSelectionActive = shareSelectionActive,
                                canShareReply = canShareReply,
                                canForkReply = canForkReply,
                                ratingModel = ratingModel,
                                ratings = ratings,
                            )
                        }
                    }
                val tail = timeline.firstOrNull()
                val tailBaseActions =
                    remember(tail, baseTurnActionsFor) { tail?.let(baseTurnActionsFor) }
                val tailHasTurnActions by
                    remember(tailBaseActions, usageState, threadId, remoteAccessVerified, missing) {
                        derivedStateOf {
                            tailBaseActions != null &&
                                tailBaseActions.isVisibleFor(
                                    usageState,
                                    threadId,
                                    remoteAccessVerified,
                                    missing,
                                )
                        }
                    }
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
                val waitingForTimeline = waitingForHistory || (historyAvailable && !showTimeline)
                val showSkeleton =
                    entryDisplayVariant == 0 &&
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
                if (showTimeline && hasContent && !missing && !transcriptShown) {
                    SideEffect { transcriptShown = true }
                }
                if (canPosition) {
                    if (jumpIndex >= 0) {
                        LaunchedEffect(linkPosition, searchTarget, pendingFind, jumpIndex) {
                            // A gesture can cancel the scroll without cancelling this entry.
                            coroutineScope {
                                launch { position.scrollToItem(jumpIndex + 1) }.join()
                            }
                            positioned = true
                        }
                    } else {
                        val offset =
                            if (restoredIndex >= 0 && restoredAnchor != null)
                                with(density) {
                                    restoredAnchor.offsetDp.dp.roundToPx() -
                                        DefaultTimelineEndClearance.roundToPx()
                                }
                            else 0
                        SideEffect {
                            // A cached row can already be visible. Let it measure for the saved
                            // offset before the list scrolls past its partially measured height.
                            position.requestScrollToItem(restoredIndex + 1, offset)
                            positioned = true
                        }
                    }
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
                    remember(transcript, structuralContent) {
                        val id =
                            transcript
                                ?.messages
                                ?.lastOrNull {
                                    it.visibleInConversation() &&
                                        it.id !in transcript.pendingInputIds
                                }
                                ?.id
                        structuralContent.lastOrNull { it.includes(id) }?.key
                    }
                val completingReply = latestConfirmed?.takeIf { it == completionAnchor }
                val latestAtReadingEdgeState =
                    remember(position, latestConfirmed, completionAnchor, atEndState) {
                        derivedStateOf {
                            val laidOut = position.layoutInfo.visibleItemsInfo
                            val latest = laidOut.firstOrNull { it.key == latestConfirmed }
                            when {
                                latest == null && latestConfirmed != null -> false
                                atEndState.value ->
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
                val latestAtReadingEdge by latestAtReadingEdgeState
                val destinationResumed = rememberDestinationResumed()
                val displayedConfirmation =
                    when {
                        !destinationResumed || shareVisit != null -> null
                        !readingReady || latestConfirmed == null || !latestAtReadingEdge -> null
                        state.confirmation != null -> state.confirmation
                        else ->
                            state.cachedConfirmation?.let { cached ->
                                val canConfirm by
                                    remember(threadState, cached.readBoundary) {
                                        derivedStateOf(structuralEqualityPolicy()) {
                                            threadState.canConfirmCachedRead(cached.readBoundary)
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
                val newReplyUnseen =
                    replyBadge.newReply || (!replyBadge.hasSeenLatest && threadState.unread)
                val jumpState =
                    remember(
                        position,
                        sendMotion,
                        workflowOpen,
                        shareSelectionActive,
                        missing,
                        readingReady,
                        newReplyUnseen,
                        completingReply,
                        activity,
                        atEndState,
                        latestAtReadingEdgeState,
                        pastJumpThresholdState,
                    ) {
                        derivedStateOf {
                            val atEndNow = atEndState.value
                            val revealHiddenReply =
                                atEndNow &&
                                    completingReply != null &&
                                    !latestAtReadingEdgeState.value
                            val canScrollBackward = position.canScrollBackward
                            when {
                                workflowOpen || sendMotion?.movesList == true -> null
                                shareSelectionActive -> null
                                missing || !readingReady -> null
                                newReplyUnseen && (canScrollBackward || revealHiddenReply) ->
                                    R.string.conversation_new_reply
                                atEndNow || !canScrollBackward -> null
                                !pastJumpThresholdState.value -> null
                                activity != null -> R.string.conversation_view_progress
                                else -> R.string.conversation_jump_latest
                            }
                        }
                    }
                val restoringLink = externalLinks?.restoreKey ?: linkFocusKey
                val linkRestored = {
                    if (externalLinks?.restoreKey != null) externalLinks.restored()
                    else onLinkFocusRestored()
                }
                val readingAnchor: () -> ConversationAnchor? = {
                    position
                        .firstVisibleMessage()
                        ?.takeIf { position.canScrollBackward }
                        ?.readingAnchor(density)
                }
                val activeLinkRestoreKey = restoringLink.takeIf {
                    destinationResumed && readingReady
                }
                val links =
                    if (interactiveLinks) {
                        if (externalLinks != null) {
                            externalLinks.rememberActions(
                                onLink = onLink,
                                readingAnchor = readingAnchor,
                                restoreKey = activeLinkRestoreKey,
                                restored = linkRestored,
                                canOpenTrigger = canOpenTriggerLink,
                            )
                        } else {
                            val currentOnLink by rememberUpdatedState(onLink)
                            val currentReadingAnchor by rememberUpdatedState(readingAnchor)
                            val currentRestored by rememberUpdatedState(linkRestored)
                            val currentCanOpenTrigger by rememberUpdatedState(canOpenTriggerLink)
                            val canOpenNonMail = onLink != null
                            remember(activeLinkRestoreKey, canOpenNonMail) {
                                ConversationLinkActions(
                                    open = { link, key ->
                                        currentOnLink?.invoke(
                                            link,
                                            ConversationLinkSource(key, currentReadingAnchor()),
                                        )
                                    },
                                    restoreKey = activeLinkRestoreKey,
                                    restored = { currentRestored() },
                                    canOpenTrigger = { currentCanOpenTrigger(it) },
                                    canOpenNonMail = canOpenNonMail,
                                )
                            }
                        }
                    } else null
                val browserUnavailable =
                    remember(onBrowserUnavailable, threadId) {
                        onBrowserUnavailable?.let { report -> { report(threadId) } }
                    }
                val sourceFocus = artifacts?.restoreKey ?: restoringLink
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
                            if (artifacts?.restoreKey != null) artifacts.restored()
                            else linkRestored()
                        } else if (index >= 0 && !position.shows(visibleTimeline[index].key)) {
                            position.scrollToItem(index + 1)
                        }
                    }
                }
                val visibleArtifacts =
                    if (!destinationResumed || (returnMessage != null && !readingReady)) {
                        artifacts?.withoutRestoreKey()
                    } else artifacts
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
                        val currentCanInvoke by rememberUpdatedState(canInvokeReplyAction)
                        val currentCanOpenReference by rememberUpdatedState(canOpenUserReference)
                        remember(rowActionContext, links, visibleArtifacts, externalActions) {
                            UserMessageActions(
                                rowActionContext,
                                links,
                                visibleArtifacts,
                                externalActions = externalActions,
                                canInvoke = { currentCanInvoke() },
                                canOpenReference = { currentCanOpenReference(it) },
                            )
                        }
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
                val currentShareReply by rememberUpdatedState(onShareReply)
                val currentForkReply by rememberUpdatedState(onForkReply)
                val currentBuiltInCards by rememberUpdatedState(builtInCards)
                val currentCanInvoke by rememberUpdatedState(canInvokeReplyAction)
                val replyActionBar =
                    remember(
                        threadId,
                        chatFormsEnabled,
                        visibleArtifacts,
                        copyActions,
                        shareReplyId,
                        forkReplyId,
                        interaction,
                        interactive,
                    ) {
                        ReplyActionBarHost(
                            optionsText = {
                                currentBuiltInCards
                                    ?.optionsActions
                                    .textFor(
                                        threadId,
                                        chatFormsEnabled,
                                    )
                            },
                            artifacts = visibleArtifacts,
                            onCopyFeedback = copyActions.feedback,
                            canInvoke = { currentCanInvoke() },
                            onShare = { id -> currentShareReply?.invoke(id) == true },
                            shareReplyId = shareReplyId,
                            onFork = { output -> currentForkReply?.invoke(output, null) == true },
                            forkReplyId = forkReplyId,
                            onUsage = { interaction.usageRunId = it },
                            active = interactive,
                        )
                    }
                val activeCodeReturn = returningCode.takeIf { destinationResumed && readingReady }
                val code = codeReading?.let { reading ->
                    val currentCodeFocus by rememberUpdatedState(codeFocus)
                    val currentCodeKeyboard by rememberUpdatedState(codeKeyboard)
                    val currentDensity by rememberUpdatedState(density)
                    remember(reading, threadId, position, copyActions, activeCodeReturn) {
                        ConversationCodeActions(
                            open = { target, previewOffsetPx ->
                                val anchor =
                                    position.firstVisibleMessage()?.readingAnchor(currentDensity)
                                currentCodeFocus.clearFocus()
                                currentCodeKeyboard?.hide()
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
                val following by
                    remember(position, reducedMotion, atEndState) {
                        derivedStateOf {
                            !reducedMotion && atEndState.value && !position.isScrollInProgress
                        }
                    }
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
                                following = following,
                                send = sendMotion,
                            )
                        }
                    } else rememberIdleConversationMotion(sendMotion)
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
                // Playback pauses when the page loses input. Keep the same avatar through Back.
                val liveAvatarRow by
                    remember(
                        timeline,
                        showReplyAvatars,
                        shareSelectionActive,
                        baseTurnActionsFor,
                        usageState,
                        threadId,
                        remoteAccessVerified,
                        missing,
                    ) {
                        derivedStateOf {
                            timeline
                                .takeIf { showReplyAvatars && !shareSelectionActive }
                                ?.liveAvatarRow { row ->
                                    baseTurnActionsFor(row)
                                        ?.isVisibleFor(
                                            usageState,
                                            threadId,
                                            remoteAccessVerified,
                                            missing,
                                        ) == true
                                }
                        }
                    }
                val avatarPlayback =
                    if (liveAvatarRow != null && !reducedMotion)
                        rememberReplyAvatarPlayback(position)
                    else null
                val context = LocalContext.current
                val htmlViewport =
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
                val tableWidthCache = remember(model, threadId) { MarkdownTableWidthCache() }
                DisposableEffect(tableWidthCache) { onDispose { tableWidthCache.clear() } }
                val tableTextMeasurer = rememberTextMeasurer()
                Column(modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    BoxWithConstraints(
                        Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        val viewportHeight = constraints.maxHeight
                        val scrollAhead =
                            remember(viewportHeight) { MarkdownScrollAhead(viewportHeight) }
                        val emptyViewport =
                            (maxHeight - ConversationPageInset - DefaultTimelineEndClearance)
                                .coerceAtLeast(0.dp)
                        CompositionLocalProvider(
                            LocalConversationBrowserUnavailable provides browserUnavailable,
                            LocalConversationOverlayEpoch provides overlayDismissEpoch,
                            LocalShowReplyAvatars provides showReplyAvatars,
                            LocalHtmlViewport provides htmlViewport,
                            LocalMarkdownScrollAhead provides scrollAhead,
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
                                    .drawWithContent {
                                        val phase =
                                            if (visibleTimeline.isNotEmpty()) {
                                                "draw:${position.firstVisibleItemIndex}:${position.firstVisibleItemScrollOffset}"
                                            } else if (
                                                waitingForTimeline &&
                                                    (entryDisplayVariant != 0 || showSkeleton)
                                            )
                                                "skeleton"
                                            else "blank"
                                        android.os.Trace.beginSection("entry:$phase")
                                        drawContent()
                                        android.os.Trace.endSection()
                                        android.os.Trace.beginSection(
                                            "entry:cpu-out:${android.os.Debug.threadCpuTimeNanos()}",
                                        )
                                        android.os.Trace.endSection()
                                    }
                                    .nestedScroll(scrollAhead)
                                    .focusRequester(timelineFocus)
                                    .focusProperties { canFocus = !showQueue }
                                    .focusable()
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
                                    .layoutBounds(htmlViewport.bounds),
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
                                    val baseActions =
                                        remember(baseTurnActionsFor, entry) {
                                            baseTurnActionsFor(entry)
                                        }
                                    when (entry) {
                                        is ConversationCompletion -> {
                                            if (baseActions != null) {
                                                ConversationCompletionWithActions(
                                                    entry = entry,
                                                    baseActions = baseActions,
                                                    usageState = usageState,
                                                    interaction = interaction,
                                                    threadId = threadId,
                                                    remoteAccessVerified = remoteAccessVerified,
                                                    missing = missing,
                                                    hasPreviousRow = index < timeline.lastIndex,
                                                    avatarPlayback =
                                                        avatarPlayback.takeIf {
                                                            entry.key == liveAvatarRow
                                                        },
                                                    entrance = entrance,
                                                    modifier = trackSize.fillMaxWidth(),
                                                    replyActionBar = replyActionBar,
                                                )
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
                                            val showAvatar = showReplyAvatars && entry.showHeader
                                            Column(
                                                trackSize
                                                    .fillMaxWidth()
                                                    .padding(
                                                        top =
                                                            when {
                                                                index == timeline.lastIndex -> 0.dp
                                                                showAvatar -> TurnGap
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
                                                    showAvatar && baseActions?.isVisible != true
                                                if (showAvatar && !inlineHeader) {
                                                    ConversationReplyHeader(
                                                        avatarPlayback = headerPlayback,
                                                    )
                                                }
                                                if (baseActions != null) {
                                                    replyActionBar.Content(baseActions, false, 0.dp)
                                                    if (baseActions.isVisible)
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
                                            val beforeEarlierRepliesResize =
                                                remember(position, entryKey) {
                                                    {
                                                        if (
                                                            !awaitingFind &&
                                                                !position.isScrollInProgress
                                                        ) {
                                                            position.keepReplyTop(entryKey)
                                                        }
                                                    }
                                                }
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
                                                            artifacts = visibleArtifacts,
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
                                                val aboveRow =
                                                    timeline.getOrNull(index + 1)
                                                        as? ConversationMessage
                                                val aboveUsageRunId =
                                                    if (
                                                        dayLabel == null &&
                                                            aboveRow != null &&
                                                            entry.continues(aboveRow)
                                                    ) {
                                                        baseTurnActionsFor(aboveRow)
                                                            ?.takeUnless { it.hasNonUsageActions }
                                                            ?.usageRunId
                                                    } else null
                                                if (aboveUsageRunId != null) {
                                                    MessageTopSpacer(
                                                        usageRunId = aboveUsageRunId,
                                                        usageState = usageState,
                                                        threadId = threadId,
                                                        remoteAccessVerified = remoteAccessVerified,
                                                        missing = missing,
                                                    )
                                                } else {
                                                    Spacer(
                                                        Modifier.height(
                                                            messageTop(
                                                                timeline,
                                                                index,
                                                                dayLabel != null,
                                                            ) {
                                                                baseTurnActionsFor(it)
                                                                    ?.hasNonUsageActions == true
                                                            },
                                                        ),
                                                    )
                                                }
                                                entry.message.modelChange?.let {
                                                    ConversationModelNotice(
                                                        conversationModelNoticeLabel(
                                                            it,
                                                            modelLabels,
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
                                                    val staticSpaceFinalFrame =
                                                        baseActions?.hasNonUsageActions == true ||
                                                            followedByFinish ||
                                                            (index == 0 &&
                                                                !entry.message.isTurnFeedback())
                                                    val dynamicSpaceUsageRunId =
                                                        if (!staticSpaceFinalFrame)
                                                            baseActions?.usageRunId
                                                        else null
                                                    val spaceFinalFrame =
                                                        staticSpaceFinalFrame ||
                                                            (dynamicSpaceUsageRunId != null &&
                                                                rememberUsageVisible(
                                                                        usageState = usageState,
                                                                        threadId = threadId,
                                                                        remoteAccessVerified =
                                                                            remoteAccessVerified,
                                                                        missing = missing,
                                                                        usageRunId =
                                                                            dynamicSpaceUsageRunId,
                                                                    )
                                                                    .value)
                                                    Box(
                                                        if (spaceFinalFrame)
                                                            Modifier.spaceAfterFinalFrame()
                                                        else Modifier,
                                                    ) {
                                                        ConversationMessageRow(
                                                            entry,
                                                            measureFromEnd = {
                                                                position.replyMarkdownDemand(
                                                                    index + 1,
                                                                    entryKey,
                                                                    viewportHeight,
                                                                )
                                                            },
                                                            artifacts = visibleArtifacts,
                                                            retryRejectedSend =
                                                                if (
                                                                    entry.preview?.canRetry ==
                                                                        true &&
                                                                        guardedRetryRejectedSend !=
                                                                            null
                                                                ) {
                                                                    {
                                                                        guardedRetryRejectedSend(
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
                                                            beforeEarlierRepliesResize =
                                                                beforeEarlierRepliesResize,
                                                            beforeDiagramResize =
                                                                beforeRichContentResize,
                                                            onQuoteSelection =
                                                                onTranscriptQuoteSelection,
                                                            onForkSelection = onForkSelection,
                                                            externalActions = externalActions,
                                                            failureContent = recovery,
                                                            motion = motion.forRow(entry),
                                                        )
                                                    }
                                                    if (baseActions != null) {
                                                        ConversationMessageTurnActions(
                                                            baseActions = baseActions,
                                                            isUserTurnActions =
                                                                entry.message.role ==
                                                                    HistoryRole.User,
                                                            usageState = usageState,
                                                            interaction = interaction,
                                                            threadId = threadId,
                                                            remoteAccessVerified =
                                                                remoteAccessVerified,
                                                            missing = missing,
                                                            avatarPlayback =
                                                                avatarPlayback.takeIf {
                                                                    entry.key == liveAvatarRow
                                                                },
                                                            replyActionBar = replyActionBar,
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
                                            waitingForTimeline && entryDisplayVariant == 0 -> {
                                                if (showSkeleton)
                                                    ai.okou.android.designsystem.components
                                                        .statusandfeedback
                                                        .BeforeChatSkeleton(
                                                            showReplyAvatars = showReplyAvatars,
                                                            contentDescription =
                                                                stringResource(
                                                                    R.string.history_loading,
                                                                ),
                                                        )
                                            }
                                            waitingForTimeline ->
                                                OkouChatSkeleton(
                                                    showReplyAvatars = showReplyAvatars,
                                                    contentDescription =
                                                        stringResource(R.string.history_loading),
                                                    shimmer =
                                                        rememberContentPresentationSkeleton(
                                                            state.readRound,
                                                            preparing = true,
                                                            readScope = Unit,
                                                        ),
                                                )
                                            firstReadFailed ->
                                                ConversationLoadFailure(
                                                    onRetryLoad,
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
                        if (!underComposer && positioned) {
                            ConversationReadingEdgeFade(
                                position = position,
                                atEndState = atEndState,
                                modifier = contentWidth.align(Alignment.BottomCenter),
                            )
                        }
                        // The jump and feedback float over the transcript to preserve its reading
                        // viewport.
                        Column(
                            contentWidth.align(Alignment.BottomCenter).fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            ConversationJumpOverlay(
                                jumpState,
                                animate = animateJump && !workflowOpen,
                            ) { selected ->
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
                            if (paneFeedback != null && !showQueue) {
                                WorkspaceFeedbackHost(
                                    paneFeedback,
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
                        paneFeedback,
                        queuePosition ?: rememberLazyListState(),
                        dismissQueue,
                    )
                ConversationUsageOverlay(
                    interaction = interaction,
                    usageState = usageState,
                    threadId = threadId,
                    interactive = interactive,
                    terminatedRuns = terminatedRuns,
                    remoteAccessVerified = remoteAccessVerified,
                    missing = missing,
                    shareSelectionActive = shareSelectionActive,
                    formatUsageRows = formatUsageRows,
                )
                if (interactive && shareVisit == null && ratingModel != null && ratings != null) {
                    ResponseFeedbackSheet(ratings, ratingModel)
                }
                externalLinks?.Overlay(missing = missing, onLink = onLink)
            }
        }
    }
}

private val TimelineFixedKeys =
    setOf(TimelineEnd, TimelineStart, TimelineInitial, TimelineActivity, ConversationCompletionKey)

class ConversationTimelineLayout(
    val rows: List<ConversationTimelineRow>,
    val completionIndex: Int,
    val activityIndex: Int,
)

internal fun conversationTimelineLayout(
    content: List<ConversationMessage>,
    @StringRes activity: Int?,
    activeMessageKey: String?,
    replying: Boolean,
    completion: ConversationCompletion?,
    summarizeRun: String?,
): ConversationTimelineLayout {
    val messages = content.asReversed()
    var completionIndex = -1
    var activityIndex = -1
    val capacity =
        messages.size + (if (completion != null) 1 else 0) + (if (activity != null) 1 else 0)
    val rows =
        buildList(capacity) {
            addAll(messages)
            if (completion != null) {
                completionIndex =
                    messages.indexOfFirst { it.key == completion.anchorKey }.coerceAtLeast(0)
                add(completionIndex, completion)
            }
            if (activity != null) {
                // Reverse layout places the status below its owning message.
                val anchorIndex = indexOfFirst { row ->
                    row is ConversationMessage &&
                        (row.key == activeMessageKey ||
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
                activityIndex = anchorIndex.coerceAtLeast(0)
                add(activityIndex, activityRow)
            }
        }
    return ConversationTimelineLayout(rows, completionIndex, activityIndex)
}

fun conversationTimeline(
    content: List<ConversationMessage>,
    @StringRes activity: Int?,
    activeMessage: ConversationMessage?,
    replying: Boolean,
    completion: ConversationCompletion?,
    summarizeRun: String?,
): List<ConversationTimelineRow> =
    conversationTimelineLayout(
            content = content,
            activity = activity,
            activeMessageKey = activeMessage?.key,
            replying = replying,
            completion = completion,
            summarizeRun = summarizeRun,
        )
        .rows

/** The timeline is newest first, including any status or completion row at the end of a turn. */
fun runUsageAnchors(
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
                    row.message.hasReplyBody() || row.feedbackHeaderPhase != null -> {
                        val phase = row.feedbackHeaderPhase ?: row.summary?.phase
                        return row.key.takeUnless {
                            phase == ReplyPhase.Failed || phase == ReplyPhase.Stopped
                        }
                    }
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
    if (opensDay || above !is ConversationMessage || !row.continues(above)) return TurnGap
    return if (showsTurnActions(above)) TurnGap else ContinuedRowGap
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

/** Read at measure time so a first-frame scroll request includes the saved offset. */
internal fun LazyListState.replyMarkdownDemand(
    itemIndex: Int,
    itemKey: String,
    viewportHeight: Int,
): MarkdownDemand {
    val first = firstVisibleItemIndex
    // Only a pin above the viewport can refer to a partially measured reply.
    // A visible top needs the true beginning even if the body has been replaced.
    if (first == itemIndex + 1 && firstVisibleItemScrollOffset < 0) {
        val row = layoutInfo.visibleItemsInfo.firstOrNull { it.key == itemKey }
        if (row?.topAnchorOffset == firstVisibleItemScrollOffset && !showsTopOf(row))
            return MarkdownDemand.Pinned
    }
    // The reply can still be in the bottom padding after an older row becomes first.
    if (first > itemIndex) return MarkdownDemand.Top(viewportHeight)
    val offset = if (first == itemIndex) firstVisibleItemScrollOffset.coerceAtLeast(0) else 0
    return MarkdownDemand.Viewport(viewportHeight, offset, keepNextPage = !isScrollInProgress)
}

// The next item in reverse order starts at the reply's top edge.
private val LazyListItemInfo.topAnchorOffset: Int
    get() = -(offset + size)

private fun LazyListState.showsTopOf(row: LazyListItemInfo) =
    row.offset + row.size <= layoutInfo.viewportEndOffset

private fun LazyListState.keepReplyTop(key: String) {
    val reply = layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
    requestScrollToItem(reply.index + 1, reply.topAnchorOffset)
}

private fun LazyListItemInfo.readingAnchor(
    density: Density,
): ConversationAnchor = // The saved offset is relative to the original 16dp reference, including
    // across upgrades.
    ConversationAnchor(
        key as String,
        with(density) { (DefaultTimelineEndClearance.roundToPx() - offset).toDp().value },
    )

data class ConversationReplyBadge(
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

class ConversationBookkeeping(var timeline: List<ConversationTimelineRow>) {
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
        // A new final message can reuse the turn key but has no retained blocks.
        // Keep the reading offset when the old top was offscreen.
        val previous = previousTimeline.getOrNull(message.index - 1) as? ConversationMessage
        val current = timeline[newIndex - 1] as? ConversationMessage
        if (previous?.message?.id != current?.message?.id && !showsTopOf(message)) {
            requestScrollToItem(newIndex, -message.offset)
            return
        }
        // A finish can add or remove space below a trailing frame. Keep the reply's top fixed.
        requestScrollToItem(newIndex + 1, message.topAnchorOffset)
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
fun rememberConversationReadVisit(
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
    jump: State<Int?>,
    animate: Boolean,
    onClick: (Int) -> Unit,
) {
    val labelId = jump.value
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

private fun State<ConversationUsageSnapshot>?.usageResultFor(
    threadId: String,
    remoteAccessVerified: Boolean,
    missing: Boolean,
    usageRunId: String?,
): RunUsageResult? {
    if (this == null || usageRunId == null || !remoteAccessVerified || missing) return null
    return value.takeIf { it.threadId == threadId }?.results?.get(usageRunId)
}

private fun ResolvedTurnActions.isVisibleFor(
    usageState: State<ConversationUsageSnapshot>?,
    threadId: String,
    remoteAccessVerified: Boolean,
    missing: Boolean,
): Boolean {
    if (hasNonUsageActions) return true
    val runId = usageRunId ?: return false
    val result = usageState.usageResultFor(threadId, remoteAccessVerified, missing, runId)
    return result == null || result.usage != null
}

@Composable
private fun rememberUsageResult(
    usageState: State<ConversationUsageSnapshot>?,
    threadId: String,
    remoteAccessVerified: Boolean,
    missing: Boolean,
    usageRunId: String?,
): State<RunUsageResult?> =
    remember(usageState, threadId, remoteAccessVerified, missing, usageRunId) {
        derivedStateOf {
            usageState.usageResultFor(threadId, remoteAccessVerified, missing, usageRunId)
        }
    }

@Composable
private fun rememberUsageVisible(
    usageState: State<ConversationUsageSnapshot>?,
    threadId: String,
    remoteAccessVerified: Boolean,
    missing: Boolean,
    usageRunId: String,
): State<Boolean> =
    remember(usageState, threadId, remoteAccessVerified, missing, usageRunId) {
        derivedStateOf {
            val result =
                usageState.usageResultFor(threadId, remoteAccessVerified, missing, usageRunId)
            result == null || result.usage != null
        }
    }

@Composable
private fun rememberUsageOpened(
    interaction: ConversationInteraction,
    usageRunId: String?,
): State<Boolean> =
    remember(interaction, usageRunId) {
        derivedStateOf { usageRunId != null && usageRunId == interaction.usageRunId }
    }

@Composable
private fun MessageTopSpacer(
    usageRunId: String,
    usageState: State<ConversationUsageSnapshot>?,
    threadId: String,
    remoteAccessVerified: Boolean,
    missing: Boolean,
) {
    val showsAboveTurnActions by
        rememberUsageVisible(
            usageState = usageState,
            threadId = threadId,
            remoteAccessVerified = remoteAccessVerified,
            missing = missing,
            usageRunId = usageRunId,
        )
    Spacer(Modifier.height(if (showsAboveTurnActions) TurnGap else ContinuedRowGap))
}

private class ReplyActionBarHost(
    private val optionsText: () -> OptionsText?,
    private val artifacts: ConversationArtifactPresentation?,
    private val onCopyFeedback: (CopyFeedbackNotice) -> Unit,
    private val canInvoke: () -> Boolean,
    private val onShare: (String) -> Boolean,
    private val shareReplyId: String?,
    private val onFork: (HistoryMessage) -> Boolean,
    private val forkReplyId: String?,
    private val onUsage: (String) -> Unit,
    private val active: Boolean,
) {
    @Composable
    fun Content(actions: ResolvedTurnActions, usageOpened: Boolean, topGap: Dp) {
        ConversationReplyActions(
            actions = actions,
            optionsText = optionsText,
            artifacts = artifacts,
            onCopyFeedback = onCopyFeedback,
            canInvoke = canInvoke,
            onShare = onShare,
            shareOpened = shareReplyId != null && shareReplyId == actions.shareReplyId,
            onFork = onFork,
            forkOpened = forkReplyId != null && forkReplyId == actions.forkMessage?.id,
            onUsage = onUsage,
            usageOpened = usageOpened,
            active = active,
            topGap = topGap,
        )
    }
}

@Composable
private fun ConversationCompletionWithActions(
    entry: ConversationCompletion,
    baseActions: ResolvedTurnActions,
    usageState: State<ConversationUsageSnapshot>?,
    interaction: ConversationInteraction,
    threadId: String,
    remoteAccessVerified: Boolean,
    missing: Boolean,
    hasPreviousRow: Boolean,
    avatarPlayback: ReplyAvatarPlayback?,
    entrance: RowEntrance?,
    modifier: Modifier,
    replyActionBar: ReplyActionBarHost,
) {
    val usageResult by
        rememberUsageResult(
            usageState = usageState,
            threadId = threadId,
            remoteAccessVerified = remoteAccessVerified,
            missing = missing,
            usageRunId = baseActions.usageRunId,
        )
    val usageOpened by rememberUsageOpened(interaction, baseActions.usageRunId)
    val resolved = remember(baseActions, usageResult) { baseActions.withUsage(usageResult) }
    val hasActions = resolved.isVisible
    Column(
        modifier
            .padding(top = if (hasActions && hasPreviousRow) TurnGap else 0.dp)
            .conversationEntrance(entrance),
    ) {
        if (hasActions) {
            ConversationReplyHeader(avatarPlayback, phase = ReplyPhase.Completed)
        }
        replyActionBar.Content(resolved, usageOpened, 0.dp)
        ConversationCompletionRow(
            entry.completedAtMillis,
            entry.phraseSeed,
            Modifier.padding(top = OkouSpace.md),
        )
    }
}

@Composable
private fun ConversationMessageTurnActions(
    baseActions: ResolvedTurnActions,
    isUserTurnActions: Boolean,
    usageState: State<ConversationUsageSnapshot>?,
    interaction: ConversationInteraction,
    threadId: String,
    remoteAccessVerified: Boolean,
    missing: Boolean,
    avatarPlayback: ReplyAvatarPlayback?,
    replyActionBar: ReplyActionBarHost,
) {
    val usageResult by
        rememberUsageResult(
            usageState = usageState,
            threadId = threadId,
            remoteAccessVerified = remoteAccessVerified,
            missing = missing,
            usageRunId = baseActions.usageRunId,
        )
    val usageOpened by rememberUsageOpened(interaction, baseActions.usageRunId)
    val resolved = remember(baseActions, usageResult) { baseActions.withUsage(usageResult) }
    if (isUserTurnActions && resolved.isVisible) {
        Spacer(Modifier.height(TurnGap))
        ConversationReplyHeader(avatarPlayback, phase = ReplyPhase.Completed)
    }
    replyActionBar.Content(
        resolved,
        usageOpened,
        if (isUserTurnActions) 0.dp else ReplyActionTopGap,
    )
}

@Composable
private fun ConversationUsageOverlay(
    interaction: ConversationInteraction,
    usageState: State<ConversationUsageSnapshot>?,
    threadId: String,
    interactive: Boolean,
    terminatedRuns: Set<String>,
    remoteAccessVerified: Boolean,
    missing: Boolean,
    shareSelectionActive: Boolean,
    formatUsageRows: ConversationUsageRowsFormatter,
) {
    val usageRunId = interaction.usageRunId ?: return
    val selectedUsage by
        remember(
            usageState,
            threadId,
            usageRunId,
            interactive,
            terminatedRuns,
            remoteAccessVerified,
            missing,
            shareSelectionActive,
        ) {
            derivedStateOf {
                usageRunId
                    .takeIf {
                        interactive &&
                            it in terminatedRuns &&
                            !shareSelectionActive &&
                            remoteAccessVerified &&
                            !missing
                    }
                    ?.let { id ->
                        usageState
                            .usageResultFor(threadId, remoteAccessVerified, missing, id)
                            ?.usage
                    }
            }
        }
    LaunchedEffect(interaction, usageRunId, selectedUsage) {
        if (selectedUsage == null) interaction.usageRunId = null
    }
    selectedUsage?.let { usage ->
        ConversationUsagePanel(
            usage,
            onDismiss = { interaction.usageRunId = null },
            formatRows = formatUsageRows,
        )
    }
}

@Composable
private fun ConversationReadingEdgeFade(
    position: LazyListState,
    atEndState: State<Boolean>,
    modifier: Modifier = Modifier,
) {
    val showFade by
        remember(position, atEndState) {
            derivedStateOf { !atEndState.value && position.canScrollBackward }
        }
    if (!showFade) return
    val background = MaterialTheme.colorScheme.background
    Box(
        modifier
            .fillMaxWidth()
            .height(ReadingEdgeFadeHeight)
            .testTag("conversation_reading_fade")
            .background(Brush.verticalGradient(listOf(Color.Transparent, background))),
    )
}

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
