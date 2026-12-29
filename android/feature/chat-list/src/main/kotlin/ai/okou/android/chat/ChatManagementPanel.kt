package ai.okou.android.chat

import ai.okou.android.OkouFormLayout
import ai.okou.android.SettingsChoiceFocus
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetScroll
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.chatlist.R
import ai.okou.android.okouFormFooterAllowance
import ai.okou.android.settingsRowClickable
import ai.okou.android.state.rememberSavedKey
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The outgoing page keeps its own content during the shared panel transition. */
internal class EditorPage(
    @param:StringRes val title: Int,
    val scroll: SettingsSheetScroll = SettingsSheetScroll.Body,
    val dismissible: Boolean = true,
    val depth: Int? = null,
    val feedback: SettingsSheetFeedback? = null,
    val hasFormStatus: Boolean = false,
    val actions: (@Composable () -> Unit)? = null,
    val content: @Composable () -> Unit,
)

@Composable
internal fun EditorPanel(
    page: EditorPage,
    dismiss: () -> Unit,
    back: (() -> Unit)? = null,
    confirmDismiss: (() -> Boolean)? = null,
) {
    val rootScroll = rememberScrollState()
    SettingsSheet(
        page = page,
        pageKey = { it.title },
        pageDepth = {
            it.depth
                ?: when {
                    back != null -> 1
                    it.title == UiR.string.chat_manage -> 0
                    else -> null
                }
        },
        pageScroll = { it.scroll },
        pageRetainedScroll = { if (it.title == UiR.string.chat_manage) rootScroll else null },
        title = stringResource(page.title),
        onDismiss = dismiss,
        confirmDismiss = confirmDismiss,
        confirmBack = null,
        onBack = back,
        dismissible = page.dismissible,
        animateSize = true,
        pinActions = true,
        actionSpacing = OkouFormLayout.GroupGap,
        feedback = page.feedback,
        actionStatusHeight = if (page.hasFormStatus) okouFormFooterAllowance() else 0.dp,
        actions = page.actions,
    ) {
        it.content()
    }
}

@Composable
fun ChatManagementPanel(
    management: ChatManagement,
    list: ChatListUiState,
    names: WorkspaceNamePresentation,
    perform: (ChatRowAction) -> Unit,
    setStatus: (String?) -> RenameSubmission?,
    move: (String?) -> Unit,
    nameProject: () -> Unit,
    chats: ChatListModel? = null,
) {
    val dismiss = { names.dismiss(management) }
    val clearFailure: (ChatRowActionFailure) -> Unit = { failure ->
        chats?.dismissRowActionFailure(failure)
    }
    val id = management.target.id
    val thread = list.threads.firstOrNull { it.id == id }
    val current = management.page
    if (thread == null || thread.hidden == true) {
        if (
            management.openRenameId == null ||
                thread != null ||
                list.listPhase == ChatReadPhase.Ready
        ) {
            LaunchedEffect(management) { dismiss() }
        }
        return
    }
    val actions = list.rowActions(thread)
    val pending = list.pendingRowActions[id]
    val fromConversation = management.target.fromConversation
    val failure =
        management.openRenameId?.let { threadId ->
            list.rowActionFailures.lastOrNull { it.renameThreadId == threadId }
        }
    fun close() {
        failure?.let(clearFailure)
        dismiss()
    }
    val focusedAction = rememberSavedKey()
    val page =
        when (current) {
            ChatManagementPage.Actions -> {
                val quick =
                    if (fromConversation) actions.filter { it.isDirectChatAction() }
                    else emptyList()
                val edits = actions.filterNot { it.isDirectChatAction() }
                if (pending != null || (quick.isEmpty() && edits.isEmpty())) {
                    LaunchedEffect(management) { dismiss() }
                    return
                }
                EditorPage(UiR.string.chat_manage) {
                    ManagementActions(
                        thread.title,
                        quick,
                        edits,
                        focusedAction,
                        activate = { action ->
                            when (action) {
                                ChatRowAction.Rename ->
                                    management.page =
                                        ChatManagementPage.Rename(
                                            RenameEditor(thread.title.orEmpty()),
                                        )
                                ChatRowAction.MoveProject ->
                                    management.page = ChatManagementPage.Move
                                ChatRowAction.Delete -> management.page = ChatManagementPage.Delete
                                else -> {
                                    dismiss()
                                    perform(action)
                                }
                            }
                        },
                        status = { management.page = ChatManagementPage.Status() },
                    )
                }
            }
            is ChatManagementPage.Rename ->
                renamePage(
                    editor = current.editor,
                    confirmedName = thread.title.orEmpty(),
                    confirmedEventId = list.confirmedRenameIds[id],
                    titleRes = R.string.chat_rename,
                    labelRes = R.string.chat_title_field,
                    enabled = ChatRowAction.Rename in actions && pending == null,
                    status =
                        when {
                            pending == ChatRowAction.Rename -> RenameStatus.Saving
                            failure != null -> RenameStatus.Rejected
                            else -> RenameStatus.Editing
                        },
                    dismiss = ::close,
                    saved = dismiss,
                    save = { form -> chats?.let { names.submitRename(current.editor, form, it) } },
                ) ?: return
            is ChatManagementPage.Status ->
                chatStatusPage(list, thread, current, failure, clearFailure, ::close, setStatus)
                    ?: return
            ChatManagementPage.Move -> {
                if (pending != null || ChatRowAction.MoveProject !in actions) {
                    LaunchedEffect(management) { dismiss() }
                    return
                }
                projectMovePage(
                    list.projects.filter { it.archived != true },
                    currentProjectId = thread.projectId,
                    dismiss = ::close,
                    move = move,
                    nameProject = nameProject,
                )
            }
            ChatManagementPage.Delete -> {
                DeleteChatDialog(
                    chatName = thread.title,
                    enabled = pending == null && ChatRowAction.Delete in actions,
                    dismiss = dismiss,
                    confirm = {
                        dismiss()
                        perform(ChatRowAction.Delete)
                    },
                )
                return
            }
        }
    fun back() {
        failure?.let(clearFailure)
        management.page = ChatManagementPage.Actions
    }
    EditorPanel(page, ::close, back = if (current == ChatManagementPage.Actions) null else ::back)
}

