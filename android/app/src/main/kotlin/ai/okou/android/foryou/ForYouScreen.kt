package ai.okou.android.foryou

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentReadFailure
import ai.okou.android.ContentReadProgress
import ai.okou.android.FeedbackReceipt
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalSystemTimeFormatRevision
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.PaneFeedback
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.R
import ai.okou.android.ScopedEntryLifecycleOwner
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.WorkspaceFeedbackTimeout
import ai.okou.android.api.generated.ForYouFeedbackRequestKind
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.chat.ChatAttachmentPicker
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatComposerField
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerTopInset
import ai.okou.android.chat.ComposerDestination
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ComposerWorkflowOverlay
import ai.okou.android.chat.ConversationContentMaxWidth
import ai.okou.android.chat.chatTime
import ai.okou.android.chat.composerDestinationHeadroom
import ai.okou.android.chat.composerHorizontalInset
import ai.okou.android.chat.isBlankWebDraft
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberShortDateTime
import ai.okou.android.rememberSystemTimeFormatRevisionState
import ai.okou.android.showFeedbackFailure
import ai.okou.android.showFeedbackResult
import ai.okou.android.state.ForYouFocusReturn
import ai.okou.android.state.RecentPageState
import ai.okou.android.state.rememberForYouFocusReturn
import android.os.SystemClock
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.NumberFormat
import kotlinx.coroutines.flow.collectLatest

internal val ForYouDirectionMinHeight = 144.dp

private data class CreditTap(val cardId: String, val position: Offset, val releasedAt: Long)

/** A second touch at the acknowledged reminder's action must not act on its successor. */
@Composable
private fun Modifier.guardAcknowledgementTap(state: ForYouState): Modifier {
    val card = state.current
    val revealedAt = remember(card?.id) { SystemClock.uptimeMillis() }
    var creditTap by remember { mutableStateOf<CreditTap?>(null) }
    return pointerInput(card?.id) {
        // Paging keeps the credit reminder in the deck. Only a settled reminder arms the guard.
        val previous = creditTap?.takeIf { tap ->
            state.cards.orEmpty().none { it.id == tap.cardId }
        }
        creditTap = null
        if (card !is ForYouCard.CreditExpiry && previous == null) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val up = waitForUpOrCancellation(PointerEventPass.Initial) ?: return@awaitEachGesture
            if ((up.position - down.position).getDistance() > viewConfiguration.touchSlop)
                return@awaitEachGesture
            val repeatWindow = viewConfiguration.doubleTapTimeoutMillis
            if (
                previous != null &&
                    (down.uptimeMillis - previous.releasedAt in 0..repeatWindow ||
                        SystemClock.uptimeMillis() - revealedAt <= repeatWindow) &&
                    (up.position - previous.position).getDistance() <= viewConfiguration.touchSlop
            ) {
                up.consume()
            } else if (card is ForYouCard.CreditExpiry) {
                creditTap = CreditTap(card.id, up.position, up.uptimeMillis)
            }
        }
    }
}

