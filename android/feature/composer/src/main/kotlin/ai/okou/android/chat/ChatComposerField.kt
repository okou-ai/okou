package ai.okou.android.chat

import ai.okou.android.ChatPaneBottomInset
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouHaptic
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.composer.R
import ai.okou.android.isShortWindowHeight
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberOkouHaptics
import ai.okou.android.retainLivePageContent
import ai.okou.android.showFeedbackFailure
import ai.okou.android.state.ComposerOptionsPage
import ai.okou.android.state.ComposerOptionsPresentation
import ai.okou.android.state.JournalEditor
import ai.okou.android.state.UploadedAttachmentReturn
import ai.okou.android.state.rememberComposerOptions
import ai.okou.android.state.rememberJournalEditor
import ai.okou.android.state.rememberSavedBoolean
import ai.okou.android.state.rememberUploadedAttachmentReturn
import ai.okou.android.supportsWorkspacePanes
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
import androidx.compose.runtime.MutableState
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
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.keepScreenOn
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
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

    private fun pendingEdit() = pending?.takeIf {
        it.externalRevision == editor.externalRevision.intValue
    }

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
                    ?: committedContent()?.let {
                        ComposerInputEdit(it, editor.externalRevision.intValue)
                    }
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
                editor.externalRevision.intValue != edit.externalRevision ||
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

private class ComposerSurfaceMetrics(
    val windowWidth: Int,
    val shortWindow: Boolean,
    val compactAttachments: Boolean,
    val compactForIme: Boolean,
    val wide: Boolean,
    val bottomInset: Dp,
    val horizontalInset: Dp,
    val canOpen: Boolean,
    val surfaceOpen: Boolean,
    val surfaceMotion: ComposerSurfaceMotion,
    val textAlignment: Alignment,
    val textStyle: TextStyle,
    val lineHeight: Dp,
    val textPadding: Dp,
    val compactTextHeight: Dp,
    val openTextHeight: Dp,
    val minimumTextHeight: Dp,
    val surfaceChrome: Dp,
    val maximumTextHeight: Dp,
    val tray: VoiceTray?,
    val shownTray: VoiceTray?,
    val trayProgress: () -> Float,
)

@OptIn(ExperimentalFoundationApi::class)
private class ComposerEditorWiring(
    val editorKey: Any,
    val controller: ComposerTextController,
    val mentions: List<ComposerInlineMention>,
    val options: MutableState<ComposerOptionsPresentation>,
    val activeBlockId: String?,
    val activeEditorReady: Boolean,
    val anyEditorFocused: Boolean,
    val activeFocus: FocusRequester,
    val editorFocus: FocusRequester,
    val sendFocus: FocusRequester,
    val attachmentOptionsFocus: FocusRequester,
    val blockHandles: SnapshotStateMap<String, ComposerBlockHandle>,
    val retainedBlockId: String?,
    val focusedBlockId: String?,
    val restoreFocusOnResize: Boolean,
    val receiveContentActive: Boolean,
    val receiveContentListener: ReceiveContentListener,
    val sendMotion: SendMotion?,
    val workflowAnchor: MutableState<IntRect>,
    val workflowOwner: Any,
    val composerBounds: ComposerBoundsRef,
    val workflowOverlay: ComposerWorkflowOverlay?,
    val synchronizeAll: () -> Unit,
    val onFocusedBlockChanged: (String, Boolean) -> Unit,
    val onBlockPositionChanged: (String, ComposerDraftPosition) -> Unit,
    val onInputFocusChanged: (Boolean) -> Unit,
    val onPreviewKeyEvent: (ComposerTextController, KeyEvent) -> Boolean,
)

private class ComposerOptionsInput(
    val active: ComposerTextEdit?,
    val computers: List<ChromeProfileOccurrence>,
)

private class ComposerCardControls(
    val modelControls: ComposerModelControls?,
    val conversationSnackbar: SnackbarHostState?,
    val onOptionsFeedbackInOverlay: (Boolean) -> Unit,
    val attachmentPicker: ChatAttachmentPicker?,
    val attachmentPreviews: ComposerAttachmentPreviews?,
    val workspacePreparing: Boolean,
    val editingEnabled: Boolean,
    val dismissOverlaysToken: Int,
    val dismissChatOptions: Boolean,
    val onChatOptionsDismissed: () -> Unit,
    val openOptions: (ComposerOptionsPage) -> Unit,
    val onRestoreEditorAfterOptions: () -> Unit,
    val hasText: () -> Boolean,
    val draftEmpty: Boolean,
    val placeholder: String,
    val suggestion: ComposerFollowup?,
    val editorDescription: String,
    val voice: VoiceControls?,
    val voiceBusy: Boolean,
    val micEnabled: Boolean,
    val primaryRole: ComposerPrimaryRole,
    val sendEnabled: Boolean,
    val stopping: Boolean,
    val interactive: Boolean,
    val imeVisible: Boolean,
    val onPrimaryClick: () -> Unit,
    val clearDraft: () -> Unit,
    val computers: List<ChromeProfileOccurrence>,
    val profileVisit: MutableState<ChromeProfileRequest?>,
    val editFromOptions: (String?, (ComposerTextEdit) -> ComposerTextEdit?) -> Boolean,
)

