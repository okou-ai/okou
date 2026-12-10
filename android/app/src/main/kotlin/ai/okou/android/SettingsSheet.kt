package ai.okou.android

import androidx.compose.animation.animateContentSize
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
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

internal enum class SettingsSheetScroll {
    Panel,
    Body,
    None,
}

internal enum class SettingsSheetFeedbackPlacement {
    Body,
    BodyOverlay,
    OutsidePanel,
}

internal data class SettingsSheetFeedback(
    val state: SnackbarHostState,
    val placement: SettingsSheetFeedbackPlacement = SettingsSheetFeedbackPlacement.Body,
    val modifier: Modifier = Modifier,
    val manageTimeout: Boolean = true,
)

private data class SettingsSheetPage(
    val key: Any,
    val depth: Int,
    val title: String,
    val hasBack: Boolean,
    val scrollHeader: Boolean,
)

private data class SheetNoticeSize(val notice: SnackbarData, val height: Int)

private class SheetNoticeCache {
    var measured: SheetNoticeSize? = null
}

private val LocalSettingsSheetBodyHeight = compositionLocalOf { 0.dp }
private val LocalSettingsSheetSnackbarClearance = compositionLocalOf { 0.dp }

@Composable internal fun currentSettingsSheetBodyHeight(): Dp = LocalSettingsSheetBodyHeight.current

