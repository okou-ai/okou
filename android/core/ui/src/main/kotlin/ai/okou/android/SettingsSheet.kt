package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.listsandrows.OkouSectionNote
import ai.okou.android.designsystem.components.navigationandsearch.OkouNavigationBackButton
import ai.okou.android.designsystem.components.navigationandsearch.OkouSheetDefaults
import ai.okou.android.designsystem.components.navigationandsearch.OkouSheetTitle
import ai.okou.android.designsystem.components.navigationandsearch.OkouTopAppBarDefaults
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.launch

private const val SettingsSheetCompactDistanceDp = 20
private const val SettingsSheetCompactExitMillis = 72

val SettingsSheetSidePadding = 16.dp

/** The title row to the content under it. */
private val SettingsSheetHeaderGap = 8.dp

/** Back's 20 dp arrow is centred in a 48 dp target; this puts the arrow on the title's edge. */
private val SettingsSheetBackInset =
    OkouSheetDefaults.TitleInset - (OkouControl.minimumTarget - OkouIconSize.standard) / 2

enum class SettingsSheetScroll {
    Panel,
    Body,
    None,
}

enum class SettingsSheetFeedbackPlacement {
    Body,
    BodyOverlay,
    OutsidePanel,
}

data class SettingsSheetFeedback(
    val state: SnackbarHostState,
    val placement: SettingsSheetFeedbackPlacement = SettingsSheetFeedbackPlacement.Body,
    val modifier: Modifier = Modifier,
    val manageTimeout: Boolean = true,
)

private data class SettingsSheetPage<P : Any>(
    val page: P,
    val key: Any,
    val depth: Int,
    val title: String,
    val hasBack: Boolean,
    val scrollHeader: Boolean,
    val viewport: IntSize,
) {
    val pageId = key to depth
}

private fun settingsSheetShouldAnimate(
    from: SettingsSheetPage<*>,
    to: SettingsSheetPage<*>,
): Boolean =
    from.depth != to.depth && !from.scrollHeader && !to.scrollHeader && from.viewport == to.viewport

private class SettingsSheetPages<P : Any>(
    page: State<SettingsSheetPage<P>>,
    val transition: Transition<SettingsSheetPage<P>>,
    distancePx: Int,
) {
    val current by page
    val animating: Boolean
        get() =
            transition.currentState.pageId != transition.targetState.pageId || transition.isRunning

    // AnimatedContent asks for the transform separately for each entry and its container.
    private val push = settingsSheetCompactTransform(distancePx)
    private val pop = settingsSheetCompactTransform(-distancePx)

    fun transform(segment: Transition.Segment<SettingsSheetPage<P>>): ContentTransform =
        if (segment.targetState.depth >= segment.initialState.depth) push else pop
}

@Composable
private fun <P : Any> rememberSettingsSheetPages(
    page: SettingsSheetPage<P>,
): SettingsSheetPages<P> {
    val animate = LocalDestinationInteractive.current && !rememberReducedMotion()
    val state = remember { SeekableTransitionState(page) }
    val transition = rememberTransition(state, label = "Settings sheet page")
    val latestPage = rememberUpdatedState(page)
    LaunchedEffect(page.pageId, page.hasBack, page.scrollHeader, page.viewport, animate) {
        val target = latestPage.value
        val current = state.targetState
        if (current.pageId == target.pageId) {
            if (
                (!animate ||
                    current.hasBack != target.hasBack ||
                    current.scrollHeader != target.scrollHeader ||
                    current.viewport != target.viewport) && state.currentState != target
            ) {
                state.snapTo(target)
            }
            return@LaunchedEffect
        }
        if (animate && settingsSheetShouldAnimate(current, target)) {
            state.animateTo(
                target,
                animationSpec = tween(OkouMotion.chromeMillis, easing = LinearEasing),
            )
        } else {
            state.snapTo(target)
        }
    }
    val distance = with(LocalDensity.current) { SettingsSheetCompactDistanceDp.dp.roundToPx() }
    val offset = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -distance else distance
    return remember(transition, offset) { SettingsSheetPages(latestPage, transition, offset) }
}

@Composable
private fun <P : Any> SettingsSheetPages<P>.AnimatedPage(
    modifier: Modifier,
    content: @Composable (SettingsSheetPage<P>, Boolean) -> Unit,
) {
    val latestPages by rememberUpdatedState(this)
    val latestContent by rememberUpdatedState(content)
    transition.AnimatedContent(
        modifier = modifier,
        transitionSpec = { latestPages.transform(this) },
        contentKey = { it.pageId },
    ) { entry ->
        val page = latestPages.current
        val active = entry.pageId == page.pageId
        val displayed = retainLivePageContent(active, if (active) page else entry)
        latestContent(displayed, active)
    }
}

