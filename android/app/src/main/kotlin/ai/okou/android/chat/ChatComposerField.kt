package ai.okou.android.chat

import ai.okou.android.LocalWorkspacePaneInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.WorkspacePaneBackHandler
import ai.okou.android.api.generated.ComposerWorkflowsItem
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.connectors.ChatConnectorOptions
import ai.okou.android.connectors.ConnectorAccountTarget
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.isAtLeastMediumWindowWidth
import ai.okou.android.isShortWindowHeight
import ai.okou.android.retainWorkspacePageValue
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.state.UploadedAttachmentReturn
import ai.okou.android.state.rememberDraftAttachmentsOpen
import ai.okou.android.state.rememberJournalEditor
import ai.okou.android.state.rememberUploadedAttachmentReturn
import ai.okou.android.workspaceListPaneWidth
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun TextFieldValue.sameDraftPosition(other: TextFieldValue?): Boolean =
    other != null && text == other.text && selection == other.selection

private data class CompactWorkflowVisit(
    val token: WorkflowToken,
    val draft: TextFieldValue,
    val keyboardVisible: Boolean,
)

// Keep original line breaks in the journal and preserve native selection offsets.
private val CompactDraftDisplay = VisualTransformation { text ->
    val line = text.text.replace('\n', ' ').replace('\r', ' ')
    TransformedText(if (line == text.text) text else AnnotatedString(line), OffsetMapping.Identity)
}

private data class DraftImageRequest(
    val attachment: DraftChatAttachment,
    val restoreKeyboard: Boolean,
    val unavailable: () -> Unit,
)

