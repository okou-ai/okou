package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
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
import ai.okou.android.designsystem.components.listsandrows.OkouValueRow
import ai.okou.android.designsystem.components.navigationandsearch.OkouSheetDefaults
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.settings.ModelPickerContent
import ai.okou.android.settings.ModelPickerPage
import ai.okou.android.state.ComposerOptionsPage
import ai.okou.android.state.ComposerOptionsPresentation
import ai.okou.android.state.rememberSettingsChoiceFocus
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect

private sealed interface ChatOptionsSheetPage {
    data object Options : ChatOptionsSheetPage

    data object Model : ChatOptionsSheetPage

    data object ModelList : ChatOptionsSheetPage
}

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
    openModelDirectly: Boolean = false,
    onDirectModelOpened: () -> Unit = {},
) {
    var presentation by options
    val modelFocus = remember { FocusRequester() }
    val modelBackFocus = remember { FocusRequester() }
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
    val showModel = showModelRow && (workspacePreparing || modelPicker?.visible == true)
    val modelEnabled = modelPicker?.enabled == true
    val canPickAttachments = pickAttachment != null && hasDraft
    fun openOptions(directModel: Boolean) {
        onOpen()
        presentation =
            ComposerOptionsPresentation(
                if (directModel) ComposerOptionsPage.Model else ComposerOptionsPage.Options,
                editorFocused,
                imeVisible,
                directModel = directModel,
                blockId = editorBlockId,
            )
        // The modal has its own window. Keep keyboard focus on the direct opener underneath.
        if (!directModel || editorFocused) focus.clearFocus()
        keyboard?.hide()
    }
    LaunchedWhenInteractive(openModelDirectly) {
        if (openModelDirectly) {
            if (editAvailable && modelPicker != null) openOptions(directModel = true)
            onDirectModelOpened()
        }
    }
    IconButton(
        onClick = { openOptions(directModel = false) },
        enabled =
            editAvailable &&
                (canPickAttachments ||
                    clearDraft != null && !workspacePreparing ||
                    showModel && modelEnabled),
        colors =
            IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
        modifier = Modifier.focusRequester(buttonFocus).size(48.dp).testTag("chat-options-button"),
    ) {
        // iOS OkouToolbarIcon("plus"): the 20 dp toolbar glyph in the label colour.
        Icon(
            painterResource(UiR.drawable.okou_ic_add),
            stringResource(R.string.chat_options_open),
            modifier = Modifier.size(OkouIconSize.toolbar),
        )
    }
    if (!open || dismissOptionsToken > 0 || dismissChatOptions) return
    val optionsScroll = rememberScrollState()
    val focusedModel = rememberSettingsChoiceFocus()
    val showingModels = page == ComposerOptionsPage.ModelList && modelPicker != null
    val showingModel = showingModels || page == ComposerOptionsPage.Model && modelPicker != null
    fun close() {
        restoreEntry = null
        restoreTrigger = !presentation.directModel || !modelEnabled
        presentation =
            if (presentation.restoreEditor)
                presentation.copy(page = ComposerOptionsPage.Closed, directModel = false)
            else ComposerOptionsPresentation()
    }
    fun back() {
        val current = presentation
        // A release can arrive after the page changes and before the modal recomposes.
        if (current.page != page) return
        if (current.directModel && page == ComposerOptionsPage.Model) {
            close()
            return
        }
        when (page) {
            ComposerOptionsPage.ModelList ->
                presentation = current.copy(page = ComposerOptionsPage.Model)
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
            showingModels -> stringResource(SettingsR.string.settings_model_list)
            showingModel -> stringResource(R.string.composer_model_settings)
            else -> stringResource(R.string.chat_options_title)
        }
    val currentSheetPage =
        when {
            showingModels -> ChatOptionsSheetPage.ModelList
            showingModel -> ChatOptionsSheetPage.Model
            else -> ChatOptionsSheetPage.Options
        }
    val pageContent: @Composable ColumnScope.(ChatOptionsSheetPage) -> Unit = { entryPage ->
        when (entryPage) {
            ChatOptionsSheetPage.Model,
            ChatOptionsSheetPage.ModelList ->
                ChatOptionsModelPage(
                    page =
                        if (entryPage == ChatOptionsSheetPage.ModelList) ModelPickerPage.Models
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
            ChatOptionsSheetPage.Options ->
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
                    clearDraft =
                        clearDraft?.let {
                            {
                                it()
                                close()
                            }
                        },
                    model =
                        if (!showModel) null
                        else
                            { ->
                                ComposerModelRow(
                                    modelPicker,
                                    enabled = modelEnabled,
                                    unavailable = catalogUnavailable,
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
        if (currentSheetPage == ChatOptionsSheetPage.Options) MaterialTheme.colorScheme.background
        else OkouSheetDefaults.containerColor
    SettingsSheet(
        page = currentSheetPage,
        pageKey = { entryPage ->
            when (entryPage) {
                ChatOptionsSheetPage.Options -> ComposerOptionsPage.Options.name
                ChatOptionsSheetPage.Model -> ComposerOptionsPage.Model.name
                ChatOptionsSheetPage.ModelList -> ComposerOptionsPage.ModelList.name
            }
        },
        pageDepth = { entryPage ->
            when (entryPage) {
                ChatOptionsSheetPage.Options -> 0
                ChatOptionsSheetPage.Model -> 1
                ChatOptionsSheetPage.ModelList -> 2
            }
        },
        title = title,
        onDismiss = { close() },
        modifier = Modifier.testTag(if (showingModel) "model-picker" else "connector-sheet"),
        pageRetainedScroll = { entryPage ->
            when (entryPage) {
                ChatOptionsSheetPage.Options -> optionsScroll
                ChatOptionsSheetPage.Model,
                ChatOptionsSheetPage.ModelList -> null
            }
        },
        animateSize = true,
        fullScreenInShortWindow = true,
        onBack = if (showingModel) ({ back() }) else null,
        backFocus = modelBackFocus.takeIf { showingModel },
        feedback = conversationSnackbar?.let { SettingsSheetFeedback(it, manageTimeout = false) },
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
            if (model != null) {
                ComposerAddDivider(pickPhotos != null || pickFiles != null)
                model()
            }
            if (clearDraft != null) {
                ComposerAddDivider(pickPhotos != null || pickFiles != null || model != null)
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

/** The way to the model while the window is too short for the composer's own control. */
@Composable
private fun ComposerModelRow(
    picker: ChatModelPickerState?,
    enabled: Boolean,
    unavailable: Boolean,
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
        title = stringResource(R.string.chat_options_model),
        value =
            if (unavailable) stringResource(UiR.string.chat_list_first_load_failed)
            else picker?.takeIf { it.selectionKnown }?.label().orEmpty(),
        modifier =
            Modifier.onGloballyPositioned { positioned = true }
                .focusRequester(focus)
                .testTag("chat-options-model")
                .semantics { if (unavailable) liveRegion = LiveRegionMode.Polite },
        onClick = onOpen,
        enabled = enabled,
    )
}