private fun settingsSheetCompactTransform(offset: Int): ContentTransform {
    val sizeTransform = SizeTransform(clip = false) { _, _ -> snap() }
    val enterDuration = OkouMotion.chromeMillis - SettingsSheetCompactExitMillis
    return ContentTransform(
        targetContentEnter =
            slideInHorizontally(
                animationSpec = tween(OkouMotion.chromeMillis, easing = OkouMotion.standard),
            ) {
                offset
            } +
                fadeIn(
                    animationSpec =
                        tween(
                            durationMillis = enterDuration,
                            delayMillis = SettingsSheetCompactExitMillis,
                            easing = OkouMotion.decelerate,
                        ),
                ),
        initialContentExit =
            slideOutHorizontally(
                animationSpec = tween(OkouMotion.chromeMillis, easing = OkouMotion.standard),
            ) {
                -offset
            } +
                fadeOut(
                    animationSpec =
                        tween(
                            durationMillis = SettingsSheetCompactExitMillis,
                            easing = OkouMotion.accelerate,
                        ),
                ),
        sizeTransform = sizeTransform,
    )
}

private data class SheetNoticeSize(val notice: SnackbarData, val height: Int)

private class SheetNoticeCache {
    var measured: SheetNoticeSize? = null
}

private val LocalSettingsSheetBodyHeight = compositionLocalOf { 0.dp }
private val LocalSettingsSheetSnackbarClearance = compositionLocalOf { 0.dp }

@Composable fun currentSettingsSheetBodyHeight(): Dp = LocalSettingsSheetBodyHeight.current

@Composable
fun currentSettingsSheetSnackbarClearance(): Dp = LocalSettingsSheetSnackbarClearance.current

