package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.settings.ModelPickerContent
import ai.okou.android.settingsRowClickable
import ai.okou.android.state.ComposerOptionsPage
import ai.okou.android.state.ComposerOptionsPresentation
import ai.okou.android.state.rememberSettingsChoiceFocus
import ai.okou.android.workflows.ComposerWorkflow
import ai.okou.android.workflows.WorkflowRepository
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatConnectorOptionsButton(
    composer: ChatComposerModel,
    hasDraft: Boolean,
    target: ComposerTarget,
    options: MutableState<ComposerOptionsPresentation>,
    editorBlockId: String?,
    editorFocused: Boolean,
    editorFocus: FocusRequester,
    visualization: VisualizationSelection?,
    visualizationEnabled: Boolean,
    openVisualizationDirectly: Boolean,
    onDirectVisualizationOpened: () -> Unit,
    defaultModel: DefaultModelSettings? = null,
    modelPicker: ChatModelPickerState? = null,
    conversationSnackbar: SnackbarHostState? = null,
    onOptionsFeedbackInOverlay: (Boolean) -> Unit = {},
    attachmentPickerActive: Boolean = false,
    pickAttachment: ((photos: Boolean) -> Unit)? = null,
    takePhoto: (() -> Unit)? = null,
    recordVoice: (() -> Unit)? = null,
    selectWorkflow: ((ComposerWorkflow) -> Unit)? = null,
    buttonFocus: FocusRequester = remember { FocusRequester() },
    workspacePreparing: Boolean = false,
    editingEnabled: Boolean = true,
    dismissOptionsToken: Int = 0,
    dismissChatOptions: Boolean = false,
    onChatOptionsDismissed: () -> Unit = {},
    onOpen: () -> Unit,
    onRestoreEditor: () -> Unit,
    openModelDirectly: Boolean = false,
    onDirectModelOpened: () -> Unit = {},
) {
    var presentation by options
    val modelFocus = remember { FocusRequester() }
    val modelBackFocus = remember { FocusRequester() }
    val workflowFocus = remember { FocusRequester() }
    val visualizationFocus = remember { FocusRequester() }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val imeVisible = WindowInsets.isImeVisible
    var restoreTrigger by remember { mutableStateOf(false) }
    var restoreEntry by remember { mutableStateOf<ComposerOptionsPage?>(null) }
    val interactive = LocalDestinationInteractive.current
    val lostEditor =
        hasDraft &&
            (presentation.page != ComposerOptionsPage.Closed || presentation.restoreEditor) &&
            presentation.blockId != editorBlockId
    val editAvailable = editingEnabled && !lostEditor
    val page = if (editAvailable) presentation.page else ComposerOptionsPage.Closed
    val activated = rememberDestinationActivated(page != ComposerOptionsPage.Closed)
    val open = interactive && page != ComposerOptionsPage.Closed && activated
    val routeFeedback by rememberUpdatedState(onOptionsFeedbackInOverlay)
    if (open) {
        LifecycleResumeEffect(defaultModel) {
            defaultModel?.showComposerOptions(true)
            onPauseOrDispose { defaultModel?.showComposerOptions(false) }
        }
    }
    LaunchedWhenInteractive(editAvailable) {
        if (!editAvailable) {
            presentation = ComposerOptionsPresentation()
            restoreTrigger = false
            restoreEntry = null
        }
    }
    LaunchedWhenInteractive(dismissOptionsToken, dismissChatOptions) {
        // A preview must leave the origin's dismissal pending for the active editor.
        if (dismissOptionsToken > 0 || dismissChatOptions) {
            presentation = ComposerOptionsPresentation()
            restoreTrigger = false
            restoreEntry = null
            if (dismissChatOptions) onChatOptionsDismissed()
        }
    }
    LaunchedWhenInteractive(
        page,
        restoreTrigger,
        presentation.restoreEditor,
        attachmentPickerActive,
        editAvailable,
    ) {
        if (
            editAvailable &&
                page == ComposerOptionsPage.Closed &&
                (restoreTrigger || presentation.restoreEditor) &&
                !attachmentPickerActive
        ) {
            withFrameNanos {}
            if (presentation.restoreEditor) {
                editorFocus.requestFocus()
                onRestoreEditor()
                if (presentation.restoreKeyboard) keyboard?.show()
            } else buttonFocus.requestFocus()
            restoreTrigger = false
            presentation = ComposerOptionsPresentation()
        }
    }

    val modelState = modelPicker?.defaults
    val catalogUnavailable = modelState?.catalogUnavailable == true && modelState.options == null
    val showModel = workspacePreparing || modelPicker?.visible == true
    val modelEnabled = modelPicker?.enabled == true

    val canPickAttachments = pickAttachment != null && hasDraft
    val canBrowseWorkflows = selectWorkflow != null && hasDraft

    fun openOptions(initial: ComposerOptionsPage) {
        onOpen()
        presentation =
            ComposerOptionsPresentation(
                initial,
                editorFocused,
                imeVisible,
                direct = initial != ComposerOptionsPage.Options,
                blockId = editorBlockId,
            )
        // The modal has its own window. Keep keyboard focus on the direct opener underneath.
        if (initial == ComposerOptionsPage.Options || editorFocused) focus.clearFocus()
        keyboard?.hide()
    }
    LaunchedWhenInteractive(openModelDirectly) {
        if (openModelDirectly) {
            if (editAvailable && modelPicker != null) openOptions(ComposerOptionsPage.Model)
            onDirectModelOpened()
        }
    }

    LaunchedWhenInteractive(openVisualizationDirectly) {
        if (openVisualizationDirectly) {
            if (editAvailable && visualizationEnabled)
                openOptions(ComposerOptionsPage.Visualization)
            onDirectVisualizationOpened()
        }
    }
    val summary = visualization?.summary()
    IconButton(
        onClick = { openOptions(ComposerOptionsPage.Options) },
        enabled =
            editAvailable &&
                (canPickAttachments || canBrowseWorkflows || modelEnabled || visualizationEnabled),
        colors =
            IconButtonDefaults.iconButtonColors(
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        modifier =
            Modifier.focusRequester(buttonFocus)
                .size(48.dp)
                .testTag("chat-options-button")
                .semantics { if (summary != null) stateDescription = summary },
    ) {
        Icon(
            painterResource(UiR.drawable.okou_ic_add),
            stringResource(R.string.chat_options_title),
            modifier = Modifier.size(24.dp),
        )
    }
    if (!open || dismissOptionsToken > 0 || dismissChatOptions) return

    val optionsScroll = rememberScrollState()
    val workflowCatalog = composer.workflowCatalog.takeIf { selectWorkflow != null }
    if (page == ComposerOptionsPage.Workflow && workflowCatalog == null) return

    val showingWorkflow = page == ComposerOptionsPage.Workflow
    val showingModel = page == ComposerOptionsPage.Model && modelPicker != null
    val showingVisualization =
        page == ComposerOptionsPage.Visualization && target.suggestionId == null
    val showingSubpage = showingWorkflow || showingModel || showingVisualization

    fun close() {
        restoreEntry = null
        restoreTrigger =
            !presentation.direct ||
                (if (showingVisualization) visualization == null else !modelEnabled)
        presentation =
            if (presentation.restoreEditor)
                presentation.copy(page = ComposerOptionsPage.Closed, direct = false)
            else ComposerOptionsPresentation()
    }

    fun back() {
        val current = presentation
        // A release can arrive after the page changes and before the modal recomposes.
        if (current.page != page) return
        if (current.direct) {
            close()
            return
        }
        when (page) {
            ComposerOptionsPage.Workflow,
            ComposerOptionsPage.Visualization,
            ComposerOptionsPage.Model -> {
                restoreEntry = page
                presentation = current.copy(page = ComposerOptionsPage.Options)
            }
            else -> close()
        }
    }

    if (conversationSnackbar != null) {
        SideEffect { routeFeedback(true) }
        DisposableEffect(Unit) {
            routeFeedback(true)
            onDispose { routeFeedback(false) }
        }
    }

    val title =
        when {
            showingWorkflow -> stringResource(R.string.composer_workflow_title)
            showingModel -> stringResource(R.string.chat_options_model)
            showingVisualization -> stringResource(R.string.visualization_title)
            else -> stringResource(R.string.chat_options_title)
        }
    val currentSheetPage = if (showingSubpage) page else ComposerOptionsPage.Options
    val pageContent: @Composable ColumnScope.(ComposerOptionsPage) -> Unit = { entryPage ->
        when (entryPage) {
            ComposerOptionsPage.Closed -> Unit
            ComposerOptionsPage.Visualization ->
                VisualizationOptions(visualization, visualizationEnabled) { change ->
                    composer.editVisualization(target, change)
                }
            ComposerOptionsPage.Workflow ->
                ChatOptionsWorkflowPage(
                    catalog = workflowCatalog,
                    threadId = target.threadId,
                    selectWorkflow = selectWorkflow,
                    onDismissToEditor = {
                        restoreEntry = null
                        presentation =
                            presentation.copy(
                                page = ComposerOptionsPage.Closed,
                                restoreEditor = true,
                            )
                    },
                )
            ComposerOptionsPage.Model ->
                ChatOptionsModelPage(
                    composer = composer,
                    target = target,
                    picker = modelPicker,
                    backFocus = modelBackFocus,
                )
            ComposerOptionsPage.Options ->
                ChatOptionsRootPage(
                    restoreEntry = restoreEntry,
                    onClearRestoreEntry = { restoreEntry = null },
                    pickAttachment = pickAttachment,
                    takePhoto = takePhoto,
                    recordVoice = recordVoice,
                    canPickAttachments = canPickAttachments,
                    selectWorkflow = selectWorkflow,
                    canBrowseWorkflows = canBrowseWorkflows,
                    workflowFocus = workflowFocus,
                    showModel = showModel,
                    modelPicker = modelPicker,
                    modelEnabled = modelEnabled,
                    catalogUnavailable = catalogUnavailable,
                    modelFocus = modelFocus,
                    visualizationFocus = visualizationFocus,
                    showVisualization = target.suggestionId == null,
                    visualizationEnabled = visualizationEnabled,
                    visualizationSummary = summary,
                    onOpenVisualization = {
                        presentation = presentation.copy(page = ComposerOptionsPage.Visualization)
                    },
                    onOpenWorkflow = {
                        presentation = presentation.copy(page = ComposerOptionsPage.Workflow)
                    },
                    onOpenModel = {
                        presentation = presentation.copy(page = ComposerOptionsPage.Model)
                    },
                    onClose = { close() },
                )
        }
    }

    SettingsSheet(
        page = currentSheetPage,
        pageKey = { it.name },
        pageDepth = { if (it == ComposerOptionsPage.Options) 0 else 1 },
        title = title,
        onDismiss = { close() },
        modifier = Modifier.testTag(if (showingModel) "model-picker" else "connector-sheet"),
        pageRetainedScroll = { page ->
            optionsScroll.takeIf { page == ComposerOptionsPage.Options }
        },
        animateSize = true,
        fullScreenInShortWindow = true,
        onBack = if (showingSubpage) ({ back() }) else null,
        backFocus = modelBackFocus.takeIf { showingModel },
        feedback = conversationSnackbar?.let { SettingsSheetFeedback(it, manageTimeout = false) },
        content = pageContent,
    )
}

@Composable
private fun ChatOptionsWorkflowPage(
    catalog: WorkflowRepository?,
    threadId: String?,
    selectWorkflow: ((ComposerWorkflow) -> Unit)?,
    onDismissToEditor: () -> Unit,
) {
    if (catalog == null || selectWorkflow == null) return
    ComposerWorkflowPickerContent(
        catalog,
        rememberComposerSuggestionPickerState(),
        threadId = threadId,
    ) { workflow ->
        selectWorkflow(workflow)
        onDismissToEditor()
    }
}

@Composable
private fun ChatOptionsModelPage(
    composer: ChatComposerModel,
    target: ComposerTarget,
    picker: ChatModelPickerState?,
    backFocus: FocusRequester,
) {
    if (picker == null) return
    val modelState = picker.defaults
    val catalogUnavailable = modelState.catalogUnavailable && modelState.options == null
    val conversationModel = picker.conversation
    val selectedId = picker.selectedId
    val choice = picker.choice
    val modelChoices = picker.choices
    val selection = picker.selection
    ModelPickerContent(
        choices = modelChoices,
        selectedId = selectedId,
        selectionKnown = picker.selectionKnown,
        effort = choice?.let { selection.effortFor(it) },
        fast = selection.fast && choice?.fastMultiplier != null,
        select = { id ->
            val selectedChoice = modelChoices?.firstOrNull { it.id == id && it.canSelect }
            if (id == null || selectedChoice != null) {
                if (conversationModel != null) {
                    if (id != selectedId)
                        conversationModel.chats.saveConversationModel(
                            conversationModel.confirmed.id,
                            id,
                            null,
                            false,
                            selectingModel = true,
                        )
                } else {
                    val next =
                        selectedChoice?.let {
                            selection.withModel(it, fast = id == selectedId && selection.fast)
                        } ?: selection.copy(model = null, fast = false)
                    composer.editDraftModel(target, next)
                }
            }
        },
        selectEffort = { effort ->
            if (choice != null && effort in choice.efforts) {
                if (conversationModel == null)
                    composer.editDraftModel(
                        target,
                        selection.withModel(choice, selection.fast, effort),
                    )
                else if (effort != selection.effortFor(choice)) {
                    val preserveServerTier =
                        when (picker.tier) {
                            ChatArchiveChatThreadsItemServiceTier.ULTRAFAST ->
                                choice.supportsUltrafast
                            ChatArchiveChatThreadsItemServiceTier.PRIORITY ->
                                choice.fastMultiplier != null
                            // Another client may have selected a speed since we saw Standard.
                            null -> choice.fastMultiplier != null || choice.supportsUltrafast
                        }
                    conversationModel.chats.saveConversationModel(
                        conversationModel.confirmed.id,
                        choice.id,
                        SetThreadModelRequestReasoningEffort.valueOf(effort.name),
                        fast = if (preserveServerTier) null else false,
                    )
                }
            }
        },
        selectFast = { enabled ->
            if (choice?.fastMultiplier != null) {
                if (conversationModel == null)
                    composer.editDraftModel(target, selection.withModel(choice, fast = enabled))
                else if (enabled != selection.fast)
                    conversationModel.chats.saveConversationModel(
                        conversationModel.confirmed.id,
                        choice.id,
                        null,
                        enabled,
                    )
            }
        },
        focusedModel = rememberSettingsChoiceFocus(),
        backFocus = backFocus,
        catalogUnavailable = catalogUnavailable,
        catalogReadStartedAt = modelState.catalogReadStartedAt,
    )
}

@Composable
private fun ChatOptionsRootPage(
    restoreEntry: ComposerOptionsPage?,
    onClearRestoreEntry: () -> Unit,
    pickAttachment: ((photos: Boolean) -> Unit)?,
    takePhoto: (() -> Unit)?,
    recordVoice: (() -> Unit)?,
    canPickAttachments: Boolean,
    selectWorkflow: ((ComposerWorkflow) -> Unit)?,
    canBrowseWorkflows: Boolean,
    workflowFocus: FocusRequester,
    showModel: Boolean,
    modelPicker: ChatModelPickerState?,
    modelEnabled: Boolean,
    catalogUnavailable: Boolean,
    modelFocus: FocusRequester,
    visualizationFocus: FocusRequester,
    showVisualization: Boolean,
    visualizationEnabled: Boolean,
    visualizationSummary: String?,
    onOpenVisualization: () -> Unit,
    onOpenWorkflow: () -> Unit,
    onOpenModel: () -> Unit,
    onClose: () -> Unit,
) {
    var positioned by remember { mutableStateOf(false) }
    LaunchedWhenInteractive(restoreEntry, positioned, modelEnabled) {
        if (restoreEntry != null && positioned) {
            if (restoreEntry == ComposerOptionsPage.Model && modelEnabled) modelFocus.requestFocus()
            else if (restoreEntry == ComposerOptionsPage.Workflow && selectWorkflow != null)
                workflowFocus.requestFocus()
            else if (restoreEntry == ComposerOptionsPage.Visualization && visualizationEnabled)
                visualizationFocus.requestFocus()
            onClearRestoreEntry()
        }
    }
    Column(
        modifier = Modifier.onGloballyPositioned { positioned = true },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (pickAttachment != null) {
            ChatOptionsHeading(R.string.chat_attachments)
            ConnectorOptionRow(
                stringResource(R.string.chat_attachment_photos),
                onClick = {
                    pickAttachment(true)
                    onClose()
                },
                modifier = Modifier.testTag("chat-options-photos"),
                enabled = canPickAttachments,
                icon = UiR.drawable.okou_ic_image,
                chevron = false,
            )
            if (takePhoto != null) {
                ConnectorOptionRow(
                    stringResource(R.string.chat_attachment_take_photo),
                    onClick = {
                        takePhoto()
                        onClose()
                    },
                    modifier = Modifier.testTag("chat-options-camera"),
                    enabled = canPickAttachments,
                    icon = R.drawable.ic_photo_camera,
                    chevron = false,
                )
            }
            ConnectorOptionRow(
                stringResource(R.string.chat_attachment_files),
                onClick = {
                    pickAttachment(false)
                    onClose()
                },
                modifier = Modifier.testTag("chat-options-files"),
                enabled = canPickAttachments,
                icon = UiR.drawable.okou_ic_folder,
                chevron = false,
            )
            if (recordVoice != null) {
                ConnectorOptionRow(
                    stringResource(R.string.voice_record),
                    onClick = {
                        onClose()
                        recordVoice()
                    },
                    modifier = Modifier.testTag("chat-options-voice"),
                    enabled = canPickAttachments,
                    icon = R.drawable.ic_mic,
                    chevron = false,
                )
            }
            if (showModel || showVisualization || selectWorkflow != null)
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
        }
        if (selectWorkflow != null) {
            ChatOptionsHeading(R.string.composer_workflow_references)
            ConnectorOptionRow(
                stringResource(R.string.composer_workflow_title),
                onClick = onOpenWorkflow,
                modifier = Modifier.focusRequester(workflowFocus).testTag("chat-options-workflows"),
                enabled = canBrowseWorkflows,
                icon = UiR.drawable.okou_ic_account_tree,
            )
            if (showModel || showVisualization) HorizontalDivider(Modifier.padding(vertical = 4.dp))
        }
        if (showModel || showVisualization) ChatOptionsHeading(R.string.chat_options_settings)
        if (showModel) {
            val label = modelPicker?.takeIf { it.selectionKnown }?.label()
            val status =
                if (catalogUnavailable) stringResource(UiR.string.chat_list_first_load_failed)
                else null
            ConnectorOptionRow(
                stringResource(R.string.chat_options_model),
                onClick = onOpenModel,
                modifier =
                    Modifier.focusRequester(modelFocus).testTag("chat-options-model").semantics {
                        if (catalogUnavailable) liveRegion = LiveRegionMode.Polite
                    },
                enabled = modelEnabled,
                icon = UiR.drawable.okou_ic_memory,
                // An empty string reserves the supporting line while reads are pending.
                supportingText = listOfNotNull(label, status).joinToString(" · "),
            )
        }
        if (showVisualization) {
            ConnectorOptionRow(
                stringResource(R.string.visualization_title),
                onClick = onOpenVisualization,
                modifier = Modifier.focusRequester(visualizationFocus),
                enabled = visualizationEnabled,
                icon = UiR.drawable.okou_ic_bar_chart,
                supportingText = visualizationSummary,
            )
        }
    }
}

@Composable
internal fun ChatOptionsHeading(label: Int) {
    Text(
        stringResource(label),
        modifier = Modifier.padding(start = 16.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun ConnectorOptionRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: Int = R.drawable.ic_extension,
    supportingText: String? = null,
    chevron: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val disabledColor = colors.onSurface.copy(alpha = 0.38f)
    val primaryColor = if (enabled) colors.onSurface else disabledColor
    val secondaryColor = if (enabled) colors.onSurfaceVariant else disabledColor
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = if (supportingText == null) 56.dp else 72.dp)
            .clip(RoundedCornerShape(12.dp))
            .settingsRowClickable(enabled, onClick)
            .padding(ListItemDefaults.ContentPadding),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            tint = secondaryColor,
        )
        Column(Modifier.weight(1f)) {
            Text(title, color = primaryColor, style = MaterialTheme.typography.bodyLarge)
            supportingText?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = secondaryColor,
                )
            }
        }
        if (chevron) {
            CompositionLocalProvider(LocalContentColor provides secondaryColor) {
                Icon(painterResource(UiR.drawable.okou_ic_chevron_right), contentDescription = null)
            }
        }
    }
}
