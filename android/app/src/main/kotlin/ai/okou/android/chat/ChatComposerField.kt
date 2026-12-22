package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.entry.PendingComposerEntry
import ai.okou.android.entry.PendingComposerEntryKind
import ai.okou.android.isAtLeastMediumWindowWidth
import ai.okou.android.isShortWindowHeight
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.showFeedbackFailure
import ai.okou.android.state.ComposerDestinationPanel
import ai.okou.android.state.JournalEditor
import ai.okou.android.state.UploadedAttachmentReturn
import ai.okou.android.state.rememberComposerDestinationPanel
import ai.okou.android.state.rememberDraftAttachmentsOpen
import ai.okou.android.state.rememberJournalEditor
import ai.okou.android.state.rememberUploadedAttachmentReturn
import ai.okou.android.workflows.ComposerWorkflow
import ai.okou.android.workflows.WorkflowDirectoryState
import ai.okou.android.workspaceListPaneWidth
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ComposerDraftPosition(val text: String, val selection: TextRange)

internal data class ComposerSnapshot(
    val text: String,
    val selection: TextRange,
    val composition: TextRange?,
    val revision: Int,
    // Another device can bind existing text without changing the editor's text or selection.
    val mentions: List<ComposerInlineMention>,
)

internal fun JournalEditor.draftPosition(): ComposerDraftPosition =
    ComposerDraftPosition(text, selection)

private data class CompactSuggestionVisit<T>(
    val token: T,
    val draft: ComposerDraftPosition,
    val keyboardVisible: Boolean,
)

internal class ComposerTextController(
    val editor: JournalEditor,
    val model: ChatComposerModel,
    val target: ComposerTarget,
    val blockId: String? = null,
) {
    var editingEnabled: Boolean = true
    var currentShortWindow: Boolean = false
    var textLayout: () -> TextLayoutResult? = { null }

    private var pendingMentions: List<ComposerInlineMention>? = null
    private var editRevision by mutableIntStateOf(0)
    private var liveMentionsRevision by mutableIntStateOf(0)
    private var dirty: Boolean = false
    private var dirtyText: String? = null
    private var dirtyExternalRevision: Int = editor.externalRevision

    val revision: Int
        get() = editRevision

    internal fun committedText(
        state: ComposerState,
        target: ComposerTarget = this.target,
    ): String =
        if (blockId == null) state.entry(target).text
        else state.draft(target)?.blockContent(blockId)?.first.orEmpty()

    internal fun committedMentions(
        state: ComposerState,
        target: ComposerTarget = this.target,
    ): List<ComposerInlineMention> =
        if (blockId == null) state.mentions(target)
        else state.draft(target)?.blockContent(blockId)?.second.orEmpty()

    internal fun commitEdit(
        text: String,
        mentions: List<ComposerInlineMention>,
        target: ComposerTarget = this.target,
    ) {
        if (blockId == null) model.edit(target, text, mentions)
        else model.editBlock(target, blockId, text, mentions)
    }

    private fun hasPendingUserEdit(): Boolean =
        dirty && dirtyExternalRevision == editor.externalRevision

    fun liveMentions(committed: List<ComposerInlineMention>): List<ComposerInlineMention> {
        liveMentionsRevision
        if (hasPendingUserEdit() && editor.text == dirtyText) {
            return pendingMentions ?: committed
        }
        val current = model.uiState.value
        return if (committedText(current) == editor.text) committedMentions(current) else committed
    }

    fun handleMentionArrow(event: KeyEvent): Boolean {
        if (event.key != Key.DirectionLeft && event.key != Key.DirectionRight) return false
        if (!event.nativeKeyEvent.hasNoModifiers()) return false
        val spans = liveMentions(emptyList())
        if (spans.isEmpty()) return false
        val selection = editor.selection
        val layout = textLayout() ?: return false
        if (selection.end > layout.layoutInput.text.length) return false
        val backwardKey =
            if (layout.getParagraphDirection(selection.end) == ResolvedTextDirection.Rtl)
                Key.DirectionRight
            else Key.DirectionLeft
        val next =
            moveAcrossMention(selection, spans, backward = event.key == backwardKey) ?: return false
        editor.select(next)
        return true
    }

    fun inputTransformationFor(branchShortWindow: Boolean): InputTransformation =
        InputTransformation {
            if (!editingEnabled || branchShortWindow != currentShortWindow) {
                revertAllChanges()
                return@InputTransformation
            }
            if (this.changes.changeCount == 0) return@InputTransformation
            val baseMentions =
                if (hasPendingUserEdit()) pendingMentions.orEmpty()
                else committedMentions(model.uiState.value)
            val nextMentions = applyMentionInputTransform(this, editor.composition, baseMentions)
            pendingMentions = nextMentions
            dirty = true
            dirtyText = toString()
            dirtyExternalRevision = editor.externalRevision
            editRevision++
            if (nextMentions != baseMentions) liveMentionsRevision++
        }

    fun recordProgrammaticEdit(text: String) {
        dirty = false
        dirtyText = null
        pendingMentions = null
        dirtyExternalRevision = editor.externalRevision
        editor.recordCommittedText(text)
        liveMentionsRevision++
    }

    fun synchronize() {
        if (!dirty) return
        val expectedText = dirtyText
        val expectedExternalRevision = dirtyExternalRevision
        val mentions = pendingMentions.orEmpty()
        dirty = false
        dirtyText = null
        pendingMentions = null
        val text = editor.text
        if (editor.externalRevision != expectedExternalRevision || text != expectedText) {
            if (mentions.isNotEmpty() || committedMentions(model.uiState.value).isNotEmpty()) {
                liveMentionsRevision++
            }
            return
        }
        val previousMentions = committedMentions(model.uiState.value)
        editor.recordCommittedText(text)
        commitEdit(text, mentions)
        if (mentions != previousMentions) liveMentionsRevision++
    }
}

