package ai.okou.android

import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.chat.ChatAttachmentPicker
import ai.okou.android.chat.ChatComposerField
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerTopInset
import ai.okou.android.chat.ComposerDestination
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ComposerWorkflowOverlay
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ConversationContentMaxWidth
import ai.okou.android.chat.ConversationForkSheet
import ai.okou.android.chat.composerDestinationHeadroom
import ai.okou.android.chat.observeComposerWorkflowOutsidePress
import ai.okou.android.chat.rememberChatModelPicker
import ai.okou.android.chat.rememberWorkspaceComposerAttachmentPreviews
import ai.okou.android.chat.rememberWorkspaceComposerModelControls
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.settings.DefaultModelSettings
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun WorkspaceReplyForkHost(
    model: ChatComposerModel,
    thread: ConfirmedChat?,
    projects: List<ConfirmedProject>,
    defaultModel: DefaultModelSettings?,
    picker: ChatAttachmentPicker?,
    images: InlineArtifactImages?,
    snackbar: SnackbarHostState,
    isSourceVisible: (String, ComposerTarget) -> Boolean,
    open: (String) -> Unit,
) {
    var result by remember(model, thread?.id) { mutableStateOf<String?>(null) }
    val openLatest by rememberUpdatedState(open)
    val active = LocalDestinationInteractive.current && rememberDestinationActivated()
    result
        ?.takeIf { active }
        ?.let { id ->
            val message = stringResource(ConversationR.string.conversation_fork_created)
            val action = stringResource(UiR.string.okou_action_open)
            LaunchedEffect(id, snackbar) {
                try {
                    if (
                        snackbar.showFeedbackAction(message, action) ==
                            SnackbarResult.ActionPerformed
                    )
                        openLatest(id)
                } finally {
                    if (result == id) result = null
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
                    ?: stringResource(ChatListR.string.chat_project_name),
                UiR.drawable.okou_ic_folder,
            )
        }
    val forkSnackbar = remember(target.key) { SnackbarHostState() }
    val workflowOverlay = remember(target.key) { ComposerWorkflowOverlay() }
    var feedbackInOptions by remember(target.key) { mutableStateOf(false) }
    WorkspaceFeedbackTimeout(forkSnackbar)
    ConversationForkSheet(
        key = target.key,
        title = title,
        sending = sending,
        rejected = entry.forkRejected,
        onDismiss = { model.closeFork(target) },
        modifier = Modifier.observeComposerWorkflowOutsidePress(workflowOverlay),
        feedback =
            forkSnackbar
                .takeIf { !feedbackInOptions }
                ?.let { SettingsSheetFeedback(it, manageTimeout = false) },
    ) {
        val modelControls =
            rememberWorkspaceComposerModelControls(
                defaultModel = defaultModel,
                modelPicker = rememberChatModelPicker(defaultModel, null, target, state),
                composer = model,
                target = target,
            )
        val attachmentPreviews =
            rememberWorkspaceComposerAttachmentPreviews(
                model = model,
                target = target,
                threadId = target.threadId.orEmpty(),
                inlineImages = images,
                openUploadedAttachment = null,
                hostDraftPreviewInRoute = false,
            )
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
            attachmentPreviews = attachmentPreviews,
            workflowOverlay = workflowOverlay,
            conversationSnackbar = forkSnackbar,
            onOptionsFeedbackInOverlay = { feedbackInOptions = it },
            modelControls = modelControls,
            sendDestination = destination,
            focusOnOpen = true,
            editAvailable = !sending,
            isCurrentDestination = { isSourceVisible(thread.id, target) },
            sendAvailable = !sending,
        )
    }
}
