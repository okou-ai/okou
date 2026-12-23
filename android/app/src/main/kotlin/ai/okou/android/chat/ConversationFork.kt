package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetScroll
import ai.okou.android.SettingsSheetSidePadding
import ai.okou.android.WorkspaceFeedbackTimeout
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.showFeedbackAction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun ConversationForkHost(
    model: ChatComposerModel,
    thread: ConfirmedChat?,
    projects: List<ConfirmedProject>,
    defaultModel: DefaultModelSettings?,
    picker: ChatAttachmentPicker?,
    images: InlineArtifactImages?,
    snackbar: SnackbarHostState,
    open: (String) -> Unit,
) {
    var result by remember(model, thread?.id) { mutableStateOf<String?>(null) }
    val openLatest by rememberUpdatedState(open)
    val active = LocalDestinationInteractive.current && rememberDestinationActivated()
    result
        ?.takeIf { active }
        ?.let { id ->
            val message = stringResource(R.string.conversation_fork_created)
            val action = stringResource(UiR.string.okou_action_open)
            LaunchedEffect(id, snackbar) {
                try {
                    if (
                        snackbar.showFeedbackAction(message, action) ==
                            SnackbarResult.ActionPerformed
                    )
                        openLatest(id)
                } finally {
                    result = null
                }
            }
        }
    val target = model.replyFork ?: return
    if (thread == null || thread.id != target.fork?.threadId) {
        LaunchedEffect(target) { model.closeFork(target) }
        return
    }
    val state = model.uiState.collectAsStateWithLifecycle()
    val entry = state.value.entry(target)
    val created = entry.createdThreadId
    if (created != null) {
        LaunchedEffect(target, created) {
            model.closeFork(target)
            result = created
        }
        return
    }
    val sending = entry.pending != null
    val title = thread.title?.takeIf { it.isNotBlank() } ?: stringResource(UiR.string.composer_new)
    val destination =
        target.projectId?.let { id ->
            ComposerDestination(
                projects.firstOrNull { it.id == id }?.name
                    ?: stringResource(R.string.chat_project_name),
                UiR.drawable.okou_ic_folder,
            )
        }
    val forkSnackbar = remember(target.key) { SnackbarHostState() }
    val workflowOverlay = remember(target.key) { ComposerWorkflowOverlay() }
    var feedbackInOptions by remember(target.key) { mutableStateOf(false) }
    WorkspaceFeedbackTimeout(forkSnackbar)
    SettingsSheet(
        title = stringResource(R.string.conversation_fork_title),
        onDismiss = { model.closeFork(target) },
        modifier = Modifier.observeComposerWorkflowOutsidePress(workflowOverlay),
        contentKey = target.key,
        feedback =
            forkSnackbar
                .takeIf { !feedbackInOptions }
                ?.let { SettingsSheetFeedback(it, manageTimeout = false) },
        scroll = SettingsSheetScroll.None,
        contentHandlesHorizontalPadding = true,
        containerColor = MaterialTheme.colorScheme.background,
    ) {
        val textPadding = Modifier.padding(horizontal = SettingsSheetSidePadding)
        Row(
            Modifier.fillMaxWidth().then(textPadding),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(R.drawable.ic_fork_right),
                null,
                Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(R.string.conversation_fork_from, title),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (entry.forkRejected || sending) {
            Text(
                stringResource(
                    if (sending) UiR.string.composer_sending
                    else R.string.composer_first_send_rejected,
                ),
                modifier =
                    textPadding.padding(bottom = 8.dp).semantics {
                        liveRegion = LiveRegionMode.Polite
                    },
                style = MaterialTheme.typography.bodyMedium,
                color =
                    if (sending) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.error,
            )
        }
        ChatComposerField(
            model,
            target,
            modifier =
                Modifier.weight(1f, fill = false)
                    .align(Alignment.CenterHorizontally)
                    .widthIn(max = ConversationContentMaxWidth)
                    .padding(
                        top =
                            if (destination == null) 0.dp
                            else composerDestinationHeadroom() - ChatComposerTopInset,
                    ),
            attachmentPicker = picker,
            attachmentImages = images,
            workflowOverlay = workflowOverlay,
            conversationSnackbar = forkSnackbar,
            onOptionsFeedbackInOverlay = { feedbackInOptions = it },
            defaultModel = defaultModel,
            modelPicker = rememberChatModelPicker(defaultModel, null, target, state),
            sendDestination = destination,
            focusOnOpen = true,
            editAvailable = !sending,
            sendAvailable = !sending,
        )
    }
}
