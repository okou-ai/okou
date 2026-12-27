package ai.okou.android.connectors

import ai.okou.android.FormFieldValidation
import ai.okou.android.LatestCopyJob
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFooter
import ai.okou.android.OkouFormLabel
import ai.okou.android.OkouFormLayout
import ai.okou.android.OkouOutlinedSecureTextField
import ai.okou.android.OkouOutlinedSelectionField
import ai.okou.android.OkouOutlinedTextField
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.WorkspaceFormPaneLayout
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.chat.ConversationTextAction
import ai.okou.android.chat.TrustedPlatformUrls
import ai.okou.android.collectFocusedSelection
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.okouFoldTurn
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.connectors.R
import ai.okou.android.okouAnimateContentSize
import ai.okou.android.pageGround
import ai.okou.android.restoreFormSelection
import ai.okou.android.showFeedbackFailure
import ai.okou.android.showFeedbackResult
import ai.okou.android.state.rememberSavedBoolean
import ai.okou.android.workspaceDetailHorizontalInset
import ai.okou.android.workspaceDetailTopPadding
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.drop
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun customConnectorOAuthRedirectUrl(
    webOrigin: String = TrustedPlatformUrls.defaultWebOrigin,
): String {
    val trimmed = webOrigin.trim()
    val parsed = trimmed.toHttpUrlOrNull()
    return parsed
        ?.newBuilder()
        ?.encodedPath("/connectors/custom/callback")
        ?.query(null)
        ?.fragment(null)
        ?.build()
        ?.toString() ?: "${trimmed.trimEnd('/')}/connectors/custom/callback"
}

