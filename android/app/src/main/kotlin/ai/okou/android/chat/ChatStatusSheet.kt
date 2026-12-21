package ai.okou.android.chat

import ai.okou.android.LocalSettingsSheetExpanded
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.R
import ai.okou.android.SettingsChoiceFocus
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.showFeedbackFailure
import ai.okou.android.state.rememberSettingsChoiceFocus
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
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
internal fun ChatStatusForm(
    chats: ChatListModel,
    list: ChatListUiState,
    editor: ChatStatusEditor,
    dismiss: () -> Unit,
) {
    val target = editor.target
    val id = target.id
    val thread = list.threads.firstOrNull { it.id == id && it.hidden != true }
    if (thread == null) {
        if (list.listPhase == ChatReadPhase.Ready) LaunchedEffect(Unit) { dismiss() }
        return
    }
    val failure = list.rowActionFailures.lastOrNull { it.renameThreadId == id }
    val close = {
        if (failure != null) chats.dismissRowActionFailure(failure)
        dismiss()
    }
    val submitted = editor.submitted
    val pending = submitted?.takeIf { list.pendingRowActions[id] == ChatRowAction.Rename }
    // Keep the selected row in place even if sync removes it during the request.
    val title = pending?.titleAtSelection ?: thread.title.orEmpty()
    if (
        !title.canSetChatStatus() ||
            (submitted != null && submitted.eventId == list.confirmedRenameIds[id])
    ) {
        LaunchedEffect(editor) { close() }
        return
    }
    val snackbar = remember { SnackbarHostState() }
    if (failure != null && submitted != null && failure.renameEventId == submitted.eventId) {
        val message = stringResource(R.string.chat_status_failed)
        LaunchedEffect(failure, message) {
            snackbar.showFeedbackFailure(message)
            // Keep the failure for the replacement panel if this one leaves during a resize.
            chats.dismissRowActionFailure(failure)
        }
    }
    ChatStatusSheet(
        title = title,
        enabled = ChatRowAction.Rename in list.rowActions(thread) && id !in list.pendingRowActions,
        pending = pending,
        snackbar = snackbar,
        dismiss = close,
        select = { emoji ->
            chats.setChatStatus(id, emoji, target.fromConversation)?.let {
                editor.submitted = ChatStatusSubmission(it.eventId, emoji, title)
            }
        },
    )
}

@Composable
internal fun ChatStatusSheet(
    title: String,
    enabled: Boolean,
    pending: ChatStatusSubmission?,
    snackbar: SnackbarHostState,
    dismiss: () -> Unit,
    select: (String?) -> Unit,
) {
    val parts = remember(title) { chatStatusTitle(title) }
    val options = remember(parts) { parts.choices() }
    val focusedKey = rememberSettingsChoiceFocus()
    SettingsSheet(
        title = stringResource(R.string.chat_status),
        onDismiss = dismiss,
        dismissible = pending == null,
        feedback = SettingsSheetFeedback(snackbar),
    ) {
        SettingsChoiceFocus(
            focusedKey,
            initialKey = parts.emoji ?: options.first().key,
            isAvailable = { key -> options.any { it.key == key } },
            selectionPending = pending != null || !LocalSettingsSheetExpanded.current,
            revealOnOpen = true,
        ) { position ->
            Column(Modifier.fillMaxWidth().selectableGroup()) {
                for (option in options) {
                    key(option.key) {
                        val selected = option.emoji != null && option.emoji == parts.emoji
                        val savingChoice = pending != null && pending.emoji == option.emoji
                        SettingsChoiceRow(
                            label = stringResource(option.label),
                            selected = selected,
                            enabled = enabled,
                            onClick = {
                                if (selected) dismiss()
                                else {
                                    focusedKey.value = option.key
                                    select(option.emoji)
                                }
                            },
                            modifier = position(option.key),
                            leading = { StatusIcon(option) },
                            // Clear also needs a stable slot while its request is pending.
                            selectionIndicator =
                                if (savingChoice || option.emoji == null) {
                                    { if (savingChoice) SavingIndicator() }
                                } else null,
                            selectable = option.emoji != null,
                        )
                    }
                }
            }
        }
    }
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
        Icon(painterResource(UiR.drawable.okou_ic_close), contentDescription = null)
        return
    }
    // Preset labels already name the emoji. Let TalkBack read a custom marker as well.
    val modifier =
        if (option.label == R.string.chat_status_current) Modifier
        else Modifier.clearAndSetSemantics {}
    Text(
        option.emoji,
        modifier.widthIn(min = 24.dp),
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodyLarge,
    )
}