@Composable
fun SettingsSheet(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    actions: (@Composable () -> Unit)? = null,
    pinActions: Boolean = false,
    titleMaxLines: Int = Int.MAX_VALUE,
    progress: (@Composable () -> Unit)? = null,
    actionSpacing: Dp = 8.dp,
    scroll: SettingsSheetScroll = SettingsSheetScroll.Body,
    retainedScroll: ScrollState? = null,
    contentKey: Any = title,
    animateSize: Boolean = false,
    centerCompactContent: Boolean = false,
    dismissible: Boolean = true,
    fullScreenInShortWindow: Boolean = true,
    keyboardReadingBody: Boolean = false,
    compactActionHeight: ((width: Dp) -> Dp)? = null,
    actionStatusHeight: Dp = 0.dp,
    showBack: Boolean = false,
    onBack: (() -> Unit)? = null,
    backFocus: FocusRequester? = null,
    titleFocus: FocusRequester? = null,
    confirmDismiss: (() -> Boolean)? = null,
    feedback: SettingsSheetFeedback? = null,
    alwaysFullScreen: Boolean = false,
    secure: Boolean = false,
    contentHandlesHorizontalPadding: Boolean = false,
    containerColor: Color = OkouSheetDefaults.containerColor,
    content: @Composable ColumnScope.() -> Unit,
) {
    SettingsSheet(
        page = contentKey,
        pageDepth = { null },
        title = title,
        onDismiss = onDismiss,
        modifier = modifier,
        actions = actions,
        pinActions = pinActions,
        titleMaxLines = titleMaxLines,
        progress = progress,
        actionSpacing = actionSpacing,
        pageScroll = { scroll },
        pageRetainedScroll = { retainedScroll },
        animateSize = animateSize,
        pageCenterCompactContent = { centerCompactContent },
        dismissible = dismissible,
        fullScreenInShortWindow = fullScreenInShortWindow,
        keyboardReadingBody = keyboardReadingBody,
        compactActionHeight = compactActionHeight,
        actionStatusHeight = actionStatusHeight,
        showBack = showBack,
        onBack = onBack,
        backFocus = backFocus,
        titleFocus = titleFocus,
        confirmDismiss = confirmDismiss,
        feedback = feedback,
        alwaysFullScreen = alwaysFullScreen,
        secure = secure,
        contentHandlesHorizontalPadding = contentHandlesHorizontalPadding,
        containerColor = containerColor,
    ) {
        content()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun <P : Any> SettingsSheet(
    page: P,
    pageDepth: (P) -> Int?,
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    pageKey: (P) -> Any = { it },
    actions: (@Composable () -> Unit)? = null,
    pinActions: Boolean = false,
    titleMaxLines: Int = Int.MAX_VALUE,
    progress: (@Composable () -> Unit)? = null,
    actionSpacing: Dp = 8.dp,
    pageScroll: (P) -> SettingsSheetScroll = { SettingsSheetScroll.Body },
    pageRetainedScroll: (P) -> ScrollState? = { null },
    animateSize: Boolean = false,
    pageCenterCompactContent: (P) -> Boolean = { false },
    dismissible: Boolean = true,
    fullScreenInShortWindow: Boolean = true,
    keyboardReadingBody: Boolean = false,
    compactActionHeight: ((width: Dp) -> Dp)? = null,
    actionStatusHeight: Dp = 0.dp,
    showBack: Boolean = false,
    onBack: (() -> Unit)? = null,
    backFocus: FocusRequester? = null,
    titleFocus: FocusRequester? = null,
    confirmDismiss: (() -> Boolean)? = null,
    feedback: SettingsSheetFeedback? = null,
    alwaysFullScreen: Boolean = false,
    secure: Boolean = false,
    contentHandlesHorizontalPadding: Boolean = false,
    containerColor: Color = OkouSheetDefaults.containerColor,
    confirmBack: (() -> Boolean)? = confirmDismiss,
    content: @Composable ColumnScope.(P) -> Unit,
) {
    // A popup host can stay unmounted until its first message arrives.
    if (feedback != null)
        LocalWorkspaceFeedbackRequest.current?.Observe(feedback.state, WorkspaceFeedbackLayer.Sheet)
    val contentKey = pageKey(page)
    val navigationDepth = pageDepth(page)
    val scroll = pageScroll(page)
    val retainedScroll = pageRetainedScroll(page)
    val window = currentWindowSizeDp()
    val compactHeight = isShortWindowHeight(window.height)
    val fullScreen = alwaysFullScreen || compactHeight && fullScreenInShortWindow
    val hasHeaderBack = showBack || onBack != null
    val headerBackAction: () -> Unit =
        onBack ?: { if (confirmDismiss?.invoke() != false) onDismiss() }
    val separateBody = pinActions || (actions == null && scroll == SettingsSheetScroll.Body)
    val scrollWholePanel = scroll == SettingsSheetScroll.Panel && !fullScreen && !separateBody
    val modalFeedback = feedback?.takeIf {
        !fullScreen && it.placement == SettingsSheetFeedbackPlacement.OutsidePanel
    }
    val snackbarBodyBottom =
        if (modalFeedback != null) remember { mutableStateOf<Int?>(null) } else null
    val panelFeedback = feedback.takeIf { modalFeedback == null }
    val bodyOverlay = panelFeedback?.takeIf {
        it.placement == SettingsSheetFeedbackPlacement.BodyOverlay
    }
    val bodyFeedback = panelFeedback.takeIf { bodyOverlay == null }
    val sidePadding = if (contentHandlesHorizontalPadding) 0.dp else SettingsSheetSidePadding
    val panelSidePadding = if (fullScreen) 0.dp else sidePadding
    val panelPadding =
        PaddingValues(
            start = panelSidePadding,
            end = panelSidePadding,
            bottom = if (fullScreen || compactHeight) 12.dp else 22.dp,
        )
    val bodySidePadding = if (fullScreen) Modifier.padding(horizontal = sidePadding) else Modifier
    val headerSidePadding =
        if (!fullScreen && contentHandlesHorizontalPadding)
            Modifier.padding(horizontal = SettingsSheetSidePadding)
        else Modifier
    val headerRow =
        Modifier.fillMaxWidth()
            .padding(bottom = SettingsSheetHeaderGap)
            .heightIn(min = OkouControl.minimumTarget)
    val titleStyle = OkouSheetDefaults.titleStyle
    SettingsModal(
        onDismiss,
        dismissible = dismissible,
        fullScreen = fullScreen,
        confirmDismiss = confirmDismiss,
        confirmBack = confirmBack,
        snackbar =
            modalFeedback?.let {
                { width, above ->
                    SettingsModalSnackbar(it, width, above, snackbarBodyBottom?.value)
                }
            },
        onBack = onBack,
        secure = secure,
        containerColor = containerColor,
    ) { centered ->
        val header: @Composable (compactBottomPadding: Dp, pages: SettingsSheetPages<P>?) -> Unit =
            { compactBottomPadding, pages ->
                Box(Modifier.fillMaxWidth().then(headerSidePadding)) {
                    if (fullScreen) {
                        Box(Modifier.padding(bottom = compactBottomPadding)) {
                            CompactPanelTopAppBar(
                                title,
                                back = headerBackAction,
                                backEnabled = dismissible,
                                backFocus = backFocus,
                                titleFocus = titleFocus,
                            )
                        }
                    } else if (pages != null) {
                        PagedSettingsSheetHeader(
                            pages = pages,
                            onBack = headerBackAction,
                            backEnabled = dismissible,
                            backFocus = backFocus,
                            titleFocus = titleFocus,
                            titleMaxLines = titleMaxLines,
                        )
                    } else if (hasHeaderBack) {
                        Row(headerRow, verticalAlignment = Alignment.CenterVertically) {
                            SettingsSheetBackButton(
                                headerBackAction,
                                dismissible,
                                backFocus,
                            )
                            OkouSheetTitle(
                                title,
                                Modifier.weight(1f).settingsSheetHeading(titleFocus),
                                titleMaxLines,
                            )
                        }
                    } else {
                        Box(headerRow, contentAlignment = Alignment.CenterStart) {
                            OkouSheetTitle(
                                title,
                                Modifier.padding(horizontal = OkouSheetDefaults.TitleInset)
                                    .settingsSheetHeading(titleFocus),
                                titleMaxLines,
                            )
                        }
                    }
                    if (progress != null) {
                        Box(Modifier.align(Alignment.BottomCenter)) { progress() }
                    }
                }
            }
        val animateSheetSize = animateSize && !fullScreen && !rememberReducedMotion()
        val sizeAnimation = Modifier.okouAnimateContentSize(enabled = animateSheetSize)
        val topPadding = if (centered && !fullScreen) 16.dp else 0.dp
        val frame = if (fullScreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth()
        if (separateBody) {
            // Preserve one scroll instance across scrollHeader toggles for non-animated sheets.
            val unpagedScroll =
                if (navigationDepth != null || scroll == SettingsSheetScroll.None) null
                else retainedScroll ?: key(contentKey) { rememberScrollState() }
            BoxWithConstraints(
                modifier
                    .then(frame)
                    .then(sizeAnimation)
                    .padding(panelPadding)
                    .padding(top = topPadding),
            ) {
                val actionLineHeight = MaterialTheme.typography.labelLarge.lineHeight
                val bodyLineHeight = MaterialTheme.typography.bodyMedium.lineHeight
                val compactBarHeight =
                    TopAppBarDefaults.TopAppBarExpandedHeight + CompactPanelDividerThickness
                val headerGap = SettingsSheetHeaderGap
                val preferredActionGap = actionSpacing.coerceAtLeast(8.dp)
                val preferredGaps = headerGap + preferredActionGap
                val compactPinnedHeight =
                    if (fullScreen && compactActionHeight != null) {
                        val actionWidth = (maxWidth - sidePadding * 2).coerceAtLeast(0.dp)
                        compactBarHeight +
                            with(LocalDensity.current) { bodyLineHeight.toDp() } +
                            compactActionHeight(actionWidth)
                    } else null
                val minimumControlsHeight =
                    compactPinnedHeight
                        ?: with(LocalDensity.current) {
                            titleStyle.lineHeight.toDp() * 2 +
                                maxOf(48.dp, actionLineHeight.toDp() + 16.dp) * 2 +
                                16.dp
                        }
                val scrollActions =
                    actions != null &&
                        scroll != SettingsSheetScroll.None &&
                        maxHeight < minimumControlsHeight + actionStatusHeight
                val gapBudget =
                    if (compactPinnedHeight != null && !scrollActions) {
                        (maxHeight - compactPinnedHeight).coerceIn(0.dp, preferredGaps)
                    } else preferredGaps
                val bodyTopGap = headerGap.coerceAtMost(gapBudget)
                val actionGap = gapBudget - bodyTopGap
                // Keep compact Back fixed while there is room for a touch target below the bar.
                val scrollHeader =
                    scrollActions &&
                        (!fullScreen || maxHeight < compactBarHeight + headerGap + 48.dp)
                val scrollBodyActions = scrollActions && !scrollHeader
                val pages =
                    if (navigationDepth != null) {
                        rememberSettingsSheetPages(
                            SettingsSheetPage(
                                page = page,
                                key = contentKey,
                                depth = navigationDepth,
                                title = title,
                                hasBack = hasHeaderBack,
                                scrollHeader = scrollHeader,
                                viewport = window,
                            ),
                        )
                    } else null
                val headerScrollState =
                    if (scrollHeader && scroll != SettingsSheetScroll.None) {
                        unpagedScroll ?: retainedScroll ?: key(contentKey) { rememberScrollState() }
                    } else null
                Column(
                    when {
                        scrollHeader ->
                            Modifier.fillMaxWidth()
                                .sheetScrollEdges(containerColor, headerScrollState)
                                .settingsSheetBodyScroll(
                                    headerScrollState,
                                    keyboardReadingBody,
                                    centered,
                                )
                        fullScreen -> Modifier.fillMaxSize()
                        else -> Modifier.fillMaxWidth()
                    },
                ) {
                    header(bodyTopGap, pages)
                    val controls =
                        if (scrollHeader) Modifier.fillMaxWidth()
                        else Modifier.weight(1f, fill = fullScreen).fillMaxWidth()
                    Column(
                        controls.then(bodySidePadding),
                        verticalArrangement = Arrangement.spacedBy(actionGap),
                    ) {
                        val body =
                            if (scrollHeader) Modifier.fillMaxWidth()
                            else Modifier.weight(1f, fill = fullScreen).fillMaxWidth()
                        SettingsSheetBodyViewport(
                            modifier = body,
                            page = page,
                            pageKey = pageKey,
                            feedback = panelFeedback,
                            outsideAnchor = snackbarBodyBottom,
                            scrollHeader = scrollHeader,
                            pageScroll = pageScroll,
                            pageRetainedScroll = { entry ->
                                unpagedScroll ?: pageRetainedScroll(entry)
                            },
                            keyboardReadingBody = keyboardReadingBody,
                            centered = centered,
                            fullScreen = fullScreen,
                            pageCenterCompactContent = pageCenterCompactContent,
                            scrollTogether = scrollActions,
                            scrolledActions = actions.takeIf { scrollBodyActions },
                            actionGap = actionGap,
                            clipTransitionBounds =
                                !animateSheetSize || (actions != null && !scrollBodyActions),
                            pages = pages,
                            ground = containerColor,
                            content = content,
                        )
                        if (!scrollBodyActions) actions?.invoke()
                    }
                }
            }
        } else {
            val sheetScroll =
                if (scroll == SettingsSheetScroll.None) null
                else retainedScroll ?: key(contentKey) { rememberScrollState() }
            val scrollModifier =
                sheetScroll?.let {
                    Modifier.sheetScrollEdges(containerColor, it, underBar = fullScreen)
                        .verticalScroll(it)
                } ?: Modifier
            val panelSnackbar = bodyFeedback?.state
            val density = LocalDensity.current
            var panelBottom by remember { mutableFloatStateOf(0f) }
            var actionTop by remember { mutableStateOf<Float?>(null) }
            var headerHeight by remember { mutableIntStateOf(0) }
            val measurements = rememberSheetFeedbackMeasurements(panelSnackbar, Unit)
            val restingBodyHeight = measurements.restingBodyHeight
            val effectiveFeedbackHeight =
                if (panelSnackbar == null) 0 else measurements.noticeHeight
            val bottomPadding = if (compactHeight) 12.dp else 22.dp
            val snackbarClearance =
                if (effectiveFeedbackHeight == 0 || actions != null) 0.dp
                else
                    (with(density) { effectiveFeedbackHeight.toDp() } + 16.dp - bottomPadding)
                        .coerceAtLeast(0.dp)
            val trackActions = panelSnackbar != null && actions != null
            // Keep the content and its focus targets mounted when feedback enters or leaves.
            Box(
                modifier.then(
                    if (trackActions)
                        Modifier.onGloballyPositioned {
                            panelBottom = it.positionInRoot().y + it.size.height
                        }
                    else Modifier,
                ),
                propagateMinConstraints = true,
            ) {
                Column(
                    frame
                        .then(sizeAnimation)
                        .padding(panelPadding)
                        .padding(top = topPadding)
                        .then(if (scrollWholePanel) scrollModifier else Modifier),
                ) {
                    Box(Modifier.onSizeChanged { headerHeight = it.height }) {
                        header(0.dp, null)
                    }
                    val lockedBodyHeight =
                        if (
                            !fullScreen &&
                                !trackActions &&
                                effectiveFeedbackHeight > 0 &&
                                restingBodyHeight > 0
                        ) {
                            Modifier.heightIn(
                                max =
                                    with(density) {
                                        maxOf(
                                                restingBodyHeight,
                                                effectiveFeedbackHeight + 8.dp.roundToPx(),
                                            )
                                            .toDp()
                                    },
                            )
                        } else Modifier
                    val body =
                        Modifier.fillMaxWidth().then(lockedBodyHeight).onSizeChanged {
                            measurements.recordBody(it.height, panelSnackbar)
                        }
                    val bodyModifier =
                        if (scrollWholePanel) body
                        else body.weight(1f, fill = false).then(scrollModifier)
                    CompositionLocalProvider(
                        LocalSettingsSheetSnackbarClearance provides snackbarClearance,
                    ) {
                        Column(bodyModifier.then(bodySidePadding)) {
                            ProvideDetailsCardWidth {
                                Column(
                                    Modifier.fillMaxWidth()
                                        .trackSettingsSheetBodyBottom(snackbarBodyBottom),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    content(page)
                                }
                            }
                            if (actions != null) {
                                val anchor =
                                    if (panelSnackbar == null) Modifier
                                    else
                                        Modifier.onGloballyPositioned {
                                            actionTop = it.positionInRoot().y
                                        }
                                Box(Modifier.padding(top = actionSpacing).then(anchor)) {
                                    actions()
                                }
                            }
                        }
                    }
                }
                if (bodyOverlay != null) {
                    Box(
                        Modifier.align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(panelPadding)
                            .then(bodySidePadding),
                    ) {
                        BoxWithConstraints {
                            SettingsModalSnackbar(bodyOverlay, maxWidth, above = true)
                        }
                    }
                } else if (bodyFeedback != null) {
                    val headerClearance =
                        with(density) { headerHeight.toDp() } +
                            if (centered && !fullScreen) 16.dp else 0.dp
                    val actionInset =
                        if (trackActions)
                            with(density) {
                                (panelBottom - (actionTop ?: panelBottom)).coerceAtLeast(0f).toDp()
                            }
                        else 0.dp
                    Box(
                        Modifier.matchParentSize()
                            .padding(top = headerClearance, bottom = actionInset + 8.dp),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        SettingsSheetInlineNotice(bodyFeedback, measurements)
                    }
                }
            }
        }
    }
}

@Composable
private fun <P : Any> PagedSettingsSheetHeader(
    pages: SettingsSheetPages<P>,
    onBack: () -> Unit,
    backEnabled: Boolean,
    backFocus: FocusRequester?,
    titleFocus: FocusRequester?,
    titleMaxLines: Int,
) {
    val transition = pages.transition
    val motion = pages.transform(transition.segment)
    // Back moves with the title at the root boundary and stays mounted between child pages.
    val fixedBack = transition.currentState.hasBack && transition.targetState.hasBack
    val backWidth = SettingsSheetBackInset + OkouControl.minimumTarget
    Box(
        Modifier.fillMaxWidth()
            .padding(bottom = SettingsSheetHeaderGap)
            .heightIn(min = OkouControl.minimumTarget),
        contentAlignment = Alignment.CenterStart,
    ) {
        transition.AnimatedVisibility(
            visible = { it.hasBack },
            enter = motion.targetContentEnter,
            exit = motion.initialContentExit,
        ) {
            if (pages.current.hasBack) {
                SettingsSheetBackButton(onBack, backEnabled, backFocus)
            } else {
                Box(
                    Modifier.padding(start = SettingsSheetBackInset)
                        .size(OkouControl.minimumTarget)
                        .clearAndSetSemantics { hideFromAccessibility() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painterResource(R.drawable.okou_ic_arrow_back),
                        null,
                        Modifier.size(OkouTopAppBarDefaults.iconSize),
                    )
                }
            }
        }
        val titleBounds =
            if (fixedBack)
                Modifier.padding(start = backWidth)
                    .then(if (pages.animating) Modifier.clipToBounds() else Modifier)
            else Modifier
        pages.AnimatedPage(titleBounds) { entry, active ->
            val inset =
                when {
                    !entry.hasBack -> OkouSheetDefaults.TitleInset
                    fixedBack -> 0.dp
                    else -> backWidth
                }
            val heading =
                if (active) Modifier.settingsSheetHeading(titleFocus)
                else Modifier.clearAndSetSemantics { hideFromAccessibility() }
            OkouSheetTitle(
                entry.title,
                Modifier.fillMaxWidth().padding(start = inset).then(heading),
                titleMaxLines,
            )
        }
    }
}

@Composable
private fun SettingsSheetBackButton(
    onBack: () -> Unit,
    enabled: Boolean,
    focus: FocusRequester?,
) {
    val focused = if (focus == null) Modifier else Modifier.focusRequester(focus)
    OkouNavigationBackButton(
        onBack,
        Modifier.padding(start = SettingsSheetBackInset)
            .then(focused)
            .size(OkouControl.minimumTarget),
        enabled = enabled,
    )
}

private fun Modifier.settingsSheetHeading(focus: FocusRequester?): Modifier =
    if (focus == null) this else focusRequester(focus).focusable()

private fun Modifier.trackSettingsSheetBodyBottom(outsideAnchor: MutableState<Int?>?): Modifier =
    if (outsideAnchor == null) this
    else onGloballyPositioned { outsideAnchor.value = it.boundsInWindow().bottom.toInt() }

/**
 * A sheet's body dissolves into its ground at both ends instead of being cut mid-row. Full screen
 * it scrolls [underBar], whose divider already marks the top.
 */
private fun Modifier.sheetScrollEdges(
    ground: Color,
    scroll: ScrollState?,
    underBar: Boolean = false,
): Modifier {
    if (scroll == null) return this
    val top = if (underBar) this else topScrollEdge(ground) { scroll.value }
    return top.bottomScrollEdge(ground) { scroll.maxValue - scroll.value }
}

@Composable
private fun Modifier.settingsSheetBodyScroll(
    scroll: ScrollState?,
    keyboardReadingBody: Boolean,
    centered: Boolean,
): Modifier =
    when {
        scroll == null -> this
        keyboardReadingBody -> {
            val pageKeys = if (centered) this else settingsSheetPageKeys(scroll)
            pageKeys.keyboardReadingScroll(scroll)
        }
        else -> verticalScroll(scroll)
    }

private fun Modifier.inactiveVerticalScrollOffset(scroll: ScrollState): Modifier =
    clipToBounds().layout { measurable, constraints ->
        val placeable =
            measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
        val height = constraints.constrainHeight(placeable.height)
        val offset = scroll.value.coerceIn(0, (placeable.height - height).coerceAtLeast(0))
        layout(placeable.width, height) { placeable.placeRelative(0, -offset) }
    }

@Composable
private fun <P : Any> SettingsSheetBodyViewport(
    modifier: Modifier,
    page: P,
    pageKey: (P) -> Any,
    feedback: SettingsSheetFeedback?,
    outsideAnchor: MutableState<Int?>?,
    scrollHeader: Boolean,
    pageScroll: (P) -> SettingsSheetScroll,
    pageRetainedScroll: (P) -> ScrollState?,
    keyboardReadingBody: Boolean,
    centered: Boolean,
    fullScreen: Boolean,
    pageCenterCompactContent: (P) -> Boolean,
    scrollTogether: Boolean,
    scrolledActions: (@Composable () -> Unit)?,
    actionGap: Dp,
    clipTransitionBounds: Boolean,
    pages: SettingsSheetPages<P>?,
    ground: Color,
    content: @Composable ColumnScope.(P) -> Unit,
) {
    val lastMeasuredNotice =
        if (pages == null) null
        else remember(pages.current.viewport, LocalDensity.current) { SheetNoticeCache() }
    val render: @Composable (P, Boolean, Modifier) -> Unit = { entryPage, active, viewport ->
        val entryKey = pageKey(entryPage)
        val entryScroll = if (scrollHeader) SettingsSheetScroll.None else pageScroll(entryPage)
        val scrollState =
            if (entryScroll == SettingsSheetScroll.None) null
            else pageRetainedScroll(entryPage) ?: rememberScrollState()
        val edges = Modifier.sheetScrollEdges(ground, scrollState, underBar = fullScreen)
        val bodyScroll =
            when {
                scrollState == null -> Modifier
                active -> edges.settingsSheetBodyScroll(scrollState, keyboardReadingBody, centered)
                else -> edges.inactiveVerticalScrollOffset(scrollState)
            }
        val activeFeedback = feedback.takeIf { active }
        val activeOutsideAnchor = outsideAnchor.takeIf { active }
        val activeLastNotice = lastMeasuredNotice.takeIf { active }
        val activeScrolledActions = scrolledActions.takeIf { active }
        val scrollActionsWithBody = scrolledActions != null
        val entryCenterCompact = pageCenterCompactContent(entryPage)
        Column(
            viewport
                .then(if (scrollActionsWithBody && fullScreen) Modifier.fillMaxSize() else Modifier)
                .then(if (scrollActionsWithBody) bodyScroll else Modifier),
            verticalArrangement = Arrangement.spacedBy(actionGap),
        ) {
            BoxWithConstraints(
                Modifier.fillMaxWidth().trackSettingsSheetBodyBottom(activeOutsideAnchor),
                propagateMinConstraints = true,
            ) {
                ProvideDetailsCardWidth(maxWidth) {
                    SettingsSheetFeedbackBody(
                        contentKey = entryKey,
                        feedback = activeFeedback,
                        modifier = if (scrollActionsWithBody) Modifier else bodyScroll,
                        availableWidth = maxWidth,
                        availableHeight = maxHeight,
                        fullScreen = fullScreen,
                        centerCompactContent = entryCenterCompact,
                        scrollTogether = scrollActionsWithBody || scrollTogether,
                        lastMeasuredNotice = activeLastNotice,
                        content = { content(entryPage) },
                    )
                }
            }
            activeScrolledActions?.invoke()
        }
    }
    if (pages == null) {
        render(page, true, modifier)
        return
    }
    pages.AnimatedPage(
        if (clipTransitionBounds && pages.animating) modifier.clipToBounds() else modifier,
    ) { entry, active ->
        LiveTransitionLayer(
            active = active,
            maxLifecycle = if (active) Lifecycle.State.RESUMED else Lifecycle.State.CREATED,
            modifier = Modifier.fillMaxWidth(),
        ) {
            render(entry.page, active, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun SettingsSheetFeedbackBody(
    contentKey: Any,
    feedback: SettingsSheetFeedback?,
    modifier: Modifier,
    availableWidth: Dp,
    availableHeight: Dp,
    fullScreen: Boolean,
    centerCompactContent: Boolean,
    scrollTogether: Boolean,
    lastMeasuredNotice: SheetNoticeCache?,
    content: @Composable ColumnScope.() -> Unit,
) {
    val snackbar = feedback?.state
    val popupSnackbar = feedback?.placement == SettingsSheetFeedbackPlacement.BodyOverlay
    val density = LocalDensity.current
    val inlineFeedback = feedback.takeUnless { popupSnackbar }
    val measurements =
        rememberSheetFeedbackMeasurements(inlineFeedback?.state, contentKey, lastMeasuredNotice)
    val clearance =
        if (inlineFeedback == null) 0.dp else with(density) { measurements.noticeHeight.toDp() }
    val scrollNotice: Boolean
    val viewport: Modifier
    if (clearance > 0.dp) {
        val restingDp =
            with(density) { measurements.restingBodyHeight.toDp() }.coerceAtMost(availableHeight)
        val viewportCap =
            if (!scrollTogether && !fullScreen && restingDp > 0.dp) restingDp else availableHeight
        // If the overlay would leave less than one touch target, put it in the scroll content.
        scrollNotice = scrollTogether || viewportCap - clearance < 48.dp
        // Keep an already-open panel and its footer in place while the visible scroll viewport
        // shrinks.
        viewport =
            if (!scrollTogether && !fullScreen && restingDp > 0.dp)
                Modifier.heightIn(max = maxOf(restingDp, clearance.coerceAtMost(availableHeight)))
            else Modifier
    } else {
        scrollNotice = inlineFeedback != null && scrollTogether
        viewport = Modifier
    }
    val centerCompact = fullScreen && centerCompactContent && !scrollTogether
    val appliedClearance = if (scrollNotice) 0.dp else clearance
    val currentAppliedClearancePx =
        rememberUpdatedState(with(density) { appliedClearance.roundToPx() })
    val settledClearancePx = remember(contentKey) { IntArray(1) }
    val defaultBringIntoViewSpec = LocalBringIntoViewSpec.current
    val feedbackBringIntoViewSpec =
        remember(defaultBringIntoViewSpec) {
            object : BringIntoViewSpec by defaultBringIntoViewSpec {
                override fun calculateScrollDistance(
                    offset: Float,
                    size: Float,
                    containerSize: Float,
                ): Float {
                    // Overlay feedback shrinks the scroll viewport without moving focused content.
                    val pendingShrink =
                        (currentAppliedClearancePx.value - settledClearancePx[0]).coerceAtLeast(0)
                    return defaultBringIntoViewSpec.calculateScrollDistance(
                        offset,
                        size,
                        containerSize + pendingShrink,
                    )
                }
            }
        }
    val notice: @Composable (SettingsSheetFeedback) -> Unit = {
        SettingsSheetInlineNotice(
            it,
            measurements,
            if (scrollNotice) PaddingValues(top = 8.dp) else PaddingValues(bottom = 8.dp),
            lastMeasuredNotice,
        )
    }
    Box(Modifier.fillMaxWidth().then(viewport)) {
        CompositionLocalProvider(LocalBringIntoViewSpec provides feedbackBringIntoViewSpec) {
            Column(
                (if (fullScreen && !scrollTogether) Modifier.fillMaxSize()
                    else Modifier.fillMaxWidth())
                    .padding(bottom = appliedClearance)
                    .then(modifier)
                    .onPlaced { settledClearancePx[0] = currentAppliedClearancePx.value },
            ) {
                CompositionLocalProvider(
                    LocalBringIntoViewSpec provides defaultBringIntoViewSpec,
                    LocalSettingsSheetBodyHeight provides
                        if (scrollTogether) 0.dp else availableHeight,
                ) {
                    Column(
                        Modifier.fillMaxWidth()
                            .then(
                                if (centerCompact) Modifier.heightIn(min = availableHeight)
                                else Modifier,
                            )
                            .onSizeChanged {
                                measurements.recordBody(it.height, inlineFeedback?.state)
                            },
                        verticalArrangement =
                            if (centerCompact)
                                Arrangement.spacedBy(8.dp, BiasAlignment.Vertical(-0.2f))
                            else Arrangement.spacedBy(8.dp),
                        content = content,
                    )
                }
                if (scrollNotice && inlineFeedback != null) {
                    notice(inlineFeedback)
                }
            }
        }
        if (snackbar != null) {
            if (popupSnackbar) {
                // Anchor the popup at the bottom of the body.
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                    SettingsModalSnackbar(checkNotNull(feedback), availableWidth, above = true)
                }
            } else if (!scrollNotice) {
                Box(Modifier.align(Alignment.BottomCenter)) { notice(checkNotNull(inlineFeedback)) }
            }
        }
    }
}

private class SheetFeedbackMeasurements(initialNoticeHeight: Int) {
    var noticeHeight by mutableIntStateOf(initialNoticeHeight)
    var restingBodyHeight by mutableIntStateOf(0)
        private set

    private var bodyHeight = 0

    fun recordBody(height: Int, snackbar: SnackbarHostState?) {
        bodyHeight = height
        settle(snackbar)
    }

    fun settle(snackbar: SnackbarHostState?) {
        if (snackbar == null) noticeHeight = 0
        if (noticeHeight == 0 && snackbar?.currentSnackbarData == null) {
            restingBodyHeight = bodyHeight
        }
    }
}

@Composable
private fun rememberSheetFeedbackMeasurements(
    snackbar: SnackbarHostState?,
    contentKey: Any,
    lastMeasuredNotice: SheetNoticeCache? = null,
): SheetFeedbackMeasurements {
    val measurements =
        remember(contentKey) {
            // A returning page may already have a scroll offset for this visible notice.
            val previous =
                lastMeasuredNotice?.measured?.takeIf {
                    it.notice === snackbar?.currentSnackbarData
                }
            SheetFeedbackMeasurements(previous?.height ?: 0)
        }
    SideEffect { measurements.settle(snackbar) }
    return measurements
}

@Composable
private fun SettingsSheetInlineNotice(
    feedback: SettingsSheetFeedback,
    measurements: SheetFeedbackMeasurements,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    lastMeasuredNotice: SheetNoticeCache? = null,
) {
    if (lastMeasuredNotice != null) {
        val notice = feedback.state.currentSnackbarData
        val height = measurements.noticeHeight
        SideEffect {
            lastMeasuredNotice.measured =
                if (notice != null && height > 0) SheetNoticeSize(notice, height) else null
        }
    }
    Box(
        Modifier.onSizeChanged {
            measurements.noticeHeight = it.height
            if (lastMeasuredNotice != null) {
                val current = feedback.state.currentSnackbarData
                if (current != null && it.height > 0) {
                    lastMeasuredNotice.measured = SheetNoticeSize(current, it.height)
                }
            }
        },
    ) {
        WorkspaceFeedbackHost(
            feedback.state,
            feedback.modifier.padding(contentPadding),
            manageTimeout = feedback.manageTimeout,
        )
    }
}

/** A sheet's explanation: iOS's section note, on the same edge as the title and the row text. */
@Composable
fun SettingsSheetDescription(text: String) {
    OkouSectionNote(text)
}

@Composable
private fun Modifier.settingsSheetPageKeys(scroll: ScrollState): Modifier {
    val scope = rememberCoroutineScope()
    return onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown || event.isCtrlPressed)
            return@onPreviewKeyEvent false
        val page = scroll.viewportSize.toFloat()
        val distance =
            when (event.key) {
                Key.PageUp -> -page
                Key.PageDown -> page
                else -> return@onPreviewKeyEvent false
            }
        // The built-in Page keys send unused scroll to the draggable sheet at the content edge.
        scope.launch { scroll.scroll(MutatePriority.UserInput) { scrollBy(distance) } }
        true
    }
}
