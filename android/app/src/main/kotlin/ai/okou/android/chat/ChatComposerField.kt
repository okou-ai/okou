package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouHaptic
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.entry.PendingComposerEntry
import ai.okou.android.entry.PendingComposerEntryKind
import ai.okou.android.isShortWindowHeight
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberOkouHaptics
import ai.okou.android.rememberReducedMotion
import ai.okou.android.retainLivePageContent
import ai.okou.android.retainSearchResultsWhileComposing
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.showFeedbackFailure
import ai.okou.android.state.ComposerDestinationPanel
import ai.okou.android.state.ComposerOptionsPage
import ai.okou.android.state.ComposerOptionsPresentation
import ai.okou.android.state.JournalEditor
import ai.okou.android.state.UploadedAttachmentReturn
import ai.okou.android.state.rememberComposerDestinationPanel
import ai.okou.android.state.rememberComposerOptions
import ai.okou.android.state.rememberDraftAttachmentsOpen
import ai.okou.android.state.rememberJournalEditor
import ai.okou.android.state.rememberUploadedAttachmentReturn
import ai.okou.android.workflows.ComposerWorkflow
import ai.okou.android.workflows.WorkflowDirectoryState
import ai.okou.android.workspaceListPaneWidth
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.InputTransformation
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
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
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
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ComposerDraftPosition(val text: String, val selection: TextRange)

private data class ComposerSnapshot(
    val content: ComposerInlineContent,
    val selection: TextRange,
    val composition: TextRange?,
    val revision: Int,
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
    private var pending: ComposerInputEdit? = null
    private var editRevision by mutableIntStateOf(0)
    private var liveMentionsRevision by mutableIntStateOf(0)

    // A refresh can bind existing text without changing the text or selection.
    suspend fun observeEdits(
        mentions: State<List<ComposerInlineMention>>,
        onPositionChanged: (ComposerDraftPosition) -> Unit,
    ) =
        withContext(Dispatchers.Main.immediate) {
            snapshotFlow {
                ComposerSnapshot(
                    ComposerInlineContent(editor.text, mentions.value),
                    editor.selection,
                    editor.composition,
                    editRevision,
                )
            }
                .collect {
                    val current = snapshot(composition = editor.composition) ?: return@collect
                    if (editingEnabled && current.selection != editor.selection)
                        editor.select(current.selection)
                    onPositionChanged(editor.draftPosition())
                }
        }

    private fun committedContent(destination: ComposerTarget = target): ComposerInlineContent? {
        val state = model.uiState.value
        if (blockId != null) return state.draft(destination)?.blockContent(blockId)
        if (state.hasFeedback(destination)) return null
        return state.inlineContent(destination)
    }

    // Never combine the native selection with another block or a newer version of the text.
    fun snapshot(
        destination: ComposerTarget = target,
        composition: TextRange? = null,
    ): ComposerTextEdit? {
        synchronize()
        val content = committedContent(destination) ?: return null
        if (content.text != editor.text) return null
        return content.atSelection(editor.selection, composition)
    }

    private fun pendingEdit() = pending?.takeIf { it.externalRevision == editor.externalRevision }

    fun liveMentions(committed: List<ComposerInlineMention>): List<ComposerInlineMention> {
        liveMentionsRevision
        pendingEdit()?.content?.let { if (it.text == editor.text) return it.mentions }
        val current = committedContent()
        return if (current?.text == editor.text) current.mentions else committed
    }

    fun handleMentionArrow(event: KeyEvent): Boolean {
        if (event.key != Key.DirectionLeft && event.key != Key.DirectionRight) return false
        if (!event.nativeKeyEvent.hasNoModifiers()) return false
        val spans = liveMentions(emptyList())
        if (spans.isEmpty()) return false
        val selection = editor.selection
        val layout = textLayout() ?: return false
        // Display prefixes change UTF-16 offsets but never add a paragraph. Resolve the
        // direction at the corresponding visual paragraph, even after earlier mentions.
        val visual = layout.layoutInput.text.text
        var paragraph = 0
        if (!currentShortWindow) {
            val raw = editor.text
            for (i in 0 until selection.end) {
                if (raw[i] == '\n') {
                    paragraph = visual.indexOf('\n', paragraph) + 1
                    if (paragraph == 0) return false
                }
            }
        }
        val backwardKey =
            if (layout.getParagraphDirection(paragraph) == ResolvedTextDirection.Rtl)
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
            val edit =
                pendingEdit()
                    ?: committedContent()?.let { ComposerInputEdit(it, editor.externalRevision) }
            // A refresh can reach the model one frame before the field adopts its text.
            if (edit == null || !edit.content.text.contentEquals(originalText)) {
                revertAllChanges()
                return@InputTransformation
            }
            val previous = edit.content.mentions
            edit.transform(this, editor.composition)
            pending = edit
            editRevision++
            if (edit.content.mentions != previous) liveMentionsRevision++
        }

    fun applyEdit(edit: ComposerTextEdit, destination: ComposerTarget = target) {
        pending = null
        val content = edit.content
        if (editor.text == content.text && committedContent(destination) == content) {
            editor.select(edit.selection)
            return
        }
        editor.replace(content.text, edit.selection)
        model.edit(destination, content, blockId)
        liveMentionsRevision++
    }

    fun insertFollowup(prompt: String): Boolean {
        // A follow-up appends to the latest draft regardless of the caret.
        synchronize()
        val content = committedContent() ?: return false
        applyEdit(content.insertConversationFollowup(prompt))
        return true
    }

    fun synchronize() {
        val edit = pending ?: return
        pending = null
        val current = committedContent() ?: return
        val content = edit.resolve(current)
        if (
            content == null ||
                editor.externalRevision != edit.externalRevision ||
                editor.text != content.text
        ) {
            if (edit.content.mentions.isNotEmpty() || current.mentions.isNotEmpty())
                liveMentionsRevision++
            return
        }
        editor.recordCommittedText(content.text)
        model.edit(target, content, blockId)
        if (content.mentions != current.mentions || content.mentions != edit.content.mentions)
            liveMentionsRevision++
    }
}

