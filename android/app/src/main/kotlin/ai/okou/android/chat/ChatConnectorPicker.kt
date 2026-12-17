package ai.okou.android.chat

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentIllustrationLayout
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.PaneFeedback
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetFeedbackPlacement
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.ComposerWorkflowsItem
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import ai.okou.android.connectors.ChatConnectorOptions
import ai.okou.android.connectors.ConnectorAccountPolicyRow
import ai.okou.android.connectors.ConnectorAccountTarget
import ai.okou.android.connectors.ConnectorButton
import ai.okou.android.connectors.ConnectorButtonTreatment
import ai.okou.android.connectors.ConnectorChevron
import ai.okou.android.connectors.ConnectorDirectoryRow
import ai.okou.android.connectors.ConnectorDirectorySkeleton
import ai.okou.android.connectors.ConnectorNavigationRow
import ai.okou.android.connectors.ConnectorReadFailure
import ai.okou.android.connectors.ConnectorReadFailureContent
import ai.okou.android.connectors.ConnectorSavedAccount
import ai.okou.android.connectors.ConnectorSkeleton
import ai.okou.android.connectors.connectorAccountStatus
import ai.okou.android.connectors.connectorBodyType
import ai.okou.android.connectors.connectorFeedbackType
import ai.okou.android.connectors.connectorPolicyFailureError
import ai.okou.android.connectors.label
import ai.okou.android.connectors.needsAttention
import ai.okou.android.connectors.notice
import ai.okou.android.connectors.rememberShownPolicyFailures
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentSettingsSheetBodyHeight
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.isFreshMemorySnapshot
import ai.okou.android.isShortWindowHeight
import ai.okou.android.paneReadError
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.retainLivePageContent
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.settings.ModelPickerContent
import ai.okou.android.settingsRowClickable
import ai.okou.android.state.ComposerOptionsPage
import ai.okou.android.state.ComposerOptionsPresentation
import ai.okou.android.state.rememberComposerOptions
import ai.okou.android.state.rememberSettingsChoiceFocus
import androidx.annotation.StringRes
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle

private sealed interface ChatOptionsSheetPage {
    data object Options : ChatOptionsSheetPage

    data object Workflow : ChatOptionsSheetPage

    data object Model : ChatOptionsSheetPage

    data object Connectors : ChatOptionsSheetPage

