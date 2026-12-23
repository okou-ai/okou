package ai.okou.android.foryou

import ai.okou.android.FeedbackReceipt
import ai.okou.android.FeedbackSideInset
import ai.okou.android.GeistFontFamily
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LivePagerPage
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalPagerSettled
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.PaneFeedback
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.R
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.WorkspaceFeedbackTimeout
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.chat.ChatAttachmentPicker
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatComposerField
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerTopInset
import ai.okou.android.chat.ComposerDestination
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ComposerWorkflowOverlay
import ai.okou.android.chat.attachmentReferences
import ai.okou.android.chat.chatTime
import ai.okou.android.chat.composerDestinationHeadroom
import ai.okou.android.chat.isBlankWebDraft
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadErrorRow
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.designsystem.foundations.okouTitle3
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberReducedMotion
import ai.okou.android.rememberShortDateTime
import ai.okou.android.showFeedbackFailure
import ai.okou.android.showFeedbackResult
import ai.okou.android.state.ForYouFocusReturn
import ai.okou.android.state.RecentPageState
import ai.okou.android.state.rememberForYouFocusReturn
import android.os.SystemClock
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.util.lerp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.NumberFormat
import kotlin.math.roundToInt

internal val ForYouDirectionMinHeight = 144.dp

private data class CreditTap(val cardId: String, val position: Offset, val releasedAt: Long)

