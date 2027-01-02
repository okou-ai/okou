package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.feature.composer.R
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.retainSearchResultsWhileComposing
import ai.okou.android.state.JournalEditor
import ai.okou.android.workflowLabel
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect

internal class ComposerBoundsRef {
    var bounds: Rect = Rect.Zero
}

internal data class CompactSuggestionVisit<T>(
    val token: T,
    val draft: ComposerDraftPosition,
    val keyboardVisible: Boolean,
)

private data class ActiveSuggestionTokens(
    val mention: MentionToken? = null,
    val workflow: WorkflowToken? = null,
) {
    companion object {
        val None = ActiveSuggestionTokens()
    }
}

@Stable
internal class ComposerSuggestionsState(val ownerController: ComposerTextController) {
    var compactWorkflow by mutableStateOf<CompactSuggestionVisit<WorkflowToken>?>(null)
    var compactMention by mutableStateOf<CompactSuggestionVisit<MentionToken>?>(null)
    var restoreKeyboard by mutableStateOf<Boolean?>(null)
    var dismissedInput by mutableStateOf<ComposerDraftPosition?>(null)
    var isOpen: Boolean = false
    var keyEventHandler: (KeyEvent) -> Boolean = { false }

    val visit: CompactSuggestionVisit<*>?
        get() = compactWorkflow ?: compactMention

    val hasPendingOverlayOrRestore: Boolean
        get() = compactWorkflow != null || compactMention != null || restoreKeyboard != null

    fun dismiss(latestActiveInput: JournalEditor) {
        dismissedInput = latestActiveInput.draftPosition()
    }

    fun clearDismissedIfIdle() {
        if (!hasPendingOverlayOrRestore) dismissedInput = null
    }

    fun onPositionChanged(position: ComposerDraftPosition) {
        if (dismissedInput != null && position != dismissedInput) {
            dismissedInput = null
        }
    }

    fun resetForDismissOverlays(resetPosition: ComposerDraftPosition) {
        compactWorkflow = null
        compactMention = null
        restoreKeyboard = null
        dismissedInput = resetPosition
    }

    fun editFromPicker(
        editingEnabled: Boolean,
        latestActiveController: ComposerTextController,
        change: (ComposerTextEdit) -> ComposerTextEdit?,
    ): Boolean {
        if (!editingEnabled || ownerController !== latestActiveController) return false
        val activeVisit = visit
        if (activeVisit != null && activeVisit.draft != ownerController.editor.draftPosition()) {
            return false
        }
        val current = ownerController.snapshot() ?: return false
        ownerController.applyEdit(change(current) ?: return false)
        dismissedInput = ownerController.editor.draftPosition()
        return true
    }

    fun handleEditorKeyEvent(
        editingEnabled: Boolean,
        editorController: ComposerTextController,
        event: KeyEvent,
    ): Boolean {
        if (
            !editingEnabled ||
                editorController.editor.composition != null ||
                event.type != KeyEventType.KeyDown
        ) {
            return false
        }
        if (editorController.handleMentionArrow(event)) return true
        if (!isOpen || editorController !== ownerController) return false
        return keyEventHandler(event)
    }
}

