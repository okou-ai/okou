package ai.okou.android

import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.canMarkAllRead
import ai.okou.android.chat.icon
import ai.okou.android.chat.label
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.updates.UpdateToolbarAction
import ai.okou.android.updates.UpdateToolbarButton
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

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
        val chromeWidth =
            WorkspaceSearchFieldEdge * 2 + WorkspaceSearchIconSize + WorkspaceSearchIconGap
        val textWidth = maxWidth - chromeWidth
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
    LaunchedEffect(menu, activeMenu) {
        if (menu != null && activeMenu == null) {
            if (menu == WorkspaceMenuPage.Overflow && restoreMenuAnchor)
                restoreMenuFocus = settingsFocus
            menu = null
        }
    }
    LaunchedWhenInteractive(menu, showFilter, hasUpdate, restoreMenuFocus) {
        if (menu == null && restoreMenuFocus != null) {
            val target =
                if (restoreMenuFocus === filterFocus && (!showFilter || hasUpdate)) settingsFocus
                else restoreMenuFocus
            target?.requestFocus()
            restoreMenuFocus = null
        }
    }

    val menuContent: @Composable (Boolean) -> Unit = { expanded ->
        val openMenu = expanded && activeMenu != null
        val items =
            if (!openMenu) emptyList()
            else
                buildList {
                    if (activeMenu == WorkspaceMenuPage.Overflow) {
                        if (hasUpdate && showFilter) {
                            add(
                                WorkspaceMenuItem(
                                    stringResource(R.string.chat_filter),
                                    UiR.drawable.okou_ic_filter_list,
                                    enabled = canOpenFilter,
                                ) {
                                    menu = WorkspaceMenuPage.Filter
                                },
                            )
                        }
                        add(
                            WorkspaceMenuItem(
                                stringResource(R.string.settings),
                                UiR.drawable.okou_ic_settings,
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
            expanded = openMenu,
            items = items,
            close = ::closeMenu,
            filter = activeMenu == WorkspaceMenuPage.Filter,
        ) {
            if (hasUpdate && activeMenu == WorkspaceMenuPage.Filter) {
                menu = WorkspaceMenuPage.Overflow
            } else {
                closeMenu()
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
                            painterResource(UiR.drawable.okou_ic_filter_list),
                            stringResource(R.string.chat_filter),
                        )
                    }
                }
                menuContent(activeMenu == WorkspaceMenuPage.Filter)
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
                        painterResource(UiR.drawable.okou_ic_more_horiz),
                        stringResource(UiR.string.chat_more_actions),
                    )
                }
            }
            menuContent(activeMenu != null)
        }
    } else {
        WithButtonFocusOutline(colors.onSurface) {
            IconButton(
                modifier = settingsAnchor,
                onClick = { openSettings?.invoke(anchorFocused) },
                enabled = openSettings != null,
                colors = IconButtonDefaults.iconButtonColors(contentColor = colors.onSurface),
            ) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_settings),
                    stringResource(R.string.settings),
                )
            }
        }
    }
}

private enum class WorkspaceMenuPage {
    Overflow,
    Filter,
}