/** A second touch at the acknowledged reminder's action must not act on its successor. */
@Composable
private fun Modifier.guardAcknowledgementTap(state: ForYouState): Modifier {
    val card = state.current
    val revealedAt = remember(card?.id) { SystemClock.uptimeMillis() }
    var creditTap by remember { mutableStateOf<CreditTap?>(null) }
    return pointerInput(card?.id) {
        // The deck keeps the credit reminder until it is handled; only a settled one arms this.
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

/** What stands in the room between the header and the dock. */
private sealed interface ForYouPage {
    val key: Any

    data object Loading : ForYouPage {
        override val key: Any = "loading"
    }

    data object Failed : ForYouPage {
        override val key: Any = "failed"
    }

    data object Empty : ForYouPage {
        override val key: Any = "empty"
    }

    data class Front(val card: ForYouCard) : ForYouPage {
        override val key: Any
            get() = card.id
    }
}

/** What stands under the room: the dock, or its held place on a card without one. */
private enum class ForYouFoot {
    None,
    Space,
    Dock,
}

/**
 * The room's geometry, as iOS `ForYouView.cardRoom`: every card fills the room from just under the
 * header down to the deck's place above the dock, so the page keeps one composition whatever the
 * screen or the card's text. The card a direction is written for keeps only its heading, hanging
 * from the top above the input.
 */
private class ForYouRoom(height: Dp) {
    /**
     * The gap under the header. iOS leaves 24 pt under its own compact header; the taller Material
     * app bar keeps the card's top at the same place with 16 dp.
     */
    val top = OkouSpace.lg
    /** The height a card's content may take inside its insets. */
    val content =
        (maxOf(height - top - DeckFoot, height * MinimumRoomShare) -
                ForYouCardInset.top -
                ForYouCardInset.bottom)
            .coerceAtLeast(0.dp)
    /** The same for the card a direction is written for, above the open input. */
    val context =
        maxOf(
            height - top - ContextFoot - ForYouCardInset.top - ForYouCardInset.textBottom,
            OkouControl.minimumTarget,
        )
    /** The whole card, and so each layer of the deck under it. */
    val card = content + ForYouCardInset.top + ForYouCardInset.bottom
}

/** The room under a card, where the deck's layers peek out. */
private val DeckFoot = ForYouLayerDrop * ForYouLayerCount + OkouSpace.sm
/** The card a direction is written for has no layers under it, only the gap above the input. */
private val ContextFoot = OkouSpace.sm

/** However low the dock lies, a card may always take this much of the page. */
private const val MinimumRoomShare = 0.6f
/** A panel shorter than the room rests a little above its middle instead of sinking to its foot. */
private const val PanelBias = 0.4f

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
    scene: ForYouScene,
) {
    // Reading here keeps detail updates in this screen's recomposition scope.
    val state = stateInput.value
    val card = state.current
    val snackbar = remember { SnackbarHostState() }
    var feedbackInOptions by remember(model) { mutableStateOf(false) }
    WorkspaceFeedbackTimeout(snackbar)
    val inset = if (wide) OkouControl.pageInsetWide else OkouControl.pageInset
    val resumed = rememberDestinationResumed()
    val reduced = rememberReducedMotion()
    val input = LocalInputModeManager.current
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
    ForYouShown(model, card?.id, resumed)
    ForYouHaptics(state)
    val cardNotice = state.notice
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
    val dockFocus = remember { ForYouDockFocus() }
    var pendingOption by remember(card?.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(state.busy) { if (!state.busy) pendingOption = null }
    val direction = state.direction?.takeIf { card != null && it.cardId == card.id }
    // The input stays composed while it folds back into the dock.
    val written = direction ?: scene.closing
    val composing = remember(scene) { { scene.progress } }
    val inputSettled by remember(scene) { derivedStateOf { scene.progress == 1f } }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var voiceBusy by remember { mutableStateOf(false) }
    LaunchedEffect(direction == null) {
        if (direction == null && written != null) {
            focus.clearFocus()
            keyboard?.hide()
        }
    }
    val back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    // As iOS: beside the card an empty input folds back, one with words only lowers the keyboard.
    val collapse = {
        val composerState = composer.uiState.value
        val target = direction?.let {
            ComposerTarget(threadId = it.chat?.id, suggestionId = it.cardId)
        }
        if (target != null) {
            val entry = composerState.entry(target)
            val empty =
                entry.text.isBlankWebDraft() &&
                    entry.pending == null &&
                    composerState.mentions(target).isEmpty() &&
                    composerState.attachments(target).isEmpty()
            if (empty && !voiceBusy) model.closeDirection(target.suggestionId!!)
            else {
                focus.clearFocus()
                keyboard?.hide()
            }
        }
    }
    LiveDestinationBackHandler(enabled = direction != null && !state.busy) {
        direction?.let { model.closeDirection(it.cardId) }
    }
    Box(
        Modifier.fillMaxSize().forYouBodyGround(scene).guardAcknowledgementTap(state),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            val editorHeight =
                (maxHeight * .65f).coerceIn(minOf(ForYouDirectionMinHeight, maxHeight), maxHeight)
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                BoxWithConstraints(
                    Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    val room = ForYouRoom(maxHeight)
                    if (card != null) {
                        // The layers lie in the room whichever card is in front, and stay put
                        // while a handled card sinks away and the next one rises.
                        ForYouDeckLayers(
                            count = minOf(ForYouLayerCount, state.cards.orEmpty().size - 1),
                            composing = composing,
                            modifier =
                                Modifier.padding(top = room.top)
                                    .forYouReadableWidth(inset)
                                    .height(room.card),
                        )
                    }
                    ForYouPages(
                        state,
                        reduced,
                        wide,
                        room,
                        inset,
                        maxHeight,
                        retry = model::load,
                    ) { front, selected ->
                        cardPositions.Content(front.id) {
                            // Each card keeps its own focus return, so a handled card's return
                            // never lands on the next; the dock sets the front card's.
                            val focusReturn = rememberForYouFocusReturn()
                            if (selected) SideEffect { dockFocus.focusReturn = focusReturn }
                            ForYouCardBody(
                                model,
                                state,
                                front,
                                composer,
                                room,
                                inset,
                                selected,
                                active = selected && LocalDestinationInteractive.current,
                                focusReturn = focusReturn,
                                dockFocus = dockFocus,
                                pendingOption = pendingOption?.takeIf { state.busy },
                                composing = { scene.progressFor(front.id, direction) },
                                collapse = collapse.takeIf { selected && direction != null },
                                choose = { option ->
                                    if (!state.busy) pendingOption = option.id
                                    model.act(front.id, ForYouAction.Choose(option))
                                    if (!model.state.value.busy) pendingOption = null
                                },
                            )
                        }
                    }
                    if (!feedbackInOptions) {
                        // As iOS: what the page has to say floats under the header, over the
                        // scene, at the card's width, so the deck never moves and the card's
                        // directions are never covered.
                        Box(
                            Modifier.align(Alignment.TopCenter)
                                .padding(
                                    horizontal = (inset - FeedbackHostInset).coerceAtLeast(0.dp),
                                )
                                .widthIn(max = OkouControl.readableWidth + FeedbackHostInset * 2),
                        ) {
                            WorkspaceFeedbackHost(
                                snackbar,
                                Modifier.padding(top = OkouSpace.sm),
                                manageTimeout = false,
                            )
                        }
                    }
                }
                ForYouDockArea(
                    composing,
                    dock = {
                        val foot =
                            when {
                                card is ForYouCard.Suggestion -> ForYouFoot.Dock
                                card != null || (state.cards == null && !state.readFailed) ->
                                    ForYouFoot.Space
                                else -> ForYouFoot.None
                            }
                        if (direction == null || !inputSettled) {
                            ForYouFootArea(foot, reduced) { shown ->
                                when (shown) {
                                    ForYouFoot.Dock ->
                                        ForYouDock(
                                            enabled = !state.busy,
                                            openDirection = {
                                                val id = state.current?.id
                                                if (id != null && direction == null) {
                                                    dockFocus.focusReturn?.value =
                                                        ForYouFocusReturn.Direction.takeIf {
                                                            input.inputMode == InputMode.Keyboard
                                                        }
                                                    model.act(id, ForYouAction.OpenDirection)
                                                }
                                            },
                                            dismissOpen = state.feedbackOpen && direction == null,
                                            showDismiss = { show ->
                                                val id = state.current?.id
                                                if (id != null) {
                                                    if (show)
                                                        dockFocus.focusReturn?.value =
                                                            ForYouFocusReturn.Feedback.takeIf {
                                                                input.inputMode ==
                                                                    InputMode.Keyboard
                                                            }
                                                    model.showFeedback(id, show)
                                                }
                                            },
                                            respond = { kind ->
                                                state.current?.id?.let {
                                                    model.act(it, ForYouAction.Respond(kind))
                                                }
                                            },
                                            directionFocus = dockFocus.direction,
                                            dismissFocus = dockFocus.dismiss,
                                            modifier =
                                                Modifier.forYouReadableWidth(inset)
                                                    .padding(bottom = OkouSpace.sm),
                                        )
                                    ForYouFoot.Space ->
                                        ForYouDockSpace(Modifier.padding(bottom = OkouSpace.sm))
                                    ForYouFoot.None -> Spacer(Modifier.fillMaxWidth())
                                }
                            }
                        }
                    },
                ) {
                    if (written != null) {
                        editorState.Content(written.cardId) {
                            ForYouDirectionEditor(
                                model,
                                state,
                                composer,
                                attachmentPicker,
                                written,
                                open = direction != null,
                                inset = inset,
                                modifier = Modifier.heightIn(max = editorHeight),
                                snackbar = snackbar,
                                onOptionsFeedbackInOverlay = { feedbackInOptions = it },
                                onVoiceBusy = { voiceBusy = it },
                                compact = compactEditor,
                                workflowOverlay = workflowOverlay,
                                appBarHeight = appBarHeight,
                                openUploadedAttachment = openUploadedAttachment,
                                attachmentImages = attachmentImages,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The side inset `WorkspaceFeedbackHost` keeps around its surface, to line up with the card. */
private val FeedbackHostInset = FeedbackSideInset

/** The dock's controls, which the card returns keyboard focus to when a panel closes. */
private class ForYouDockFocus {
    val direction = FocusRequester()
    val dismiss = FocusRequester()
    /** The front card's focus return, set by the dock before it opens the editor or Dismiss. */
    var focusReturn: MutableState<ForYouFocusReturn?>? = null
}

/** A card is read once it stands in front of a resumed page. */
@Composable
private fun ForYouShown(model: ForYouModel, cardId: String?, resumed: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(cardId, resumed) {
        if (cardId == null || !resumed) return@LaunchedEffect
        withFrameNanos {}
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) model.shown(cardId)
    }
}

private class ActedCard(var id: String? = null)

/** A haptic marks what was committed, as on iOS: a card handled, or a failure. */
@Composable
private fun ForYouHaptics(state: ForYouState) {
    val haptics = LocalHapticFeedback.current
    val acted = remember { ActedCard() }
    val currentId = state.current?.id
    LaunchedEffect(state.busy) {
        if (state.busy) {
            acted.id = currentId
        } else {
            val id = acted.id
            acted.id = null
            if (id != null && state.cards.orEmpty().none { it.id == id })
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        }
    }
    val failure = state.notice?.takeIf { it.value.isFailure }
    LaunchedEffect(failure) {
        if (failure != null) haptics.performHapticFeedback(HapticFeedbackType.Reject)
    }
}

/**
 * The card in front, or the one panel that stands in for the cards. A handled card sinks away while
 * the next one rises out of the deck into its place; a panel rises into the card's place as the
 * last card leaves.
 */
@Composable
private fun ForYouPages(
    state: ForYouState,
    reduced: Boolean,
    wide: Boolean,
    room: ForYouRoom,
    inset: Dp,
    roomHeight: Dp,
    retry: () -> Unit,
    content: @Composable (card: ForYouCard, selected: Boolean) -> Unit,
) {
    val current = state.current
    val page =
        when {
            current != null -> ForYouPage.Front(current)
            state.readFailed -> ForYouPage.Failed
            state.cards != null -> ForYouPage.Empty
            else -> ForYouPage.Loading
        }
    val density = LocalDensity.current
    // The card that comes to the front after another one rises out of the deck; the first card,
    // and one that follows a panel, simply appear.
    val last = remember { ShownPage() }
    val rising =
        remember(page.key) {
            page.key.takeIf { page is ForYouPage.Front && last.front && last.key != page.key }
        }
    SideEffect {
        last.key = page.key
        last.front = page is ForYouPage.Front
    }
    AnimatedContent(
        targetState = page,
        modifier = Modifier.fillMaxSize(),
        contentKey = { it.key },
        contentAlignment = Alignment.TopCenter,
        transitionSpec = { forYouPageTransition(reduced, density) },
        label = "for-you-page",
    ) { shown ->
        val settled =
            transition.currentState == EnterExitState.Visible &&
                transition.targetState == EnterExitState.Visible
        when (shown) {
            is ForYouPage.Front -> {
                val live = state.cards?.firstOrNull { it.id == shown.card.id } ?: shown.card
                val selected = live.id == state.current?.id
                LivePagerPage(
                    active = selected,
                    settled = settled,
                    modifier =
                        Modifier.fillMaxSize().forYouCardRise(!reduced && shown.key == rising),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    content(live, selected)
                }
            }
            ForYouPage.Loading -> ForYouLoadingPage(state, room, inset)
            ForYouPage.Failed ->
                ForYouPanel(room, inset, roomHeight, onCard = true) {
                    OkouLoadErrorRow(
                        stringResource(R.string.for_you_read_failed),
                        Modifier.padding(
                            start = ForYouCardInset.side,
                            end = ForYouCardInset.side,
                            top = ForYouCardInset.top,
                            bottom = ForYouCardInset.bottom,
                        ),
                        onRetry = retry,
                    )
                }
            ForYouPage.Empty ->
                ForYouPanel(room, inset, roomHeight, onCard = false) {
                    ForYouCaughtUp(showsBack = !wide)
                }
        }
    }
}

private fun AnimatedContentTransitionScope<ForYouPage>.forYouPageTransition(
    reduced: Boolean,
    density: Density,
): ContentTransform {
    // As iOS under Reduce Motion, where the page's spring is off: the change is immediate.
    if (reduced) {
        return ContentTransform(
            EnterTransition.None,
            ExitTransition.None,
            sizeTransform = SizeTransform(clip = false) { _, _ -> snap() },
        )
    }
    val to = targetState
    val from = initialState
    return when {
        from is ForYouPage.Front && to is ForYouPage.Front -> {
            // The handled card is gone quickly, sinking to its foot as it fades (ease-out over
            // 140 ms), in front of the next one, which rises out of the deck (`forYouCardRise`).
            val sink = tween<Float>(CardExitMillis, easing = OkouMotion.pressEasing)
            ContentTransform(
                EnterTransition.None,
                fadeOut(sink) +
                    scaleOut(
                        sink,
                        targetScale = 0.94f,
                        transformOrigin = TransformOrigin(0.5f, 1f),
                    ),
                targetContentZIndex = -1f,
                sizeTransform = SizeTransform(clip = false),
            )
        }
        to is ForYouPage.Failed || to is ForYouPage.Empty -> {
            // A panel takes over by rising 24 dp into the card's place from 96 %.
            val rise = with(density) { OkouSpace.xxl.roundToPx() }
            ContentTransform(
                fadeIn(forYouDockSpring()) +
                    slideInVertically(forYouDockSpring(IntOffset.VisibilityThreshold)) { rise } +
                    scaleIn(forYouDockSpring(), initialScale = 0.96f),
                fadeOut(forYouDockSpring()),
                sizeTransform = SizeTransform(clip = false),
            )
        }
        else ->
            ContentTransform(
                fadeIn(forYouDockSpring()),
                fadeOut(forYouDockSpring()),
                sizeTransform = SizeTransform(clip = false),
            )
    }
}

/** iOS `ForYouView.exitDuration`. */
private const val CardExitMillis = 140
/** The share of its rise after which a card is solid, as iOS `ForYouCardRise.solid`. */
private const val CardSolidShare = 0.3f

/** The page last shown, read when the next one arrives. */
private class ShownPage(var key: Any? = null, var front: Boolean = false)

/**
 * A card rising out of the deck into the front, as iOS `ForYouCardRise`: from where the deck's
 * first layer lies, a little lower and narrower, turning solid early in its rise, on the page's
 * spring.
 */
@Composable
private fun Modifier.forYouCardRise(rises: Boolean): Modifier {
    val progress = remember { Animatable(if (rises) 0f else 1f) }
    LaunchedEffect(progress) { progress.animateTo(1f, forYouDockSpring()) }
    val drop = with(LocalDensity.current) { ForYouLayerDrop.toPx() }
    return graphicsLayer {
        val remaining = 1f - progress.value
        translationY = remaining * drop
        scaleX = 1f - remaining * ForYouLayerInset
        transformOrigin = TransformOrigin(0.5f, 1f)
        alpha = (progress.value / CardSolidShare).coerceIn(0f, 1f)
    }
}

/**
 * The dock area under the room. As iOS, the dock comes and goes 16 dp below its place as it fades,
 * on the page's spring.
 */
@Composable
private fun ForYouFootArea(
    foot: ForYouFoot,
    reduced: Boolean,
    content: @Composable (ForYouFoot) -> Unit,
) {
    val sink = with(LocalDensity.current) { OkouSpace.lg.roundToPx() }
    AnimatedContent(
        targetState = foot,
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.BottomCenter,
        transitionSpec = {
            if (reduced) {
                ContentTransform(
                    EnterTransition.None,
                    ExitTransition.None,
                    sizeTransform = SizeTransform(clip = false) { _, _ -> snap() },
                )
            } else {
                val offset = forYouDockSpring(IntOffset.VisibilityThreshold)
                ContentTransform(
                    fadeIn(forYouDockSpring()) +
                        if (targetState == ForYouFoot.Dock) slideInVertically(offset) { sink }
                        else EnterTransition.None,
                    fadeOut(forYouDockSpring()) +
                        if (initialState == ForYouFoot.Dock) slideOutVertically(offset) { sink }
                        else ExitTransition.None,
                    sizeTransform =
                        SizeTransform(clip = false) { _, _ ->
                            forYouDockSpring(IntSize.VisibilityThreshold)
                        },
                )
            }
        },
        label = "for-you-dock",
    ) {
        // The transition asks its content to fill the page; the dock keeps the card's width.
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) { content(it) }
    }
}

/**
 * The dock and the direction input in one place. The input opens out of the dock's pill: it starts
 * at about the pill's size where the pill sits, at the dock's leading edge, and grows to its own
 * size as it fades in and the dock fades out. The area's height moves with it, so the card above
 * shrinks by exactly what the input takes, and closing runs back the same way.
 */
@Composable
private fun ForYouDockArea(
    composing: () -> Float,
    dock: @Composable () -> Unit,
    input: @Composable () -> Unit,
) {
    Layout(contents = listOf(dock, input), modifier = Modifier.fillMaxWidth()) {
        (dockMeasurables, inputMeasurables),
        constraints ->
        val progress = composing()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val resting = dockMeasurables.map { it.measure(loose) }
        val open = inputMeasurables.map { it.measure(loose) }
        val restHeight = resting.maxOfOrNull { it.height } ?: 0
        val openHeight = open.maxOfOrNull { it.height } ?: restHeight
        val height =
            if (open.isEmpty()) restHeight
            else if (resting.isEmpty()) openHeight else lerp(restHeight, openHeight, progress)
        layout(constraints.maxWidth, height) {
            for (placeable in resting) {
                placeable.placeRelativeWithLayer(
                    (constraints.maxWidth - placeable.width) / 2,
                    height - placeable.height,
                ) {
                    alpha = if (open.isEmpty()) 1f else 1f - progress
                }
            }
            for (placeable in open) {
                placeable.placeRelativeWithLayer(
                    (constraints.maxWidth - placeable.width) / 2,
                    height - placeable.height,
                ) {
                    scaleX = lerp(0.72f, 1f, progress)
                    scaleY = lerp(0.32f, 1f, progress)
                    transformOrigin = TransformOrigin(0f, 1f)
                    alpha = progress
                }
            }
        }
    }
}

/** The first load draws a card's outline in skeleton grey, exactly where the card will stand. */
@Composable
private fun ForYouLoadingPage(state: ForYouState, room: ForYouRoom, inset: Dp) {
    if (!rememberContentReadSkeleton(state.initialReadStartedAt)) return
    val label = stringResource(R.string.for_you_loading)
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = room.top),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ForYouCardSurface(
            Modifier.forYouReadableWidth(inset).semantics { contentDescription = label },
        ) {
            ForYouLoadingCard(room.content)
        }
    }
}

/** Places a panel shorter than the room a little above the room's middle. */
private object ForYouPanelArrangement : Arrangement.Vertical {
    override fun Density.arrange(totalSize: Int, sizes: IntArray, outPositions: IntArray) {
        var y = ((totalSize - sizes.sum()).coerceAtLeast(0) * PanelBias).roundToInt()
        sizes.forEachIndexed { index, size ->
            outPositions[index] = y
            y += size
        }
    }
}

/**
 * A standalone panel: the load failure on the card, or the caught-up rest, which stands on the
 * ground itself because no card is left to handle. Off the card it keeps the card's insets.
 */
@Composable
private fun ForYouPanel(
    room: ForYouRoom,
    inset: Dp,
    roomHeight: Dp,
    onCard: Boolean,
    content: @Composable () -> Unit,
) {
    Column(
        Modifier.fillMaxSize()
            .verticalScroll(rememberScrollState())
            .heightIn(min = roomHeight)
            .padding(top = room.top, bottom = OkouSpace.sm),
        verticalArrangement = ForYouPanelArrangement,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ForYouCardSurface(Modifier.forYouReadableWidth(inset), onCard = onCard) { content() }
    }
}

/**
 * Every card is settled, as iOS `ForYouCaughtUp`: the rest picture (`104 dp` tall), a Title 3 line,
 * one Subheadline line in the muted grey, and the way back to the chats, `12 dp` apart and centred
 * on the bare ground.
 */
@Composable
private fun ForYouCaughtUp(showsBack: Boolean) {
    val back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth()
            .padding(
                start = ForYouCardInset.side,
                end = ForYouCardInset.side,
                top = ForYouCardInset.top,
                bottom = ForYouCardInset.bottom,
            ),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            painterResource(R.drawable.for_you_rest),
            contentDescription = null,
            modifier = Modifier.height(CaughtUpPictureHeight),
            contentScale = ContentScale.Fit,
        )
        Text(
            stringResource(R.string.for_you_empty),
            Modifier.semantics { heading() },
            color = colors.onSurface,
            style = okouTitle3(GeistFontFamily),
            textAlign = TextAlign.Center,
        )
        Text(
            stringResource(R.string.for_you_empty_detail),
            color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        if (showsBack && back != null) {
            // The page's own Back: the same step as the app bar's back arrow.
            OkouActionButton(
                label = stringResource(R.string.for_you_back_to_chats),
                onClick = { back.onBackPressed() },
                modifier = Modifier.padding(top = OkouSpace.xs),
                treatment = OkouActionTreatment.Outline,
            )
        }
    }
}

/** iOS `ForYouCaughtUp`'s picture height. */
private val CaughtUpPictureHeight = 104.dp

/** A card's title: the page's subject, read as a heading and announced as cards change. */
@Composable
private fun ForYouTitle(
    title: String,
    focus: FocusRequester,
    active: Boolean,
    style: TextStyle,
) {
    Text(
        title,
        Modifier.focusRequester(focus)
            .focusable(enabled = active)
            .testTag("for_you_card_title")
            .semantics {
                heading()
                liveRegion = LiveRegionMode.Polite
            },
        color = MaterialTheme.colorScheme.onSurface,
        style = style,
    )
}

@Composable
private fun ForYouCardBody(
    model: ForYouModel,
    state: ForYouState,
    card: ForYouCard,
    composer: ChatComposerModel,
    room: ForYouRoom,
    inset: Dp,
    selected: Boolean,
    active: Boolean,
    focusReturn: MutableState<ForYouFocusReturn?>,
    dockFocus: ForYouDockFocus,
    pendingOption: String?,
    composing: () -> Float,
    collapse: (() -> Unit)?,
    choose: (ForYouOption) -> Unit,
) {
    val slide = rememberScrollState()
    val titleFocus = remember { FocusRequester() }
    val sourceFocus = remember { FocusRequester() }
    val input = LocalInputModeManager.current
    val keyboard = input.inputMode == InputMode.Keyboard
    val direction = state.direction?.cardId == card.id
    val sourceId =
        (card as? ForYouCard.Suggestion)?.source?.takeUnless { it in state.unavailableSources }
    val returningSource =
        focusReturn.value == ForYouFocusReturn.Source && !state.busy && state.openChat == null
    if (selected) {
        val settled = LocalPagerSettled.current
        LaunchedWhenInteractive(card.id, enabled = settled) {
            if (focusReturn.value == null) {
                withFrameNanos {}
                if (keyboard && !direction && slide.value == 0) titleFocus.requestFocus()
            }
        }
        if (returningSource) {
            LaunchedWhenInteractive(card.id, enabled = settled) {
                withFrameNanos {}
                if (keyboard && !direction) {
                    if (sourceId != null) sourceFocus.requestFocus()
                    else if (slide.value == 0) titleFocus.requestFocus()
                }
                focusReturn.value = null
            }
        }
        LaunchedWhenInteractive(
            state.feedbackOpen,
            state.busy,
            focusReturn.value,
            enabled = settled,
        ) {
            if (
                !state.feedbackOpen &&
                    !state.busy &&
                    focusReturn.value == ForYouFocusReturn.Feedback
            ) {
                withFrameNanos {}
                if (input.inputMode == InputMode.Keyboard) dockFocus.dismiss.requestFocus()
                focusReturn.value = null
            }
        }
        LaunchedWhenInteractive(direction, state.busy, focusReturn.value, enabled = settled) {
            if (!direction && !state.busy && focusReturn.value == ForYouFocusReturn.Direction) {
                withFrameNanos {}
                if (input.inputMode == InputMode.Keyboard) dockFocus.direction.requestFocus()
                focusReturn.value = null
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
            is ForYouCard.Automation -> stringResource(R.string.for_you_automation_paused)
        }
    // A card is a reading surface: a Title 3 title over Body text, Subheadline for the rest.
    val title3 = okouTitle3(GeistFontFamily)
    Column(
        Modifier.fillMaxSize()
            .tapOutside(collapse)
            .verticalScroll(rememberScrollState())
            .layout { measurable, constraints ->
                val foot = lerp(DeckFoot, ContextFoot, composing()).roundToPx()
                val placeable = measurable.measure(constraints.offset(vertical = -foot))
                layout(placeable.width, placeable.height + foot) { placeable.place(0, 0) }
            }
            .padding(top = room.top),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ForYouCardSurface(Modifier.forYouReadableWidth(inset).tapInside(collapse != null)) {
            when (card) {
                is ForYouCard.Suggestion ->
                    ForYouCardLayout(
                        height = room.content,
                        spacing = OkouSpace.xl,
                        scroll = slide,
                        contextHeight = room.context,
                        composing = composing,
                        heading = {
                            val showsSource by
                                remember(composing) { derivedStateOf { composing() < 1f } }
                            if (sourceId != null && showsSource) {
                                val sourceTitle = state.sourceTitles[sourceId]
                                ForYouSourceChip(
                                    title = sourceTitle ?: stringResource(R.string.for_you_source),
                                    description =
                                        if (sourceTitle == null) {
                                            stringResource(R.string.for_you_source)
                                        } else {
                                            stringResource(
                                                R.string.for_you_source_named,
                                                sourceTitle,
                                            )
                                        },
                                    enabled = !state.busy,
                                    onClick = {
                                        if (!direction) {
                                            focusReturn.value =
                                                ForYouFocusReturn.Source.takeIf { keyboard }
                                            model.act(card.id, ForYouAction.Source(sourceId))
                                        }
                                    },
                                    modifier =
                                        Modifier.leavesWith(composing)
                                            .padding(bottom = OkouSpace.xs + OkouSpace.sm)
                                            .focusRequester(sourceFocus),
                                )
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
                                ForYouTitle(title, titleFocus, active, title3)
                                if (card.content.rationale.isNotEmpty()) {
                                    ForYouParagraph(card.content.rationale)
                                }
                            }
                        },
                        actions = {
                            SuggestionDirections(state, card, composer, pendingOption) { option ->
                                if (!direction) choose(option)
                            }
                        },
                    )
                is ForYouCard.CreditExpiry -> {
                    val locale = LocalConfiguration.current.locales[0]
                    val balance =
                        NumberFormat.getIntegerInstance(locale)
                            .format(card.content.remainingCredits)
                    val deadline = rememberShortDateTime(chatTime(card.content.creditExpiresAt))
                    ForYouCardLayout(
                        height = room.content,
                        spacing = OkouSpace.lg,
                        scroll = slide,
                        heading = {
                            Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.md)) {
                                ForYouTitle(
                                    title,
                                    titleFocus,
                                    active,
                                    MaterialTheme.typography.titleLarge,
                                )
                                ForYouParagraph(
                                    stringResource(
                                        R.string.for_you_credit_expiry_balance,
                                        balance,
                                        deadline,
                                    ),
                                )
                            }
                        },
                        actions = {
                            OkouActionButton(
                                label = stringResource(R.string.for_you_credit_expiry_acknowledge),
                                onClick = { model.act(card.id, ForYouAction.DismissEvent) },
                                enabled = !state.busy,
                                treatment = OkouActionTreatment.Outline,
                                leadingIcon = {
                                    Icon(
                                        painterResource(UiR.drawable.okou_ic_circle_check),
                                        null,
                                        Modifier.size(OkouIconSize.inline),
                                    )
                                },
                            )
                        },
                    )
                }
                is ForYouCard.Automation ->
                    ForYouCardLayout(
                        height = room.content,
                        spacing = OkouSpace.lg,
                        scroll = slide,
                        heading = {
                            Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.md)) {
                                ForYouSystemChip()
                                ForYouTitle(title, titleFocus, active, title3)
                                AutomationDetails(card)
                            }
                        },
                        actions = { AutomationActions(model, state, card) },
                    )
            }
        }
    }
}

/** A tap that lands beside the card, while a direction is written. */
@Composable
private fun Modifier.tapOutside(action: (() -> Unit)?): Modifier {
    val latest by rememberUpdatedState(action)
    return if (action == null) this
    else pointerInput(Unit) { detectTapGestures { latest?.invoke() } }
}

/** Keeps a tap on the card from counting as one beside it; the card still scrolls. */
private fun Modifier.tapInside(enabled: Boolean): Modifier =
    if (!enabled) this else pointerInput(Unit) { detectTapGestures {} }

@Composable
private fun ForYouParagraph(text: String, style: TextStyle = MaterialTheme.typography.bodyLarge) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = style)
}