private val ComposerConversationHost.runActive: Boolean
    get() = stopping || canStop

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun ChatComposerField(
    model: ChatComposerModel,
    target: ComposerTarget,
    modifier: Modifier = Modifier,
    followup: String? = null,
    onFollowupInserted: () -> Unit = {},
    beforeSend: () -> Unit = {},
    isCurrentDestination: () -> Boolean = { model.draftPreviewVisit == null },
    sendAvailable: Boolean = true,
    workspacePreparing: Boolean = false,
    modelControls: ComposerModelControls? = null,
    conversationSnackbar: SnackbarHostState? = null,
    onOptionsFeedbackInOverlay: (Boolean) -> Unit = {},
    attachmentPicker: ChatAttachmentPicker? = null,
    attachmentPreviews: ComposerAttachmentPreviews? = null,
    workflowOverlay: ComposerWorkflowOverlay? = null,
    appBarHeight: Dp = 64.dp,
    inputLabel: Int = R.string.composer_message,
    focusOnOpen: Boolean = false,
    editAvailable: Boolean = true,
    sendContextVersion: String? = null,
    submitInPlace: ((AttachmentSkip?) -> Unit)? = null,
    destinationPicker: ComposerDestinationPicker? = null,
    sendDestination: ComposerDestination? = null,
    compactForIme: Boolean = false,
    dismissOverlaysToken: Int = 0,
    dismissChatOptions: Boolean = false,
    onChatOptionsDismissed: () -> Unit = {},
    editorKey: Any = target.key,
    pendingEntry: PendingComposerEntry? = null,
    onPendingEntryHandled: (String) -> Unit = {},
    horizontalInset: Dp = composerHorizontalInset(currentWindowSizeDp()),
    conversationHost: ComposerConversationHost? = null,
) {
    val inputState = model.uiState.collectAsStateWithLifecycle()
    val hasDestinationPicker = destinationPicker != null
    val state by
        rememberComposerTargetSlice(inputState, target, chooseDestination = hasDestinationPicker)
    val focus = LocalFocusManager.current
    val entry = state.entry
    val mentions = state.mentions
    val attachments = remember(state.attachments) { state.attachments.filterNot { it.voice } }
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
    val label = stringResource(inputLabel)
    val placeholder =
        if (inputLabel == R.string.composer_message) stringResource(R.string.composer_empty_prompt)
        else label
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
    val imeVisible = WindowInsets.isImeVisible
    // The open surface needs room above the keyboard for the page's bar and some transcript (and
    // its feedback); in less, it keeps the one-line capsule while typing.
    val imeInsets = WindowInsets.ime
    val density = LocalDensity.current
    val roomAboveIme by
        remember(imeInsets, density, window.height, imeVisible) {
            derivedStateOf {
                !imeVisible ||
                    window.height.dp - with(density) { imeInsets.getBottom(this).toDp() } >=
                        OpenSurfaceMinimumVisibleHeight
            }
        }
    val interactive = LocalDestinationInteractive.current
    val resumed = rememberDestinationResumed()
    val inputMode = LocalInputModeManager.current
    val selectedDestination = entry.destinationFor(target)
    val destinationReturnFocus =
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
    val latestActiveControllerState = rememberUpdatedState(activeController)
    val latestActiveInputState = rememberUpdatedState(activeInput)
    val latestActiveFocusState = rememberUpdatedState(activeFocus)
    val latestAnyEditorFocused = rememberUpdatedState(anyEditorFocused)
    val latestImeVisible = rememberUpdatedState(imeVisible)
    fun synchronizeAll() {
        controller.synchronize()
        blockHandles.values.forEach { it.controller.synchronize() }
    }
    val latestSynchronizeAll by rememberUpdatedState(::synchronizeAll)
    val captureDestinationReturn =
        rememberUpdatedState<() -> Unit> {
            synchronizeAll()
            destinationReturnFocus.value =
                if (anyEditorFocused) latestActiveInputState.value.draftPosition() to imeVisible
                else null
            destinationPicker?.open()
        }
    val openDestination: () -> Unit = remember(target.key) { { captureDestinationReturn.value() } }
    val workspaceSendPending = state.workspaceSendPending
    val canChooseDestination =
        hasDestinationPicker &&
            !workspaceSendPending &&
            entry.pending?.firstInput == null &&
            entry.createdThreadId == null
    val destination =
        sendDestination
            ?: destinationPicker
                ?.takeIf { entry.pending?.firstInput == null && entry.createdThreadId == null }
                ?.destination(
                    selected = selectedDestination,
                    selectionEnabled = !workspaceSendPending && state.hasDraft,
                    onSelect = openDestination,
                )
    ComposerDestinationEffects(
        destinationPicker = destinationPicker,
        returnFocus = destinationReturnFocus,
        hasDraft = state.hasDraft,
        canChooseDestination = canChooseDestination,
        latestActiveInput = latestActiveInputState,
        latestActiveFocus = latestActiveFocusState,
    )
    destinationPicker?.Overlay(
        selected = selectedDestination,
        unavailable = entry.destinationUnavailable,
        visible =
            canChooseDestination &&
                state.hasDraft &&
                dismissOverlaysToken == 0 &&
                !dismissChatOptions,
        onFolderAccessLost = { model.revokeDestinationFolder(target, it) },
        onSelect = { model.selectDestination(target, it) },
    )
    val editorDescription =
        destination
            ?.takeIf { it.isProject }
            ?.let { stringResource(R.string.composer_project_destination, label, it.name) } ?: label
    val committedMentionsState = rememberUpdatedState(mentions)
    val restoreFocusOnResize = remember(shortWindow) { anyEditorFocused }
    val sendFocus = remember(editorKey) { FocusRequester() }
    val attachmentOptionsFocus = remember(editorKey) { FocusRequester() }
    // Clearing focus collapses the native selection. Keep its original range and bindings
    // across rotation without putting the draft into the Activity's saved state.
    var inputBeforeOptions by
        retain(model, target.key) { mutableStateOf<ComposerOptionsInput?>(null) }
    // Removing the last quote replaces the toolbar. Keep the visit long enough to report a
    // stale target, but never restore discovery after leaving the sheet or recreating the UI.
    val profileVisit =
        remember(model, target, interactive, options.value.page) {
            mutableStateOf<ChromeProfileRequest?>(null)
        }
    val hasDraft = state.hasDraft
    val editingEnabled by
        rememberUpdatedState(
            editAvailable && (target.suggestionId == null || (hasDraft && entry.pending == null)),
        )
    val uploadedAttachmentReturn = rememberUploadedAttachmentReturn(target.key)
    val resolvedAttachmentPreviews = attachmentPreviews?.let { previews ->
        val openUploaded = previews.openUploaded
        if (openUploaded == null) previews
        else
            remember(previews, openUploaded, uploadedAttachmentReturn) {
                object : ComposerAttachmentPreviews by previews {
                    override val openUploaded: (ChatAttachmentReference) -> Unit = { attachment ->
                        latestSynchronizeAll()
                        uploadedAttachmentReturn.value =
                            UploadedAttachmentReturn(
                                latestActiveInputState.value.selection,
                                latestAnyEditorFocused.value,
                                latestImeVisible.value,
                            )
                        openUploaded(attachment)
                    }
                }
            }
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
    val suggestions = remember(activeController) { ComposerSuggestionsState(activeController) }
    val latestSuggestions by rememberUpdatedState(suggestions)
    LaunchedEffect(controller, activeController) {
        controller.observeEdits(committedMentionsState) { position ->
            if (controller.editingEnabled) suggestions.onPositionChanged(position)
        }
    }
    val workflowAnchor = remember(target.key) { mutableStateOf(IntRect.Zero) }
    val workflowOwner = remember(target.key) { Any() }
    val composerBounds = remember(target.key) { ComposerBoundsRef() }
    fun editFromOptions(
        blockId: String?,
        change: (ComposerTextEdit) -> ComposerTextEdit?,
    ): Boolean {
        if (!editingEnabled) return false
        if (blockId == options.value.blockId) {
            val before = inputBeforeOptions?.active ?: return false
            val inserted =
                suggestions.editFromPicker(editingEnabled, latestActiveControllerState.value) {
                    current ->
                    if (before.content == current.content) change(before) else null
                }
            if (!inserted) return false
        } else {
            val owner = blockId?.let(blockHandles::get)?.controller ?: return false
            val current = owner.snapshot() ?: return false
            owner.applyEdit(change(current) ?: return false)
        }
        // A same-title replacement must keep the new caret, too.
        inputBeforeOptions = null
        return true
    }
    val keyboard = LocalSoftwareKeyboardController.current
    // Claim the panel on tap, before a second action can send with the old options.
    fun openOptions(page: ComposerOptionsPage) {
        synchronizeAll()
        val direct = page != ComposerOptionsPage.Options
        // Reopening before focus returns must not replace the original selection with the
        // collapsed one left by clearFocus().
        val pending = options.value.takeIf { it.restoreEditor && it.blockId == activeBlock?.id }
        val current = latestActiveControllerState.value.snapshot()
        val active =
            inputBeforeOptions?.active?.takeIf { pending != null && it.content == current?.content }
                ?: current
        val computers =
            if (direct || model.mentionSource?.chromeProfiles == null) emptyList()
            else
                chromeProfileOccurrences(
                    model.uiState.value.draft(target)?.editorBlocks().orEmpty(),
                    active,
                )
        inputBeforeOptions = ComposerOptionsInput(active, computers)
        suggestions.dismiss(latestActiveInputState.value)
        options.value =
            ComposerOptionsPresentation(
                page,
                restoreEditor = pending != null || anyEditorFocused,
                restoreKeyboard = pending?.restoreKeyboard ?: imeVisible,
                direct = direct,
                blockId = activeBlock?.id,
            )
        // The modal has its own window. Keep keyboard focus on the direct opener underneath.
        if (!direct || anyEditorFocused) focus.clearFocus()
        keyboard?.hide()
    }
    // Read the live input in callbacks. A recording can start between frames.
    var voiceInput by remember(model, target.key) { mutableStateOf<VoiceInput?>(null) }
    val windowInfo = LocalWindowInfo.current
    // Opening the sheet can dismiss the IME and switch to the inline layout.
    val attachmentsOpen = if (state.attachments.isNotEmpty()) rememberSavedBoolean() else null
    fun editorCovered() =
        destinationPicker?.isOpen == true ||
            options.value.page != ComposerOptionsPage.Closed ||
            attachmentsOpen?.value == true ||
            voiceInput?.capture?.holding == true ||
            suggestions.compactWorkflow != null ||
            suggestions.compactMention != null

    var keyboardWasVisible by remember(target.key) { mutableStateOf(false) }
    // Putting the keyboard away ends editing an empty draft, so the surface folds (iOS resigns the
    // field with its keyboard). A sheet, a picker or a recording also hides the keyboard, and hands
    // the editor back when it is done.
    val foldWithKeyboard = rememberUpdatedState {
        anyEditorFocused &&
            !suggestions.isOpen &&
            interactive &&
            resumed &&
            windowInfo.isWindowFocused &&
            inputMode.inputMode == InputMode.Touch &&
            latestActiveInputState.value.text.isEmpty() &&
            !state.hasFeedback &&
            !keepEditorOpen &&
            !editorCovered() &&
            destinationReturnFocus.value == null &&
            uploadedAttachmentReturn.value == null &&
            suggestions.restoreKeyboard == null &&
            attachmentPicker?.active != true &&
            voiceInput?.busy != true
    }
    LaunchedEffect(imeVisible) {
        if (keyboardWasVisible && !imeVisible) {
            if (latestSuggestions.isOpen) latestSuggestions.dismiss(latestActiveInputState.value)
            else if (foldWithKeyboard.value()) focus.clearFocus()
        }
        keyboardWasVisible = imeVisible
    }
    val returnImage = remember(target, draftKey) { mutableStateOf<String?>(null) }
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

    if (conversationHost != null) {
        SideEffect {
            conversationHost.bindEditor(
                activeEditor = ::activeEditor,
                changeModel = {
                    if (editingEnabled && modelControls?.hasPicker == true) {
                        openOptions(ComposerOptionsPage.Model)
                    }
                },
            )
        }
        DisposableEffect(conversationHost) {
            onDispose { conversationHost.bindEditor(null, null) }
        }
    }
    val restoreSendFocus = remember(model, target, draftKey) { mutableStateOf(false) }
    LaunchedEffect(dismissOverlaysToken) {
        if (dismissOverlaysToken > 0) {
            destinationPicker?.dismiss()
            destinationReturnFocus.value = null
            inputBeforeOptions = null
            uploadedAttachmentReturn.value = null
            model.consumeDraftPreviewReturn(target.key, draftKey)
            returnImage.value = null
            input.keyboardRequested = false
            restoreSendFocus.value = false
            attachmentConfirmation = null
            val currentText = latestActiveInputState.value.text
            val resetSelection = TextRange(currentText.length)
            latestSuggestions.resetForDismissOverlays(
                ComposerDraftPosition(currentText, resetSelection),
            )
            latestActiveInputState.value.select(resetSelection)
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
            singleLineDraft = if (shortWindow) current.entry(target).text else null,
        )
        haptics(OkouHaptic.Send)
        focus.clearFocus()
        beforeSend()
        if (submitInPlace == null) editor.send(target, modelControls?.resolveSendPolicy(), skip)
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
    // The tray already represents the outgoing clip until the draft is submitted.
    val sending = voice?.input?.sending
    val clips =
        remember(state.attachments, sending) { state.attachments.visibleVoiceClips(sending) }
    val voiceBusy = voice?.input?.busy == true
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
    val runActive = conversationHost?.runActive == true
    val suggestion =
        conversationHost?.followup?.takeIf {
            !runActive && draftEmpty && editingEnabled && hasDraft && sendAvailable && !voiceBusy
        }
    var followupFocused by remember(editorKey, suggestion) { mutableStateOf(false) }
    val primaryRole =
        if (runActive && draftEmpty) ComposerPrimaryRole.Stop else ComposerPrimaryRole.Send
    fun finishAttachmentConfirmation(request: AttachmentSendConfirmation, confirmed: Boolean) {
        if (attachmentConfirmation !== request) return
        attachmentConfirmation = null
        if (confirmed && send(request.skip)) return
        if (request.restoreKeyboard) input.keyboardRequested = true
        else restoreSendFocus.value = true
    }
    val previewVisit =
        model.draftPreviewVisit?.takeIf {
            it.targetKey == target.key && it.draftKey == draftKey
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
        if (!latestActiveControllerState.value.insertFollowup(prompt)) return false
        latestActiveFocusState.value.requestFocus()
        return true
    }
    fun acceptSuggestion(prompt: String) {
        val host = conversationHost ?: return
        if (host.followup != prompt || host.runActive) return
        if (!editingEnabled || activeEditor() == null || voiceInput?.busy == true) return
        if (input.composition != null || input.text.isNotEmpty()) return
        // The draft can refresh before the field redraws. Use requires the same empty text in both.
        val current = controller.snapshot() ?: return
        if (model.uiState.value.attachments(target).isNotEmpty()) return
        controller.applyEdit(current.content.insertConversationFollowup(prompt))
        editorFocus.requestFocus()
        haptics(OkouHaptic.Selection)
    }
    ComposerFocusEffects(
        model = model,
        target = target,
        draftKey = draftKey,
        hasDraft = hasDraft,
        editingEnabled = editingEnabled,
        observeDraft = submitInPlace == null,
        interactive = interactive,
        input = input,
        editorFocus = editorFocus,
        activeEditorReady = activeEditorReady,
        latestActiveInput = latestActiveInputState,
        latestActiveFocus = latestActiveFocusState,
        hasFeedback = state.hasFeedback,
        editorBlocks = state.editorBlocks,
        focusedBlockId = focusedBlockId,
        blockHandles = blockHandles,
        onLastActiveBlockChanged = { lastActiveBlockId = it },
        dismissOverlaysToken = dismissOverlaysToken,
        uploadedAttachmentReturn = uploadedAttachmentReturn,
        restoreSendFocus = restoreSendFocus,
        sendEnabled = sendEnabled,
        sendFocus = sendFocus,
        returnImage = returnImage,
        attachmentsEmpty = attachments.isEmpty(),
        attachmentOptionsFocus = attachmentOptionsFocus,
        followup = followup,
        insertFollowup = ::insertFollowup,
        onFollowupInserted = onFollowupInserted,
        focusOnOpen = focusOnOpen,
    )
    ComposerPendingEntryEffect(
        pendingEntry = pendingEntry,
        targetKey = target.key,
        draftKey = draftKey,
        hasDraft = hasDraft,
        activeEditorReady = activeEditorReady,
        editingEnabled = editingEnabled,
        workspacePreparing = workspacePreparing,
        dismissOverlaysToken = dismissOverlaysToken,
        dismissChatOptions = dismissChatOptions,
        voiceAvailable = voiceAvailable,
        voiceBusy = voiceBusy,
        voice = voice,
        attachmentPicker = attachmentPicker,
        conversationSnackbar = conversationSnackbar,
        latestActiveFocus = latestActiveFocusState,
        onPendingEntryHandled = onPendingEntryHandled,
    )
    val metrics =
        rememberComposerSurfaceMetrics(
            window = window,
            shortWindow = shortWindow,
            compactForIme = compactForIme,
            horizontalInset = horizontalInset,
            roomAboveIme = roomAboveIme,
            hasText = hasText,
            hasFeedback = state.hasFeedback,
            anyEditorFocused = anyEditorFocused,
            keepEditorOpen = keepEditorOpen || followupFocused,
            hasSuggestionTarget = target.suggestionId != null,
            tray = voice?.input?.tray(),
            sendMotion = sendMotion,
        )
    val wiring =
        ComposerEditorWiring(
            editorKey = editorKey,
            controller = controller,
            mentions = mentions,
            options = options,
            activeBlockId = activeBlock?.id,
            activeEditorReady = activeEditorReady,
            anyEditorFocused = anyEditorFocused,
            activeFocus = activeFocus,
            editorFocus = editorFocus,
            sendFocus = sendFocus,
            attachmentOptionsFocus = attachmentOptionsFocus,
            blockHandles = blockHandles,
            retainedBlockId = retainedBlockId,
            focusedBlockId = focusedBlockId,
            restoreFocusOnResize = restoreFocusOnResize,
            receiveContentActive = receiveContentActive,
            receiveContentListener = receiveContentListener,
            sendMotion = sendMotion,
            workflowAnchor = workflowAnchor,
            workflowOwner = workflowOwner,
            composerBounds = composerBounds,
            workflowOverlay = workflowOverlay,
            synchronizeAll = ::synchronizeAll,
            onFocusedBlockChanged = { id, focused ->
                if (focused) {
                    focusedBlockId = id
                    lastActiveBlockId = id
                } else if (focusedBlockId == id) {
                    suggestions.clearDismissedIfIdle()
                    focusedBlockId = null
                }
            },
            onBlockPositionChanged = { id, position ->
                if (editingEnabled && id == focusedBlockId) {
                    suggestions.onPositionChanged(position)
                }
            },
            onInputFocusChanged = { focused ->
                if (inputFocused && !focused) suggestions.clearDismissedIfIdle()
                inputFocused = focused
            },
            onPreviewKeyEvent = { editorController, event ->
                if (event.nativeKeyEvent.action == android.view.KeyEvent.ACTION_DOWN)
                    SlashCapture.sample?.mark("key:${event.nativeKeyEvent.keyCode}")
                val sample = SlashCapture.sample
                if (
                    sample != null &&
                        event.nativeKeyEvent.action == android.view.KeyEvent.ACTION_DOWN
                ) {
                    sample.composing = { editorController.editor.composition != null }
                    sample.mark(
                        "before:${editingEnabled}:${editorController.editor.composition != null}:${suggestions.isOpen}:${editorController === suggestions.ownerController}",
                    )
                }
                val consumed =
                    suggestions.handleEditorKeyEvent(editingEnabled, editorController, event)
                if (
                    sample != null &&
                        event.nativeKeyEvent.action == android.view.KeyEvent.ACTION_DOWN
                )
                    sample.mark("handled:$consumed")
                consumed
            },
        )
    val controls =
        ComposerCardControls(
            modelControls = modelControls,
            conversationSnackbar = conversationSnackbar,
            onOptionsFeedbackInOverlay = onOptionsFeedbackInOverlay,
            attachmentPicker = attachmentPicker,
            attachmentPreviews = resolvedAttachmentPreviews,
            workspacePreparing = workspacePreparing,
            editingEnabled = editingEnabled,
            dismissOverlaysToken = dismissOverlaysToken,
            dismissChatOptions = dismissChatOptions,
            onChatOptionsDismissed = {
                destinationPicker?.dismiss()
                destinationReturnFocus.value = null
                inputBeforeOptions = null
                onChatOptionsDismissed()
            },
            openOptions = ::openOptions,
            onRestoreEditorAfterOptions = {
                val previous = inputBeforeOptions?.active
                if (
                    previous != null &&
                        previous.content == latestActiveControllerState.value.snapshot()?.content
                ) {
                    latestActiveInputState.value.select(previous.selection)
                }
                inputBeforeOptions = null
            },
            hasText = { hasText },
            draftEmpty = draftEmpty,
            placeholder = placeholder,
            editorDescription = editorDescription,
            voice = voice,
            voiceBusy = voiceBusy,
            micEnabled = micEnabled,
            primaryRole = primaryRole,
            sendEnabled = sendEnabled,
            suggestion =
                suggestion?.let { prompt ->
                    ComposerFollowup(prompt, onFocusChanged = { followupFocused = it }) {
                        acceptSuggestion(prompt)
                    }
                },
            stopping = conversationHost?.stopping == true,
            interactive = interactive,
            imeVisible = imeVisible,
            onPrimaryClick = {
                when (primaryRole) {
                    ComposerPrimaryRole.Stop -> {
                        haptics(OkouHaptic.Stop)
                        conversationHost?.stop()
                    }
                    ComposerPrimaryRole.Send -> send(null, askToSkip = true)
                }
            },
            clearDraft = ::clearDraft,
            computers = inputBeforeOptions?.computers.orEmpty(),
            profileVisit = profileVisit,
            editFromOptions = ::editFromOptions,
        )
    ComposerSurfaceBody(
        model = model,
        inputState = inputState,
        target = target,
        state = state,
        attachments = attachments,
        clips = clips,
        destination = destination,
        hasDestinationPicker = hasDestinationPicker,
        previewVisit = previewVisit,
        attachmentsOpen = attachmentsOpen,
        returnImage = returnImage,
        metrics = metrics,
        wiring = wiring,
        controls = controls,
        modifier = modifier,
    )
    ComposerSuggestionsHost(
        model = model,
        target = target,
        entry = entry,
        suggestions = suggestions,
        activeController = activeController,
        latestActiveController = latestActiveControllerState,
        latestActiveInput = latestActiveInputState,
        latestActiveFocus = latestActiveFocusState,
        activeMentions = activeMentions,
        activeEditorReady = activeEditorReady,
        anyEditorFocused = anyEditorFocused,
        editingEnabled = editingEnabled,
        dismissChatOptions = dismissChatOptions,
        imeVisible = imeVisible,
        appBarHeight = appBarHeight,
        workflowAnchor = workflowAnchor,
        workflowOwner = workflowOwner,
        composerBounds = composerBounds,
        workflowOverlay = workflowOverlay,
        conversationSnackbar = conversationSnackbar,
        onOptionsFeedbackInOverlay = onOptionsFeedbackInOverlay,
    )
    ComposerAttachmentConfirmationDialog(
        request = attachmentConfirmation,
        inputState = inputState,
        target = target,
        sendEnabled = sendEnabled,
        clips = clips,
        onFinish = ::finishAttachmentConfirmation,
    )
    ComposerDraftPreviewModal(
        model = model,
        previewVisit = previewVisit,
        attachments = attachments,
        previews = resolvedAttachmentPreviews,
    )
}

@Composable
private fun rememberComposerSurfaceMetrics(
    window: IntSize,
    shortWindow: Boolean,
    compactForIme: Boolean,
    horizontalInset: Dp,
    roomAboveIme: Boolean,
    hasText: Boolean,
    hasFeedback: Boolean,
    anyEditorFocused: Boolean,
    keepEditorOpen: Boolean,
    hasSuggestionTarget: Boolean,
    tray: VoiceTray?,
    sendMotion: SendMotion?,
): ComposerSurfaceMetrics {
    val compactAttachments = shortWindow || compactForIme
    val wide = supportsWorkspacePanes(window.width, window.height)
    val bottomInset =
        when {
            compactForIme -> 0.dp
            shortWindow -> 8.dp
            wide -> ChatPaneBottomInset
            // iOS: 6 dp under the resting capsule, 8 dp once it is open.
            else -> OkouSpace.six
        }
    val textStyle =
        MaterialTheme.typography.userMessageBody.copy(color = MaterialTheme.colorScheme.onSurface)
    val lineHeight = LocalDensity.current.messageLineHeight(textStyle)
    val textPadding =
        when {
            compactForIme -> 2.dp
            shortWindow -> 8.dp
            else -> 6.dp
        }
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
                hasFeedback ||
                tray == null && (anyEditorFocused || keepEditorOpen || hasSuggestionTarget))
    val surfaceMotion = OkouComposerSurfaceDefaults.motion(surfaceOpen, sendMotion)
    val textAlignment = remember(surfaceMotion) { composerTextAlignment(surfaceMotion.expansion) }
    val trayProgress = rememberComposerSlotProgress(tray != null, "Voice tray")
    val trayGone by remember(trayProgress) { derivedStateOf { trayProgress.value == 0f } }
    val shownTray = retainLivePageContent(tray != null, tray).takeIf { tray != null || !trayGone }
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
        if (canOpen) {
            OkouComposerSurfaceDefaults.OpenTop + OkouComposerSurfaceDefaults.OpenBottom -
                textPadding * 2
        } else 0.dp
    val maximumTextHeight =
        if (shortWindow) minimumTextHeight
        else maxOf(minimumTextHeight, (window.height * 0.3f).dp.coerceIn(48.dp, 160.dp))
    return ComposerSurfaceMetrics(
        windowWidth = window.width,
        shortWindow = shortWindow,
        compactAttachments = compactAttachments,
        compactForIme = compactForIme,
        wide = wide,
        bottomInset = bottomInset,
        horizontalInset = horizontalInset,
        canOpen = canOpen,
        surfaceOpen = surfaceOpen,
        surfaceMotion = surfaceMotion,
        textAlignment = textAlignment,
        textStyle = textStyle,
        lineHeight = lineHeight,
        textPadding = textPadding,
        compactTextHeight = compactTextHeight,
        openTextHeight = openTextHeight,
        minimumTextHeight = minimumTextHeight,
        surfaceChrome = surfaceChrome,
        maximumTextHeight = maximumTextHeight,
        tray = tray,
        shownTray = shownTray,
        trayProgress = { trayProgress.value },
    )
}

@Composable
private fun ComposerSurfaceBody(
    model: ChatComposerModel,
    inputState: State<ComposerState>,
    target: ComposerTarget,
    state: ComposerTargetSlice,
    attachments: List<DraftChatAttachment>,
    clips: List<DraftChatAttachment>,
    destination: ComposerDestination?,
    hasDestinationPicker: Boolean,
    previewVisit: ChatDraftPreviewVisit?,
    attachmentsOpen: MutableState<Boolean>?,
    returnImage: MutableState<String?>,
    metrics: ComposerSurfaceMetrics,
    wiring: ComposerEditorWiring,
    controls: ComposerCardControls,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .imePadding()
            .padding(
                start = metrics.horizontalInset,
                top = ChatComposerTopInset,
                end = metrics.horizontalInset,
            )
            .composerBottomGap(
                metrics.surfaceMotion.expansion,
                compact = metrics.bottomInset,
                open = if (metrics.canOpen && !metrics.wide) OkouSpace.sm else metrics.bottomInset,
            )
            .then(if (controls.voice?.input?.capture != null) Modifier.keepScreenOn() else Modifier)
            .testTag("chat_composer"),
    ) {
        // New Chat floats the destination above the card. Keep its touch target inside
        // the space below the app bar, including while the chip is animating out.
        val headroom =
            if (hasDestinationPicker) {
                composerDestinationHeadroom(interactive = true) - ChatComposerTopInset
            } else 0.dp
        val viewport =
            (maxHeight - headroom).coerceAtLeast(
                minOf(maxHeight, metrics.minimumTextHeight + metrics.surfaceChrome),
            )
        val voiceNotice = controls.voice?.input.noticeFor(clips)
        val noticeShown = voiceNotice != null
        val rows =
            (if (noticeShown) NoticeRowHeight else 0.dp) +
                (if (clips.isNotEmpty()) VoiceRowHeight else 0.dp) +
                (if (attachments.isNotEmpty()) AttachmentRowHeight else 0.dp)
        val contentSpace = viewport - metrics.surfaceChrome
        val visualization = state.visualization
        val visualizationEnabled =
            controls.editingEnabled && !controls.workspacePreparing && state.canEditVisualization
        // Without room for its row the choice stays in Chat options, which + announces.
        val showVisualization =
            visualization != null &&
                contentSpace >=
                    metrics.minimumTextHeight +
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
                (metrics.compactAttachments ||
                    !dedicatedEditor && textSpace - metrics.minimumTextHeight < rows)
        val editorSpace = if (showAttachmentCount) textSpace else textSpace - rows
        val availableTextHeight =
            minOf(metrics.maximumTextHeight, editorSpace).coerceAtLeast(metrics.minimumTextHeight)
        ComposerScroll(
            destination,
            viewport,
            surfaceOpen = metrics.surfaceOpen,
            keepEditorAnchored = {
                wiring.anyEditorFocused && textSpace >= metrics.minimumTextHeight
            },
        ) {
            Column(Modifier.fillMaxWidth()) {
                LaunchedEffect(controls.dismissOverlaysToken) {
                    if (controls.dismissOverlaysToken > 0) attachmentsOpen?.value = false
                }
                ComposerDraftAttachmentsSection(
                    model = model,
                    inputState = inputState,
                    target = target,
                    draftKey = state.draftKey,
                    attachments = attachments,
                    clips = clips,
                    voiceNotice = voiceNotice,
                    visualization = visualization,
                    showVisualization = showVisualization,
                    visualizationEnabled = visualizationEnabled,
                    showAttachmentCount = showAttachmentCount,
                    attachmentsOpen = attachmentsOpen,
                    previewVisit = previewVisit,
                    anyEditorFocused = wiring.anyEditorFocused,
                    returnImage = returnImage,
                    controls = controls,
                )
                ComposerInputCard(
                    model = model,
                    target = target,
                    state = state,
                    clipsEmpty = clips.isEmpty(),
                    visualization = visualization,
                    visualizationEnabled = visualizationEnabled,
                    dedicatedEditor = dedicatedEditor,
                    availableTextHeight = availableTextHeight,
                    editorSpace = editorSpace,
                    headroom = headroom,
                    showAttachmentCount = showAttachmentCount,
                    attachmentsOpen = attachmentsOpen,
                    metrics = metrics,
                    wiring = wiring,
                    controls = controls,
                )
            }
        }
    }
}