private data class AttachmentSendConfirmation(
    val skip: AttachmentSkip,
    val restoreKeyboard: Boolean,
)

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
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
    defaultModel: DefaultModelSettings? = null,
    modelPicker: ChatModelPickerState? = null,
    conversationSnackbar: SnackbarHostState? = null,
    onOptionsFeedbackInOverlay: (Boolean) -> Unit = {},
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
    openModelDirectly: Boolean = false,
    onDirectModelOpened: () -> Unit = {},
    hostDraftPreviewInRoute: Boolean = false,
    pendingEntry: PendingComposerEntry? = null,
    onPendingEntryHandled: (String) -> Unit = {},
) {
    val inputState = model.uiState.collectAsStateWithLifecycle()
    val state by
        rememberComposerTargetSlice(inputState, target, chooseDestination = sendProjects != null)
    val focus = LocalFocusManager.current
    val entry = state.entry
    val mentions = state.mentions
    val attachments = state.attachments.filterNot { it.voice }
    val clips = state.attachments.filter { it.voice }
    val draftKey = state.draftKey
    val stagedFailures =
        remember(state.attachments) {
            state.attachments.filter { it.staged && it.failure != null }
        }
    if (stagedFailures.isNotEmpty()) {
        LaunchedWhileInteractive(model, draftKey, stagedFailures) {
            model.checkFailedUploads(draftKey, stagedFailures)
        }
    }
    val input =
        rememberJournalEditor(
            state.openingText,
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
    val cameraUnavailable = stringResource(R.string.chat_attachment_camera_unavailable)
    val feedbackScope = rememberCoroutineScope()
    var inputFocused by remember { mutableStateOf(false) }
    val editorFocus = remember(editorKey) { FocusRequester() }
    val blockHandles = remember(editorKey) { mutableStateMapOf<String, ComposerBlockHandle>() }
    var focusedBlockId by remember(editorKey) { mutableStateOf<String?>(null) }
    var lastActiveBlockId by remember(editorKey) { mutableStateOf<String?>(null) }
    LaunchedEffect(state.hasFeedback) {
        if (!state.hasFeedback) {
            focusedBlockId = null
            lastActiveBlockId = null
        } else {
            inputFocused = false
        }
    }
    val keyboard = LocalSoftwareKeyboardController.current
    val imeVisible = WindowInsets.isImeVisible
    val interactive = LocalDestinationInteractive.current
    val resumed = rememberDestinationResumed()
    val selectedDestination = entry.sendDestination ?: DraftSendDestination(target.projectId)
    var destinationPanel by
        if (sendProjects != null) rememberComposerDestinationPanel(target.key)
        else remember { mutableStateOf<ComposerDestinationPanel?>(null) }
    var destinationReturn by
        remember(target.key) { mutableStateOf<Pair<ComposerDraftPosition, Boolean>?>(null) }
    val controller = remember(input, model, target) { ComposerTextController(input, model, target) }
    DisposableEffect(controller) { onDispose { controller.synchronize() } }
    val latestController by rememberUpdatedState(controller)
    val activeBlockId =
        if (!state.hasFeedback) null
        else
            focusedBlockId?.takeIf { it in blockHandles }
                ?: lastActiveBlockId?.takeIf { it in blockHandles }
                ?: state.editorBlocks
                    .lastOrNull { it.isFeedback }
                    ?.id
                    ?.takeIf { it in blockHandles }
    val activeBlockHandle = activeBlockId?.let(blockHandles::get)
    val activeEditorReady = !state.hasFeedback || activeBlockHandle != null
    val activeController = activeBlockHandle?.controller ?: controller
    val activeInput = activeBlockHandle?.editor ?: input
    val activeFocus = activeBlockHandle?.focusRequester ?: editorFocus
    val activeMentions =
        if (activeBlockHandle != null) {
            state.editorBlocks
                .firstOrNull { it.id == activeBlockHandle.blockId }
                ?.mentions
                .orEmpty()
        } else mentions
    val anyEditorFocused = if (state.hasFeedback) focusedBlockId != null else inputFocused
    val latestActiveController by rememberUpdatedState(activeController)
    val latestActiveInput by rememberUpdatedState(activeInput)
    val latestActiveFocus by rememberUpdatedState(activeFocus)
    fun synchronizeAll() {
        controller.synchronize()
        blockHandles.values.forEach { it.controller.synchronize() }
    }
    val latestSynchronizeAll by rememberUpdatedState(::synchronizeAll)
    val captureDestinationReturn = rememberUpdatedState {
        synchronizeAll()
        destinationReturn =
            if (anyEditorFocused) latestActiveInput.draftPosition() to imeVisible else null
        destinationPanel = ComposerDestinationPanel.Picker
    }
    val openDestination = remember(target.key) { { captureDestinationReturn.value() } }
    LaunchedWhenInteractive(destinationPanel == null, destinationReturn) {
        val (original, restoreIme) = destinationReturn ?: return@LaunchedWhenInteractive
        if (destinationPanel == null) {
            withFrameNanos {}
            latestActiveFocus.requestFocus()
            if (latestActiveInput.text == original.text) {
                latestActiveInput.select(original.selection)
            }
            if (restoreIme) keyboard?.show()
            destinationReturn = null
        }
    }
    val workspaceSendPending = state.workspaceSendPending
    val canChooseDestination =
        sendProjects != null &&
            !workspaceSendPending &&
            entry.pending?.firstInput == null &&
            entry.createdThreadId == null
    LaunchedEffect(state.hasDraft, canChooseDestination) {
        if (state.hasDraft && !canChooseDestination) {
            destinationPanel = null
            destinationReturn = null
        }
    }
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
                            projectId != null -> UiR.drawable.okou_ic_folder
                            else -> null
                        },
                        onSelect = openDestination,
                        selectionEnabled = !workspaceSendPending && state.hasDraft,
                    )
                }
    if (
        canChooseDestination && state.hasDraft && dismissOverlaysToken == 0 && !dismissChatOptions
    ) {
        when (val panel = destinationPanel) {
            ComposerDestinationPanel.Picker ->
                FirstInputDestinationSheet(
                    sendProjects,
                    selectedDestination,
                    dismiss = { destinationPanel = null },
                    select = {
                        model.selectDestination(target, it)
                        destinationPanel = null
                    },
                    nameProject = {
                        destinationPanel =
                            ComposerDestinationPanel.NewProject(
                                ProjectCreationEditor(
                                    restoreFocus = false,
                                    initialName = selectedDestination.projectName.orEmpty(),
                                ),
                            )
                    },
                )
            is ComposerDestinationPanel.NewProject ->
                CreateProjectSheet(
                    panel.editor,
                    phase = null,
                    create = {
                        model.selectDestination(target, DraftSendDestination(projectName = it))
                        destinationPanel = null
                    },
                    dismiss = { destinationPanel = null },
                    useNameOnly = true,
                )
            null -> Unit
        }
    }
    val editorDescription =
        destination?.let { stringResource(R.string.composer_project_destination, label, it.name) }
            ?: label
    val textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface)
    val shortWindowState = rememberUpdatedState(shortWindow)
    val activeEffectiveMentions = activeController.liveMentions(activeMentions)
    val committedMentionsState = rememberUpdatedState(mentions)
    val mentionBgState = rememberUpdatedState(colors.secondaryContainer)
    val mentionFgState = rememberUpdatedState(colors.onSecondaryContainer)
    // A new transformation identity restarts Compose's active platform input session.
    val draftDisplay =
        remember(editorKey) {
            OutputTransformation {
                val currentMentions = latestController.liveMentions(committedMentionsState.value)
                val rawText =
                    if (currentMentions.isNotEmpty()) asCharSequence().toString() else null
                if (shortWindowState.value) {
                    for (index in 0 until length) {
                        val ch = charAt(index)
                        if (ch == '\n' || ch == '\r') replace(index, index + 1, " ")
                    }
                }
                if (rawText != null) {
                    val style =
                        SpanStyle(
                            color = mentionFgState.value,
                            background = mentionBgState.value,
                            fontWeight = FontWeight.Medium,
                        )
                    for (mention in normalizeMentions(rawText, currentMentions)) {
                        addStyle(style, mention.start, mention.end)
                    }
                }
            }
        }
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
    val restoreFocusOnResize = remember(shortWindow) { anyEditorFocused }
    val sendFocus = remember(editorKey) { FocusRequester() }
    val attachmentOptionsFocus = remember(editorKey) { FocusRequester() }
    var inputBeforeOptions by remember(target.key) { mutableStateOf<ComposerDraftPosition?>(null) }
    val hasDraft = state.hasDraft
    var uploadedAttachmentReturn by rememberUploadedAttachmentReturn(target.key)
    val openUploaded = openUploadedAttachment?.let { open ->
        { attachment: ChatAttachmentReference ->
            synchronizeAll()
            uploadedAttachmentReturn =
                UploadedAttachmentReturn(latestActiveInput.selection, anyEditorFocused, imeVisible)
            open(attachment)
        }
    }
    LaunchedWhenInteractive(
        target.key,
        hasDraft,
        dismissOverlaysToken,
        uploadedAttachmentReturn,
        activeEditorReady,
    ) {
        if (dismissOverlaysToken > 0) {
            uploadedAttachmentReturn = null
            return@LaunchedWhenInteractive
        }
        val restore =
            uploadedAttachmentReturn?.takeIf { hasDraft && activeEditorReady }
                ?: return@LaunchedWhenInteractive
        withFrameNanos {}
        if (restore.focused && editAvailable) {
            latestActiveFocus.requestFocus()
            if (restore.keyboard) keyboard?.show()
        }
        latestActiveInput.select(restore.selection)
        uploadedAttachmentReturn = null
    }
    val editingEnabled by
        rememberUpdatedState(editAvailable && (target.suggestionId == null || hasDraft))
    controller.editingEnabled = editingEnabled && !state.hasFeedback
    controller.currentShortWindow = shortWindow
    val context = LocalContext.current
    val canReceiveAttachments by
        rememberUpdatedState(
            model.acceptsAttachments || (workspacePreparing && model.canStageAttachments),
        )
    val latestDraftKey by rememberUpdatedState(draftKey)
    val latestTargetKey by rememberUpdatedState(target.key)
    val receiveContentActive = editingEnabled && canReceiveAttachments
    val receiveContentListener =
        remember(editorKey, model, context) {
            ReceiveContentListener { transferableContent ->
                if (!editingEnabled || !canReceiveAttachments) {
                    return@ReceiveContentListener transferableContent
                }
                val partition = partitionReceivedContent(context, transferableContent)
                if (partition.attachments.isNotEmpty()) {
                    latestSynchronizeAll()
                    model.addAttachmentSources(
                        latestDraftKey,
                        latestTargetKey,
                        partition.attachments,
                    )
                }
                partition.remaining
            }
        }
    val workflowCatalog = model.workflowCatalog
    val workflowState =
        key(workflowCatalog) {
            workflowCatalog?.state?.collectAsStateWithLifecycle()?.value ?: WorkflowDirectoryState()
        }
    val canSuggest = editingEnabled && anyEditorFocused && !dismissChatOptions
    val mentionToken =
        if (canSuggest && model.mentionSource != null)
            activeInput.state.activeMentionToken(activeEffectiveMentions)
        else null
    val workflowToken =
        if (canSuggest && workflowCatalog != null && mentionToken == null)
            activeInput.state.activeWorkflowToken(activeEffectiveMentions)
        else null
    var dismissedSuggestionInput by
        remember(target.key) { mutableStateOf<ComposerDraftPosition?>(null) }
    LaunchedEffect(controller) {
        withContext(Dispatchers.Main.immediate) {
            snapshotFlow {
                ComposerSnapshot(
                    controller.editor.text,
                    controller.editor.selection,
                    controller.editor.composition,
                    controller.revision,
                    committedMentionsState.value,
                )
            }
                .collect {
                    controller.synchronize()
                    val currentSelection = controller.editor.selection
                    val currentComposition = controller.editor.composition
                    val currentMentions = controller.committedMentions(model.uiState.value)
                    val snapped =
                        snapMentionSelection(currentSelection, currentComposition, currentMentions)
                    if (controller.editingEnabled && snapped != currentSelection) {
                        controller.editor.select(snapped)
                    }
                    val position = controller.editor.draftPosition()
                    if (
                        controller.editingEnabled &&
                            dismissedSuggestionInput != null &&
                            position != dismissedSuggestionInput
                    ) {
                        dismissedSuggestionInput = null
                    }
                }
        }
    }
    var workflowAnchor by remember(target.key) { mutableStateOf(IntRect.Zero) }
    val workflowOwner = remember(target.key) { Any() }
    var composerBounds by remember(target.key) { mutableStateOf(Rect.Zero) }
    val workflowQuery = workflowToken?.query.orEmpty()
    val currentDraftPosition = activeInput.draftPosition()
    val suggestionDismissed = currentDraftPosition == dismissedSuggestionInput
    val workflowPresentation =
        if (workflowToken == null || suggestionDismissed) null
        else
            remember(workflowCatalog, target.key, workflowToken) {
                WorkflowSuggestionPresentation()
            }
    val displayedWorkflowState = workflowPresentation?.display(workflowState) ?: workflowState
    val workflowCandidates =
        remember(displayedWorkflowState.snapshot, workflowQuery, workflowToken != null) {
            if (workflowToken == null) WorkflowCandidates()
            else displayedWorkflowState.snapshot?.candidates(workflowQuery) ?: WorkflowCandidates()
        }
    val workflowHeight =
        workflowPanelHeight(
            workflowAnchor,
            appBarHeight,
            workflowCandidates.recent.isNotEmpty(),
        )
    var compactWorkflow by
        remember(model, target.key) { mutableStateOf<CompactSuggestionVisit<WorkflowToken>?>(null) }
    var compactMention by
        remember(model, target.key) { mutableStateOf<CompactSuggestionVisit<MentionToken>?>(null) }
    var restoreSuggestionKeyboard by remember(model, target.key) { mutableStateOf<Boolean?>(null) }
    val suggestionsAvailable =
        !suggestionDismissed &&
            compactWorkflow == null &&
            compactMention == null &&
            conversationSnackbar?.currentSnackbarData == null
    val mentionHeight =
        if (mentionToken != null) mentionPanelHeight(workflowAnchor, appBarHeight) else null
    val workflowOpen = suggestionsAvailable && workflowToken != null && workflowHeight != null
    if (workflowPresentation != null)
        SideEffect { workflowPresentation.commit(displayedWorkflowState, visible = workflowOpen) }
    val inputMode = LocalInputModeManager.current
    val workflowPosition = rememberLazyListState()
    var highlightedWorkflow by
        remember(
            workflowOpen,
            workflowPresentation,
            workflowState.accessGeneration,
            displayedWorkflowState.snapshot,
        ) {
            mutableStateOf<String?>(null)
        }
    LaunchedEffect(workflowOpen, workflowPresentation, workflowState.accessGeneration) {
        if (workflowOpen) workflowPosition.requestScrollToItem(0)
    }
    val mentionOpen = suggestionsAvailable && mentionToken != null && mentionHeight != null
    val suggestionOpen = workflowOpen || mentionOpen
    val compactToken = workflowToken.takeIf {
        suggestionsAvailable &&
            workflowHeight == null &&
            workflowAnchor.width > 0 &&
            activeInput.composition == null
    }
    LaunchedEffect(compactToken, compactWorkflow) {
        if (compactToken != null && compactWorkflow == null) {
            val currentController = latestActiveController
            currentController.synchronize()
            val current = currentController.editor
            val position = current.draftPosition()
            if (
                current.composition == null &&
                    current.state.activeWorkflowToken(
                        currentController.committedMentions(model.uiState.value),
                    ) == compactToken &&
                    position != dismissedSuggestionInput
            ) {
                compactWorkflow = CompactSuggestionVisit(compactToken, position, imeVisible)
            }
        }
    }
    val compactMentionToken = mentionToken.takeIf {
        suggestionsAvailable &&
            mentionHeight == null &&
            workflowAnchor.width > 0 &&
            activeInput.composition == null
    }
    LaunchedEffect(compactMentionToken) {
        val token = compactMentionToken ?: return@LaunchedEffect
        val currentController = latestActiveController
        currentController.synchronize()
        val current = currentController.editor
        val position = current.draftPosition()
        if (
            current.composition == null &&
                current.state.activeMentionToken(
                    currentController.committedMentions(model.uiState.value),
                ) == token &&
                position != dismissedSuggestionInput
        ) {
            compactMention = CompactSuggestionVisit(token, position, imeVisible)
        }
    }
    LaunchedWhenInteractive(restoreSuggestionKeyboard) {
        val wasVisible = restoreSuggestionKeyboard ?: return@LaunchedWhenInteractive
        if (editingEnabled && latestActiveFocus.requestFocus() && wasVisible) keyboard?.show()
        restoreSuggestionKeyboard = null
    }
    LaunchedEffect(editingEnabled) {
        if (!editingEnabled) {
            dismissedSuggestionInput = latestActiveInput.draftPosition()
            compactWorkflow = null
            compactMention = null
            restoreSuggestionKeyboard = null
        }
    }
    fun dismissSuggestions() {
        dismissedSuggestionInput = latestActiveInput.draftPosition()
    }
    if (resumed && suggestionOpen && workflowOverlay != null) {
        DisposableEffect(workflowOverlay, workflowOwner) {
            workflowOverlay.register(workflowOwner, composerBounds, ::dismissSuggestions)
            onDispose { workflowOverlay.unregister(workflowOwner) }
        }
    }
    fun chooseWorkflow(item: ComposerWorkflow, token: WorkflowToken?) {
        if (!editingEnabled) return
        val currentController = latestActiveController
        currentController.synchronize()
        val editor = currentController.editor
        val currentMentions = currentController.committedMentions(model.uiState.value)
        if (token != null && editor.state.activeWorkflowToken(currentMentions) != token) return
        if (workflowCatalog?.state?.value?.snapshot?.matches(item) != true) {
            dismissSuggestions()
            return
        }
        val previousText = editor.text
        val previousSelection = editor.selection
        val updated = insertWorkflow(previousText, previousSelection, item.name, token)
        dismissedSuggestionInput = ComposerDraftPosition(updated.text, updated.selection)
        if (updated.text != previousText) {
            val range = token?.range ?: TextRange(previousSelection.max)
            val shifted =
                currentMentions.afterTextEdit(
                    range.min,
                    range.max,
                    updated.text.length - previousText.length + range.length,
                )
            editor.replace(updated.text, updated.selection)
            currentController.commitEdit(updated.text, shifted)
            currentController.recordProgrammaticEdit(updated.text)
        } else {
            editor.select(updated.selection)
        }
    }
    fun chooseMention(item: ComposerMentionTarget, token: MentionToken) {
        if (!editingEnabled) return
        val currentController = latestActiveController
        currentController.synchronize()
        val editor = currentController.editor
        val current = model.uiState.value
        val spans = currentController.committedMentions(current)
        if (
            currentController.committedText(current) != editor.text ||
                editor.state.activeMentionToken(spans) != token
        )
            return
        val updated = insertMention(editor.text, spans, token, item)
        dismissedSuggestionInput = ComposerDraftPosition(updated.text, updated.selection)
        editor.replace(updated.text, updated.selection)
        currentController.commitEdit(updated.text, updated.mentions)
        currentController.recordProgrammaticEdit(updated.text)
    }
    val mentionSource = if (mentionOpen) currentComposerMentionSource(model) else null
    val mentionQuery = mentionToken?.query.orEmpty()
    val mentionCandidates =
        remember(mentionSource, mentionQuery) {
            mentionSource?.candidates(mentionQuery).orEmpty()
        }
    val mentionPosition = if (mentionOpen) remember { LazyListState() } else null
    var highlightedMention by
        remember(target.key, mentionToken) { mutableStateOf<ComposerMentionTarget?>(null) }
    if (suggestionOpen && inputMode.inputMode == InputMode.Touch) {
        LaunchedEffect(Unit) {
            highlightedWorkflow = null
            highlightedMention = null
        }
    }
    val workflowVisitToken =
        compactWorkflow?.token ?: workflowToken.takeUnless { suggestionDismissed }
    val workflowStart = workflowVisitToken?.range?.start
    LaunchedWhenInteractive(target.key, workflowStart, workflowCatalog) {
        if (workflowStart != null) workflowCatalog?.refresh()
    }
    LaunchedEffect(mentionOpen, mentionQuery) {
        mentionPosition?.requestScrollToItem(0)
    }
    var keyboardWasVisible by remember(target.key) { mutableStateOf(false) }
    LaunchedEffect(imeVisible) {
        if (keyboardWasVisible && !imeVisible && suggestionOpen) dismissSuggestions()
        keyboardWasVisible = imeVisible
    }
    LiveDestinationBackHandler(
        enabled = suggestionOpen && !imeVisible,
        onBack = ::dismissSuggestions,
    )
    var returnImage by remember(target, draftKey) { mutableStateOf<String?>(null) }
    var attachmentConfirmation by
        remember(model, target, draftKey) {
            mutableStateOf<AttachmentSendConfirmation?>(null)
        }
    var restoreSendFocus by remember(model, target, draftKey) { mutableStateOf(false) }
    LaunchedEffect(dismissOverlaysToken) {
        if (dismissOverlaysToken > 0) {
            destinationPanel = null
            destinationReturn = null
            inputBeforeOptions = null
            uploadedAttachmentReturn = null
            model.consumeDraftPreviewReturn(target.key, draftKey)
            returnImage = null
            input.keyboardRequested = false
            restoreSendFocus = false
            attachmentConfirmation = null
            compactWorkflow = null
            compactMention = null
            restoreSuggestionKeyboard = null
            val currentText = latestActiveInput.text
            val resetSelection = TextRange(currentText.length)
            dismissedSuggestionInput = ComposerDraftPosition(currentText, resetSelection)
            latestActiveInput.select(resetSelection)
        }
    }
    fun canRequestSend(current: ComposerState): Boolean = sendAvailable && current.canSend(target)

    fun send(skip: AttachmentSkip?): Boolean {
        synchronizeAll()
        val current = model.uiState.value
        if (!canRequestSend(current) || current.attachmentSkip(target) != skip) return false
        focus.clearFocus()
        beforeSend()
        if (submitInPlace == null) model.send(target, defaultModel?.state?.value?.options, skip)
        else submitInPlace(skip)
        return true
    }
    val voiceAvailable =
        editingEnabled &&
            hasDraft &&
            !workspacePreparing &&
            dismissOverlaysToken == 0 &&
            !dismissChatOptions
    val voice =
        rememberVoiceControls(
            controller,
            draftKey,
            entry.voiceKey(draftKey),
            enabled = voiceAvailable,
            sendAvailable = sendAvailable,
            activeEditor = { latestActiveController },
            send = { send(null) },
        )
    val voiceBusy = voice?.input?.busy == true
    val micEnabled = voiceAvailable && (!voiceBusy || voice.input.capture?.holding == true)
    val sendEnabled = sendAvailable && state.canSend && !voiceBusy
    val micRequest =
        voice?.request?.takeIf {
            state.attachments.isEmpty() &&
                mentions.isEmpty() &&
                !state.hasFeedback &&
                input.state.text.isEmpty() &&
                !state.canSend
        }
    fun dismissAttachmentConfirmation() {
        val request = attachmentConfirmation ?: return
        attachmentConfirmation = null
        if (request.restoreKeyboard) input.keyboardRequested = true else restoreSendFocus = true
    }
    val currentSkip =
        if (attachmentConfirmation != null) {
            val skip by
                remember(inputState, target) {
                    derivedStateOf(structuralEqualityPolicy()) {
                        inputState.value.attachmentSkip(target)
                    }
                }
            skip
        } else null
    LaunchedEffect(attachmentConfirmation, currentSkip, sendEnabled) {
        val request = attachmentConfirmation ?: return@LaunchedEffect
        if (!sendEnabled || request.skip != currentSkip) dismissAttachmentConfirmation()
    }
    LaunchedWhenInteractive(restoreSendFocus, activeEditorReady) {
        if (restoreSendFocus && (sendEnabled || activeEditorReady)) {
            withFrameNanos {}
            if (inputMode.inputMode == InputMode.Keyboard) {
                if (sendEnabled) sendFocus.requestFocus() else latestActiveFocus.requestFocus()
            }
            restoreSendFocus = false
        }
    }
    val previewVisit =
        model.draftPreviewVisit?.takeIf {
            it.targetKey == target.key && it.draftKey == draftKey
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
        else if (inputMode.inputMode == InputMode.Keyboard) returnImage = returning.returnKey
    }
    LaunchedWhenInteractive(returnImage, attachments.isEmpty()) {
        if (returnImage != null && attachments.isEmpty()) {
            attachmentOptionsFocus.requestFocus()
            returnImage = null
        }
    }
    LaunchedWhenInteractive(input, input.keyboardRequested, activeEditorReady) {
        if (input.keyboardRequested && activeEditorReady) {
            withFrameNanos {}
            latestActiveFocus.requestFocus()
            keyboard?.show()
            input.keyboardRequested = false
        }
    }
    LaunchedWhenInteractive(target, followup, hasDraft, activeEditorReady) {
        if (followup == null || !hasDraft || !activeEditorReady) return@LaunchedWhenInteractive
        val currentController = latestActiveController
        currentController.synchronize()
        val editor = currentController.editor
        val previousText = editor.text
        val spans = currentController.committedMentions(model.uiState.value)
        val updated = insertConversationFollowup(previousText, followup, spans)
        if (updated.text == previousText) {
            val snapped = snapMentionSelection(updated.selection, null, spans)
            editor.select(snapped)
        } else {
            editor.replace(updated.text, updated.selection)
            currentController.commitEdit(updated.text, spans)
            currentController.recordProgrammaticEdit(updated.text)
        }
        onFollowupInserted()
        latestActiveFocus.requestFocus()
    }
    val pendingBlockFocus = model.blockFocusRequest?.takeIf { it.targetKey == target.key }
    LaunchedWhenInteractive(
        pendingBlockFocus,
        hasDraft,
        state.hasFeedback,
        focusedBlockId,
        blockHandles.keys.toSet(),
    ) {
        val request = pendingBlockFocus ?: return@LaunchedWhenInteractive
        if (!hasDraft) return@LaunchedWhenInteractive
        if (!editAvailable) {
            model.consumeBlockFocus(request.token)
            return@LaunchedWhenInteractive
        }
        val requestedBlockId = request.blockId
        if (requestedBlockId == null) {
            if (state.hasFeedback) return@LaunchedWhenInteractive
            withFrameNanos {}
            editorFocus.requestFocus()
            keyboard?.show()
            model.consumeBlockFocus(request.token)
            return@LaunchedWhenInteractive
        }
        val handle = blockHandles[requestedBlockId]
        if (handle == null) {
            val mountable =
                state.editorBlocks.any {
                    it.id == requestedBlockId &&
                        (it.isFeedback || it.hasContent || it.id == focusedBlockId)
                }
            if (!mountable) {
                model.consumeBlockFocus(request.token)
            }
            return@LaunchedWhenInteractive
        }
        lastActiveBlockId = requestedBlockId
        withFrameNanos {}
        handle.bringIntoViewRequester.bringIntoView()
        handle.focusRequester.requestFocus()
        keyboard?.show()
        model.consumeBlockFocus(request.token)
    }
    var initialFocusHandled by remember(target.key, focusOnOpen) { mutableStateOf(false) }
    LaunchedWhenInteractive(target.key, focusOnOpen, hasDraft, activeEditorReady) {
        if (!initialFocusHandled && focusOnOpen && hasDraft && editAvailable && activeEditorReady) {
            initialFocusHandled = true
            if (
                pendingBlockFocus == null &&
                    uploadedAttachmentReturn == null &&
                    draftPreviewReturn == null &&
                    returnImage == null &&
                    !input.keyboardRequested
            ) {
                withFrameNanos {}
                latestActiveFocus.requestFocus()
                keyboard?.show()
            }
        }
    }
    val latestPendingEntryHandled by rememberUpdatedState(onPendingEntryHandled)
    LaunchedWhenInteractive(
        pendingEntry?.id,
        hasDraft,
        activeEditorReady,
        editAvailable,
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
                if (editAvailable) {
                    latestActiveFocus.requestFocus()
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
                    } else if (editAvailable) {
                        latestActiveFocus.requestFocus()
                        keyboard?.show()
                    }
                }
            }
            PendingComposerEntryKind.TakePhoto -> {
                val picker = attachmentPicker
                when {
                    editingEnabled && picker != null && picker.canTakePhoto ->
                        picker.takePhoto(draftKey, target.key) {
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
                    editAvailable -> {
                        latestActiveFocus.requestFocus()
                        keyboard?.show()
                    }
                }
            }
            PendingComposerEntryKind.PickPhotos -> {
                if (editingEnabled && attachmentPicker != null) {
                    attachmentPicker.pick(true, draftKey, target.key, null)
                } else if (editAvailable) {
                    latestActiveFocus.requestFocus()
                    keyboard?.show()
                }
            }
            PendingComposerEntryKind.PickFiles -> {
                if (editingEnabled && attachmentPicker != null) {
                    attachmentPicker.pick(false, draftKey, target.key, null)
                } else if (editAvailable) {
                    latestActiveFocus.requestFocus()
                    keyboard?.show()
                }
            }
        }
        latestPendingEntryHandled(request.id)
    }
    if (interactive) {
        LifecycleResumeEffect(model, target, submitInPlace == null) {
            model.open(target)
            if (submitInPlace == null) model.observe(target)
            onPauseOrDispose {}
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
        // New Chat floats the destination above the card. Keep its touch target inside
        // the space below the app bar, including while the chip is animating out.
        val headroom =
            if (sendProjects != null)
                composerDestinationHeadroom(interactive = true) - ChatComposerTopInset
            else 0.dp
        val viewport =
            (maxHeight - headroom).coerceAtLeast(
                minOf(maxHeight, minimumTextHeight + cardVerticalPadding * 2),
            )
        val textSpace = viewport - cardVerticalPadding * 2
        val recording = voice?.input?.capture?.holding == false
        val overVoiceLimit = clips.voiceOverLimit
        val voiceStatus =
            recording ||
                voice?.input?.converting == true ||
                (voice?.input?.error ?: 0) != 0 ||
                overVoiceLimit
        val useSheetLayout =
            (target.fork != null || target.suggestionId != null) && clips.isEmpty() && !voiceStatus
        val layout =
            // For You and fork editors already have a dedicated compact mode. In regular
            // height their image thumbnails must remain directly accessible above the IME.
            if (useSheetLayout) {
                val display =
                    if (compactAttachments && attachments.isNotEmpty()) AttachmentDisplay.Count
                    else AttachmentDisplay.Inline
                ComposerAttachmentLayout(display, textSpace)
            } else
                composerAttachmentLayout(
                    textSpace = textSpace,
                    minimumTextHeight = minimumTextHeight,
                    lineHeight = lineHeight,
                    compact = compactAttachments,
                    hasFiles = attachments.isNotEmpty(),
                    clips = clips.size,
                    voiceStatus = voiceStatus,
                )
        // If only one row fits above the text, let the live recorder replace the
        // summary until Stop. In compact mode the count already has a permanent slot.
        val showAttachmentCount =
            layout.display == AttachmentDisplay.Count && (!recording || compactAttachments)
        val availableTextHeight =
            minOf(maximumTextHeight, layout.textSpace).coerceAtLeast(minimumTextHeight)
        ComposerScroll(
            destination,
            viewport,
            keepEditorAnchored = { anyEditorFocused && textSpace >= minimumTextHeight },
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
                        width = if (anyEditorFocused) focusOutline else cardOutline,
                        color = if (anyEditorFocused) colors.primary else colors.outline,
                        shape = cardShape,
                    )
                    .padding(vertical = cardVerticalPadding),
            ) {
                val attachmentContent: @Composable (Dp) -> Unit = { horizontalPadding ->
                    val progress by
                        remember(inputState, attachments) {
                            derivedStateOf(structuralEqualityPolicy()) {
                                val uploads = inputState.value.attachmentProgress
                                buildMap {
                                    attachments.forEach { file ->
                                        uploads[file.key]?.let { put(file.key, it) }
                                    }
                                }
                            }
                        }
                    key(target.key, draftKey) {
                        val restoreImageKeyboard = anyEditorFocused && imeVisible
                        ChatDraftAttachments(
                            model,
                            attachments,
                            progress,
                            reselect = {
                                if (editingEnabled) {
                                    val resolvedType = it.resolvedContentType()
                                    attachmentPicker?.pick(
                                        resolvedType.isAttachmentImage ||
                                            resolvedType.isAttachmentVideo,
                                        draftKey,
                                        target.key,
                                        it.key,
                                    )
                                }
                            },
                            openUploaded = openUploaded,
                            remoteImages = attachmentImages,
                            threadId = target.threadId.orEmpty(),
                            openLocalPreview = { previewTarget ->
                                if (restoreImageKeyboard) keyboard?.hide()
                                model.showDraftPreview(
                                    ChatDraftPreviewVisit(
                                        composerTarget = target,
                                        targetKey = target.key,
                                        draftKey = draftKey,
                                        target = previewTarget,
                                        restoreKeyboard = restoreImageKeyboard,
                                        inModal = !hostDraftPreviewInRoute,
                                    ),
                                )
                            },
                            restoreImage = returnImage,
                            onImageFocusRestored = { returnImage = null },
                            editAvailable = editingEnabled,
                            horizontalContentPadding = horizontalPadding,
                            dismissToken = dismissOverlaysToken,
                            source = target.key,
                        )
                    }
                }
                // Opening the sheet can dismiss the IME and switch to the inline layout.
                val attachmentsOpen =
                    if (state.attachments.isNotEmpty()) rememberDraftAttachmentsOpen() else null
                LaunchedEffect(dismissOverlaysToken) {
                    if (dismissOverlaysToken > 0) attachmentsOpen?.value = false
                }
                val sheetOpen = attachmentsOpen?.value == true && previewVisit == null
                val inline = !sheetOpen && layout.display == AttachmentDisplay.Inline
                val summary = !sheetOpen && layout.display == AttachmentDisplay.Summary
                val rows = if (inline || summary) clips else emptyList()
                val overview = state.attachments.takeIf { summary && clips.isNotEmpty() }
                val voicePanel =
                    if (voice != null || clips.isNotEmpty())
                        rememberVoicePanel(voice?.input, rows, overview != null, overVoiceLimit)
                    else null
                voicePanel?.VoiceComposerPanel(
                    voice?.input,
                    model,
                    rows,
                    editingEnabled,
                    overview,
                    target.key,
                ) {
                    attachmentsOpen?.value = true
                }
                if (sheetOpen)
                    ChatDraftAttachmentsSheet(dismiss = { attachmentsOpen.value = false }) {
                        VoiceDrafts(voice?.input, model, clips, editingEnabled, target.key) {
                            attachmentsOpen.value = false
                        }
                        if (attachments.isNotEmpty()) attachmentContent(0.dp)
                    }
                else if (summary && clips.isEmpty() && attachmentsOpen != null)
                    ChatDraftAttachmentSummary(state.attachments, 0) {
                        attachmentsOpen.value = true
                    }
                else if (inline && attachments.isNotEmpty())
                    Box(Modifier.padding(top = 4.dp, bottom = 4.dp)) { attachmentContent(8.dp) }
                fun handleEditorKeyEvent(
                    editorController: ComposerTextController,
                    event: KeyEvent,
                ): Boolean {
                    if (
                        !editingEnabled ||
                            editorController.editor.composition != null ||
                            event.type != KeyEventType.KeyDown
                    )
                        return false
                    if (editorController.handleMentionArrow(event)) return true
                    if (!suggestionOpen) return false
                    if (event.key == Key.Escape) {
                        dismissSuggestions()
                        return true
                    }
                    if (mentionOpen && mentionPosition != null) {
                        val index = mentionCandidates.indexOfFirst {
                            it.target == highlightedMention
                        }
                        when (event.key) {
                            Key.Enter,
                            Key.NumPadEnter -> {
                                val item = mentionCandidates.getOrNull(index) ?: return false
                                chooseMention(item.target, mentionToken)
                            }
                            Key.DirectionDown,
                            Key.DirectionUp -> {
                                if (mentionCandidates.isEmpty()) return false
                                val next = nextCandidate(index, mentionCandidates.size, event.key)
                                highlightedMention = mentionCandidates[next].target
                                mentionPosition.revealCandidate(next)
                            }
                            else -> return false
                        }
                        return true
                    }
                    val rows = workflowCandidates.rows
                    val index = rows.indexOfFirst { it.workflow.id == highlightedWorkflow }
                    when (event.key) {
                        Key.Enter,
                        Key.NumPadEnter -> {
                            val item = rows.getOrNull(index) ?: return false
                            chooseWorkflow(item.workflow, workflowToken)
                        }
                        Key.DirectionDown,
                        Key.DirectionUp -> {
                            if (rows.isEmpty()) return false
                            val next = nextCandidate(index, rows.size, event.key)
                            highlightedWorkflow = rows[next].workflow.id
                            val headings =
                                if (workflowCandidates.recent.isEmpty()) 0
                                else if (next < workflowCandidates.recent.size) 1 else 2
                            workflowPosition.revealCandidate(next + headings)
                        }
                        else -> return false
                    }
                    return true
                }
                val connectorOptionsButton: @Composable () -> Unit = {
                    ChatConnectorOptionsButton(
                        model,
                        hasDraft,
                        target,
                        anyEditorFocused,
                        activeFocus,
                        defaultModel,
                        modelPicker,
                        conversationSnackbar = conversationSnackbar,
                        onOptionsFeedbackInOverlay = onOptionsFeedbackInOverlay,
                        buttonFocus = attachmentOptionsFocus,
                        workspacePreparing = workspacePreparing,
                        editAvailable = editingEnabled,
                        openModelDirectly = openModelDirectly,
                        onDirectModelOpened = onDirectModelOpened,
                        dismissOptionsToken = dismissOverlaysToken,
                        dismissChatOptions = dismissChatOptions,
                        onChatOptionsDismissed = {
                            destinationPanel = null
                            destinationReturn = null
                            inputBeforeOptions = null
                            onChatOptionsDismissed()
                        },
                        onOpen = {
                            synchronizeAll()
                            inputBeforeOptions =
                                latestActiveInput.draftPosition().takeIf { anyEditorFocused }
                            dismissSuggestions()
                        },
                        onRestoreEditor = {
                            val previous = inputBeforeOptions
                            val editor = latestActiveInput
                            if (previous != null && previous.text == editor.text) {
                                editor.select(previous.selection)
                            }
                            inputBeforeOptions = null
                        },
                        attachmentPickerActive = attachmentPicker?.active == true,
                        recordVoice =
                            voice
                                ?.takeIf { voiceAvailable && !voiceBusy }
                                ?.let { controls ->
                                    { controls.request(false) }
                                },
                        selectWorkflow =
                            workflowCatalog?.let { { item -> chooseWorkflow(item, null) } },
                        pickAttachment =
                            attachmentPicker?.let { picker ->
                                { photos ->
                                    if (editingEnabled)
                                        picker.pick(photos, draftKey, target.key, null)
                                }
                            },
                        takePhoto =
                            attachmentPicker
                                ?.takeIf { it.canTakePhoto }
                                ?.let { picker ->
                                    {
                                        if (editingEnabled) {
                                            picker.takePhoto(draftKey, target.key) {
                                                conversationSnackbar?.let { snackbar ->
                                                    feedbackScope.launch {
                                                        snackbar.showFeedbackFailure(
                                                            cameraUnavailable,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                },
                    )
                }
                val composerActionButton: @Composable () -> Unit = {
                    ComposerActionButton(
                        capture = { voice?.input?.capture },
                        request = micRequest,
                        enabled = if (micRequest != null) micEnabled else sendEnabled,
                        modifier = Modifier.focusRequester(sendFocus),
                        composerSize =
                            IntSize(
                                workflowAnchor.width,
                                workflowAnchor.height +
                                    with(LocalDensity.current) { headroom.roundToPx() },
                            ),
                        onSend = {
                            synchronizeAll()
                            val current = model.uiState.value
                            if (canRequestSend(current)) {
                                val skip = current.attachmentSkip(target)
                                if (skip == null) send(null)
                                else
                                    attachmentConfirmation =
                                        AttachmentSendConfirmation(skip, imeVisible)
                            }
                        },
                    )
                }
                if (state.hasFeedback) {
                    val feedbackCap = if (shortWindow || compactForIme) 140.dp else 280.dp
                    val maxFeedbackHeight =
                        minOf(
                            feedbackCap,
                            (layout.textSpace - 48.dp).coerceAtLeast(minimumTextHeight),
                        )
                    ChatComposerFeedbackBlocks(
                        blocks = state.editorBlocks,
                        model = model,
                        target = target,
                        editorKey = editorKey,
                        blockHandles = blockHandles,
                        focusedBlockId = focusedBlockId,
                        onBlockFocusChanged = { id, focused ->
                            if (focused) {
                                focusedBlockId = id
                                lastActiveBlockId = id
                            } else {
                                if (focusedBlockId == id) {
                                    if (
                                        compactWorkflow == null &&
                                            compactMention == null &&
                                            restoreSuggestionKeyboard == null
                                    ) {
                                        dismissedSuggestionInput = null
                                    }
                                    focusedBlockId = null
                                }
                            }
                        },
                        onBlockPositionChanged = { id, position ->
                            if (
                                editingEnabled &&
                                    id == focusedBlockId &&
                                    dismissedSuggestionInput != null &&
                                    position != dismissedSuggestionInput
                            ) {
                                dismissedSuggestionInput = null
                            }
                        },
                        onRemoveFeedback = { blockId ->
                            synchronizeAll()
                            model.removeFeedback(target, blockId, focusedBlockId)
                        },
                        editingEnabled = editingEnabled,
                        textStyle = textStyle,
                        lineHeight = lineHeight,
                        maxHeight = maxFeedbackHeight,
                        gapPlaceholder = placeholder,
                        editorDescription = editorDescription,
                        mentionBgState = mentionBgState,
                        mentionFgState = mentionFgState,
                        receiveContentActive = receiveContentActive,
                        receiveContentListener = receiveContentListener,
                        onPreviewKeyEvent = ::handleEditorKeyEvent,
                    )
                    Row(
                        Modifier.fillMaxWidth()
                            .padding(start = focusOutline, end = if (wide) 4.dp else 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        connectorOptionsButton()
                        if (showAttachmentCount && attachmentsOpen != null) {
                            ChatDraftAttachmentCount(state.attachments) {
                                attachmentsOpen.value = true
                            }
                        }
                        if (state.feedbackCount > 1) {
                            Text(
                                text =
                                    pluralStringResource(
                                        R.plurals.composer_quote_count,
                                        state.feedbackCount,
                                        state.feedbackCount,
                                    ),
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier =
                                    Modifier.weight(1f)
                                        .padding(horizontal = 8.dp)
                                        .testTag("composer_quote_count"),
                            )
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                        composerActionButton()
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth()
                            .padding(start = focusOutline, end = if (wide) 4.dp else 5.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        connectorOptionsButton()
                        if (showAttachmentCount && attachmentsOpen != null)
                            ChatDraftAttachmentCount(state.attachments) {
                                attachmentsOpen.value = true
                            }
                        // Scroll state saved by Compose belongs to this orientation.
                        key(shortWindow) {
                            val branchInputTransformation =
                                remember(controller, shortWindow) {
                                    controller.inputTransformationFor(shortWindow)
                                }
                            BasicTextField(
                                state = input.state,
                                modifier =
                                    Modifier.weight(1f)
                                        .heightIn(
                                            min = minimumTextHeight,
                                            max = availableTextHeight,
                                        )
                                        .voiceEditorMotion(voice?.input, voicePanel)
                                        .focusRequester(editorFocus)
                                        .onFocusChanged {
                                            if (
                                                inputFocused &&
                                                    !it.isFocused &&
                                                    compactWorkflow == null &&
                                                    compactMention == null &&
                                                    restoreSuggestionKeyboard == null
                                            )
                                                dismissedSuggestionInput = null
                                            inputFocused = it.isFocused
                                        }
                                        .onPreviewKeyEvent { event ->
                                            handleEditorKeyEvent(controller, event)
                                        }
                                        .then(
                                            if (receiveContentActive) {
                                                Modifier.contentReceiver(receiveContentListener)
                                            } else {
                                                Modifier
                                            },
                                        )
                                        .testTag("message_input")
                                        .semantics { contentDescription = editorDescription },
                                enabled = editingEnabled,
                                onTextLayout = { controller.textLayout = it },
                                inputTransformation = branchInputTransformation,
                                textStyle = textStyle,
                                cursorBrush = SolidColor(colors.onSurface),
                                lineLimits =
                                    when {
                                        shortWindow -> TextFieldLineLimits.SingleLine
                                        !useSheetLayout ->
                                            TextFieldLineLimits.MultiLine(
                                                maxHeightInLines =
                                                    ((availableTextHeight - textPadding * 2) /
                                                            lineHeight)
                                                        .toInt()
                                                        .coerceAtLeast(1),
                                            )
                                        else -> TextFieldLineLimits.MultiLine()
                                    },
                                outputTransformation = draftDisplay,
                                decorator = { editor ->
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
                                        if (input.state.text.isEmpty()) {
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
                            if (restoreFocusOnResize) {
                                LaunchedWhenInteractive(editorFocus) { editorFocus.requestFocus() }
                            }
                        }
                        composerActionButton()
                    }
                }
                val activeSuggestion =
                    when {
                        workflowOpen ->
                            ActiveComposerSuggestion.Workflow(
                                heightLimit = workflowHeight,
                                state = displayedWorkflowState,
                                candidates = workflowCandidates,
                                position = workflowPosition,
                                highlighted = highlightedWorkflow,
                                token = workflowToken,
                            )
                        mentionOpen && mentionSource != null && mentionPosition != null ->
                            ActiveComposerSuggestion.Mention(
                                heightLimit = mentionHeight,
                                source = mentionSource,
                                candidates = mentionCandidates,
                                position = mentionPosition,
                                highlighted = highlightedMention,
                                token = mentionToken,
                            )
                        else -> null
                    }
                key(target.key) {
                    ComposerSuggestionPopup(
                        state = activeSuggestion,
                        anchor = workflowAnchor,
                        heightLimit = activeSuggestion?.heightLimit,
                        tag = ActiveComposerSuggestion::tag,
                    ) { suggestion, interactive ->
                        when (suggestion) {
                            is ActiveComposerSuggestion.Workflow ->
                                ComposerWorkflowRows(
                                    suggestion.state,
                                    suggestion.candidates,
                                    suggestion.position,
                                    suggestion.highlighted,
                                    focusableRows = false,
                                    interactive = interactive,
                                ) {
                                    chooseWorkflow(it, suggestion.token)
                                }
                            is ActiveComposerSuggestion.Mention ->
                                ComposerMentionRows(
                                    suggestion.source,
                                    suggestion.candidates,
                                    suggestion.position,
                                    suggestion.highlighted,
                                    focusableRows = false,
                                    interactive = interactive,
                                ) {
                                    chooseMention(it, suggestion.token)
                                }
                        }
                    }
                }
            }
        }
    }
    compactWorkflow?.let { visit ->
        fun closePicker() {
            dismissSuggestions()
            compactWorkflow = null
            restoreSuggestionKeyboard = visit.keyboardVisible
        }
        ComposerSuggestionSheet(
            title = stringResource(R.string.composer_workflow_title),
            query = visit.token.query,
            snackbar = conversationSnackbar,
            onFeedbackInOverlay = onOptionsFeedbackInOverlay,
            dismiss = ::closePicker,
        ) { picker ->
            ComposerWorkflowPickerContent(
                checkNotNull(workflowCatalog),
                picker,
                refreshOnOpen = false,
            ) {
                if (latestActiveInput.draftPosition() == visit.draft) {
                    chooseWorkflow(it, visit.token)
                }
                closePicker()
            }
        }
    }
    compactMention?.let { visit ->
        fun closePicker() {
            dismissSuggestions()
            compactMention = null
            restoreSuggestionKeyboard = visit.keyboardVisible
        }
        ComposerSuggestionSheet(
            title = stringResource(R.string.composer_mention_title),
            query = visit.token.query,
            snackbar = conversationSnackbar,
            onFeedbackInOverlay = onOptionsFeedbackInOverlay,
            dismiss = ::closePicker,
        ) { picker ->
            ComposerMentionPickerContent(model, picker) {
                if (latestActiveInput.draftPosition() == visit.draft) chooseMention(it, visit.token)
                closePicker()
            }
        }
    }
    attachmentConfirmation?.let { request ->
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
                    files.forEach { file ->
                        Row {
                            Text("•", Modifier.width(20.dp).clearAndSetSemantics {})
                            val name =
                                if (file.voice) {
                                    val voiceLabel = stringResource(R.string.voice_message)
                                    val index = clips.indexOf(file)
                                    if (clips.size > 1 && index >= 0)
                                        "$voiceLabel · ${stringResource(R.string.voice_clip, index + 1, clips.size)}"
                                    else voiceLabel
                                } else file.filename
                            Text(name, Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
    if (!hostDraftPreviewInRoute && previewVisit != null) {
        val closePreview = { model.closeDraftPreview(restoreFocus = true) }
        ModalLocalFileViewerDialog(onBack = closePreview) {
            key(previewVisit) {
                ChatDraftPreviewViewer(
                    model = model,
                    target = target,
                    visit = previewVisit,
                    attachments = attachments,
                    wide = false,
                    handleSystemBack = false,
                    onBack = closePreview,
                )
            }
        }
    }
}

internal data class ComposerTargetSlice(
    val entry: ComposerEntry,
    val mentions: List<ComposerInlineMention>,
    val attachments: List<DraftChatAttachment>,
    val draftKey: String,
    val hasDraft: Boolean,
    val openingText: String?,
    val workspaceSendPending: Boolean,
    val canSend: Boolean,
    val feedbackCount: Int = 0,
    val editorBlocks: List<ComposerEditorBlock> = emptyList(),
) {
    val hasFeedback: Boolean
        get() = feedbackCount > 0
}

@Composable
internal fun rememberComposerTargetSlice(
    input: State<ComposerState>,
    target: ComposerTarget,
    chooseDestination: Boolean,
): State<ComposerTargetSlice> =
    remember(input, target, chooseDestination) {
        derivedStateOf(structuralEqualityPolicy()) {
            val state = input.value
            val entry = state.entry(target)
            val hasDraft = state.journal != null
            val draft = state.draft(target)
            ComposerTargetSlice(
                entry,
                state.mentions(target),
                state.attachments(target),
                state.draftKey(target),
                hasDraft,
                if (hasDraft) entry.text else state.openingText(target),
                chooseDestination && state.firstInputPending,
                state.canSend(target),
                feedbackCount = draft?.feedbackBlocks?.size ?: 0,
                editorBlocks = draft?.editorBlocks().orEmpty(),
            )
        }
    }

private fun nextCandidate(index: Int, size: Int, key: Key): Int =
    if (key == Key.DirectionDown) (index + 1) % size else if (index <= 0) size - 1 else index - 1

private fun LazyListState.revealCandidate(index: Int) {
    val viewport = layoutInfo
    if (
        viewport.visibleItemsInfo.none {
            it.index == index &&
                it.offset >= viewport.viewportStartOffset &&
                it.offset + it.size <= viewport.viewportEndOffset
        }
    )
        requestScrollToItem(index)
}

@Composable
private fun ComposerSuggestionSheet(
    title: String,
    query: String,
    snackbar: SnackbarHostState?,
    onFeedbackInOverlay: (Boolean) -> Unit,
    dismiss: () -> Unit,
    content: @Composable (ComposerSuggestionPickerState) -> Unit,
) {
    if (!LocalDestinationInteractive.current || !rememberDestinationActivated()) return
    val feedback = snackbar?.let {
        val routeFeedback by rememberUpdatedState(onFeedbackInOverlay)
        DisposableEffect(it) {
            routeFeedback(true)
            onDispose { routeFeedback(false) }
        }
        SettingsSheetFeedback(it, manageTimeout = false)
    }
    SettingsSheet(title, onDismiss = dismiss, feedback = feedback, alwaysFullScreen = true) {
        content(rememberComposerSuggestionPickerState(query))
    }
}

internal fun insertConversationFollowup(
    text: String,
    prompt: String,
    mentions: List<ComposerInlineMention> = emptyList(),
): ComposerDraftText {
    var start = text.indexOf(prompt)
    while (start in text.indices) {
        val end = start + prompt.length
        val wholeLines =
            (start == 0 || text[start - 1] == '\n') && (end == text.length || text[end] == '\n')
        if (wholeLines && !mentions.overlaps(start, end))
            return ComposerDraftText(text, TextRange(start, end))
        start = text.indexOf(prompt, start + 1)
    }
    val separator = if (text.isEmpty() || text.endsWith('\n')) "" else "\n"
    val result = text + separator + prompt
    return ComposerDraftText(result, TextRange(result.length))
}

internal val ChatComposerTopInset = 4.dp

private sealed interface ActiveComposerSuggestion {
    val heightLimit: Int
    val tag: String

    data class Workflow(
        override val heightLimit: Int,
        val state: WorkflowDirectoryState,
        val candidates: WorkflowCandidates,
        val position: LazyListState,
        val highlighted: String?,
        val token: WorkflowToken,
    ) : ActiveComposerSuggestion {
        override val tag: String = "composer-workflow-popup"
    }

    data class Mention(
        override val heightLimit: Int,
        val source: ComposerMentionSource,
        val candidates: List<MentionCandidate>,
        val position: LazyListState,
        val highlighted: ComposerMentionTarget?,
        val token: MentionToken,
    ) : ActiveComposerSuggestion {
        override val tag: String = "composer-mention-popup"
    }
}

private enum class AttachmentDisplay {
    Inline,
    Summary,
    Count,
}

private data class ComposerAttachmentLayout(val display: AttachmentDisplay, val textSpace: Dp)

private fun composerAttachmentLayout(
    textSpace: Dp,
    minimumTextHeight: Dp,
    lineHeight: Dp,
    compact: Boolean,
    hasFiles: Boolean,
    clips: Int,
    voiceStatus: Boolean,
): ComposerAttachmentLayout {
    // Keep the recorder, conversion progress or error within reach above the text.
    val available = if (voiceStatus) textSpace - 48.dp else textSpace
    if (!hasFiles && clips == 0)
        return ComposerAttachmentLayout(AttachmentDisplay.Inline, available)
    val room = available - minimumTextHeight
    if (compact || room < 48.dp) return ComposerAttachmentLayout(AttachmentDisplay.Count, available)
    // Reserve a thumbnail strip with insets and full voice rows. Replace a long list
    // with one full-width control before it squeezes the editor down to a single line.
    val rows = (if (hasFiles) 88.dp else 0.dp) + 56.dp * clips
    return if (clips > 2 || room < rows + lineHeight)
        ComposerAttachmentLayout(AttachmentDisplay.Summary, available - 48.dp)
    else ComposerAttachmentLayout(AttachmentDisplay.Inline, available - rows)
}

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
    viewport: Dp,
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
            Column(
                Modifier.heightIn(max = viewport).verticalScroll(scroll, reverseScrolling = true),
            ) {
                CompositionLocalProvider(LocalBringIntoViewSpec provides defaultSpec) {
                    content(cardAnchor)
                }
            }
        }
    }
}
