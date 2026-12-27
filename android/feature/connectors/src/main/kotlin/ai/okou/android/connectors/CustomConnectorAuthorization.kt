package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.HttpUrl

internal fun normalizedCustomConnectorValues(
    connector: CustomConnectorDefinition,
    rawValues: Map<String, String>,
): List<CustomConnectorFieldValue> =
    connector.fields.mapNotNull { field ->
        val raw = rawValues[field.key] ?: return@mapNotNull null
        val normalized = raw.trim()
        if (normalized.isEmpty()) return@mapNotNull null
        CustomConnectorFieldValue(
            key = field.key,
            kind = field.kind,
            value = normalized,
        )
    }

internal fun canSubmitCustomConnectorValues(
    connector: CustomConnectorDefinition,
    values: List<CustomConnectorFieldValue>,
    missingRequiredFields: List<String>,
): Boolean {
    val submittedKeys = values.mapTo(mutableSetOf()) { it.key }
    val hasRequired = missingRequiredFields.all { it in submittedKeys }
    return hasRequired &&
        (connector.authMode == CustomConnectorAuthMode.None || values.isNotEmpty())
}

sealed interface CustomConnectorAuthorizationStep {
    data class Browser(val url: HttpUrl, val attemptId: String) : CustomConnectorAuthorizationStep

    data class Receipt(val connectionId: String, val fromBrowser: Boolean = false) :
        CustomConnectorAuthorizationStep
}

data class CustomConnectorAuthorizationState(
    val connector: CustomConnectorDefinition,
    val connectionId: String?,
    val accountLabel: String?,
    val missingRequiredFields: List<String>,
    val configuredFieldKeys: List<String>,
    val addingAccount: Boolean = false,
    val proactiveReconnect: Boolean = false,
    val busy: Boolean = false,
    val step: CustomConnectorAuthorizationStep? = null,
    val browserOpened: Boolean = false,
    val problem: ConnectorProblem? = null,
    val authorizedConnectionId: String? = null,
) {
    val reconciling: Boolean
        get() = step is CustomConnectorAuthorizationStep.Receipt

    val awaitingBrowserReceipt: Boolean
        get() = browserOpened && step is CustomConnectorAuthorizationStep.Browser

    val canDismissConversationPanel: Boolean
        get() = !busy && !reconciling && authorizedConnectionId == null
}

