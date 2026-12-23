package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.actions.OkouFloatingControlDefaults
import ai.okou.android.designsystem.components.navigationandsearch.OkouSearchBar
import ai.okou.android.designsystem.components.navigationandsearch.OkouSearchBarDefaults
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import android.view.WindowManager
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.DropdownMenuPopupPositionProvider
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.zIndex
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlin.math.roundToInt

val WorkspaceSearchFieldEdge = OkouSearchBarDefaults.HorizontalPadding
val WorkspaceSearchIconSize = OkouSearchBarDefaults.IconSize
val WorkspaceSearchIconGap = OkouSearchBarDefaults.IconSpacing
private val menuIconSlot = 24.dp
private val menuIconInset = (menuIconSlot - OkouIconSize.menu) / 2
private val toolbarSearchGap = 8.dp
private val toolbarActionWidth = 100.dp

@Composable fun workspaceSearchTextStyle() = MaterialTheme.typography.bodyLarge

@Composable
fun workspaceSearchControlHeight(): Dp {
    val lineHeight = workspaceSearchTextStyle().lineHeight
    return with(LocalDensity.current) { maxOf(48.dp, lineHeight.toDp() + 16.dp) }
}

@Composable
private fun workspaceIntegratedSearchControlHeight(): Dp {
    val lineHeight = workspaceSearchTextStyle().lineHeight
    return with(LocalDensity.current) { maxOf(56.dp, lineHeight.toDp() + 16.dp) }
}

@Composable
fun WorkspaceSearchToolbar(
    widthDp: Int,
    listWidth: Int?,
    expansion: () -> Float = { 1f },
    leading: @Composable () -> Unit,
    field: @Composable (Modifier) -> Unit,
    actions: (@Composable (Modifier) -> Unit)? = null,
) {
    val inset = workspaceToolbarInset(widthDp, listWidth)
    val homeEndSpace = toolbarSearchGap + toolbarActionWidth + inset
    val endSpace = lerp(homeEndSpace, 16.dp, expansion())
    Box(Modifier.widthIn(max = 720.dp).fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = TopAppBarDefaults.TopAppBarExpandedHeight)
                .padding(start = inset, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            leading()
            Spacer(Modifier.width(toolbarSearchGap))
            field(Modifier.weight(1f))
            Spacer(Modifier.width(endSpace))
        }
        // Anchor action bounds to the end of the frame as the field's reserve changes.
        actions?.invoke(
            Modifier.width(homeEndSpace).padding(start = toolbarSearchGap, end = inset),
        )
    }
}

/**
 * The search capsule as the inbox and the search page draw it: [OkouSearchBar] (Material's search
 * bar shape on the floating controls' surface, the `search` glyph in placeholder grey 16 dp in). An
 * in-field [leadingAction] (Back) replaces the glyph in the taller integrated field.
 */