@Composable
private fun ManagementActions(
    title: String?,
    quick: List<ChatRowAction>,
    edits: List<ChatRowAction>,
    focused: MutableState<String?>,
    activate: (ChatRowAction) -> Unit,
    status: () -> Unit,
) {
    val hasStatus = ChatRowAction.Rename in edits && title.canSetChatStatus()
    val keys = (quick + edits).map { it.menuItemKey() }
    Text(
        title?.takeIf { it.isNotBlank() } ?: stringResource(UiR.string.composer_new),
        modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
    val labels = quick.map { stringResource(it.label()) }
    ManagementActionLayout(labels) { horizontal ->
        SettingsChoiceFocus(
            focused,
            initialKey = keys.firstOrNull(),
            isAvailable = { it in keys || (it == "status" && hasStatus) },
        ) { position ->
            if (horizontal) QuickActionRow(quick, labels, position, activate)
            else ManagementRows(quick, position, activate)
            if (quick.isNotEmpty() && edits.isNotEmpty()) ManagementDivider()
            ManagementRows(edits, position, activate, status.takeIf { hasStatus })
        }
    }
}

@Composable
private fun ManagementActionLayout(
    labels: List<String>,
    content: @Composable (horizontal: Boolean) -> Unit,
) {
    if (labels.isEmpty()) {
        content(false)
        return
    }
    val style = MaterialTheme.typography.labelMedium
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cellWidth = constraints.maxWidth / labels.size
        val fits =
            cellWidth >= with(LocalDensity.current) { 56.dp.roundToPx() } &&
                labels.all { measurer.measure(it, style, softWrap = false).size.width <= cellWidth }
        // Switching between rows and columns replaces the focus targets. Restore the same action.
        key(fits) { Column { content(fits) } }
    }
}

@Composable
private fun ManagementRows(
    actions: List<ChatRowAction>,
    position: (String) -> Modifier,
    activate: (ChatRowAction) -> Unit,
    status: (() -> Unit)? = null,
) {
    for (action in actions) {
        val actionKey = action.menuItemKey()
        key(actionKey) {
            if (action == ChatRowAction.Delete && actions.size > 1) ManagementDivider()
            ManagementRow(action, position(actionKey)) { activate(action) }
            if (action == ChatRowAction.Rename && status != null) {
                SettingsChoiceRow(
                    stringResource(R.string.chat_status),
                    selected = false,
                    enabled = true,
                    onClick = status,
                    modifier = position("status"),
                    leading = {
                        Icon(
                            painterResource(UiR.drawable.okou_ic_circle_check),
                            contentDescription = null,
                        )
                    },
                    selectable = false,
                )
            }
        }
    }
}

@Composable
private fun ManagementDivider() {
    HorizontalDivider(Modifier.padding(vertical = 6.dp))
}

@Composable
private fun ManagementRow(action: ChatRowAction, modifier: Modifier, activate: () -> Unit) {
    SettingsChoiceRow(
        stringResource(action.label()),
        selected = false,
        enabled = true,
        onClick = activate,
        modifier = modifier,
        leading = { Icon(painterResource(action.icon()), contentDescription = null) },
        selectable = false,
        destructive = action == ChatRowAction.Delete,
    )
}

@Composable
private fun QuickActionRow(
    actions: List<ChatRowAction>,
    labels: List<String>,
    position: (String) -> Modifier,
    activate: (ChatRowAction) -> Unit,
) {
    Row(Modifier.fillMaxWidth()) {
        actions.forEachIndexed { index, action ->
            val actionKey = action.menuItemKey()
            key(actionKey) {
                Column(
                    Modifier.weight(1f)
                        .then(position(actionKey))
                        .settingsRowClickable(enabled = true) { activate(action) }
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        Modifier.size(56.dp, 40.dp)
                            .background(
                                MaterialTheme.colorScheme.surfaceContainerHigh,
                                CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(painterResource(action.icon()), contentDescription = null)
                    }
                    Text(labels[index], style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