class CustomConnectorAuthorization(
    private val service: ConnectorService,
    scope: CoroutineScope,
    private val onSessionFailure: (ApiFailure) -> Unit,
    clock: TimeSource = TimeSource.Monotonic,
    authorized: () -> Boolean = { true },
) {
    private val mutable = MutableStateFlow<CustomConnectorAuthorizationState?>(null)
    val state: StateFlow<CustomConnectorAuthorizationState?> = mutable.asStateFlow()
    private var foreground = true

    private val runner =
        ConnectorAuthorizationRunner(
            scope = scope,
            clock = clock,
            authorized = authorized,
            canScheduleVerification = { foreground && mutable.value != null },
            readSnapshot = {
                mutable.value?.let { current ->
                    AuthorizationSnapshot(
                        reconciling = current.reconciling,
                        browserAttempt =
                            (current.step as? CustomConnectorAuthorizationStep.Browser)?.let {
                                ConnectorBrowserAttempt(it.attemptId, current.browserOpened)
                            },
                        problem = current.problem,
                        canHandleNativeReturn = current.authorizedConnectionId == null,
                    )
                }
            },
            reportSessionFailure = { error, _ ->
                if (error is ApiFailure && error.isWorkspaceSessionFailure()) {
                    onSessionFailure(error)
                }
            },
            setBusy = { busy -> updateState { if (it.busy != busy) it.copy(busy = busy) else it } },
            onClearState = { mutable.value = null },
            onTriggerCheckAuthorization = ::checkAuthorization,
        )

    val canDismiss: Boolean
        get() = mutable.value?.canDismissConversationPanel != false

    fun open(
        connector: CustomConnectorDefinition,
        account: CustomConnectorAccountReview?,
        connectionId: String?,
        addingAccount: Boolean = false,
        proactiveReconnect: Boolean = false,
    ) {
        clear()
        if (!runner.ensureAuthorized()) return
        val missingRequired =
            when {
                connector.integrationManaged ->
                    connector.managedStatus?.missingRequiredFields
                        ?: connector.fields.filter { it.required }.map { it.key }
                connectionId != null && account != null -> account.missingRequiredFields
                else -> connector.fields.filter { it.required }.map { it.key }
            }
        val configuredKeys =
            when {
                connector.integrationManaged ->
                    connector.managedStatus?.configuredFieldKeys.orEmpty()
                connectionId != null && account != null -> account.configuredFieldKeys
                else -> emptyList()
            }
        mutable.value =
            CustomConnectorAuthorizationState(
                connector = connector,
                connectionId = connectionId,
                accountLabel = account?.label,
                missingRequiredFields = missingRequired,
                configuredFieldKeys = configuredKeys,
                addingAccount = addingAccount,
                proactiveReconnect = proactiveReconnect,
            )
    }

    fun clear() = runner.clearAll()

    fun resume() {
        foreground = true
        if (!runner.ensureAuthorized()) return
        if (mutable.value != null) runner.refreshPendingVerification()
    }

    fun pause() {
        foreground = false
        runner.pauseVerification()
    }

    fun onNativeAuthorizationReturn(attemptId: String, ticket: String? = null): Boolean =
        runner.onNativeAuthorizationReturn(attemptId, ticket)

    fun startOAuth() {
        if (!runner.ensureAuthorized()) return
        val current = mutable.value ?: return
        if (!canStartSubmission(current)) return
        val mode = current.connector.authMode
        if (mode != CustomConnectorAuthMode.OAuth && mode != CustomConnectorAuthMode.Automatic) {
            return
        }
        val mayAuthorize = mode == CustomConnectorAuthMode.Automatic
        runner.runExclusive(
            onStart = ::markBusyStart,
            onFailure = { error ->
                val automaticProblem =
                    if (mode == CustomConnectorAuthMode.Automatic) automaticOAuthProblem(error)
                    else null
                applyFailure(
                    if (automaticProblem != null) {
                        AuthorizationFailureOutcome(problem = automaticProblem)
                    } else {
                        error.directStartFailure(mayAuthorize)
                    },
                )
            },
        ) {
            val proof = ConnectorOAuthProof()
            when (
                val result = runner.fenced {
                    service.startCustomOAuth(current.connector.id, current.connectionId, proof)
                }
            ) {
                is CustomConnectorOAuthStartResult.Connected ->
                    finishAuthorization(
                        current.connector,
                        current.connectionId,
                        result.connectionId,
                        mayAuthorizeOnMismatch = mayAuthorize,
                    )
                is CustomConnectorOAuthStartResult.Authorization -> {
                    runner.retainProof(proof)
                    runner.setDeadline(OAUTH_AUTHORIZATION_WINDOW)
                    updateState {
                        it.copy(
                            step =
                                CustomConnectorAuthorizationStep.Browser(
                                    result.url,
                                    result.attemptId,
                                ),
                        )
                    }
                }
            }
        }
    }

    fun submitValues(rawValues: Map<String, String>) {
        if (!runner.ensureAuthorized()) return
        val current = mutable.value ?: return
        if (!canStartSubmission(current)) return
        val mode = current.connector.authMode
        if (mode != CustomConnectorAuthMode.Manual && mode != CustomConnectorAuthMode.None) {
            return
        }
        val values = normalizedCustomConnectorValues(current.connector, rawValues)
        if (
            !canSubmitCustomConnectorValues(
                current.connector,
                values,
                current.missingRequiredFields,
            )
        ) {
            return
        }
        runner.runExclusive(
            onStart = ::markBusyStart,
            onFailure = { applyFailure(it.directStartFailure(mayAuthorize = true)) },
        ) {
            val receipt = runner.fenced {
                service.setCustomValues(current.connector.id, current.connectionId, values)
            }
            finishAuthorization(
                current.connector,
                current.connectionId,
                receipt,
                mayAuthorizeOnMismatch = true,
            )
        }
    }

    fun openBrowser(launch: (HttpUrl) -> Boolean) {
        if (!runner.ensureAuthorized()) return
        val current = mutable.value ?: return
        if (current.busy || current.authorizedConnectionId != null) return
        val browser = current.step as? CustomConnectorAuthorizationStep.Browser ?: return
        when (runner.launchBrowser(browser.url, launch)) {
            BrowserLaunchOutcome.Expired ->
                updateState {
                    it.copy(
                        step = null,
                        browserOpened = false,
                        problem = ConnectorProblem.AuthorizationIncomplete,
                    )
                }
            BrowserLaunchOutcome.Unavailable ->
                updateState { it.copy(problem = ConnectorProblem.BrowserUnavailable) }
            BrowserLaunchOutcome.Opened ->
                updateState { it.copy(browserOpened = true, problem = null) }
        }
    }

    fun checkAuthorization() {
        if (!runner.ensureAuthorized()) return
        val current = mutable.value ?: return
        if (current.busy || runner.isActionActive || current.authorizedConnectionId != null) {
            return
        }
        when (val step = current.step) {
            is CustomConnectorAuthorizationStep.Receipt ->
                runner.runExclusive(onStart = ::markBusyStart) {
                    finishAuthorization(current.connector, current.connectionId, step.connectionId)
                }
            is CustomConnectorAuthorizationStep.Browser -> {
                if (!current.browserOpened) return
                runner.checkBrowserCompletion(
                    service = service,
                    attemptId = step.attemptId,
                    onStart = ::markBusyStart,
                    readCompletion = {
                        service.customOAuthCompletion(current.connector.id, step.attemptId)
                    },
                    onReceipt = { receipt ->
                        finishAuthorization(current.connector, current.connectionId, receipt)
                    },
                    onIncomplete = { expired ->
                        updateState {
                            it.copy(
                                step = it.step.takeUnless { expired },
                                browserOpened = it.browserOpened && !expired,
                                problem = ConnectorProblem.AuthorizationIncomplete,
                            )
                        }
                    },
                    onFailure = ::applyFailure,
                )
            }
            null -> Unit
        }
    }

    private suspend fun finishAuthorization(
        connector: CustomConnectorDefinition,
        expectedConnectionId: String?,
        receipt: String,
        mayAuthorizeOnMismatch: Boolean = false,
    ) {
        runner.verifyReceipt(
            receipt = receipt,
            expectedConnectionId = expectedConnectionId,
            ignoreCaseConnectionId = true,
            mayAuthorizeOnMismatch = mayAuthorizeOnMismatch,
            onEnterReceipt = {
                updateState {
                    val receiptStep =
                        when (val previous = it.step) {
                            is CustomConnectorAuthorizationStep.Browser ->
                                CustomConnectorAuthorizationStep.Receipt(
                                    receipt,
                                    fromBrowser = true,
                                )
                            is CustomConnectorAuthorizationStep.Receipt -> previous
                            null -> CustomConnectorAuthorizationStep.Receipt(receipt)
                        }
                    it.copy(step = receiptStep)
                }
            },
            verify = {
                val connected =
                    if (connector.integrationManaged) {
                        val refreshed = service.customConnectorById(connector.id)
                        if (refreshed == null) {
                            false
                        } else {
                            val status = refreshed.requireManagedStatus()
                            if (
                                status.connected &&
                                    status.connectedAccountId != null &&
                                    !status.connectedAccountId.equals(receipt, ignoreCase = true)
                            ) {
                                throw ApiFailure.IncompatibleResponse()
                            }
                            status.connected
                        }
                    } else {
                        service.customAccountIsConnected(connector.id, receipt)
                    }
                if (connected) Unit else null
            },
            onIncomplete = {
                updateState {
                    it.copy(
                        step = null,
                        browserOpened = false,
                        problem = ConnectorProblem.AuthorizationIncomplete,
                    )
                }
            },
            onConfirmed = {
                updateState {
                    it.copy(
                        step = null,
                        browserOpened = false,
                        problem = null,
                        authorizedConnectionId = receipt,
                    )
                }
            },
            onFailure = ::applyFailure,
        )
    }

    private fun canStartSubmission(current: CustomConnectorAuthorizationState): Boolean =
        !current.busy &&
            current.step == null &&
            current.authorizedConnectionId == null &&
            current.problem != ConnectorProblem.AuthorizationUnconfirmed

    private fun markBusyStart() {
        updateState { it.copy(busy = true, problem = null) }
    }

    private fun applyFailure(outcome: AuthorizationFailureOutcome) {
        if (outcome.clearStep) runner.resetTracking()
        updateState {
            it.copy(
                step = if (outcome.clearStep) null else it.step,
                browserOpened = if (outcome.clearStep) false else it.browserOpened,
                problem = outcome.problem,
            )
        }
    }

    private fun updateState(
        update: (CustomConnectorAuthorizationState) -> CustomConnectorAuthorizationState,
    ) {
        if (runner.isAuthorized()) mutable.update { current -> current?.let(update) }
    }
}