// A project choice can change without replacing the New Chat editor or its shared draft.
// Both the Send action and permission to skip files belong to the displayed destination.
private data class ComposerSendContext(
    val target: ComposerTarget,
    val draftKey: String,
    val destination: DraftSendDestination,
    val contextVersion: String?,
) {
    fun matchesDraft(state: ComposerState): Boolean =
        state.draftKey(target) == draftKey &&
            state.entry(target).destinationFor(target) == destination
}

private class AttachmentSendConfirmation(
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
    isCurrentDestination: () -> Boolean = { model.draftPreviewVisit == null },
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
    sendContextVersion: String? = null,
    submitInPlace: ((AttachmentSkip?) -> Unit)? = null,
    sendProjects: List<ConfirmedProject>? = null,
    sendDestination: ComposerDestination? = null,
    compactForIme: Boolean = false,
    dismissOverlaysToken: Int = 0,
    dismissChatOptions: Boolean = false,
    onChatOptionsDismissed: () -> Unit = {},
    editorKey: Any = target.key,
    hostDraftPreviewInRoute: Boolean = false,
    pendingEntry: PendingComposerEntry? = null,
    onPendingEntryHandled: (String) -> Unit = {},
    horizontalInset: Dp = composerHorizontalInset(currentWindowSizeDp()),
    onVoiceBusy: (Boolean) -> Unit = {},
    conversationLink: ConversationComposerLink? = null,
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
    val input = rememberJournalEditor(state.openingText, editorKey)
    val window = currentWindowSizeDp()
    val shortWindow = isShortWindowHeight(window.height)
    val compactAttachments = shortWindow || compactForIme
    val listPaneWidth = workspaceListPaneWidth(window.width, window.height)
    val wide = listPaneWidth != null
    val bottomInset =
        when {
            compactForIme -> 0.dp
            shortWindow -> 8.dp
            wide -> ChatPaneBottomInset
            // iOS: 6 dp under the resting capsule, 8 dp once it is open.
            else -> OkouSpace.six
        }
    val colors = MaterialTheme.colorScheme
    val okouColors = LocalOkouColors.current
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
    // The open surface needs room above the keyboard for the page's bar and some transcript (and
    // its feedback); in less, it keeps the one-line capsule while typing.
    val imeHeight = with(LocalDensity.current) { WindowInsets.ime.getBottom(this).toDp() }
    val roomAboveIme =
        !imeVisible || window.height.dp - imeHeight >= OpenSurfaceMinimumVisibleHeight
    val interactive = LocalDestinationInteractive.current
    val resumed = rememberDestinationResumed()
    val selectedDestination = entry.destinationFor(target)
    var destinationPanel by
        if (sendProjects != null) rememberComposerDestinationPanel(target.key)
        else remember { mutableStateOf<ComposerDestinationPanel?>(null) }
    var destinationReturn by
        remember(target.key) { mutableStateOf<Pair<ComposerDraftPosition, Boolean>?>(null) }
    val controller = remember(input, model, target) { ComposerTextController(input, model, target) }
    DisposableEffect(controller) { onDispose { controller.synchronize() } }
    val options = rememberComposerOptions(target.key)
    // The picker snapshots even an unfocused draft. Only a pending focus return keeps it open.
    val keepEditorOpen = options.value.restoreEditor
    // The menu takes focus, but a just-emptied gap still owns the pending edit.
    val retainedBlockId = options.value.blockId ?: focusedBlockId
    val activeBlock =
        state.editorBlocks.firstOrNull {
            it.id == (retainedBlockId ?: lastActiveBlockId) && it.isVisible(retainedBlockId)
        } ?: state.editorBlocks.lastOrNull { it.isFeedback }
    val activeBlockHandle = activeBlock?.id?.let(blockHandles::get)
    val activeEditorReady = !state.hasFeedback || activeBlockHandle != null
    val activeController = activeBlockHandle?.controller ?: controller
    val activeInput = activeController.editor
    val activeFocus = activeBlockHandle?.focusRequester ?: editorFocus
    val activeMentions = activeBlock?.content?.mentions ?: mentions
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
                                stringResource(R.string.composer_no_project)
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
                        isProject = projectId != null || selectedDestination.projectName != null,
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
                CreateProjectDialog(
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
        destination
            ?.takeIf { it.isProject }
            ?.let { stringResource(R.string.composer_project_destination, label, it.name) } ?: label
    val textStyle = MaterialTheme.typography.userMessageBody.copy(color = colors.onSurface)
    val activeEffectiveMentions = activeController.liveMentions(activeMentions)
    val committedMentionsState = rememberUpdatedState(mentions)
    val lineHeight = LocalDensity.current.messageLineHeight(textStyle)
    val textPadding =
        when {
            compactForIme -> 2.dp
            shortWindow -> 8.dp
            else -> 6.dp
        }
    val restoreFocusOnResize = remember(shortWindow) { anyEditorFocused }
    val sendFocus = remember(editorKey) { FocusRequester() }
    val attachmentOptionsFocus = remember(editorKey) { FocusRequester() }
    // Clearing focus collapses the native selection. Keep its original range and bindings
    // across rotation without putting the draft into the Activity's saved state.
    var inputBeforeOptions by retain(model, target.key) { mutableStateOf<ComposerTextEdit?>(null) }
    val hasDraft = state.hasDraft
    val editingEnabled by
        rememberUpdatedState(
            editAvailable && (target.suggestionId == null || (hasDraft && entry.pending == null)),
        )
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
        if (restore.focused && editingEnabled) {
            latestActiveFocus.requestFocus()
            if (restore.keyboard) keyboard?.show()
        }
        latestActiveInput.select(restore.selection)
        uploadedAttachmentReturn = null
    }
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
    // The sheet takes focus. Keep matching its query against the originating editor.
    var compactWorkflow by
        remember(activeController) { mutableStateOf<CompactSuggestionVisit<WorkflowToken>?>(null) }
    var compactMention by
        remember(activeController) { mutableStateOf<CompactSuggestionVisit<MentionToken>?>(null) }
    var restoreSuggestionKeyboard by remember(activeController) { mutableStateOf<Boolean?>(null) }
    val workflowVisit = compactWorkflow
    val mentionVisit = compactMention
    val visit = workflowVisit ?: mentionVisit
    val canSuggest =
        editingEnabled &&
            activeEditorReady &&
            (anyEditorFocused || visit != null) &&
            !dismissChatOptions
    val mentionToken =
        if (canSuggest && model.mentionSource != null)
            activeInput.state.activeMentionToken(activeEffectiveMentions)
        else null
    val workflowToken =
        if (canSuggest && workflowCatalog != null && mentionToken == null)
            activeInput.state.activeWorkflowToken(activeEffectiveMentions)
        else null
    var dismissedSuggestionInput by
        remember(activeController) { mutableStateOf<ComposerDraftPosition?>(null) }
    LaunchedEffect(controller, activeController) {
        controller.observeEdits(committedMentionsState) { position ->
            if (controller.editingEnabled && position != dismissedSuggestionInput) {
                dismissedSuggestionInput = null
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
            remember(workflowCatalog, activeController, workflowToken) {
                WorkflowSuggestionPresentation()
            }
    val displayedWorkflowState = workflowPresentation?.display(workflowState) ?: workflowState
    val workflowCandidates =
        remember(displayedWorkflowState.snapshot, workflowQuery, workflowToken != null) {
            if (workflowToken == null) WorkflowCandidates()
            else displayedWorkflowState.snapshot?.candidates(workflowQuery) ?: WorkflowCandidates()
        }
    val workflowHeight =
        workflowPanelHeight(workflowAnchor, appBarHeight, workflowCandidates.recent.isNotEmpty())
    val suggestionsAvailable =
        !suggestionDismissed && visit == null && conversationSnackbar?.currentSnackbarData == null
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
    val compactMentionToken = mentionToken.takeIf {
        suggestionsAvailable &&
            mentionHeight == null &&
            workflowAnchor.width > 0 &&
            activeInput.composition == null
    }
    LaunchedEffect(activeController, compactToken, compactMentionToken) {
        if (compactToken == null && compactMentionToken == null) return@LaunchedEffect
        val current = activeController.snapshot() ?: return@LaunchedEffect
        val position = activeInput.draftPosition()
        if (activeInput.composition != null || position == dismissedSuggestionInput)
            return@LaunchedEffect
        if (compactToken != null && current.workflowToken() == compactToken) {
            compactWorkflow = CompactSuggestionVisit(compactToken, position, imeVisible)
        }
        if (compactMentionToken != null && current.mentionToken() == compactMentionToken) {
            compactMention = CompactSuggestionVisit(compactMentionToken, position, imeVisible)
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
    // Claim the panel on tap, before a second action can send with the old options.
    fun openOptions(page: ComposerOptionsPage) {
        synchronizeAll()
        inputBeforeOptions = latestActiveController.snapshot()
        dismissSuggestions()
        val direct = page != ComposerOptionsPage.Options
        options.value =
            ComposerOptionsPresentation(
                page,
                anyEditorFocused,
                imeVisible,
                direct = direct,
                blockId = activeBlock?.id,
            )
        // The modal has its own window. Keep keyboard focus on the direct opener underneath.
        if (!direct || anyEditorFocused) focus.clearFocus()
        keyboard?.hide()
    }
    if (resumed && suggestionOpen && workflowOverlay != null) {
        DisposableEffect(workflowOverlay, workflowOwner) {
            workflowOverlay.register(workflowOwner, composerBounds, ::dismissSuggestions)
            onDispose { workflowOverlay.unregister(workflowOwner) }
        }
    }
    fun editFromPicker(change: (ComposerTextEdit) -> ComposerTextEdit?): Boolean {
        if (!editingEnabled || activeController !== latestActiveController) return false
        if (visit != null && visit.draft != activeInput.draftPosition()) return false
        val current = activeController.snapshot() ?: return false
        activeController.applyEdit(change(current) ?: return false)
        dismissedSuggestionInput = activeInput.draftPosition()
        return true
    }
    fun insertTemplate(template: ComposerMentionTarget.Template): Boolean {
        val before = inputBeforeOptions ?: return false
        if (!model.uiState.value.canInsertTemplate(target)) return false
        val inserted = editFromPicker { current ->
            if (before.content == current.content) before.insertTemplate(template) else null
        }
        // A same-title replacement must keep the new caret, too.
        if (inserted) inputBeforeOptions = null
        return inserted
    }
    fun chooseWorkflow(item: ComposerWorkflow, token: WorkflowToken?) = editFromPicker { current ->
        if (token != null && current.workflowToken() != token) return@editFromPicker null
        if (workflowCatalog?.state?.value?.snapshot?.matches(item) != true) {
            dismissSuggestions()
            return@editFromPicker null
        }
        current.insertWorkflow(item.name, token)
    }
    fun chooseMention(item: ComposerMentionTarget, token: MentionToken) =
        editFromPicker { current ->
            if (current.mentionToken() != token) null
            else current.content.insertMention(token, item)
        }
    val workspaceProject = entry.workspaceProject(target)
    val mentionDestination = entry.mentionDestination(target)
    val mentionQuery = mentionToken?.query.orEmpty()
    val mentionChoices =
        if (mentionOpen) {
            // An IME can mark a committed word again without changing the token.
            val pathQuery =
                key(activeController, workspaceProject, mentionToken) {
                    val composing = activeInput.composition != null
                    retainSearchResultsWhileComposing(
                        mentionQuery.takeUnless { composing },
                        composing,
                    )
                }
            val paths =
                workspaceMentions(
                    activeController,
                    workspaceProject,
                    mentionToken.range.start,
                    pathQuery,
                )
            currentComposerMentionSource(activeController, mentionDestination, mentionQuery, paths)
        } else null
    val mentionSource = mentionChoices?.source
    val mentionCandidates =
        remember(mentionSource, mentionQuery) {
            mentionSource?.candidates(mentionQuery).orEmpty()
        }
    val mentionPosition = if (mentionOpen) remember { LazyListState() } else null
    var highlightedMention by
        remember(activeController, mentionToken, workspaceProject, mentionDestination) {
            mutableStateOf<ComposerMentionTarget?>(null, referentialEqualityPolicy())
        }
    // A reconnect can return the same path from a different computer.
    fun activeMention() = highlightedMention?.takeIf { item ->
        item !is ComposerMentionTarget.WorkspaceFile || mentionCandidates.any { it.target === item }
    }
    if (suggestionOpen && inputMode.inputMode == InputMode.Touch) {
        LaunchedEffect(Unit) {
            highlightedWorkflow = null
            highlightedMention = null
        }
    }
    val workflowStart = workflowToken?.takeUnless { suggestionDismissed }?.range?.start
    LaunchedWhileInteractive(target.key, workflowStart, workflowCatalog) {
        if (workflowStart != null) workflowCatalog?.showSuggestions(target.threadId)
    }
    LaunchedEffect(mentionOpen, mentionQuery) {
        mentionPosition?.requestScrollToItem(0)
    }
    // Read the live input in callbacks. A recording or conversion can start between frames.
    var voiceInput by remember(model, target.key) { mutableStateOf<VoiceInput?>(null) }
    val windowInfo = LocalWindowInfo.current
    // Opening the sheet can dismiss the IME and switch to the inline layout.
    val attachmentsOpen =
        if (state.attachments.isNotEmpty()) rememberDraftAttachmentsOpen() else null
    fun editorCovered() =
        destinationPanel != null ||
            options.value.page != ComposerOptionsPage.Closed ||
            attachmentsOpen?.value == true ||
            voiceInput?.capture?.holding == true ||
            compactWorkflow != null ||
            compactMention != null

    var keyboardWasVisible by remember(target.key) { mutableStateOf(false) }
    // Putting the keyboard away ends editing an empty draft, so the surface folds (iOS resigns the
    // field with its keyboard). A sheet, a picker or a recording also hides the keyboard, and hands
    // the editor back when it is done.
    val foldWithKeyboard = rememberUpdatedState {
        !suggestionOpen &&
            interactive &&
            resumed &&
            windowInfo.isWindowFocused &&
            inputMode.inputMode == InputMode.Touch &&
            latestActiveInput.text.isEmpty() &&
            !state.hasFeedback &&
            !keepEditorOpen &&
            !editorCovered() &&
            destinationReturn == null &&
            uploadedAttachmentReturn == null &&
            restoreSuggestionKeyboard == null &&
            attachmentPicker?.active != true &&
            voiceInput?.busy != true
    }
    LaunchedEffect(imeVisible) {
        if (keyboardWasVisible && !imeVisible) {
            if (suggestionOpen) dismissSuggestions()
            else if (foldWithKeyboard.value()) focus.clearFocus()
        }
        keyboardWasVisible = imeVisible
    }
    LiveDestinationBackHandler(
        enabled = suggestionOpen && !imeVisible,
        onBack = ::dismissSuggestions,
    )
    var returnImage by remember(target, draftKey) { mutableStateOf<String?>(null) }
    val sendContext = ComposerSendContext(target, draftKey, selectedDestination, sendContextVersion)
    var attachmentConfirmation by
        remember(model, sendContext) { mutableStateOf<AttachmentSendConfirmation?>(null) }
    // A retained editor can outlive its page or acquire a different draft on first send.
    val sendVisit =
        remember(model, sendContext, resumed, sendAvailable) {
            mutableStateOf(resumed && sendAvailable)
        }
    DisposableEffect(sendVisit) { onDispose { sendVisit.value = false } }

    // Check visibility when starting a send. An accepted send keeps its original owner.
    fun activeEditor() = model.takeIf {
        sendVisit.value &&
            isCurrentDestination() &&
            !editorCovered() &&
            attachmentConfirmation == null
    }

    if (conversationLink != null) {
        SideEffect {
            conversationLink.bindEditor(
                activeEditor = ::activeEditor,
                changeModel = {
                    if (editingEnabled && modelPicker != null)
                        openOptions(ComposerOptionsPage.Model)
                },
            )
        }
        DisposableEffect(conversationLink) {
            onDispose { conversationLink.bindEditor(null, null) }
        }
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
    val haptics = rememberOkouHaptics()
    val sendMotion = LocalSendMotion.current.takeIf { submitInPlace == null }

    fun send(skip: AttachmentSkip?, askToSkip: Boolean = false): Boolean {
        val editor = activeEditor() ?: return false
        if (voiceInput?.busy == true) return false
        synchronizeAll()
        val current = editor.uiState.value
        if (!sendContext.matchesDraft(current) || !current.canSend(target)) return false
        val failed = current.attachmentSkip(target)
        if (failed != skip) {
            if (askToSkip && failed != null) {
                attachmentConfirmation = AttachmentSendConfirmation(failed, imeVisible)
            }
            return false
        }
        sendMotion?.takeOff(
            plainText = state.attachments.isEmpty() && mentions.isEmpty() && !state.hasFeedback,
            opensConversation = target.threadId == null,
        )
        haptics(OkouHaptic.Send)
        focus.clearFocus()
        beforeSend()
        if (submitInPlace == null) editor.send(target, defaultModel?.state?.value?.options, skip)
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
            activeEditor = activeController,
            send = { send(null) },
        )
    val voiceBusy = voice?.input?.busy == true
    val latestVoiceBusy by rememberUpdatedState(onVoiceBusy)
    LaunchedEffect(voiceBusy) { latestVoiceBusy(voiceBusy) }
    SideEffect { voiceInput = voice?.input }
    val recordingInPlace = voice?.input?.capture?.holding == false
    LaunchedEffect(recordingInPlace) { if (recordingInPlace) haptics(OkouHaptic.RecordStart) }
    val problem = (voice?.input?.error ?: 0) != 0 || state.attachments.any { it.failure != null }
    var problemShown by remember(target.key) { mutableStateOf(problem) }
    LaunchedEffect(problem) {
        if (problem && !problemShown) haptics(OkouHaptic.Error)
        problemShown = problem
    }
    val micEnabled = voiceAvailable && (!voiceBusy || voice.input.capture?.holding == true)
    val sendEnabled = sendAvailable && state.canSend && !voiceBusy
    val hasText by remember(input) { derivedStateOf { input.state.text.isNotEmpty() } }
    val draftEmpty =
        !hasText && mentions.isEmpty() && !state.hasFeedback && state.attachments.isEmpty()
    // iOS keeps Stop where the thumb already is, until the reader has something to send.
    val stopping = conversationLink?.stopping == true
    val runActive = stopping || conversationLink?.canStop == true
    val suggestion =
        conversationLink?.followup?.takeIf {
            !runActive && draftEmpty && editingEnabled && hasDraft && sendAvailable && !voiceBusy
        }
    val primaryRole =
        when {
            runActive && draftEmpty -> ComposerPrimaryRole.Stop
            suggestion != null -> ComposerPrimaryRole.AcceptFollowup
            else -> ComposerPrimaryRole.Send
        }
    // Accept becomes Send under the same thumb; a double tap must not send the suggestion.
    var sendLocked by remember(target.key) { mutableStateOf(false) }
    if (sendLocked)
        LaunchedEffect(Unit) {
            delay(AcceptSendLockMillis)
            sendLocked = false
        }
    fun finishAttachmentConfirmation(request: AttachmentSendConfirmation, confirmed: Boolean) {
        if (attachmentConfirmation !== request) return
        attachmentConfirmation = null
        if (confirmed && send(request.skip)) return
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
        if (!sendEnabled || request.skip != currentSkip) {
            finishAttachmentConfirmation(request, confirmed = false)
        }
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
    fun clearDraft() {
        synchronizeAll()
        val current = model.uiState.value
        current.draft(target)?.feedbackBlocks.orEmpty().forEach {
            model.removeFeedback(target, it.id, focusedBlockId)
        }
        current.attachments(target).forEach { model.removeAttachment(it.key, target.key) }
        controller.applyEdit(ComposerTextEdit(ComposerInlineContent(""), TextRange.Zero))
        voice?.input?.error = 0
    }
    fun insertFollowup(prompt: String): Boolean {
        if (!latestActiveController.insertFollowup(prompt)) return false
        latestActiveFocus.requestFocus()
        return true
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
        state.hasFeedback,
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
                    it.id == requestedBlockId && it.isVisible(focusedBlockId)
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
        if (
            !initialFocusHandled && focusOnOpen && hasDraft && editingEnabled && activeEditorReady
        ) {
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
                    } else if (editingEnabled) {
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
                    editingEnabled -> {
                        latestActiveFocus.requestFocus()
                        keyboard?.show()
                    }
                }
            }
            PendingComposerEntryKind.PickPhotos -> {
                if (editingEnabled && attachmentPicker != null) {
                    attachmentPicker.pick(true, draftKey, target.key, null)
                } else if (editingEnabled) {
                    latestActiveFocus.requestFocus()
                    keyboard?.show()
                }
            }
            PendingComposerEntryKind.PickFiles -> {
                if (editingEnabled && attachmentPicker != null) {
                    attachmentPicker.pick(false, draftKey, target.key, null)
                } else if (editingEnabled) {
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
            onPauseOrDispose { model.pause(target) }
        }
    }
    val tray = voice?.input?.tray()
    // A short window has no room for the open toolbar row and keeps the capsule.
    val canOpen = !shortWindow && !compactForIme && roomAboveIme
    // iOS opens the surface while the reader edits or the draft holds text, and folds it back to
    // the one-line capsule when it is empty and unfocused; attachments sit above it and do not
    // open it. For You's direction editor stays open, as iOS does for `writesDirection`. A
    // recording needs only its tray, so it keeps the open surface only over text. Chat Options
    // opened from the editor hands focus back when it closes, so the surface stays open under it.
    val surfaceOpen =
        canOpen &&
            (hasText ||
                state.hasFeedback ||
                tray == null && (anyEditorFocused || keepEditorOpen || target.suggestionId != null))
    val ownExpansion =
        OkouComposerSurfaceDefaults.expansion(
            surfaceOpen,
            if (sendMotion?.flight?.departure != null) OkouMotion.send() else null,
        )
    // A send folds the surface on the same progress that carries its text.
    val surfaceExpansion = {
        if (sendMotion?.flight == null) ownExpansion.value
        else sendMotion.composerExpansion(surfaceOpen)
    }
    val latestExpansion by rememberUpdatedState(surfaceExpansion)
    val textAlignment = remember { composerTextAlignment { latestExpansion() } }
    val reducedMotion = rememberReducedMotion()
    val trayTarget = if (tray != null) 1f else 0f
    val trayAnimated = animateFloatAsState(trayTarget, OkouMotion.composer(), label = "Voice tray")
    val trayProgress = { if (reducedMotion) trayTarget else trayAnimated.value }
    val trayGone by remember { derivedStateOf { trayAnimated.value == 0f } }
    val shownTray =
        retainLivePageContent(tray != null, tray).takeIf {
            tray != null || !trayGone && !reducedMotion
        }
    // Open, the editor keeps at least two lines (iOS); at one line it fills the capsule. The
    // surface moves between the two on its own progress.
    val compactTextHeight =
        maxOf(
            OkouControl.composerCompactHeight,
            lineHeight + if (compactAttachments) textPadding * 2 else 22.dp,
        )
    val openTextHeight = maxOf(OkouControl.minimumTarget, lineHeight * 2 + textPadding * 2)
    val minimumTextHeight = if (canOpen) openTextHeight else compactTextHeight
    // The open surface's text rows sit between 17 dp of top padding and the 62 dp toolbar row.
    val surfaceChrome =
        if (canOpen)
            OkouComposerSurfaceDefaults.OpenTop + OkouComposerSurfaceDefaults.OpenBottom -
                textPadding * 2
        else 0.dp
    val maximumTextHeight =
        if (shortWindow) minimumTextHeight
        else maxOf(minimumTextHeight, (window.height * 0.3f).dp.coerceIn(48.dp, 160.dp))
    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .imePadding()
            .padding(start = horizontalInset, top = ChatComposerTopInset, end = horizontalInset)
            .composerBottomGap(
                surfaceExpansion,
                compact = bottomInset,
                open = if (canOpen && !wide) OkouSpace.sm else bottomInset,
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
                minOf(maxHeight, minimumTextHeight + surfaceChrome),
            )
        val overVoiceLimit = clips.voiceOverLimit
        val noticeShown = (voice?.input?.error ?: 0) != 0 || overVoiceLimit
        val rows =
            (if (noticeShown) NoticeRowHeight else 0.dp) +
                (if (clips.isNotEmpty()) VoiceRowHeight else 0.dp) +
                (if (attachments.isNotEmpty()) AttachmentRowHeight else 0.dp)
        val contentSpace = viewport - surfaceChrome
        val visualization = state.visualization
        val visualizationEnabled =
            editingEnabled && !workspacePreparing && state.canEditVisualization
        // Without room for its row the choice stays in Chat options, which + announces.
        val showVisualization =
            visualization != null &&
                contentSpace >=
                    minimumTextHeight +
                        VisualizationRowHeight +
                        (if (state.hasFeedback) FeedbackToolbarHeight else 0.dp) +
                        (if (noticeShown) NoticeRowHeight else 0.dp)
        val textSpace =
            if (showVisualization) contentSpace - VisualizationRowHeight else contentSpace
        // For You and fork editors already have a dedicated compact mode. In regular height
        // their pictures must remain directly accessible above the IME.
        val dedicatedEditor = target.fork != null || target.suggestionId != null
        val showAttachmentCount =
            state.attachments.isNotEmpty() &&
                (compactAttachments || !dedicatedEditor && textSpace - minimumTextHeight < rows)
        val editorSpace = if (showAttachmentCount) textSpace else textSpace - rows
        val availableTextHeight =
            minOf(maximumTextHeight, editorSpace).coerceAtLeast(minimumTextHeight)
        ComposerScroll(
            destination,
            viewport,
            keepEditorAnchored = { anyEditorFocused && textSpace >= minimumTextHeight },
        ) {
            Column(Modifier.fillMaxWidth()) {
                val attachmentContent: @Composable () -> Unit = {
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
                            dismissToken = dismissOverlaysToken,
                            source = target.key,
                        )
                    }
                }
                LaunchedEffect(dismissOverlaysToken) {
                    if (dismissOverlaysToken > 0) attachmentsOpen?.value = false
                }
                val sheetOpen = attachmentsOpen?.value == true && previewVisit == null
                val inline = !sheetOpen && !showAttachmentCount
                VoiceNotice(voice?.input, overVoiceLimit)
                ComposerSlot(clips.takeIf { inline && it.isNotEmpty() }) { shown ->
                    VoiceDrafts(voice?.input, model, shown, editingEnabled, target.key)
                }
                ComposerSlot(Unit.takeIf { inline && attachments.isNotEmpty() }) {
                    attachmentContent()
                }
                ComposerSlot(visualization.takeIf { showVisualization }) { shown ->
                    VisualizationSummary(
                        selection = shown,
                        enabled = visualizationEnabled,
                        edit = { openOptions(ComposerOptionsPage.Visualization) },
                        clear = { model.editVisualization(target) { VisualizationSelection() } },
                    )
                }
                if (sheetOpen)
                    ChatDraftAttachmentsSheet(dismiss = { attachmentsOpen.value = false }) {
                        VoiceDrafts(voice?.input, model, clips, editingEnabled, target.key) {
                            attachmentsOpen.value = false
                        }
                        if (attachments.isNotEmpty()) attachmentContent()
                    }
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
                    if (!suggestionOpen || editorController !== activeController) return false
                    if (event.key == Key.Escape) {
                        dismissSuggestions()
                        return true
                    }
                    if (mentionOpen && mentionPosition != null && mentionChoices != null) {
                        val index = mentionCandidates.indexOfFirst {
                            it.target == activeMention()
                        }
                        when (event.key) {
                            Key.Enter,
                            Key.NumPadEnter -> {
                                val item = mentionCandidates.getOrNull(index) ?: return false
                                if (mentionChoices.accepts(item.target))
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
                // Without an open toolbar the model joins the capsule, where a wide window has
                // room.
                val modelInCapsule = !canOpen && window.width >= ModelInCapsuleMinimumWidth
                val connectorOptionsButton: @Composable () -> Unit = {
                    ChatConnectorOptionsButton(
                        model,
                        hasDraft,
                        target,
                        options,
                        activeBlock?.id,
                        activeFocus,
                        visualization = visualization,
                        visualizationEnabled = visualizationEnabled,
                        defaultModel = defaultModel,
                        modelPicker = modelPicker,
                        conversationSnackbar = conversationSnackbar,
                        onOptionsFeedbackInOverlay = onOptionsFeedbackInOverlay,
                        buttonFocus = attachmentOptionsFocus,
                        workspacePreparing = workspacePreparing,
                        editingEnabled = editingEnabled,
                        dismissOptionsToken = dismissOverlaysToken,
                        dismissChatOptions = dismissChatOptions,
                        onChatOptionsDismissed = {
                            destinationPanel = null
                            destinationReturn = null
                            inputBeforeOptions = null
                            onChatOptionsDismissed()
                        },
                        onOpen = { openOptions(ComposerOptionsPage.Options) },
                        onRestoreEditor = {
                            val previous = inputBeforeOptions
                            if (
                                previous != null &&
                                    previous.content == latestActiveController.snapshot()?.content
                            ) {
                                latestActiveInput.select(previous.selection)
                            }
                            inputBeforeOptions = null
                        },
                        attachmentPickerActive = attachmentPicker?.active == true,
                        clearDraft = if (!draftEmpty && editingEnabled) ::clearDraft else null,
                        showModelRow = !canOpen && !modelInCapsule,
                        templateEnabled =
                            activeEditorReady && !workspacePreparing && state.canInsertTemplate,
                        selectTemplate = ::insertTemplate,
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
                val modelButton:
                    (@Composable
                    () -> Unit)? = // A workspace still loading keeps the mark's place.
                    if (modelPicker?.visible != true && !workspacePreparing) null
                    else
                        { ->
                            ComposerModelButton(
                                composerModelMark(modelPicker),
                                label = modelPicker?.label().orEmpty(),
                                onClick = { openOptions(ComposerOptionsPage.Model) },
                                enabled =
                                    modelPicker?.opens == true &&
                                        editingEnabled &&
                                        !workspacePreparing &&
                                        !voiceBusy,
                                needsAttention = modelPicker?.needsAttention == true,
                            )
                        }
                val trailingActions: @Composable () -> Unit = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (modelInCapsule) modelButton?.invoke()
                        if (voice != null)
                            ComposerMicButton(
                                capture = { voice.input.capture },
                                request = voice.request,
                                enabled = micEnabled,
                                composerSize =
                                    IntSize(
                                        workflowAnchor.width,
                                        workflowAnchor.height +
                                            with(LocalDensity.current) { headroom.roundToPx() },
                                    ),
                            )
                        ComposerPrimaryButton(
                            role = primaryRole,
                            enabled =
                                when (primaryRole) {
                                    ComposerPrimaryRole.Send -> sendEnabled && !sendLocked
                                    ComposerPrimaryRole.Stop -> !stopping
                                    ComposerPrimaryRole.AcceptFollowup -> true
                                },
                            busy = primaryRole == ComposerPrimaryRole.Stop && stopping,
                            modifier = Modifier.focusRequester(sendFocus),
                            onClick = {
                                when (primaryRole) {
                                    ComposerPrimaryRole.Stop -> {
                                        haptics(OkouHaptic.Stop)
                                        conversationLink?.stop()
                                    }
                                    ComposerPrimaryRole.AcceptFollowup -> {
                                        haptics(OkouHaptic.Selection)
                                        sendLocked = true
                                        suggestion?.let {
                                            val _ = insertFollowup(it)
                                        }
                                    }
                                    ComposerPrimaryRole.Send -> {
                                        send(null, askToSkip = true)
                                    }
                                }
                            },
                        )
                    }
                }
                val leadingActions: @Composable () -> Unit = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        connectorOptionsButton()
                        if (showAttachmentCount && attachmentsOpen != null)
                            ChatDraftAttachmentCount(state.attachments) {
                                attachmentsOpen.value = true
                            }
                        if (state.feedbackCount > 1)
                            Text(
                                text =
                                    pluralStringResource(
                                        R.plurals.composer_quote_count,
                                        state.feedbackCount,
                                        state.feedbackCount,
                                    ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier =
                                    Modifier.padding(horizontal = OkouSpace.sm)
                                        .testTag("composer_quote_count"),
                            )
                    }
                }
                val trayBar: (@Composable () -> Unit)? = shownTray?.let { shown ->
                    {
                        ComposerVoiceTray(
                            shown,
                            onDiscard = { voice?.input?.capture?.discard() },
                            onSend = { voice?.input?.capture?.finish(VoiceAction.Send) },
                            onText = { voice?.input?.capture?.finish(VoiceAction.Text) },
                            enabled = tray != null && interactive,
                        )
                    }
                }
                Box(
                    Modifier.fillMaxWidth()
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
                        .testTag(
                            "chat_input_card",
                        ) // The iOS composer surface: a capsule at one line, 28 dp corners open.
                        .okouComposerSurface(
                            expansion = surfaceExpansion,
                            fill = okouColors.composerFill,
                        ),
                ) {
                    if (state.hasFeedback) {
                        val feedbackCap = if (shortWindow || compactForIme) 140.dp else 280.dp
                        val maxFeedbackHeight =
                            minOf(
                                feedbackCap,
                                (editorSpace - 48.dp).coerceAtLeast(minimumTextHeight),
                            )
                        OkouComposerSurfaceLayout( // Quoted passages always stand above a full
                            // toolbar row.
                            expansion = { 1f },
                            open = true,
                            modifier = Modifier.fillMaxWidth(),
                            openTop = 0.dp,
                            openBottom = FeedbackToolbarHeight,
                            contentInset = 0.dp,
                            leading = leadingActions,
                            trailing = trailingActions,
                            trailingOpen = modelButton.takeUnless { modelInCapsule },
                            bottomBar = trayBar,
                            bottomBarProgress = trayProgress,
                        ) {
                            ChatComposerFeedbackBlocks(
                                blocks = state.editorBlocks,
                                model = model,
                                target = target,
                                editorKey = editorKey,
                                blockHandles = blockHandles,
                                retainedBlockId = retainedBlockId,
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
                                receiveContentActive = receiveContentActive,
                                receiveContentListener = receiveContentListener,
                                onPreviewKeyEvent = ::handleEditorKeyEvent,
                            )
                        }
                    } else {
                        OkouComposerSurfaceLayout(
                            expansion = surfaceExpansion,
                            open = surfaceOpen,
                            modifier =
                                Modifier
                                    .fillMaxWidth(), // The editor pads its own text; the text keeps
                            // the iOS 17 / 62 dp.
                            openTop = OkouComposerSurfaceDefaults.OpenTop - textPadding,
                            openBottom = OkouComposerSurfaceDefaults.OpenBottom - textPadding,
                            compactContentHeight = compactTextHeight,
                            openContentHeight = openTextHeight,
                            leading = leadingActions,
                            trailing = trailingActions,
                            trailingOpen = modelButton.takeUnless { modelInCapsule },
                            bottomBar = trayBar,
                            bottomBarProgress = trayProgress,
                            hidesContent = !hasText,
                        ) {
                            // Scroll state saved by Compose belongs to this orientation.
                            key(shortWindow) {
                                ComposerReferenceField(
                                    editorKey = editorKey,
                                    controller = controller,
                                    mentions = mentions,
                                    placeholder = suggestion ?: placeholder,
                                    textPadding = textPadding,
                                    modifier =
                                        Modifier.fillMaxWidth()
                                            .heightIn(max = availableTextHeight)
                                            .voiceEditorMotion(voice?.input)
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
                                    textStyle = textStyle,
                                    lineLimits =
                                        when {
                                            shortWindow -> TextFieldLineLimits.SingleLine
                                            !(dedicatedEditor && clips.isEmpty()) ->
                                                TextFieldLineLimits
                                                    .MultiLine( // Up to six lines, then it scrolls
                                                        // (iOS).
                                                        maxHeightInLines =
                                                            ((availableTextHeight -
                                                                    textPadding * 2) / lineHeight)
                                                                .toInt()
                                                                .coerceIn(1, ComposerMaximumLines),
                                                    )
                                            else -> TextFieldLineLimits.MultiLine()
                                        },
                                    endPadding = 0.dp,
                                    alignment = textAlignment,
                                    placeholderModifier = Modifier.sendHint(sendMotion),
                                    placeholderLines =
                                        if (suggestion != null && surfaceOpen) 2 else 1,
                                    editorModifier =
                                        Modifier.sendSource(
                                            sendMotion,
                                            expansion = { ownExpansion.value },
                                            text = { controller.textLayout() },
                                        ),
                                )
                                if (restoreFocusOnResize) {
                                    LaunchedWhenInteractive(editorFocus) {
                                        editorFocus.requestFocus()
                                    }
                                }
                            }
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
                                    includePaths = workspaceProject != null,
                                    source = mentionSource,
                                    candidates = mentionCandidates,
                                    position = mentionPosition,
                                    highlighted = activeMention(),
                                    token = mentionToken,
                                )
                            else -> null
                        }
                    key(activeController) {
                        ComposerSuggestionPopup(
                            state = activeSuggestion,
                            anchor = workflowAnchor,
                            heightLimit = activeSuggestion?.heightLimit,
                            tag = ActiveComposerSuggestion::tag,
                            title = { suggestionPanelTitle(it) },
                            onDismiss = ::dismissSuggestions,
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
                                        if (mentionChoices != null && mentionChoices.accepts(it)) {
                                            chooseMention(it, suggestion.token)
                                        }
                                    }
                            }
                        }
                    }
                }
            }
        }
    }
    if (visit != null) {
        fun closePicker() {
            if (latestActiveController !== activeController) return
            dismissSuggestions()
            compactWorkflow = null
            compactMention = null
            restoreSuggestionKeyboard = visit.keyboardVisible
        }
        when {
            visit.draft != currentDraftPosition ||
                workflowVisit?.token != workflowToken ||
                mentionVisit?.token != mentionToken -> LaunchedEffect(visit) { closePicker() }
            workflowVisit != null ->
                ComposerSuggestionSheet(
                    title = stringResource(R.string.composer_workflow_title),
                    query = workflowVisit.token.query,
                    snackbar = conversationSnackbar,
                    onFeedbackInOverlay = onOptionsFeedbackInOverlay,
                    dismiss = ::closePicker,
                ) { picker ->
                    ComposerWorkflowPickerContent(
                        checkNotNull(workflowCatalog),
                        picker,
                        refreshOnOpen = false,
                    ) {
                        chooseWorkflow(it, workflowVisit.token)
                        closePicker()
                    }
                }
            mentionVisit != null ->
                ComposerSuggestionSheet(
                    title =
                        stringResource(
                            if (workspaceProject != null) R.string.composer_paths_title
                            else R.string.composer_mention_title,
                        ),
                    query = mentionVisit.token.query,
                    snackbar = conversationSnackbar,
                    onFeedbackInOverlay = onOptionsFeedbackInOverlay,
                    dismiss = ::closePicker,
                ) { picker ->
                    ComposerMentionPickerContent(
                        activeController,
                        workspaceProject,
                        mentionDestination,
                        mentionVisit.token,
                        picker,
                    ) { item ->
                        chooseMention(item, mentionVisit.token)
                        closePicker()
                    }
                }
        }
    }
    attachmentConfirmation?.let { request ->
        OkouConfirmationDialog(
            title = stringResource(R.string.composer_skip_attachments_title),
            confirm = stringResource(R.string.composer_skip_attachments_send),
            dismissLabel = stringResource(R.string.composer_skip_attachments_edit),
            onDismiss = { finishAttachmentConfirmation(request, confirmed = false) },
            onConfirm = { finishAttachmentConfirmation(request, confirmed = true) },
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
    val visualization: VisualizationSelection? = null,
    val canEditVisualization: Boolean = false,
    val canInsertTemplate: Boolean = false,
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
                visualization = state.visualization(target),
                canEditVisualization = state.canEditVisualization(target),
                canInsertTemplate = state.canInsertTemplate(target),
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

internal val ChatComposerTopInset = 4.dp
/** The window height that must show above the keyboard for the composer surface to open. */
private val OpenSurfaceMinimumVisibleHeight = 360.dp
/** The editor grows to six lines, then scrolls (iOS `ChatComposerTextInput`). */
private const val ComposerMaximumLines = 6

/** iOS: the empty query invites a search, and a query names the list it searches. */
@Composable
private fun suggestionPanelTitle(suggestion: ActiveComposerSuggestion): String =
    stringResource(
        when (suggestion) {
            is ActiveComposerSuggestion.Workflow ->
                if (suggestion.token.query.isEmpty()) R.string.composer_workflow_search
                else R.string.composer_workflow_title
            is ActiveComposerSuggestion.Mention ->
                when {
                    suggestion.includePaths -> R.string.composer_paths_title
                    suggestion.token.query.isEmpty() -> R.string.composer_mention_search
                    else -> R.string.composer_mention_title
                }
        },
    )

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
        val includePaths: Boolean,
        val source: ComposerMentionSource,
        val candidates: List<MentionCandidate>,
        val position: LazyListState,
        val highlighted: ComposerMentionTarget?,
        val token: MentionToken,
    ) : ActiveComposerSuggestion {
        override val tag: String = "composer-mention-popup"
    }
}

/** Heights the rows above the card take from a crowded window, gap included. */
private val NoticeRowHeight = 52.dp
private val VoiceRowHeight = 56.dp
private val AttachmentRowHeight = 76.dp
private val VisualizationRowHeight = 56.dp
/** The toolbar row under quoted passages: a target, its inset, and 6 dp above. */
private val FeedbackToolbarHeight =
    OkouControl.minimumTarget + OkouComposerSurfaceDefaults.openToolbarInset + OkouSpace.six
private const val ModelInCapsuleMinimumWidth = 480
/** iOS keeps Send locked this long after a suggestion is accepted. */
private const val AcceptSendLockMillis = 300L

/** The iOS page inset (24) is the composer's edge too, so it lines up with the transcript. */
internal fun composerHorizontalInset(window: IntSize) =
    when {
        isShortWindowHeight(window.height) -> 12.dp
        else -> OkouControl.pageInsetWide
    }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ComposerScroll(
    destination: ComposerDestination?,
    viewport: Dp,
    keepEditorAnchored: () -> Boolean,
    content: @Composable () -> Unit,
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
    ComposerDestinationOverlay(destination) {
        CompositionLocalProvider(LocalBringIntoViewSpec provides composerSpec) {
            Column(
                Modifier.heightIn(max = viewport).verticalScroll(scroll, reverseScrolling = true),
            ) {
                CompositionLocalProvider(LocalBringIntoViewSpec provides defaultSpec) {
                    content()
                }
            }
        }
    }
}