@Composable
fun WorkspaceSearchField(
    modifier: Modifier,
    onClick: (() -> Unit)? = null,
    hasTrailingAction: Boolean = false,
    iconOnly: Boolean = false,
    shape: Shape = CircleShape,
    leadingAction: (@Composable () -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val integrated = leadingAction != null
    val height =
        if (integrated) workspaceIntegratedSearchControlHeight() else workspaceSearchControlHeight()
    val startPadding =
        when {
            iconOnly -> 0.dp
            integrated -> 4.dp
            else -> WorkspaceSearchFieldEdge
        }
    val endPadding =
        when {
            iconOnly -> 0.dp
            integrated -> 4.dp
            hasTrailingAction -> 0.dp
            else -> WorkspaceSearchFieldEdge
        }
    val gap = if (integrated) 0.dp else WorkspaceSearchIconGap
    OkouSearchBar(
        modifier = modifier,
        onClick = onClick,
        height = height,
        shape = shape,
        startPadding = startPadding,
        endPadding = endPadding,
        horizontalArrangement = if (iconOnly) Arrangement.Center else Arrangement.spacedBy(gap),
        leading = leadingAction ?: { OkouSearchBarDefaults.SearchIcon() },
        content = content,
    )
}

/**
 * The inbox header, as the iOS sidebar draws it: the workspace switcher ([avatar], logo and name)
 * on the leading edge and the list's actions on the trailing edge, 12 dp apart. There is no search
 * field at rest: as on iOS, search starts from the bottom bar's search button. It opens in place
 * over this header (Android's exception to the iOS search sheet): the home row fades out, Back and
 * the field fade in as the field grows across the header, and system Back, with its predictive
 * gesture, seeks the same transition home. The field's slot is laid out (empty) at rest so the
 * morph has a start width; it is tagged `workspace_search_field`.
 */
@Composable
fun WorkspaceListSearchToolbar(
    widthDp: Int,
    listWidth: Int?,
    transition: Transition<Boolean>,
    avatar: (@Composable () -> Unit)?,
    searchBack: @Composable () -> Unit,
    field: @Composable (Modifier, Boolean) -> Unit,
    actions: @Composable () -> Unit,
    liveSearch: Boolean = transition.targetState,
) {
    val reducedMotion = rememberReducedMotion()
    val expansion =
        transition.animateFloat(
            transitionSpec = { tween(WorkspaceSearchMotionMillis, easing = OkouMotion.standard) },
            label = "Search field width",
        ) { search ->
            if (search) 1f else 0f
        }
    val expanded = { if (reducedMotion) (if (liveSearch) 1f else 0f) else expansion.value }
    val fieldColor = OkouSearchBarDefaults.containerColor
    val fieldEdge = OkouFloatingControlDefaults.edgeColor
    Box(Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
        WorkspaceSearchToolbar(
            widthDp = widthDp,
            listWidth = listWidth,
            expansion = expanded,
            leading = {
                LiveTransitionContent(
                    transition = transition,
                    enterMillis = 150,
                    enterDelayMillis = 60,
                    exitMillis = WorkspacePageExitMillis,
                    modifier =
                        Modifier.size(workspaceSearchControlHeight())
                            .testTag("workspace_search_leading"),
                    contentAlignment = Alignment.Center,
                    liveState = liveSearch,
                ) { search ->
                    if (search) searchBack()
                }
            },
            field = { modifier ->
                LiveTransitionContent(
                    transition = transition,
                    enterMillis = 150,
                    enterDelayMillis = 60,
                    exitMillis = WorkspacePageExitMillis,
                    modifier =
                        modifier
                            .height(workspaceSearchControlHeight())
                            .clip(CircleShape)
                            .drawBehind {
                                val alpha = expanded()
                                val stroke = OkouFloatingControlDefaults.EdgeWidth.toPx()
                                drawRect(fieldColor.copy(alpha = alpha))
                                drawRoundRect(
                                    fieldEdge.copy(alpha = alpha),
                                    topLeft = Offset(stroke / 2, stroke / 2),
                                    size = Size(size.width - stroke, size.height - stroke),
                                    cornerRadius = CornerRadius((size.height - stroke) / 2),
                                    style = Stroke(stroke),
                                )
                            }
                            .testTag("workspace_search_field"),
                    contentAlignment = Alignment.CenterStart,
                    liveState = liveSearch,
                ) { search ->
                    if (search) field(Modifier.fillMaxWidth(), true)
                }
            },
        )
        LiveTransitionVisibility(
            transition = transition,
            enterMillis = 150,
            enterDelayMillis = 100,
            exitMillis = WorkspacePageExitMillis,
            // As LiveTransitionContent does, keep the live layer on top: while search owns the
            // header, the fading home row stays under the field so it cannot take its touches.
            modifier = Modifier.fillMaxWidth().zIndex(if (liveSearch) -1f else 1f),
            liveVisible = !liveSearch,
        ) {
            Row(
                Modifier.fillMaxWidth()
                    .heightIn(min = TopAppBarDefaults.TopAppBarExpandedHeight)
                    .padding(
                        horizontal = workspaceToolbarInset(widthDp, listWidth),
                        vertical = 8.dp,
                    ),
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    avatar?.invoke()
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    actions()
                }
            }
        }
    }
}

