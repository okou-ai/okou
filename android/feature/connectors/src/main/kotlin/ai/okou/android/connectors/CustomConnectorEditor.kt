package ai.okou.android.connectors

import ai.okou.android.LatestCopyJob
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormLabel
import ai.okou.android.OkouFormLayout
import ai.okou.android.OkouOutlinedSecureTextField
import ai.okou.android.OkouOutlinedSelectionField
import ai.okou.android.OkouOutlinedTextField
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.WorkspaceDetailMaxContentWidth
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.chat.TrustedPlatformUrls
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R
import ai.okou.android.okouAnimateContentSize
import ai.okou.android.showFeedbackFailure
import ai.okou.android.showFeedbackResult
import ai.okou.android.state.rememberConnectorEditorDiscardConfirmation
import ai.okou.android.updateFocusOutline
import ai.okou.android.workspaceDetailHorizontalInset
import ai.okou.android.workspaceDetailTopPadding
import ai.okou.android.workspaceSearchFocusOutline
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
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

    val editRevoked = session.isEditing && session.baseline?.canEdit == false
    val editUnavailable = editorState.problem == CustomConnectorSaveProblem.Unavailable
    val editable = actionsEnabled && !editorState.saving && !editRevoked && !editUnavailable
    val inset = workspaceDetailHorizontalInset(wide)
    val topPadding = workspaceDetailTopPadding(wide)
    val redirectUrl = remember(webOrigin) { customConnectorOAuthRedirectUrl(webOrigin) }
    val copiedRedirectMessage = stringResource(R.string.connector_custom_oauth_redirect_copied)
    val failedRedirectMessage = stringResource(R.string.connector_custom_oauth_redirect_copy_failed)

    val appContentResolver = remember(context) { context.applicationContext.contentResolver }
    val effectiveNormalize: suspend (Uri) -> CustomConnectorIconResult =
        normalizeIcon ?: { uri -> normalizeCustomConnectorIcon(appContentResolver, uri) }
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

    var confirmDiscard by rememberConnectorEditorDiscardConfirmation(session.editingId ?: "create")
    LaunchedEffect(session.isDirty) {
        if (!session.isDirty) confirmDiscard = false
    }
    LaunchedWhenInteractive(pendingExit, session.isDirty, editorState.saving) {
        if (pendingExit != null && !session.isDirty && !editorState.saving) {
            onDismissPendingExit()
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

    val footerError =
        when {
            editRevoked || editorState.problem == CustomConnectorSaveProblem.Forbidden ->
                R.string.connector_custom_edit_forbidden
            editorState.problem == CustomConnectorSaveProblem.Unavailable ->
                R.string.connector_custom_unavailable
            editorState.problem == CustomConnectorSaveProblem.Network ->
                R.string.connector_network_failed
            editorState.problem == CustomConnectorSaveProblem.Failed ->
                if (session.isCreate) R.string.connector_custom_create_failed
                else R.string.connector_custom_edit_failed
            else -> null
        }

    val idleConfirmLabel =
        stringResource(
            if (session.isCreate) R.string.connector_custom_create
            else UiR.string.instructions_save,
        )
    val pendingConfirmLabel =
        stringResource(
            if (session.isCreate) R.string.connector_custom_creating
            else UiR.string.settings_saving,
        )

    Column(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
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
        CustomConnectorEditorPaneLayout(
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
                    OkouOutlinedTextField(
                        state = session.displayName,
                        label = stringResource(R.string.connector_custom_display_name),
                        modifier = Modifier.testTag("custom-connector-name"),
                        enabled = editable,
                        placeholder = {
                            Text(
                                stringResource(R.string.connector_custom_display_name_placeholder),
                                style = connectorBodyType(),
                            )
                        },
                        reserveSupportingSpace = false,
                    )
                    val activeKind = session.baseline?.kind ?: session.kind
                    when (activeKind) {
                        CustomConnectorKind.Http -> {
                            val invalidPrefix =
                                editorState.problem == CustomConnectorSaveProblem.InvalidPrefix
                            OkouOutlinedTextField(
                                state = session.prefixesRaw,
                                label = stringResource(R.string.connector_custom_prefixes),
                                modifier = Modifier.testTag("custom-connector-prefixes"),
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
                                    stringResource(
                                        if (invalidPrefix) {
                                            R.string.connector_custom_prefixes_invalid
                                        } else {
                                            R.string.connector_custom_prefixes_help
                                        },
                                    ),
                                reserveSupportingSpace = true,
                                isError = invalidPrefix,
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
                            OkouOutlinedTextField(
                                state = session.mcpEndpoint,
                                label = stringResource(R.string.connector_custom_mcp_endpoint),
                                modifier = Modifier.testTag("custom-connector-mcp-endpoint"),
                                enabled = editable,
                                placeholder = {
                                    Text(
                                        stringResource(
                                            R.string.connector_custom_mcp_endpoint_placeholder,
                                        ),
                                        style = connectorBodyType(),
                                    )
                                },
                                reserveSupportingSpace = false,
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
                                    enabled = editable,
                                )
                            }
                            CustomConnectorAuthMode.OAuth -> {
                                CustomConnectorOAuthSection(
                                    session = session,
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
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = inset, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(OkouFormLayout.ActionGap),
                ) {
                    Box(Modifier.fillMaxWidth().okouAnimateContentSize()) {
                        if (footerError != null) {
                            Text(
                                stringResource(footerError),
                                modifier =
                                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                                        .testTag("custom-connector-editor-error"),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    OkouFormActions(
                        cancelLabel = stringResource(UiR.string.settings_cancel),
                        confirmLabel =
                            if (editorState.saving) pendingConfirmLabel else idleConfirmLabel,
                        cancel = ::requestClose,
                        confirm = { model.requestCustomEditorSave() },
                        confirmEnabled = editable && !editorState.iconLoading && session.canSubmit,
                        cancelEnabled = !editorState.saving,
                        confirmLayoutLabels = listOf(idleConfirmLabel, pendingConfirmLabel),
                        keepConfirmFocusWhilePending = editorState.saving,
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

    if (LocalDestinationInteractive.current && (confirmDiscard || pendingExit != null)) {
        OkouConfirmationDialog(
            title = stringResource(UiR.string.workflow_discard_title),
            confirm = stringResource(UiR.string.workflow_discard),
            dismissLabel = stringResource(UiR.string.workflow_keep_editing),
            onDismiss = {
                confirmDiscard = false
                onDismissPendingExit()
            },
            onConfirm = {
                val followUp = pendingExit
                confirmDiscard = false
                onDismissPendingExit()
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
private fun CustomConnectorEditorPaneLayout(
    feedback: @Composable () -> Unit,
    minimumBodyHeight: Dp,
    modifier: Modifier = Modifier,
    body: @Composable () -> Unit,
    controls: @Composable () -> Unit,
) {
    val scroll = rememberScrollState()
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val viewportHeight = constraints.maxHeight
        Layout(
            content = {
                Box(Modifier.fillMaxSize()) { body() }
                Column(Modifier.fillMaxWidth()) { controls() }
                Box { feedback() }
            },
            modifier =
                Modifier.widthIn(max = WorkspaceDetailMaxContentWidth)
                    .fillMaxWidth()
                    .verticalScroll(scroll, overscrollEffect = null),
        ) { children, constraints ->
            val loose = constraints.copy(minHeight = 0)
            val group = children[1].measure(loose)
            val bodyHeight =
                maxOf(
                    viewportHeight - group.height,
                    minimumBodyHeight.roundToPx().coerceAtMost(viewportHeight),
                )
            val content =
                children[0].measure(
                    loose.copy(minHeight = bodyHeight, maxHeight = bodyHeight),
                )
            val notice = children[2].measure(loose.copy(maxHeight = viewportHeight))
            layout(constraints.maxWidth, content.height + group.height) {
                content.placeRelative(0, 0)
                group.placeRelative(0, content.height)
                if (notice.height > 0) {
                    val viewportTop = scroll.value
                    val visibleBodyBottom = minOf(content.height, viewportTop + viewportHeight)
                    notice.placeRelative(
                        (constraints.maxWidth - notice.width) / 2,
                        (visibleBodyBottom - notice.height).coerceAtLeast(viewportTop),
                    )
                }
            }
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
            val shape = RoundedCornerShape(12.dp)
            Surface(
                onClick = onPick,
                modifier =
                    Modifier.size(56.dp)
                        .updateFocusOutline(shape, colors.onSurface)
                        .semantics {
                            contentDescription = if (iconLoading) loadingLabel else pickLabel
                        }
                        .testTag("custom-connector-icon-pick"),
                enabled = enabled,
                shape = shape,
                color = colors.surfaceContainerLow,
                border = BorderStroke(1.dp, colors.outlineVariant),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    when {
                        iconLoading ->
                            OkouCircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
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
                    modifier =
                        Modifier.workspaceSearchFocusOutline(CircleShape)
                            .testTag("custom-connector-icon-remove"),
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
    enabled: Boolean,
) {
    if (session.advancedApiPreserved) {
        ConnectorStatusBanner(R.string.connector_custom_manual_advanced_notice)
        return
    }
    val headerLabel = stringResource(R.string.connector_custom_injection_header)
    val queryLabel = stringResource(R.string.connector_custom_injection_query)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            stringResource(R.string.connector_custom_auth_manual_help),
            style = connectorFeedbackType(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        session.injections.forEachIndexed { index, row ->
            key(row.id) {
                Column(
                    modifier =
                        Modifier.fillMaxWidth()
                            .border(
                                1.dp,
                                MaterialTheme.colorScheme.outlineVariant,
                                RoundedCornerShape(12.dp),
                            )
                            .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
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
                                        .workspaceSearchFocusOutline(CircleShape)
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
                        modifier = Modifier.testTag("custom-connector-injection-name-$index"),
                        enabled = enabled,
                        reserveSupportingSpace = false,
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
                        modifier = Modifier.testTag("custom-connector-injection-value-$index"),
                        enabled = enabled,
                        reserveSupportingSpace = false,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    )
                }
            }
        }
        Text(
            stringResource(R.string.connector_custom_injection_secret_help),
            style = connectorFeedbackType(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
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
    enabled: Boolean,
    redirectUrl: String,
    onCopyRedirectUrl: () -> Unit,
) {
    val postLabel = stringResource(R.string.connector_custom_oauth_client_auth_post)
    val basicLabel = stringResource(R.string.connector_custom_oauth_client_auth_basic)
    val publicLabel = stringResource(R.string.connector_custom_oauth_client_auth_none)
    val pkceS256Label = stringResource(R.string.connector_custom_oauth_pkce_s256)
    val pkceNoneLabel = stringResource(R.string.connector_custom_oauth_pkce_none)
    val expandedLabel = stringResource(R.string.connector_permissions_expanded)
    val collapsedLabel = stringResource(R.string.connector_permissions_collapsed)
    var showClientSecret by remember(session) { mutableStateOf(false) }

    fun clientAuthLabel(method: CustomConnectorOAuthTokenEndpointAuthMethod): String =
        when (method) {
            CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretPost -> postLabel
            CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretBasic -> basicLabel
            CustomConnectorOAuthTokenEndpointAuthMethod.None -> publicLabel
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
            modifier = Modifier.testTag("custom-connector-oauth-auth-url"),
            enabled = enabled,
            placeholder = {
                Text(
                    stringResource(R.string.connector_custom_oauth_authorization_url_placeholder),
                    style = connectorBodyType(),
                )
            },
            reserveSupportingSpace = false,
            keyboardOptions =
                KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
        )
        OkouOutlinedTextField(
            state = session.oauthTokenUrl,
            label = stringResource(R.string.connector_custom_oauth_token_url),
            modifier = Modifier.testTag("custom-connector-oauth-token-url"),
            enabled = enabled,
            placeholder = {
                Text(
                    stringResource(R.string.connector_custom_oauth_token_url_placeholder),
                    style = connectorBodyType(),
                )
            },
            reserveSupportingSpace = false,
            keyboardOptions =
                KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
        )
        OkouOutlinedTextField(
            state = session.oauthClientId,
            label = stringResource(R.string.connector_custom_oauth_client_id),
            modifier = Modifier.testTag("custom-connector-oauth-client-id"),
            enabled = enabled,
            reserveSupportingSpace = false,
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
            val secretLabel =
                stringResource(
                    if (session.canKeepStoredClientSecret) {
                        R.string.connector_custom_oauth_new_client_secret
                    } else {
                        R.string.connector_custom_oauth_client_secret
                    },
                )
            OkouOutlinedSecureTextField(
                state = session.oauthClientSecret,
                label = secretLabel,
                modifier = Modifier.testTag("custom-connector-oauth-client-secret"),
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
                supportingText =
                    if (session.canKeepStoredClientSecret) {
                        stringResource(R.string.connector_custom_oauth_keep_secret_help)
                    } else null,
                reserveSupportingSpace = session.canKeepStoredClientSecret,
                textObfuscationMode =
                    if (showClientSecret) TextObfuscationMode.Visible
                    else TextObfuscationMode.Hidden,
            )
        }
        OkouOutlinedTextField(
            state = session.oauthScopesRaw,
            label = stringResource(R.string.connector_custom_oauth_scopes),
            modifier = Modifier.testTag("custom-connector-oauth-scopes"),
            enabled = enabled,
            placeholder = {
                Text(
                    stringResource(R.string.connector_custom_oauth_scopes_placeholder),
                    style = connectorBodyType(),
                )
            },
            supportingText = stringResource(R.string.connector_custom_oauth_scopes_help),
            reserveSupportingSpace = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 2, maxHeightInLines = 4),
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OkouFormLabel(
                stringResource(R.string.connector_custom_oauth_redirect_url),
                Modifier.padding(horizontal = 4.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .border(
                            1.dp,
                            MaterialTheme.colorScheme.outlineVariant,
                            RoundedCornerShape(12.dp),
                        )
                        .padding(start = 12.dp, top = 4.dp, bottom = 4.dp, end = 4.dp),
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
                    modifier =
                        Modifier.workspaceSearchFocusOutline(CircleShape)
                            .testTag("custom-connector-oauth-redirect-copy"),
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
            val toggleShape = RoundedCornerShape(8.dp)
            Row(
                modifier =
                    Modifier.heightIn(min = 48.dp)
                        .updateFocusOutline(toggleShape, MaterialTheme.colorScheme.onSurface)
                        .clip(toggleShape)
                        .clickable(role = Role.Button) { session.oauthOptionsExpanded = !expanded }
                        .padding(vertical = 4.dp)
                        .semantics {
                            stateDescription = if (expanded) expandedLabel else collapsedLabel
                        }
                        .testTag("custom-connector-oauth-options-toggle"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    painter = painterResource(UiR.drawable.okou_ic_chevron_right),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp).rotate(if (expanded) 90f else 0f),
                )
                Text(
                    text = stringResource(R.string.connector_custom_oauth_options),
                    style = connectorFeedbackType(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                val publicClient =
                    session.oauthClientAuth == CustomConnectorOAuthTokenEndpointAuthMethod.None
                Column(
                    modifier =
                        Modifier.fillMaxWidth()
                            .border(
                                1.dp,
                                MaterialTheme.colorScheme.outlineVariant,
                                RoundedCornerShape(12.dp),
                            )
                            .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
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
                        modifier = Modifier.testTag("custom-connector-oauth-resource"),
                        enabled = enabled,
                        reserveSupportingSpace = false,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    )
                    OkouOutlinedTextField(
                        state = session.oauthAudience,
                        label = stringResource(R.string.connector_custom_oauth_audience),
                        modifier = Modifier.testTag("custom-connector-oauth-audience"),
                        enabled = enabled,
                        reserveSupportingSpace = false,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    )
                    OkouOutlinedTextField(
                        state = session.oauthAccessType,
                        label = stringResource(R.string.connector_custom_oauth_access_type),
                        modifier = Modifier.testTag("custom-connector-oauth-access-type"),
                        enabled = enabled,
                        reserveSupportingSpace = false,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    )
                    OkouOutlinedTextField(
                        state = session.oauthPrompt,
                        label = stringResource(R.string.connector_custom_oauth_prompt),
                        modifier = Modifier.testTag("custom-connector-oauth-prompt"),
                        enabled = enabled,
                        reserveSupportingSpace = false,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    )
                }
            }
        }
    }
}
