package ai.okou.android.connectors

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFooter
import ai.okou.android.OkouFormLayout
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetFeedbackPlacement
import ai.okou.android.chat.ConversationTextAction
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.okouFoldTurn
import ai.okou.android.feature.connectors.R
import ai.okou.android.okouFormFooterAllowance
import ai.okou.android.openWebLink
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Base64

private val basicAuthSecretTemplateRegex =
    Regex("""^Basic\s+\{\{\s*secrets\.([a-z][a-z0-9_]*)\s*\}\}$""", RegexOption.IGNORE_CASE)

internal fun basicAuthSecretKeys(connector: CustomConnectorDefinition): Set<String> = buildSet {
    for (injection in connector.headerInjections) {
        val match = basicAuthSecretTemplateRegex.matchEntire(injection.valueTemplate.trim())
        val key = match?.groupValues?.getOrNull(1)
        if (key != null) add(key)
    }
}

internal fun encodeBasicAuthCredentials(username: String, password: String): String? {
    if (username.contains(':') || (username.isEmpty() && password.isEmpty())) return null
    return Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
}

private class BasicAuthDraftState(
    val username: TextFieldState = TextFieldState(),
    val password: TextFieldState = TextFieldState(),
) {
    var expanded by mutableStateOf(false)
    var lastEncoded: String? = null

    fun clear() {
        username.edit { replace(0, length, "") }
        password.edit { replace(0, length, "") }
        lastEncoded = null
    }
}