@Composable
internal fun ForYouScreen(
    model: ForYouModel,
    stateInput: State<ForYouState>,
    composer: ChatComposerModel,
    attachmentPicker: ChatAttachmentPicker?,
    cardPositions: RecentPageState,
    editorState: RecentPageState,
    wide: Boolean,
    compactEditor: Boolean,
    workflowOverlay: ComposerWorkflowOverlay,
    appBarHeight: Dp,
    openUploadedAttachment: ((ChatAttachmentReference) -> Unit)?,
    attachmentImages: InlineArtifactImages?,
) {
    // Reading here keeps detail updates in this screen's recomposition scope.
    val state = stateInput.value
    val card = state.current
    val snackbar = remember { SnackbarHostState() }
    var feedbackInOptions by remember(model) { mutableStateOf(false) }
    WorkspaceFeedbackTimeout(snackbar)
    val inset = if (wide) 32.dp else 20.dp
    val cardWidth = Modifier.padding(horizontal = inset).widthIn(max = 560.dp).fillMaxWidth()
    val resumed = rememberDestinationResumed()
    val sourceIds =
        remember(card) {
            if (card is ForYouCard.Suggestion)
                (listOfNotNull(card.source) + card.content.options.mapNotNull { it.threadId })
                    .distinct()
            else emptyList()
        }
    LaunchedEffect(card?.id, sourceIds, resumed) {
        if (resumed) sourceIds.forEach(model::checkSource)
    }
    val cardNotice = state.notice?.takeUnless { state.feedbackOpen && it.value.inPanel }
    val readError =
        state.refreshFailure?.let { failure ->
            val message = stringResource(failure.value)
            PaneFeedbackError(failure.order) {
                PaneFeedbackFailure(snackbar, failure, message) {
                    model.dismissRefreshFailure(failure)
                }
            }
        }
    val actionError =
        cardNotice
            ?.takeIf { it.value.isFailure }
            ?.let { notice ->
                PaneFeedbackError(notice.order) { ForYouFeedbackMessage(model, snackbar, notice) }
            }
    PaneFeedback(errors = listOf(readError, actionError)) {
        ForYouFeedbackMessage(model, snackbar, cardNotice)
    }
    BoxWithConstraints(Modifier.fillMaxSize().guardAcknowledgementTap(state)) {
        val editorHeight =
            (maxHeight * .65f).coerceIn(minOf(ForYouDirectionMinHeight, maxHeight), maxHeight)
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                if (card == null) {
                    ForYouReadState(state, cardWidth)
                } else {
                    val timeFormatRevision = rememberSystemTimeFormatRevisionState()
                    CompositionLocalProvider(
                        LocalSystemTimeFormatRevision provides timeFormatRevision,
                    ) {
                        ForYouCardPages(model, state, card) { page, selected, active ->
                            cardPositions.Content(page.id) {
                                ForYouCardBody(
                                    model,
                                    state,
                                    page,
                                    composer,
                                    cardWidth,
                                    selected,
                                    active,
                                )
                            }
                        }
                    }
                }
                ContentReadProgress(
                    R.string.for_you_action_processing,
                    visible = state.busy && !(state.feedbackOpen && card is ForYouCard.Suggestion),
                    modifier = Modifier.align(Alignment.TopCenter),
                )
                if (!feedbackInOptions) {
                    Box(Modifier.align(Alignment.BottomCenter)) {
                        WorkspaceFeedbackHost(
                            snackbar,
                            Modifier.padding(bottom = 8.dp),
                            manageTimeout = false,
                        )
                    }
                }
            }
            val direction = state.direction?.takeIf { it.cardId == card?.id }
            if (direction != null) {
                editorState.Content(direction.cardId) {
                    ForYouDirectionEditor(
                        model,
                        state,
                        composer,
                        attachmentPicker,
                        direction,
                        Modifier.widthIn(max = ConversationContentMaxWidth)
                            .heightIn(max = editorHeight),
                        snackbar,
                        { feedbackInOptions = it },
                        compactEditor,
                        workflowOverlay,
                        appBarHeight,
                        openUploadedAttachment,
                        attachmentImages,
                    )
                }
            } else if (card != null) {
                ForYouPager(model, state, card.id)
            }
        }
    }
}

