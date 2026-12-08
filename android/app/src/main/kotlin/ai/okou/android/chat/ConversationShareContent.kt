package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetScroll
import ai.okou.android.api.generated.ConversationShareVisibilityAudience
import ai.okou.android.copyPlainText
import ai.okou.android.hasSystemClipboardFeedback
import ai.okou.android.updates.updateFocusOutline
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

@Composable
internal fun ConversationShareSelectAll(visit: ConversationShareVisit) {
    val state by visit.state.collectAsStateWithLifecycle()
    val all = state.rows.isNotEmpty() && state.rows.size == state.selected.size
    TextButton(
        onClick = visit::toggleAll,
        enabled = state.rows.isNotEmpty() && state.progress == null && state.panel == null,
    ) {
        Text(
            stringResource(
                if (all) R.string.conversation_share_clear else R.string.conversation_share_all,
            ),
        )
    }
}

@Composable
internal fun ConversationShareChoice(
    message: HistoryMessage,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .heightIn(min = 48.dp)
            .updateFocusOutline(MaterialTheme.shapes.medium, colors.onSurface, keyboardOnly = true)
            .toggleable(value = selected, role = Role.Checkbox, onValueChange = { onClick() })
            .testTag("conversation_share_choice_${message.id}"),
        color = if (selected) colors.secondaryContainer else colors.background,
        contentColor = if (selected) colors.onSecondaryContainer else colors.onBackground,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Checkbox(checked = selected, onCheckedChange = null)
            ConversationShareMessage(message, Modifier.weight(1f))
        }
    }
}