fun workspaceToolbarInset(widthDp: Int, listWidth: Int?): Dp =
    when {
        listWidth == 320 -> 10.dp
        listWidth == null && isAtLeastMediumWindowWidth(widthDp) -> 16.dp
        widthDp < 360 -> 8.dp
        else -> 12.dp
    }

/** [leading] stands in for [icon], and [trailing] for the check of the [selected] item. */
data class WorkspaceMenuItem(
    val label: String,
    @DrawableRes val icon: Int? = null,
    val selected: Boolean? = null,
    val enabled: Boolean = true,
    val destructive: Boolean = false,
    val key: Any = label,
    val leading: (@Composable () -> Unit)? = null,
    val trailing: (@Composable () -> Unit)? = null,
    val onClick: () -> Unit,
)

/**
 * A catalog's round filter at the end of its chips: the floating control's fill and edge, as
 * [ai.okou.android.designsystem.components.actions.OkouFloatingIconButton], or the selected
 * container while a filter is [active].
 */
@Composable
fun WorkspaceToolFilterButton(
    active: Boolean,
    stateDescription: String,
    @StringRes contentDescription: Int,
    testTag: String,
    onMenuOpened: () -> Unit,
    focusRequester: FocusRequester = remember { FocusRequester() },
    enabled: Boolean = true,
    separatorBefore: Int? = null,
    menuItems: @Composable (close: () -> Unit) -> List<WorkspaceMenuItem>,
) {
    var menu by remember { mutableStateOf(false) }
    var restoreFocus by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(enabled) {
        if (!enabled) {
            menu = false
            restoreFocus = false
        }
    }
    Box {
        WithButtonFocusOutline(
            if (active) colors.onSecondaryContainer else colors.onSurface,
        ) {
            val container =
                if (active) colors.secondaryContainer
                else OkouFloatingControlDefaults.containerColor
            OutlinedIconButton(
                onClick = {
                    onMenuOpened()
                    menu = true
                },
                enabled = enabled,
                shape = OkouFloatingControlDefaults.shape,
                colors =
                    IconButtonDefaults.outlinedIconButtonColors(
                        containerColor = container,
                        contentColor =
                            if (active) colors.onSecondaryContainer else colors.onSurface,
                        disabledContainerColor = container,
                    ),
                border = OkouFloatingControlDefaults.edge.takeUnless { active },
                modifier =
                    Modifier.size(OkouControl.minimumTarget)
                        .focusRequester(focusRequester)
                        .testTag(testTag)
                        .semantics { this.stateDescription = stateDescription },
            ) {
                Icon(
                    painterResource(R.drawable.okou_ic_filter_list),
                    stringResource(contentDescription),
                )
            }
        }
        val menuOpen = menu && enabled
        fun close() {
            menu = false
            restoreFocus = true
        }
        WorkspaceMenu(
            expanded = menuOpen,
            items = if (menuOpen) menuItems(::close) else emptyList(),
            close = ::close,
            separatorBefore = separatorBefore,
        )
    }
    LaunchedWhenInteractive(menu, restoreFocus, enabled) {
        if (!menu && restoreFocus) {
            restoreFocus = false
            if (enabled) focusRequester.requestFocus()
        }
    }
}

private val WorkspaceMenuOpenProperties = PopupProperties(focusable = true)

private val WorkspaceMenuExitingProperties =
    PopupProperties(
        flags =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
        dismissOnBackPress = false,
        dismissOnClickOutside = false,
    )