internal fun automaticOAuthProblem(error: Exception): ConnectorProblem? {
    val http = error as? ApiFailure.Http ?: return null
    return when (http.code) {
        "MCP_OAUTH_AUTHENTICATION_RESPONSE_INVALID" ->
            ConnectorProblem.AutomaticOAuthAuthenticationResponseInvalid
        "MCP_OAUTH_DISCOVERY_INVALID" -> ConnectorProblem.AutomaticOAuthDiscoveryInvalid
        "MCP_OAUTH_AUTHORIZATION_UNSUPPORTED" ->
            ConnectorProblem.AutomaticOAuthAuthorizationUnsupported
        "MCP_OAUTH_CLIENT_REGISTRATION_UNAVAILABLE" ->
            ConnectorProblem.AutomaticOAuthClientRegistrationUnavailable
        "MCP_OAUTH_CLIENT_REGISTRATION_REJECTED" ->
            ConnectorProblem.AutomaticOAuthClientRegistrationRejected
        "MCP_OAUTH_CLIENT_REGISTRATION_INVALID" ->
            ConnectorProblem.AutomaticOAuthClientRegistrationInvalid
        "MCP_OAUTH_CLIENT_REGISTRATION_CONFLICT" ->
            ConnectorProblem.AutomaticOAuthClientRegistrationConflict
        "MCP_OAUTH_UNSAFE_URL" -> ConnectorProblem.AutomaticOAuthUnsafeUrl
        "MCP_OAUTH_PROVIDER_UNAVAILABLE" -> ConnectorProblem.AutomaticOAuthProviderUnavailable
        "MCP_OAUTH_BINDING_CHANGED" -> ConnectorProblem.AutomaticOAuthBindingChanged
        else -> null
    }
}