@Composable
private fun ForYouCardPages(
    model: ForYouModel,
    state: ForYouState,
    selected: ForYouCard,
    content: @Composable (card: ForYouCard, selected: Boolean, active: Boolean) -> Unit,
) {
    val cards = state.cards.orEmpty()
    val ids = remember(cards) { cards.map { it.id } }
    val index = ids.indexOf(selected.id)
    val pager = rememberPagerState(initialPage = index) { ids.size }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val resumed = rememberDestinationResumed()
    val locked = state.pagingLocked

    LaunchedEffect(pager, ids, selected.id, locked, resumed) {
        // Selection from buttons and deck reconciliation is authoritative.
        if (pager.isScrollInProgress) pager.stopScroll(MutatePriority.PreventUserInput)
        if (pager.currentPage != index || pager.currentPageOffsetFraction != 0f)
            pager.scrollToPage(index)
        if (!resumed) return@LaunchedEffect

        fun settledId(): String? {
            if (pager.isScrollInProgress) return null
            val layout = pager.layoutInfo
            if (layout.viewportSize.width == 0 || layout.viewportSize.height == 0) return null
            return ids.getOrNull(pager.settledPage)?.takeIf { id ->
                layout.visiblePagesInfo.any { it.key == id && it.offset == 0 }
            }
        }

        snapshotFlow { settledId() }
            .collectLatest { id ->
                if (id == null) return@collectLatest
                withFrameNanos {}
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || settledId() != id)
                    return@collectLatest
                if (id == selected.id) model.shown(id)
                else if (!locked) model.selectPage(selected.id, id)
            }
    }

    HorizontalPager(
        state = pager,
        key = { ids[it] },
        userScrollEnabled = !locked && ids.size > 1,
        modifier = Modifier.fillMaxSize().testTag("for_you_card_pager"),
    ) { page ->
        val card = cards[page]
        val selectedPage = card.id == selected.id
        val active = selectedPage && LocalDestinationInteractive.current
        val maxLifecycle = if (selectedPage) Lifecycle.State.RESUMED else Lifecycle.State.STARTED
        val semantics =
            if (active) Modifier
            else
                Modifier.clearAndSetSemantics { hideFromAccessibility() }
                    .focusProperties { canFocus = false }
        ScopedEntryLifecycleOwner(maxLifecycle) {
            CompositionLocalProvider(LocalDestinationInteractive provides active) {
                Box(
                    Modifier.fillMaxSize().then(semantics),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    content(card, selectedPage, active)
                }
            }
        }
    }
}

@Composable
private fun ForYouReadState(state: ForYouState, modifier: Modifier) {
    val loading = rememberContentReadSkeleton(state.initialReadStartedAt)
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            state.readFailed ->
                ContentReadFailure(
                    R.string.for_you_read_failed,
                    modifier =
                        Modifier.fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .heightIn(min = maxHeight),
                )
            state.cards != null ->
                ContentEmpty(
                    R.string.for_you_empty,
                    maxHeight,
                    supportingText = R.string.for_you_empty_detail,
                )
            loading -> {
                val label = stringResource(R.string.for_you_loading)
                Column(
                    Modifier.align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(top = 20.dp)
                        .semantics { contentDescription = label },
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OkouSkeletonBlock(Modifier.fillMaxWidth(.7f).height(24.dp))
                    OkouSkeletonBlock(Modifier.fillMaxWidth().height(14.dp))
                    OkouSkeletonBlock(Modifier.fillMaxWidth(.72f).height(14.dp))
                    OkouSkeletonBlock(Modifier.fillMaxWidth(.5f).height(48.dp))
                }
            }
        }
    }
}

