package ai.okou.android.connectors

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFooter
import ai.okou.android.OkouFormLayout
import ai.okou.android.SettingsSheet
import ai.okou.android.api.generated.CustomConnectorAuthMode
import ai.okou.android.api.generated.CustomConnectorFieldKind
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R
import ai.okou.android.okouFormFooterAllowance
import ai.okou.android.openWebLink
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun CustomConnectorAuthorizationHost(
    authorization: CustomConnectorAuthorization,
    close: () -> Unit,
    presented: Boolean = true,
) {
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { authorization.resume() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { authorization.pause() }
    if (!presented) return
    val state by authorization.state.collectAsStateWithLifecycle()
    val current = state ?: return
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
    val connector = state.connector
    val isReconnect = state.connectionId != null
    val actionLabel =
        if (isReconnect) R.string.connector_reauthorize else R.string.connector_connect
    val title =
        stringResource(
            R.string.connector_authorization,
            stringResource(actionLabel),
            connector.displayName,
        )
    val isOAuth =
        connector.authMode == CustomConnectorAuthMode.OAUTH ||
            connector.authMode == CustomConnectorAuthMode.AUTOMATIC
    val hasSecretField =
        !isOAuth && connector.fields.any { it.kind == CustomConnectorFieldKind.SECRET }
    val idle = !state.busy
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
    DisposableEffect(fieldStates) {
        onDispose {
            for (fieldState in fieldStates.values) {
                fieldState.edit { replace(0, length, "") }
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
    val canSubmitValues =
        !isOAuth &&
            canSubmitCustomConnectorValues(
                connector,
                normalizedValues,
                state.missingRequiredFields,
            )
    val directSubmission = !isOAuth || connector.authMode == CustomConnectorAuthMode.AUTOMATIC
    val checkingAuthorization =
        !idle &&
            (browserVerification ||
                step is CustomConnectorAuthorizationStep.Receipt ||
                step == null && directSubmission)
    val startingAuthorization = !idle && !checkingAuthorization
    val methodSubmitLabel = if (isOAuth) R.string.connector_continue_provider else actionLabel
    val submitLabel =
        when (step) {
            is CustomConnectorAuthorizationStep.Browser ->
                when {
                    checkingAuthorization -> R.string.connector_checking_code
                    startingAuthorization -> R.string.connector_submitting
                    browserOpened -> R.string.connector_verify_authorization
                    else -> R.string.connector_open_provider
                }
            is CustomConnectorAuthorizationStep.Receipt ->
                if (checkingAuthorization) R.string.connector_checking_code
                else R.string.connector_verify_authorization
            null ->
                when {
                    checkingAuthorization -> R.string.connector_checking_code
                    startingAuthorization -> R.string.connector_submitting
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

    SettingsSheet(
        title,
        cancel,
        modifier = Modifier.testTag("connector-sheet"),
        pinActions = true,
        animateSize = true,
        fullScreenInShortWindow = true,
        dismissible = canDismiss,
        secure = hasSecretField,
        actionStatusHeight = okouFormFooterAllowance(),
        actions = {
            OkouFormFooter(
                statusLabels = customConnectorAuthorizationStatusLabels,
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
                            if (isOAuth) add(stringResource(R.string.connector_submitting))
                            add(stringResource(R.string.connector_checking_code))
                            add(stringResource(R.string.connector_verify_authorization))
                            if (isOAuth) add(stringResource(R.string.connector_open_provider))
                        },
                    keepConfirmFocusWhilePending = !idle,
                    secondaryAction = {
                        if (browserVerification || browserReceipt) {
                            ConnectorButton(
                                stringResource(R.string.connector_open_provider),
                                continueInBrowser,
                                treatment = ConnectorButtonTreatment.Outline,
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
                Text(stringResource(R.string.connector_return_browser), style = connectorBodyType())
            isOAuth ->
                Text(
                    stringResource(R.string.connector_authorize_browser),
                    style = connectorBodyType(),
                )
            connector.fields.isEmpty() ->
                Text(
                    stringResource(R.string.connector_authorize_no_auth),
                    style = connectorBodyType(),
                )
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
                            ConnectorInput(
                                label = fieldLabel,
                                state = fieldStates.getValue(field.key),
                                readOnly = !canContinue,
                                secret = field.kind == CustomConnectorFieldKind.SECRET,
                                supportingText = support,
                            )
                        }
                    }
                }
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
