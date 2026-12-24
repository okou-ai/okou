package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.R
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouActionTile
import ai.okou.android.designsystem.components.listsandrows.OkouActionRow
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouRowIcon
import ai.okou.android.designsystem.components.listsandrows.OkouValueRow
import ai.okou.android.designsystem.components.navigationandsearch.OkouSheetDefaults
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.retainLivePageContent
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.settings.ModelPickerContent
import ai.okou.android.settings.ModelPickerPage
import ai.okou.android.showFeedbackFailure
import ai.okou.android.state.ComposerOptionsPage
import ai.okou.android.state.ComposerOptionsPresentation
import ai.okou.android.state.rememberSettingsChoiceFocus
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatConnectorOptionsButton(
    composer: ChatComposerModel,
    hasDraft: Boolean,
    target: ComposerTarget,
    options: MutableState<ComposerOptionsPresentation>,
    editorBlockId: String?,
    editorFocus: FocusRequester,
    visualization: VisualizationSelection?,
    visualizationEnabled: Boolean,
    templateEnabled: Boolean,
    optionsInput: ComposerTextEdit?,
    editFromOptions: ((ComposerTextEdit) -> ComposerTextEdit) -> Boolean,
    defaultModel: DefaultModelSettings? = null,
    modelPicker: ChatModelPickerState? = null,
    conversationSnackbar: SnackbarHostState? = null,
    onOptionsFeedbackInOverlay: (Boolean) -> Unit = {},
    attachmentPickerActive: Boolean = false,
    pickAttachment: ((photos: Boolean) -> Unit)? = null,
    takePhoto: (() -> Unit)? = null,
    clearDraft: (() -> Unit)? = null,
    /** The composer has no room for its own model control. */
    showModelRow: Boolean = false,
    buttonFocus: FocusRequester = remember { FocusRequester() },
    workspacePreparing: Boolean = false,
    editingEnabled: Boolean = true,
    dismissOptionsToken: Int = 0,
    dismissChatOptions: Boolean = false,
    onChatOptionsDismissed: () -> Unit = {},
    onOpen: () -> Unit,
    onRestoreEditor: () -> Unit,
) {
    var presentation by options
    val modelFocus = remember { FocusRequester() }
    val modelBackFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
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
    val showModel = showModelRow && (workspacePreparing || modelPicker?.visible == true)
    val modelEnabled = modelPicker?.enabled == true
    val canPickAttachments = pickAttachment != null && hasDraft
    val templates = composer.templates?.takeIf { target.suggestionId == null }
    val canBrowseTemplates = templates != null && templateEnabled
    val summary = visualization?.summary()
    IconButton(
        onClick = onOpen,
        enabled =
            editAvailable &&
                (canPickAttachments ||
                    canBrowseTemplates ||
                    clearDraft != null && !workspacePreparing ||
                    showModel && modelEnabled ||
                    visualizationEnabled),
        colors =
            IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
        modifier =
            Modifier.focusRequester(buttonFocus)
                .size(48.dp)
                .testTag("chat-options-button")
                .semantics { if (summary != null) stateDescription = summary },
    ) {
        // iOS OkouToolbarIcon("plus"): the 20 dp toolbar glyph in the label colour.
        Icon(
            painterResource(UiR.drawable.okou_ic_add),
            stringResource(R.string.chat_options_open),
            modifier = Modifier.size(OkouIconSize.toolbar),
        )
    }
    if (!open || dismissOptionsToken > 0 || dismissChatOptions) return
    // A discovery visit is transient. Restoring the sheet must never dial a computer.
    var profileRequest by
        remember(composer, target, editorBlockId) { mutableStateOf<ChromeProfileRequest?>(null) }
    val computers = chromeProfileMentions(composer.mentionSource, optionsInput)
    val request = profileRequest
    val profiles = request?.let {
        chromeProfileResult(composer, target, editorBlockId, optionsInput, it)
    }
    val optionsScroll = rememberScrollState()
    val focusedModel = rememberSettingsChoiceFocus()
    val showingModels = page == ComposerOptionsPage.ModelList && modelPicker != null
    val showingModel = showingModels || page == ComposerOptionsPage.Model && modelPicker != null
    val showingVisualization =
        page == ComposerOptionsPage.Visualization && target.suggestionId == null
    val configuring = page == ComposerOptionsPage.TemplateSettings
    val showingTemplates = page == ComposerOptionsPage.Templates || configuring
    val showingSubpage = showingModel || showingVisualization || showingTemplates || request != null
    val templatePicker =
        if (showingTemplates && templates != null) rememberTemplatePickerState(templates) else null
    if (showingTemplates && templates != null && templateEnabled) {
        LifecycleResumeEffect(templates) {
            templates.show()
            onPauseOrDispose { templates.close() }
        }
    }
    val builtins = if (configuring) templates?.state?.builtins else null
    val selectedTemplate =
        builtins?.items?.firstOrNull { it.configurable && it.id == presentation.presentationId }

    val feedback = conversationSnackbar ?: remember { SnackbarHostState() }
    val feedbackScope = rememberCoroutineScope()
    val insertionFailed = stringResource(R.string.composer_template_insert_failed)
    fun insertTemplate(item: ComposerTemplate) {
        if (presentation.page != page || !templateEnabled || templates?.available(item) != true)
            return
        val theme = presentation.theme ?: item.themes.firstOrNull()
        if (theme != null && theme !in item.themes) return
        if (
            !composer.uiState.value.canInsertTemplate(target) ||
                !editFromOptions { it.insertTemplate(item.reference(presentation.pptx, theme)) }
        ) {
            feedbackScope.launch { feedback.showFeedbackFailure(insertionFailed) }
            return
        }
        restoreEntry = null
        presentation = presentation.copy(page = ComposerOptionsPage.Closed, restoreEditor = true)
    }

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
        if (request != null) {
            profileRequest = null
            restoreEntry = ComposerOptionsPage.ChromeProfiles
            return
        }
        // The model list opens from the page the composer opened, so Back returns there first.
        if (current.direct && page != ComposerOptionsPage.ModelList) {
            close()
            return
        }
        when (page) {
            ComposerOptionsPage.ModelList ->
                presentation = current.copy(page = ComposerOptionsPage.Model)
            ComposerOptionsPage.TemplateSettings ->
                presentation =
                    current.copy(page = ComposerOptionsPage.Templates, pptx = false, theme = null)
            ComposerOptionsPage.Templates,
            ComposerOptionsPage.Visualization,
            ComposerOptionsPage.Model -> {
                restoreEntry = page
                presentation =
                    current.copy(page = ComposerOptionsPage.Options, presentationId = null)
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
            request != null -> stringResource(R.string.composer_chrome_profiles)
            showingTemplates -> stringResource(R.string.composer_templates)
            showingModels -> stringResource(SettingsR.string.settings_model_list)
            showingModel -> stringResource(R.string.composer_model_settings)
            showingVisualization -> stringResource(R.string.visualization_title)
            else -> stringResource(R.string.chat_options_title)
        }
    val currentSheetPage =
        when {
            request != null -> ComposerOptionsPage.ChromeProfiles
            showingSubpage -> page
            else -> ComposerOptionsPage.Options
        }
    val pageContent: @Composable ColumnScope.(ComposerOptionsPage) -> Unit = { entryPage ->
        when (entryPage) {
            ComposerOptionsPage.Closed -> Unit
            ComposerOptionsPage.ChromeProfiles ->
                if (request != null && profiles != null)
                    ChromeProfilePage(request.computer.nameSnapshot, profiles) {
                        profileRequest = ChromeProfileRequest(request.mention, request.destination)
                    }
            ComposerOptionsPage.Templates -> {
                val picker = retainLivePageContent(page == entryPage, templatePicker)
                if (templates != null && picker != null) {
                    ComposerTemplatePicker(
                        templates,
                        picker,
                        presentation.presentationId.takeUnless { configuring },
                        onFocusRestored = {
                            if (presentation.page == ComposerOptionsPage.Templates)
                                presentation = presentation.copy(presentationId = null)
                        },
                    ) { item ->
                        if (!item.configurable) insertTemplate(item)
                        else if (
                            presentation.page == ComposerOptionsPage.Templates &&
                                templates.available(item)
                        ) {
                            keyboard?.hide()
                            presentation =
                                presentation.copy(
                                    page = ComposerOptionsPage.TemplateSettings,
                                    presentationId = item.id,
                                    theme = item.themes.firstOrNull(),
                                )
                        }
                    }
                }
            }
            ComposerOptionsPage.TemplateSettings ->
                ComposerTemplateSettings(
                    retainLivePageContent(configuring, selectedTemplate),
                    builtins?.loading == true,
                    retainLivePageContent(configuring, presentation),
                ) {
                    presentation = it
                }
            ComposerOptionsPage.Visualization ->
                VisualizationOptions(visualization, visualizationEnabled) { change ->
                    composer.editVisualization(target, change)
                }
            ComposerOptionsPage.Model,
            ComposerOptionsPage.ModelList ->
                ChatOptionsModelPage(
                    page =
                        if (entryPage == ComposerOptionsPage.ModelList) ModelPickerPage.Models
                        else ModelPickerPage.Settings,
                    openPage = {
                        presentation =
                            presentation.copy(
                                page =
                                    if (it == ModelPickerPage.Models) ComposerOptionsPage.ModelList
                                    else ComposerOptionsPage.Model,
                            )
                    },
                    focusedModel = focusedModel,
                    composer = composer,
                    target = target,
                    picker = modelPicker,
                    backFocus = modelBackFocus,
                )
            ComposerOptionsPage.Options ->
                ComposerAddPage(
                    takePhoto =
                        takePhoto?.let {
                            {
                                it()
                                close()
                            }
                        },
                    pickPhotos =
                        pickAttachment?.let {
                            {
                                it(true)
                                close()
                            }
                        },
                    pickFiles =
                        pickAttachment?.let {
                            {
                                it(false)
                                close()
                            }
                        },
                    canAttach = canPickAttachments,
                    profiles =
                        if (computers.isEmpty()) null
                        else {
                            { ->
                                computers.forEachIndexed { index, mention ->
                                    val name = mention.target.title
                                    ComposerPageRow(
                                        stringResource(R.string.composer_chrome_profiles),
                                        UiR.drawable.okou_ic_computer,
                                        if (computers.size == 1) name else "${index + 1} · $name",
                                        Modifier,
                                        enabled = editingEnabled && !workspacePreparing,
                                        restoreFocus =
                                            restoreEntry == ComposerOptionsPage.ChromeProfiles &&
                                                index == 0,
                                        onFocusRestored = { restoreEntry = null },
                                        onOpen = {
                                            val destination =
                                                composer.uiState.value
                                                    .entry(target)
                                                    .mentionDestination(target)
                                            profileRequest =
                                                ChromeProfileRequest(mention, destination)
                                        },
                                    )
                                }
                            }
                        },
                    clearDraft =
                        clearDraft?.let {
                            {
                                it()
                                close()
                            }
                        },
                    templates =
                        if (templates == null) null
                        else
                            { ->
                                ComposerPageRow(
                                    stringResource(R.string.composer_templates),
                                    UiR.drawable.okou_ic_grid_view,
                                    null,
                                    Modifier,
                                    enabled = canBrowseTemplates,
                                    restoreFocus = restoreEntry == ComposerOptionsPage.Templates,
                                    onFocusRestored = { restoreEntry = null },
                                    onOpen = {
                                        presentation =
                                            presentation.copy(page = ComposerOptionsPage.Templates)
                                    },
                                )
                            },
                    visualization =
                        if (target.suggestionId != null) null
                        else
                            { ->
                                ComposerPageRow(
                                    stringResource(R.string.visualization_title),
                                    UiR.drawable.okou_ic_bar_chart,
                                    summary.orEmpty(),
                                    Modifier,
                                    enabled = visualizationEnabled,
                                    restoreFocus =
                                        restoreEntry == ComposerOptionsPage.Visualization,
                                    onFocusRestored = { restoreEntry = null },
                                    onOpen = {
                                        presentation =
                                            presentation.copy(
                                                page = ComposerOptionsPage.Visualization,
                                            )
                                    },
                                )
                            },
                    model =
                        if (!showModel) null
                        else
                            { ->
                                // The model's way in while the window is too short for the
                                // composer's own control.
                                ComposerPageRow(
                                    stringResource(R.string.chat_options_model),
                                    UiR.drawable.okou_ic_cpu,
                                    if (catalogUnavailable)
                                        stringResource(UiR.string.chat_list_first_load_failed)
                                    else
                                        modelPicker
                                            ?.takeIf { it.selectionKnown }
                                            ?.label()
                                            .orEmpty(),
                                    Modifier.testTag("chat-options-model").semantics {
                                        if (catalogUnavailable) liveRegion = LiveRegionMode.Polite
                                    },
                                    enabled = modelEnabled,
                                    restoreFocus = restoreEntry == ComposerOptionsPage.Model,
                                    onFocusRestored = { restoreEntry = null },
                                    onOpen = {
                                        presentation =
                                            presentation.copy(page = ComposerOptionsPage.Model)
                                    },
                                )
                            },
                )
        }
    }
    // iOS `ComposerAddSheet` stands on the page's white; the model pages are grouped cards on gray.
    val sheetGround =
        if (currentSheetPage == ComposerOptionsPage.Options) MaterialTheme.colorScheme.background
        else OkouSheetDefaults.containerColor
    SettingsSheet(
        page = currentSheetPage,
        pageKey = { it.name },
        pageDepth = { entryPage ->
            when (entryPage) {
                ComposerOptionsPage.Closed,
                ComposerOptionsPage.Options -> 0
                ComposerOptionsPage.Model,
                ComposerOptionsPage.ChromeProfiles,
                ComposerOptionsPage.Templates,
                ComposerOptionsPage.Visualization -> 1
                ComposerOptionsPage.TemplateSettings,
                ComposerOptionsPage.ModelList -> 2
            }
        },
        title = title,
        actions =
            if (request != null && profiles?.choices != null)
                ({
                    val choices = profiles.choices
                    OkouActionButton(
                        label = stringResource(R.string.composer_chrome_apply),
                        modifier = Modifier.fillMaxWidth(),
                        enabled = choices.selected != choices.saved,
                        onClick = {
                            if (
                                profileRequest === request &&
                                    choices.current() &&
                                    editFromOptions {
                                        it.selectProfiles(request.mention, choices.selected)
                                    }
                            ) {
                                profileRequest = null
                                presentation =
                                    presentation.copy(
                                        page = ComposerOptionsPage.Closed,
                                        restoreEditor = true,
                                    )
                            }
                        },
                    )
                })
            else if (configuring)
                ({
                    OkouActionButton(
                        label = stringResource(R.string.composer_template_insert),
                        modifier = Modifier.fillMaxWidth(),
                        enabled =
                            selectedTemplate != null &&
                                templateEnabled &&
                                presentation.theme?.let { it in selectedTemplate.themes } != false,
                        onClick = { selectedTemplate?.let(::insertTemplate) },
                    )
                })
            else null,
        pinActions = configuring || request != null,
        onDismiss = { close() },
        modifier = Modifier.testTag(if (showingModel) "model-picker" else "connector-sheet"),
        pageRetainedScroll = { entryPage ->
            optionsScroll.takeIf { entryPage == ComposerOptionsPage.Options }
        },
        animateSize = true,
        fullScreenInShortWindow = true,
        onBack = if (showingSubpage) ({ back() }) else null,
        backFocus = modelBackFocus.takeIf { showingModel },
        feedback = SettingsSheetFeedback(feedback, manageTimeout = conversationSnackbar == null),
        containerColor = sheetGround,
        content = pageContent,
    )
}

@Composable
private fun ChatOptionsModelPage(
    page: ModelPickerPage,
    openPage: (ModelPickerPage) -> Unit,
    focusedModel: MutableState<String?>,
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
        page = page,
        openPage = openPage,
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
        focusedModel = focusedModel,
        backFocus = backFocus,
        catalogUnavailable = catalogUnavailable,
        catalogReadStartedAt = modelState.catalogReadStartedAt,
    )
}

