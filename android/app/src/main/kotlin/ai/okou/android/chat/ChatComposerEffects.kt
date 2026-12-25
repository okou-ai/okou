package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.entry.PendingComposerEntry
import ai.okou.android.entry.PendingComposerEntryKind
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.showFeedbackFailure
import ai.okou.android.state.ComposerDestinationPanel
import ai.okou.android.state.JournalEditor
import ai.okou.android.state.UploadedAttachmentReturn
import ai.okou.android.state.rememberComposerDestinationPanel
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.launch

internal class AttachmentSendConfirmation(
    val skip: AttachmentSkip,
    val restoreKeyboard: Boolean,
)

@Stable
internal class ComposerDestinationState(
    val panel: MutableState<ComposerDestinationPanel?>,
    val returnFocus: MutableState<Pair<ComposerDraftPosition, Boolean>?>,
) {
    fun clear() {
        panel.value = null
        returnFocus.value = null
    }
}

@Composable
internal fun rememberComposerDestinationState(
    targetKey: String,
    hasProjects: Boolean,
): ComposerDestinationState {
    val panel =
        if (hasProjects) rememberComposerDestinationPanel(targetKey)
        else remember { mutableStateOf<ComposerDestinationPanel?>(null) }
    val returnFocus =
        remember(targetKey) { mutableStateOf<Pair<ComposerDraftPosition, Boolean>?>(null) }
    return remember(panel, returnFocus) { ComposerDestinationState(panel, returnFocus) }
}

@Composable
internal fun resolveComposerDestination(
    entry: ComposerEntry,
    selectedDestination: DraftSendDestination,
    hasDraft: Boolean,
    workspaceSendPending: Boolean,
    sendProjects: List<ConfirmedProject>?,
    sendDestination: ComposerDestination?,
    openDestination: () -> Unit,
): ComposerDestination? =
    sendDestination
        ?: sendProjects
            ?.takeIf { entry.pending?.firstInput == null && entry.createdThreadId == null }
            ?.let { projects ->
                val projectId = selectedDestination.projectId
                val name =
                    selectedDestination.projectName
                        ?: if (projectId == null) {
                            stringResource(R.string.composer_no_project)
                        } else {
                            projects.firstOrNull { it.id == projectId }?.name
                                ?: stringResource(ChatListR.string.chat_project_name)
                        }
                ComposerDestination(
                    name,
                    when {
                        selectedDestination.projectName != null ->
                            UiR.drawable.okou_ic_create_new_folder
                        projectId != null -> UiR.drawable.okou_ic_folder
                        else -> null
                    },
                    onSelect = openDestination,
                    selectionEnabled = !workspaceSendPending && hasDraft,
                    isProject = projectId != null || selectedDestination.projectName != null,
                )
            }