@Composable
internal fun currentSettingsSheetSnackbarClearance(): Dp =
    LocalSettingsSheetSnackbarClearance.current

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsSheet(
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
    showBack: Boolean = false,
    onBack: (() -> Unit)? = null,
    backFocus: FocusRequester? = null,
    titleFocus: FocusRequester? = null,
    confirmDismiss: (() -> Boolean)? = null,
    feedback: SettingsSheetFeedback? = null,
    alwaysFullScreen: Boolean = false,
    navigationDepth: Int? = null,
    secure: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val window = currentWindowSizeDp()
    val compactHeight = isShortWindowHeight(window.height)
    val fullScreen = alwaysFullScreen || compactHeight && fullScreenInShortWindow
    val hasHeaderBack = showBack || onBack != null
    val headerBackAction = onBack ?: onDismiss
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
    val panelPadding =
        if (fullScreen) PaddingValues(bottom = 12.dp)
        else settingsPanelContentPadding(compactHeight)
    val sidePadding = 16.dp
    val bodySidePadding = if (fullScreen) Modifier.padding(horizontal = sidePadding) else Modifier
    val titleStyle = MaterialTheme.typography.titleLarge
    SettingsModal(
        onDismiss,
        dismissible = dismissible,
        fullScreen = fullScreen,
        confirmDismiss = confirmDismiss,
        snackbar =
            modalFeedback?.let {
                { width, above ->
                    SettingsModalSnackbar(it, width, above, snackbarBodyBottom?.value)
                }
            },
        onBack = onBack,
        secure = secure,
    ) { centered ->
        val header:
            @Composable
            (compactBottomPadding: Dp, pageFrame: WorkspacePageFrame<SettingsSheetPage>?) -> Unit =
            { compactBottomPadding, pageFrame ->
                Box(Modifier.fillMaxWidth()) {
                    val titleFocusModifier =
                        if (titleFocus != null) Modifier.focusRequester(titleFocus).focusable()
                        else Modifier
                    val backFocusModifier =
                        if (backFocus != null) Modifier.focusRequester(backFocus) else Modifier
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
                    } else if (pageFrame != null) {
                        PagedSettingsSheetHeader(
                            pageFrame,
                            onBack = headerBackAction,
                            backEnabled = dismissible,
                            backModifier = backFocusModifier,
                            titleModifier = titleFocusModifier,
                            titleMaxLines = titleMaxLines,
                        )
                    } else if (hasHeaderBack) {
                        Row(
                            Modifier.fillMaxWidth()
                                .padding(bottom = if (separateBody) 8.dp else 0.dp)
                                .heightIn(min = if (separateBody) 48.dp else 64.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SettingsSheetBackButton(
                                headerBackAction,
                                dismissible,
                                backFocusModifier,
                            )
                            SettingsSheetHeading(
                                title,
                                Modifier.weight(1f).then(titleFocusModifier).semantics {
                                    heading()
                                },
                                titleMaxLines,
                            )
                        }
                    } else {
                        SettingsSheetHeading(
                            title,
                            Modifier.padding(bottom = 8.dp).then(titleFocusModifier).semantics {
                                heading()
                            },
                            titleMaxLines,
                        )
                    }
                    if (progress != null) {
                        Box(Modifier.align(Alignment.BottomCenter)) { progress() }
                    }
                }
            }
        val sizeAnimation =
            if (animateSize && !fullScreen && !rememberReducedMotion()) {
                Modifier.animateContentSize(
                    OkouMotion.ContentSize,
                    alignment = if (centered) Alignment.Center else Alignment.BottomCenter,
                )
            } else Modifier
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
                val headerGap = 8.dp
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
                        maxHeight < minimumControlsHeight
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
                val pageFrame =
                    if (navigationDepth != null) {
                        rememberWorkspacePageFrame(
                            SettingsSheetPage(
                                contentKey,
                                navigationDepth,
                                title,
                                hasHeaderBack,
                                scrollHeader,
                            ),
                            window,
                            enabled = !scrollHeader,
                            pageKey = { it.key to it.depth },
                            transition = { from, to ->
                                val direction =
                                    when {
                                        from.scrollHeader || to.scrollHeader -> null
                                        from.depth < to.depth -> WorkspacePageDirection.Push
                                        from.depth > to.depth -> WorkspacePageDirection.Pop
                                        else -> null
                                    }
                                direction?.let {
                                    WorkspacePageTransition(it, WorkspacePageMotion.Compact)
                                }
                            },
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
                                .settingsSheetBodyScroll(
                                    headerScrollState,
                                    keyboardReadingBody,
                                    centered,
                                )
                        fullScreen -> Modifier.fillMaxSize()
                        else -> Modifier.fillMaxWidth()
                    },
                ) {
                    header(bodyTopGap, pageFrame)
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
                            contentKey = contentKey,
                            feedback = panelFeedback,
                            outsideAnchor = snackbarBodyBottom,
                            scroll = if (scrollHeader) SettingsSheetScroll.None else scroll,
                            retainedScroll = unpagedScroll ?: retainedScroll,
                            keyboardReadingBody = keyboardReadingBody,
                            centered = centered,
                            fullScreen = fullScreen,
                            centerCompactContent = centerCompactContent,
                            scrollTogether = scrollActions,
                            scrolledActions = actions.takeIf { scrollBodyActions },
                            actionGap = actionGap,
                            pageFrame = pageFrame,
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
            val scrollModifier = sheetScroll?.let { Modifier.verticalScroll(it) } ?: Modifier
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
                    Box(Modifier.onSizeChanged { headerHeight = it.height }) { header(0.dp, null) }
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
                            Column(
                                Modifier.fillMaxWidth()
                                    .trackSettingsSheetBodyBottom(snackbarBodyBottom),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                content = content,
                            )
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
private fun PagedSettingsSheetHeader(
    frame: WorkspacePageFrame<SettingsSheetPage>,
    onBack: () -> Unit,
    backEnabled: Boolean,
    backModifier: Modifier,
    titleModifier: Modifier,
    titleMaxLines: Int,
) {
    val target = frame.target
    val outgoingRow = frame.outgoing?.takeIf { it.hasBack != target.hasBack }
    val outgoingTitle = frame.outgoing?.takeIf { it.hasBack == target.hasBack }
    val rowModifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    SettingsSheetHeaderTransition(
        Modifier.fillMaxWidth().padding(bottom = 8.dp),
        outgoing =
            if (outgoingRow == null) null
            else {
                {
                    Row(
                        Modifier.workspacePageLayer(frame, outgoingRow)
                            .then(rowModifier)
                            .clearAndSetSemantics { hideFromAccessibility() },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (outgoingRow.hasBack) {
                            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                Icon(painterResource(R.drawable.ic_arrow_back), null)
                            }
                        }
                        SettingsSheetHeading(outgoingRow.title, Modifier.weight(1f), titleMaxLines)
                    }
                }
            },
    ) {
        Row(
            (if (outgoingRow == null) Modifier else Modifier.workspacePageLayer(frame, target))
                .then(rowModifier),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (target.hasBack) SettingsSheetBackButton(onBack, backEnabled, backModifier)
            SettingsSheetHeaderTransition(
                Modifier.weight(1f),
                outgoing =
                    if (outgoingTitle == null) null
                    else {
                        {
                            SettingsSheetHeading(
                                outgoingTitle.title,
                                Modifier.workspacePageLayer(frame, outgoingTitle)
                                    .clearAndSetSemantics { hideFromAccessibility() },
                                titleMaxLines,
                            )
                        }
                    },
            ) {
                val motion =
                    if (outgoingTitle == null) Modifier
                    else Modifier.workspacePageLayer(frame, target)
                SettingsSheetHeading(
                    target.title,
                    motion.then(titleModifier).semantics { heading() },
                    titleMaxLines,
                )
            }
        }
    }
}

@Composable
private fun SettingsSheetHeaderTransition(
    modifier: Modifier,
    outgoing: (@Composable () -> Unit)?,
    active: @Composable () -> Unit,
) {
    Layout(
        content = {
            active()
            outgoing?.invoke()
        },
        modifier = if (outgoing == null) modifier else modifier.clipToBounds(),
    ) { measurables, constraints ->
        // Keep the live focus targets mounted. Only the active layer sets the header height.
        val current = measurables[0].measure(constraints)
        val previous =
            measurables
                .getOrNull(1)
                ?.measure(
                    constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity),
                )
        layout(current.width, current.height) {
            previous?.placeRelative(0, (current.height - previous.height) / 2)
            current.placeRelative(0, 0)
        }
    }
}

@Composable
private fun SettingsSheetBackButton(onBack: () -> Unit, enabled: Boolean, modifier: Modifier) {
    IconButton(onBack, modifier.size(48.dp), enabled = enabled) {
        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back))
    }
}