@Composable
private fun ForYouCardBody(
    model: ForYouModel,
    state: ForYouState,
    card: ForYouCard,
    composer: ChatComposerModel,
    modifier: Modifier,
    selected: Boolean,
    active: Boolean,
) {
    val slide = rememberScrollState()
    val titleFocus = remember { FocusRequester() }
    val sourceFocus = remember { FocusRequester() }
    val feedbackFocus = remember { FocusRequester() }
    val directionFocus = remember { FocusRequester() }
    var focusReturn by rememberForYouFocusReturn()
    val input = LocalInputModeManager.current
    val keyboard = input.inputMode == InputMode.Keyboard
    val direction = state.direction?.cardId == card.id
    val sourceId =
        (card as? ForYouCard.Suggestion)?.source?.takeUnless { it in state.unavailableSources }
    val returningSource =
        focusReturn == ForYouFocusReturn.Source && !state.busy && state.openChat == null
    if (selected) {
        LaunchedWhenInteractive(card.id) {
            if (focusReturn == null) {
                withFrameNanos {}
                if (keyboard && !direction && slide.value == 0) titleFocus.requestFocus()
            }
        }
        if (returningSource) {
            LaunchedWhenInteractive(card.id) {
                withFrameNanos {}
                if (keyboard && !direction) {
                    if (sourceId != null) sourceFocus.requestFocus()
                    else if (slide.value == 0) titleFocus.requestFocus()
                }
                focusReturn = null
            }
        }
        LaunchedWhenInteractive(state.feedbackOpen, state.busy, focusReturn) {
            if (!state.feedbackOpen && !state.busy && focusReturn == ForYouFocusReturn.Feedback) {
                withFrameNanos {}
                if (input.inputMode == InputMode.Keyboard) feedbackFocus.requestFocus()
                focusReturn = null
            }
        }
        LaunchedWhenInteractive(direction, state.busy, focusReturn) {
            if (!direction && !state.busy && focusReturn == ForYouFocusReturn.Direction) {
                withFrameNanos {}
                if (input.inputMode == InputMode.Keyboard) directionFocus.requestFocus()
                focusReturn = null
            }
        }
    }
    val title =
        when (card) {
            is ForYouCard.Suggestion -> card.content.title
            is ForYouCard.CreditExpiry ->
                stringResource(
                    if (card.content.daysBeforeExpiry == 1) R.string.for_you_credit_expiry_last_day
                    else R.string.for_you_credit_expiry_week,
                )
            is ForYouCard.Automation ->
                stringResource(R.string.for_you_automation_paused, card.content.automationName)
        }
    Column(
        modifier.verticalScroll(slide).padding(vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            title,
            Modifier.focusRequester(titleFocus)
                .focusable(enabled = active)
                .testTag("for_you_card_title")
                .semantics {
                    heading()
                    liveRegion = LiveRegionMode.Polite
                },
            style = MaterialTheme.typography.titleLarge,
        )
        when (card) {
            is ForYouCard.Suggestion -> {
                ForYouParagraph(card.content.rationale)
                if (!direction) {
                    if (sourceId != null) {
                        val title = state.sourceTitles[sourceId]
                        OkouActionButton(
                            label =
                                if (title == null) stringResource(R.string.for_you_source)
                                else stringResource(R.string.for_you_source_named, title),
                            onClick = {
                                focusReturn = ForYouFocusReturn.Source.takeIf { keyboard }
                                model.act(card.id, ForYouAction.Source(sourceId))
                            },
                            modifier = Modifier.focusRequester(sourceFocus),
                            enabled = !state.busy,
                            treatment = OkouActionTreatment.Text,
                        )
                    }
                    HorizontalDivider()
                    SuggestionActions(
                        model,
                        state,
                        card,
                        composer,
                        feedbackFocus,
                        directionFocus,
                        openDirection = {
                            focusReturn = ForYouFocusReturn.Direction.takeIf { keyboard }
                            model.act(card.id, ForYouAction.OpenDirection)
                        },
                        feedback = {
                            focusReturn = ForYouFocusReturn.Feedback.takeIf { keyboard }
                            model.showFeedback(card.id, true)
                        },
                    )
                }
            }
            is ForYouCard.CreditExpiry -> {
                val locale = LocalConfiguration.current.locales[0]
                val balance =
                    NumberFormat.getIntegerInstance(locale).format(card.content.remainingCredits)
                val deadline = rememberShortDateTime(chatTime(card.content.creditExpiresAt))
                ForYouParagraph(
                    stringResource(R.string.for_you_credit_expiry_balance, balance, deadline),
                )
                OkouActionButton(
                    label = stringResource(R.string.for_you_credit_expiry_acknowledge),
                    onClick = { model.act(card.id, ForYouAction.DismissEvent) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !state.busy,
                    treatment = OkouActionTreatment.Outline,
                    leadingIcon = {
                        Icon(
                            painterResource(R.drawable.ic_check_circle),
                            null,
                            Modifier.size(ButtonDefaults.IconSize),
                        )
                    },
                )
            }
            is ForYouCard.Automation -> AutomationActions(model, state, card)
        }
    }
    if (active && state.feedbackOpen && card is ForYouCard.Suggestion) {
        ForYouFeedbackPanel(model, state, card.id)
    }
}

@Composable
private fun ForYouParagraph(text: String) {
    Text(
        text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun SuggestionActions(
    model: ForYouModel,
    state: ForYouState,
    card: ForYouCard.Suggestion,
    composer: ChatComposerModel,
    feedbackFocus: FocusRequester,
    directionFocus: FocusRequester,
    openDirection: () -> Unit,
    feedback: () -> Unit,
) {
    Text(
        stringResource(R.string.for_you_directions),
        Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleMedium,
    )
    val composerState by composer.uiState.collectAsStateWithLifecycle()
    val attempt = composerState.entry(ComposerTarget(suggestionId = card.id))
    WithButtonFocusOutline(MaterialTheme.colorScheme.onSurface) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (option in card.content.options) {
                if (
                    option.threadId in state.unavailableSources &&
                        attempt.suggestionOption != option.id
                )
                    continue
                val actionLabel =
                    stringResource(
                        if (option.threadId == null) R.string.for_you_new_option
                        else R.string.for_you_draft_option,
                    )
                ListItem(
                    onClick = { model.act(card.id, ForYouAction.Choose(option)) },
                    enabled = !state.busy,
                    supportingContent = { Text(option.description.ifBlank { actionLabel }) },
                    trailingContent =
                        if (option.threadId == null) null
                        else {
                            {
                                Icon(
                                    painterResource(UiR.drawable.okou_ic_chevron_right),
                                    contentDescription = null,
                                )
                            }
                        },
                    modifier =
                        Modifier.fillMaxWidth().semantics {
                            role = Role.Button
                            if (option.description.isNotBlank())
                                onClick(label = actionLabel, action = null)
                        },
                ) {
                    Text(option.label)
                }
            }
        }
    }
    ForYouActionRow {
        OkouActionButton(
            label = stringResource(R.string.for_you_write),
            onClick = openDirection,
            modifier = Modifier.focusRequester(directionFocus),
            enabled = !state.busy,
            treatment = OkouActionTreatment.Text,
        )
        OkouActionButton(
            label = stringResource(R.string.for_you_later),
            onClick = {
                model.act(
                    card.id,
                    ForYouAction.Respond(ForYouFeedbackRequestKind.LATER, inPanel = false),
                )
            },
            enabled = !state.busy,
            treatment = OkouActionTreatment.Text,
        )
        OkouActionButton(
            label = stringResource(R.string.for_you_feedback),
            onClick = feedback,
            modifier = Modifier.focusRequester(feedbackFocus),
            enabled = !state.busy,
            treatment = OkouActionTreatment.Text,
        )
    }
}

@Composable
private fun AutomationActions(model: ForYouModel, state: ForYouState, card: ForYouCard.Automation) {
    val event = card.content
    event.automationDescription?.let { ForYouParagraph(it) }
    ForYouParagraph(
        pluralStringResource(
            R.plurals.for_you_automation_failures,
            event.consecutiveFailures,
            event.consecutiveFailures,
        ),
    )
    if (event.recoveryScheduled)
        ForYouParagraph(stringResource(R.string.for_you_automation_recovery))
    ForYouActionRow {
        val enable = stringResource(R.string.for_you_enable)
        val working = stringResource(R.string.for_you_action_processing)
        OkouActionButton(
            label = if (state.busy) working else enable,
            onClick = { model.act(card.id, ForYouAction.EnableAutomation) },
            enabled = !state.busy,
            layoutLabels = listOf(enable, working),
            retainDisabledFocus = state.busy,
        )
        OkouActionButton(
            label = stringResource(R.string.for_you_dismiss_reminder),
            onClick = { model.act(card.id, ForYouAction.DismissEvent) },
            enabled = !state.busy,
            treatment = OkouActionTreatment.Text,
        )
    }
}

@Composable
private fun ForYouActionRow(content: @Composable FlowRowScope.() -> Unit) {
    val spacing = Arrangement.spacedBy(8.dp)
    FlowRow(horizontalArrangement = spacing, verticalArrangement = spacing, content = content)
}

@Composable
private fun ForYouDirectionEditor(
    model: ForYouModel,
    state: ForYouState,
    composer: ChatComposerModel,
    attachmentPicker: ChatAttachmentPicker?,
    direction: ForYouDirection,
    modifier: Modifier,
    snackbar: SnackbarHostState,
    onOptionsFeedbackInOverlay: (Boolean) -> Unit,
    compact: Boolean,
    workflowOverlay: ComposerWorkflowOverlay,
    appBarHeight: Dp,
    openUploadedAttachment: ((ChatAttachmentReference) -> Unit)?,
    attachmentImages: InlineArtifactImages?,
) {
    val composerState by composer.uiState.collectAsStateWithLifecycle()
    val target = ComposerTarget(threadId = direction.chat?.id, suggestionId = direction.cardId)
    val entry = composerState.entry(target)
    val pending = entry.pending != null
    val destinationName =
        direction.chat?.title?.takeIf { it.isNotBlank() } ?: stringResource(UiR.string.composer_new)
    val horizontalInset = composerHorizontalInset(currentWindowSizeDp())
    val closeSize = 48.dp
    // The floating destination uses this row and the composer's top inset.
    val closeHeight =
        if (compact) maxOf(32.dp, composerDestinationHeadroom() - ChatComposerTopInset)
        else closeSize
    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = horizontalInset),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WithButtonFocusOutline(MaterialTheme.colorScheme.onSurface) {
                IconButton(
                    onClick = { model.closeDirection(direction.cardId) },
                    enabled = !state.busy,
                    modifier = Modifier.size(width = closeSize, height = closeHeight),
                ) {
                    Icon(
                        painterResource(UiR.drawable.okou_ic_close),
                        stringResource(R.string.for_you_hide_editor),
                    )
                }
            }
        }
        ChatComposerField(
            composer,
            target,
            modifier = Modifier.weight(1f, fill = false),
            sendAvailable =
                !state.busy &&
                    (!entry.text.isBlankWebDraft() || composerState.mentions(target).isNotEmpty()),
            attachmentPicker = attachmentPicker,
            openUploadedAttachment = openUploadedAttachment,
            attachmentImages = attachmentImages,
            workflowOverlay = workflowOverlay,
            appBarHeight = appBarHeight,
            conversationSnackbar = snackbar,
            onOptionsFeedbackInOverlay = onOptionsFeedbackInOverlay,
            inputLabel = R.string.for_you_note,
            focusOnOpen = true,
            editAvailable = !state.busy && !pending,
            submitInPlace = { model.act(direction.cardId, ForYouAction.SendDirection(it)) },
            compactForIme = compact,
            sendDestination =
                ComposerDestination(
                    destinationName,
                    if (direction.chat == null) R.drawable.ic_edit_square
                    else UiR.drawable.okou_ic_chat_bubble,
                    endInset = closeSize,
                ),
            hostDraftPreviewInRoute = true,
        )
    }
}

