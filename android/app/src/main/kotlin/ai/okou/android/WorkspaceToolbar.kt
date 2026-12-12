package ai.okou.android

import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.canMarkAllRead
import ai.okou.android.chat.icon
import ai.okou.android.chat.label
import ai.okou.android.updates.UpdateToolbarAction
import ai.okou.android.updates.UpdateToolbarButton
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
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
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlin.math.roundToInt

private val searchFieldEdge = 12.dp
private val searchIconSize = 20.dp
private val searchIconGap = 8.dp
private val menuIconSlot = 24.dp
private val toolbarSearchGap = 8.dp
private val toolbarActionWidth = 100.dp

@Composable internal fun workspaceSearchTextStyle() = MaterialTheme.typography.bodyLarge

@Composable
internal fun Modifier.workspaceSearchFocusOutline(shape: Shape): Modifier =
    updateFocusOutline(shape, MaterialTheme.colorScheme.onBackground, keyboardOnly = true)

@Composable
internal fun workspaceSearchControlHeight(): Dp {
    val lineHeight = workspaceSearchTextStyle().lineHeight
    return with(LocalDensity.current) { maxOf(48.dp, lineHeight.toDp() + 16.dp) }
}

@Composable
private fun workspaceIntegratedSearchControlHeight(): Dp {
    val lineHeight = workspaceSearchTextStyle().lineHeight
    return with(LocalDensity.current) { maxOf(56.dp, lineHeight.toDp() + 16.dp) }
}

@Composable
internal fun WorkspaceSearchToolbar(
    widthDp: Int,
    listWidth: Int?,
    expansion: () -> Float = { 1f },
    leading: @Composable () -> Unit,
    field: @Composable (Modifier) -> Unit,
    actions: (@Composable (Modifier) -> Unit)? = null,
) {
    val inset =
        when {
            listWidth == 320 -> 10.dp
            listWidth == null && isAtLeastMediumWindowWidth(widthDp) -> 16.dp
            widthDp < 360 -> 8.dp
            else -> 12.dp
        }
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

@Composable
internal fun WorkspaceSearchField(
    modifier: Modifier,
    onClick: (() -> Unit)? = null,
    hasTrailingAction: Boolean = false,
    iconOnly: Boolean = false,
    shape: Shape = CircleShape,
    leadingAction: (@Composable () -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val integrated = leadingAction != null
    val height =
        if (integrated) workspaceIntegratedSearchControlHeight() else workspaceSearchControlHeight()
    val startPadding =
        when {
            iconOnly -> 0.dp
            integrated -> 4.dp
            else -> searchFieldEdge
        }
    val endPadding =
        when {
            iconOnly -> 0.dp
            integrated -> 4.dp
            hasTrailingAction -> 0.dp
            else -> searchFieldEdge
        }
    val gap = if (integrated) 0.dp else searchIconGap
    Row(
        modifier
            .height(height)
            .clip(shape)
            .background(colors.surfaceContainerHigh)
            .then(
                if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick)
                else Modifier,
            )
            .padding(start = startPadding, end = endPadding),
        horizontalArrangement = if (iconOnly) Arrangement.Center else Arrangement.spacedBy(gap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingAction != null) {
            leadingAction()
        } else {
            Icon(
                painterResource(R.drawable.ic_search),
                contentDescription = null,
                modifier = Modifier.size(searchIconSize),
                tint = colors.onSurface,
            )
        }
        content()
    }
}

@Composable
internal fun WorkspaceListSearchToolbar(
    widthDp: Int,
    listWidth: Int?,
    transition: Transition<Boolean>,
    avatar: (@Composable () -> Unit)?,
    searchBack: @Composable () -> Unit,
    field: @Composable (Modifier, Boolean) -> Unit,
    actions: @Composable () -> Unit,
    liveSearch: Boolean = transition.targetState,
    previews: WorkspaceSearchPreviews? = null,
) {
    val reducedMotion = rememberReducedMotion()
    val expansion =
        transition.animateFloat(
            transitionSpec = { tween(WorkspaceSearchMotionMillis, easing = OkouMotion.Standard) },
            label = "Search field width",
        ) { search ->
            if (search) 1f else 0f
        }
    WorkspaceSearchToolbar(
        widthDp = widthDp,
        listWidth = listWidth,
        expansion = { if (reducedMotion) (if (liveSearch) 1f else 0f) else expansion.value },
        leading = {
            WorkspaceTransitionSnapshotHost(
                transition = transition,
                enterMillis = 150,
                enterDelayMillis = 60,
                exitMillis = WorkspacePageExitMillis,
                modifier =
                    Modifier.size(workspaceSearchControlHeight())
                        .testTag("workspace_search_leading"),
                contentAlignment = Alignment.Center,
                liveState = liveSearch,
                homePreview = previews?.leading,
            ) { search ->
                if (search) searchBack()
                else if (avatar != null) avatar()
                else
                    Box(
                        Modifier.fillMaxSize()
                            .background(
                                MaterialTheme.colorScheme.surfaceContainerHigh,
                                CircleShape,
                            ),
                    )
            }
        },
        field = { modifier ->
            WorkspaceTransitionSnapshotHost(
                transition = transition,
                enterMillis = 150,
                enterDelayMillis = 60,
                exitMillis = WorkspacePageExitMillis,
                modifier =
                    modifier
                        .height(workspaceSearchControlHeight())
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
                contentAlignment = Alignment.CenterStart,
                fillMaxSize = false,
                liveState = liveSearch,
                homePreview = previews?.entryField,
            ) { search ->
                field(Modifier.fillMaxWidth(), search)
            }
        },
        actions = { modifier ->
            WorkspaceTransitionVisibilitySnapshotHost(
                transition = transition,
                visible = { !it },
                enterMillis = 150,
                enterDelayMillis = 100,
                exitMillis = WorkspacePageExitMillis,
                modifier = modifier,
                liveVisible = !liveSearch,
                homePreview = previews?.actions,
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    actions()
                }
            }
        },
    )
}