@Composable
fun CustomConnectorAuthorizationHost(
    authorization: CustomConnectorAuthorization,
    close: () -> Unit,
    presented: Boolean = true,
    accessLost: State<Boolean>? = null,
) {
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { authorization.resume() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { authorization.pause() }
    if (!presented) return
    val state by authorization.state.collectAsStateWithLifecycle()
    val current = state ?: return
    if (accessLost?.value == true) {
        ConnectorSheetHost(
            verificationOnlySheetSpec(
                cancel = close,
                canDismiss = current.canDismissConversationPanel,
                busy = current.busy,
                verify =
                    if (current.reconciling || current.awaitingBrowserReceipt)
                        authorization::checkAuthorization
                    else null,
            ),
        )
        return
    }
    CustomConnectorAuthorizationSheet(
        authorization = authorization,
        state = current,
        cancel = close,
    )
}

@Composable
fun CustomConnectorAuthorizationSheet(
    authorization: CustomConnectorAuthorization,
    state: CustomConnectorAuthorizationState,
    cancel: () -> Unit,
) {
    ConnectorSheetHost(
        rememberCustomConnectorAuthorizationSheetSpec(
            authorization = authorization,
            state = state,
            cancel = cancel,
        ),
    )
}

@Composable
internal fun rememberCustomConnectorAuthorizationSheetSpec(
    authorization: CustomConnectorAuthorization,
    state: CustomConnectorAuthorizationState,
    cancel: () -> Unit,
    readFeedback: SnackbarHostState? = null,
): ConnectorSheetSpec {
    val connector = state.connector
    val isReconnect = state.connectionId != null
    val actionLabel =
        when {
            isReconnect -> UiR.string.okou_action_reconnect
            state.addingAccount -> R.string.connector_add
            else -> R.string.connector_connect
        }
    val title =
        stringResource(
            UiR.string.okou_metadata,
            stringResource(actionLabel),
            connector.displayName,
        )
    val isOAuth =
        connector.authMode == CustomConnectorAuthMode.OAuth ||
            connector.authMode == CustomConnectorAuthMode.Automatic
    val basicAuthKeys =
        remember(connector.id, connector.headerInjections) { basicAuthSecretKeys(connector) }
    val hasSecretField =
        !isOAuth && connector.fields.any { it.kind == CustomConnectorFieldKind.Secret }
    val idle = !state.busy && state.authorizedConnectionId == null
    val canDismiss = state.canDismissConversationPanel
    val step = state.step
    val browserOpened = state.browserOpened
    val browserVerification = step is CustomConnectorAuthorizationStep.Browser && browserOpened
    val browserReceipt = step is CustomConnectorAuthorizationStep.Receipt && step.fromBrowser
    val canContinue = idle && !state.reconciling

    val fieldKeys = remember(connector.id, connector.fields) { connector.fields.map { it.key } }
    val fieldStates =
        if (!isOAuth) {
            remember(connector.id, state.connectionId, fieldKeys) {
                fieldKeys.associateWith { TextFieldState() }
            }
        } else emptyMap()
    val basicAuthDrafts =
        if (!isOAuth && basicAuthKeys.isNotEmpty()) {
            remember(connector.id, state.connectionId, fieldKeys, basicAuthKeys) {
                connector.fields
                    .filter {
                        it.kind == CustomConnectorFieldKind.Secret && it.key in basicAuthKeys
                    }
                    .associate { it.key to BasicAuthDraftState() }
            }
        } else emptyMap()
    DisposableEffect(fieldStates, basicAuthDrafts) {
        onDispose {
            for (fieldState in fieldStates.values) {
                fieldState.edit { replace(0, length, "") }
            }
            for (draft in basicAuthDrafts.values) {
                draft.clear()
            }
        }
    }
    for ((fieldKey, draft) in basicAuthDrafts) {
        val secretState = fieldStates[fieldKey] ?: continue
        LaunchedEffect(secretState, draft) {
            snapshotFlow { draft.username.text.toString() to draft.password.text.toString() }
                .collect { (username, password) ->
                    if (username.isEmpty() && password.isEmpty()) {
                        if (draft.lastEncoded != null) {
                            draft.lastEncoded = null
                            if (secretState.text.isNotEmpty()) {
                                secretState.edit { replace(0, length, "") }
                            }
                        }
                    } else {
                        val encoded = encodeBasicAuthCredentials(username, password).orEmpty()
                        draft.lastEncoded = encoded
                        if (secretState.text.toString() != encoded) {
                            secretState.edit { replace(0, length, encoded) }
                        }
                    }
                }
        }
        LaunchedEffect(secretState, draft) {
            snapshotFlow { secretState.text.toString() }
                .collect { currentSecret ->
                    if (
                        currentSecret == secretState.text.toString() &&
                            (draft.username.text.isNotEmpty() ||
                                draft.password.text.isNotEmpty()) &&
                            currentSecret != draft.lastEncoded
                    ) {
                        draft.clear()
                    }
                }
        }
    }

    val context = LocalContext.current
    val continueInBrowser = { authorization.openBrowser { openWebLink(context, it) } }
    if (step is CustomConnectorAuthorizationStep.Browser) {
        LaunchedWhenInteractive(step, canContinue, browserOpened, state.problem) {
            if (canContinue && !browserOpened && state.problem == null) continueInBrowser()
        }
    }

    val normalizedValues =
        if (!isOAuth && step == null) {
            normalizedCustomConnectorValues(
                connector,
                fieldStates.mapValues { it.value.text.toString() },
            )
        } else emptyList()
    val hasInvalidBasicAuth = basicAuthDrafts.values.any { it.username.text.contains(':') }
    val canSubmitValues =
        !isOAuth &&
            !hasInvalidBasicAuth &&
            canSubmitCustomConnectorValues(
                connector,
                normalizedValues,
                state.missingRequiredFields,
            )
    val directSubmission = !isOAuth || connector.authMode == CustomConnectorAuthMode.Automatic
    val checkingAuthorization =
        !idle &&
            (state.authorizedConnectionId != null ||
                browserVerification ||
                step is CustomConnectorAuthorizationStep.Receipt ||
                step == null && directSubmission)
    val startingAuthorization = !idle && !checkingAuthorization
    val methodSubmitLabel = if (isOAuth) R.string.connector_continue_provider else actionLabel
    val submitLabel =
        when (step) {
            is CustomConnectorAuthorizationStep.Browser ->
                when {
                    checkingAuthorization -> UiR.string.chat_project_checking
                    startingAuthorization -> UiR.string.okou_action_submitting
                    browserOpened -> R.string.connector_verify_authorization
                    else -> R.string.connector_open_provider
                }
            is CustomConnectorAuthorizationStep.Receipt ->
                if (checkingAuthorization) UiR.string.chat_project_checking
                else R.string.connector_verify_authorization
            null ->
                when {
                    checkingAuthorization -> UiR.string.chat_project_checking
                    startingAuthorization -> UiR.string.okou_action_submitting
                    else -> methodSubmitLabel
                }
        }
    val canSubmit =
        when (step) {
            is CustomConnectorAuthorizationStep.Receipt -> idle
            is CustomConnectorAuthorizationStep.Browser -> canContinue
            null ->
                canContinue &&
                    state.problem != ConnectorProblem.AuthorizationUnconfirmed &&
                    (isOAuth || canSubmitValues)
        }

    val direct =
        isOAuth ||
            (connector.authMode == CustomConnectorAuthMode.None && connector.fields.isEmpty())
    val startingDirectly = direct && step == null && canSubmit && state.problem == null
    LaunchedWhenInteractive(connector.id, state.connectionId, enabled = startingDirectly) {
        if (isOAuth) authorization.startOAuth() else authorization.submitValues(emptyMap())
    }

    return ConnectorSheetSpec(
        title = title,
        onDismiss = cancel,
        contentKey = "custom-auth:${connector.id}:${state.connectionId}",
        dismissible = canDismiss,
        secure = hasSecretField,
        actionStatusHeight = okouFormFooterAllowance(),
        feedback =
            readFeedback?.let {
                SettingsSheetFeedback(
                    it,
                    SettingsSheetFeedbackPlacement.OutsidePanel,
                    manageTimeout = false,
                )
            },
        actions = {
            OkouFormFooter(
                statusLabels =
                    if (connector.authMode == CustomConnectorAuthMode.Automatic) {
                        customConnectorAutomaticAuthorizationStatusLabels
                    } else {
                        customConnectorAuthorizationStatusLabels
                    },
                modifier = Modifier.testTag("connector-authorization-actions"),
                status = {
                    if (idle) {
                        state.problem?.let {
                            ConnectorAuthorizationFeedback(
                                it,
                                Modifier.padding(top = OkouFormLayout.ActionGap),
                            )
                        }
                    }
                },
            ) {
                OkouFormActions(
                    cancelLabel = stringResource(UiR.string.settings_cancel),
                    confirmLabel = stringResource(submitLabel),
                    cancel = cancel,
                    confirm = {
                        when (step) {
                            is CustomConnectorAuthorizationStep.Browser ->
                                if (browserOpened) authorization.checkAuthorization()
                                else continueInBrowser()
                            is CustomConnectorAuthorizationStep.Receipt ->
                                authorization.checkAuthorization()
                            null ->
                                if (isOAuth) {
                                    authorization.startOAuth()
                                } else {
                                    authorization.submitValues(
                                        fieldStates.mapValues { it.value.text.toString() },
                                    )
                                }
                        }
                    },
                    confirmEnabled = canSubmit,
                    cancelEnabled = canDismiss,
                    confirmLayoutLabels =
                        buildList {
                            add(stringResource(methodSubmitLabel))
                            if (isOAuth) add(stringResource(UiR.string.okou_action_submitting))
                            add(stringResource(UiR.string.chat_project_checking))
                            add(stringResource(R.string.connector_verify_authorization))
                            if (isOAuth) add(stringResource(R.string.connector_open_provider))
                        },
                    confirmPending = !idle,
                    secondaryAction = {
                        if (browserVerification || browserReceipt) {
                            OkouActionButton(
                                stringResource(R.string.connector_open_provider),
                                continueInBrowser,
                                treatment = OkouActionTreatment.Outline,
                                enabled = canContinue,
                            )
                        }
                    },
                )
            }
        },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CustomConnectorMark(
                id = connector.id,
                displayName = connector.displayName,
                iconDataUrl = connector.iconDataUrl,
                size = 24.dp,
            )
            Column {
                Text(connector.displayName, style = MaterialTheme.typography.titleSmall)
                ConnectorAuthorizationAccount(state.accountLabel)
            }
        }
        when {
            step is CustomConnectorAuthorizationStep.Browser || browserReceipt ->
                SettingsSheetDescription(stringResource(R.string.connector_return_browser))
            isOAuth ->
                SettingsSheetDescription(stringResource(R.string.connector_authorize_browser))
            connector.fields.isEmpty() ->
                SettingsSheetDescription(stringResource(R.string.connector_authorize_no_auth))
            else -> {
                val configuredSet =
                    remember(state.configuredFieldKeys) { state.configuredFieldKeys.toSet() }
                val missingRequiredSet =
                    remember(state.missingRequiredFields) { state.missingRequiredFields.toSet() }
                val configuredLabel = stringResource(R.string.connector_field_configured)
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    for (field in connector.fields) {
                        key(field.key) {
                            val requiredNow = field.key in missingRequiredSet
                            val fieldLabel =
                                if (requiredNow)
                                    stringResource(
                                        UiR.string.browser_input_required_label,
                                        field.label,
                                    )
                                else field.label
                            val support =
                                listOfNotNull(
                                        configuredLabel.takeIf { field.key in configuredSet },
                                        field.description?.takeIf(String::isNotBlank),
                                    )
                                    .joinToString(" · ")
                                    .takeIf(String::isNotEmpty)
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                ConnectorInput(
                                    label = fieldLabel,
                                    state = fieldStates.getValue(field.key),
                                    readOnly = !canContinue,
                                    secret = field.kind == CustomConnectorFieldKind.Secret,
                                    supportingText = support,
                                )
                                basicAuthDrafts[field.key]?.let { draft ->
                                    BasicAuthHelperSection(
                                        fieldKey = field.key,
                                        draft = draft,
                                        readOnly = !canContinue,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BasicAuthHelperSection(
    fieldKey: String,
    draft: BasicAuthDraftState,
    readOnly: Boolean,
) {
    val expanded = draft.expanded
    val expandedLabel = stringResource(UiR.string.okou_expanded)
    val collapsedLabel = stringResource(UiR.string.okou_collapsed)
    val usernameInvalid = draft.username.text.contains(':')
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ConversationTextAction(
            onClick = { draft.expanded = !expanded },
            modifier =
                Modifier.semantics {
                        stateDescription = if (expanded) expandedLabel else collapsedLabel
                    }
                    .testTag("connector-basic-auth-toggle-$fieldKey"),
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
                    text = stringResource(R.string.connector_basic_auth_toggle),
                    style = connectorFeedbackType(),
                    color = contentColor,
                )
            }
        }
        if (expanded) {
            ConnectorFieldGroup {
                Text(
                    text = stringResource(R.string.connector_basic_auth_description),
                    style = connectorFeedbackType(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ConnectorInput(
                    label = stringResource(R.string.connector_basic_auth_username),
                    state = draft.username,
                    readOnly = readOnly,
                    secret = false,
                    supportingText =
                        if (usernameInvalid) {
                            stringResource(R.string.connector_basic_auth_username_colon_error)
                        } else null,
                    reserveSupportingSpace = true,
                    isError = usernameInvalid,
                    testTag = "connector-basic-auth-username-$fieldKey",
                )
                ConnectorInput(
                    label = stringResource(UiR.string.okou_label_password),
                    state = draft.password,
                    readOnly = readOnly,
                    secret = true,
                    testTag = "connector-basic-auth-password-$fieldKey",
                )
            }
        }
    }
}

private val customConnectorAuthorizationStatusLabels =
    listOf(
            ConnectorProblem.Failed,
            ConnectorProblem.Network,
            ConnectorProblem.BrowserUnavailable,
            ConnectorProblem.AuthorizationIncomplete,
            ConnectorProblem.AuthorizationUnconfirmed,
            ConnectorProblem.VerificationPending,
            ConnectorProblem.VerificationNetwork,
        )
        .map(::connectorActionProblemMessage)

private val customConnectorAutomaticAuthorizationStatusLabels =
    customConnectorAuthorizationStatusLabels +
        listOf(
                ConnectorProblem.AutomaticOAuthAuthenticationResponseInvalid,
                ConnectorProblem.AutomaticOAuthDiscoveryInvalid,
                ConnectorProblem.AutomaticOAuthAuthorizationUnsupported,
                ConnectorProblem.AutomaticOAuthClientRegistrationUnavailable,
                ConnectorProblem.AutomaticOAuthClientRegistrationRejected,
                ConnectorProblem.AutomaticOAuthClientRegistrationInvalid,
                ConnectorProblem.AutomaticOAuthClientRegistrationConflict,
                ConnectorProblem.AutomaticOAuthUnsafeUrl,
                ConnectorProblem.AutomaticOAuthProviderUnavailable,
                ConnectorProblem.AutomaticOAuthBindingChanged,
            )
            .map(::connectorActionProblemMessage)