/**
 * iOS `ComposerAddSheet`: the camera tile, then the pickers as action rows, then Clear draft on its
 * own. A row whose action is null is left out. iOS fills the strip with recent photos; Android's
 * photo picker needs no permission, so the strip has the camera alone and All photos opens it.
 */
@Composable
internal fun ComposerAddPage(
    takePhoto: (() -> Unit)?,
    pickPhotos: (() -> Unit)?,
    pickFiles: (() -> Unit)?,
    clearDraft: (() -> Unit)?,
    canAttach: Boolean = true,
    templates: (@Composable () -> Unit)? = null,
    profiles: (@Composable () -> Unit)? = null,
    visualization: (@Composable () -> Unit)? = null,
    model: (@Composable () -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(OkouSpace.lg)) {
        if (takePhoto != null)
            OkouActionTile(
                stringResource(R.string.chat_attachment_camera),
                R.drawable.ic_photo_camera,
                Modifier.padding(start = OkouListDefaults.RowEdge).testTag("chat-options-camera"),
                onClick = takePhoto.takeIf { canAttach },
            )
        Column {
            if (pickPhotos != null)
                OkouActionRow(
                    stringResource(R.string.chat_attachment_photos),
                    UiR.drawable.okou_ic_images,
                    pickPhotos,
                    Modifier.testTag("chat-options-photos"),
                    enabled = canAttach,
                )
            if (pickFiles != null)
                OkouActionRow(
                    stringResource(R.string.chat_attachment_files),
                    UiR.drawable.okou_ic_folder,
                    pickFiles,
                    Modifier.testTag("chat-options-files"),
                    enabled = canAttach,
                )
            if (templates != null || profiles != null || model != null || visualization != null)
                ComposerAddDivider(pickPhotos != null || pickFiles != null)
            profiles?.invoke()
            templates?.invoke()
            model?.invoke()
            visualization?.invoke()
            if (clearDraft != null) {
                ComposerAddDivider(
                    pickPhotos != null ||
                        pickFiles != null ||
                        templates != null ||
                        profiles != null ||
                        model != null ||
                        visualization != null,
                )
                OkouActionRow(
                    stringResource(R.string.chat_options_clear_draft),
                    UiR.drawable.okou_ic_delete,
                    clearDraft,
                    Modifier.testTag("chat-options-clear"),
                    destructive = true,
                )
            }
        }
    }
}

/** The hairline between two groups of rows, which lie on the sheet itself. */
@Composable
private fun ComposerAddDivider(visible: Boolean) {
    if (visible)
        SettingsDivider(
            Modifier.padding(vertical = OkouSpace.xs),
            startInset = OkouListDefaults.RowEdge,
        )
}

/** The way to a page of its own, from the value it holds. */
@Composable
private fun ComposerPageRow(
    title: String,
    @DrawableRes icon: Int,
    value: String?,
    modifier: Modifier,
    enabled: Boolean,
    restoreFocus: Boolean,
    onFocusRestored: () -> Unit,
    onOpen: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    var positioned by remember { mutableStateOf(false) }
    LaunchedWhenInteractive(restoreFocus, positioned, enabled) {
        if (restoreFocus && positioned) {
            if (enabled) focus.requestFocus()
            onFocusRestored()
        }
    }
    OkouValueRow(
        title = title,
        value = value,
        modifier = modifier.onGloballyPositioned { positioned = true }.focusRequester(focus),
        leading = { OkouRowIcon(icon) },
        onClick = onOpen,
        enabled = enabled,
    )
}