private data class WorkspaceMenuSnapshot(
    val items: List<WorkspaceMenuItem>,
    val filter: Boolean,
    val separatorBefore: Int?,
    val separatorsBefore: Set<Int>,
    val showSelectedOnOpen: Boolean,
    val heading: String?,
    val footer: (@Composable () -> Unit)?,
)

private class WorkspaceMenuState {
    var snapshot: WorkspaceMenuSnapshot? = null
    var wasOpen = false
    var visit = 0
}

/**
 * The app's anchored menu. [heading] names what the menu acts on in quiet text above the items, as
 * an iOS context menu's title does; [footer] keeps a message under them. [alignment] is the edge of
 * the anchor the menu lines up with.
 */
@Composable
fun WorkspaceMenu(
    expanded: Boolean,
    items: List<WorkspaceMenuItem>,
    close: () -> Unit,
    filter: Boolean = false,
    separatorBefore: Int? = null,
    separatorsBefore: Set<Int> = emptySet(),
    showSelectedOnOpen: Boolean = false,
    heading: String? = null,
    footer: (@Composable () -> Unit)? = null,
    alignment: Alignment.Horizontal = Alignment.End,
    back: () -> Unit = close,
) {
    val resumed = rememberDestinationResumed()
    val reducedMotion = rememberReducedMotion()
    val open = resumed && expanded && items.isNotEmpty()
    val menuState = remember { WorkspaceMenuState() }
    val latestOpen = rememberUpdatedState(open)
    if (!resumed || (reducedMotion && !open)) {
        SideEffect {
            menuState.snapshot = null
            menuState.wasOpen = false
        }
        return
    }
    val currentSnapshot =
        if (open)
            WorkspaceMenuSnapshot(
                items,
                filter,
                separatorBefore,
                separatorsBefore,
                showSelectedOnOpen,
                heading,
                footer,
            )
        else null
    val rendered = currentSnapshot ?: menuState.snapshot
    val visit = if (open && !menuState.wasOpen) menuState.visit + 1 else menuState.visit
    SideEffect {
        if (currentSnapshot != null) menuState.snapshot = currentSnapshot
        menuState.wasOpen = open
        menuState.visit = visit
    }
    if (rendered == null) return
    val window = currentWindowSizeDp()
    val density = LocalDensity.current
    val position =
        remember(density, alignment) {
            with(density) {
                WorkspaceMenuPosition(
                    12.dp.roundToPx(),
                    8.dp.roundToPx(),
                    4.dp.roundToPx(),
                    alignment,
                )
            }
        }
    DropdownMenuPopup(
        expanded = open,
        onDismissRequest = { if (latestOpen.value) close() },
        popupPositionProvider = position,
        properties = if (open) WorkspaceMenuOpenProperties else WorkspaceMenuExitingProperties,
    ) {
        DisposableEffect(Unit) {
            onDispose {
                if (!latestOpen.value) {
                    menuState.snapshot = null
                }
            }
        }
        // PopupLayout clears its ViewTreeNavigationEventDispatcherOwner while exiting as
        // FLAG_NOT_FOCUSABLE and restores it in Popup's SideEffect after subcomposition.
        // Retain the popup's dispatcher owner across its lifetime so mid-exit reopen can
        // reattach NavigationBackHandler immediately.
        val currentBackOwner = LocalNavigationEventDispatcherOwner.current
        val popupBackOwner = remember { currentBackOwner } ?: currentBackOwner
        if (open && popupBackOwner != null) {
            CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides popupBackOwner) {
                NavigationBackHandler(
                    rememberNavigationEventState(NavigationEventInfo.None),
                    onBackCompleted = back,
                )
            }
        }
        Surface(
            modifier =
                Modifier.width((window.width - 24).coerceIn(1, 244).dp)
                    .heightIn(max = (window.height - 80).coerceAtLeast(48).dp)
                    .then(
                        if (open) Modifier.testTag("workspace_popup")
                        else Modifier.clearAndSetSemantics { hideFromAccessibility() },
                    ),
            shape = MenuDefaults.shape,
            color = MenuDefaults.containerColor,
            tonalElevation = MenuDefaults.TonalElevation,
            shadowElevation = MenuDefaults.ShadowElevation,
            // At night the menu's fill is the sidebar's own color and a shadow does not show on
            // black, so the edge is what separates a menu from the page under it.
            border = OkouFloatingControlDefaults.edge,
        ) {
            key(visit, rendered.filter) {
                WorkspaceMenuItems(
                    rendered.items,
                    rendered.filter,
                    close,
                    back,
                    rendered.separatorBefore,
                    rendered.separatorsBefore,
                    rendered.showSelectedOnOpen,
                    rendered.heading,
                    rendered.footer,
                    interactive = open,
                )
            }
        }
    }
}