@Composable
internal fun ComposerSuggestionsHost(
    model: ChatComposerModel,
    target: ComposerTarget,
    entry: ComposerEntry,
    suggestions: ComposerSuggestionsState,
    activeController: ComposerTextController,
    latestActiveController: State<ComposerTextController>,
    latestActiveInput: State<JournalEditor>,
    latestActiveFocus: State<FocusRequester>,
    activeMentions: List<ComposerInlineMention>,
    activeEditorReady: Boolean,
    anyEditorFocused: Boolean,
    editingEnabled: Boolean,
    dismissChatOptions: Boolean,
    imeVisible: Boolean,
    appBarHeight: Dp,
    workflowAnchor: State<IntRect>,
    workflowOwner: Any,
    composerBounds: ComposerBoundsRef,
    workflowOverlay: ComposerWorkflowOverlay?,
    conversationSnackbar: SnackbarHostState?,
    onOptionsFeedbackInOverlay: (Boolean) -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val inputMode = LocalInputModeManager.current
    val resumed = rememberDestinationResumed()
    val latestEditingEnabled by rememberUpdatedState(editingEnabled)
    val latestActiveMentions by rememberUpdatedState(activeMentions)
    val workflowCatalog = SlashCapture.catalog ?: model.workflowCatalog
    val workflowVisit = suggestions.compactWorkflow
    val mentionVisit = suggestions.compactMention
    val visit = suggestions.visit
    val canSuggest =
        editingEnabled &&
            activeEditorReady &&
            (anyEditorFocused || visit != null) &&
            !dismissChatOptions
    val activeInput = activeController.editor
    val hasMentionSource = model.mentionSource != null
    val hasWorkflowCatalog = workflowCatalog != null
    val tokens by
        remember(activeController, canSuggest, hasMentionSource, hasWorkflowCatalog) {
            derivedStateOf {
                if (!canSuggest) ActiveSuggestionTokens.None
                else {
                    val liveMentions = activeController.liveMentions(latestActiveMentions)
                    val mention =
                        if (hasMentionSource) activeInput.state.activeMentionToken(liveMentions)
                        else null
                    val workflow =
                        if (hasWorkflowCatalog && mention == null) {
                            activeInput.state.activeWorkflowToken(liveMentions)
                        } else null
                    ActiveSuggestionTokens(mention, workflow)
                }
            }
        }
    val mentionToken = tokens.mention
    val liveWorkflowToken = tokens.workflow
    val workflowToken =
        if (canSuggest && hasWorkflowCatalog && mentionToken == null)
            key(activeController) {
                val composing by remember { derivedStateOf { activeInput.composition != null } }
                retainSearchResultsWhileComposing(
                    liveWorkflowToken.takeUnless { composing },
                    composing,
                )
            }
        else null
    val suggestionDismissed by
        remember(activeController, suggestions, mentionToken, workflowToken) {
            derivedStateOf {
                val dismissed = suggestions.dismissedInput
                if (dismissed == null || (mentionToken == null && workflowToken == null)) false
                else activeInput.draftPosition() == dismissed
            }
        }
    val workflowQuery = workflowToken?.query.orEmpty()
    val workflowStart = workflowToken?.takeUnless { suggestionDismissed }?.range?.start
    val skills = workflowStart?.let {
        SlashCapture.skills ?: rememberComposerSkills(model, activeController, entry, it)
    }
    val suggestionsAvailable =
        !suggestionDismissed && visit == null && conversationSnackbar?.currentSnackbarData == null
    val workflowPresentation =
        if (workflowToken == null || !suggestionsAvailable) null
        else
            remember(workflowCatalog, activeController, workflowToken, skills?.project) {
                WorkflowSuggestionPresentation(workflowQuery)
            }
    // A keyboard can mark an already committed word to show suggestions without editing it.
    val pendingInput = liveWorkflowToken != workflowToken
    val workflowState =
        if (workflowPresentation != null && workflowCatalog != null) {
            workflowCatalog.collectWorkflowStateWithLifecycle()
        } else null
    val displayed =
        remember(workflowPresentation, workflowState, skills, pendingInput) {
            if (workflowPresentation != null && workflowState != null) {
                SlashCapture.measure("rank") {
                    workflowPresentation.display(workflowState, skills?.state, pendingInput)
                }
            } else null
        }
    val workflowCandidates = displayed?.candidates ?: WorkflowCandidates()
    val workflowHeight =
        if (workflowToken != null) {
            workflowPanelHeight(
                workflowAnchor.value,
                appBarHeight,
                workflowCandidates.recent.isNotEmpty(),
            )
        } else null
    val mentionHeight =
        if (mentionToken != null) mentionPanelHeight(workflowAnchor.value, appBarHeight) else null
    val workflowOpen = suggestionsAvailable && workflowToken != null && workflowHeight != null
    if (workflowPresentation != null && displayed != null)
        SideEffect { workflowPresentation.commit(displayed, visible = workflowOpen && resumed) }
    val workflowPosition = rememberLazyListState()
    // A source can lose access while the highlighted choice from the other source stays valid.
    var highlightedSlash by
        remember(workflowOpen, workflowPresentation) {
            mutableStateOf<SlashMatch?>(null)
        }
    val highlightedId = highlightedSlash?.takeIf { it in workflowCandidates.rows }?.id
    if (highlightedId == null && highlightedSlash != null) SideEffect { highlightedSlash = null }
    LaunchedEffect(workflowOpen, workflowPresentation) {
        if (workflowOpen) workflowPosition.requestScrollToItem(0)
    }
    val mentionOpen = suggestionsAvailable && mentionToken != null && mentionHeight != null
    val suggestionOpen = workflowOpen || mentionOpen
    val compactToken = workflowToken.takeIf {
        suggestionsAvailable &&
            workflowHeight == null &&
            workflowAnchor.value.width > 0 &&
            activeInput.composition == null
    }
    val compactMentionToken = mentionToken.takeIf {
        suggestionsAvailable &&
            mentionHeight == null &&
            workflowAnchor.value.width > 0 &&
            activeInput.composition == null
    }
    LaunchedEffect(activeController, compactToken, compactMentionToken) {
        if (compactToken == null && compactMentionToken == null) return@LaunchedEffect
        val current = activeController.snapshot() ?: return@LaunchedEffect
        val position = activeInput.draftPosition()
        if (activeInput.composition != null || position == suggestions.dismissedInput) {
            return@LaunchedEffect
        }
        if (compactToken != null && current.workflowToken() == compactToken) {
            suggestions.compactWorkflow = CompactSuggestionVisit(compactToken, position, imeVisible)
        }
        if (compactMentionToken != null && current.mentionToken() == compactMentionToken) {
            suggestions.compactMention =
                CompactSuggestionVisit(compactMentionToken, position, imeVisible)
        }
    }
    LaunchedWhenInteractive(suggestions.restoreKeyboard) {
        val wasVisible = suggestions.restoreKeyboard ?: return@LaunchedWhenInteractive
        if (latestEditingEnabled && latestActiveFocus.value.requestFocus() && wasVisible) {
            keyboard?.show()
        }
        suggestions.restoreKeyboard = null
    }
    LaunchedEffect(editingEnabled) {
        if (!editingEnabled) {
            suggestions.dismissedInput = latestActiveInput.value.draftPosition()
            suggestions.compactWorkflow = null
            suggestions.compactMention = null
            suggestions.restoreKeyboard = null
        }
    }
    fun dismissSuggestions() {
        suggestions.dismiss(latestActiveInput.value)
    }
    if (resumed && suggestionOpen && workflowOverlay != null) {
        DisposableEffect(workflowOverlay, workflowOwner) {
            workflowOverlay.register(workflowOwner, composerBounds.bounds, ::dismissSuggestions)
            onDispose { workflowOverlay.unregister(workflowOwner) }
        }
    }
    fun chooseWorkflow(item: ComposerWorkflowChoice, token: WorkflowToken?) {
        suggestions.editFromPicker(latestEditingEnabled, latestActiveController.value) { current ->
            if (token != null && current.workflowToken() != token) return@editFromPicker null
            if (
                !model.isWorkspaceAuthorized() ||
                    workflowCatalog?.current()?.snapshot?.matches(item) != true
            ) {
                dismissSuggestions()
                return@editFromPicker null
            }
            current.insertWorkflow(item.name, token)
        }
    }
    fun chooseSlash(match: SlashMatch, token: WorkflowToken) {
        // Dismissal can precede the frame that removes the row and keyboard handler.
        SlashCapture.sample?.mark("choose:$suggestionDismissed")
        if (suggestionDismissed) return
        when (match) {
            is WorkflowMatch ->
                SlashCapture.measure("accept") { chooseWorkflow(match.workflow, token) }
            is SkillMatch ->
                suggestions.editFromPicker(latestEditingEnabled, latestActiveController.value) {
                    current ->
                    val skill = match.target
                    val project = skills?.project ?: return@editFromPicker null
                    if (
                        current.workflowToken() != token ||
                            project != model.currentSkillWorkspace(target) ||
                            model.skillCatalog?.contains(project, skill) != true
                    )
                        return@editFromPicker null
                    current.content.insertSkill(token, skill)
                }
        }
    }
    fun chooseMention(item: ComposerMentionTarget, token: MentionToken) {
        suggestions.editFromPicker(latestEditingEnabled, latestActiveController.value) { current ->
            if (current.mentionToken() != token) null
            else current.content.insertMention(token, item)
        }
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
            SlashCapture.sample?.mark("touch")
            highlightedSlash = null
            highlightedMention = null
        }
    }
    LaunchedWhileInteractive(target.key, workflowStart, workflowCatalog) {
        if (workflowStart != null && model.isWorkspaceAuthorized()) {
            workflowCatalog?.showSuggestions(target.threadId)
        }
    }
    LaunchedEffect(mentionOpen, mentionQuery) { mentionPosition?.requestScrollToItem(0) }
    LiveDestinationBackHandler(
        enabled = suggestionOpen && !imeVisible,
        onBack = ::dismissSuggestions,
    )
    SlashCapture.sample?.mark(
        "host:$suggestionOpen:${workflowToken?.query}:${highlightedId != null}:${activeInput.composition != null}:${inputMode.inputMode}",
    )
    suggestions.isOpen = suggestionOpen
    suggestions.keyEventHandler = { event ->
        handleSuggestionKeyEvent(
            event = event,
            mentionOpen = mentionOpen,
            mentionPosition = mentionPosition,
            mentionChoices = mentionChoices,
            mentionCandidates = mentionCandidates,
            mentionToken = mentionToken,
            activeMention = ::activeMention,
            onHighlightMention = { highlightedMention = it },
            onChooseMention = ::chooseMention,
            workflowCandidates = workflowCandidates,
            workflowPosition = workflowPosition,
            workflowToken = workflowToken,
            highlightedSlash = highlightedSlash,
            onHighlightSlash = { highlightedSlash = it },
            onChooseSlash = ::chooseSlash,
            onDismiss = ::dismissSuggestions,
        )
    }
    val activeSuggestion =
        when {
            workflowOpen && displayed != null ->
                ActiveComposerSuggestion.Workflow(
                    heightLimit = workflowHeight,
                    state = displayed.directory,
                    candidates = workflowCandidates,
                    position = workflowPosition,
                    highlighted = highlightedId,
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
    ComposerSuggestionPopupOverlay(
        activeController = activeController,
        activeSuggestion = activeSuggestion,
        workflowAnchor = workflowAnchor,
        mentionChoices = mentionChoices,
        onDismiss = ::dismissSuggestions,
        onChooseSlash = ::chooseSlash,
        onChooseMention = ::chooseMention,
    )
    if (visit != null) {
        ComposerSuggestionCompactSheets(
            visit = visit,
            workflowVisit = workflowVisit,
            mentionVisit = mentionVisit,
            workflowToken = workflowToken,
            mentionToken = mentionToken,
            activeController = activeController,
            workflowCatalog = workflowCatalog,
            skills = skills,
            workspaceProject = workspaceProject,
            mentionDestination = mentionDestination,
            conversationSnackbar = conversationSnackbar,
            onOptionsFeedbackInOverlay = onOptionsFeedbackInOverlay,
            onClose = {
                if (latestActiveController.value === activeController) {
                    dismissSuggestions()
                    suggestions.compactWorkflow = null
                    suggestions.compactMention = null
                    suggestions.restoreKeyboard = visit.keyboardVisible
                }
            },
            onChooseSlash = ::chooseSlash,
            onChooseMention = ::chooseMention,
        )
    }
}

private fun handleSuggestionKeyEvent(
    event: KeyEvent,
    mentionOpen: Boolean,
    mentionPosition: LazyListState?,
    mentionChoices: MentionChoices?,
    mentionCandidates: List<MentionCandidate>,
    mentionToken: MentionToken?,
    activeMention: () -> ComposerMentionTarget?,
    onHighlightMention: (ComposerMentionTarget?) -> Unit,
    onChooseMention: (ComposerMentionTarget, MentionToken) -> Unit,
    workflowCandidates: WorkflowCandidates,
    workflowPosition: LazyListState,
    workflowToken: WorkflowToken?,
    highlightedSlash: SlashMatch?,
    onHighlightSlash: (SlashMatch?) -> Unit,
    onChooseSlash: (SlashMatch, WorkflowToken) -> Unit,
    onDismiss: () -> Unit,
): Boolean {
    if (event.key == Key.Escape) {
        onDismiss()
        return true
    }
    if (mentionOpen && mentionPosition != null && mentionChoices != null && mentionToken != null) {
        val index = mentionCandidates.indexOfFirst { it.target == activeMention() }
        when (event.key) {
            Key.Enter,
            Key.NumPadEnter -> {
                val item = mentionCandidates.getOrNull(index) ?: return false
                if (mentionChoices.accepts(item.target)) onChooseMention(item.target, mentionToken)
            }
            Key.DirectionDown,
            Key.DirectionUp -> {
                if (mentionCandidates.isEmpty()) return false
                val next = nextCandidate(index, mentionCandidates.size, event.key)
                onHighlightMention(mentionCandidates[next].target)
                mentionPosition.revealCandidate(next)
            }
            else -> return false
        }
        return true
    }
    val rows = workflowCandidates.rows
    val index = rows.indexOfFirst { it == highlightedSlash }
    SlashCapture.sample?.mark("index:$index:${rows.size}")
    when (event.key) {
        Key.Enter,
        Key.NumPadEnter -> {
            val item = rows.getOrNull(index) ?: return false
            onChooseSlash(item, workflowToken ?: return false)
        }
        Key.DirectionDown,
        Key.DirectionUp -> {
            if (rows.isEmpty()) return false
            val next = nextCandidate(index, rows.size, event.key)
            onHighlightSlash(rows[next])
            val headings =
                if (workflowCandidates.recent.isEmpty()) 0
                else if (next < workflowCandidates.recent.size) 1 else 2
            workflowPosition.revealCandidate(next + headings)
        }
        else -> return false
    }
    return true
}

@Composable
private fun ComposerSuggestionPopupOverlay(
    activeController: ComposerTextController,
    activeSuggestion: ActiveComposerSuggestion?,
    workflowAnchor: State<IntRect>,
    mentionChoices: MentionChoices?,
    onDismiss: () -> Unit,
    onChooseSlash: (SlashMatch, WorkflowToken) -> Unit,
    onChooseMention: (ComposerMentionTarget, MentionToken) -> Unit,
) {
    key(activeController) {
        ComposerSuggestionPopup(
            state = activeSuggestion,
            anchor = if (activeSuggestion != null) workflowAnchor.value else IntRect.Zero,
            heightLimit = activeSuggestion?.heightLimit,
            tag = ActiveComposerSuggestion::tag,
            title = { suggestionPanelTitle(it) },
            onDismiss = onDismiss,
        ) { suggestion, interactive ->
            when (suggestion) {
                is ActiveComposerSuggestion.Workflow ->
                    ComposerWorkflowRows(
                        suggestion.state,
                        suggestion.candidates,
                        suggestion.position,
                        suggestion.highlighted,
                        probeQuery = suggestion.token.query,
                        focusableRows = false,
                        interactive = interactive,
                    ) {
                        onChooseSlash(it, suggestion.token)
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
                            onChooseMention(it, suggestion.token)
                        }
                    }
            }
        }
    }
}