@Composable
private fun ComposerDraftAttachmentsSection(
    model: ChatComposerModel,
    inputState: State<ComposerState>,
    target: ComposerTarget,
    draftKey: String,
    attachments: List<DraftChatAttachment>,
    clips: List<DraftChatAttachment>,
    voiceNotice: Int?,
    visualization: VisualizationSelection?,
    showVisualization: Boolean,
    visualizationEnabled: Boolean,
    showAttachmentCount: Boolean,
    attachmentsOpen: MutableState<Boolean>?,
    previewVisit: ChatDraftPreviewVisit?,
    anyEditorFocused: Boolean,
    returnImage: MutableState<String?>,
    controls: ComposerCardControls,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val voiceInput = controls.voice?.input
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
            val restoreImageKeyboard = anyEditorFocused && controls.imeVisible
            ChatDraftAttachments(
                model,
                attachments,
                progress,
                reselect = {
                    if (controls.editingEnabled) {
                        val resolvedType = it.resolvedContentType()
                        controls.attachmentPicker?.pick(
                            resolvedType.isAttachmentImage || resolvedType.isAttachmentVideo,
                            draftKey,
                            target.key,
                            it.key,
                        )
                    }
                },
                previews = controls.attachmentPreviews,
                openLocalPreview =
                    controls.attachmentPreviews?.let { previews ->
                        { previewTarget ->
                            if (restoreImageKeyboard) keyboard?.hide()
                            model.showDraftPreview(
                                ChatDraftPreviewVisit(
                                    composerTarget = target,
                                    targetKey = target.key,
                                    draftKey = draftKey,
                                    target = previewTarget,
                                    restoreKeyboard = restoreImageKeyboard,
                                    inModal = !previews.hostDraftPreviewInRoute,
                                ),
                            )
                        }
                    },
                restoreImage = returnImage.value,
                onImageFocusRestored = { returnImage.value = null },
                editAvailable = controls.editingEnabled,
                dismissToken = controls.dismissOverlaysToken,
                source = target.key,
            )
        }
    }
    val sheetOpen = attachmentsOpen?.value == true && previewVisit == null
    val inline = !sheetOpen && !showAttachmentCount
    VoiceNotice(voiceInput, voiceNotice)
    ComposerSlot(clips.takeIf { inline && it.isNotEmpty() }) { shown ->
        VoiceDrafts(voiceInput, model, shown, controls.editingEnabled, target.key)
    }
    ComposerSlot(Unit.takeIf { inline && attachments.isNotEmpty() }) { attachmentContent() }
    ComposerSlot(visualization.takeIf { showVisualization }) { shown ->
        VisualizationSummary(
            selection = shown,
            enabled = visualizationEnabled,
            edit = { controls.openOptions(ComposerOptionsPage.Visualization) },
            clear = { model.editVisualization(target) { VisualizationSelection() } },
        )
    }
    if (sheetOpen) {
        ChatDraftAttachmentsSheet(dismiss = { attachmentsOpen.value = false }) {
            VoiceDrafts(voiceInput, model, clips, controls.editingEnabled, target.key)
            if (attachments.isNotEmpty()) attachmentContent()
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ComposerInputCard(
    model: ChatComposerModel,
    target: ComposerTarget,
    state: ComposerTargetSlice,
    clipsEmpty: Boolean,
    visualization: VisualizationSelection?,
    visualizationEnabled: Boolean,
    dedicatedEditor: Boolean,
    availableTextHeight: Dp,
    editorSpace: Dp,
    headroom: Dp,
    showAttachmentCount: Boolean,
    attachmentsOpen: MutableState<Boolean>?,
    metrics: ComposerSurfaceMetrics,
    wiring: ComposerEditorWiring,
    controls: ComposerCardControls,
) {
    val okouColors = LocalOkouColors.current
    val headroomPx = with(LocalDensity.current) { headroom.roundToPx() }
    // Without an open toolbar the model joins the capsule, where a wide window has room.
    val modelInCapsule = !metrics.canOpen && metrics.windowWidth >= ModelInCapsuleMinimumWidth
    val modelButton: (@Composable () -> Unit)? =
        // A workspace still loading keeps the mark's place.
        if (controls.modelControls?.visible != true && !controls.workspacePreparing) null
        else {
            {
                ComposerModelButton(
                    controls.modelControls?.mark ?: ComposerModelMark.Default,
                    label = controls.modelControls?.label.orEmpty(),
                    onClick = { controls.openOptions(ComposerOptionsPage.Model) },
                    enabled =
                        controls.modelControls?.opens == true &&
                            controls.editingEnabled &&
                            !controls.workspacePreparing &&
                            !controls.voiceBusy,
                    needsAttention = controls.modelControls?.needsAttention == true,
                )
            }
        }
    val trailingActions: @Composable () -> Unit = {
        ComposerCardTrailingActions(
            modelInCapsule = modelInCapsule,
            modelButton = modelButton,
            controls = controls,
            sendFocus = wiring.sendFocus,
            composerSize = {
                IntSize(
                    wiring.workflowAnchor.value.width,
                    wiring.workflowAnchor.value.height + headroomPx,
                )
            },
        )
    }
    val leadingActions: @Composable () -> Unit = {
        ComposerCardLeadingActions(
            model = model,
            target = target,
            state = state,
            visualization = visualization,
            visualizationEnabled = visualizationEnabled,
            showModelRow = !metrics.canOpen && !modelInCapsule,
            showAttachmentCount = showAttachmentCount,
            attachmentsOpen = attachmentsOpen,
            wiring = wiring,
            controls = controls,
        )
    }
    val trayBar: (@Composable () -> Unit)? =
        metrics.shownTray?.let { shown ->
            {
                ComposerVoiceTray(
                    shown,
                    onDiscard = { controls.voice?.input?.capture?.discard() },
                    onSend = { controls.voice?.input?.capture?.finish(VoiceAction.Send) },
                    onSaveDraft = { controls.voice?.input?.capture?.finish(VoiceAction.Draft) },
                    enabled = metrics.tray != null && controls.interactive,
                )
            }
        }
    Box(
        Modifier.fillMaxWidth()
            .onGloballyPositioned {
                wiring.sendMotion?.placeComposerCard(it)
                val position = it.positionInWindow()
                val x = position.x.roundToInt()
                val y = position.y.roundToInt()
                wiring.workflowAnchor.value = IntRect(x, y, x + it.size.width, y + it.size.height)
                if (wiring.workflowOverlay != null) {
                    val bounds = it.boundsInRoot()
                    wiring.composerBounds.bounds = bounds
                    wiring.workflowOverlay.updateComposerBounds(wiring.workflowOwner, bounds)
                }
            }
            .testTag("chat_input_card")
            // The iOS composer surface: a capsule at one line, 28 dp corners open.
            .okouComposerSurface(
                expansion = metrics.surfaceMotion.expansion,
                fill = okouColors.composerFill,
            ),
    ) {
        if (state.hasFeedback) {
            val feedbackCap = if (metrics.shortWindow || metrics.compactForIme) 140.dp else 280.dp
            val maxFeedbackHeight =
                minOf(feedbackCap, (editorSpace - 48.dp).coerceAtLeast(metrics.minimumTextHeight))
            OkouComposerSurfaceLayout(
                // Quoted passages always stand above a full toolbar row.
                expansion = { 1f },
                open = true,
                modifier = Modifier.fillMaxWidth(),
                motion = metrics.surfaceMotion,
                openTop = 0.dp,
                openBottom = FeedbackToolbarHeight,
                contentInset = 0.dp,
                leading = leadingActions,
                trailing = trailingActions,
                trailingOpen = modelButton.takeUnless { modelInCapsule },
                bottomBar = trayBar,
                bottomBarProgress = metrics.trayProgress,
            ) {
                ChatComposerFeedbackBlocks(
                    blocks = state.editorBlocks,
                    model = model,
                    target = target,
                    editorKey = wiring.editorKey,
                    blockHandles = wiring.blockHandles,
                    retainedBlockId = wiring.retainedBlockId,
                    onBlockFocusChanged = wiring.onFocusedBlockChanged,
                    onBlockPositionChanged = wiring.onBlockPositionChanged,
                    onRemoveFeedback = { blockId ->
                        wiring.synchronizeAll()
                        model.removeFeedback(target, blockId, wiring.focusedBlockId)
                    },
                    editingEnabled = controls.editingEnabled,
                    textStyle = metrics.textStyle,
                    lineHeight = metrics.lineHeight,
                    maxHeight = maxFeedbackHeight,
                    gapPlaceholder = controls.placeholder,
                    editorDescription = controls.editorDescription,
                    receiveContentActive = wiring.receiveContentActive,
                    receiveContentListener = wiring.receiveContentListener,
                    onPreviewKeyEvent = wiring.onPreviewKeyEvent,
                )
            }
        } else {
            val followup = controls.suggestion.takeIf { metrics.canOpen }
            val bottom =
                if (followup != null) {
                    // The last line includes the button's touch target down to the toolbar gap.
                    OkouComposerSurfaceDefaults.openToolbarInset +
                        OkouControl.minimumTarget +
                        OkouSpace.xs
                } else OkouComposerSurfaceDefaults.OpenBottom
            OkouComposerSurfaceLayout(
                expansion = metrics.surfaceMotion.expansion,
                open = metrics.surfaceOpen,
                modifier = Modifier.fillMaxWidth(),
                motion = metrics.surfaceMotion,
                // The editor pads its own text.
                openTop = OkouComposerSurfaceDefaults.OpenTop - metrics.textPadding,
                openBottom = bottom - metrics.textPadding,
                compactContentHeight = metrics.compactTextHeight,
                openContentHeight = metrics.openTextHeight,
                draftLineHeight = { if (controls.hasText()) metrics.lineHeight else null },
                leading = leadingActions,
                trailing = trailingActions,
                trailingOpen = modelButton.takeUnless { modelInCapsule },
                bottomBar = trayBar,
                bottomBarProgress = metrics.trayProgress,
                hidesContent = !metrics.surfaceOpen || !controls.hasText(),
                followup =
                    followup?.let { suggestion ->
                        { presentation ->
                            ComposerFollowupHint(
                                suggestion = suggestion,
                                style = metrics.textStyle,
                                presentation = presentation,
                                expansion = metrics.surfaceMotion.expansion,
                                modifier =
                                    Modifier.heightIn(
                                            max = availableTextHeight - metrics.textPadding * 2,
                                        )
                                        .sendHint(wiring.sendMotion),
                            )
                        }
                    },
            ) {
                // Scroll state saved by Compose belongs to this orientation.
                key(metrics.shortWindow) {
                    ComposerReferenceField(
                        editorKey = wiring.editorKey,
                        controller = wiring.controller,
                        mentions = wiring.mentions,
                        placeholder =
                            if (followup != null) null
                            else controls.suggestion?.prompt ?: controls.placeholder,
                        textPadding = metrics.textPadding,
                        modifier =
                            Modifier.fillMaxWidth()
                                .heightIn(max = availableTextHeight)
                                .focusRequester(wiring.editorFocus)
                                .onFocusChanged { wiring.onInputFocusChanged(it.isFocused) }
                                .onPreviewKeyEvent { event ->
                                    wiring.onPreviewKeyEvent(wiring.controller, event)
                                }
                                .then(
                                    if (wiring.receiveContentActive) {
                                        Modifier.contentReceiver(wiring.receiveContentListener)
                                    } else {
                                        Modifier
                                    },
                                )
                                .drawWithContent {
                                    drawContent()
                                    SlashCapture.sample?.text(wiring.controller.editor.text)
                                }
                                .testTag("message_input")
                                .semantics { contentDescription = controls.editorDescription },
                        enabled = controls.editingEnabled,
                        textStyle = metrics.textStyle,
                        lineLimits =
                            when {
                                metrics.shortWindow -> TextFieldLineLimits.SingleLine
                                !(dedicatedEditor && clipsEmpty) ->
                                    TextFieldLineLimits.MultiLine(
                                        // Up to six lines, then it scrolls (iOS).
                                        maxHeightInLines =
                                            ((availableTextHeight - metrics.textPadding * 2) /
                                                    metrics.lineHeight)
                                                .toInt()
                                                .coerceIn(1, ComposerMaximumLines),
                                    )
                                else -> TextFieldLineLimits.MultiLine()
                            },
                        endPadding = 0.dp,
                        alignment = metrics.textAlignment,
                        placeholderModifier = Modifier.sendHint(wiring.sendMotion),
                        editorModifier = { scroll ->
                            Modifier.sendSource(
                                wiring.sendMotion,
                                wiring.controller.editor.externalRevision,
                                scroll,
                            ) {
                                wiring.controller.textLayout()
                            }
                        },
                    )
                    if (wiring.restoreFocusOnResize) {
                        LaunchedWhenInteractive(wiring.editorFocus) {
                            wiring.editorFocus.requestFocus()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ComposerCardLeadingActions(
    model: ChatComposerModel,
    target: ComposerTarget,
    state: ComposerTargetSlice,
    visualization: VisualizationSelection?,
    visualizationEnabled: Boolean,
    showModelRow: Boolean,
    showAttachmentCount: Boolean,
    attachmentsOpen: MutableState<Boolean>?,
    wiring: ComposerEditorWiring,
    controls: ComposerCardControls,
) {
    val feedbackScope = rememberCoroutineScope()
    val cameraUnavailable = stringResource(R.string.chat_attachment_camera_unavailable)
    Row(verticalAlignment = Alignment.CenterVertically) {
        ChatConnectorOptionsButton(
            model,
            state.hasDraft,
            target,
            wiring.options,
            wiring.activeBlockId,
            wiring.activeFocus,
            visualization = visualization,
            visualizationEnabled = visualizationEnabled,
            modelControls = controls.modelControls,
            conversationSnackbar = controls.conversationSnackbar,
            onOptionsFeedbackInOverlay = controls.onOptionsFeedbackInOverlay,
            buttonFocus = wiring.attachmentOptionsFocus,
            workspacePreparing = controls.workspacePreparing,
            editingEnabled = controls.editingEnabled,
            dismissOptionsToken = controls.dismissOverlaysToken,
            dismissChatOptions = controls.dismissChatOptions,
            onChatOptionsDismissed = controls.onChatOptionsDismissed,
            onOpen = { controls.openOptions(ComposerOptionsPage.Options) },
            onRestoreEditor = controls.onRestoreEditorAfterOptions,
            attachmentPickerActive = controls.attachmentPicker?.active == true,
            clearDraft =
                if (!controls.draftEmpty && controls.editingEnabled) controls.clearDraft else null,
            showModelRow = showModelRow,
            templateEnabled =
                wiring.activeEditorReady && !controls.workspacePreparing && state.canInsertTemplate,
            occurrences = controls.computers,
            profileVisit = controls.profileVisit,
            editFromOptions = controls.editFromOptions,
            pickAttachment =
                controls.attachmentPicker?.let { picker ->
                    { photos ->
                        if (controls.editingEnabled) {
                            picker.pick(photos, state.draftKey, target.key, null)
                        }
                    }
                },
            takePhoto =
                controls.attachmentPicker
                    ?.takeIf { it.canTakePhoto }
                    ?.let { picker ->
                        {
                            if (controls.editingEnabled) {
                                picker.takePhoto(state.draftKey, target.key) {
                                    controls.conversationSnackbar?.let { snackbar ->
                                        feedbackScope.launch {
                                            snackbar.showFeedbackFailure(cameraUnavailable)
                                        }
                                    }
                                }
                            }
                        }
                    },
        )
        if (showAttachmentCount && attachmentsOpen != null) {
            ChatDraftAttachmentCount(state.attachments) { attachmentsOpen.value = true }
        }
        if (state.feedbackCount > 1) {
            Text(
                text =
                    pluralStringResource(
                        R.plurals.composer_quote_count,
                        state.feedbackCount,
                        state.feedbackCount,
                    ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier =
                    Modifier.padding(horizontal = OkouSpace.sm).testTag("composer_quote_count"),
            )
        }
    }
}

@Composable
private fun ComposerCardTrailingActions(
    modelInCapsule: Boolean,
    modelButton: (@Composable () -> Unit)?,
    controls: ComposerCardControls,
    sendFocus: FocusRequester,
    composerSize: () -> IntSize,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (modelInCapsule) modelButton?.invoke()
        val voice = controls.voice
        if (voice != null) {
            ComposerMicButton(
                capture = { voice.input.capture },
                request = voice.request,
                enabled = controls.micEnabled,
                composerSize = composerSize,
            )
        }
        ComposerPrimaryButton(
            role = controls.primaryRole,
            enabled =
                when (controls.primaryRole) {
                    ComposerPrimaryRole.Send -> controls.sendEnabled && controls.suggestion == null
                    ComposerPrimaryRole.Stop -> !controls.stopping
                },
            busy = controls.primaryRole == ComposerPrimaryRole.Stop && controls.stopping,
            modifier = Modifier.focusRequester(sendFocus),
            onClick = controls.onPrimaryClick,
        )
    }
}

data class ComposerTargetSlice(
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
fun rememberComposerTargetSlice(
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

val ChatComposerTopInset = 4.dp
/** The window height that must show above the keyboard for the composer surface to open. */
private val OpenSurfaceMinimumVisibleHeight = 360.dp
/** The editor grows to six lines, then scrolls (iOS `ChatComposerTextInput`). */
private const val ComposerMaximumLines = 6

/** Heights the rows above the card take from a crowded window, gap included. */
private val NoticeRowHeight = 52.dp
private val VoiceRowHeight = 44.dp
private val AttachmentRowHeight = 44.dp
private val VisualizationRowHeight = 44.dp
/** The toolbar row under quoted passages: a target, its inset, and 6 dp above. */
private val FeedbackToolbarHeight =
    OkouControl.minimumTarget + OkouComposerSurfaceDefaults.openToolbarInset + OkouSpace.six
private const val ModelInCapsuleMinimumWidth = 480

/** The iOS page inset (24) is the composer's edge too, so it lines up with the transcript. */
fun composerHorizontalInset(window: IntSize) =
    when {
        isShortWindowHeight(window.height) -> 12.dp
        else -> OkouControl.pageInsetWide
    }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ComposerScroll(
    destination: ComposerDestination?,
    viewport: Dp,
    surfaceOpen: Boolean,
    keepEditorAnchored: () -> Boolean,
    content: @Composable () -> Unit,
) {
    val scroll = rememberScrollState()
    LaunchedEffect(surfaceOpen) {
        // With reverseScrolling, scroll.value measures upward from the bottom of the card. When
        // the open surface folds to its compact capsule, an offset sized for the open card can
        // leave the compact editor scrolled below the viewport.
        if (!surfaceOpen && scroll.value > 0) scroll.scrollTo(0)
    }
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