@Composable
private fun ForYouPager(
    model: ForYouModel,
    state: ForYouState,
    cardId: String,
) {
    val count = state.cards.orEmpty().size
    val position = state.position + 1
    val positionDescription = stringResource(R.string.for_you_position_description, position, count)
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().testTag("for_you_pager"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        HorizontalDivider(color = colors.outlineVariant)
        WithButtonFocusOutline(colors.onSurface) {
            Row(
                Modifier.widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = { model.browse(cardId, -1) },
                    enabled = position > 1 && !state.pagingLocked,
                ) {
                    Icon(
                        painterResource(R.drawable.ic_chevron_left),
                        stringResource(R.string.for_you_previous),
                    )
                }
                Box(
                    Modifier.weight(1f, fill = false).clearAndSetSemantics {
                        contentDescription = positionDescription
                    },
                ) {
                    Text(
                        stringResource(R.string.for_you_position, position, count),
                        Modifier.testTag("for_you_pager_position"),
                        color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.Center,
                    )
                }
                IconButton(
                    onClick = { model.browse(cardId, 1) },
                    enabled = position < count && !state.pagingLocked,
                ) {
                    Icon(
                        painterResource(UiR.drawable.okou_ic_chevron_right),
                        stringResource(R.string.for_you_next),
                    )
                }
            }
        }
    }
}