@Composable
private fun WorkspaceMenuItems(
    items: List<WorkspaceMenuItem>,
    filter: Boolean,
    close: () -> Unit,
    back: () -> Unit,
    separatorBefore: Int?,
    separatorsBefore: Set<Int>,
    showSelectedOnOpen: Boolean,
    heading: String?,
    footer: (@Composable () -> Unit)?,
    interactive: Boolean,
) {
    val inputMode = LocalInputModeManager.current.inputMode
    val popupFocus = remember { FocusRequester() }
    val itemKeys =
        remember(items) {
            val counts = HashMap<Any, Int>(items.size)
            items.map { item ->
                val count = counts.getOrDefault(item.key, 0)
                counts[item.key] = count + 1
                item.key to count
            }
        }
    val requesters = remember { HashMap<Pair<Any, Int>, FocusRequester>() }
    val itemFocus =
        remember(itemKeys) {
            itemKeys.map { key -> requesters.getOrPut(key) { FocusRequester() } }
        }
    SideEffect { requesters.keys.retainAll(itemKeys.toHashSet()) }
    val enabled = items.indices.filter { items[it].enabled }
    var focusedKey by remember { mutableStateOf<Pair<Any, Int>?>(null) }
    val focusedIndex = focusedKey?.let(itemKeys::indexOf) ?: -1
    // The item the person is on: opened at, moved to or activated. An action can disable the items
    // and bring them back one at a time, so focus may wait on another one before it returns here.
    var chosenKey by remember { mutableStateOf<Pair<Any, Int>?>(null) }
    var appliedOpeningFocus by remember { mutableStateOf(false) }
    val openingKey = remember {
        if (showSelectedOnOpen)
            items.indexOfFirst { it.selected == true }.takeIf { it >= 0 }?.let(itemKeys::get)
        else null
    }
    val openingIndex = openingKey?.let(itemKeys::indexOf) ?: -1
    val scroll = rememberScrollState()
    var selectedTop by remember { mutableIntStateOf(-1) }
    var selectionPositioned by remember { mutableStateOf(openingKey == null) }
    val waitingForOpeningPlacement = !selectionPositioned && openingIndex >= 0
    val containerFocusable =
        interactive &&
            (inputMode == InputMode.Touch || enabled.isEmpty() || waitingForOpeningPlacement)
    LaunchedEffect(interactive, selectedTop) {
        if (interactive && selectedTop >= 0) {
            // Position a long menu before asking its selected item to take keyboard focus.
            scroll.scrollTo(selectedTop)
            selectionPositioned = true
        }
    }
    LaunchedEffect(interactive, containerFocusable, itemKeys, enabled) {
        if (!interactive) return@LaunchedEffect
        val chosenIndex = chosenKey?.let(itemKeys::indexOf)?.takeIf { it in enabled }
        if (containerFocusable) {
            // The popup can receive Back even before an option is available.
            popupFocus.requestFocus()
        } else if (!appliedOpeningFocus && openingIndex in enabled) {
            // The selected option may start outside the popup's viewport.
            withFrameNanos {}
            appliedOpeningFocus = true
            chosenKey = openingKey
            itemFocus[openingIndex].requestFocus()
        } else if (focusedIndex !in enabled || chosenIndex != null && chosenIndex != focusedIndex) {
            appliedOpeningFocus = true
            itemFocus[chosenIndex ?: enabled.first()].requestFocus()
        }
    }

    Column(
        Modifier.onPreviewKeyEvent { event ->
                if (!interactive) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Escape -> {
                        if (event.type == KeyEventType.KeyUp && !event.nativeKeyEvent.isCanceled)
                            back()
                        true
                    }
                    Key.Tab -> {
                        if (event.type == KeyEventType.KeyUp && !event.nativeKeyEvent.isCanceled)
                            close()
                        true
                    }
                    Key.DirectionUp,
                    Key.DirectionDown,
                    Key.MoveHome,
                    Key.MoveEnd -> {
                        if (event.type == KeyEventType.KeyDown && enabled.isNotEmpty()) {
                            val position = enabled.indexOf(focusedIndex)
                            val next =
                                when (event.key) {
                                    Key.MoveHome -> enabled.first()
                                    Key.MoveEnd -> enabled.last()
                                    Key.DirectionUp ->
                                        if (position <= 0) enabled.last() else enabled[position - 1]
                                    else -> enabled[(position + 1) % enabled.size]
                                }
                            chosenKey = itemKeys[next]
                            itemFocus[next].requestFocus()
                        }
                        true
                    }
                    else -> false
                }
            }
            .focusProperties { canFocus = containerFocusable }
            .focusRequester(popupFocus)
            .focusTarget(),
    ) {
        Column(
            Modifier.weight(1f, fill = false).verticalScroll(scroll).padding(vertical = 8.dp),
        ) {
            val row: @Composable (Int) -> Unit = { index ->
                val itemKey = itemKeys[index]
                val openAtItem =
                    if (interactive && itemKey == openingKey) {
                        Modifier.onPlaced {
                            if (selectedTop < 0) {
                                selectedTop = it.positionInParent().y.roundToInt().coerceAtLeast(0)
                            }
                        }
                    } else Modifier
                WorkspaceMenuRow(
                    items[index],
                    openAtItem.focusRequester(itemFocus[index]).onFocusChanged {
                        if (it.isFocused) focusedKey = itemKey
                        else if (focusedKey == itemKey) focusedKey = null
                    },
                    focused =
                        interactive && inputMode == InputMode.Keyboard && focusedKey == itemKey,
                    interactive = interactive,
                    onClick = {
                        chosenKey = itemKey
                        items[index].onClick()
                    },
                )
            }
            if (heading != null) {
                Text(
                    heading,
                    Modifier.padding(start = 12.dp, top = 4.dp, end = 12.dp, bottom = 8.dp)
                        .testTag("workspace_menu_heading")
                        .semantics { this.heading() },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (filter) {
                key(itemKeys[0]) { row(0) }
                HorizontalDivider(Modifier.padding(horizontal = 6.dp, vertical = 5.dp))
                Column(Modifier.selectableGroup()) {
                    for (index in 1 until items.lastIndex) key(itemKeys[index]) { row(index) }
                }
                HorizontalDivider(Modifier.padding(horizontal = 6.dp, vertical = 5.dp))
                key(itemKeys.last()) { row(items.lastIndex) }
            } else {
                for (index in items.indices) {
                    if (index == separatorBefore || index in separatorsBefore)
                        HorizontalDivider(Modifier.padding(horizontal = 6.dp, vertical = 5.dp))
                    key(itemKeys[index]) { row(index) }
                }
            }
        }
        footer?.invoke()
    }
}

@Composable
private fun WorkspaceMenuRow(
    item: WorkspaceMenuItem,
    modifier: Modifier,
    focused: Boolean,
    interactive: Boolean,
    onClick: () -> Unit,
) {
    val (label, icon, selected, enabled, destructive) = item
    val gesture =
        when {
            !interactive -> Modifier
            selected == null ->
                Modifier.clickable(
                    interactionSource = null,
                    indication = settingsRowRipple,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
            else ->
                Modifier.selectable(
                    selected = selected,
                    interactionSource = null,
                    indication = settingsRowRipple,
                    enabled = enabled,
                    role = Role.RadioButton,
                    onClick = onClick,
                )
        }
    val colors = MaterialTheme.colorScheme
    val foreground = if (destructive) colors.error else colors.onSurface
    val disabledColors = MenuDefaults.itemColors()
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .then(if (focused) Modifier.border(2.dp, colors.onSurface, shape) else Modifier)
            .then(gesture)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (item.leading != null) item.leading.invoke()
        else if (icon != null) {
            Icon(
                painterResource(icon),
                null,
                // The 20 dp Lucide glyph centred in Material's 24 dp menu icon slot.
                Modifier.size(menuIconSlot)
                    .testTag("workspace_menu_leading_icon")
                    .padding(menuIconInset),
                tint = if (enabled) foreground else disabledColors.disabledLeadingIconColor,
            )
        }
        Text(
            label,
            Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) foreground else disabledColors.disabledTextColor,
        )
        if (item.trailing != null) item.trailing.invoke()
        else if (selected == true) {
            Icon(
                painterResource(R.drawable.okou_ic_check),
                null,
                Modifier.size(menuIconSlot).padding(menuIconInset),
                tint = if (enabled) foreground else disabledColors.disabledTrailingIconColor,
            )
        }
    }
}

