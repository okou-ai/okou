package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.actions.OkouFloatingIconButton
import ai.okou.android.designsystem.components.navigationandsearch.OkouTopAppBarDefaults
import ai.okou.android.designsystem.components.navigationandsearch.OkouTopAppBarIconButton
import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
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
val DetailTitleGap = 4.dp
val WorkspaceDetailMaxContentWidth = 720.dp

fun workspaceDetailHorizontalInset(wide: Boolean): Dp = if (wide) 32.dp else 20.dp

fun workspaceDetailTopPadding(wide: Boolean): Dp = if (wide) 24.dp else 16.dp

/**
 * Keep the observers mounted across modal dismissal. A scroll group stays focused when its children
 * exchange focus, so observe both the page and the content inside the scroll group.
 */
@Composable
fun WorkspaceDetailColumn(
    scroll: ScrollState,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.(scrollingBody: Modifier) -> Unit,
) {
    val focus = LocalPaneFocus.current ?: remember { PaneFocus() }
    val body =
        Modifier.widthIn(max = WorkspaceDetailMaxContentWidth)
            .fillMaxWidth()
            .verticalScroll(scroll)
            .then(focus.observer)
            .pageBottomInset()
    CompositionLocalProvider(LocalPaneFocus provides focus) {
        Column(modifier.then(focus.observer)) { content(body) }
    }
}