/**
 * Each direction is its label and description, as the web draws its options, with no line saying
 * whether it sends now or drafts in a chat; TalkBack hears where it goes as the click label.
 */
@Composable
private fun SuggestionDirections(
    state: ForYouState,
    card: ForYouCard.Suggestion,
    composer: ChatComposerModel,
    pendingOption: String?,
    choose: (ForYouOption) -> Unit,
) {
    val composerState by composer.uiState.collectAsStateWithLifecycle()
    val attempt = composerState.entry(ComposerTarget(suggestionId = card.id))
    Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
        for (option in card.content.options) {
            if (
                option.threadId in state.unavailableSources && attempt.suggestionOption != option.id
            )
                continue
            val sends = option.threadId == null
            ForYouOptionButton(
                label = option.label,
                description = option.description,
                sends = sends,
                pending = pendingOption == option.id,
                enabled = !state.busy,
                clickLabel =
                    stringResource(
                        if (sends) R.string.for_you_new_option else R.string.for_you_draft_option,
                    ),
                onClick = { choose(option) },
            )
        }
    }
}

/**
 * Why the automation stopped, which one it is and what happens next, as iOS `ForYouAutomationView`:
 * the reason in Body, the automation itself on a bordered card surface (its name in Body medium
 * over its description in Subheadline, `16 × 12` padding, `14 dp` corners), and when it stopped and
 * whether it recovers by itself as one quiet Subheadline note.
 */
