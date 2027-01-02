package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouActionTile
import ai.okou.android.designsystem.components.listsandrows.OkouActionRow
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouRowIcon
import ai.okou.android.designsystem.components.listsandrows.OkouValueRow
import ai.okou.android.designsystem.components.navigationandsearch.OkouSheetDefaults
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.composer.R
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.retainLivePageContent
import ai.okou.android.showFeedbackFailure
import ai.okou.android.state.ComposerOptionsPage
import ai.okou.android.state.ComposerOptionsPresentation
import ai.okou.android.state.rememberSavedKey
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
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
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
    occurrences: List<ChromeProfileOccurrence>,
    profileVisit: MutableState<ChromeProfileRequest?>,
    editFromOptions: (String?, (ComposerTextEdit) -> ComposerTextEdit?) -> Boolean,
    modelControls: ComposerModelControls? = null,
    conversationSnackbar: SnackbarHostState? = null,
    onOptionsFeedbackInOverlay: (Boolean) -> Unit = {},
    attachmentPickerActive: Boolean = false,
    preparingCamera: Boolean = false,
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
    var profileRequest by profileVisit
    val modelBackFocus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var restoreTrigger by remember { mutableStateOf(false) }
    var restoreEntry by remember { mutableStateOf<ComposerOptionsPage?>(null) }
    val interactive = LocalDestinationInteractive.current
    val lostEditor =
        hasDraft &&
            profileRequest == null &&
            (presentation.page != ComposerOptionsPage.Closed || presentation.restoreEditor) &&
            presentation.blockId != editorBlockId
    val editAvailable = editingEnabled && !lostEditor
    val page = if (editAvailable) presentation.page else ComposerOptionsPage.Closed
    val dismissRequested = dismissOptionsToken > 0 || dismissChatOptions
    val open =
        page != ComposerOptionsPage.Closed &&
            !dismissRequested &&
            rememberDestinationActivated() &&
            interactive
    val routeFeedback by rememberUpdatedState(onOptionsFeedbackInOverlay)
    val latestModelControls by rememberUpdatedState(modelControls)
    val modelOptionsOwner = modelControls?.optionsOwner
    if (open && modelOptionsOwner != null) {
        LifecycleResumeEffect(modelOptionsOwner) {
            val active = latestModelControls
            active?.setOptionsVisible(true)
            onPauseOrDispose { active?.setOptionsVisible(false) }
        }
    }
    if (!editAvailable || dismissRequested) {
        // A preview must leave the origin's dismissal pending for the active editor.
        LaunchedWhenInteractive(dismissOptionsToken, dismissChatOptions) {
            presentation = ComposerOptionsPresentation()
            restoreTrigger = false
            restoreEntry = null
            if (dismissChatOptions) onChatOptionsDismissed()
        }
    } else if (
        page == ComposerOptionsPage.Closed &&
            (restoreTrigger || presentation.restoreEditor) &&
            !attachmentPickerActive
    ) {
        LaunchedWhenInteractive(restoreTrigger, presentation.restoreEditor) {
            withFrameNanos {}
            if (presentation.page != ComposerOptionsPage.Closed) return@LaunchedWhenInteractive
            if (presentation.restoreEditor) {
                editorFocus.requestFocus()
                onRestoreEditor()
                if (presentation.restoreKeyboard) keyboard?.show()
            } else buttonFocus.restoreFocusIfKeyboard(inputMode)
            restoreTrigger = false
            presentation = ComposerOptionsPresentation()
        }
    }
    val catalogUnavailable = modelControls?.catalogUnavailable == true
    val showModel = showModelRow && (workspacePreparing || modelControls?.visible == true)
    val modelEnabled = modelControls?.enabled == true
    val canPickAttachments = pickAttachment != null && hasDraft
    val templates = composer.templates?.takeIf { target.suggestionId == null }
    val canBrowseTemplates = templates != null && templateEnabled
    val summary = visualization?.summary()
    val label =
        stringResource(
            if (preparingCamera) R.string.chat_attachment_camera else R.string.chat_options_open,
        )
    IconButton(
        onClick = onOpen,
        enabled =
            editAvailable &&
                !preparingCamera &&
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
                .semantics {
                    contentDescription = label
                    if (preparingCamera) progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                    else if (summary != null) stateDescription = summary
                },
    ) {
        if (preparingCamera) {
            OkouCircularProgressIndicator(
                Modifier.size(OkouIconSize.toolbar).clearAndSetSemantics {},
                strokeWidth = 2.dp,
            )
        } else {
            Icon(
                painterResource(UiR.drawable.okou_ic_add),
                contentDescription = null,
                modifier = Modifier.size(OkouIconSize.toolbar),
            )
        }
    }
    if (!open) return
    var returnToComputer by remember { mutableStateOf<ChromeProfileOccurrence?>(null) }
    val computers = chromeProfileMentions(composer.mentionSource?.chromeProfiles, occurrences)
    val request = profileRequest
    val profiles = request?.let { chromeProfileResult(composer, target, it) }
    val optionsScroll = rememberScrollState()
    val focusedModel = rememberSavedKey()
    val hasModelPicker = modelControls?.hasPicker == true
    val showingModels = page == ComposerOptionsPage.ModelList && hasModelPicker
    val showingModel = showingModels || page == ComposerOptionsPage.Model && hasModelPicker
    val showingVisualization =
        page == ComposerOptionsPage.Visualization && target.suggestionId == null
    val configuring = page == ComposerOptionsPage.TemplateSettings
    val showingTemplates = page == ComposerOptionsPage.Templates || configuring
    val showingSubpage = showingModel || showingVisualization || showingTemplates || request != null
    val templatePicker =
        if (showingTemplates && templates != null) rememberTemplatePickerState(templates) else null
    if (showingTemplates && templates != null && templateEnabled) {
        DisposableEffect(templates, target) { onDispose { templates.close() } }
        LifecycleResumeEffect(templates, target) {
            templates.show()
            onPauseOrDispose { templates.close(keepScheduledRetry = true) }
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
                !editFromOptions(presentation.blockId) {
                    it.insertTemplate(item.reference(presentation.pptx, theme))
                }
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
            returnToComputer = request.occurrence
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
            showingModels -> modelControls.listPageTitle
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
                    ChromeProfilePage(request.occurrence.computer.nameSnapshot, profiles) {
                        profileRequest =
                            ChromeProfileRequest(request.occurrence, request.destination)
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
                modelControls?.PickerContent(
                    listPage = entryPage == ComposerOptionsPage.ModelList,
                    openList = { list ->
                        presentation =
                            presentation.copy(
                                page =
                                    if (list) ComposerOptionsPage.ModelList
                                    else ComposerOptionsPage.Model,
                            )
                    },
                    focusedModel = focusedModel,
                    backFocus = modelBackFocus,
                )
            ComposerOptionsPage.Options ->
                ComposerAddPage(
                    takePhoto =
                        takePhoto?.let {
                            {
                                // Even a fast failure checks that the editor is uncovered.
                                close()
                                it()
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
                                computers.forEachIndexed { index, occurrence ->
                                    val name = occurrence.computer.title
                                    ComposerPageRow(
                                        stringResource(R.string.composer_chrome_profiles),
                                        UiR.drawable.okou_ic_computer,
                                        if (computers.size == 1) name else "${index + 1} · $name",
                                        Modifier,
                                        enabled = editingEnabled && !workspacePreparing,
                                        restoreFocus = returnToComputer == occurrence,
                                        onFocusRestored = { returnToComputer = null },
                                        onOpen = {
                                            val destination =
                                                composer.uiState.value
                                                    .entry(target)
                                                    .mentionDestination(target)
                                            profileRequest =
                                                ChromeProfileRequest(occurrence, destination)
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
                                        modelControls
                                            ?.takeIf { it.selectionKnown }
                                            ?.label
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
                            val occurrence = request.occurrence
                            if (
                                profileRequest === request &&
                                    choices.current() &&
                                    editFromOptions(occurrence.blockId) {
                                        if (it.content == occurrence.content)
                                            it.selectProfiles(occurrence.mention, choices.selected)
                                        else null
                                    }
                            ) {
                                profileRequest = null
                                presentation =
                                    presentation.copy(
                                        page = ComposerOptionsPage.Closed,
                                        restoreEditor = true,
                                        blockId = occurrence.blockId,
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

/**
 * iOS `ComposerAddSheet`: the camera tile, then the pickers as action rows, then Clear draft on its
 * own. A row whose action is null is left out. iOS fills the strip with recent photos; Android's
 * photo picker needs no permission, so the strip has the camera alone and All photos opens it.
 */
@Composable
fun ComposerAddPage(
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
                UiR.drawable.okou_ic_photo_camera,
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
    val row =
        if (restoreFocus) {
            val focus = remember { FocusRequester() }
            val inputMode = LocalInputModeManager.current
            var positioned by remember { mutableStateOf(false) }
            LaunchedWhenInteractive(enabled, enabled = positioned) {
                if (enabled) focus.restoreFocusIfKeyboard(inputMode)
                onFocusRestored()
            }
            modifier.onGloballyPositioned { positioned = true }.focusRequester(focus)
        } else modifier
    OkouValueRow(
        title = title,
        value = value,
        modifier = row,
        leading = { OkouRowIcon(icon) },
        onClick = onOpen,
        enabled = enabled,
    )
}