@Composable
internal fun ComposerDestinationHost(
    model: ChatComposerModel,
    target: ComposerTarget,
    selectedDestination: DraftSendDestination,
    hasDraft: Boolean,
    canChooseDestination: Boolean,
    sendProjects: List<ConfirmedProject>?,
    destinationState: ComposerDestinationState,
    dismissOverlaysToken: Int,
    dismissChatOptions: Boolean,
    latestActiveInput: State<JournalEditor>,
    latestActiveFocus: State<FocusRequester>,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedWhenInteractive(
        destinationState.panel.value == null,
        destinationState.returnFocus.value,
    ) {
        val (original, restoreIme) =
            destinationState.returnFocus.value ?: return@LaunchedWhenInteractive
        if (destinationState.panel.value == null) {
            withFrameNanos {}
            latestActiveFocus.value.requestFocus()
            if (latestActiveInput.value.text == original.text) {
                latestActiveInput.value.select(original.selection)
            }
            if (restoreIme) keyboard?.show()
            destinationState.returnFocus.value = null
        }
    }
    LaunchedEffect(hasDraft, canChooseDestination) {
        if (hasDraft && !canChooseDestination) destinationState.clear()
    }
    if (
        canChooseDestination &&
            sendProjects != null &&
            hasDraft &&
            dismissOverlaysToken == 0 &&
            !dismissChatOptions
    ) {
        when (val panel = destinationState.panel.value) {
            ComposerDestinationPanel.Picker ->
                FirstInputDestinationSheet(
                    sendProjects,
                    selectedDestination,
                    dismiss = { destinationState.panel.value = null },
                    select = {
                        model.selectDestination(target, it)
                        destinationState.panel.value = null
                    },
                    nameProject = {
                        destinationState.panel.value =
                            ComposerDestinationPanel.NewProject(
                                ProjectCreationEditor(
                                    restoreFocus = false,
                                    initialName = selectedDestination.projectName.orEmpty(),
                                ),
                            )
                    },
                )
            is ComposerDestinationPanel.NewProject ->
                CreateProjectNameDialog(
                    panel.editor,
                    create = {
                        model.selectDestination(target, DraftSendDestination(projectName = it))
                        destinationState.panel.value = null
                    },
                    dismiss = { destinationState.panel.value = null },
                )
            null -> Unit
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ComposerFocusEffects(
    model: ChatComposerModel,
    target: ComposerTarget,
    draftKey: String,
    hasDraft: Boolean,
    editingEnabled: Boolean,
    observeDraft: Boolean,
    interactive: Boolean,
    input: JournalEditor,
    editorFocus: FocusRequester,
    activeEditorReady: Boolean,
    latestActiveInput: State<JournalEditor>,
    latestActiveFocus: State<FocusRequester>,
    hasFeedback: Boolean,
    editorBlocks: List<ComposerEditorBlock>,
    focusedBlockId: String?,
    blockHandles: SnapshotStateMap<String, ComposerBlockHandle>,
    onLastActiveBlockChanged: (String) -> Unit,
    dismissOverlaysToken: Int,
    uploadedAttachmentReturn: MutableState<UploadedAttachmentReturn?>,
    restoreSendFocus: MutableState<Boolean>,
    sendEnabled: Boolean,
    sendFocus: FocusRequester,
    returnImage: MutableState<String?>,
    attachmentsEmpty: Boolean,
    attachmentOptionsFocus: FocusRequester,
    followup: String?,
    insertFollowup: (String) -> Boolean,
    onFollowupInserted: () -> Unit,
    focusOnOpen: Boolean,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val inputMode = LocalInputModeManager.current
    LaunchedWhenInteractive(
        target.key,
        hasDraft,
        dismissOverlaysToken,
        uploadedAttachmentReturn.value,
        activeEditorReady,
    ) {
        if (dismissOverlaysToken > 0) {
            uploadedAttachmentReturn.value = null
            return@LaunchedWhenInteractive
        }
        val restore =
            uploadedAttachmentReturn.value?.takeIf { hasDraft && activeEditorReady }
                ?: return@LaunchedWhenInteractive
        withFrameNanos {}
        if (restore.focused && editingEnabled) {
            latestActiveFocus.value.requestFocus()
            if (restore.keyboard) keyboard?.show()
        }
        latestActiveInput.value.select(restore.selection)
        uploadedAttachmentReturn.value = null
    }
    LaunchedWhenInteractive(restoreSendFocus.value, activeEditorReady) {
        if (restoreSendFocus.value && (sendEnabled || activeEditorReady)) {
            withFrameNanos {}
            if (inputMode.inputMode == InputMode.Keyboard) {
                if (sendEnabled) sendFocus.requestFocus()
                else latestActiveFocus.value.requestFocus()
            }
            restoreSendFocus.value = false
        }
    }
    val draftPreviewReturn =
        model.draftPreviewReturn?.takeIf {
            it.targetKey == target.key && it.draftKey == draftKey
        }
    LaunchedWhenInteractive(model.draftPreviewReturn, target.key, draftKey, dismissOverlaysToken) {
        if (dismissOverlaysToken > 0) {
            model.consumeDraftPreviewReturn(target.key, draftKey)
            return@LaunchedWhenInteractive
        }
        val returning =
            model.consumeDraftPreviewReturn(target.key, draftKey) ?: return@LaunchedWhenInteractive
        if (returning.restoreKeyboard) input.keyboardRequested = true
        else if (inputMode.inputMode == InputMode.Keyboard) returnImage.value = returning.returnKey
    }
    LaunchedWhenInteractive(returnImage.value, attachmentsEmpty) {
        if (returnImage.value != null && attachmentsEmpty) {
            attachmentOptionsFocus.requestFocus()
            returnImage.value = null
        }
    }
    LaunchedWhenInteractive(input, input.keyboardRequested, activeEditorReady) {
        if (input.keyboardRequested && activeEditorReady) {
            withFrameNanos {}
            latestActiveFocus.value.requestFocus()
            keyboard?.show()
            input.keyboardRequested = false
        }
    }
    LaunchedWhenInteractive(target, followup, hasDraft, activeEditorReady) {
        if (followup == null || !hasDraft || !activeEditorReady) return@LaunchedWhenInteractive
        if (!insertFollowup(followup)) return@LaunchedWhenInteractive
        onFollowupInserted()
    }
    val pendingBlockFocus = model.blockFocusRequest?.takeIf { it.targetKey == target.key }
    LaunchedWhenInteractive(
        pendingBlockFocus,
        hasDraft,
        hasFeedback,
        focusedBlockId,
        blockHandles.keys.toSet(),
    ) {
        val request = pendingBlockFocus ?: return@LaunchedWhenInteractive
        if (!hasDraft) return@LaunchedWhenInteractive
        if (!editingEnabled) {
            model.consumeBlockFocus(request.token)
            return@LaunchedWhenInteractive
        }
        val requestedBlockId = request.blockId
        if (requestedBlockId == null) {
            if (hasFeedback) return@LaunchedWhenInteractive
            withFrameNanos {}
            editorFocus.requestFocus()
            keyboard?.show()
            model.consumeBlockFocus(request.token)
            return@LaunchedWhenInteractive
        }
        val handle = blockHandles[requestedBlockId]
        if (handle == null) {
            val mountable = editorBlocks.any {
                it.id == requestedBlockId && it.isVisible(focusedBlockId)
            }
            if (!mountable) model.consumeBlockFocus(request.token)
            return@LaunchedWhenInteractive
        }
        onLastActiveBlockChanged(requestedBlockId)
        withFrameNanos {}
        handle.bringIntoViewRequester.bringIntoView()
        handle.focusRequester.requestFocus()
        keyboard?.show()
        model.consumeBlockFocus(request.token)
    }
    var initialFocusHandled by remember(target.key, focusOnOpen) { mutableStateOf(false) }
    LaunchedWhenInteractive(target.key, focusOnOpen, hasDraft, activeEditorReady) {
        if (
            !initialFocusHandled && focusOnOpen && hasDraft && editingEnabled && activeEditorReady
        ) {
            initialFocusHandled = true
            if (
                pendingBlockFocus == null &&
                    uploadedAttachmentReturn.value == null &&
                    draftPreviewReturn == null &&
                    returnImage.value == null &&
                    !input.keyboardRequested
            ) {
                withFrameNanos {}
                latestActiveFocus.value.requestFocus()
                keyboard?.show()
            }
        }
    }
    if (interactive) {
        LifecycleResumeEffect(model, target, observeDraft) {
            model.open(target)
            if (observeDraft) model.observe(target)
            onPauseOrDispose { model.pause(target) }
        }
    }
}

@Composable
internal fun ComposerPendingEntryEffect(
    pendingEntry: PendingComposerEntry?,
    targetKey: String,
    draftKey: String,
    hasDraft: Boolean,
    activeEditorReady: Boolean,
    editingEnabled: Boolean,
    workspacePreparing: Boolean,
    dismissOverlaysToken: Int,
    dismissChatOptions: Boolean,
    voiceAvailable: Boolean,
    voiceBusy: Boolean,
    voice: VoiceControls?,
    attachmentPicker: ChatAttachmentPicker?,
    conversationSnackbar: SnackbarHostState?,
    latestActiveFocus: State<FocusRequester>,
    onPendingEntryHandled: (String) -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val feedbackScope = rememberCoroutineScope()
    val cameraUnavailable = stringResource(R.string.chat_attachment_camera_unavailable)
    val latestPendingEntryHandled by rememberUpdatedState(onPendingEntryHandled)
    LaunchedWhenInteractive(
        pendingEntry?.id,
        hasDraft,
        activeEditorReady,
        editingEnabled,
        workspacePreparing,
        dismissOverlaysToken,
        dismissChatOptions,
        voiceAvailable,
        voiceBusy,
        voice != null,
        attachmentPicker != null,
    ) {
        val request = pendingEntry ?: return@LaunchedWhenInteractive
        if (!hasDraft || !activeEditorReady || dismissOverlaysToken > 0 || dismissChatOptions) {
            return@LaunchedWhenInteractive
        }
        val requiresReadyWorkspace =
            when (request.kind) {
                PendingComposerEntryKind.FocusInput -> false
                PendingComposerEntryKind.StartVoice,
                PendingComposerEntryKind.TakePhoto,
                PendingComposerEntryKind.PickPhotos,
                PendingComposerEntryKind.PickFiles -> true
            }
        if (requiresReadyWorkspace && workspacePreparing) return@LaunchedWhenInteractive
        withFrameNanos {}
        when (request.kind) {
            PendingComposerEntryKind.FocusInput -> {
                if (editingEnabled) {
                    latestActiveFocus.value.requestFocus()
                    keyboard?.show()
                }
            }
            PendingComposerEntryKind.StartVoice -> {
                if (voiceBusy) {
                    // Leave an active voice capture or transcription untouched.
                } else {
                    val controls = voice?.takeIf { voiceAvailable }
                    if (controls != null) {
                        controls.request(false)
                    } else if (editingEnabled) {
                        latestActiveFocus.value.requestFocus()
                        keyboard?.show()
                    }
                }
            }
            PendingComposerEntryKind.TakePhoto -> {
                val picker = attachmentPicker
                when {
                    editingEnabled && picker != null && picker.canTakePhoto ->
                        picker.takePhoto(draftKey, targetKey) {
                            conversationSnackbar?.let { snackbar ->
                                feedbackScope.launch {
                                    snackbar.showFeedbackFailure(cameraUnavailable)
                                }
                            }
                        }
                    editingEnabled && picker != null ->
                        conversationSnackbar?.let { snackbar ->
                            feedbackScope.launch { snackbar.showFeedbackFailure(cameraUnavailable) }
                        }
                    editingEnabled -> {
                        latestActiveFocus.value.requestFocus()
                        keyboard?.show()
                    }
                }
            }
            PendingComposerEntryKind.PickPhotos -> {
                if (editingEnabled && attachmentPicker != null) {
                    attachmentPicker.pick(true, draftKey, targetKey, null)
                } else if (editingEnabled) {
                    latestActiveFocus.value.requestFocus()
                    keyboard?.show()
                }
            }
            PendingComposerEntryKind.PickFiles -> {
                if (editingEnabled && attachmentPicker != null) {
                    attachmentPicker.pick(false, draftKey, targetKey, null)
                } else if (editingEnabled) {
                    latestActiveFocus.value.requestFocus()
                    keyboard?.show()
                }
            }
        }
        latestPendingEntryHandled(request.id)
    }
}

@Composable
internal fun ComposerAttachmentConfirmationDialog(
    request: AttachmentSendConfirmation?,
    inputState: State<ComposerState>,
    target: ComposerTarget,
    sendEnabled: Boolean,
    clips: List<DraftChatAttachment>,
    onFinish: (AttachmentSendConfirmation, Boolean) -> Unit,
) {
    if (request == null) return
    val currentSkip by
        remember(inputState, target) {
            derivedStateOf(structuralEqualityPolicy()) { inputState.value.attachmentSkip(target) }
        }
    LaunchedEffect(request, currentSkip, sendEnabled) {
        if (!sendEnabled || request.skip != currentSkip) onFinish(request, false)
    }
    OkouConfirmationDialog(
        title = stringResource(R.string.composer_skip_attachments_title),
        confirm = stringResource(R.string.composer_skip_attachments_send),
        dismissLabel = stringResource(R.string.composer_skip_attachments_edit),
        onDismiss = { onFinish(request, false) },
        onConfirm = { onFinish(request, true) },
        confirmEnabled = sendEnabled && request.skip == currentSkip,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val files = request.skip.attachments
            Text(
                pluralStringResource(
                    R.plurals.composer_skip_attachments_message,
                    files.size,
                    files.size,
                ),
            )
            Column {
                files.forEach { file ->
                    Row {
                        Text("•", Modifier.width(20.dp).clearAndSetSemantics {})
                        val name =
                            if (file.voice) {
                                val voiceLabel = stringResource(R.string.voice_message)
                                val index = clips.indexOf(file)
                                if (clips.size > 1 && index >= 0) {
                                    "$voiceLabel · ${stringResource(R.string.voice_clip, index + 1, clips.size)}"
                                } else voiceLabel
                            } else file.filename
                        Text(name, Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
internal fun ComposerDraftPreviewModal(
    model: ChatComposerModel,
    target: ComposerTarget,
    previewVisit: ChatDraftPreviewVisit?,
    hostDraftPreviewInRoute: Boolean,
    attachments: List<DraftChatAttachment>,
) {
    if (hostDraftPreviewInRoute || previewVisit == null) return
    val closePreview = { model.closeDraftPreview(restoreFocus = true) }
    ModalLocalFileViewerDialog(onBack = closePreview) { dismiss ->
        key(previewVisit) {
            ChatDraftPreviewViewer(
                model = model,
                target = target,
                visit = previewVisit,
                attachments = attachments,
                wide = false,
                handleSystemBack = false,
                onBack = dismiss,
            )
        }
    }
}
