package ai.okou.android

import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.canMarkAllRead
import ai.okou.android.chat.icon
import ai.okou.android.chat.label
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingGroup
import ai.okou.android.designsystem.components.actions.OkouFloatingSurface
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.feature.chatlist.R as ChatListR
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * The inbox header's trailing controls, one capsule as on iOS. It holds the list menu (filter, Mark
 * all read, New project), which names any filter other than the inbox so a filtered list never
 * reads as missing chats, and [returnToChat], the way back to the chat. It is drawn flat on the
 * surface shared by the bar's floating controls, and the menu is Material's themed dropdown.
 * Settings lives on the account avatar in the bottom bar.
 */
@Composable
internal fun WorkspaceToolbarActions(
    showFilter: Boolean,
    listState: State<ChatListUiState>,
    selectFilter: ((ChatListFilter) -> Unit)?,
    markAllRead: (() -> Unit)?,
    filterFocus: FocusRequester,
    openProjectCreation: ((restoreFocus: Boolean) -> Unit)?,
    returnToChat: (() -> Unit)? = null,
) {
    val inputMode = LocalInputModeManager.current
    val focusManager = LocalFocusManager.current
    val canOpenFilter = selectFilter != null || openProjectCreation != null
    var menu by remember { mutableStateOf(false) }
    var restoreMenuFocus by remember { mutableStateOf(false) }
    var filterFocused by remember { mutableStateOf(false) }
    val filter by
        remember(listState) {
            derivedStateOf(structuralEqualityPolicy()) { listState.value.filter }
        }
    val currentFilter = stringResource(filter.label())
    val canMarkAll by
        remember(listState) {
            derivedStateOf(structuralEqualityPolicy()) { listState.value.canMarkAllRead() }
        }
    fun closeMenu() {
        restoreMenuFocus = true
        menu = false
    }
    // A menu whose choices went away (the filter hidden, or nothing left to choose) stays
    // closed when they return, rather than reopening on its own.
    LaunchedEffect(showFilter, canOpenFilter) {
        if (!showFilter || !canOpenFilter) menu = false
    }
    LaunchedWhenInteractive(menu, showFilter, restoreMenuFocus) {
        if (!menu && restoreMenuFocus) {
            if (showFilter) filterFocus.restoreFocusIfKeyboard(inputMode)
            restoreMenuFocus = false
        }
    }
    if (!showFilter) return
    OkouFloatingGroup {
        Box {
            val named = filter != ChatListFilter.Inbox
            OkouFloatingSurface(
                onClick = {
                    if (filterFocused) focusManager.clearFocus()
                    menu = true
                },
                enabled = canOpenFilter,
                modifier =
                    Modifier.height(48.dp)
                        .widthIn(min = 48.dp)
                        .focusRequester(filterFocus)
                        .onFocusChanged { filterFocused = it.isFocused }
                        .testTag("chat_list_filter")
                        .semantics { stateDescription = currentFilter },
            ) {
                Row(
                    Modifier.padding(horizontal = if (named) 16.dp else 14.dp),
                    horizontalArrangement =
                        Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painterResource(UiR.drawable.okou_ic_filter_list),
                        stringResource(R.string.chat_filter),
                        Modifier.size(20.dp),
                    )
                    if (named) {
                        // iOS names the filter in callout medium.
                        Text(
                            currentFilter,
                            style = OkouTextStyles.callout,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clearAndSetSemantics {},
                        )
                    }
                }
            }
            val items =
                if (!menu || !canOpenFilter) emptyList()
                else
                    buildList {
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
                                stringResource(R.string.chat_mark_all_read),
                                R.drawable.ic_done_all,
                                enabled = markAllRead != null && canMarkAll,
                            ) {
                                closeMenu()
                                markAllRead?.invoke()
                            },
                        )
                        add(
                            WorkspaceMenuItem(
                                stringResource(ChatListR.string.chat_project_create),
                                UiR.drawable.okou_ic_create_new_folder,
                                enabled = openProjectCreation != null,
                            ) {
                                menu = false
                                openProjectCreation?.invoke(true)
                            },
                        )
                    }
            WorkspaceMenu(
                expanded = menu && canOpenFilter,
                items = items,
                close = ::closeMenu,
                // As iOS orders it: the filters, then Mark all as read, then New project.
                separatorsBefore =
                    setOf(ChatListFilter.entries.size, ChatListFilter.entries.size + 1),
            )
        }
        // iOS's way back to the chat the list was opened from, toward the page it returns to.
        if (returnToChat != null)
            OkouFloatingSurface(
                onClick = returnToChat,
                modifier =
                    Modifier.size(OkouControl.minimumTarget).testTag("chat_list_return").semantics {
                        role = Role.Button
                    },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painterResource(MediaR.drawable.okou_ic_arrow_forward),
                        stringResource(R.string.chat_return),
                        Modifier.size(OkouIconSize.toolbar),
                    )
                }
            }
    }
}