    data class ConnectorAccounts(val slug: String?) : ChatOptionsSheetPage
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatConnectorOptionsButton(
    options: ChatConnectorOptions?,
    composer: ChatComposerModel,
    hasDraft: Boolean,
    target: ComposerTarget,
    editorFocused: Boolean,
    editorFocus: FocusRequester,
    manageConnectors: (ConnectorAccountTarget?) -> Unit,
    defaultModel: DefaultModelSettings? = null,
    modelPicker: ChatModelPickerState? = null,
    conversationSnackbar: SnackbarHostState? = null,
    onOptionsFeedbackInOverlay: (Boolean) -> Unit = {},
    onConnectorFeedbackInSheet: (Boolean) -> Unit = {},
    attachmentPickerActive: Boolean = false,
    pickAttachment: ((photos: Boolean) -> Unit)? = null,
    takePhoto: (() -> Unit)? = null,
    recordVoice: (() -> Unit)? = null,
    selectWorkflow: ((ComposerWorkflowsItem) -> Unit)? = null,
    buttonFocus: FocusRequester = remember { FocusRequester() },
    workspacePreparing: Boolean = false,
    editAvailable: Boolean = true,
    dismissOptionsToken: Int = 0,
    dismissChatOptions: Boolean = false,
    onChatOptionsDismissed: () -> Unit = {},
    onOpen: () -> Unit,
    onRestoreEditor: () -> Unit,
    openModelDirectly: Boolean = false,
    onDirectModelOpened: () -> Unit = {},
    openConnectorPermissions: ((String) -> Unit)? = null,
    restoreConnectorPermissionFocus: (() -> Unit)? = null,
) {
    var presentation by rememberComposerOptions(target.key)
    val entryFocus = remember { FocusRequester() }
    val modelFocus = remember { FocusRequester() }
    val modelBackFocus = remember { FocusRequester() }
    val workflowFocus = remember { FocusRequester() }
    val accountFocus = remember { FocusRequester() }
    val permissionsFocus = remember { FocusRequester() }
    val manageFocus = remember { FocusRequester() }
    val focus = LocalFocusManager.current
    val inputMode = LocalInputModeManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val imeVisible = WindowInsets.isImeVisible
    var restoreTrigger by remember { mutableStateOf(false) }
    var restoreEntry by remember { mutableStateOf<ComposerOptionsPage?>(null) }
    var restoredAccount by remember { mutableStateOf<String?>(null) }
    val overviewScroll = rememberScrollState()
    val accountsScroll = key(presentation.connectorSlug) { rememberScrollState() }
    val readAnnouncements = remember(options, target.key) { PaneReadAnnouncements() }
    val connectorSnackbar = remember(options, target.key) { SnackbarHostState() }
    val interactive = LocalDestinationInteractive.current
    val page = if (editAvailable) presentation.page else ComposerOptionsPage.Closed
    val activated = rememberDestinationActivated(page != ComposerOptionsPage.Closed)
    val open = interactive && page != ComposerOptionsPage.Closed && activated
    val routeFeedback by rememberUpdatedState(onOptionsFeedbackInOverlay)
    val routeConnectorFeedback by rememberUpdatedState(onConnectorFeedbackInSheet)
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
            restoredAccount = null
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
    val conversationModel = modelPicker?.conversation
    val selectedId = modelPicker?.selectedId
    val choice = modelPicker?.choice
    val showModel = workspacePreparing || modelPicker?.visible == true
    val modelChoices = modelPicker?.choices
    val modelEnabled = modelPicker?.enabled == true

    val canPickAttachments = pickAttachment != null && hasDraft
    val canBrowseWorkflows = selectWorkflow != null && hasDraft
    val showConnectors = workspacePreparing || options != null

    fun openOptions(directModel: Boolean) {
        onOpen()
        presentation =
            ComposerOptionsPresentation(
                if (directModel) ComposerOptionsPage.Model else ComposerOptionsPage.Options,
                editorFocused,
                imeVisible,
                directModel = directModel,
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
                (canPickAttachments || canBrowseWorkflows || modelEnabled || options != null),
        colors =
            IconButtonDefaults.iconButtonColors(
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        modifier = Modifier.focusRequester(buttonFocus).size(48.dp).testTag("chat-options-button"),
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
    val showingOverview = page == ComposerOptionsPage.Connectors
    val showingAccounts = page == ComposerOptionsPage.ConnectorAccounts
    val showingConnectors = showingOverview || showingAccounts
    val showingSubpage = showingWorkflow || showingModel || showingConnectors
    if (showingConnectors) {
        SideEffect { routeConnectorFeedback(true) }
        DisposableEffect(Unit) {
            routeConnectorFeedback(true)
            onDispose { routeConnectorFeedback(false) }
        }
    }
    val state = options?.state?.collectAsStateWithLifecycle()?.value
    val resumed = rememberDestinationResumed()
    SideEffect {
        if (resumed) {
            readAnnouncements.retain(
                listOfNotNull(state?.overview?.failureRound) +
                    state?.details.orEmpty().values.mapNotNull { it.accounts.failureRound },
            )
        }
    }
    val overview = state?.overview
    val overviewData = overview?.data
    val overviewConfirmed = overview?.confirmedAt != null
    val slug = presentation.connectorSlug
    val summary = overviewData?.find { it.entry.slug == slug }
    val detail = state?.details?.get(slug)
    val reading = detail?.accounts
    val rows = reading?.data
    val showPermissions =
        summary?.hasPermissions == true && !rows.isNullOrEmpty() && openConnectorPermissions != null
    val hasReadContent =
        showingOverview && overviewData != null ||
            showingAccounts && summary != null && rows != null
    fun coldFailureFor(entryPage: ChatOptionsSheetPage): ConnectorReadFailure? =
        when (entryPage) {
            ChatOptionsSheetPage.Connectors -> if (overviewData == null) overview?.failure else null
            is ChatOptionsSheetPage.ConnectorAccounts -> {
                val pageSummary = overviewData?.find { it.entry.slug == entryPage.slug }
                val pageReading = state?.details?.get(entryPage.slug)?.accounts
                if (pageReading?.data == null || pageSummary == null) {
                    pageReading?.failure ?: overview?.failure.takeUnless { overviewConfirmed }
                } else null
            }
            else -> null
        }

    val readNotice =
        when {
            showingOverview && overviewData != null -> overview.notice()
            showingAccounts && summary != null && rows != null -> reading.notice()
            else -> null
        }
    val policyFailure =
        state?.policyFailures?.firstOrNull { it.value.origin.composerTargetKey == target.key }
    if (showingConnectors) {
        val shownPolicyFailures = options?.let {
            rememberShownPolicyFailures(it::dismissPolicyFailure)
        }
        key(page, slug.takeIf { showingAccounts }) {
            readAnnouncements.RetireOnExit(listOfNotNull(readNotice?.order))
        }
        PaneFeedback(
            listOf(
                readNotice
                    ?.takeIf { hasReadContent }
                    ?.let {
                        paneReadError(it.order, it.message, readAnnouncements, connectorSnackbar)
                    },
                shownPolicyFailures?.let {
                    connectorPolicyFailureError(policyFailure, connectorSnackbar, it)
                },
            ),
        )
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(options, open, showingConnectors, state?.revision, lifecycle) {
        if (open && showingConnectors && options != null)
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                options.showOverview(opening = false)
            }
    }
    LaunchedEffect(
        options,
        open,
        showingAccounts,
        summary,
        overviewConfirmed,
        state?.revision,
        lifecycle,
    ) {
        if (open && showingAccounts && options != null && summary != null && overviewConfirmed)
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                options.showAccounts(summary.entry.slug, opening = false)
            }
    }

    fun returnToConnectorOverview() {
        restoreConnectorPermissionFocus?.invoke()
        restoreEntry = ComposerOptionsPage.ConnectorAccounts
        presentation =
            presentation.copy(
                page = ComposerOptionsPage.Connectors,
                returnAccount = null,
            )
    }

    fun close() {
        restoreConnectorPermissionFocus?.invoke()
        restoreEntry = null
        restoreTrigger = !presentation.directModel || !modelEnabled
        presentation =
            presentation.copy(
                page = ComposerOptionsPage.Closed,
                returnAccount = null,
                connectorSlug = null,
                directModel = false,
            )
    }

    fun back() {
        val current = presentation
        // A release can arrive after the page changes and before the modal recomposes.
        if (current.page != page || current.connectorSlug != slug) return
        if (current.directModel && page == ComposerOptionsPage.Model) {
            close()
            return
        }
        when (page) {
            ComposerOptionsPage.ConnectorAccounts -> returnToConnectorOverview()
            ComposerOptionsPage.Connectors,
            ComposerOptionsPage.Workflow,
            ComposerOptionsPage.Model -> {
                restoreEntry = page
                presentation =
                    current.copy(
                        page = ComposerOptionsPage.Options,
                        returnAccount = null,
                        connectorSlug = null,
                    )
            }
            else -> close()
        }
    }

    fun openDirectory(account: ConnectorAccountTarget?) {
        presentation = presentation.copy(returnAccount = account?.connectionId.orEmpty())
        manageConnectors(account)
    }

    val returnAccount = presentation.returnAccount
    val accountToFocus = returnAccount ?: restoredAccount
    val focusAccount = accountToFocus?.takeIf { id -> rows?.any { it.id == id } == true }
    val serviceFocus = remember { FocusRequester() }
    LaunchedEffect(showingAccounts, rows, returnAccount) {
        if (showingAccounts && rows != null && returnAccount != null) {
            withFrameNanos {}
            if (focusAccount != null) accountFocus.requestFocus()
            restoredAccount = returnAccount
            presentation = presentation.copy(returnAccount = null)
        }
    }
    LaunchedEffect(showingAccounts, overviewData, slug) {
        if (showingAccounts && overviewData != null && summary == null) returnToConnectorOverview()
    }
    LaunchedEffect(showingAccounts, rows, showPermissions, restoreConnectorPermissionFocus) {
        if (
            restoreConnectorPermissionFocus != null &&
                (!showingAccounts || (rows != null && !showPermissions))
        ) {
            restoreConnectorPermissionFocus()
        }
    }
    LaunchedEffect(showingOverview, overviewData, restoreEntry, returnAccount) {
        val returning =
            restoreEntry == ComposerOptionsPage.ConnectorAccounts || returnAccount != null
        if (showingOverview && overviewData != null && returning) {
            withFrameNanos {}
            if (summary != null && restoreEntry == ComposerOptionsPage.ConnectorAccounts)
                serviceFocus.requestFocus()
            else manageFocus.requestFocus()
            restoreEntry = null
            presentation = presentation.copy(returnAccount = null)
        }
    }

    val sheetFeedback = connectorSnackbar.takeIf { showingConnectors }
    val feedbackInOptions =
        conversationSnackbar != null &&
            (!showingConnectors ||
                (conversationSnackbar.currentSnackbarData != null &&
                    sheetFeedback?.currentSnackbarData == null &&
                    policyFailure == null))
    if (feedbackInOptions) {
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
            showingAccounts ->
                summary?.entry?.name ?: stringResource(ConnectorsR.string.connector_title)
            showingOverview -> stringResource(ConnectorsR.string.connector_title)
            else -> stringResource(R.string.chat_options_title)
        }
    val currentSheetPage =
        when {
            showingWorkflow -> ChatOptionsSheetPage.Workflow
            showingModel -> ChatOptionsSheetPage.Model
            showingOverview -> ChatOptionsSheetPage.Connectors
            showingAccounts -> ChatOptionsSheetPage.ConnectorAccounts(slug)
            else -> ChatOptionsSheetPage.Options
        }
    val footer: (@Composable () -> Unit)? =
        if (showingOverview) {
            {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    ConnectorButton(
                        stringResource(R.string.chat_connector_manage),
                        onClick = { openDirectory(null) },
                        modifier =
                            Modifier.focusRequester(manageFocus).testTag("chat-connector-manage"),
                        treatment = ConnectorButtonTreatment.Text,
                    )
                }
            }
        } else null
    val pageContent: @Composable ColumnScope.(ChatOptionsSheetPage) -> Unit = { entryPage ->
        when (entryPage) {
            ChatOptionsSheetPage.Workflow -> {
                val catalog = workflowCatalog
                if (catalog != null && selectWorkflow != null) {
                    ComposerWorkflowPickerContent(
                        catalog,
                        rememberComposerSuggestionPickerState(),
                    ) { workflow ->
                        selectWorkflow(workflow)
                        restoreEntry = null
                        presentation =
                            presentation.copy(
                                page = ComposerOptionsPage.Closed,
                                restoreEditor = true,
                            )
                    }
                }
            }
            ChatOptionsSheetPage.Model -> {
                val picker = modelPicker
                if (picker != null) {
                    val selection = picker.selection
                    ModelPickerContent(
                        choices = modelChoices,
                        selectedId = selectedId,
                        selectionKnown = picker.selectionKnown,
                        effort = choice?.let { selection.effortFor(it) },
                        fast = selection.fast && choice?.fastMultiplier != null,
                        select = { id ->
                            val selectedChoice = modelChoices?.firstOrNull {
                                it.id == id && it.canSelect
                            }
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
                                            selection.withModel(
                                                it,
                                                fast = id == selectedId && selection.fast,
                                            )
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
                                            // Another client may have selected a speed since we saw
                                            // Standard.
                                            null ->
                                                choice.fastMultiplier != null ||
                                                    choice.supportsUltrafast
                                        }
                                    conversationModel.chats.saveConversationModel(
                                        conversationModel.confirmed.id,
                                        choice.id,
                                        effort,
                                        fast = if (preserveServerTier) null else false,
                                    )
                                }
                            }
                        },
                        selectFast = { enabled ->
                            if (choice?.fastMultiplier != null) {
                                if (conversationModel == null)
                                    composer.editDraftModel(
                                        target,
                                        selection.withModel(choice, fast = enabled),
                                    )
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
                        backFocus = modelBackFocus,
                        catalogUnavailable = catalogUnavailable,
                        catalogReadStartedAt = modelState?.catalogReadStartedAt,
                    )
                }
            }
            ChatOptionsSheetPage.Options -> {
                var positioned by remember { mutableStateOf(false) }
                LaunchedWhenInteractive(restoreEntry, positioned, modelEnabled) {
                    if (restoreEntry != null && positioned) {
                        if (restoreEntry == ComposerOptionsPage.Model && modelEnabled)
                            modelFocus.requestFocus()
                        else if (
                            restoreEntry == ComposerOptionsPage.Workflow && selectWorkflow != null
                        )
                            workflowFocus.requestFocus()
                        else if (options != null) entryFocus.requestFocus()
                        restoreEntry = null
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
                                close()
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
                                    close()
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
                                close()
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
                                    close()
                                    recordVoice()
                                },
                                modifier = Modifier.testTag("chat-options-voice"),
                                enabled = canPickAttachments,
                                icon = R.drawable.ic_mic,
                                chevron = false,
                            )
                        }
                        if (showModel || showConnectors || selectWorkflow != null)
                            HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    }
                    if (selectWorkflow != null) {
                        ChatOptionsHeading(R.string.composer_workflow_references)
                        ConnectorOptionRow(
                            stringResource(R.string.composer_workflow_title),
                            onClick = {
                                presentation =
                                    presentation.copy(page = ComposerOptionsPage.Workflow)
                            },
                            modifier =
                                Modifier.focusRequester(workflowFocus)
                                    .testTag("chat-options-workflows"),
                            enabled = canBrowseWorkflows,
                            icon = UiR.drawable.okou_ic_account_tree,
                        )
                        if (showModel || showConnectors)
                            HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    }
                    if (showModel || showConnectors)
                        ChatOptionsHeading(R.string.chat_options_settings)
                    if (showModel) {
                        val label = modelPicker?.takeIf { it.selectionKnown }?.label()
                        val status =
                            if (catalogUnavailable)
                                stringResource(UiR.string.chat_list_first_load_failed)
                            else null
                        ConnectorOptionRow(
                            stringResource(R.string.chat_options_model),
                            onClick = {
                                presentation = presentation.copy(page = ComposerOptionsPage.Model)
                            },
                            modifier =
                                Modifier.focusRequester(modelFocus)
                                    .testTag("chat-options-model")
                                    .semantics {
                                        if (catalogUnavailable) liveRegion = LiveRegionMode.Polite
                                    },
                            enabled = modelEnabled,
                            icon = UiR.drawable.okou_ic_memory,
                            // An empty string reserves the supporting line while reads are pending.
                            supportingText = listOfNotNull(label, status).joinToString(" · "),
                        )
                    }
                    if (showConnectors)
                        ConnectorOptionRow(
                            stringResource(ConnectorsR.string.connector_title),
                            onClick = {
                                options?.showOverview(opening = true)
                                presentation =
                                    presentation.copy(
                                        page = ComposerOptionsPage.Connectors,
                                        connectorSlug = null,
                                    )
                            },
                            modifier =
                                Modifier.focusRequester(entryFocus)
                                    .testTag("chat-options-connectors"),
                            enabled = options != null,
                        )
                }
            }
            ChatOptionsSheetPage.Connectors -> {
                when {
                    overviewData == null ->
                        ChatConnectorReadPlaceholder(
                            coldFailureFor(entryPage),
                            ConnectorsR.string.connector_load_failed,
                            failureTitle = ConnectorsR.string.connector_load_failed_title,
                        ) {
                            if (rememberContentReadSkeleton(overview?.startedAt)) {
                                ConnectorDirectorySkeleton(
                                    recommended = false,
                                    containerColor = Color.Transparent,
                                    segmented = false,
                                )
                            }
                        }
                    overviewData.isEmpty() ->
                        ContentEmpty(
                            ConnectorsR.string.connector_empty_connected,
                            currentSettingsSheetBodyHeight(),
                            illustrationLayout = ContentIllustrationLayout.Panel,
                        )
                    else ->
                        Column {
                            for (service in overviewData) {
                                val entry = service.entry
                                key(entry.slug) {
                                    val knownAccounts =
                                        state.details[entry.slug]
                                            ?.accounts
                                            ?.takeIf { it.confirmedAt.isFreshMemorySnapshot() }
                                            ?.data
                                            .orEmpty()
                                    val accountIds =
                                        service.accounts.mapTo(mutableSetOf()) { it.connectionId }
                                    ConnectorDirectoryRow(
                                        entry = entry,
                                        accounts = knownAccounts.filter { it.id in accountIds },
                                        accountCount = service.accounts.size,
                                        showDescription = false,
                                        selected = false,
                                        containerColor = Color.Transparent,
                                        open = {
                                            options.showAccounts(entry.slug, opening = true)
                                            presentation =
                                                presentation.copy(
                                                    page = ComposerOptionsPage.ConnectorAccounts,
                                                    connectorSlug = entry.slug,
                                                )
                                        },
                                        modifier =
                                            (if (entry.slug == slug)
                                                    Modifier.focusRequester(serviceFocus)
                                                else Modifier)
                                                .testTag("chat-connector-service-${entry.slug}"),
                                    )
                                }
                            }
                        }
                }
            }
            is ChatOptionsSheetPage.ConnectorAccounts -> {
                val pageInteractive = LocalDestinationInteractive.current
                val pageSlug = entryPage.slug
                val pageSummary =
                    retainLivePageContent(
                        pageInteractive,
                        overviewData?.find { it.entry.slug == pageSlug },
                    )
                val pageDetail =
                    retainLivePageContent(pageInteractive, state?.details?.get(pageSlug))
                val pageReading = pageDetail?.accounts
                val pageRows = pageReading?.data
                val pageColdFailure =
                    retainLivePageContent(pageInteractive, coldFailureFor(entryPage))
                val pageShowPermissions =
                    pageSummary?.hasPermissions == true &&
                        !pageRows.isNullOrEmpty() &&
                        openConnectorPermissions != null
                if (pageRows == null || pageSummary == null) {
                    ChatConnectorReadPlaceholder(
                        pageColdFailure,
                        UiR.string.connector_accounts_failed,
                    ) {
                        ConnectorSkeleton(
                            stringResource(ConnectorsR.string.connector_loading_accounts),
                            rows = 2,
                            visible = rememberContentReadSkeleton(pageReading?.startedAt),
                        )
                    }
                } else {
                    val serviceSlug = pageSummary.entry.slug
                    ConnectorOptionFeedback(ConnectorsR.string.connector_access_scope)
                    if (pageRows.isEmpty())
                        ConnectorOptionFeedback(ConnectorsR.string.connector_empty_connected)
                    val policies = pageDetail.policies
                    Column {
                        for (row in pageRows) {
                            key(row.id) {
                                val id = row.id
                                ChatConnectorRow(
                                    row.copy(
                                        policy =
                                            state?.displayedPolicy(
                                                serviceSlug,
                                                id,
                                                policies.data?.get(id),
                                            ) ?: row.policy,
                                    ),
                                    modifier =
                                        if (id == focusAccount)
                                            Modifier.focusRequester(accountFocus)
                                        else Modifier,
                                    onPolicy = {
                                        options?.savePolicy(target.key, serviceSlug, id, it)
                                    },
                                    onRepair = {
                                        openDirectory(ConnectorAccountTarget(serviceSlug, id))
                                    },
                                )
                            }
                        }
                    }
                    if (policies.failure != null)
                        ConnectorOptionFeedback(R.string.chat_connector_policies_failed)
                    if (pageShowPermissions) {
                        HorizontalDivider(Modifier.padding(vertical = 4.dp))
                        val returnFocus =
                            if (pageInteractive && restoreConnectorPermissionFocus != null) {
                                Modifier.onGloballyPositioned { coordinates ->
                                    if (
                                        coordinates.isAttached &&
                                            (inputMode.inputMode != InputMode.Keyboard ||
                                                permissionsFocus.requestFocus())
                                    ) {
                                        restoreConnectorPermissionFocus()
                                    }
                                }
                            } else Modifier
                        ConnectorNavigationRow(
                            onClick = { openConnectorPermissions(serviceSlug) },
                            modifier =
                                Modifier.focusRequester(permissionsFocus)
                                    .then(returnFocus)
                                    .testTag("chat-connector-permissions"),
                        ) {
                            Text(stringResource(ConnectorsR.string.connector_permissions))
                        }
                    }
                }
            }
        }
    }

    val actionFeedback = conversationSnackbar.takeIf { feedbackInOptions }
    SettingsSheet(
        page = currentSheetPage,
        pageKey = { entryPage ->
            when (entryPage) {
                ChatOptionsSheetPage.Options -> ComposerOptionsPage.Options.name
                ChatOptionsSheetPage.Workflow -> ComposerOptionsPage.Workflow.name
                ChatOptionsSheetPage.Model -> ComposerOptionsPage.Model.name
                ChatOptionsSheetPage.Connectors -> ComposerOptionsPage.Connectors.name
                is ChatOptionsSheetPage.ConnectorAccounts ->
                    "${ComposerOptionsPage.ConnectorAccounts.name}:${entryPage.slug}"
            }
        },
        pageDepth = { entryPage ->
            when (entryPage) {
                ChatOptionsSheetPage.Options -> 0
                ChatOptionsSheetPage.Workflow,
                ChatOptionsSheetPage.Model,
                ChatOptionsSheetPage.Connectors -> 1
                is ChatOptionsSheetPage.ConnectorAccounts -> 2
            }
        },
        title = title,
        onDismiss = { close() },
        modifier = Modifier.testTag(if (showingModel) "model-picker" else "connector-sheet"),
        actions = footer,
        pinActions = true,
        pageRetainedScroll = { entryPage ->
            when (entryPage) {
                ChatOptionsSheetPage.Options -> optionsScroll
                ChatOptionsSheetPage.Connectors -> overviewScroll
                is ChatOptionsSheetPage.ConnectorAccounts -> accountsScroll
                ChatOptionsSheetPage.Workflow,
                ChatOptionsSheetPage.Model -> null
            }
        },
        animateSize = true,
        pageCenterCompactContent = { entryPage ->
            val failure = coldFailureFor(entryPage)
            failure == ConnectorReadFailure.Network || failure == ConnectorReadFailure.Sustained
        },
        fullScreenInShortWindow = true,
        onBack = if (showingSubpage) ({ back() }) else null,
        backFocus = modelBackFocus.takeIf { showingModel },
        feedback =
            actionFeedback?.let { SettingsSheetFeedback(it, manageTimeout = false) }
                ?: sheetFeedback?.let {
                    SettingsSheetFeedback(
                        it,
                        if (isShortWindowHeight()) SettingsSheetFeedbackPlacement.BodyOverlay
                        else SettingsSheetFeedbackPlacement.OutsidePanel,
                    )
                },
        content = pageContent,
    )
}