@Composable
internal fun CustomConnectorEditorScreen(
    model: ConnectorModel,
    editorState: CustomConnectorEditorState,
    wide: Boolean,
    actionsEnabled: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    webOrigin: String = TrustedPlatformUrls.defaultWebOrigin,
    pendingExit: (() -> Unit)? = null,
    onDismissPendingExit: () -> Unit = {},
    handleCleanCreateBack: Boolean = false,
    onPickIcon: (((Uri?) -> Unit) -> Unit)? = null,
    normalizeIcon: (suspend (Uri) -> CustomConnectorIconResult)? = null,
) {
    val session = editorState.session
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val coroutineScope = rememberCoroutineScope()
    val copyJob = remember { LatestCopyJob() }
    val copySnackbar = remember(session) { SnackbarHostState() }
    DisposableEffect(copyJob) { onDispose { copyJob.cancel() } }

    val window = LocalActivity.current?.window
    val protectClientSecret =
        LocalDestinationInteractive.current &&
            session.authMode == CustomConnectorAuthMode.OAuth &&
            session.oauthClientAuth != CustomConnectorOAuthTokenEndpointAuthMethod.None
    DisposableEffect(window, protectClientSecret) {
        if (window == null || !protectClientSecret) {
            onDispose {}
        } else {
            val hadSecure =
                (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
            if (!hadSecure) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            onDispose {
                if (!hadSecure) {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }
        }
    }

    val editable = actionsEnabled && !editorState.saving && !editorState.editAccessLost
    val inset = workspaceDetailHorizontalInset(wide)
    val topPadding = workspaceDetailTopPadding(wide)
    val redirectUrl = remember(webOrigin) { customConnectorOAuthRedirectUrl(webOrigin) }
    val copiedRedirectMessage = stringResource(R.string.connector_custom_oauth_redirect_copied)
    val failedRedirectMessage = stringResource(R.string.connector_custom_oauth_redirect_copy_failed)

    val appContext = context.applicationContext
    val effectiveNormalize: suspend (Uri) -> CustomConnectorIconResult =
        normalizeIcon ?: { uri -> normalizeCustomConnectorIcon(appContext, uri) }
    val handlePickedUri: (Uri?) -> Unit = { uri ->
        if (uri != null) {
            model.pickCustomEditorIcon { effectiveNormalize(uri) }
        }
    }
    val visualMediaLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            handlePickedUri(uri)
        }
    val launchIconPicker: () -> Unit = {
        if (editable) {
            if (onPickIcon != null) {
                onPickIcon(handlePickedUri)
            } else {
                visualMediaLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                )
            }
        }
    }

    var confirmDiscard by key(session.editingId ?: "create") { rememberSavedBoolean() }
    val fieldFocus = remember(session) { CustomEditorFocus() }
    val keyboard = LocalSoftwareKeyboardController.current
    var restore by remember(session) { mutableStateOf<CustomEditorFocus.Target?>(null) }
    LaunchedWhenInteractive(restore) {
        val target = restore ?: return@LaunchedWhenInteractive
        restore = null
        if (
            editable &&
                target.requester === fieldFocus.target?.requester &&
                target.requester.requestFocus()
        ) {
            target.input.restoreFormSelection(target.selection)
            if (target.keyboardVisible) keyboard?.show() else keyboard?.hide()
        }
    }
    LaunchedEffect(session.isDirty) {
        if (!session.isDirty) confirmDiscard = false
    }
    LaunchedWhenInteractive(pendingExit, session.isDirty, editorState.saving) {
        if (pendingExit != null && !session.isDirty && !editorState.saving) {
            onDismissPendingExit()
        }
    }
    val activeKind = session.baseline?.kind ?: session.kind
    val prefixesFocusRequester = remember(session) { FocusRequester() }
    LaunchedWhenInteractive(editorState.problem, activeKind, editable) {
        if (
            editable &&
                activeKind == CustomConnectorKind.Http &&
                editorState.problem == CustomConnectorSaveProblem.InvalidPrefix
        ) {
            prefixesFocusRequester.requestFocus()
        }
    }
    LaunchedEffect(model, session, editorState.problem) {
        if (editorState.problem == CustomConnectorSaveProblem.InvalidPrefix) {
            snapshotFlow { session.prefixesRaw.text.toString() }
                .drop(1)
                .collect { model.clearCustomEditorInvalidPrefix() }
        }
    }

    fun requestClose() {
        if (editorState.saving) return
        if (session.isDirty) {
            confirmDiscard = true
        } else {
            onClose()
        }
    }

    val interceptSystemBack =
        editorState.saving || session.isDirty || (session.isCreate && handleCleanCreateBack)
    LiveDestinationBackHandler(enabled = interceptSystemBack, onBack = ::requestClose)

    val footerStatus =
        when {
            editorState.problem == CustomConnectorSaveProblem.Unavailable ->
                R.string.connector_custom_unavailable
            editorState.editAccessLost ||
                editorState.problem == CustomConnectorSaveProblem.Forbidden ->
                R.string.connector_custom_edit_forbidden
            editorState.problem == CustomConnectorSaveProblem.Network ->
                R.string.connector_network_failed
            editorState.problem == CustomConnectorSaveProblem.Failed ||
                editorState.problem == CustomConnectorSaveProblem.Unconfirmed ->
                if (session.isCreate) R.string.connector_custom_create_failed
                else UiR.string.chat_rename_save_failed
            else -> null
        }

    val idleConfirmLabel =
        stringResource(
            if (session.isCreate) UiR.string.okou_action_create else UiR.string.instructions_save,
        )
    val pendingConfirmLabel =
        stringResource(
            if (session.isCreate) UiR.string.okou_action_creating else UiR.string.settings_saving,
        )

    Column(
        modifier
            .fillMaxSize()
            .pageGround(MaterialTheme.colorScheme.background)
            .testTag("custom-connector-editor"),
    ) {
        WorkspaceDetailTopBar(
            title =
                stringResource(
                    if (session.isCreate) R.string.connector_custom_create_title
                    else R.string.connector_custom_edit_title,
                ),
            onBack = ::requestClose,
            backEnabled = !editorState.saving,
            wrapTitle = true,
        )
        WorkspaceFormPaneLayout(
            minimumBodyHeight = 140.dp,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            feedback = {
                WorkspaceFeedbackHost(
                    copySnackbar,
                    Modifier.padding(bottom = 8.dp),
                )
            },
            body = {
                Column(
                    Modifier.fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = inset)
                        .padding(top = topPadding, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(OkouFormLayout.GroupGap),
                ) {
                    if (session.isCreate) {
                        CustomConnectorTypeSelector(
                            selected = session.kind,
                            enabled = editable,
                            onSelect = { next ->
                                model.clearCustomEditorProblem()
                                session.selectKind(next)
                            },
                        )
                    }
                    CustomConnectorIconRow(
                        session = session,
                        iconLoading = editorState.iconLoading,
                        iconError = editorState.iconError,
                        enabled = editable,
                        onPick = launchIconPicker,
                        onRemove = model::removeCustomEditorIcon,
                    )
                    val requiredError = stringResource(UiR.string.okou_field_required)
                    val displayNameTooLong =
                        stringResource(
                            R.string.connector_custom_field_too_long,
                            CUSTOM_CONNECTOR_DISPLAY_NAME_LIMIT,
                        )
                    val displayNameValidation =
                        rememberBlurValidation(session.displayName) {
                            val trimmed = session.displayName.text.toString().trim()
                            when {
                                trimmed.isEmpty() -> requiredError
                                trimmed.length > CUSTOM_CONNECTOR_DISPLAY_NAME_LIMIT ->
                                    displayNameTooLong
                                else -> null
                            }
                        }
                    OkouOutlinedTextField(
                        state = session.displayName,
                        label = stringResource(R.string.connector_custom_display_name),
                        modifier =
                            Modifier.customEditorFieldFocus(fieldFocus, displayNameValidation)
                                .testTag("custom-connector-name"),
                        enabled = editable,
                        placeholder = {
                            Text(
                                stringResource(R.string.connector_custom_display_name_placeholder),
                                style = connectorBodyType(),
                            )
                        },
                        supportingText = displayNameValidation.errorMessage,
                        isError = displayNameValidation.errorMessage != null,
                        inputTransformation = displayNameValidation.inputTransformation,
                    )
                    when (activeKind) {
                        CustomConnectorKind.Http -> {
                            val invalidPrefix =
                                editorState.problem == CustomConnectorSaveProblem.InvalidPrefix
                            val prefixesValidation =
                                rememberBlurValidation(session.prefixesRaw) {
                                    if (
                                        splitNonEmptyLines(session.prefixesRaw.text.toString())
                                            .isEmpty()
                                    ) {
                                        requiredError
                                    } else null
                                }
                            val prefixError =
                                if (invalidPrefix) {
                                    stringResource(R.string.connector_custom_prefixes_invalid)
                                } else {
                                    prefixesValidation.errorMessage
                                }
                            OkouOutlinedTextField(
                                state = session.prefixesRaw,
                                label = stringResource(R.string.connector_custom_prefixes),
                                modifier =
                                    Modifier.focusRequester(prefixesFocusRequester)
                                        .customEditorFieldFocus(fieldFocus, prefixesValidation)
                                        .testTag("custom-connector-prefixes"),
                                enabled = editable,
                                placeholder = {
                                    Text(
                                        stringResource(
                                            R.string.connector_custom_prefixes_placeholder,
                                        ),
                                        style = connectorBodyType(),
                                    )
                                },
                                supportingText =
                                    prefixError
                                        ?: stringResource(R.string.connector_custom_prefixes_help),
                                isError = prefixError != null,
                                inputTransformation = prefixesValidation.inputTransformation,
                                keyboardOptions =
                                    KeyboardOptions(
                                        autoCorrectEnabled = false,
                                        keyboardType = KeyboardType.Uri,
                                    ),
                                lineLimits =
                                    TextFieldLineLimits.MultiLine(
                                        minHeightInLines = 2,
                                        maxHeightInLines = 6,
                                    ),
                            )
                        }
                        CustomConnectorKind.Mcp -> {
                            val mcpEndpointTooLong =
                                stringResource(
                                    R.string.connector_custom_field_too_long,
                                    CUSTOM_CONNECTOR_MCP_ENDPOINT_LIMIT,
                                )
                            val mcpEndpointValidation =
                                rememberBlurValidation(session.mcpEndpoint) {
                                    val trimmed = session.mcpEndpoint.text.toString().trim()
                                    when {
                                        trimmed.isEmpty() -> requiredError
                                        trimmed.length > CUSTOM_CONNECTOR_MCP_ENDPOINT_LIMIT ->
                                            mcpEndpointTooLong
                                        else -> null
                                    }
                                }
                            OkouOutlinedTextField(
                                state = session.mcpEndpoint,
                                label = stringResource(R.string.connector_custom_mcp_endpoint),
                                modifier =
                                    Modifier.customEditorFieldFocus(
                                            fieldFocus,
                                            mcpEndpointValidation,
                                        )
                                        .testTag("custom-connector-mcp-endpoint"),
                                enabled = editable,
                                placeholder = {
                                    Text(
                                        stringResource(
                                            R.string.connector_custom_mcp_endpoint_placeholder,
                                        ),
                                        style = connectorBodyType(),
                                    )
                                },
                                supportingText = mcpEndpointValidation.errorMessage,
                                isError = mcpEndpointValidation.errorMessage != null,
                                inputTransformation = mcpEndpointValidation.inputTransformation,
                                keyboardOptions =
                                    KeyboardOptions(
                                        autoCorrectEnabled = false,
                                        keyboardType = KeyboardType.Uri,
                                    ),
                            )
                        }
                    }
                    CustomConnectorAuthModeSelector(
                        kind = activeKind,
                        selected = session.authMode,
                        enabled = editable,
                        onSelect = { next ->
                            model.clearCustomEditorProblem()
                            session.selectAuthMode(next)
                        },
                    )
                    Column(
                        Modifier.fillMaxWidth().okouAnimateContentSize(),
                        verticalArrangement = Arrangement.spacedBy(OkouFormLayout.GroupGap),
                    ) {
                        when (session.authMode) {
                            CustomConnectorAuthMode.None -> {
                                Text(
                                    stringResource(R.string.connector_custom_auth_none_help),
                                    style = connectorFeedbackType(),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            CustomConnectorAuthMode.Automatic -> {
                                Text(
                                    stringResource(R.string.connector_custom_auth_automatic_help),
                                    style = connectorFeedbackType(),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            CustomConnectorAuthMode.Manual -> {
                                CustomConnectorManualAuthSection(
                                    session = session,
                                    fieldFocus = fieldFocus,
                                    enabled = editable,
                                )
                            }
                            CustomConnectorAuthMode.OAuth -> {
                                CustomConnectorOAuthSection(
                                    session = session,
                                    fieldFocus = fieldFocus,
                                    enabled = editable,
                                    redirectUrl = redirectUrl,
                                    onCopyRedirectUrl = {
                                        copyJob.launch(coroutineScope) {
                                            val notice =
                                                clipboard.copyPlainTextWithFeedback(
                                                    redirectUrl,
                                                    R.string.connector_custom_oauth_redirect_copied,
                                                    R.string
                                                        .connector_custom_oauth_redirect_copy_failed,
                                                )
                                            if (notice != null) {
                                                if (notice.isError) {
                                                    copySnackbar.showFeedbackFailure(
                                                        failedRedirectMessage,
                                                    )
                                                } else {
                                                    copySnackbar.showFeedbackResult(
                                                        copiedRedirectMessage,
                                                    )
                                                }
                                            }
                                        }
                                    },
                                )
                            }
                            null -> Unit
                        }
                        if (
                            session.isEditing &&
                                session.baseline?.authMode == CustomConnectorAuthMode.OAuth
                        ) {
                            ConnectorStatusBanner(
                                R.string.connector_custom_oauth_edit_disconnect_notice,
                            )
                        }
                    }
                }
            },
            controls = {
                OkouFormFooter(
                    modifier = Modifier.padding(horizontal = inset, vertical = OkouSpace.sm),
                    reserveStatusSpace = true,
                    statusLabels =
                        listOf(
                            R.string.connector_custom_edit_forbidden,
                            R.string.connector_custom_unavailable,
                            R.string.connector_network_failed,
                            if (session.isCreate) R.string.connector_custom_create_failed
                            else UiR.string.chat_rename_save_failed,
                        ),
                    status = {
                        if (footerStatus != null) {
                            Text(
                                stringResource(footerStatus),
                                modifier =
                                    Modifier.padding(top = 8.dp)
                                        .semantics { liveRegion = LiveRegionMode.Polite }
                                        .testTag("custom-connector-editor-error"),
                                color =
                                    if (editorState.statusIsError) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    },
                ) {
                    OkouFormActions(
                        cancelLabel = stringResource(UiR.string.settings_cancel),
                        confirmLabel =
                            if (editorState.saving) pendingConfirmLabel else idleConfirmLabel,
                        cancel = ::requestClose,
                        confirm = { model.requestCustomEditorSave() },
                        confirmEnabled = editable && !editorState.iconLoading && session.canSubmit,
                        cancelEnabled = !editorState.saving,
                        confirmLayoutLabels = listOf(idleConfirmLabel, pendingConfirmLabel),
                        confirmPending = editorState.saving,
                    )
                }
            },
        )
    }

    if (LocalDestinationInteractive.current && editorState.oauthConfirmPending) {
        OkouConfirmationDialog(
            title = stringResource(R.string.connector_custom_oauth_disconnect_title),
            confirm = stringResource(R.string.connector_custom_oauth_disconnect_confirm),
            onDismiss = model::dismissCustomEditorOAuthConfirm,
            onConfirm = { model.confirmCustomEditorOAuthSave() },
            confirmEnabled = editable && !editorState.iconLoading,
            dismissEnabled = !editorState.saving,
            destructive = true,
            pendingConfirmLabel = stringResource(UiR.string.settings_saving),
            confirmPending = editorState.saving,
        ) {
            Text(stringResource(R.string.connector_custom_oauth_disconnect_copy))
        }
    }

    if (
        LocalDestinationInteractive.current &&
            session.isDirty &&
            (confirmDiscard || pendingExit != null)
    ) {
        val previous = remember { fieldFocus.target }
        OkouConfirmationDialog(
            title = stringResource(UiR.string.workflow_discard_title),
            confirm = stringResource(UiR.string.workflow_discard),
            dismissLabel = stringResource(UiR.string.workflow_keep_editing),
            onDismiss = {
                restore = previous
                confirmDiscard = false
                onDismissPendingExit()
            },
            onConfirm = {
                val followUp = pendingExit
                confirmDiscard = false
                onDismissPendingExit()
                val current = model.uiState.value.customEditor ?: return@OkouConfirmationDialog
                if (current.session !== session || current.saving || !session.isDirty) {
                    return@OkouConfirmationDialog
                }
                if (followUp != null) {
                    model.closeCustomEditor()
                    followUp()
                } else {
                    onClose()
                }
            },
            destructive = true,
        ) {
            val detailName = session.baseline?.displayName
            Text(
                if (detailName != null) {
                    stringResource(UiR.string.workflow_discard_detail, detailName)
                } else {
                    stringResource(R.string.connector_custom_discard_create_detail)
                },
            )
        }
    }
}

@Composable
private fun CustomConnectorTypeSelector(
    selected: CustomConnectorKind,
    enabled: Boolean,
    onSelect: (CustomConnectorKind) -> Unit,
) {
    val httpLabel = stringResource(R.string.connector_custom_type_http)
    val mcpLabel = stringResource(R.string.connector_custom_type_mcp)
    Box(Modifier.fillMaxWidth()) {
        SettingsMenuTrigger(
            enabled = enabled,
            menu = { expanded, dismiss ->
                WorkspaceMenu(
                    expanded = expanded,
                    items =
                        if (!expanded) emptyList()
                        else
                            listOf(
                                WorkspaceMenuItem(
                                    label = httpLabel,
                                    selected = selected == CustomConnectorKind.Http,
                                ) {
                                    dismiss()
                                    onSelect(CustomConnectorKind.Http)
                                },
                                WorkspaceMenuItem(
                                    label = mcpLabel,
                                    selected = selected == CustomConnectorKind.Mcp,
                                ) {
                                    dismiss()
                                    onSelect(CustomConnectorKind.Mcp)
                                },
                            ),
                    close = dismiss,
                )
            },
        ) { trigger, open ->
            OkouOutlinedSelectionField(
                label = stringResource(R.string.connector_custom_type),
                value = if (selected == CustomConnectorKind.Http) httpLabel else mcpLabel,
                modifier = trigger.testTag("custom-connector-kind"),
                enabled = enabled,
                onClick = open,
            )
        }
    }
}

@Composable
private fun CustomConnectorIconRow(
    session: CustomConnectorEditorSession,
    iconLoading: Boolean,
    iconError: CustomConnectorIconError?,
    enabled: Boolean,
    onPick: () -> Unit,
    onRemove: () -> Unit,
) {
    val hasIcon = session.iconDataUrl != null
    val pickLabel =
        stringResource(
            if (hasIcon) R.string.connector_custom_icon_change
            else R.string.connector_custom_icon_pick,
        )
    val loadingLabel = stringResource(R.string.connector_custom_icon_loading)
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            // Themed as iOS `OkouLogoTile`: `fieldFill`, corner 27 % of the tile.
            val shape = RoundedCornerShape(56.dp * 0.27f)
            Surface(
                onClick = onPick,
                modifier =
                    Modifier.size(56.dp)
                        .semantics {
                            contentDescription = if (iconLoading) loadingLabel else pickLabel
                        }
                        .testTag("custom-connector-icon-pick"),
                enabled = enabled,
                shape = shape,
                color = LocalOkouColors.current.fieldFill,
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    when {
                        iconLoading ->
                            OkouCircularProgressIndicator(
                                Modifier.size(22.dp),
                                color = colors.onSurfaceVariant,
                                strokeWidth = 2.dp,
                            )
                        hasIcon ->
                            CustomConnectorMark(
                                id = session.editingId ?: "draft",
                                displayName = session.displayName.text.toString().ifBlank { "C" },
                                iconDataUrl = session.iconDataUrl,
                                size = 44.dp,
                            )
                        else ->
                            Icon(
                                painter = painterResource(UiR.drawable.okou_ic_image),
                                contentDescription = null,
                                tint = colors.onSurfaceVariant,
                                modifier = Modifier.size(24.dp),
                            )
                    }
                }
            }
            OkouActionButton(
                label = pickLabel,
                onClick = onPick,
                enabled = enabled,
                treatment = OkouActionTreatment.Outline,
            )
            if (hasIcon) {
                IconButton(
                    onClick = onRemove,
                    enabled = enabled,
                    modifier = Modifier.testTag("custom-connector-icon-remove"),
                ) {
                    Icon(
                        painter = painterResource(UiR.drawable.okou_ic_close),
                        contentDescription = stringResource(R.string.connector_custom_icon_remove),
                    )
                }
            }
        }
        if (iconError != null) {
            val errorRes =
                when (iconError) {
                    CustomConnectorIconError.Type -> R.string.connector_custom_icon_error_type
                    CustomConnectorIconError.Size -> R.string.connector_custom_icon_error_size
                    CustomConnectorIconError.Dimensions ->
                        R.string.connector_custom_icon_error_dimensions
                    CustomConnectorIconError.Unreadable ->
                        R.string.connector_custom_icon_error_unreadable
                }
            Text(
                stringResource(errorRes),
                modifier =
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        .testTag("custom-connector-icon-error"),
                style = connectorFeedbackType(),
                color = colors.error,
            )
        }
    }
}

@Composable
private fun CustomConnectorAuthModeSelector(
    kind: CustomConnectorKind,
    selected: CustomConnectorAuthMode?,
    enabled: Boolean,
    onSelect: (CustomConnectorAuthMode) -> Unit,
) {
    val noneLabel = stringResource(R.string.connector_custom_auth_none)
    val manualLabel = stringResource(R.string.connector_custom_auth_manual)
    val automaticLabel = stringResource(R.string.connector_custom_auth_automatic)
    val oauthLabel = stringResource(R.string.connector_custom_auth_oauth)
    val chooseLabel = stringResource(R.string.connector_custom_auth_choose)
    val modes =
        remember(kind) {
            buildList {
                add(CustomConnectorAuthMode.None)
                add(CustomConnectorAuthMode.Manual)
                if (kind == CustomConnectorKind.Mcp) add(CustomConnectorAuthMode.Automatic)
                add(CustomConnectorAuthMode.OAuth)
            }
        }
    fun labelFor(mode: CustomConnectorAuthMode?): String =
        when (mode) {
            CustomConnectorAuthMode.None -> noneLabel
            CustomConnectorAuthMode.Manual -> manualLabel
            CustomConnectorAuthMode.Automatic -> automaticLabel
            CustomConnectorAuthMode.OAuth -> oauthLabel
            null -> chooseLabel
        }
    Box(Modifier.fillMaxWidth()) {
        SettingsMenuTrigger(
            enabled = enabled,
            menu = { expanded, dismiss ->
                WorkspaceMenu(
                    expanded = expanded,
                    items =
                        if (!expanded) emptyList()
                        else
                            modes.map { mode ->
                                WorkspaceMenuItem(
                                    label = labelFor(mode),
                                    selected = selected == mode,
                                ) {
                                    dismiss()
                                    onSelect(mode)
                                }
                            },
                    close = dismiss,
                )
            },
        ) { trigger, open ->
            OkouOutlinedSelectionField(
                label = stringResource(R.string.connector_custom_auth),
                value = labelFor(selected),
                modifier = trigger.testTag("custom-connector-auth-mode"),
                enabled = enabled,
                onClick = open,
            )
        }
    }
}

@Composable
private fun CustomConnectorManualAuthSection(
    session: CustomConnectorEditorSession,
    fieldFocus: CustomEditorFocus,
    enabled: Boolean,
) {
    if (session.advancedApiPreserved) {
        ConnectorStatusBanner(R.string.connector_custom_manual_advanced_notice)
        return
    }
    val headerLabel = stringResource(R.string.connector_custom_injection_header)
    val queryLabel = stringResource(R.string.connector_custom_injection_query)
    val requiredError = stringResource(UiR.string.okou_field_required)
    val nameTooLong =
        stringResource(
            R.string.connector_custom_field_too_long,
            CUSTOM_CONNECTOR_INJECTION_NAME_LIMIT,
        )
    val templateTooLong =
        stringResource(
            R.string.connector_custom_field_too_long,
            CUSTOM_CONNECTOR_INJECTION_TEMPLATE_LIMIT,
        )
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            stringResource(R.string.connector_custom_auth_manual_help),
            style = connectorFeedbackType(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        session.injections.forEachIndexed { index, row ->
            key(row.id) {
                ConnectorFieldGroup {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Box(Modifier.weight(1f)) {
                            SettingsMenuTrigger(
                                enabled = enabled,
                                menu = { expanded, dismiss ->
                                    WorkspaceMenu(
                                        expanded = expanded,
                                        items =
                                            if (!expanded) emptyList()
                                            else
                                                listOf(
                                                    WorkspaceMenuItem(
                                                        label = headerLabel,
                                                        selected =
                                                            row.target ==
                                                                CustomConnectorInjectionTarget
                                                                    .Header,
                                                    ) {
                                                        dismiss()
                                                        session.setInjectionTarget(
                                                            row.id,
                                                            CustomConnectorInjectionTarget.Header,
                                                        )
                                                    },
                                                    WorkspaceMenuItem(
                                                        label = queryLabel,
                                                        selected =
                                                            row.target ==
                                                                CustomConnectorInjectionTarget
                                                                    .Query,
                                                    ) {
                                                        dismiss()
                                                        session.setInjectionTarget(
                                                            row.id,
                                                            CustomConnectorInjectionTarget.Query,
                                                        )
                                                    },
                                                ),
                                        close = dismiss,
                                    )
                                },
                            ) { trigger, open ->
                                OkouOutlinedSelectionField(
                                    label =
                                        stringResource(
                                            R.string.connector_custom_injection_location,
                                        ),
                                    value =
                                        if (row.target == CustomConnectorInjectionTarget.Header) {
                                            headerLabel
                                        } else {
                                            queryLabel
                                        },
                                    modifier =
                                        trigger.testTag("custom-connector-injection-target-$index"),
                                    enabled = enabled,
                                    onClick = open,
                                )
                            }
                        }
                        if (session.injections.size > 1) {
                            IconButton(
                                onClick = { session.removeInjection(row.id) },
                                enabled = enabled,
                                modifier =
                                    Modifier.padding(bottom = 4.dp)
                                        .testTag("custom-connector-injection-remove-$index"),
                            ) {
                                Icon(
                                    painter = painterResource(UiR.drawable.okou_ic_close),
                                    contentDescription =
                                        stringResource(R.string.connector_custom_injection_remove),
                                )
                            }
                        }
                    }
                    val nameValidation =
                        rememberBlurValidation(row.nameState) {
                            val trimmed = row.nameState.text.toString().trim()
                            when {
                                trimmed.isEmpty() -> requiredError
                                trimmed.length > CUSTOM_CONNECTOR_INJECTION_NAME_LIMIT ->
                                    nameTooLong
                                else -> null
                            }
                        }
                    val valueValidation =
                        rememberBlurValidation(row.valueTemplateState) {
                            val raw = row.valueTemplateState.text.toString()
                            when {
                                raw.trim().isEmpty() -> requiredError
                                expandedInjectionTemplateLength(raw) >
                                    CUSTOM_CONNECTOR_INJECTION_TEMPLATE_LIMIT -> templateTooLong
                                else -> null
                            }
                        }
                    OkouOutlinedTextField(
                        state = row.nameState,
                        label =
                            stringResource(
                                if (row.target == CustomConnectorInjectionTarget.Header) {
                                    R.string.connector_custom_injection_header_name
                                } else {
                                    R.string.connector_custom_injection_query_name
                                },
                            ),
                        modifier =
                            Modifier.customEditorFieldFocus(fieldFocus, nameValidation)
                                .testTag("custom-connector-injection-name-$index"),
                        enabled = enabled,
                        supportingText = nameValidation.errorMessage,
                        isError = nameValidation.errorMessage != null,
                        inputTransformation = nameValidation.inputTransformation,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    )
                    OkouOutlinedTextField(
                        state = row.valueTemplateState,
                        label =
                            stringResource(
                                if (row.target == CustomConnectorInjectionTarget.Header) {
                                    R.string.connector_custom_injection_header_value
                                } else {
                                    R.string.connector_custom_injection_query_value
                                },
                            ),
                        modifier =
                            Modifier.customEditorFieldFocus(fieldFocus, valueValidation)
                                .testTag("custom-connector-injection-value-$index"),
                        enabled = enabled,
                        supportingText = valueValidation.errorMessage,
                        isError = valueValidation.errorMessage != null,
                        inputTransformation = valueValidation.inputTransformation,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    )
                }
            }
        }
        if (session.hasSecretPlaceholder) {
            Text(
                stringResource(R.string.connector_custom_injection_secret_help),
                style = connectorFeedbackType(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                stringResource(R.string.connector_custom_injection_secret_missing),
                modifier =
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        .testTag("custom-connector-injection-secret-error"),
                style = connectorFeedbackType(),
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (session.hasDuplicateInjections) {
            Text(
                stringResource(R.string.connector_custom_injection_duplicate_error),
                modifier =
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        .testTag("custom-connector-injection-duplicate-error"),
                style = connectorFeedbackType(),
                color = MaterialTheme.colorScheme.error,
            )
        }
        OkouActionButton(
            label = stringResource(R.string.connector_custom_injection_add),
            onClick = session::addInjection,
            modifier = Modifier.testTag("custom-connector-injection-add"),
            enabled = enabled,
            treatment = OkouActionTreatment.Outline,
        )
    }
}

@Composable
private fun CustomConnectorOAuthSection(
    session: CustomConnectorEditorSession,
    fieldFocus: CustomEditorFocus,
    enabled: Boolean,
    redirectUrl: String,
    onCopyRedirectUrl: () -> Unit,
) {
    val postLabel = stringResource(R.string.connector_custom_oauth_client_auth_post)
    val basicLabel = stringResource(R.string.connector_custom_oauth_client_auth_basic)
    val publicLabel = stringResource(R.string.connector_custom_oauth_client_auth_none)
    val pkceS256Label = stringResource(R.string.connector_custom_oauth_pkce_s256)
    val pkceNoneLabel = stringResource(R.string.connector_custom_oauth_pkce_none)
    val expandedLabel = stringResource(UiR.string.okou_expanded)
    val collapsedLabel = stringResource(UiR.string.okou_collapsed)
    val requiredError = stringResource(UiR.string.okou_field_required)
    val urlTooLong =
        stringResource(R.string.connector_custom_field_too_long, CUSTOM_CONNECTOR_OAUTH_URL_LIMIT)
    val clientIdTooLong =
        stringResource(
            R.string.connector_custom_field_too_long,
            CUSTOM_CONNECTOR_OAUTH_CLIENT_ID_LIMIT,
        )
    val clientSecretTooLong =
        stringResource(
            R.string.connector_custom_field_too_long,
            CUSTOM_CONNECTOR_OAUTH_CLIENT_SECRET_LIMIT,
        )
    val scopesTooMany =
        stringResource(
            R.string.connector_custom_oauth_scopes_too_many,
            CUSTOM_CONNECTOR_OAUTH_SCOPES_MAX_COUNT,
        )
    val scopeTooLong =
        stringResource(
            R.string.connector_custom_field_too_long,
            CUSTOM_CONNECTOR_OAUTH_SCOPE_MAX_LENGTH,
        )
    val paramTooLong =
        stringResource(R.string.connector_custom_field_too_long, CUSTOM_CONNECTOR_OAUTH_PARAM_LIMIT)
    val secretReenterHelp = stringResource(R.string.connector_custom_oauth_secret_reenter_help)
    var showClientSecret by remember(session, session.oauthClientAuth) { mutableStateOf(false) }

    fun clientAuthLabel(method: CustomConnectorOAuthTokenEndpointAuthMethod): String =
        when (method) {
            CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretPost -> postLabel
            CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretBasic -> basicLabel
            CustomConnectorOAuthTokenEndpointAuthMethod.None -> publicLabel
        }

    val authUrlValidation =
        rememberBlurValidation(session.oauthAuthorizationUrl) {
            val trimmed = session.oauthAuthorizationUrl.text.toString().trim()
            when {
                trimmed.isEmpty() -> requiredError
                trimmed.length > CUSTOM_CONNECTOR_OAUTH_URL_LIMIT -> urlTooLong
                else -> null
            }
        }
    val tokenUrlValidation =
        rememberBlurValidation(session.oauthTokenUrl) {
            val trimmed = session.oauthTokenUrl.text.toString().trim()
            when {
                trimmed.isEmpty() -> requiredError
                trimmed.length > CUSTOM_CONNECTOR_OAUTH_URL_LIMIT -> urlTooLong
                else -> null
            }
        }
    val clientIdValidation =
        rememberBlurValidation(session.oauthClientId) {
            val trimmed = session.oauthClientId.text.toString().trim()
            when {
                trimmed.isEmpty() -> requiredError
                trimmed.length > CUSTOM_CONNECTOR_OAUTH_CLIENT_ID_LIMIT -> clientIdTooLong
                else -> null
            }
        }
    val scopesValidation =
        rememberBlurValidation(session.oauthScopesRaw) {
            val scopes = splitWhitespaceTokens(session.oauthScopesRaw.text.toString())
            when {
                scopes.size > CUSTOM_CONNECTOR_OAUTH_SCOPES_MAX_COUNT -> scopesTooMany
                scopes.any { it.length > CUSTOM_CONNECTOR_OAUTH_SCOPE_MAX_LENGTH } -> scopeTooLong
                else -> null
            }
        }
    val resourceValidation =
        rememberBlurValidation(session.oauthResource) {
            if (
                session.oauthResource.text.toString().trim().length >
                    CUSTOM_CONNECTOR_OAUTH_PARAM_LIMIT
            ) {
                paramTooLong
            } else null
        }
    val audienceValidation =
        rememberBlurValidation(session.oauthAudience) {
            if (
                session.oauthAudience.text.toString().trim().length >
                    CUSTOM_CONNECTOR_OAUTH_PARAM_LIMIT
            ) {
                paramTooLong
            } else null
        }
    val accessTypeValidation =
        rememberBlurValidation(session.oauthAccessType) {
            if (
                session.oauthAccessType.text.toString().trim().length >
                    CUSTOM_CONNECTOR_OAUTH_PARAM_LIMIT
            ) {
                paramTooLong
            } else null
        }
    val promptValidation =
        rememberBlurValidation(session.oauthPrompt) {
            if (
                session.oauthPrompt.text.toString().trim().length >
                    CUSTOM_CONNECTOR_OAUTH_PARAM_LIMIT
            ) {
                paramTooLong
            } else null
        }

    Column(verticalArrangement = Arrangement.spacedBy(OkouFormLayout.GroupGap)) {
        Text(
            stringResource(R.string.connector_custom_auth_oauth_help),
            style = connectorFeedbackType(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OkouOutlinedTextField(
            state = session.oauthAuthorizationUrl,
            label = stringResource(R.string.connector_custom_oauth_authorization_url),
            modifier =
                Modifier.customEditorFieldFocus(fieldFocus, authUrlValidation)
                    .testTag("custom-connector-oauth-auth-url"),
            enabled = enabled,
            placeholder = {
                Text(
                    stringResource(R.string.connector_custom_oauth_authorization_url_placeholder),
                    style = connectorBodyType(),
                )
            },
            supportingText = authUrlValidation.errorMessage,
            isError = authUrlValidation.errorMessage != null,
            inputTransformation = authUrlValidation.inputTransformation,
            keyboardOptions =
                KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
        )
        OkouOutlinedTextField(
            state = session.oauthTokenUrl,
            label = stringResource(R.string.connector_custom_oauth_token_url),
            modifier =
                Modifier.customEditorFieldFocus(fieldFocus, tokenUrlValidation)
                    .testTag("custom-connector-oauth-token-url"),
            enabled = enabled,
            placeholder = {
                Text(
                    stringResource(R.string.connector_custom_oauth_token_url_placeholder),
                    style = connectorBodyType(),
                )
            },
            supportingText = tokenUrlValidation.errorMessage,
            isError = tokenUrlValidation.errorMessage != null,
            inputTransformation = tokenUrlValidation.inputTransformation,
            keyboardOptions =
                KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
        )
        OkouOutlinedTextField(
            state = session.oauthClientId,
            label = stringResource(R.string.connector_custom_oauth_client_id),
            modifier =
                Modifier.customEditorFieldFocus(fieldFocus, clientIdValidation)
                    .testTag("custom-connector-oauth-client-id"),
            enabled = enabled,
            supportingText = clientIdValidation.errorMessage,
            isError = clientIdValidation.errorMessage != null,
            inputTransformation = clientIdValidation.inputTransformation,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        )
        Box(Modifier.fillMaxWidth()) {
            SettingsMenuTrigger(
                enabled = enabled,
                menu = { expanded, dismiss ->
                    WorkspaceMenu(
                        expanded = expanded,
                        items =
                            if (!expanded) emptyList()
                            else
                                CustomConnectorOAuthTokenEndpointAuthMethod.entries.map { method ->
                                    WorkspaceMenuItem(
                                        label = clientAuthLabel(method),
                                        selected = session.oauthClientAuth == method,
                                    ) {
                                        dismiss()
                                        session.selectOAuthClientAuth(method)
                                    }
                                },
                        close = dismiss,
                    )
                },
            ) { trigger, open ->
                OkouOutlinedSelectionField(
                    label = stringResource(R.string.connector_custom_oauth_client_auth),
                    value = clientAuthLabel(session.oauthClientAuth),
                    modifier = trigger.testTag("custom-connector-oauth-client-auth"),
                    enabled = enabled,
                    onClick = open,
                )
            }
        }
        if (session.oauthClientAuth != CustomConnectorOAuthTokenEndpointAuthMethod.None) {
            val hasStoredSecretBaseline =
                session.baseline?.oauthConfig?.let {
                    it.tokenEndpointAuthMethod != CustomConnectorOAuthTokenEndpointAuthMethod.None
                } == true
            val secretValidation =
                rememberBlurValidation(session.oauthClientSecret) {
                    val raw = session.oauthClientSecret.text.toString()
                    when {
                        raw.length > CUSTOM_CONNECTOR_OAUTH_CLIENT_SECRET_LIMIT ->
                            clientSecretTooLong
                        !session.canKeepStoredClientSecret && raw.trim().isEmpty() ->
                            if (hasStoredSecretBaseline) secretReenterHelp else requiredError
                        else -> null
                    }
                }
            val secretLabel =
                stringResource(
                    if (session.canKeepStoredClientSecret) {
                        R.string.connector_custom_oauth_new_client_secret
                    } else {
                        R.string.connector_custom_oauth_client_secret
                    },
                )
            val secretSupporting =
                when {
                    secretValidation.errorMessage != null -> secretValidation.errorMessage
                    session.canKeepStoredClientSecret ->
                        stringResource(R.string.connector_custom_oauth_keep_secret_help)
                    session.requiresClientSecretReentry -> secretReenterHelp
                    else -> null
                }
            OkouOutlinedSecureTextField(
                state = session.oauthClientSecret,
                label = secretLabel,
                modifier =
                    Modifier.customEditorFieldFocus(fieldFocus, secretValidation)
                        .testTag("custom-connector-oauth-client-secret"),
                enabled = enabled,
                trailingIcon = {
                    IconButton(
                        onClick = { showClientSecret = !showClientSecret },
                        enabled = enabled,
                        modifier = Modifier.testTag("custom-connector-oauth-secret-toggle"),
                    ) {
                        Icon(
                            painter =
                                painterResource(
                                    if (showClientSecret) UiR.drawable.okou_ic_visibility_off
                                    else UiR.drawable.okou_ic_visibility,
                                ),
                            contentDescription =
                                stringResource(
                                    if (showClientSecret) {
                                        R.string.connector_custom_oauth_hide_secret
                                    } else {
                                        R.string.connector_custom_oauth_show_secret
                                    },
                                ),
                        )
                    }
                },
                supportingText = secretSupporting,
                isError = secretValidation.errorMessage != null,
                inputTransformation = secretValidation.inputTransformation,
                textObfuscationMode =
                    if (showClientSecret) TextObfuscationMode.Visible
                    else TextObfuscationMode.Hidden,
            )
        }
        OkouOutlinedTextField(
            state = session.oauthScopesRaw,
            label = stringResource(R.string.connector_custom_oauth_scopes),
            modifier =
                Modifier.customEditorFieldFocus(fieldFocus, scopesValidation)
                    .testTag("custom-connector-oauth-scopes"),
            enabled = enabled,
            placeholder = {
                Text(
                    stringResource(R.string.connector_custom_oauth_scopes_placeholder),
                    style = connectorBodyType(),
                )
            },
            supportingText =
                scopesValidation.errorMessage
                    ?: stringResource(R.string.connector_custom_oauth_scopes_help),
            isError = scopesValidation.errorMessage != null,
            inputTransformation = scopesValidation.inputTransformation,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 2, maxHeightInLines = 4),
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OkouFormLabel(
                stringResource(R.string.connector_custom_oauth_redirect_url),
                Modifier.padding(horizontal = 4.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // A value to copy, drawn like iOS's code surface: the neutral fill, 8dp corner.
            val redirectShape = RoundedCornerShape(OkouRadius.small)
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(LocalOkouColors.current.fieldFill, redirectShape)
                        .padding(
                            start = OkouSpace.md,
                            top = OkouSpace.xs,
                            bottom = OkouSpace.xs,
                            end = OkouSpace.xs,
                        ),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = redirectUrl,
                    modifier =
                        Modifier.weight(1f)
                            .padding(vertical = 8.dp)
                            .testTag("custom-connector-oauth-redirect-url"),
                    style = connectorFeedbackType(),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                IconButton(
                    onClick = onCopyRedirectUrl,
                    modifier = Modifier.testTag("custom-connector-oauth-redirect-copy"),
                ) {
                    Icon(
                        painter = painterResource(UiR.drawable.okou_ic_content_copy),
                        contentDescription =
                            stringResource(R.string.connector_custom_oauth_redirect_copy),
                    )
                }
            }
        }
        Column(
            Modifier.fillMaxWidth().okouAnimateContentSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val expanded = session.oauthOptionsExpanded
            ConversationTextAction(
                onClick = { session.oauthOptionsExpanded = !expanded },
                modifier =
                    Modifier.semantics {
                            stateDescription = if (expanded) expandedLabel else collapsedLabel
                        }
                        .testTag("custom-connector-oauth-options-toggle"),
                role = Role.Button,
            ) { contentColor ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        painter = painterResource(UiR.drawable.okou_ic_chevron_right),
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(16.dp).okouFoldTurn(expanded),
                    )
                    Text(
                        text = stringResource(R.string.connector_custom_oauth_options),
                        style = connectorFeedbackType(),
                        color = contentColor,
                    )
                }
            }
            if (expanded) {
                val publicClient =
                    session.oauthClientAuth == CustomConnectorOAuthTokenEndpointAuthMethod.None
                ConnectorFieldGroup {
                    Box(Modifier.fillMaxWidth()) {
                        SettingsMenuTrigger(
                            enabled = enabled && !publicClient,
                            menu = { menuExpanded, dismiss ->
                                WorkspaceMenu(
                                    expanded = menuExpanded,
                                    items =
                                        if (!menuExpanded) emptyList()
                                        else
                                            listOf(
                                                WorkspaceMenuItem(
                                                    label = pkceS256Label,
                                                    selected =
                                                        session.oauthPkce ==
                                                            CustomConnectorOAuthPkceMethod.S256,
                                                ) {
                                                    dismiss()
                                                    session.selectOAuthPkce(
                                                        CustomConnectorOAuthPkceMethod.S256,
                                                    )
                                                },
                                                WorkspaceMenuItem(
                                                    label = pkceNoneLabel,
                                                    selected =
                                                        session.oauthPkce ==
                                                            CustomConnectorOAuthPkceMethod.None,
                                                ) {
                                                    dismiss()
                                                    session.selectOAuthPkce(
                                                        CustomConnectorOAuthPkceMethod.None,
                                                    )
                                                },
                                            ),
                                    close = dismiss,
                                )
                            },
                        ) { trigger, open ->
                            OkouOutlinedSelectionField(
                                label = stringResource(R.string.connector_custom_oauth_pkce),
                                value =
                                    if (
                                        publicClient ||
                                            session.oauthPkce == CustomConnectorOAuthPkceMethod.S256
                                    ) {
                                        pkceS256Label
                                    } else {
                                        pkceNoneLabel
                                    },
                                modifier = trigger.testTag("custom-connector-oauth-pkce"),
                                enabled = enabled && !publicClient,
                                onClick = open,
                            )
                        }
                    }
                    if (publicClient) {
                        Text(
                            stringResource(R.string.connector_custom_oauth_pkce_public_help),
                            style = connectorFeedbackType(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OkouOutlinedTextField(
                        state = session.oauthResource,
                        label = stringResource(R.string.connector_custom_oauth_resource),
                        modifier =
                            Modifier.customEditorFieldFocus(fieldFocus, resourceValidation)
                                .testTag("custom-connector-oauth-resource"),
                        enabled = enabled,
                        supportingText = resourceValidation.errorMessage,
                        isError = resourceValidation.errorMessage != null,
                        inputTransformation = resourceValidation.inputTransformation,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    )
                    OkouOutlinedTextField(
                        state = session.oauthAudience,
                        label = stringResource(R.string.connector_custom_oauth_audience),
                        modifier =
                            Modifier.customEditorFieldFocus(fieldFocus, audienceValidation)
                                .testTag("custom-connector-oauth-audience"),
                        enabled = enabled,
                        supportingText = audienceValidation.errorMessage,
                        isError = audienceValidation.errorMessage != null,
                        inputTransformation = audienceValidation.inputTransformation,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    )
                    OkouOutlinedTextField(
                        state = session.oauthAccessType,
                        label = stringResource(R.string.connector_custom_oauth_access_type),
                        modifier =
                            Modifier.customEditorFieldFocus(fieldFocus, accessTypeValidation)
                                .testTag("custom-connector-oauth-access-type"),
                        enabled = enabled,
                        supportingText = accessTypeValidation.errorMessage,
                        isError = accessTypeValidation.errorMessage != null,
                        inputTransformation = accessTypeValidation.inputTransformation,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    )
                    OkouOutlinedTextField(
                        state = session.oauthPrompt,
                        label = stringResource(R.string.connector_custom_oauth_prompt),
                        modifier =
                            Modifier.customEditorFieldFocus(fieldFocus, promptValidation)
                                .testTag("custom-connector-oauth-prompt"),
                        enabled = enabled,
                        supportingText = promptValidation.errorMessage,
                        isError = promptValidation.errorMessage != null,
                        inputTransformation = promptValidation.inputTransformation,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    )
                }
            }
        }
    }
}

private class CustomEditorFocus {
    class Target(
        val input: TextFieldState,
        val requester: FocusRequester,
        val selection: TextRange,
        val keyboardVisible: Boolean,
    )

    var target: Target? = null
}

@Composable
private fun Modifier.customEditorFieldFocus(
    fieldFocus: CustomEditorFocus,
    validation: BlurFieldValidation,
): Modifier {
    val input = validation.input
    val requester = remember(input) { FocusRequester() }
    var focused by remember(input) { mutableStateOf(false) }
    DisposableEffect(input) {
        onDispose { if (fieldFocus.target?.requester === requester) fieldFocus.target = null }
    }
    if (focused) {
        val visible = WindowInsets.isImeVisible
        LaunchedWhileInteractive(input, visible) {
            input.collectFocusedSelection({ focused }) {
                fieldFocus.target = CustomEditorFocus.Target(input, requester, it, visible)
            }
        }
    }
    return focusRequester(requester).onFocusChanged {
        if (focused && !it.isFocused) validation.onBlur()
        focused = it.isFocused
    }
}

private class BlurFieldValidation(
    val input: TextFieldState,
    val errorMessage: String?,
    val inputTransformation: InputTransformation,
    val onBlur: () -> Unit,
)

@Composable
private fun rememberBlurValidation(
    state: TextFieldState,
    errorProvider: () -> String?,
): BlurFieldValidation {
    val disclosure = remember(state) { FormFieldValidation() }
    val currentErrorProvider by rememberUpdatedState(errorProvider)
    val errorMessage = if (disclosure.showError) errorProvider() else null
    return BlurFieldValidation(
        input = state,
        errorMessage = errorMessage,
        inputTransformation = disclosure.trackEdits,
        onBlur = { disclosure.blur { currentErrorProvider() != null } },
    )
}
