package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalWorkspaceAccount
import ai.okou.android.R
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.designsystem.components.actions.OkouFloatingIconButton
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.feature.workflows.R as WorkflowsR
import ai.okou.android.isAtLeastMediumWindowWidth
import ai.okou.android.state.rememberTaglineDraw
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import kotlin.random.Random

// Keep each control's existing hover and keyboard focus treatment.
internal val ChatPressRipple = ripple(enableHoverIndication = false, enableFocusIndication = false)

@Composable
internal fun ConversationToolbarActionsButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OkouFloatingIconButton(
        icon = UiR.drawable.okou_ic_more_vert,
        contentDescription = stringResource(R.string.chat_actions),
        onClick = onClick,
        modifier = modifier,
    )
}

/**
 * The soft edge under the chat header. iOS draws the system's `.soft` top scroll edge there, so
 * text fades as it passes under the bar instead of being cut at a hard line, with no colour of its
 * own. Android has no progressive blur, so a short fade into the page colour stands in for it.
 */
@Composable
internal fun ConversationTopEdge(modifier: Modifier = Modifier) {
    val page = MaterialTheme.colorScheme.background
    Box(
        modifier
            .fillMaxWidth()
            .height(OkouSpace.lg)
            .background(Brush.verticalGradient(listOf(page, page.copy(alpha = 0f)))),
    )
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
            // The chat's own tools follow iOS's group, before archiving and deleting.
            val tools =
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
                                R.drawable.ic_grid_view,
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
                    )
            val share =
                onShare
                    ?.takeIf { menu && canShare() }
                    ?.let { share ->
                        WorkspaceMenuItem(
                            stringResource(R.string.conversation_share_chat),
                            UiR.drawable.okou_ic_share,
                        ) {
                            menu = false
                            share(restoreFocus)
                            restoreFocus = false
                        }
                    }
            val chatMenu =
                if (!menu) null
                else
                    chatActionMenu(
                        actions,
                        thread?.title,
                        enabled = !busy,
                        share = share,
                        beforeArchive = tools,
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
                    }
            WorkspaceMenu(
                expanded = menu,
                items = chatMenu?.items.orEmpty(),
                close = { menu = false },
                separatorsBefore = chatMenu?.separatorsBefore.orEmpty(),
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

/** The project a chat belongs to, under its title in the bar. */
@Composable
internal fun ConversationProjectSubtitle(project: String) {
    Text(
        project,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * iOS `NewChatTagline`: one of the greetings, by name when it is known, drawn for each new chat.
 */
@Composable
private fun newChatTagline(): String {
    val index = rememberTaglineDraw { Random.nextInt(TaglineDraws) }
    val name = LocalWorkspaceAccount.current?.firstName?.trim().orEmpty()
    if (name.isEmpty()) {
        val taglines = stringArrayResource(R.array.conversation_taglines)
        return taglines[index % taglines.size]
    }
    val taglines = stringArrayResource(R.array.conversation_taglines_named)
    return String.format(
        LocalConfiguration.current.locales[0],
        taglines[index % taglines.size],
        name,
    )
}

private const val TaglineDraws = 64

@Composable
internal fun NewConversationWelcome(modifier: Modifier = Modifier) {
    val window = currentWindowSizeDp()
    val wide = isAtLeastMediumWindowWidth(window.width)
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        // iOS NewChatGreeting: Okou's avatar over the tagline, stacked and centred, with the
        // Web's word-by-word entrance.
        ConversationGreeting(
            newChatTagline(),
            Modifier.testTag("new_chat_greeting")
                .fillMaxWidth()
                .layout { measurable, constraints ->
                    // A greeting is optional. Never leave just a slice of the avatar or title
                    // behind a growing composer.
                    val greeting =
                        measurable.measure(constraints.copy(maxHeight = Constraints.Infinity))
                    layout(greeting.width, minOf(constraints.maxHeight, greeting.height)) {
                        if (greeting.height <= constraints.maxHeight) greeting.placeRelative(0, 0)
                    }
                }
                .padding(horizontal = if (wide) OkouSpace.xxxl else OkouSpace.xxl)
                .padding(vertical = OkouSpace.md),
        )
    }
}