@Composable
private fun ChatConnectorReadPlaceholder(
    failure: ConnectorReadFailure?,
    @StringRes unavailable: Int,
    @StringRes failureTitle: Int = UiR.string.chat_list_first_load_failed,
    skeleton: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxWidth().heightIn(min = 160.dp), propagateMinConstraints = true) {
        if (failure == null) skeleton()
        else
            ConnectorReadFailureContent(
                failure,
                unavailable,
                if (failure == ConnectorReadFailure.Unavailable)
                    Modifier.padding(horizontal = 16.dp)
                else Modifier,
                ContentIllustrationLayout.Panel,
                failureTitle = failureTitle,
            )
    }
}

@Composable
private fun ChatOptionsHeading(label: Int) {
    Text(
        stringResource(label),
        modifier = Modifier.padding(start = 16.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ChatConnectorRow(
    account: ConnectorSavedAccount,
    modifier: Modifier,
    onPolicy: (ConnectorAccountPolicyRequestPolicy) -> Unit,
    onRepair: () -> Unit,
) {
    val label = account.label()
    val identity = account.identity?.takeIf { it != label }
    when {
        account.status.needsAttention ->
            ConnectorNavigationRow(
                onClick = onRepair,
                modifier = modifier.testTag("chat-connector-repair-${account.id}"),
                supportingContent = {
                    Column {
                        if (identity != null) Text(identity)
                        Text(
                            connectorAccountStatus(account),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
            ) {
                Text(label)
            }
        else ->
            ConnectorAccountPolicyRow(
                title = label,
                policy = account.policy,
                enabled = true,
                update = onPolicy,
                modifier =
                    if (account.policy == null && modifier != Modifier) modifier.focusable()
                    else modifier,
                identity = identity,
            )
    }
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
            Text(title, color = primaryColor, style = connectorBodyType())
            supportingText?.let {
                Text(
                    it,
                    style = connectorFeedbackType(),
                    color = secondaryColor,
                )
            }
        }
        if (chevron) {
            CompositionLocalProvider(LocalContentColor provides secondaryColor) {
                ConnectorChevron()
            }
        }
    }
}

@Composable
private fun ConnectorOptionFeedback(message: Int, modifier: Modifier = Modifier) {
    Text(
        stringResource(message),
        modifier.padding(horizontal = 16.dp).semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = connectorFeedbackType(),
    )
}