@Composable
internal fun WorkspaceSearchEntry(
    modifier: Modifier,
    searchFocus: FocusRequester,
    onSearchFocusChanged: (Boolean) -> Unit,
    openSearch: () -> Unit,
) {
    val label = stringResource(R.string.chat_search_workspace)
    BoxWithConstraints(modifier) {
        val style = workspaceSearchTextStyle()
        val em = with(LocalDensity.current) { style.fontSize.toDp() }
        val textWidth = maxWidth - searchFieldEdge * 2 - searchIconSize - searchIconGap
        val iconOnly = textWidth < em * 2
        WorkspaceSearchField(
            Modifier.fillMaxWidth()
                .focusRequester(searchFocus)
                .focusProperties { canFocus = true }
                .onFocusChanged { onSearchFocusChanged(it.isFocused) }
                .workspaceSearchFocusOutline(CircleShape)
                .testTag("workspace_search_entry")
                .semantics { contentDescription = label },
            onClick = openSearch,
            iconOnly = iconOnly,
        ) {
            if (!iconOnly) {
                Text(
                    if (textWidth < em * 5) stringResource(R.string.chat_search_short) else label,
                    Modifier.padding(vertical = 8.dp).clearAndSetSemantics {},
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = style,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun WorkspaceToolbarActions(
    showFilter: Boolean,
    listState: State<ChatListUiState>,
    selectFilter: ((ChatListFilter) -> Unit)?,
    markAllRead: (() -> Unit)?,
    update: UpdateToolbarAction?,
    filterFocus: FocusRequester,
    settingsFocus: FocusRequester,
    openSettings: ((restoreFocus: Boolean) -> Unit)?,
    openProjectCreation: ((restoreFocus: Boolean) -> Unit)?,
) {
    val hasUpdate = update != null
    val canOpenFilter = selectFilter != null || openProjectCreation != null
    var menu by remember { mutableStateOf<WorkspaceMenuPage?>(null) }
    var restoreMenuFocus by remember { mutableStateOf<FocusRequester?>(null) }
    var filterFocused by remember { mutableStateOf(false) }
    var anchorFocused by remember { mutableStateOf(false) }
    var restoreMenuAnchor by remember { mutableStateOf(false) }
    val settingsAnchor =
        Modifier.size(48.dp).focusRequester(settingsFocus).onFocusChanged {
            anchorFocused = it.isFocused
        }
    val colors = MaterialTheme.colorScheme
    val filter by
        remember(listState) {
            derivedStateOf(structuralEqualityPolicy()) { listState.value.filter }
        }
    val currentFilter = stringResource(filter.label())
    val activeMenu = menu?.takeIf {
        when (it) {
            WorkspaceMenuPage.Filter -> showFilter && canOpenFilter
            WorkspaceMenuPage.Overflow -> hasUpdate
        }
    }

    fun closeMenu() {
        restoreMenuFocus =
            if (hasUpdate || activeMenu == WorkspaceMenuPage.Overflow) settingsFocus
            else filterFocus
        menu = null
    }
    LaunchedEffect(menu, activeMenu, showFilter, hasUpdate) {
        if (menu != null && activeMenu == null) {
            if (menu == WorkspaceMenuPage.Overflow && restoreMenuAnchor)
                restoreMenuFocus = settingsFocus
            menu = null
        } else if (menu == null && restoreMenuFocus != null) {
            val target =
                if (restoreMenuFocus === filterFocus && (!showFilter || hasUpdate)) settingsFocus
                else restoreMenuFocus
            target?.requestFocus()
            restoreMenuFocus = null
        }
    }

    val menuContent =
        @Composable {
            activeMenu?.let { page ->
                val items = buildList {
                    if (page == WorkspaceMenuPage.Overflow) {
                        if (hasUpdate && showFilter) {
                            add(
                                WorkspaceMenuItem(
                                    stringResource(R.string.chat_filter),
                                    R.drawable.ic_filter_list,
                                    enabled = canOpenFilter,
                                ) {
                                    menu = WorkspaceMenuPage.Filter
                                },
                            )
                        }
                        add(
                            WorkspaceMenuItem(
                                stringResource(R.string.settings),
                                R.drawable.ic_settings,
                                enabled = openSettings != null,
                            ) {
                                menu = null
                                openSettings?.invoke(restoreMenuAnchor)
                            },
                        )
                    } else {
                        add(
                            WorkspaceMenuItem(
                                stringResource(R.string.chat_mark_all_read),
                                R.drawable.ic_done_all,
                                enabled =
                                    markAllRead != null &&
                                        remember(listState) {
                                                derivedStateOf(structuralEqualityPolicy()) {
                                                    listState.value.canMarkAllRead()
                                                }
                                            }
                                            .value,
                            ) {
                                closeMenu()
                                markAllRead?.invoke()
                            },
                        )
                        for (choice in ChatListFilter.entries) {
                            add(
                                WorkspaceMenuItem(
                                    stringResource(choice.label()),
                                    icon = choice.icon(),
                                    selected = filter == choice,
                                    enabled = selectFilter != null,
                                ) {
                                    selectFilter?.invoke(choice)
                                    closeMenu()
                                },
                            )
                        }
                        add(
                            WorkspaceMenuItem(
                                stringResource(R.string.chat_project_create),
                                R.drawable.ic_create_new_folder,
                                enabled = openProjectCreation != null,
                            ) {
                                menu = null
                                openProjectCreation?.invoke(restoreMenuAnchor)
                            },
                        )
                    }
                }
                WorkspaceMenu(
                    items,
                    close = ::closeMenu,
                    filter = page == WorkspaceMenuPage.Filter,
                ) {
                    if (hasUpdate && activeMenu == WorkspaceMenuPage.Filter) {
                        menu = WorkspaceMenuPage.Overflow
                    } else {
                        closeMenu()
                    }
                }
            }
        }
    if (update == null) {
        if (showFilter) {
            Box {
                WithButtonFocusOutline(colors.onSurface) {
                    IconButton(
                        onClick = {
                            restoreMenuAnchor = filterFocused
                            menu = WorkspaceMenuPage.Filter
                        },
                        enabled = canOpenFilter,
                        colors =
                            IconButtonDefaults.iconButtonColors(contentColor = colors.onSurface),
                        modifier =
                            Modifier.size(48.dp)
                                .focusRequester(filterFocus)
                                .onFocusChanged { filterFocused = it.isFocused }
                                .semantics { stateDescription = currentFilter },
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_filter_list),
                            stringResource(R.string.chat_filter),
                        )
                    }
                }
                if (activeMenu == WorkspaceMenuPage.Filter) menuContent()
            }
        }
    } else {
        UpdateToolbarButton(update, height = workspaceSearchControlHeight())
    }
    if (hasUpdate) {
        Box {
            WithButtonFocusOutline(colors.onSurface) {
                IconButton(
                    modifier =
                        settingsAnchor.semantics {
                            if (showFilter) stateDescription = currentFilter
                        },
                    colors = IconButtonDefaults.iconButtonColors(contentColor = colors.onSurface),
                    onClick = {
                        restoreMenuAnchor = anchorFocused
                        menu = WorkspaceMenuPage.Overflow
                    },
                ) {
                    Icon(
                        painterResource(R.drawable.ic_more_horiz),
                        stringResource(R.string.chat_more_actions),
                    )
                }
            }
            menuContent()
        }
    } else {
        WithButtonFocusOutline(colors.onSurface) {
            IconButton(
                modifier = settingsAnchor,
                onClick = { openSettings?.invoke(anchorFocused) },
                enabled = openSettings != null,
                colors = IconButtonDefaults.iconButtonColors(contentColor = colors.onSurface),
            ) {
                Icon(painterResource(R.drawable.ic_settings), stringResource(R.string.settings))
            }
        }
    }
}

private enum class WorkspaceMenuPage {
    Overflow,
    Filter,
}

internal data class WorkspaceMenuItem(
    val label: String,
    @DrawableRes val icon: Int? = null,
    val selected: Boolean? = null,
    val enabled: Boolean = true,
    val destructive: Boolean = false,
    val key: Any = label,
    val onClick: () -> Unit,
)

@Composable
internal fun WorkspaceToolFilterButton(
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
            IconButton(
                onClick = {
                    onMenuOpened()
                    menu = true
                },
                enabled = enabled,
                colors =
                    IconButtonDefaults.iconButtonColors(
                        containerColor =
                            if (active) colors.secondaryContainer else Color.Transparent,
                        contentColor =
                            if (active) colors.onSecondaryContainer else colors.onSurfaceVariant,
                    ),
                modifier =
                    Modifier.focusRequester(focusRequester).testTag(testTag).semantics {
                        this.stateDescription = stateDescription
                    },
            ) {
                Icon(
                    painterResource(R.drawable.ic_filter_list),
                    stringResource(contentDescription),
                )
            }
        }
        if (menu && enabled) {
            fun close() {
                menu = false
                restoreFocus = true
            }
            WorkspaceMenu(
                menuItems(::close),
                close = ::close,
                separatorBefore = separatorBefore,
            )
        }
    }
    LaunchedEffect(menu, restoreFocus, enabled) {
        if (!menu && restoreFocus) {
            restoreFocus = false
            if (enabled) focusRequester.requestFocus()
        }
    }
}

@Composable
internal fun WorkspaceMenu(
    items: List<WorkspaceMenuItem>,
    close: () -> Unit,
    filter: Boolean = false,
    separatorBefore: Int? = null,
    showSelectedOnOpen: Boolean = false,
    back: () -> Unit = close,
) {
    if (items.isEmpty()) return
    val window = currentWindowSizeDp()
    val density = LocalDensity.current
    val position =
        remember(density) {
            with(density) {
                WorkspaceMenuPosition(12.dp.roundToPx(), 8.dp.roundToPx(), 4.dp.roundToPx())
            }
        }
    Popup(
        popupPositionProvider = position,
        onDismissRequest = close,
        properties = PopupProperties(focusable = true),
    ) {
        NavigationBackHandler(
            rememberNavigationEventState(NavigationEventInfo.None),
            onBackCompleted = back,
        )
        Surface(
            modifier =
                Modifier.width((window.width - 24).coerceIn(1, 244).dp)
                    .heightIn(max = (window.height - 80).coerceAtLeast(48).dp)
                    .testTag("workspace_popup"),
            shape = MenuDefaults.shape,
            color = MenuDefaults.containerColor,
            tonalElevation = MenuDefaults.TonalElevation,
            shadowElevation = MenuDefaults.ShadowElevation,
        ) {
            key(filter) {
                WorkspaceMenuItems(items, filter, close, back, separatorBefore, showSelectedOnOpen)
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
    showSelectedOnOpen: Boolean,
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
        inputMode == InputMode.Touch || enabled.isEmpty() || waitingForOpeningPlacement
    LaunchedEffect(selectedTop) {
        if (selectedTop >= 0) {
            // Position a long menu before asking its selected item to take keyboard focus.
            scroll.scrollTo(selectedTop)
            selectionPositioned = true
        }
    }
    LaunchedEffect(containerFocusable, itemKeys, enabled) {
        if (containerFocusable) {
            // The popup can receive Back even before an option is available.
            popupFocus.requestFocus()
        } else if (!appliedOpeningFocus && openingIndex in enabled) {
            // The selected option may start outside the popup's viewport.
            withFrameNanos {}
            appliedOpeningFocus = true
            itemFocus[openingIndex].requestFocus()
        } else if (focusedIndex !in enabled) {
            appliedOpeningFocus = true
            itemFocus[enabled.first()].requestFocus()
        }
    }

    Column(
        Modifier.onPreviewKeyEvent { event ->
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
                            itemFocus[next].requestFocus()
                        }
                        true
                    }
                    else -> false
                }
            }
            .focusProperties { canFocus = containerFocusable }
            .focusRequester(popupFocus)
            .focusTarget()
            .verticalScroll(scroll)
            .padding(vertical = 8.dp),
    ) {
        val row: @Composable (Int) -> Unit = { index ->
            val itemKey = itemKeys[index]
            val openAtItem =
                if (itemKey == openingKey) {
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
                focused = inputMode == InputMode.Keyboard && focusedKey == itemKey,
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
                if (index == separatorBefore)
                    HorizontalDivider(Modifier.padding(horizontal = 6.dp, vertical = 5.dp))
                key(itemKeys[index]) { row(index) }
            }
        }
    }
}

@Composable
private fun WorkspaceMenuRow(item: WorkspaceMenuItem, modifier: Modifier, focused: Boolean) {
    val (label, icon, selected, enabled, destructive, _, onClick) = item
    val gesture =
        if (selected == null) Modifier.clickable(enabled, role = Role.Button, onClick = onClick)
        else Modifier.selectable(selected, enabled, role = Role.RadioButton, onClick = onClick)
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
        if (icon != null) {
            Icon(
                painterResource(icon),
                null,
                Modifier.size(menuIconSlot).testTag("workspace_menu_leading_icon"),
                tint = if (enabled) foreground else disabledColors.disabledLeadingIconColor,
            )
        }
        Text(
            label,
            Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) foreground else disabledColors.disabledTextColor,
        )
        if (selected == true) {
            Icon(
                painterResource(R.drawable.ic_check),
                null,
                Modifier.size(24.dp),
                tint = if (enabled) foreground else disabledColors.disabledTrailingIconColor,
            )
        }
    }
}

private class WorkspaceMenuPosition(
    private val edge: Int,
    private val topEdge: Int,
    private val gap: Int,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val width = popupContentSize.width
        val height = popupContentSize.height
        val endAligned =
            if (layoutDirection == LayoutDirection.Ltr) anchorBounds.right - width
            else anchorBounds.left
        val below = anchorBounds.bottom + gap
        val bottom = windowSize.height - edge - height
        val vertical = if (below <= bottom) below else anchorBounds.top - gap - height
        return IntOffset(
            endAligned.coerceIn(edge, maxOf(edge, windowSize.width - edge - width)),
            vertical.coerceIn(topEdge, maxOf(topEdge, bottom)),
        )
    }
}