@Composable
private fun AutomationDetails(card: ForYouCard.Automation) {
    val event = card.content
    val okou = LocalOkouColors.current
    val colors = MaterialTheme.colorScheme
    ForYouParagraph(
        pluralStringResource(
            R.plurals.for_you_automation_failures,
            event.consecutiveFailures,
            event.consecutiveFailures,
        ),
    )
    val shape = RoundedCornerShape(OkouRadius.control)
    Column(
        Modifier.fillMaxWidth()
            .background(okou.tokens.card, shape)
            .border(OkouSpace.hairline, okou.tokens.border, shape)
            .padding(horizontal = OkouSpace.lg, vertical = OkouSpace.md),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.two),
    ) {
        Text(
            event.automationName,
            color = colors.onSurface,
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
        )
        event.automationDescription
            ?.takeIf { it.isNotBlank() }
            ?.let { ForYouParagraph(it, MaterialTheme.typography.bodyMedium) }
    }
    // An unreadable date leaves its line out rather than failing the card.
    val pausedAt = event.disabledAt?.let { runCatching { chatTime(it) }.getOrNull() }
    if (event.recoveryScheduled || pausedAt != null) {
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.two)) {
            val note = MaterialTheme.typography.bodyMedium
            if (event.recoveryScheduled) {
                ForYouParagraph(stringResource(R.string.for_you_automation_recovery), note)
            }
            if (pausedAt != null) {
                ForYouParagraph(
                    stringResource(
                        R.string.for_you_automation_paused_on,
                        rememberShortDateTime(pausedAt),
                    ),
                    note,
                )
            }
        }
    }
}

