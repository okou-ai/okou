package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.continuousRetryDelayMillis
import ai.okou.android.api.isTransientApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.nextContinuousRetryIndex
import ai.okou.android.api.retryAfterDelayMillis
import ai.okou.android.api.retryAfterSeconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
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
    private val scope: CoroutineScope,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val clock: TimeSource = TimeSource.Monotonic,
    private val authorized: () -> Boolean = { true },
) {
    private val mutable = MutableStateFlow<CustomConnectorAuthorizationState?>(null)
    val state: StateFlow<CustomConnectorAuthorizationState?> = mutable.asStateFlow()

    private var actionJob: Job? = null
    private var verificationJob: Job? = null
    private var verificationFailures = 0
    private var verificationNotBefore: TimeMark? = null
    private var authorizationDeadline: TimeMark? = null
    private var pendingNativeReturnAttemptId: String? = null
    private var foreground = true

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
        if (!authorized()) return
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

    fun clear() {
        actionJob?.cancel()
        actionJob = null
        verificationJob?.cancel()
        verificationJob = null
        verificationFailures = 0
        verificationNotBefore = null
        authorizationDeadline = null
        pendingNativeReturnAttemptId = null
        mutable.value = null
    }

    fun resume() {
        foreground = true
        if (!authorized()) {
            clear()
            return
        }
        if (mutable.value != null) {
            if (verificationNotBefore == null || !scheduleVerification()) checkAuthorization()
        }
    }

    fun pause() {
        foreground = false
        verificationJob?.cancel()
        verificationJob = null
    }

    fun onNativeAuthorizationReturn(attemptId: String): Boolean {
        if (!authorized()) {
            clear()
            return false
        }
        val current = mutable.value ?: return false
        val step = current.step as? CustomConnectorAuthorizationStep.Browser ?: return false
        if (!current.browserOpened || !step.attemptId.equals(attemptId, ignoreCase = true)) {
            return false
        }
        verificationJob?.cancel()
        verificationJob = null
        verificationNotBefore = null
        verificationFailures = 0
        if (actionJob?.isActive == true) {
            pendingNativeReturnAttemptId = step.attemptId
        } else {
            pendingNativeReturnAttemptId = null
            checkAuthorization()
        }
        return true
    }

    fun startOAuth() {
        if (!authorized()) {
            clear()
            return
        }
        val current = mutable.value ?: return
        if (
            current.busy ||
                current.step != null ||
                current.authorizedConnectionId != null ||
                current.problem == ConnectorProblem.AuthorizationUnconfirmed
        ) {
            return
        }
        val mode = current.connector.authMode
        if (mode != CustomConnectorAuthMode.OAuth && mode != CustomConnectorAuthMode.Automatic) {
            return
        }
        runAction(mayAuthorize = mode == CustomConnectorAuthMode.Automatic) {
            when (
                val result = service.startCustomOAuth(current.connector.id, current.connectionId)
            ) {
                is CustomConnectorOAuthStartResult.Connected -> {
                    if (!authorized()) return@runAction
                    finishAuthorization(
                        current.connector,
                        current.connectionId,
                        result.connectionId,
                    )
                }
                is CustomConnectorOAuthStartResult.Authorization -> {
                    if (!authorized()) return@runAction
                    authorizationDeadline = clock.markNow() + 15.minutes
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
        if (!authorized()) {
            clear()
            return
        }
        val current = mutable.value ?: return
        if (
            current.busy ||
                current.step != null ||
                current.authorizedConnectionId != null ||
                current.problem == ConnectorProblem.AuthorizationUnconfirmed
        ) {
            return
        }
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
        runAction(mayAuthorize = true) {
            val receipt =
                service.setCustomValues(current.connector.id, current.connectionId, values)
            if (!authorized()) return@runAction
            finishAuthorization(current.connector, current.connectionId, receipt)
        }
    }

    fun openBrowser(launch: (HttpUrl) -> Boolean) {
        if (!authorized()) {
            clear()
            return
        }
        val current = mutable.value ?: return
        if (current.busy || current.authorizedConnectionId != null) return
        val browser = current.step as? CustomConnectorAuthorizationStep.Browser ?: return
        if (authorizationExpired()) {
            updateState {
                it.copy(
                    step = null,
                    browserOpened = false,
                    problem = ConnectorProblem.AuthorizationIncomplete,
                )
            }
            return
        }
        if (!launch(browser.url)) {
            updateState { it.copy(problem = ConnectorProblem.BrowserUnavailable) }
            return
        }
        updateState { it.copy(browserOpened = true, problem = null) }
    }

    fun checkAuthorization() {
        if (!authorized()) {
            clear()
            return
        }
        val current = mutable.value ?: return
        if (current.busy || actionJob?.isActive == true || current.authorizedConnectionId != null) {
            return
        }
        when (val step = current.step) {
            is CustomConnectorAuthorizationStep.Receipt ->
                runAction {
                    finishAuthorization(current.connector, current.connectionId, step.connectionId)
                }
            is CustomConnectorAuthorizationStep.Browser -> {
                if (!current.browserOpened) return
                runAction {
                    var receipt =
                        service.customOAuthCompletion(current.connector.id, step.attemptId)
                    if (!authorized()) return@runAction
                    if (receipt == null) {
                        delay(700)
                        if (!authorized()) return@runAction
                        receipt =
                            service.customOAuthCompletion(current.connector.id, step.attemptId)
                        if (!authorized()) return@runAction
                    }
                    if (receipt != null) {
                        finishAuthorization(current.connector, current.connectionId, receipt)
                    } else {
                        val expired = authorizationExpired()
                        updateState {
                            it.copy(
                                step = it.step.takeUnless { expired },
                                browserOpened = it.browserOpened && !expired,
                                problem = ConnectorProblem.AuthorizationIncomplete,
                            )
                        }
                    }
                }
            }
            null -> Unit
        }
    }

    private suspend fun finishAuthorization(
        connector: CustomConnectorDefinition,
        expectedConnectionId: String?,
        receipt: String,
    ) {
        if (
            expectedConnectionId != null && !expectedConnectionId.equals(receipt, ignoreCase = true)
        ) {
            updateState { it.copy(step = null, browserOpened = false) }
            throw ApiFailure.IncompatibleResponse()
        }
        updateState {
            val receiptStep =
                when (val previous = it.step) {
                    is CustomConnectorAuthorizationStep.Browser ->
                        CustomConnectorAuthorizationStep.Receipt(receipt, fromBrowser = true)
                    is CustomConnectorAuthorizationStep.Receipt -> previous
                    null -> CustomConnectorAuthorizationStep.Receipt(receipt)
                }
            it.copy(step = receiptStep)
        }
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
        if (!authorized()) return
        if (!connected) {
            updateState {
                it.copy(
                    step = null,
                    browserOpened = false,
                    problem = ConnectorProblem.AuthorizationIncomplete,
                )
            }
            return
        }
        authorizationDeadline = null
        verificationFailures = 0
        verificationNotBefore = null
        pendingNativeReturnAttemptId = null
        updateState {
            it.copy(
                step = null,
                browserOpened = false,
                problem = null,
                authorizedConnectionId = receipt,
            )
        }
    }

    private fun runAction(mayAuthorize: Boolean = false, block: suspend () -> Unit) {
        if (!authorized()) {
            clear()
            return
        }
        if (actionJob?.isActive == true || mutable.value == null) return
        verificationJob?.cancel()
        verificationJob = null
        verificationNotBefore = null
        updateState { it.copy(busy = true, problem = null) }
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    block()
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    if (error is ApiFailure && error.isWorkspaceSessionFailure()) {
                        onSessionFailure(error)
                    }
                    if (clearIfUnauthorized()) return@launch
                    val definitive = error.isDefinitiveAuthorizationFailure()
                    val connectionFailed = error.connectionFailed()
                    val uncertain = error.hasUncertainResponse()
                    val canRetryBrowserReceipt =
                        error.isTransientApiFailure() && !authorizationExpired()
                    retryAfterDelayMillis(error.retryAfterSeconds())?.let {
                        verificationNotBefore = clock.markNow() + it.milliseconds
                    }
                    updateState {
                        val verifying =
                            !definitive &&
                                (it.reconciling ||
                                    it.awaitingBrowserReceipt && canRetryBrowserReceipt)
                        it.copy(
                            step = if (definitive && it.reconciling) null else it.step,
                            browserOpened =
                                if (definitive && it.reconciling) false else it.browserOpened,
                            problem =
                                when {
                                    verifying && connectionFailed ->
                                        ConnectorProblem.VerificationNetwork
                                    verifying -> ConnectorProblem.VerificationPending
                                    connectionFailed -> ConnectorProblem.Network
                                    (mayAuthorize || it.reconciling) && uncertain ->
                                        ConnectorProblem.AuthorizationUnconfirmed
                                    else -> ConnectorProblem.Failed
                                },
                        )
                    }
                } finally {
                    val currentJob = coroutineContext.job
                    if (actionJob === currentJob) {
                        if (authorized()) {
                            updateState { if (it.busy) it.copy(busy = false) else it }
                            val pendingNativeReturn = pendingNativeReturnAttemptId
                            pendingNativeReturnAttemptId = null
                            val current = mutable.value
                            val browser = current?.step as? CustomConnectorAuthorizationStep.Browser
                            if (
                                currentJob.isActive &&
                                    current != null &&
                                    current.authorizedConnectionId == null &&
                                    current.browserOpened &&
                                    pendingNativeReturn != null &&
                                    browser?.attemptId == pendingNativeReturn
                            ) {
                                actionJob = null
                                checkAuthorization()
                            } else {
                                scheduleVerification()
                            }
                        } else {
                            clearIfUnauthorized()
                        }
                    }
                }
            }
        actionJob = job
        job.start()
    }

    private fun scheduleVerification(): Boolean {
        if (!foreground || !authorized()) return false
        val current = mutable.value ?: return false
        val authReadback =
            current.reconciling ||
                current.awaitingBrowserReceipt &&
                    (current.problem == ConnectorProblem.VerificationPending ||
                        current.problem == ConnectorProblem.VerificationNetwork)
        if (!authReadback) return false
        if (verificationJob?.isActive == true) return true
        val wait =
            verificationNotBefore?.let { -it.elapsedNow() }
                ?: continuousRetryDelayMillis(verificationFailures).milliseconds.also {
                    verificationFailures = nextContinuousRetryIndex(verificationFailures, null)
                }
        val completingAction = actionJob
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                delay(wait)
                completingAction?.join()
                if (verificationJob === coroutineContext.job) verificationJob = null
                if (foreground && authorized()) checkAuthorization()
            }
        verificationJob = job
        job.start()
        return true
    }

    private fun clearIfUnauthorized(): Boolean {
        if (authorized()) return false
        verificationJob?.cancel()
        verificationJob = null
        verificationFailures = 0
        verificationNotBefore = null
        authorizationDeadline = null
        pendingNativeReturnAttemptId = null
        mutable.value = null
        return true
    }

    private fun authorizationExpired(): Boolean = authorizationDeadline?.hasPassedNow() == true

    private fun updateState(
        update: (CustomConnectorAuthorizationState) -> CustomConnectorAuthorizationState,
    ) {
        if (authorized()) mutable.update { current -> current?.let(update) }
    }
}