@Composable
private fun ComposerSuggestionCompactSheets(
    visit: CompactSuggestionVisit<*>,
    workflowVisit: CompactSuggestionVisit<WorkflowToken>?,
    mentionVisit: CompactSuggestionVisit<MentionToken>?,
    workflowToken: WorkflowToken?,
    mentionToken: MentionToken?,
    activeController: ComposerTextController,
    workflowCatalog: ComposerWorkflowCatalog?,
    skills: SkillSuggestions?,
    workspaceProject: String?,
    mentionDestination: MentionDestination,
    conversationSnackbar: SnackbarHostState?,
    onOptionsFeedbackInOverlay: (Boolean) -> Unit,
    onClose: () -> Unit,
    onChooseSlash: (SlashMatch, WorkflowToken) -> Unit,
    onChooseMention: (ComposerMentionTarget, MentionToken) -> Unit,
) {
    val currentDraftPosition = activeController.editor.draftPosition()
    when {
        visit.draft != currentDraftPosition ||
            workflowVisit?.token != workflowToken ||
            mentionVisit?.token != mentionToken -> LaunchedEffect(visit) { onClose() }
        workflowVisit != null ->
            ComposerSuggestionSheet(
                title =
                    stringResource(
                        if (skills?.state == null)
                            workflowLabel(
                                R.string.composer_workflow_title,
                                R.string.composer_skill_title,
                            )
                        else
                            workflowLabel(
                                R.string.composer_slash_title,
                                R.string.composer_skill_title,
                            ),
                    ),
                query = workflowVisit.token.query,
                snackbar = conversationSnackbar,
                onFeedbackInOverlay = onOptionsFeedbackInOverlay,
                dismiss = onClose,
            ) { picker ->
                ComposerWorkflowPickerContent(
                    checkNotNull(workflowCatalog),
                    picker,
                    refreshOnOpen = false,
                    skills = skills,
                ) {
                    onChooseSlash(it, workflowVisit.token)
                    onClose()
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
                dismiss = onClose,
            ) { picker ->
                ComposerMentionPickerContent(
                    activeController,
                    workspaceProject,
                    mentionDestination,
                    mentionVisit.token,
                    picker,
                ) { item ->
                    onChooseMention(item, mentionVisit.token)
                    onClose()
                }
            }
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
    ) {
        requestScrollToItem(index)
    }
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

/** Use the existing header for a refresh error so the bottom-anchored popup cannot grow. */
@Composable
private fun suggestionPanelTitle(suggestion: ActiveComposerSuggestion): String =
    stringResource(
        when (suggestion) {
            is ActiveComposerSuggestion.Workflow ->
                if (suggestion.candidates.skillRefreshFailed) R.string.composer_skills_failed
                else if (suggestion.candidates.skills != null) {
                    if (suggestion.token.query.isEmpty())
                        workflowLabel(
                            R.string.composer_slash_search,
                            R.string.composer_skill_search,
                        )
                    else workflowLabel(R.string.composer_slash_title, R.string.composer_skill_title)
                } else if (suggestion.token.query.isEmpty())
                    workflowLabel(R.string.composer_workflow_search, R.string.composer_skill_search)
                else workflowLabel(R.string.composer_workflow_title, R.string.composer_skill_title)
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
        val state: ComposerWorkflowState,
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