internal fun calculateMenuTransformOrigin(
    anchorBounds: IntRect,
    menuBounds: IntRect,
): TransformOrigin {
    val pivotX =
        when {
            menuBounds.left >= anchorBounds.right -> 0f
            menuBounds.right <= anchorBounds.left -> 1f
            menuBounds.width == 0 -> 0f
            else -> {
                val intersectionCenter =
                    (maxOf(anchorBounds.left, menuBounds.left) +
                        minOf(anchorBounds.right, menuBounds.right)) / 2
                (intersectionCenter - menuBounds.left).toFloat() / menuBounds.width
            }
        }
    val pivotY =
        when {
            menuBounds.top >= anchorBounds.bottom -> 0f
            menuBounds.bottom <= anchorBounds.top -> 1f
            menuBounds.height == 0 -> 0f
            else -> {
                val intersectionCenter =
                    (maxOf(anchorBounds.top, menuBounds.top) +
                        minOf(anchorBounds.bottom, menuBounds.bottom)) / 2
                (intersectionCenter - menuBounds.top).toFloat() / menuBounds.height
            }
        }
    return TransformOrigin(pivotX, pivotY)
}

private class WorkspaceMenuPosition(
    private val edge: Int,
    private val topEdge: Int,
    private val gap: Int,
    private val alignment: Alignment.Horizontal,
) : DropdownMenuPopupPositionProvider {
    override var transformOrigin by mutableStateOf(TransformOrigin.Center)
        private set

    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val width = popupContentSize.width
        val height = popupContentSize.height
        val aligned =
            anchorBounds.left + alignment.align(width, anchorBounds.width, layoutDirection)
        val below = anchorBounds.bottom + gap
        val bottom = windowSize.height - edge - height
        val vertical = if (below <= bottom) below else anchorBounds.top - gap - height
        val offset =
            IntOffset(
                aligned.coerceIn(edge, maxOf(edge, windowSize.width - edge - width)),
                vertical.coerceIn(topEdge, maxOf(topEdge, bottom)),
            )
        transformOrigin =
            calculateMenuTransformOrigin(anchorBounds, IntRect(offset, popupContentSize))
        return offset
    }
}