@Composable
fun WorkspaceDetailEmptyPlaceholder(
    @StringRes label: Int,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier.fillMaxSize().pageInsets().pageBottomInset().padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            stringResource(label),
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
fun AnimatedTitleText(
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
    // Returning to the inbox mounts many titles at once. Only a live rename needs two layers.
    val state =
        if (transitionKey != null && !rememberReducedMotion()) {
            remember(transitionKey, LocalWindowInfo.current.containerSize) {
                MutableTransitionState(text)
            }
        } else null
    state?.targetState = text
    if (state == null || state.isIdle) {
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
    val transition = rememberTransition(state, label = "Chat title transition")
    val driftPx = with(LocalDensity.current) { TitleTransitionDrift.roundToPx() }
    transition.AnimatedContent(
        modifier = modifier.clipToBounds(),
        transitionSpec = {
            val enter =
                fadeIn(tween(TitleEnterFadeMillis, TitleEnterDelayMillis, OkouMotion.decelerate)) +
                    slideInVertically(
                        tween(TitleEnterFadeMillis, TitleEnterDelayMillis, OkouMotion.decelerate),
                    ) {
                        minOf(driftPx, it / 3)
                    }
            val exit =
                fadeOut(tween(TitleExitFadeMillis, easing = OkouMotion.accelerate)) +
                    slideOutVertically(tween(TitleExitFadeMillis, easing = OkouMotion.accelerate)) {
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

/**
 * A detail page's top bar: Material's small top app bar themed as the iOS inline bar
 * ([OkouTopAppBarDefaults]). The bar is the page's colour with no divider by default, as iOS draws
 * it; the title takes the iOS inline title role (Headline, `titleMedium`) and starts 64 dp in after
 * Back, Material's title inset. Back is `arrow-left` in the plain 48 dp [OkouTopAppBarIconButton];
 * a chat page passes [floatingBack] for the opaque, flat round header button.
 */
@Composable
fun WorkspaceDetailTopBar(
    title: String,
    modifier: Modifier = Modifier,
    titleTransitionKey: Any? = null,
    subtitle: (@Composable () -> Unit)? = null,
    titleStyle: TextStyle = OkouTopAppBarDefaults.titleStyle,
    wrapTitle: Boolean = false,
    onBack: (() -> Unit)? = null,
    backLabel: String = stringResource(R.string.okou_back),
    backEnabled: Boolean = true,
    backModifier: Modifier = Modifier,
    backIcon: Int = R.drawable.okou_ic_arrow_back,
    horizontalInset: Dp = 12.dp,
    noBackTitleStartInset: Dp = horizontalInset,
    titleGap: Dp = DetailTitleGap,
    showDivider: Boolean = false,
    containerColor: Color = MaterialTheme.colorScheme.background,
    windowInsets: WindowInsets = WindowInsets(0, 0, 0, 0),
    floatingBack: Boolean = false,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    Column(
        modifier
            .fillMaxWidth()
            .background(containerColor)
            // A chat runs on behind its floating bar, which keeps its own touches.
            .then(if (floatingBack) Modifier.pointerInput(Unit) {} else Modifier)
            .windowInsetsPadding(windowInsets),
    ) {
        Layout(
            modifier = Modifier.fillMaxWidth(),
            content = {
                if (onBack != null && floatingBack) {
                    // A chat page's Back is the opaque, flat round header button (iOS glass).
                    OkouFloatingIconButton(
                        icon = backIcon,
                        contentDescription = backLabel,
                        onClick = onBack,
                        enabled = backEnabled,
                        modifier = Modifier.layoutId(DETAIL_TOP_BAR_BACK).then(backModifier),
                    )
                } else if (onBack != null) {
                    OkouTopAppBarIconButton(
                        icon = backIcon,
                        contentDescription = backLabel,
                        onClick = onBack,
                        modifier = Modifier.layoutId(DETAIL_TOP_BAR_BACK).then(backModifier),
                        enabled = backEnabled,
                    )
                }
                Column(
                    Modifier.layoutId(DETAIL_TOP_BAR_TITLE),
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
                if (backPlaceable != null) startInset + backPlaceable.width + titleGap.roundToPx()
                else noBackTitleStartInset.roundToPx()
            val titleWidth = (contentEnd - titleStart).coerceAtLeast(0)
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
                heading.placeRelative(titleStart, (height - heading.height) / 2)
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

/** Keep controls in place while there is room for a usable content viewport. */
@Composable
fun WorkspaceFormPaneLayout(
    feedback: @Composable () -> Unit,
    minimumBodyHeight: Dp,
    modifier: Modifier = Modifier,
    body: @Composable () -> Unit,
    controls: @Composable () -> Unit,
) {
    val scroll = rememberScrollState()
    BoxWithConstraints(
        modifier.fillMaxSize().pageBottomInset(),
        contentAlignment = Alignment.TopCenter,
    ) {
        val viewportHeight = constraints.maxHeight
        Layout(
            content = {
                Box(Modifier.fillMaxSize()) { body() }
                Column(Modifier.fillMaxWidth()) { controls() }
                Box { feedback() }
            },
            modifier =
                Modifier.widthIn(max = WorkspaceDetailMaxContentWidth)
                    .fillMaxWidth()
                    .verticalScroll(scroll, overscrollEffect = null),
        ) { children, constraints ->
            val loose = constraints.copy(minHeight = 0)
            val group = children[1].measure(loose)
            val bodyHeight =
                maxOf(
                    viewportHeight - group.height,
                    minimumBodyHeight.roundToPx().coerceAtMost(viewportHeight),
                )
            val content =
                children[0].measure(
                    loose.copy(minHeight = bodyHeight, maxHeight = bodyHeight),
                )
            val notice = children[2].measure(loose.copy(maxHeight = viewportHeight))
            layout(constraints.maxWidth, content.height + group.height) {
                content.placeRelative(0, 0)
                group.placeRelative(0, content.height)
                if (notice.height > 0) {
                    // Keep the overlay inside the pane without giving it scroll extent.
                    val viewportTop = scroll.value
                    val visibleBodyBottom = minOf(content.height, viewportTop + viewportHeight)
                    notice.placeRelative(
                        (constraints.maxWidth - notice.width) / 2,
                        (visibleBodyBottom - notice.height).coerceAtLeast(viewportTop),
                    )
                }
            }
        }
    }
}
