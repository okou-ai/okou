package ai.okou.android

import ai.okou.android.artifacts.artifactPreviewTransition
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp

private const val DETAIL_TOP_BAR_BACK = "back"
private const val DETAIL_TOP_BAR_TITLE = "title"
private const val DETAIL_TOP_BAR_ACTIONS = "actions"
private const val TitleExitFadeMillis = 75
private const val TitleEnterDelayMillis = 40
private const val TitleEnterFadeMillis = 150
private val TitleTransitionDrift = 5.dp
internal val DetailTitleGap = 4.dp
internal val WorkspaceDetailMaxContentWidth = 720.dp

internal fun workspaceDetailHorizontalInset(wide: Boolean): Dp = if (wide) 32.dp else 20.dp

internal fun workspaceDetailTopPadding(wide: Boolean): Dp = if (wide) 24.dp else 16.dp

@Composable
internal fun WorkspaceDetailEmptyPlaceholder(
    @StringRes label: Int,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
        Text(
            stringResource(label),
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
internal fun AnimatedTitleText(
    text: String,
    transitionKey: Any?,
    modifier: Modifier = Modifier,
    textModifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    fontWeight: FontWeight? = null,
    maxLines: Int = 1,
    overflow: TextOverflow = TextOverflow.Ellipsis,
) {
    val reducedMotion = rememberReducedMotion()
    if (transitionKey == null || reducedMotion) {
        Text(
            text,
            modifier = modifier.then(textModifier),
            style = style,
            color = color,
            fontWeight = fontWeight,
            maxLines = maxLines,
            overflow = overflow,
        )
        return
    }
    val viewport = LocalWindowInfo.current.containerSize
    val transition =
        key(transitionKey, viewport) { updateTransition(text, label = "Chat title transition") }
    val driftPx = with(LocalDensity.current) { TitleTransitionDrift.roundToPx() }
    val container =
        if (transition.isRunning || transition.currentState != transition.targetState)
            modifier.clipToBounds()
        else modifier
    transition.AnimatedContent(
        modifier = container,
        transitionSpec = {
            val enter =
                fadeIn(tween(TitleEnterFadeMillis, TitleEnterDelayMillis, OkouMotion.Enter)) +
                    slideInVertically(
                        tween(TitleEnterFadeMillis, TitleEnterDelayMillis, OkouMotion.Enter),
                    ) {
                        minOf(driftPx, it / 3)
                    }
            val exit =
                fadeOut(tween(TitleExitFadeMillis, easing = OkouMotion.Exit)) +
                    slideOutVertically(tween(TitleExitFadeMillis, easing = OkouMotion.Exit)) {
                        -minOf(driftPx, it / 3)
                    }
            (enter togetherWith exit).using(SizeTransform(clip = false) { _, _ -> snap() })
        },
        contentAlignment = Alignment.CenterStart,
    ) { displayed ->
        val active = displayed == transition.targetState
        Text(
            displayed,
            modifier =
                if (active) textModifier
                else Modifier.clearAndSetSemantics { hideFromAccessibility() },
            style = style,
            color = color,
            fontWeight = fontWeight,
            maxLines = maxLines,
            overflow = overflow,
        )
    }
}

@Composable
internal fun WorkspaceDetailTopBar(
    title: String,
    modifier: Modifier = Modifier,
    titleTransitionKey: Any? = null,
    subtitle: (@Composable () -> Unit)? = null,
    titleActionModifier: Modifier? = null,
    titleStyle: TextStyle = MaterialTheme.typography.titleLarge,
    wrapTitle: Boolean = false,
    onBack: (() -> Unit)? = null,
    backLabel: String = stringResource(R.string.back),
    backEnabled: Boolean = true,
    backModifier: Modifier = Modifier,
    backIcon: Int = R.drawable.ic_arrow_back,
    horizontalInset: Dp = 12.dp,
    noBackTitleStartInset: Dp = horizontalInset,
    showDivider: Boolean = true,
    containerColor: Color = MaterialTheme.colorScheme.background,
    windowInsets: WindowInsets = WindowInsets(0, 0, 0, 0),
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    Column(
        modifier.fillMaxWidth().background(containerColor).windowInsetsPadding(windowInsets),
    ) {
        Layout(
            modifier = Modifier.fillMaxWidth(),
            content = {
                if (onBack != null) {
                    IconButton(
                        onClick = onBack,
                        modifier =
                            Modifier.layoutId(DETAIL_TOP_BAR_BACK)
                                .then(backModifier)
                                .workspaceSearchFocusOutline(CircleShape),
                        enabled = backEnabled,
                    ) {
                        Icon(
                            painterResource(backIcon),
                            backLabel,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
                Column(
                    Modifier.layoutId(DETAIL_TOP_BAR_TITLE)
                        .then(titleActionModifier?.padding(DetailTitleGap) ?: Modifier),
                    verticalArrangement = Arrangement.Center,
                ) {
                    AnimatedTitleText(
                        text = title,
                        transitionKey = titleTransitionKey.takeUnless { wrapTitle },
                        textModifier = Modifier.semantics(mergeDescendants = true) { heading() },
                        style = titleStyle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = if (wrapTitle) Int.MAX_VALUE else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    subtitle?.invoke()
                }
                if (actions != null) {
                    Row(
                        Modifier.layoutId(DETAIL_TOP_BAR_ACTIONS),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        content = actions,
                    )
                }
            },
        ) { measurables, constraints ->
            val width = constraints.maxWidth
            val startInset = horizontalInset.roundToPx()
            val gap = DetailTitleGap.roundToPx()
            val backMeasurable = measurables.firstOrNull { it.layoutId == DETAIL_TOP_BAR_BACK }
            val titleMeasurable = measurables.first { it.layoutId == DETAIL_TOP_BAR_TITLE }
            val actionsMeasurable = measurables.firstOrNull {
                it.layoutId == DETAIL_TOP_BAR_ACTIONS
            }
            val contentEnd = width - startInset
            val childConstraints =
                constraints.copy(
                    minWidth = 0,
                    maxWidth = (contentEnd - startInset).coerceAtLeast(0),
                    minHeight = 0,
                )
            val backPlaceable = backMeasurable?.measure(childConstraints)
            val visibleActions =
                actionsMeasurable?.measure(childConstraints)?.takeIf { it.width > 0 }
            val titleStart =
                if (backPlaceable != null) startInset + backPlaceable.width + gap
                else noBackTitleStartInset.roundToPx()
            // Grow the action into the gaps while keeping the original text bounds.
            val outset = if (titleActionModifier != null) gap else 0
            val titleWidth = (contentEnd - titleStart + 2 * outset).coerceAtLeast(0)
            val inlineWidth =
                if (visibleActions != null)
                    (titleWidth - visibleActions.width - gap).coerceAtLeast(0)
                else titleWidth
            val heading = titleMeasurable.measure(childConstraints.copy(maxWidth = inlineWidth))
            val height =
                maxOf(
                    TopAppBarDefaults.TopAppBarExpandedHeight.roundToPx(),
                    backPlaceable?.height ?: 0,
                    heading.height + 16.dp.roundToPx(),
                    visibleActions?.height ?: 0,
                )
            layout(width, constraints.constrainHeight(height)) {
                backPlaceable?.placeRelative(startInset, (height - backPlaceable.height) / 2)
                heading.placeRelative(titleStart - outset, (height - heading.height) / 2)
                if (visibleActions != null) {
                    visibleActions.placeRelative(
                        contentEnd - visibleActions.width,
                        (height - visibleActions.height) / 2,
                    )
                }
            }
        }
        if (showDivider) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
internal fun WorkspaceTwoPaneLayout(
    listWidth: Int?,
    showList: Boolean,
    showDetail: Boolean,
    modifier: Modifier = Modifier,
    contextualHub: Boolean = false,
    hubDetail: Boolean = false,
    hubImagePreview: Boolean = false,
    composerKey: String? = null,
    showingFullCode: Boolean = false,
    animateNavigation: Boolean = true,
    predictiveBack: LivePredictiveBackSpec<WorkspacePane>? = null,
    expandedCodeContent: (@Composable (Modifier) -> Unit)? = null,
    list: @Composable (Modifier) -> Unit,
    detail: @Composable (Modifier) -> Unit,
) {
    val expandedCode = listWidth != null && showingFullCode && !showList
    val pane =
        when {
            expandedCode -> WorkspacePane.ExpandedCode
            showList && contextualHub -> WorkspacePane.ContextualHub
            showList -> WorkspacePane.Start
            hubDetail && hubImagePreview -> WorkspacePane.ImagePreview
            hubDetail -> WorkspacePane.HubDetail
            else -> WorkspacePane.Detail
        }
    val target = WorkspacePage(pane, composerKey, showDetail)
    val back = predictiveBack?.let {
        LivePredictiveBackSpec(
            WorkspacePage(it.previous, composerKey, listWidth != null || !it.previous.start),
            it.onBack,
        )
    }
    val expandHost = remember { WideDetailExpandHost() }
    val listPane = remember {
        movableContentOf<@Composable (Modifier) -> Unit> { it(Modifier.fillMaxSize()) }
    }
    val detailPane = remember {
        movableContentOf<@Composable (Modifier) -> Unit> { it(Modifier.fillMaxSize()) }
    }
    LivePageHost(
        target,
        currentWindowSizeDp(),
        modifier.fillMaxSize(),
        enabled = animateNavigation,
        contentKey = WorkspacePage::pane,
        predictiveBack = back,
        // Keep the pane mounted when switching chats, but retire the previous chat's Back gesture.
        backVisitKey = composerKey,
        pauseOnDrag = hubDetail,
        transition = { from, to ->
            when {
                listWidth == null -> workspacePhoneTransition(from, to)
                from.pane == WorkspacePane.ExpandedCode &&
                    to.pane == WorkspacePane.Start &&
                    !showingFullCode -> WorkspacePageTransition(WorkspacePageDirection.Pop)
                else -> null
            }
        },
    ) { page ->
        val active = page.pane == pane
        val listContent = retainLivePageContent(active, list)
        val detailContent = retainLivePageContent(active, detail)
        val detailExpanded =
            active && listWidth != null && page.pane.start && page.showDetail && expandHost.expanded
        Box(Modifier.fillMaxSize()) {
            if (page.pane == WorkspacePane.ExpandedCode && expandedCodeContent != null) {
                expandedCodeContent(Modifier.fillMaxSize())
            } else {
                if (page.pane.start) {
                    val bounds =
                        if (listWidth == null) Modifier.fillMaxSize()
                        else Modifier.width((listWidth - 1).dp).fillMaxHeight()
                    val listFocus = LocalFocusManager.current
                    val listFocusPresence = remember { WideListFocusPresence() }
                    LaunchedEffect(detailExpanded) {
                        if (detailExpanded && listFocusPresence.hasFocus) {
                            listFocus.clearFocus(force = true)
                        }
                    }
                    val listModifier =
                        bounds
                            .align(Alignment.CenterStart)
                            .then(
                                if (detailExpanded) {
                                    Modifier.clearAndSetSemantics { hideFromAccessibility() }
                                } else {
                                    Modifier
                                },
                            )
                            .onFocusChanged { listFocusPresence.hasFocus = it.hasFocus }
                            .focusProperties {
                                canFocus = false
                                if (detailExpanded) onEnter = { cancelFocusChange() }
                            }
                            .focusGroup()
                    Box(listModifier) {
                        listPane(listContent)
                        if (detailExpanded) {
                            Spacer(Modifier.matchParentSize().then(WidePaneHitTarget))
                        }
                    }
                    if (listWidth != null && !detailExpanded) {
                        VerticalDivider(
                            modifier =
                                Modifier.align(Alignment.CenterStart)
                                    .offset(x = (listWidth - 1).dp),
                            color = MaterialTheme.colorScheme.outlineVariant,
                        )
                    }
                }
                if (page.showDetail) {
                    val detailModifier =
                        Modifier.fillMaxSize()
                            .padding(
                                start =
                                    if (page.pane.start && listWidth != null && !detailExpanded) {
                                        listWidth.dp
                                    } else {
                                        0.dp
                                    },
                            )
                            .then(if (detailExpanded) WidePaneHitTarget else Modifier)
                    Box(detailModifier) {
                        CompositionLocalProvider(LocalWideDetailExpandHost provides expandHost) {
                            detailPane(detailContent)
                        }
                    }
                }
            }
        }
    }
}

internal class WideDetailExpandHost {
    private var activeTokens by mutableStateOf<Set<Any>>(emptySet())

    val expanded: Boolean
        get() = activeTokens.isNotEmpty()

    fun acquire(): Any = Any().also { token -> activeTokens = activeTokens + token }

    fun release(token: Any) {
        if (token in activeTokens) activeTokens = activeTokens - token
    }
}

internal val LocalWideDetailExpandHost = compositionLocalOf<WideDetailExpandHost?> { null }

private class WideListFocusPresence {
    var hasFocus = false
}

private val WidePaneHitTarget = Modifier.pointerInput(Unit) {}

internal enum class WorkspacePane(val start: Boolean) {
    Start(true),
    ContextualHub(true),
    Detail(false),
    HubDetail(false),
    ExpandedCode(false),
    ImagePreview(false),
}

private data class WorkspacePage(
    val pane: WorkspacePane,
    val composerKey: String?,
    val showDetail: Boolean,
)

private fun workspacePhoneTransition(
    from: WorkspacePage,
    to: WorkspacePage,
): WorkspacePageTransition? {
    val direction =
        when {
            from.pane == WorkspacePane.Detail && to.pane == WorkspacePane.ContextualHub ->
                WorkspacePageDirection.Push
            from.pane == WorkspacePane.ContextualHub && to.pane == WorkspacePane.Detail -> {
                // A search result can leave the contextual hub for a different conversation.
                if (from.composerKey == null || from.composerKey != to.composerKey) return null
                WorkspacePageDirection.Pop
            }
            from.pane.start == to.pane.start -> return null
            from.pane.start -> WorkspacePageDirection.Push
            else -> WorkspacePageDirection.Pop
        }
    return artifactPreviewTransition(
        direction,
        from.pane == WorkspacePane.ImagePreview || to.pane == WorkspacePane.ImagePreview,
    )
}