@Composable
private fun ConversationShareMessage(message: HistoryMessage, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(
                if (message.role == HistoryRole.User) R.string.conversation_find_you
                else R.string.app_name,
            ),
            style = MaterialTheme.typography.titleSmall,
        )
        message.blocks.forEach { block ->
            when (block.kind) {
                HistoryBlockKind.Text ->
                    if (message.role == HistoryRole.Assistant) {
                        HistoryMarkdown(
                            block.text,
                            MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = message.id,
                            artifactTurnKey = message.id,
                            compactReply = true,
                        )
                    } else {
                        Text(block.text, style = MaterialTheme.typography.bodyLarge)
                    }
                HistoryBlockKind.Attachment ->
                    Text(block.title.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                HistoryBlockKind.Reference ->
                    Text(block.title.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                HistoryBlockKind.Feedback ->
                    block.feedback?.let { feedback ->
                        Text(feedback.displayQuote, style = MaterialTheme.typography.bodyLarge)
                        feedback.note.forEach {
                            Text(it.title ?: it.text, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                HistoryBlockKind.Error,
                HistoryBlockKind.Unsupported -> Unit
            }
        }
    }
}

@Composable
internal fun ConversationShareActions(visit: ConversationShareVisit, onDone: () -> Unit) {
    val state = visit.state.collectAsStateWithLifecycle().value
    val inputMode = LocalInputModeManager.current
    val previewFocus = remember { FocusRequester() }
    val panelFocus = remember { FocusRequester() }
    var previewFocused by remember { mutableStateOf(false) }
    var restorePreviewFocus by remember { mutableStateOf(false) }
    LaunchedEffect(state.panel) {
        if (state.panel == null && restorePreviewFocus) {
            restorePreviewFocus = false
            previewFocus.requestFocus()
        }
    }
    Column(Modifier.widthIn(max = ConversationContentMaxWidth).fillMaxWidth()) {
        HorizontalDivider()
        if (state.progress == ConversationShareProgress.Preparing) {
            LinearProgressIndicator(
                Modifier.fillMaxWidth().semantics {
                    liveRegion = LiveRegionMode.Polite
                },
            )
        }
        if (state.panel == null) {
            val issue =
                state.problem?.label()
                    ?: R.string.conversation_share_empty.takeIf {
                        state.rows.isEmpty() && state.progress == null
                    }
            issue?.let {
                Text(
                    stringResource(it),
                    Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp).semantics {
                        liveRegion = LiveRegionMode.Polite
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.conversation_share_selected, state.selected.size),
                Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(
                onClick = {
                    restorePreviewFocus =
                        previewFocused && inputMode.inputMode == InputMode.Keyboard
                    visit.review()
                },
                enabled = state.selected.isNotEmpty() && state.progress == null,
                modifier =
                    Modifier.focusRequester(previewFocus)
                        .onFocusChanged { previewFocused = it.isFocused }
                        .testTag("conversation_share_preview"),
            ) {
                Text(stringResource(R.string.conversation_share_preview))
            }
        }
    }
    val panel = state.panel ?: return
    val busy = state.progress != null
    val accessUnconfirmed = state.problem == ConversationShareProblem.AccessUnconfirmed
    val close =
        if (panel == ConversationSharePanel.Link || state.outcomeUnconfirmed) onDone
        else visit::backFromPanel
    val label =
        when (state.progress) {
            ConversationShareProgress.Checking -> R.string.chat_project_checking
            ConversationShareProgress.Creating -> R.string.conversation_share_creating
            ConversationShareProgress.Saving -> R.string.settings_saving
            else ->
                when (panel) {
                    ConversationSharePanel.Review ->
                        if (state.outcomeUnconfirmed) R.string.retry
                        else R.string.conversation_share_create
                    ConversationSharePanel.Link -> R.string.chat_attachment_done
                    ConversationSharePanel.Access ->
                        if (accessUnconfirmed) R.string.chat_rename_check_result
                        else R.string.instructions_save
                }
        }
    SettingsSheet(
        title =
            stringResource(
                when (panel) {
                    ConversationSharePanel.Review -> R.string.conversation_share_preview
                    ConversationSharePanel.Link ->
                        if (state.link != null) R.string.conversation_share_link_ready
                        else R.string.conversation_share_title
                    ConversationSharePanel.Access -> R.string.artifact_manage_access
                },
            ),
        onDismiss = close,
        showBack = true,
        dismissible = !busy,
        fullScreenInShortWindow = true,
        contentKey = panel,
        scroll =
            if (panel == ConversationSharePanel.Review) SettingsSheetScroll.None
            else SettingsSheetScroll.Body,
        pinActions = true,
        backFocus = panelFocus,
        modifier = Modifier.testTag("conversation_share_panel"),
        actions = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                SharePanelFeedback(state.problem)
                Button(
                    onClick =
                        when (panel) {
                            ConversationSharePanel.Review -> visit::create
                            ConversationSharePanel.Link -> onDone
                            ConversationSharePanel.Access -> visit::saveAccess
                        },
                    enabled =
                        !busy &&
                            when (panel) {
                                ConversationSharePanel.Review -> state.canCreate
                                ConversationSharePanel.Link -> true
                                ConversationSharePanel.Access ->
                                    state.link != null &&
                                        (accessUnconfirmed || state.audience != state.link.audience)
                            },
                    modifier = Modifier.testTag("conversation_share_submit"),
                ) {
                    Text(
                        stringResource(label),
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        },
    ) {
        LaunchedEffect(panel) {
            if (inputMode.inputMode == InputMode.Keyboard) panelFocus.requestFocus()
        }
        when (panel) {
            ConversationSharePanel.Review -> {
                val selected =
                    remember(state.rows, state.selected) {
                        state.rows.filter { it.message.id in state.selected }
                    }
                LazyColumn(
                    Modifier.weight(1f, fill = false).testTag("conversation_share_review_content"),
                ) {
                    item {
                        Text(
                            stringResource(R.string.conversation_share_snapshot_hint),
                            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        ShareAudienceOptions(
                            state.audience,
                            state.canSelectAudience,
                            visit::selectAudience,
                        )
                        HorizontalDivider()
                    }
                    items(selected, key = { it.message.id }) { row ->
                        ConversationShareMessage(
                            row.message,
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                        HorizontalDivider()
                    }
                }
            }
            ConversationSharePanel.Link -> {
                state.link?.let { ConversationShareResult(it, visit::manageAccess) }
            }
            ConversationSharePanel.Access -> {
                if (state.link != null)
                    ShareAudienceOptions(
                        state.audience,
                        state.canSelectAudience,
                        visit::selectAudience,
                    )
            }
        }
    }
}

@Composable
private fun ShareAudienceOptions(
    audience: ConversationShareVisibilityAudience,
    enabled: Boolean,
    select: (ConversationShareVisibilityAudience) -> Unit,
) {
    Text(
        stringResource(R.string.artifact_link_who_can_view),
        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        style = MaterialTheme.typography.titleSmall,
    )
    Column(Modifier.selectableGroup()) {
        ConversationShareVisibilityAudience.entries.forEach { option ->
            SettingsChoiceRow(
                stringResource(option.label()),
                audience == option,
                enabled,
                onClick = { select(option) },
                selectionIndicator = {
                    RadioButton(selected = audience == option, onClick = null, enabled = enabled)
                },
            )
        }
    }
    Text(
        stringResource(audience.description()),
        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ConversationShareResult(link: ConversationShareLink, manage: () -> Unit) {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val url = remember(link.id) { conversationShareUrl(link.id).toString() }
    var notice by remember(url) { mutableStateOf<Int?>(null) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(url, style = MaterialTheme.typography.bodyMedium)
        Text(
            stringResource(
                R.string.artifact_link_current_access,
                stringResource(link.audience.label()),
            ),
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            stringResource(link.audience.description()),
            style = MaterialTheme.typography.bodyMedium,
        )
        TextButton(
            onClick = {
                scope.launch {
                    clipboard.copyPlainText(url)
                    if (!hasSystemClipboardFeedback) notice = R.string.artifact_link_copied
                }
            },
        ) {
            Text(stringResource(R.string.artifact_copy_link))
        }
        if (link.audience != ConversationShareVisibilityAudience.PRIVATE)
            TextButton(
                onClick = {
                    val intent =
                        Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, url)
                        }
                    notice =
                        try {
                            context.startActivity(Intent.createChooser(intent, null))
                            null
                        } catch (_: ActivityNotFoundException) {
                            R.string.artifact_link_handoff_failed
                        } catch (_: SecurityException) {
                            R.string.artifact_link_handoff_failed
                        }
                },
            ) {
                Text(stringResource(R.string.artifact_share_link))
            }
        TextButton(onClick = manage) { Text(stringResource(R.string.artifact_manage_access)) }
        notice?.let {
            Text(
                stringResource(it),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun SharePanelFeedback(problem: ConversationShareProblem?) {
    problem?.let {
        Text(
            stringResource(it.label()),
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp).semantics {
                liveRegion = LiveRegionMode.Polite
            },
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@StringRes
private fun ConversationShareVisibilityAudience.label() =
    when (this) {
        ConversationShareVisibilityAudience.PRIVATE -> R.string.artifact_link_private
        ConversationShareVisibilityAudience.ORGANIZATION -> R.string.artifact_link_workspace
        ConversationShareVisibilityAudience.PUBLIC -> R.string.artifact_link_public
    }

@StringRes
private fun ConversationShareVisibilityAudience.description() =
    when (this) {
        ConversationShareVisibilityAudience.PRIVATE -> R.string.conversation_share_private_hint
        ConversationShareVisibilityAudience.ORGANIZATION ->
            R.string.conversation_share_workspace_hint
        ConversationShareVisibilityAudience.PUBLIC -> R.string.artifact_public_link_hint
    }

@StringRes
private fun ConversationShareProblem.label() =
    when (this) {
        ConversationShareProblem.ChangedSelection -> R.string.conversation_share_selection_changed
        ConversationShareProblem.TooLarge -> R.string.conversation_share_too_large
        ConversationShareProblem.CreateFailed -> R.string.conversation_share_failed
        ConversationShareProblem.Unconfirmed -> R.string.conversation_share_unconfirmed
        ConversationShareProblem.Unavailable -> R.string.artifact_link_unavailable
        ConversationShareProblem.AccessChanged -> R.string.conversation_share_access_changed
        ConversationShareProblem.AccessFailed -> R.string.artifact_link_save_failed
        ConversationShareProblem.AccessUnconfirmed -> R.string.artifact_link_verify_failed
    }