@Composable
private fun SettingsSheetHeading(title: String, modifier: Modifier, maxLines: Int) {
    Text(
        title,
        modifier,
        style = MaterialTheme.typography.titleLarge,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

private fun Modifier.trackSettingsSheetBodyBottom(outsideAnchor: MutableState<Int?>?): Modifier =
    if (outsideAnchor == null) this
    else onGloballyPositioned { outsideAnchor.value = it.boundsInWindow().bottom.toInt() }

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

@Composable
private fun SettingsSheetBodyViewport(
    modifier: Modifier,
    contentKey: Any,
    feedback: SettingsSheetFeedback?,
    outsideAnchor: MutableState<Int?>?,
    scroll: SettingsSheetScroll,
    retainedScroll: ScrollState?,
    keyboardReadingBody: Boolean,
    centered: Boolean,
    fullScreen: Boolean,
    centerCompactContent: Boolean,
    scrollTogether: Boolean,
    scrolledActions: (@Composable () -> Unit)?,
    actionGap: Dp,
    pageFrame: WorkspacePageFrame<SettingsSheetPage>?,
    content: @Composable ColumnScope.() -> Unit,
) {
    val lastMeasuredNotice =
        if (pageFrame == null) null
        else remember(pageFrame.viewport, LocalDensity.current) { SheetNoticeCache() }
    val render: @Composable (Modifier) -> Unit = { viewport ->
        val pageScroll =
            if (scroll == SettingsSheetScroll.None) null
            else retainedScroll ?: rememberScrollState()
        val bodyScroll = Modifier.settingsSheetBodyScroll(pageScroll, keyboardReadingBody, centered)
        if (scrolledActions != null) {
            Column(
                viewport
                    .then(if (fullScreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth())
                    .then(bodyScroll),
                verticalArrangement = Arrangement.spacedBy(actionGap),
            ) {
                BoxWithConstraints(
                    Modifier.fillMaxWidth().trackSettingsSheetBodyBottom(outsideAnchor),
                    propagateMinConstraints = true,
                ) {
                    SettingsSheetFeedbackBody(
                        contentKey = contentKey,
                        feedback = feedback,
                        modifier = Modifier,
                        availableWidth = maxWidth,
                        availableHeight = maxHeight,
                        fullScreen = fullScreen,
                        centerCompactContent = centerCompactContent,
                        scrollTogether = true,
                        lastMeasuredNotice = lastMeasuredNotice,
                        content = content,
                    )
                }
                scrolledActions()
            }
        } else {
            BoxWithConstraints(
                viewport.trackSettingsSheetBodyBottom(outsideAnchor),
                propagateMinConstraints = true,
            ) {
                SettingsSheetFeedbackBody(
                    contentKey = contentKey,
                    feedback = feedback,
                    modifier = bodyScroll,
                    availableWidth = maxWidth,
                    availableHeight = maxHeight,
                    fullScreen = fullScreen,
                    centerCompactContent = centerCompactContent,
                    scrollTogether = scrollTogether,
                    lastMeasuredNotice = lastMeasuredNotice,
                    content = content,
                )
            }
        }
    }
    if (pageFrame == null) render(modifier) else SettingsSheetPageBody(modifier, pageFrame, render)
}

@Composable
private fun SettingsSheetPageBody(
    modifier: Modifier,
    frame: WorkspacePageFrame<SettingsSheetPage>,
    content: @Composable (Modifier) -> Unit,
) {
    val target = frame.target
    val outgoing = frame.outgoing
    val snapshots =
        rememberWorkspaceSnapshots(
            target.key to target.depth,
            outgoing?.let { it.key to it.depth },
            enabled = !target.scrollHeader,
        )
    Box(modifier.clipToBounds()) {
        val outgoingSnapshot = snapshots.outgoing
        if (outgoing != null && outgoingSnapshot != null) {
            Box(
                Modifier.matchParentSize().workspacePageLayer(frame, outgoing).drawBehind {
                    outgoingSnapshot.draw(this)
                },
            )
        }
        key(target.key, target.depth) {
            content(
                Modifier.fillMaxWidth()
                    .workspacePageLayer(frame, target)
                    .then(snapshots.recordModifier),
            )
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

@Composable
internal fun SettingsSheetDescription(text: String) {
    Text(
        text,
        Modifier.padding(horizontal = 8.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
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