private data class FeedbackChoice(
    val kind: ForYouFeedbackRequestKind,
    val label: Int,
    val icon: Int,
)

private val feedbackChoices =
    listOf(
        FeedbackChoice(
            ForYouFeedbackRequestKind.ALREADY_DONE,
            R.string.for_you_feedback_done,
            R.drawable.ic_check_circle,
        ),
        FeedbackChoice(
            ForYouFeedbackRequestKind.NOT_PLANNED,
            R.string.for_you_feedback_not_planned,
            R.drawable.ic_block,
        ),
        FeedbackChoice(
            ForYouFeedbackRequestKind.LATER,
            R.string.for_you_later,
            UiR.drawable.okou_ic_schedule,
        ),
        FeedbackChoice(
            ForYouFeedbackRequestKind.LESS_LIKE_THIS,
            R.string.for_you_feedback_less,
            R.drawable.ic_thumb_down,
        ),
        FeedbackChoice(
            ForYouFeedbackRequestKind.DISMISSED,
            R.string.for_you_feedback_dismiss,
            UiR.drawable.okou_ic_close,
        ),
    )

@Composable
private fun ForYouFeedbackPanel(model: ForYouModel, state: ForYouState, cardId: String) {
    val snackbar = remember { SnackbarHostState() }
    val reasonColors =
        ListItemDefaults.colors(
            containerColor = Color.Transparent,
            disabledContainerColor = Color.Transparent,
        )
    ForYouFeedbackMessage(model, snackbar, state.notice?.takeIf { it.value.inPanel })
    val dismiss = { model.showFeedback(cardId, false) }
    SettingsSheet(
        title = stringResource(R.string.for_you_feedback_title),
        onDismiss = dismiss,
        pinActions = true,
        fullScreenInShortWindow = true,
        dismissible = !state.busy,
        feedback = SettingsSheetFeedback(snackbar),
        progress = {
            ContentReadProgress(R.string.for_you_action_processing, visible = state.busy)
        },
        actions = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                OkouActionButton(
                    label = stringResource(UiR.string.settings_cancel),
                    onClick = dismiss,
                    enabled = !state.busy,
                    treatment = OkouActionTreatment.Text,
                )
            }
        },
    ) {
        WithButtonFocusOutline(MaterialTheme.colorScheme.onSurface) {
            Column {
                feedbackChoices.forEach { choice ->
                    ListItem(
                        onClick = {
                            model.act(cardId, ForYouAction.Respond(choice.kind, inPanel = true))
                        },
                        enabled = !state.busy,
                        colors = reasonColors,
                        leadingContent = {
                            Icon(painterResource(choice.icon), contentDescription = null)
                        },
                        modifier = Modifier.fillMaxWidth().semantics { role = Role.Button },
                    ) {
                        Text(stringResource(choice.label))
                    }
                }
            }
        }
    }
}

@Composable
private fun ForYouFeedbackMessage(
    model: ForYouModel,
    host: SnackbarHostState,
    receipt: FeedbackReceipt<ForYouNotice>?,
) {
    val active = LocalDestinationInteractive.current && rememberDestinationActivated()
    if (receipt == null || !active) return
    val message = stringResource(receipt.value.message)
    LaunchedEffect(host, receipt, message) {
        if (receipt.value.isFailure) host.showFeedbackFailure(message)
        else host.showFeedbackResult(message)
        model.dismissNotice(receipt)
    }
}
