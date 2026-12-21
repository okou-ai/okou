package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.R
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.entryTitleStyle
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.feature.workflows.R as WorkflowsR
import ai.okou.android.isAtLeastMediumWindowWidth
import ai.okou.android.isShortWindowHeight
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp

// Keep each control's existing hover and keyboard focus treatment.
internal val ChatPressRipple = ripple(enableHoverIndication = false, enableFocusIndication = false)

@Composable
internal fun ConversationToolbarActionsButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp).then(modifier)) {
        Icon(
            painterResource(UiR.drawable.okou_ic_more_horiz),
            stringResource(R.string.chat_actions),
        )
    }
}

@Composable
internal fun ConversationToolbarActions(
    listState: State<ChatListUiState>,
    thread: ConfirmedChat?,
    onRowAction: (String, ChatRowAction) -> Unit,
    onMove: (String) -> Unit,
    onRename: (WorkspaceRenameTarget.Chat, Boolean) -> Unit,
    renameFocus: WorkspaceRenameTarget.Chat?,
    onRenameFocusFinished: (WorkspaceRenameTarget) -> Unit,
    openResources: ((restoreFocus: Boolean) -> Unit)? = null,
    openAutomations: ((restoreFocus: Boolean) -> Unit)? = null,
    openBrowser: (() -> Unit)? = null,
    actionsFocus: FocusRequester? = null,
    onFind: ((restoreFocus: Boolean) -> Unit)? = null,
    canShare: () -> Boolean = { false },
    onShare: ((restoreFocus: Boolean) -> Unit)? = null,
    dismissToken: Int = 0,
) {
    val actions by
        remember(listState, thread) {
            derivedStateOf(structuralEqualityPolicy()) {
                thread?.let { listState.value.rowActions(it) }.orEmpty()
            }
        }
    if (
        actions.isEmpty() &&
            openResources == null &&
            openAutomations == null &&
            openBrowser == null &&
            onFind == null
    )
        return
    key(thread?.id) {
        var menu by remember { mutableStateOf(false) }
        var delete by remember { mutableStateOf(false) }
        LaunchedEffect(dismissToken) {
            if (dismissToken > 0) {
                menu = false
                delete = false
            }
        }
        val focus = actionsFocus ?: remember { FocusRequester() }
        if (renameFocus != null) RestoreRenameOriginFocus(renameFocus, focus, onRenameFocusFinished)
        var keyboardFocused by remember { mutableStateOf(false) }
        var restoreFocus by remember { mutableStateOf(false) }
        val busy by
            remember(listState, thread?.id) {
                derivedStateOf(structuralEqualityPolicy()) {
                    thread?.id in listState.value.pendingRowActions
                }
            }

        Box {
            ConversationToolbarActionsButton(
                onClick = {
                    restoreFocus = keyboardFocused
                    menu = true
                },
                modifier =
                    Modifier.focusRequester(focus).onFocusChanged {
                        keyboardFocused = it.isFocused
                    },
            )
            val readingActions =
                if (!menu) emptyList()
                else
                    listOfNotNull(
                        onFind?.let { find ->
                            WorkspaceMenuItem(
                                stringResource(R.string.conversation_find),
                                UiR.drawable.okou_ic_search,
                            ) {
                                menu = false
                                find(restoreFocus)
                                restoreFocus = false
                            }
                        },
                        openResources?.let { open ->
                            WorkspaceMenuItem(
                                stringResource(ArtifactsR.string.chat_resources),
                                UiR.drawable.okou_ic_folder,
                            ) {
                                menu = false
                                open(restoreFocus)
                                restoreFocus = false
                            }
                        },
                        openAutomations?.let { open ->
                            WorkspaceMenuItem(
                                stringResource(WorkflowsR.string.workflow_automations),
                                UiR.drawable.okou_ic_account_tree,
                            ) {
                                menu = false
                                open(restoreFocus)
                                restoreFocus = false
                            }
                        },
                        openBrowser?.let { open ->
                            WorkspaceMenuItem(
                                stringResource(R.string.conversation_open_browser),
                                UiR.drawable.okou_ic_language,
                            ) {
                                menu = false
                                open()
                            }
                        },
                        onShare
                            ?.takeIf { canShare() }
                            ?.let { share ->
                                WorkspaceMenuItem(
                                    stringResource(R.string.conversation_share_title),
                                    UiR.drawable.okou_ic_share,
                                ) {
                                    menu = false
                                    share(restoreFocus)
                                    restoreFocus = false
                                }
                            },
                    )
            WorkspaceMenu(
                expanded = menu,
                items =
                    if (!menu) emptyList()
                    else
                        readingActions +
                            chatActionMenuItems(
                                actions,
                                thread?.title,
                                enabled = !busy,
                                rename = { editStatus ->
                                    menu = false
                                    onRename(
                                        WorkspaceRenameTarget.Chat(
                                            checkNotNull(thread).id,
                                            fromConversation = true,
                                            editStatus = editStatus,
                                        ),
                                        restoreFocus,
                                    )
                                    restoreFocus = false
                                },
                            ) { action ->
                                menu = false
                                when (action) {
                                    ChatRowAction.Delete -> delete = true
                                    ChatRowAction.MoveProject -> onMove(checkNotNull(thread).id)
                                    else -> onRowAction(checkNotNull(thread).id, action)
                                }
                            },
                close = { menu = false },
                separatorBefore =
                    readingActions.size.takeIf {
                        menu && readingActions.isNotEmpty() && actions.isNotEmpty()
                    },
            )
        }
        if (delete && thread != null)
            DeleteChatDialog(
                chatName = thread.title,
                enabled = !busy && ChatRowAction.Delete in actions,
                dismiss = { delete = false },
                confirm = {
                    delete = false
                    onRowAction(thread.id, ChatRowAction.Delete)
                },
            )
        LaunchedWhenInteractive(menu, delete, restoreFocus) {
            if (!menu && !delete && restoreFocus) {
                restoreFocus = false
                focus.requestFocus()
            }
        }
    }
}

@Composable
internal fun NewConversationWelcome(modifier: Modifier = Modifier) {
    val window = currentWindowSizeDp()
    val wide = isAtLeastMediumWindowWidth(window.width)
    val short = isShortWindowHeight(window.height)
    val textAlignment = if (short) TextAlign.Start else TextAlign.Center
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.fillMaxWidth()
                .layout { measurable, constraints ->
                    // A greeting is optional. Never leave just a slice of the avatar or title
                    // behind a growing composer.
                    val greeting =
                        measurable.measure(constraints.copy(maxHeight = Constraints.Infinity))
                    layout(greeting.width, minOf(constraints.maxHeight, greeting.height)) {
                        if (greeting.height <= constraints.maxHeight) greeting.placeRelative(0, 0)
                    }
                }
                .padding(horizontal = if (wide) 32.dp else 24.dp)
                .padding(vertical = 12.dp),
            horizontalAlignment = if (short) Alignment.Start else Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (!short)
                Image(
                    painterResource(R.drawable.ic_okou_welcome_avatar),
                    contentDescription = null,
                    modifier = Modifier.padding(bottom = 22.dp).size(68.dp),
                )
            Text(
                stringResource(R.string.conversation_welcome),
                textAlign = textAlignment,
                style = entryTitleStyle(short),
            )
            Text(
                stringResource(R.string.conversation_welcome_detail),
                Modifier.padding(top = if (short) 4.dp else 12.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = textAlignment,
            )
        }
    }
}