/** A card's actions are compact, side by side at their own width; Enable is its one commitment. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AutomationActions(model: ForYouModel, state: ForYouState, card: ForYouCard.Automation) {
    var chosen by remember(card.id) { mutableStateOf<ForYouAction?>(null) }
    val choose = { action: ForYouAction ->
        chosen = action
        model.act(card.id, action)
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        OkouActionButton(
            label = stringResource(R.string.for_you_enable),
            onClick = { choose(ForYouAction.EnableAutomation) },
            enabled = !state.busy,
            pending = state.busy && chosen == ForYouAction.EnableAutomation,
        )
        OkouActionButton(
            label = stringResource(R.string.for_you_dismiss),
            onClick = { choose(ForYouAction.DismissEvent) },
            enabled = !state.busy,
            pending = state.busy && chosen == ForYouAction.DismissEvent,
            treatment = OkouActionTreatment.Outline,
        )
    }
}

/**
 * The member's own direction, as iOS `ForYouDirectionComposer`: the suggestion's files it will be
 * sent with, then the composer. Only a direction for an existing chat says where it goes. While it
 * folds back into the dock ([open] is false) it takes no input.
 */
@Composable
private fun ForYouDirectionEditor(
    model: ForYouModel,
    state: ForYouState,
    composer: ChatComposerModel,
    attachmentPicker: ChatAttachmentPicker?,
    direction: ForYouDirection,
    open: Boolean,
    inset: Dp,
    modifier: Modifier,
    snackbar: SnackbarHostState,
    onOptionsFeedbackInOverlay: (Boolean) -> Unit,
    onVoiceBusy: (Boolean) -> Unit,
    compact: Boolean,
    workflowOverlay: ComposerWorkflowOverlay,
    appBarHeight: Dp,
    openUploadedAttachment: ((ChatAttachmentReference) -> Unit)?,
    attachmentImages: InlineArtifactImages?,
) {
    val composerState by composer.uiState.collectAsStateWithLifecycle()
    val chat = direction.chat
    val target = ComposerTarget(threadId = chat?.id, suggestionId = direction.cardId)
    val entry = composerState.entry(target)
    val pending = entry.pending != null
    val card = state.cards?.firstOrNull { it.id == direction.cardId } as? ForYouCard.Suggestion
    val files =
        remember(card) { card?.content?.customOption?.draft?.attachmentReferences().orEmpty() }
    Column(
        modifier
            .widthIn(max = OkouControl.readableWidth + inset * 2)
            .then(if (open) Modifier else Modifier.clearAndSetSemantics {}),
    ) {
        if (files.isNotEmpty() && !compact) {
            Column(
                Modifier.padding(start = inset, end = inset, bottom = OkouSpace.xs),
                verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
            ) {
                for (file in files) ForYouFileNote(file.filename)
            }
        }
        ChatComposerField(
            composer,
            target,
            modifier =
                Modifier.weight(1f, fill = false)
                    .padding(
                        // The chip floats above the input's own top inset.
                        top =
                            if (chat == null) 0.dp
                            else composerDestinationHeadroom() - ChatComposerTopInset,
                    ),
            sendAvailable =
                open &&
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
            focusOnOpen = open,
            editAvailable = open && !state.busy && !pending,
            submitInPlace = { model.act(direction.cardId, ForYouAction.SendDirection(it)) },
            compactForIme = compact,
            sendDestination =
                chat?.let {
                    ComposerDestination(
                        it.title?.takeIf(String::isNotBlank)
                            ?: stringResource(UiR.string.composer_new),
                        UiR.drawable.okou_ic_chat_bubble,
                    )
                },
            hostDraftPreviewInRoute = true,
            horizontalInset = inset,
            onVoiceBusy = onVoiceBusy,
        )
    }
}

/** A file the suggestion itself brings; it goes along with the direction and cannot be removed. */
@Composable
private fun ForYouFileNote(name: String) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.six),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(UiR.drawable.okou_ic_paperclip),
            contentDescription = null,
            modifier = Modifier.size(OkouIconSize.inline),
            tint = muted,
        )
        Text(
            name,
            color = muted,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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
