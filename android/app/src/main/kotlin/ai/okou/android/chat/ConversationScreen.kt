package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.ContentEmpty
import ai.okou.android.ContentReadFeedback
import ai.okou.android.ContentReadProgress
import ai.okou.android.ControlFailureSnackbar
import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.R
import ai.okou.android.ScopedEntryLifecycleOwner
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.isAtLeastMediumWindowWidth
import ai.okou.android.isKeyboardFocus
import ai.okou.android.isShortWindowHeight
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberReducedMotion
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.state.ConversationSharePosition
import ai.okou.android.state.rememberConversationSharePosition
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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

internal val ConversationContentMaxWidth = 768.dp

private const val TimelineEnd = "conversation_end"
private const val TimelineStart = "conversation_start"
private const val TimelineInitial = "conversation_initial"
private const val TimelineActivity = "conversation_activity"
private val DefaultTimelineEndClearance = 16.dp
private val ReadingEdgeFadeHeight = 24.dp
internal val LocalConversationOverlayEpoch = compositionLocalOf { 0 }

internal data class ConversationActivityRow(
    @StringRes val label: Int,
    val showHeader: Boolean,
    val runId: String?,
    val modelNotice: String?,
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
    composer: ChatComposerModel? = null,
    historyAvailable: Boolean = true,
    controls: ConversationRunControls? = null,
    workflowOverlay: ComposerWorkflowOverlay? = null,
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
    onForkReply: ((HistoryMessage) -> Boolean)? = null,
    onQuoteSelection: ((ComposerFeedbackSelection) -> Boolean)? = null,
    onForkSelection: ((HistoryMessage, ComposerFeedbackSelection) -> Boolean)? = null,
    forkReplyId: String? = null,
    shareReplyId: String? = null,
    remoteAccessVerified: Boolean = true,
    debugRunLinksEnabled: Boolean = false,
    htmlPreviewEnabled: Boolean = false,
    overlayDismissEpoch: Int = 0,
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
            val mailModel = actionCards?.mailDrafts.takeIf { historyAvailable }
            var mailLinkRestore by
                remember(threadId, mailModel, overlayDismissEpoch) { mutableStateOf<String?>(null) }
            var handledDismissEpoch by
                remember(actionCards) { mutableIntStateOf(overlayDismissEpoch) }
            if (overlayDismissEpoch != handledDismissEpoch) {
                LaunchedEffect(actionCards, overlayDismissEpoch) {
                    handledDismissEpoch = overlayDismissEpoch
                    actionCards?.dismissOverlays()
                    model.responseFeedback?.dismiss()
                }
            }
            fun nativeMail(link: ConversationLink): MailReviewLink? {
                val url = (link as? ConversationLink.Web)?.url ?: return null
                // Resolve the action against the model even if this composition has not caught up
                // yet.
                return mailModel?.reviewLink(
                    url.toString(),
                    BuildConfig.WEB_ORIGIN,
                    BuildConfig.API_ORIGIN,
                )
            }
            val sharing = shareVisit?.state?.collectAsStateWithLifecycle()?.value
            val output = controls?.output ?: model.output.state.collectAsStateWithLifecycle().value
            val input =
                if (controls == null) composer?.uiState?.collectAsStateWithLifecycle() else null
            val localMessages by
                remember(input, threadId) {
                    derivedStateOf { input?.value?.messagesFor(threadId).orEmpty() }
                }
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
            val animateCurrentTurn =
                interactive &&
                    (execution == HistoryExecution.Queued ||
                        execution == HistoryExecution.Running && controls?.canStop != false)
            val animatedReplyId =
                activeMessage
                    ?.takeIf {
                        animateCurrentTurn &&
                            execution == HistoryExecution.Running &&
                            it.summary?.phase == ReplyPhase.Replying &&
                            output.phase != RunOutputPhase.CatchingUp
                    }
                    ?.message
                    ?.id
            val activity =
                when (execution) {
                    HistoryExecution.Running ->
                        if (replying) R.string.conversation_replying
                        else R.string.conversation_processing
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
            val selectedChat = conversationRow.chat ?: thread
            val modelEdits = conversationRow.modelEdits
            val nextModelChange =
                remember(transcript, selectedChat, modelEdits) {
                    selectedChat?.let {
                        transcript?.activeModelChange(it.withModelEdits(modelEdits))
                    }
                }
            val nextModelNotice = nextModelChange?.let {
                conversationModelNoticeLabel(it, modelOptions, preview = true)
            }
            val completion = presentation?.completion?.takeIf { activity == null }
            // Request a follow-up only where it can be inserted, and show it only for the current
            // key.
            val followupKey =
                completion?.followupKey?.takeIf { onFollowup != null && shareVisit == null }
            LaunchedWhenInteractive(visit, followupKey) { visit?.showFollowup(followupKey) }
            // A cached transcript can be laid out before the foreground read visit attaches.
            val followupResult =
                visit?.followup?.collectAsStateWithLifecycle()?.value?.takeIf {
                    it.key == followupKey
                } ?: followupKey?.let { model.cachedFollowup(threadId, state.generation, it) }
            val incomingTimeline =
                remember(
                    content,
                    activity,
                    activeMessage,
                    replying,
                    completion,
                    summarizeRun,
                    nextModelNotice,
                ) {
                    conversationTimeline(
                        content = content,
                        activity = activity,
                        activeMessage = activeMessage,
                        replying = replying,
                        completion = completion,
                        summarizeRun = summarizeRun,
                        nextModelNotice = nextModelNotice,
                    )
                }
            val historyRound =
                state.readRound.takeIf {
                    transcript != null && state.phase == HistoryPhase.Loading
                }
            var historyProgressShown by remember(model, historyRound) { mutableStateOf(false) }
            val showHistoryProgress =
                historyRound != null &&
                    (historyProgressShown ||
                        state.consecutiveReadFailures >= 3 ||
                        state.refreshStartedStale &&
                            activity == null &&
                            queue.isEmpty() &&
                            controls?.recoveryInProgress != true &&
                            content.none { it.preview?.sending == true })
            val window = currentWindowSizeDp()
            val messageInset = if (isAtLeastMediumWindowWidth(window.width)) 32.dp else 24.dp
            val linkTarget = linkPosition?.destination
            val searchMessage =
                remember(transcript, searchMessageAnchor) {
                    searchMessageAnchor?.let { transcript?.searchMessage(it.sequence) }
                }
            val inlineImages = artifactActions?.images != null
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
                    remember(position) {
                        derivedStateOf {
                            position.layoutInfo.totalItemsCount > 0 && !position.canScrollBackward
                        }
                    }
                val density = LocalDensity.current
                val currentFeedback = feedback?.currentSnackbarData
                val queueFeedback = feedback?.takeIf {
                    queueOpen &&
                        !missing &&
                        (currentFeedback?.visuals as? ControlFailureSnackbar)?.kind ==
                            RunControlKind.Revoke
                }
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
                        visit != null &&
                            !transcript?.responseRunIds.isNullOrEmpty() &&
                            shareVisit == null,
                ) {
                    ratingModel?.load(threadId)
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
                var usageSelection by
                    remember(threadId, overlayDismissEpoch) { mutableStateOf<String?>(null) }
                val selectedUsage =
                    usageSelection
                        ?.takeIf { interactive && it in terminatedRuns && shareVisit == null }
                        ?.let { usageResults[it]?.usage }
                LaunchedEffect(usageSelection, selectedUsage) {
                    if (selectedUsage == null) usageSelection = null
                }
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
                        tail is ConversationActivityRow && tail.modelNotice != null ->
                            ConversationTaskEndSpace
                        tail is ConversationActivityRow -> ConversationActivityEndInset
                        tailHasTurnActions -> ConversationTaskEndSpace - ReplyActionEndInset
                        tail is ConversationMessage && tail.message.status == "run.cancelled" ->
                            ConversationActivityEndInset
                        tail is ConversationMessage && tail.message.isTurnFeedback() ->
                            ConversationTaskEndSpace
                        else -> DefaultTimelineEndClearance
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
                            position.layoutInfo.visibleItemsInfo.none { it.key == findRowKey }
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
                LaunchedEffect(positioned, previewId) {
                    // A newly submitted local preview is an action in this chat. A restored preview
                    // belongs to the original attempt and should leave the restored reading
                    // position.
                    if (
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
                                atEnd -> laidOut.any { it.key == TimelineEnd }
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
                    val lateFollowup =
                        followupResult?.followup != null &&
                            committed.waitingFollowupKey == followupResult.key
                    if (trackReply) {
                        // At the end, the reverse list stays anchored as the completion row grows.
                        if (!atEnd) {
                            position.keepMessageWhenStatusMoves(
                                committed.timeline,
                                timeline,
                                completionAnchor,
                                keepOffset = lateFollowup,
                            )
                        }
                    }
                    committed.timeline = timeline
                    committed.waitingFollowupKey = followupKey.takeIf {
                        followupResult?.followup == null
                    }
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
                val workflowOpen = workflowOverlay?.open == true
                val jump =
                    when {
                        workflowOpen -> null
                        shareVisit != null -> null
                        missing || !readingReady -> null
                        newReplyUnseen && (position.canScrollBackward || revealHiddenReply) ->
                            R.string.conversation_new_reply
                        atEnd || !position.canScrollBackward -> null
                        !pastJumpThreshold -> null
                        activity != null -> R.string.conversation_view_progress
                        else -> R.string.conversation_jump_latest
                    }
                val restoringLink = mailLinkRestore ?: linkFocusKey
                val linkRestored = {
                    if (mailLinkRestore != null) mailLinkRestore = null else onLinkFocusRestored()
                }
                val links =
                    if (onLink != null || mailModel != null) {
                        ConversationLinkActions(
                            { link, key ->
                                val anchor =
                                    position
                                        .firstVisibleMessage()
                                        ?.takeIf { position.canScrollBackward }
                                        ?.readingAnchor(density)
                                val source = ConversationLinkSource(key, anchor)
                                val review = nativeMail(link)
                                if (review != null && actionCards != null) {
                                    actionCards.showMailReview(
                                        ConversationCardOverlay.MailReview(
                                            review = review,
                                            link = link,
                                            source = source,
                                            threadId = threadId,
                                            awaitBatchSwitch =
                                                review is MailReviewLink.Batch &&
                                                    mailModel?.switches?.value?.batchEnabled ==
                                                        null,
                                        ),
                                    )
                                } else onLink?.invoke(link, source)
                            },
                            restoringLink.takeIf { destinationResumed && readingReady },
                            linkRestored,
                            canOpenTriggerLink,
                            isNativeMail = { nativeMail(it) != null },
                            canOpenNonMail = onLink != null,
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
                        } else if (
                            index >= 0 &&
                                position.layoutInfo.visibleItemsInfo.none {
                                    it.key == visibleTimeline[index].key
                                }
                        ) {
                            position.scrollToItem(index + 1)
                        }
                    }
                }
                val visibleArtifacts =
                    if (!destinationResumed || (returnMessage != null && !readingReady)) {
                        artifactActions?.copy(restoreKey = null)
                    } else artifactActions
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
                        } else if (
                            position.layoutInfo.visibleItemsInfo.none {
                                it.key == timeline[index].key
                            }
                        ) {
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
                                    followupKey,
                                    hasFollowup = followupResult?.followup != null,
                                ),
                                following = !reducedMotion && atEnd && !position.isScrollInProgress,
                            )
                        }
                    } else ConversationMotion.Immediate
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
                val avatarPlayback =
                    if (animateCurrentTurn && !reducedMotion) rememberReplyAvatarPlayback()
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
                Column(modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    BoxWithConstraints(
                        Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        val emptyViewport =
                            (maxHeight - 24.dp - DefaultTimelineEndClearance).coerceAtLeast(0.dp)
                        CompositionLocalProvider(
                            LocalConversationBrowserUnavailable provides browserUnavailable,
                            LocalConversationOverlayEpoch provides overlayDismissEpoch,
                            LocalHtmlViewport provides htmlViewport,
                        ) {
                            val markdownTimeFormat = rememberMarkdownTimeFormat()
                            LazyColumn(
                                contentWidth
                                    .fillMaxSize()
                                    .testTag("conversation")
                                    .then(
                                        if (htmlViewport == null) Modifier
                                        else Modifier.layoutBounds(htmlViewport.bounds),
                                    )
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
                                    ),
                                state = position,
                                reverseLayout = true,
                                contentPadding =
                                    PaddingValues(
                                        start = messageInset,
                                        end = messageInset,
                                        top = 24.dp,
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
                                            val anchored =
                                                timeline.getOrNull(index + 1)?.takeIf {
                                                    it.key == entry.anchorKey
                                                }
                                            val completionTop =
                                                if (
                                                    anchored != null &&
                                                        turnActionsFor(anchored)?.isVisible == true
                                                )
                                                    20.dp - ReplyActionEndInset
                                                else 16.dp
                                            val followup =
                                                followupResult
                                                    ?.takeIf { it.key == entry.followupKey }
                                                    ?.followup
                                            val followupModifier =
                                                Modifier.conversationEntrance(
                                                    motion.followup(entry.followupKey),
                                                    lift = false,
                                                )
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
                                                                    20.dp
                                                                else 0.dp,
                                                        )
                                                        .conversationEntrance(entrance),
                                                ) {
                                                    if (hasActions) {
                                                        ConversationReplyHeader(
                                                            phase = ReplyPhase.Completed,
                                                        )
                                                    }
                                                    ConversationTurnActionsBar(
                                                        actions = rowActions,
                                                        artifacts = visibleArtifacts,
                                                        onCopyFeedback = copyActions.feedback,
                                                        onShareReply = onShareReply,
                                                        shareReplyId = shareReplyId,
                                                        onForkReply = onForkReply,
                                                        forkReplyId = forkReplyId,
                                                        onUsage = { usageSelection = it },
                                                        usageSelection = usageSelection,
                                                        active = interactive,
                                                        topGap = 0.dp,
                                                    )
                                                    ConversationCompletionRow(
                                                        followup,
                                                        Modifier.padding(
                                                            top =
                                                                if (hasActions)
                                                                    20.dp - ReplyActionEndInset
                                                                else completionTop,
                                                        ),
                                                        completedAtMillis = entry.completedAtMillis,
                                                        onFollowup = onFollowup,
                                                        followupModifier = followupModifier,
                                                    )
                                                }
                                            } else {
                                                ConversationCompletionRow(
                                                    followup,
                                                    trackSize
                                                        .padding(top = completionTop)
                                                        .conversationEntrance(entrance),
                                                    completedAtMillis = entry.completedAtMillis,
                                                    onFollowup = onFollowup,
                                                    followupModifier = followupModifier,
                                                )
                                            }
                                        }
                                        is ConversationActivityRow -> {
                                            val previous = timeline.getOrNull(index + 1)
                                            val followsTurnActions =
                                                previous != null &&
                                                    turnActionsFor(previous)?.isVisible == true
                                            Column(
                                                trackSize
                                                    .fillMaxWidth()
                                                    .padding(
                                                        top =
                                                            when {
                                                                index == timeline.lastIndex -> 0.dp
                                                                entry.showHeader -> 20.dp
                                                                followsTurnActions ->
                                                                    8.dp - ReplyActionEndInset
                                                                else -> 8.dp
                                                            },
                                                    )
                                                    .conversationEntrance(entrance),
                                            ) {
                                                if (entry.showHeader) {
                                                    ConversationReplyHeader(
                                                        avatarPlayback =
                                                            avatarPlayback.takeIf {
                                                                entry.runId == activeRun
                                                            },
                                                    )
                                                }
                                                if (rowActions != null) {
                                                    ConversationTurnActionsBar(
                                                        actions = rowActions,
                                                        artifacts = visibleArtifacts,
                                                        onCopyFeedback = copyActions.feedback,
                                                        onShareReply = onShareReply,
                                                        shareReplyId = shareReplyId,
                                                        onForkReply = onForkReply,
                                                        forkReplyId = forkReplyId,
                                                        onUsage = { usageSelection = it },
                                                        usageSelection = usageSelection,
                                                        active = interactive,
                                                        topGap = 0.dp,
                                                    )
                                                }
                                                ConversationActivity(
                                                    activityText
                                                        ?.takeIf { it.runId == entry.runId }
                                                        ?.text ?: stringResource(entry.label),
                                                    queued =
                                                        entry.label ==
                                                            R.string.conversation_run_queued,
                                                    runningFrame = runningFrame,
                                                    controls =
                                                        controls.takeIf {
                                                            it?.currentRunId == entry.runId
                                                        },
                                                    alignTail =
                                                        index == 0 && entry.modelNotice == null,
                                                )
                                                entry.modelNotice?.let {
                                                    ConversationModelNotice(
                                                        it,
                                                        Modifier.padding(top = 8.dp),
                                                        preview = true,
                                                    )
                                                }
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
                                                    ConversationShareChoice(
                                                        message,
                                                        selected = message.id in sharing.selected,
                                                        onClick = { shareVisit.toggle(message.id) },
                                                        modifier =
                                                            Modifier.padding(
                                                                top =
                                                                    if (index == timeline.lastIndex)
                                                                        0.dp
                                                                    else 20.dp,
                                                            ),
                                                    )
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
                                            val previous =
                                                timeline.getOrNull(index + 1)
                                                    as? ConversationMessage
                                            val statusWithReply =
                                                entry.feedbackHeaderPhase == null &&
                                                    entry.message.runId != null &&
                                                    entry.message.runId ==
                                                        previous?.message?.runId &&
                                                    previous.message.hasReplyBody() &&
                                                    entry.message.isTurnFeedback()
                                            val followedByFinish =
                                                (timeline.getOrNull(index - 1)
                                                        as? ConversationCompletion)
                                                    ?.anchorKey == entry.key
                                            // Keep a message's lower edge independent of a new
                                            // reply below it.
                                            Column(
                                                trackSize
                                                    .padding(
                                                        top =
                                                            when {
                                                                index == timeline.lastIndex -> 0.dp
                                                                statusWithReply -> 8.dp
                                                                else -> 20.dp
                                                            },
                                                    )
                                                    .conversationEntrance(entrance),
                                            ) {
                                                entry.message.modelChange?.let {
                                                    ConversationModelNotice(
                                                        conversationModelNoticeLabel(
                                                            it,
                                                            modelOptions,
                                                            preview = false,
                                                        ),
                                                        Modifier.padding(bottom = 12.dp),
                                                    )
                                                }
                                                val rowActionContext =
                                                    remember(
                                                        threadId,
                                                        actionOrgId,
                                                        actionUserId,
                                                        htmlPreviewEnabled,
                                                    ) {
                                                        ConversationActionContext(
                                                            threadId = threadId,
                                                            orgId = actionOrgId,
                                                            userId = actionUserId,
                                                            htmlPreviewEnabled = htmlPreviewEnabled,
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
                                                                composer
                                                                    ?.takeIf {
                                                                        entry.preview
                                                                            ?.rejectedSend != null
                                                                    }
                                                                    ?.let {
                                                                        {
                                                                            it.retryRejectedSend(
                                                                                threadId,
                                                                                entry.message.id,
                                                                            )
                                                                        }
                                                                    },
                                                            findHighlight = highlight,
                                                            links = links,
                                                            code = code,
                                                            actionContext = rowActionContext,
                                                            avatarPlayback =
                                                                avatarPlayback.takeIf {
                                                                    entry.message.id ==
                                                                        animatedReplyId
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
                                                            alignStoppedTail =
                                                                index == 0 && !hasTurnActions,
                                                            onQuoteSelection =
                                                                if (shareVisit == null)
                                                                    onQuoteSelection
                                                                else null,
                                                            onForkSelection =
                                                                if (shareVisit == null)
                                                                    onForkSelection
                                                                else null,
                                                            failureContent = recovery,
                                                            motion = motion,
                                                        )
                                                    }
                                                    if (rowActions != null) {
                                                        val isUserTurnActions =
                                                            entry.message.role == HistoryRole.User
                                                        if (isUserTurnActions && hasTurnActions) {
                                                            Spacer(Modifier.height(20.dp))
                                                            ConversationReplyHeader(
                                                                phase = ReplyPhase.Completed,
                                                            )
                                                        }
                                                        ConversationTurnActionsBar(
                                                            actions = rowActions,
                                                            artifacts = visibleArtifacts,
                                                            onCopyFeedback = copyActions.feedback,
                                                            onShareReply = onShareReply,
                                                            shareReplyId = shareReplyId,
                                                            onForkReply = onForkReply,
                                                            forkReplyId = forkReplyId,
                                                            onUsage = { usageSelection = it },
                                                            usageSelection = usageSelection,
                                                            active = interactive,
                                                            topGap =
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
                                                if (showSkeleton) ConversationSkeleton()
                                            firstReadFailed ->
                                                ContentReadFeedback(R.string.history_failed)
                                            transcript != null && queue.isEmpty() -> {
                                                if (transcript.pendingInputIds.isEmpty()) {
                                                    ContentEmpty(
                                                        R.string.history_empty,
                                                        emptyViewport,
                                                    )
                                                } else {
                                                    Text(stringResource(R.string.history_empty))
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    // Keep an anchor above the oldest reply, too.
                                    item(key = TimelineStart) {}
                                }
                            }
                        }
                        if (positioned && !atEnd && position.canScrollBackward) {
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
                            ConversationJumpOverlay(
                                jump,
                                animate = animateJump && !workflowOpen,
                                compact = isShortWindowHeight(window.height),
                            ) { selected ->
                                scope.launch {
                                    position.scrollToItem(0)
                                    if (
                                        selected == R.string.conversation_new_reply &&
                                            completingReply != null &&
                                            !latestAtReadingEdge
                                    ) {
                                        val replyIndex = timeline.indexOfFirst {
                                            it.key == completingReply
                                        }
                                        if (replyIndex >= 0) position.scrollToItem(replyIndex + 1)
                                    }
                                    timelineFocus.restoreFocusIfKeyboard(inputMode)
                                }
                            }
                            if (feedback != null && queueFeedback == null) {
                                // Adds 4dp to the jump's 4dp bottom inset for an 8dp gap above
                                // Snackbar.
                                WorkspaceFeedbackHost(
                                    feedback,
                                    Modifier.padding(top = 4.dp, bottom = feedbackBottomPadding)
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
                        if (showTimeline) {
                            if (showHistoryProgress && interactive && !historyProgressShown) {
                                SideEffect { historyProgressShown = true }
                            }
                            key(model, threadId) {
                                ContentReadProgress(
                                    R.string.history_syncing,
                                    visible = showHistoryProgress,
                                    modifier =
                                        Modifier.fillMaxWidth().testTag("history_sync_progress"),
                                )
                            }
                        }
                    }
                }
                if (queueOpen && !missing)
                    ConversationQueueModal(
                        queue,
                        controls,
                        queueFeedback,
                        queuePosition ?: rememberLazyListState(),
                        dismissQueue,
                    )
                if (selectedUsage != null) {
                    ConversationUsagePanel(selectedUsage, onDismiss = { usageSelection = null })
                }
                if (
                    interactive &&
                        shareVisit == null &&
                        ratingModel != null &&
                        ratings?.draft != null
                ) {
                    ResponseFeedbackSheet(ratings.draft, ratings.pending != null, ratingModel)
                }
                val overlayState = actionCards?.overlayState?.collectAsStateWithLifecycle()?.value
                val activeMail = overlayState?.activeMailReview?.takeIf { it.threadId == threadId }
                if (missing && actionCards != null && activeMail != null) {
                    LaunchedEffect(actionCards, activeMail) {
                        actionCards.closeMailReview(activeMail)
                    }
                }
                if (mailModel != null && actionCards != null && activeMail != null && !missing) {
                    val review = activeMail.review
                    val link = activeMail.link
                    val source = activeMail.source
                    val awaitBatchSwitch = overlayState.mailBatchSwitchPending
                    val dismiss: () -> Unit = {
                        actionCards.closeMailReview(activeMail, returnFocus = true)
                        source?.key?.let { mailLinkRestore = it }
                    }
                    val enabled =
                        mailModel.switches.collectAsStateWithLifecycle().value.batchEnabled
                    if (review is MailReviewLink.Batch && enabled == false) {
                        LaunchedWhenInteractive(activeMail) {
                            dismiss()
                            if (awaitBatchSwitch && link != null && source != null) {
                                onLink?.invoke(link, source)
                            }
                        }
                    } else {
                        if (
                            awaitBatchSwitch && (review !is MailReviewLink.Batch || enabled == true)
                        ) {
                            LaunchedWhenInteractive(activeMail) {
                                actionCards.clearMailBatchSwitchPending(activeMail)
                            }
                        }
                        MailReviewPanel(
                            model = mailModel,
                            review = review,
                            attachmentHost = AppMailAttachmentHost,
                            onUnavailable = {
                                if (onLink == null || link == null || source == null) dismiss()
                                else {
                                    actionCards.closeMailReview(activeMail)
                                    onLink(link, source)
                                }
                            },
                            selectionModifier =
                                mailSelectionQuoteModifier(
                                    onQuoteSelection
                                        ?.takeIf { shareVisit == null }
                                        ?.let { quote ->
                                            { selection ->
                                                quote(selection).also { accepted ->
                                                    if (accepted) {
                                                        actionCards.closeMailReview(
                                                            activeMail,
                                                            returnFocus = false,
                                                        )
                                                    }
                                                }
                                            }
                                        },
                                ),
                            dismiss = dismiss,
                        )
                    }
                }
            }
        }
    }
}

private val TimelineFixedKeys =
    setOf(TimelineEnd, TimelineStart, TimelineInitial, TimelineActivity, ConversationCompletionKey)

@Composable
private fun ConversationTurnActionsBar(
    actions: ResolvedTurnActions,
    artifacts: ChatArtifactActions?,
    onCopyFeedback: (CopyFeedbackNotice) -> Unit,
    onShareReply: ((String) -> Boolean)?,
    shareReplyId: String?,
    onForkReply: ((HistoryMessage) -> Boolean)?,
    forkReplyId: String?,
    onUsage: (String) -> Unit,
    usageSelection: String?,
    active: Boolean,
    topGap: Dp = ReplyActionTopGap,
) {
    ConversationReplyActions(
        actions = actions,
        artifacts = artifacts,
        onCopyFeedback = onCopyFeedback,
        onShare = { id -> onShareReply?.invoke(id) == true },
        shareOpened = shareReplyId != null && shareReplyId == actions.shareReplyId,
        onFork = { output -> onForkReply?.invoke(output) == true },
        forkOpened = forkReplyId != null && forkReplyId == actions.forkMessage?.id,
        onUsage = onUsage,
        usageOpened = actions.usageRunId != null && actions.usageRunId == usageSelection,
        active = active,
        topGap = topGap,
    )
}

internal fun conversationTimeline(
    content: List<ConversationMessage>,
    @StringRes activity: Int?,
    activeMessage: ConversationMessage?,
    replying: Boolean,
    completion: ConversationCompletion?,
    summarizeRun: String?,
    nextModelNotice: String?,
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
                    nextModelNotice,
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

private fun List<ConversationTimelineRow>.activeModelNotice(): String? =
    (firstOrNull { it.key == TimelineActivity } as? ConversationActivityRow)?.modelNotice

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

private fun LazyListItemInfo.readingAnchor(density: Density): ConversationAnchor =
    // The saved offset is relative to the original 16dp reference, including across upgrades.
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
            ConversationRow(
                chat,
                state.conversationModelEdits[threadId],
                state.isUnread(threadId),
            )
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
    var waitingFollowupKey: String? = null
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

private fun LazyListState.firstVisibleMessage(): LazyListItemInfo? =
    layoutInfo.visibleItemsInfo.firstOrNull { it.key !in TimelineFixedKeys }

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
    keepOffset: Boolean,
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
    } else if (
        keepOffset ||
            newIndex != message.index ||
            previousTimeline !== timeline &&
                previousTimeline.activeModelNotice() != timeline.activeModelNotice()
    ) {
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

@Composable
private fun ConversationJumpOverlay(
    @StringRes labelId: Int?,
    animate: Boolean,
    compact: Boolean,
    onClick: (Int) -> Unit,
) {
    val present = labelId != null
    val layer: Modifier
    val displayed: Int?
    if (animate) {
        val opacity = remember { Animatable(if (present) 1f else 0f) }
        val hasOpacity by remember { derivedStateOf { opacity.value > 0f } }
        var lastLabel by remember { mutableStateOf(labelId) }
        SideEffect { if (labelId != null) lastLabel = labelId }
        LaunchedEffect(present) {
            val target = if (present) 1f else 0f
            if (opacity.value != target) {
                opacity.animateTo(
                    target,
                    if (present) ConversationJumpEnter else ConversationJumpExit,
                )
            }
        }
        layer = Modifier.graphicsLayer { alpha = opacity.value }
        displayed = labelId ?: lastLabel.takeIf { hasOpacity }
    } else {
        layer = Modifier
        displayed = labelId
    }
    if (displayed == null) return
    Box(
        Modifier.fillMaxWidth().padding(bottom = 4.dp, end = if (compact) 12.dp else 0.dp),
        contentAlignment = if (compact) Alignment.BottomEnd else Alignment.BottomCenter,
    ) {
        ConversationJump(
            displayed,
            enabled = present,
            modifier = layer,
            onClick = { onClick(displayed) },
        )
    }
}

@Composable
private fun ConversationJump(
    labelId: Int,
    enabled: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val label = stringResource(labelId)
    val colors = MaterialTheme.colorScheme
    val iconOnly = labelId == R.string.conversation_jump_latest
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier =
            modifier
                .heightIn(min = 48.dp)
                .then(
                    if (enabled) {
                        Modifier.semantics {
                                contentDescription = label
                                if (labelId == R.string.conversation_new_reply)
                                    liveRegion = LiveRegionMode.Polite
                            }
                            .testTag("conversation_jump")
                    } else Modifier.clearAndSetSemantics { hideFromAccessibility() },
                ),
        shape = CircleShape,
        color = colors.surfaceContainerLow,
        contentColor = colors.onSurface,
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.outline),
        shadowElevation = 2.dp,
    ) {
        Row(
            Modifier.padding(
                horizontal = if (iconOnly) 14.dp else 12.dp,
                vertical = if (iconOnly) 0.dp else 8.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(UiR.drawable.okou_ic_arrow_downward),
                null,
                Modifier.size(if (iconOnly) 20.dp else 16.dp),
            )
            if (!iconOnly)
                Text(
                    label,
                    style = MaterialTheme.typography.labelMedium,
                )
        }
    }
}

@Composable
private fun ConversationSkeleton() {
    val label = stringResource(R.string.history_loading)
    Column(
        Modifier.fillMaxWidth().semantics { contentDescription = label },
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        repeat(2) { turn ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                OkouSkeletonBlock(
                    Modifier.align(Alignment.End)
                        .fillMaxWidth(if (turn == 0) .44f else .35f)
                        .height(if (turn == 0) 52.dp else 40.dp),
                    cornerRadius = 16.dp,
                )
                Column(verticalArrangement = Arrangement.spacedBy(ReplyHeaderBodyGap)) {
                    Row(
                        Modifier.heightIn(min = ReplyHeaderMinimumHeight),
                        horizontalArrangement = Arrangement.spacedBy(ReplyHeaderItemSpacing),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OkouSkeletonBlock(
                            Modifier.size(ReplyAvatarSize),
                            cornerRadius = ReplyAvatarCornerRadius,
                        )
                        OkouSkeletonBlock(Modifier.width(48.dp).height(12.dp))
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OkouSkeletonBlock(Modifier.fillMaxWidth(.72f).height(14.dp))
                        OkouSkeletonBlock(Modifier.fillMaxWidth(.88f).height(14.dp))
                        if (turn == 0) OkouSkeletonBlock(Modifier.fillMaxWidth(.54f).height(14.dp))
                    }
                }
            }
        }
    }
}
