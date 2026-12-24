package ai.okou.android.chat

import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetScroll
import ai.okou.android.WorkspaceFeedbackTimeout
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.okouLeadingSize
import ai.okou.android.feature.chatlist.R
import ai.okou.android.settingsChoiceListContent
import ai.okou.android.showFeedbackFailure
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

private data class StatusChoice(val emoji: String?, @StringRes val label: Int) {
    val key: String
        get() = emoji ?: "clear"
}

private val statusChoices =
    listOf(
        StatusChoice("✅", R.string.chat_status_done),
        StatusChoice("🔥", R.string.chat_status_urgent),
        StatusChoice("❌", R.string.chat_status_no),
        StatusChoice("⚠️", R.string.chat_status_risk),
        StatusChoice("💡", R.string.chat_status_idea),
        StatusChoice("❓", R.string.chat_status_question),
        StatusChoice("⏳", R.string.chat_status_waiting),
        StatusChoice("👀", R.string.chat_status_watching),
        StatusChoice("🚀", R.string.chat_status_shipped),
    )

private fun ChatStatusTitle.choices() = buildList {
    if (emoji != null && statusChoices.none { it.emoji == emoji }) {
        add(StatusChoice(emoji, R.string.chat_status_current))
    }
    addAll(statusChoices)
    if (canClear) {
        val label =
            if (chatStatusTitle(text).emoji != null) R.string.chat_status_remove_first
            else R.string.chat_status_clear
        add(StatusChoice(null, label))
    }
}

@Composable
internal fun chatStatusPage(
    list: ChatListUiState,
    thread: ConfirmedChat,
    editor: ChatManagementPage.Status,
    failure: ChatRowActionFailure?,
    clearFailure: (ChatRowActionFailure) -> Unit,
    dismiss: () -> Unit,
    setStatus: (String?) -> RenameSubmission?,
): EditorPage? {
    val id = thread.id
    val submitted = editor.submitted
    val pending = submitted?.takeIf { list.pendingRowActions[id] == ChatRowAction.Rename }
    // Keep the selected row in place even if sync removes it during the request.
    val title = pending?.titleAtSelection ?: thread.title.orEmpty()
    if (
        !title.canSetChatStatus() ||
            (submitted != null && submitted.eventId == list.confirmedRenameIds[id])
    ) {
        LaunchedEffect(editor) { dismiss() }
        return null
    }
    val snackbar = remember { SnackbarHostState() }
    WorkspaceFeedbackTimeout(snackbar)
    if (failure != null && submitted != null && failure.renameEventId == submitted.eventId) {
        val message = stringResource(R.string.chat_status_failed)
        LaunchedEffect(failure, message) {
            snackbar.showFeedbackFailure(message)
            // Keep the failure for the replacement panel if this one leaves during a resize.
            clearFailure(failure)
        }
    }
    return chatStatusChoices(
        title = title,
        enabled = ChatRowAction.Rename in list.rowActions(thread) && id !in list.pendingRowActions,
        pending = pending,
        snackbar = snackbar,
        dismiss = dismiss,
        select = { emoji ->
            setStatus(emoji)?.let {
                editor.submitted = ChatStatusSubmission(it.eventId, emoji, title)
            }
        },
    )
}

@Composable
internal fun chatStatusChoices(
    title: String,
    enabled: Boolean,
    pending: ChatStatusSubmission?,
    snackbar: SnackbarHostState,
    dismiss: () -> Unit,
    select: (String?) -> Unit,
): EditorPage {
    val parts = remember(title) { chatStatusTitle(title) }
    val options = remember(parts) { parts.choices() }
    val choices =
        settingsChoiceListContent(
            options = options,
            selectedIndex = options.indexOfFirst { it.emoji == parts.emoji },
            optionKey = StatusChoice::key,
            selectionPending = pending != null,
            dividerInset = OkouListDefaults.DividerInsetWithLeading,
        ) { option, position ->
            val selected = option.emoji != null && option.emoji == parts.emoji
            val savingChoice = pending != null && pending.emoji == option.emoji
            SettingsChoiceRow(
                label = stringResource(option.label),
                selected = selected,
                enabled = enabled,
                onClick = { if (selected) dismiss() else select(option.emoji) },
                modifier = position,
                leading = { StatusIcon(option) },
                // Clear also needs a stable slot while its request is pending.
                selectionIndicator =
                    if (savingChoice || option.emoji == null) {
                        { if (savingChoice) SavingIndicator() }
                    } else null,
                selectable = option.emoji != null,
            )
        }
    return EditorPage(
        title = R.string.chat_status,
        scroll = SettingsSheetScroll.None,
        dismissible = pending == null,
        feedback = SettingsSheetFeedback(snackbar, manageTimeout = false),
        content = choices,
    )
}

@Composable
private fun SavingIndicator() {
    val saving = stringResource(UiR.string.settings_saving)
    OkouCircularProgressIndicator(
        Modifier.size(20.dp).semantics {
            contentDescription = saving
            liveRegion = LiveRegionMode.Polite
        },
        strokeWidth = 2.dp,
    )
}

@Composable
private fun StatusIcon(option: StatusChoice) {
    if (option.emoji == null) {
        SettingsIcon(UiR.drawable.okou_ic_close)
        return
    }
    // Preset labels already name the emoji. Let TalkBack read a custom marker as well.
    val modifier =
        if (option.label == R.string.chat_status_current) Modifier
        else Modifier.clearAndSetSemantics {}
    // Sized with the row's leading slot, so the emoji stops growing where the slot does.
    val size = with(LocalDensity.current) { okouLeadingSize(17.dp).toSp() }
    Text(option.emoji, modifier, fontSize = size, maxLines = 1, softWrap = false)
}