private data class AttachmentSendConfirmation(
    val skip: AttachmentSkip,
    val restoreKeyboard: Boolean,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatComposerField(
    model: ChatComposerModel,
    target: ComposerTarget,
    modifier: Modifier = Modifier,
    followup: String? = null,
    onFollowupInserted: () -> Unit = {},
    beforeSend: () -> Unit = {},
    sendAvailable: Boolean = true,
    workspacePreparing: Boolean = false,
    connectorOptions: ChatConnectorOptions? = null,
    manageConnectors: (ConnectorAccountTarget?) -> Unit = {},
    defaultModel: DefaultModelSettings? = null,
    conversationModel: ConversationModelControls? = null,
    conversationSnackbar: SnackbarHostState? = null,
    onOptionsFeedbackInOverlay: (Boolean) -> Unit = {},
    onConnectorFeedbackInSheet: (Boolean) -> Unit = {},
    attachmentPicker: ChatAttachmentPicker? = null,
    openUploadedAttachment: ((ChatAttachmentReference) -> Unit)? = null,
    attachmentImages: InlineArtifactImages? = null,
    workflowOverlay: ComposerWorkflowOverlay? = null,
    appBarHeight: Dp = 64.dp,
    inputLabel: Int = R.string.composer_message,
    focusOnOpen: Boolean = false,
    editAvailable: Boolean = true,
    submitInPlace: ((AttachmentSkip?) -> Unit)? = null,
    sendProjects: List<ConfirmedProject>? = null,
    sendDestination: ComposerDestination? = null,
    compactForIme: Boolean = false,
    dismissOverlaysToken: Int = 0,
    dismissChatOptions: Boolean = false,
    onChatOptionsDismissed: () -> Unit = {},
    editorKey: Any = target.key,
    openModelFromRecovery: Boolean = false,
    onRecoveryModelOpened: () -> Unit = {},
) {
    val interactive = LocalWorkspacePaneInteractive.current
    val state =
        retainWorkspacePageValue(interactive, model.uiState.collectAsStateWithLifecycle().value)
    val focus = LocalFocusManager.current
    val entry = state.entry(target)
    val attachments = state.attachments(target)
    val draftKey = state.draftKey(target)
    val input =
        rememberJournalEditor(
            state.journal?.let { entry.text } ?: state.openingText(target),
            editorKey,
        )
    val window = currentWindowSizeDp()
    val shortWindow = isShortWindowHeight(window.height)
    val compactAttachments = shortWindow || compactForIme
    val listPaneWidth = workspaceListPaneWidth(window.width, window.height)
    val wide = listPaneWidth != null
    val horizontalInset = composerHorizontalInset(window)
    val bottomInset =
        when {
            compactForIme -> 0.dp
            shortWindow -> 8.dp
            wide -> ChatPaneBottomInset
            else -> 14.dp
        }
    val colors = MaterialTheme.colorScheme
    val cardShape = RoundedCornerShape(20.dp)
    val label = stringResource(inputLabel)
    val placeholder =
        if (inputLabel == R.string.composer_message) stringResource(R.string.composer_empty_prompt)
        else label
    val sendLabel = stringResource(R.string.composer_send)
    var inputFocused by remember { mutableStateOf(false) }
    val editorFocus = remember(editorKey) { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val imeVisible = WindowInsets.isImeVisible
    val selectedDestination = entry.sendDestination ?: DraftSendDestination(target.projectId)
    var choosingDestination by remember(target.key) { mutableStateOf(false) }
    var namingDestination by remember(target.key) { mutableStateOf(false) }
    var destinationReturn by
        remember(target.key) { mutableStateOf<Pair<TextFieldValue, Boolean>?>(null) }
    val captureDestinationReturn = rememberUpdatedState {
        destinationReturn = if (inputFocused) input.value to imeVisible else null
        choosingDestination = true
    }
    val openDestination = remember(target.key) { { captureDestinationReturn.value() } }
    LaunchedEffect(interactive, choosingDestination, namingDestination) {
        if (!interactive) return@LaunchedEffect
        val (original, restoreIme) = destinationReturn ?: return@LaunchedEffect
        if (!choosingDestination && !namingDestination) {
            withFrameNanos {}
            editorFocus.requestFocus()
            if (input.value.text == original.text)
                input.replace(input.value.copy(selection = original.selection))
            if (restoreIme) keyboard?.show()
            destinationReturn = null
        }
    }
    val workspaceSendPending = sendProjects != null && state.firstInputPending
    val destination =
        sendDestination
            ?: sendProjects
                ?.takeIf { entry.pending?.firstInput == null && entry.createdThreadId == null }
                ?.let { projects ->
                    val projectId = selectedDestination.projectId
                    val name =
                        selectedDestination.projectName
                            ?: if (projectId == null) {
                                stringResource(R.string.chat_project_outside)
                            } else
                                projects.firstOrNull { it.id == projectId }?.name
                                    ?: stringResource(R.string.chat_project_name)
                    ComposerDestination(
                        name,
                        when {
                            selectedDestination.projectName != null ->
                                R.drawable.ic_create_new_folder
                            projectId != null -> R.drawable.ic_folder
                            else -> null
                        },
                        onSelect = openDestination,
                        selectionEnabled = !workspaceSendPending && state.journal != null,
                    )
                }
    if (sendProjects != null && choosingDestination && !workspaceSendPending) {
        FirstInputDestinationSheet(
            sendProjects,
            selectedDestination,
            dismiss = { choosingDestination = false },
            select = {
                model.selectDestination(target, it)
                choosingDestination = false
            },
            nameProject = {
                choosingDestination = false
                namingDestination = true
            },
        )
    }
    if (sendProjects != null && namingDestination && !workspaceSendPending) {
        CreateProjectSheet(
            remember { ProjectCreationEditor(false, selectedDestination.projectName.orEmpty()) },
            phase = null,
            create = {
                model.selectDestination(target, DraftSendDestination(projectName = it))
                namingDestination = false
            },
            dismiss = { namingDestination = false },
            useNameOnly = true,
        )
    }
    val editorDescription =
        destination?.let { stringResource(R.string.composer_project_destination, label, it.name) }
            ?: label
    val textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface)
    val lineHeight = with(LocalDensity.current) { textStyle.lineHeight.toDp() }
    val textPadding =
        when {
            compactForIme -> 2.dp
            shortWindow -> 8.dp
            else -> 6.dp
        }
    val minimumTextHeight =
        maxOf(48.dp, lineHeight + if (compactAttachments) textPadding * 2 else 22.dp)
    val maximumTextHeight =
        if (shortWindow) minimumTextHeight
        else maxOf(minimumTextHeight, (window.height * 0.3f).dp.coerceIn(48.dp, 160.dp))
    val restoreFocusOnResize = remember(shortWindow) { inputFocused }
    val currentShortWindow by rememberUpdatedState(shortWindow)
    val sendFocus = remember(editorKey) { FocusRequester() }
    val attachmentOptionsFocus = remember(editorKey) { FocusRequester() }
    val latestInput by rememberUpdatedState(input)
    var inputBeforeOptions by remember(target.key) { mutableStateOf<TextFieldValue?>(null) }
    val hasDraft = state.journal != null
    var uploadedAttachmentReturn by rememberUploadedAttachmentReturn(target.key)
    val openUploaded = openUploadedAttachment?.let { open ->
        { attachment: ChatAttachmentReference ->
            uploadedAttachmentReturn =
                UploadedAttachmentReturn(latestInput.value.selection, inputFocused, imeVisible)
            open(attachment)
        }
    }
    LaunchedEffect(interactive, target.key, hasDraft, dismissOverlaysToken) {
        if (!interactive) return@LaunchedEffect
        if (dismissOverlaysToken > 0) {
            uploadedAttachmentReturn = null
            return@LaunchedEffect
        }
        val restore = uploadedAttachmentReturn?.takeIf { hasDraft } ?: return@LaunchedEffect
        withFrameNanos {}
        if (restore.focused && editAvailable) {
            editorFocus.requestFocus()
            if (restore.keyboard) keyboard?.show()
        }
        val editor = latestInput
        editor.replace(editor.value.copy(selection = restore.selection))
        uploadedAttachmentReturn = null
    }
    val editingEnabled by
        rememberUpdatedState(editAvailable && (target.suggestionId == null || hasDraft))
    val workflowCatalog = model.workflowCatalog
    val showAttachmentCount = compactAttachments && attachments.isNotEmpty()
    val workflowState =
        workflowCatalog?.state?.collectAsStateWithLifecycle()?.value ?: ComposerWorkflowState()
    val workflowToken =
        if (interactive && editingEnabled && workflowCatalog != null && inputFocused)
            input.value.activeWorkflowToken()
        else null
    var dismissedWorkflowInput by remember(target.key) { mutableStateOf<TextFieldValue?>(null) }
    var workflowAnchor by remember(target.key) { mutableStateOf(IntRect.Zero) }
    val workflowOwner = remember(target.key) { Any() }
    var composerBounds by remember(target.key) { mutableStateOf(Rect.Zero) }
    val workflowQuery = workflowToken?.query.orEmpty()
    val workflowCandidates =
        remember(workflowState.snapshot, workflowQuery, workflowToken != null) {
            if (workflowToken == null) WorkflowCandidates()
            else workflowState.snapshot?.candidates(workflowQuery) ?: WorkflowCandidates()
        }
    val workflowPosition = rememberLazyListState()
    var highlightedWorkflow by remember(target.key, workflowToken) { mutableStateOf<String?>(null) }
    val workflowHeight =
        workflowPanelHeight(
            workflowAnchor,
            appBarHeight,
            workflowCandidates.recent.isNotEmpty(),
        )
    var compactWorkflow by
        remember(model, target.key) { mutableStateOf<CompactWorkflowVisit?>(null) }
    var restoreWorkflowKeyboard by remember(model, target.key) { mutableStateOf<Boolean?>(null) }
    val workflowDismissed = input.value.sameDraftPosition(dismissedWorkflowInput)
    val workflowSuggestionsAvailable =
        workflowToken != null &&
            !workflowDismissed &&
            conversationSnackbar?.currentSnackbarData == null
    val workflowOpen =
        LocalWorkspacePaneInteractive.current &&
            workflowSuggestionsAvailable &&
            workflowHeight != null &&
            compactWorkflow == null
    val compactToken = workflowToken.takeIf {
        workflowSuggestionsAvailable &&
            workflowHeight == null &&
            workflowAnchor.width > 0 &&
            input.value.composition == null
    }
    LaunchedEffect(compactToken, compactWorkflow) {
        if (compactToken != null && compactWorkflow == null) {
            val current = latestInput.value
            if (
                current.composition == null &&
                    current.activeWorkflowToken() == compactToken &&
                    !current.sameDraftPosition(dismissedWorkflowInput)
            ) {
                compactWorkflow = CompactWorkflowVisit(compactToken, current, imeVisible)
            }
        }
    }
    LaunchedEffect(interactive, restoreWorkflowKeyboard) {
        if (!interactive) return@LaunchedEffect
        val wasVisible = restoreWorkflowKeyboard ?: return@LaunchedEffect
        if (editingEnabled && editorFocus.requestFocus() && wasVisible) keyboard?.show()
        restoreWorkflowKeyboard = null
    }
    fun dismissWorkflow() {
        dismissedWorkflowInput = latestInput.value
    }
    if (workflowOpen && workflowOverlay != null) {
        DisposableEffect(workflowOverlay, workflowOwner) {
            workflowOverlay.register(workflowOwner, composerBounds, ::dismissWorkflow)
            onDispose { workflowOverlay.unregister(workflowOwner) }
        }
    }
    fun chooseWorkflow(item: ComposerWorkflowsItem, token: WorkflowToken?) {
        if (!editingEnabled) return
        val editor = latestInput
        if (token != null && editor.value.activeWorkflowToken() != token) return
        val updated = editor.value.insertWorkflow(item.name, token)
        dismissedWorkflowInput = updated
        editor.replace(updated)
        if (updated.text != editor.value.text) model.edit(target, updated.text)
    }
    val workflowVisitToken =
        (compactWorkflow?.token ?: workflowToken.takeUnless { workflowDismissed }).takeIf {
            interactive
        }
    val workflowStart = workflowVisitToken?.range?.start
    LaunchedEffect(target.key, workflowStart, workflowCatalog) {
        if (workflowStart != null) workflowCatalog?.refresh()
    }
    LaunchedEffect(workflowOpen, workflowQuery) {
        if (workflowOpen) workflowPosition.requestScrollToItem(0)
    }
    var keyboardWasVisible by remember(target.key) { mutableStateOf(false) }
    LaunchedEffect(imeVisible) {
        if (keyboardWasVisible && !imeVisible && workflowOpen) dismissWorkflow()
        keyboardWasVisible = imeVisible
    }
    WorkspacePaneBackHandler(enabled = workflowOpen && !imeVisible, onBack = ::dismissWorkflow)
    val latestAttachments by rememberUpdatedState(attachments)
    var requestedImage by remember(target, draftKey) { mutableStateOf<DraftImageRequest?>(null) }
    var returnImage by remember(target, draftKey) { mutableStateOf<String?>(null) }
    var restoreKeyboard by remember(target, draftKey) { mutableStateOf(false) }
    var attachmentConfirmation by
        remember(model, target, draftKey) {
            mutableStateOf<AttachmentSendConfirmation?>(null)
        }
    var restoreSendFocus by remember(model, target, draftKey) { mutableStateOf(false) }
    LaunchedEffect(dismissChatOptions) {
        if (dismissChatOptions) inputBeforeOptions = null
    }
    LaunchedEffect(dismissOverlaysToken) {
        if (dismissOverlaysToken > 0) {
            choosingDestination = false
            namingDestination = false
            destinationReturn = null
            inputBeforeOptions = null
            uploadedAttachmentReturn = null
            requestedImage = null
            returnImage = null
            restoreKeyboard = false
            restoreSendFocus = false
            attachmentConfirmation = null
            compactWorkflow = null
            restoreWorkflowKeyboard = null
            val current = latestInput.value
            latestInput.replace(current.copy(selection = TextRange(current.text.length)))
        }
    }
    val sendEnabled = sendAvailable && state.canSend(target)
    fun canRequestSend(current: ComposerState): Boolean = sendAvailable && current.canSend(target)

    fun send(skip: AttachmentSkip?): Boolean {
        val current = model.uiState.value
        if (!canRequestSend(current) || current.attachmentSkip(target) != skip) return false
        focus.clearFocus()
        beforeSend()
        if (submitInPlace == null) model.send(target, defaultModel?.state?.value?.options, skip)
        else submitInPlace(skip)
        return true
    }
    fun dismissAttachmentConfirmation() {
        val request = attachmentConfirmation ?: return
        attachmentConfirmation = null
        if (request.restoreKeyboard) restoreKeyboard = true else restoreSendFocus = true
    }
    val currentSkip = attachmentConfirmation?.let { state.attachmentSkip(target) }
    LaunchedEffect(attachmentConfirmation, currentSkip, sendEnabled) {
        val request = attachmentConfirmation ?: return@LaunchedEffect
        if (!sendEnabled || request.skip != currentSkip) dismissAttachmentConfirmation()
    }
    LaunchedEffect(interactive, restoreSendFocus) {
        if (interactive && restoreSendFocus) {
            withFrameNanos {}
            if (sendEnabled) sendFocus.requestFocus() else editorFocus.requestFocus()
            restoreSendFocus = false
        }
    }
    val imageVisit =
        model.draftImageVisit?.takeIf {
            it.targetKey == target.key && it.draftKey == draftKey
        }
    LaunchedEffect(interactive, requestedImage, target.key, draftKey) {
        if (!interactive) return@LaunchedEffect
        val request = requestedImage ?: return@LaunchedEffect
        val tapped = request.attachment
        val candidates = latestAttachments.filter { it.staged && it.contentType.isAttachmentImage }
        val readable =
            withContext(Dispatchers.IO) {
                candidates.mapNotNull { image ->
                    val file = model.attachmentFile(image.key)
                    image.key.takeIf { file.isFile && file.canRead() }
                }
            }
        requestedImage = null
        if (latestAttachments.none { it.key == tapped.key }) return@LaunchedEffect
        val start = readable.indexOf(tapped.key)
        if (start >= 0) {
            if (request.restoreKeyboard) keyboard?.hide()
            model.showDraftImages(
                ChatDraftImageVisit(target.key, draftKey, readable, start, request.restoreKeyboard),
            )
        } else if (tapped.reference != null && openUploaded != null) {
            openUploaded(tapped.reference)
        } else request.unavailable()
    }
    LaunchedEffect(interactive, returnImage, attachments.isEmpty()) {
        if (interactive && returnImage != null && attachments.isEmpty()) {
            attachmentOptionsFocus.requestFocus()
            returnImage = null
        }
    }
    LaunchedEffect(interactive, restoreKeyboard) {
        if (interactive && restoreKeyboard) {
            withFrameNanos {}
            editorFocus.requestFocus()
            keyboard?.show()
            restoreKeyboard = false
        }
    }
    LaunchedEffect(interactive, target, followup, hasDraft) {
        if (!interactive || followup == null || !hasDraft) return@LaunchedEffect
        val editor = latestInput
        val updated = insertConversationFollowup(editor.value.text, followup)
        editor.replace(updated)
        if (updated.text != editor.value.text) model.edit(target, updated.text)
        onFollowupInserted()
        editorFocus.requestFocus()
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(interactive, target.key, focusOnOpen, hasDraft) {
        if (
            interactive &&
                focusOnOpen &&
                hasDraft &&
                editAvailable &&
                uploadedAttachmentReturn == null
        ) {
            withFrameNanos {}
            editorFocus.requestFocus()
            keyboard?.show()
        }
    }
    if (interactive) {
        DisposableEffect(model, target, lifecycle) {
            fun open() {
                model.open(target)
                if (submitInPlace == null) model.observe(target)
            }
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) open()
            }
            lifecycle.addObserver(observer)
            open()
            onDispose { lifecycle.removeObserver(observer) }
        }
    }
    val cardOutline = 1.dp
    val focusOutline = 2.dp
    // The normal outline is drawn inside the measured card, along with the inner padding.
    val cardVerticalPadding =
        when {
            compactForIme -> 0.dp
            wide -> cardOutline + 3.dp
            else -> 5.dp
        }
    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .imePadding()
            .padding(
                start = horizontalInset,
                top = ChatComposerTopInset,
                end = horizontalInset,
                bottom = bottomInset,
            )
            .testTag("chat_composer"),
    ) {
        val textSpace = maxHeight - cardVerticalPadding * 2
        val availableTextHeight =
            minOf(maximumTextHeight, textSpace).coerceAtLeast(minimumTextHeight)
        ComposerScroll(
            destination,
            keepEditorAnchored = { inputFocused && textSpace >= minimumTextHeight },
        ) { cardAnchor ->
            Column(
                Modifier.fillMaxWidth()
                    .then(cardAnchor)
                    .onGloballyPositioned {
                        val position = it.positionInWindow()
                        val x = position.x.roundToInt()
                        val y = position.y.roundToInt()
                        workflowAnchor = IntRect(x, y, x + it.size.width, y + it.size.height)
                        if (workflowOverlay != null) {
                            val bounds = it.boundsInRoot()
                            composerBounds = bounds
                            workflowOverlay.updateComposerBounds(workflowOwner, bounds)
                        }
                    }
                    .testTag("chat_input_card")
                    .clip(cardShape)
                    .background(colors.surfaceContainerLow, cardShape)
                    .border(
                        width = if (inputFocused) focusOutline else cardOutline,
                        color = if (inputFocused) colors.primary else colors.outline,
                        shape = cardShape,
                    )
                    .padding(vertical = cardVerticalPadding),
            ) {
                val attachmentContent: @Composable (Dp) -> Unit = { horizontalPadding ->
                    ChatDraftAttachments(
                        model,
                        attachments,
                        state.attachmentProgress,
                        reselect = {
                            if (editingEnabled)
                                attachmentPicker?.pick(
                                    it.contentType.isAttachmentImage ||
                                        it.contentType.isAttachmentVideo,
                                    draftKey,
                                    target.key,
                                    it.key,
                                )
                        },
                        openUploaded = openUploaded,
                        remoteImages = attachmentImages,
                        threadId = target.threadId.orEmpty(),
                        openLocalImage = { attachment, unavailable ->
                            requestedImage =
                                DraftImageRequest(
                                    attachment,
                                    inputFocused && imeVisible,
                                    unavailable,
                                )
                        },
                        restoreImage = returnImage,
                        onImageFocusRestored = { returnImage = null },
                        editAvailable = editingEnabled,
                        horizontalContentPadding = horizontalPadding,
                        dismissToken = dismissOverlaysToken,
                    )
                }
                // Opening the sheet can dismiss the IME and switch to the inline layout.
                val attachmentsOpen =
                    if (attachments.isNotEmpty()) rememberDraftAttachmentsOpen() else null
                LaunchedEffect(dismissOverlaysToken) {
                    if (dismissOverlaysToken > 0) attachmentsOpen?.value = false
                }
                if (interactive && attachmentsOpen?.value == true)
                    ChatDraftAttachmentsSheet(
                        dismiss = { attachmentsOpen.value = false },
                        content = { attachmentContent(0.dp) },
                    )
                else if (!compactAttachments && attachments.isNotEmpty())
                    Box(Modifier.padding(top = 4.dp, bottom = 4.dp)) { attachmentContent(8.dp) }
                Row(
                    Modifier.fillMaxWidth()
                        .padding(start = focusOutline, end = if (wide) 4.dp else 5.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    ChatConnectorOptionsButton(
                        connectorOptions,
                        model,
                        state,
                        target,
                        inputFocused,
                        editorFocus,
                        manageConnectors,
                        defaultModel,
                        conversationModel,
                        conversationSnackbar = conversationSnackbar,
                        onOptionsFeedbackInOverlay = onOptionsFeedbackInOverlay,
                        onConnectorFeedbackInSheet = onConnectorFeedbackInSheet,
                        buttonFocus = attachmentOptionsFocus,
                        workspacePreparing = workspacePreparing,
                        editAvailable = editingEnabled,
                        openModelFromRecovery = openModelFromRecovery,
                        onRecoveryModelOpened = onRecoveryModelOpened,
                        dismissOptionsToken = dismissOverlaysToken,
                        dismissChatOptions = dismissChatOptions,
                        onChatOptionsDismissed = onChatOptionsDismissed,
                        onOpen = {
                            inputBeforeOptions = latestInput.value.takeIf { inputFocused }
                        },
                        onRestoreEditor = {
                            val previous = inputBeforeOptions
                            val editor = latestInput
                            if (previous != null && previous.text == editor.value.text) {
                                editor.replace(editor.value.copy(selection = previous.selection))
                            }
                            inputBeforeOptions = null
                        },
                        attachmentPickerActive = attachmentPicker?.active == true,
                        selectWorkflow =
                            workflowCatalog?.let { { item -> chooseWorkflow(item, null) } },
                        pickAttachment =
                            attachmentPicker?.let { picker ->
                                { photos ->
                                    if (editingEnabled)
                                        picker.pick(photos, draftKey, target.key, null)
                                }
                            },
                    )
                    if (showAttachmentCount && attachmentsOpen != null)
                        ChatDraftAttachmentCount(attachments) { attachmentsOpen.value = true }
                    // Scroll state saved by Compose belongs to this orientation.
                    key(shortWindow) {
                        BasicTextField(
                            value = input.value,
                            onValueChange = {
                                // A retiring field can clear its selection while focus moves.
                                if (
                                    interactive &&
                                        editingEnabled &&
                                        shortWindow == currentShortWindow
                                ) {
                                    if (input.edit(it)) model.edit(target, it.text)
                                    if (!it.sameDraftPosition(dismissedWorkflowInput))
                                        dismissedWorkflowInput = null
                                }
                            },
                            modifier =
                                Modifier.weight(1f)
                                    .heightIn(
                                        min = minimumTextHeight,
                                        max = availableTextHeight,
                                    )
                                    .focusRequester(editorFocus)
                                    .onFocusChanged {
                                        if (
                                            inputFocused &&
                                                !it.isFocused &&
                                                compactWorkflow == null &&
                                                restoreWorkflowKeyboard == null
                                        )
                                            dismissedWorkflowInput = null
                                        inputFocused = it.isFocused
                                    }
                                    .onPreviewKeyEvent { event ->
                                        if (
                                            !workflowOpen ||
                                                latestInput.value.composition != null ||
                                                event.type != KeyEventType.KeyDown
                                        )
                                            return@onPreviewKeyEvent false
                                        val rows = workflowCandidates.rows
                                        val index = rows.indexOfFirst {
                                            it.workflow.id == highlightedWorkflow
                                        }
                                        when (event.key) {
                                            Key.Escape -> dismissWorkflow()
                                            Key.Enter,
                                            Key.NumPadEnter -> {
                                                val item =
                                                    rows.getOrNull(index)
                                                        ?: return@onPreviewKeyEvent false
                                                chooseWorkflow(item.workflow, workflowToken)
                                            }
                                            Key.DirectionDown,
                                            Key.DirectionUp -> {
                                                if (rows.isEmpty()) return@onPreviewKeyEvent false
                                                val next =
                                                    if (event.key == Key.DirectionDown)
                                                        (index + 1) % rows.size
                                                    else if (index <= 0) rows.lastIndex
                                                    else index - 1
                                                highlightedWorkflow = rows[next].workflow.id
                                                val headings =
                                                    if (workflowCandidates.recent.isEmpty()) 0
                                                    else if (next < workflowCandidates.recent.size)
                                                        1
                                                    else 2
                                                val row = next + headings
                                                val viewport = workflowPosition.layoutInfo
                                                if (
                                                    viewport.visibleItemsInfo.none {
                                                        it.index == row &&
                                                            it.offset >=
                                                                viewport.viewportStartOffset &&
                                                            it.offset + it.size <=
                                                                viewport.viewportEndOffset
                                                    }
                                                )
                                                    workflowPosition.requestScrollToItem(row)
                                            }
                                            else -> return@onPreviewKeyEvent false
                                        }
                                        true
                                    }
                                    .testTag("message_input")
                                    .semantics { contentDescription = editorDescription },
                            enabled = editingEnabled,
                            textStyle = textStyle,
                            cursorBrush = SolidColor(colors.onSurface),
                            singleLine = shortWindow,
                            visualTransformation =
                                if (shortWindow) CompactDraftDisplay else VisualTransformation.None,
                            decorationBox = { editor ->
                                Box(
                                    Modifier.fillMaxWidth()
                                        .padding(
                                            start = if (showAttachmentCount) 4.dp else 0.dp,
                                            top = textPadding,
                                            end = 8.dp,
                                            bottom = textPadding,
                                        ),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    if (input.value.text.isEmpty()) {
                                        Text(
                                            placeholder,
                                            modifier = Modifier.clearAndSetSemantics {},
                                            color = colors.onSurfaceVariant,
                                            style = textStyle,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    editor()
                                }
                            },
                        )
                        if (interactive && restoreFocusOnResize) {
                            LaunchedEffect(editorFocus) { editorFocus.requestFocus() }
                        }
                    }
                    FilledIconButton(
                        onClick = {
                            val current = model.uiState.value
                            if (canRequestSend(current)) {
                                val skip = current.attachmentSkip(target)
                                if (skip == null) send(null)
                                else
                                    attachmentConfirmation =
                                        AttachmentSendConfirmation(skip, imeVisible)
                            }
                        },
                        modifier =
                            Modifier.focusRequester(sendFocus).semantics {
                                contentDescription = sendLabel
                            },
                        enabled = sendEnabled,
                        shape = CircleShape,
                        colors =
                            IconButtonDefaults.filledIconButtonColors(
                                containerColor = colors.primary,
                                contentColor = colors.onPrimary,
                                disabledContainerColor = colors.surfaceVariant,
                                disabledContentColor = colors.onSurfaceVariant,
                            ),
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_arrow_upward),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                if (workflowOpen) {
                    ComposerWorkflowPopup(
                        workflowAnchor,
                        workflowHeight,
                        workflowState,
                        workflowCandidates,
                        workflowPosition,
                        highlightedWorkflow,
                    ) {
                        chooseWorkflow(it, workflowToken)
                    }
                }
            }
        }
    }
    compactWorkflow
        ?.takeIf { interactive }
        ?.let { visit ->
            val feedback = conversationSnackbar?.let { snackbar ->
                val routeFeedback by rememberUpdatedState(onOptionsFeedbackInOverlay)
                DisposableEffect(snackbar) {
                    routeFeedback(true)
                    onDispose { routeFeedback(false) }
                }
                SettingsSheetFeedback(snackbar, manageTimeout = false)
            }
            fun closePicker() {
                dismissWorkflow()
                compactWorkflow = null
                restoreWorkflowKeyboard = visit.keyboardVisible
            }
            SettingsSheet(
                title = stringResource(R.string.composer_workflow_title),
                onDismiss = ::closePicker,
                feedback = feedback,
                alwaysFullScreen = true,
            ) {
                val picker = rememberComposerWorkflowPickerState(visit.token.query)
                ComposerWorkflowPickerContent(
                    checkNotNull(workflowCatalog),
                    picker,
                    refreshOnOpen = false,
                ) {
                    if (latestInput.value.sameDraftPosition(visit.draft)) {
                        chooseWorkflow(it, visit.token)
                    }
                    closePicker()
                }
            }
        }
    attachmentConfirmation
        ?.takeIf { interactive }
        ?.let { request ->
            OkouConfirmationDialog(
                title = stringResource(R.string.composer_skip_attachments_title),
                confirm = stringResource(R.string.composer_skip_attachments_send),
                dismissLabel = stringResource(R.string.composer_skip_attachments_edit),
                onDismiss = ::dismissAttachmentConfirmation,
                onConfirm = {
                    if (send(request.skip)) attachmentConfirmation = null
                    else dismissAttachmentConfirmation()
                },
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
                        files.forEach {
                            Row {
                                Text("•", Modifier.width(20.dp).clearAndSetSemantics {})
                                Text(it.filename, Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    if (interactive && imageVisit != null) {
        key(imageVisit) {
            ChatDraftImageViewer(
                model,
                target,
                imageVisit,
                attachments,
                listPaneWidth?.dp,
            ) {
                model.showDraftImages(null)
                if (imageVisit.restoreKeyboard) restoreKeyboard = true
                else returnImage = imageVisit.keys[imageVisit.start]
            }
        }
    }
}

internal fun insertConversationFollowup(text: String, prompt: String): TextFieldValue {
    var start = text.indexOf(prompt)
    while (start in text.indices) {
        val end = start + prompt.length
        val wholeLines =
            (start == 0 || text[start - 1] == '\n') && (end == text.length || text[end] == '\n')
        if (wholeLines) return TextFieldValue(text, TextRange(start, end))
        start = text.indexOf(prompt, start + 1)
    }
    val separator = if (text.isEmpty() || text.endsWith('\n')) "" else "\n"
    val result = text + separator + prompt
    return TextFieldValue(result, TextRange(result.length))
}

internal val ChatComposerTopInset = 4.dp

internal fun composerHorizontalInset(window: IntSize) =
    when {
        isShortWindowHeight(window.height) -> 12.dp
        isAtLeastMediumWindowWidth(window.width) -> 24.dp
        else -> 20.dp
    }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ComposerScroll(
    destination: ComposerDestination?,
    keepEditorAnchored: () -> Boolean,
    content: @Composable (Modifier) -> Unit,
) {
    val scroll = rememberScrollState()
    val anchor = rememberUpdatedState(keepEditorAnchored)
    val defaultSpec = LocalBringIntoViewSpec.current
    val composerSpec =
        remember(scroll, defaultSpec) {
            object : BringIntoViewSpec by defaultSpec {
                override fun calculateScrollDistance(
                    offset: Float,
                    size: Float,
                    containerSize: Float,
                ): Float {
                    // A fitted editor is already visible at the bottom. Read its current focus
                    // because another control may request scrolling before recomposition.
                    if (scroll.value == 0 && anchor.value()) return 0f
                    return defaultSpec.calculateScrollDistance(offset, size, containerSize)
                }
            }
        }
    ComposerDestinationOverlay(destination) { cardAnchor ->
        CompositionLocalProvider(LocalBringIntoViewSpec provides composerSpec) {
            Column(Modifier.verticalScroll(scroll, reverseScrolling = true)) {
                CompositionLocalProvider(LocalBringIntoViewSpec provides defaultSpec) {
                    content(cardAnchor)
                }
            }
        }
    }
}
