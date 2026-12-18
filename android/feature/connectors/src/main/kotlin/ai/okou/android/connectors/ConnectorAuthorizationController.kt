package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.continuousRetryDelayMillis
import ai.okou.android.api.isTransientApiFailure
import ai.okou.android.api.nextContinuousRetryIndex
import ai.okou.android.api.retryAfterDelayMillis
import ai.okou.android.api.retryAfterSeconds
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl

private class ReceiptAccountReadSuperseded : CancellationException()

internal fun interface ConnectorDirectoryRefresher {
    fun refresh(browse: Boolean)
}

internal class ConnectorAuthorizationController(
    private val service: ConnectorService,
    private val reads: ConnectorReadRunner,
    private val mutableState: MutableStateFlow<ConnectorUiState>,
    private val clock: TimeSource,
    private val authorized: () -> Boolean,
    private val isOpen: () -> Boolean,
    private val isForeground: () -> Boolean,
    private val onAccountChanged: ((target: ConnectorTarget, connectionId: String?) -> Unit)?,
    private val reportSessionFailure: (Exception, Job?) -> Unit,
    private val readAccounts: suspend (ConnectorTarget) -> List<ConnectorSavedAccount>,
    private val publishAccounts: (ConnectorTarget, List<ConnectorSavedAccount>) -> Unit,
    private val invalidateConnectionReads: () -> Unit,
    private val cancelAccountReads: () -> Unit,
    private val refreshDirectory: ConnectorDirectoryRefresher,
    private val refreshDetail: () -> Unit,
    private val cancelPolicyAccount: (target: ConnectorTarget, connectionId: String) -> Unit,
) {
    private var actionJob: Job? = null
    private var receiptAccountRead: Job? = null
    private var deviceJob: Job? = null
    private var verificationJob: Job? = null
    private var verificationFailures = 0
    private var verificationNotBefore: TimeMark? = null
    private var authorizationDeadline: TimeMark? = null
    private var pendingExternalCode: String? = null
    private var pendingNativeReturnAttemptId: String? = null

    fun isCallerAction(callerJob: Job?): Boolean = callerJob != null && actionJob === callerJob

    fun canStart(): Boolean =
        authorized() &&
            isOpen() &&
            isForeground() &&
            actionJob?.isActive != true &&
            mutableState.value.canChangeAccounts

    fun canStartDefinition(): Boolean =
        authorized() &&
            isOpen() &&
            isForeground() &&
            actionJob?.isActive != true &&
            mutableState.value.canChangeDefinition

    fun pendingTarget(): ConnectorAccountTarget? =
        mutableState.value.action
            ?.takeIf { action ->
                val starting = action.startsAuthorization && action.busy && action.problem == null
                starting || action.authorization != null
            }
            ?.target

    fun pauseVerification() {
        verificationJob?.cancel()
    }

    fun refreshPendingVerification() {
        if (verificationNotBefore == null || !scheduleVerification()) checkAuthorization()
    }

    fun onNativeAuthorizationReturn(attemptId: String): Boolean {
        if (!authorized()) return false
        val action = mutableState.value.action ?: return false
        val step = action.authorization as? ConnectorAuthorization.Browser ?: return false
        if (!action.browserOpened || !step.attemptId.equals(attemptId, ignoreCase = true)) {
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

    fun change(
        target: ConnectorAccountTarget,
        result: ConnectorResult,
        write: suspend () -> Unit,
    ): Boolean {
        if (!canStart()) return false
        return runAction(ConnectorAction(target), refreshOnFailure = false) {
            try {
                write()
            } catch (error: ApiFailure) {
                when {
                    error is ApiFailure.Http && error.status == 404 ->
                        target.connectionId?.let { cancelPolicyAccount(target.target, it) }
                    error.hasUncertainResponse() -> cancelPendingPolicy(target, result)
                }
                throw error
            }
            if (!authorized()) return@runAction
            complete(target, result)
            if (isOpen() && isForeground()) {
                refreshDirectory.refresh(browse = true)
                refreshDetail()
            }
        }
    }

    fun changeDefinition(
        target: ConnectorTarget.Custom,
        result: ConnectorResult,
        onFailure: (Exception) -> ConnectorProblem? = { null },
        write: suspend () -> Unit,
    ): Boolean {
        if (!canStartDefinition()) return false
        val accountTarget = ConnectorAccountTarget(target, null)
        return runAction(
            ConnectorAction(accountTarget),
            refreshOnFailure = false,
            customFailure = onFailure,
        ) {
            write()
            if (!authorized()) return@runAction
            complete(accountTarget, result)
        }
    }

    fun startAuthorization(id: String?, methodId: String, values: Map<String, String>) {
        val state = mutableState.value
        val detail = state.detail.data ?: return
        val builtinTarget = detail.entry.target as? ConnectorTarget.Builtin ?: return
        val target =
            if (id == null) ConnectorAccountTarget(builtinTarget, null)
            else state.currentAccount(id)?.takeIf { it.target == builtinTarget } ?: return
        val method = detail.methods.firstOrNull { it.id == methodId } ?: return
        if (
            state.action?.target == target &&
                state.action.problem == ConnectorProblem.AuthorizationUnconfirmed
        )
            return
        if (
            id != null &&
                state.accountsFor(target.target).find { it.id == id }?.authMethod != methodId
        )
            return
        if (!canStart()) return
        val mayAuthorize =
            method.grantKind == ConnectorAuthGrantKind.Manual ||
                method.grantKind == ConnectorAuthGrantKind.None ||
                method.grantKind == ConnectorAuthGrantKind.Automatic
        runAction(
            ConnectorAction(target, startsAuthorization = true),
            mayAuthorize = mayAuthorize,
        ) {
            // A directory read can observe the grant before its receipt reaches this action.
            cancelAccountReads()
            mutableState.update { current ->
                if (current.connected.startedAt == null) current
                else current.copy(connected = current.connected.copy(startedAt = null))
            }
            when (val step = service.start(target, method, values)) {
                is ConnectorAuthorization.Receipt -> finishAuthorization(target, step.connectionId)
                else -> {
                    val deadline =
                        clock.markNow() +
                            when (step) {
                                is ConnectorAuthorization.Device -> step.expiresIn
                                is ConnectorAuthorization.External -> step.expiresIn
                                else -> 15.minutes
                            }
                    authorizationDeadline = deadline
                    updateAction { it.copy(authorization = step) }
                    if (step is ConnectorAuthorization.Device) {
                        trackDeviceAuthorization(target, step, deadline)
                    }
                }
            }
        }
    }

    fun openBrowser(launch: (HttpUrl) -> Boolean) {
        val action = mutableState.value.action ?: return
        if (!isOpen() || !authorized() || action.busy || action.awaitingExternalReceipt) return
        val step = action.authorization ?: return
        if (step is ConnectorAuthorization.Device && action.browserOpened) return
        if (authorizationExpired()) {
            // The device job may still be receiving the result of a poll sent before expiry.
            if (step !is ConnectorAuthorization.Device) {
                updateAction {
                    it.copy(
                        authorization = null,
                        problem = ConnectorProblem.AuthorizationIncomplete,
                    )
                }
            }
            return
        }
        val url =
            when (step) {
                is ConnectorAuthorization.Browser -> step.url
                is ConnectorAuthorization.Device -> step.url
                is ConnectorAuthorization.External -> step.url
                else -> return
            }
        if (!launch(url)) {
            updateAction { it.copy(problem = ConnectorProblem.BrowserUnavailable) }
            return
        }
        updateAction { it.copy(browserOpened = true, problem = null) }
    }

    private fun trackDeviceAuthorization(
        target: ConnectorAccountTarget,
        step: ConnectorAuthorization.Device,
        deadline: TimeMark,
    ) {
        val slug = target.slug ?: return
        deviceJob?.cancel()
        reads.launchTracked({ deviceJob = it }) {
            val opened =
                withTimeoutOrNull(-deadline.elapsedNow()) {
                    mutableState.first {
                        it.action?.authorization == step && it.action.browserOpened
                    }
                }
            if (opened == null) {
                endDeviceAuthorization(step, ConnectorProblem.DeviceCodeExpired)
                return@launchTracked
            }
            var interval = step.interval
            var nextWaitOverride: Duration? = null
            var outcomeUncertain = false
            while (authorized() && !deadline.hasPassedNow()) {
                val plannedWait = nextWaitOverride ?: interval.coerceAtLeast(1.seconds)
                nextWaitOverride = null
                delay(minOf(plannedWait, -deadline.elapsedNow()))
                if (!authorized() || deadline.hasPassedNow()) break
                try {
                    when (val result = service.pollDevice(slug, step)) {
                        is ConnectorDeviceResult.Waiting -> interval = result.interval
                        is ConnectorDeviceResult.Complete -> {
                            val action = mutableState.value.action ?: return@launchTracked
                            runAction(action) { finishAuthorization(target, result.connectionId) }
                            return@launchTracked
                        }
                        is ConnectorDeviceResult.Terminal -> {
                            endDeviceAuthorization(step, result.problem())
                            return@launchTracked
                        }
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    reportSessionFailure(error, coroutineContext.job)
                    if (!authorized()) return@launchTracked
                    outcomeUncertain = outcomeUncertain || error.hasUncertainResponse()
                    if (!error.isTransientApiFailure()) {
                        if (outcomeUncertain) break
                        endDeviceAuthorization(step, ConnectorProblem.DeviceAuthorizationFailed)
                        return@launchTracked
                    }
                    val retryAfter = retryAfterDelayMillis(error.retryAfterSeconds())?.milliseconds
                    if (retryAfter != null) {
                        nextWaitOverride = retryAfter
                    } else {
                        interval = maxOf(interval, 5.seconds)
                    }
                }
            }
            if (!authorized()) return@launchTracked
            if (outcomeUncertain && mutableState.value.action?.authorization == step) {
                authorizationDeadline = null
                updateAction {
                    it.copy(
                        authorization = ConnectorAuthorization.DeviceVerification(step),
                        browserOpened = false,
                        problem = ConnectorProblem.VerificationPending,
                    )
                }
                checkAuthorization()
            } else {
                endDeviceAuthorization(step, ConnectorProblem.DeviceCodeExpired)
            }
        }
    }

    private fun endDeviceAuthorization(
        step: ConnectorAuthorization,
        problem: ConnectorProblem,
    ) {
        if (mutableState.value.action?.authorization != step) return
        authorizationDeadline = null
        updateAction { it.copy(authorization = null, browserOpened = false, problem = problem) }
    }

    fun completeExternal(code: String) {
        val action = mutableState.value.action ?: return
        val step = action.authorization as? ConnectorAuthorization.External ?: return
        val trimmed = code.trim()
        if (
            !isOpen() ||
                action.busy ||
                action.awaitingExternalReceipt ||
                trimmed.length !in 1..CONNECTOR_EXTERNAL_CODE_LIMIT
        )
            return
        if (authorizationExpired()) {
            updateAction {
                it.copy(authorization = null, problem = ConnectorProblem.AuthorizationIncomplete)
            }
            return
        }
        submitExternalCode(action, step, trimmed)
    }

    fun checkExternalAuthorization() {
        val action = mutableState.value.action ?: return
        val step = action.authorization as? ConnectorAuthorization.External ?: return
        val code = pendingExternalCode ?: return
        if (!isOpen() || !action.awaitingExternalReceipt) return
        // The server can still return the receipt of a completed session after its expiry.
        submitExternalCode(action, step, code)
    }

    private fun submitExternalCode(
        action: ConnectorAction,
        step: ConnectorAuthorization.External,
        code: String,
    ) {
        val slug = action.target.slug ?: return
        runAction(action, mayAuthorize = true) {
            pendingExternalCode = code
            val connectionId =
                try {
                    service.completeExternal(slug, step, code)
                } catch (error: ApiFailure.Http) {
                    if (!action.awaitingExternalReceipt || error.status != 400) throw error
                    // A 400 can also mean that the original exchange is still completing.
                    updateAction { it.copy(problem = ConnectorProblem.VerificationPending) }
                    return@runAction
                }
            pendingExternalCode = null
            finishAuthorization(action.target, connectionId)
        }
    }

    fun checkAuthorization() {
        val action = mutableState.value.action ?: return
        if (!authorized() || !isOpen() || action.busy || actionJob?.isActive == true) return
        when (val step = action.authorization) {
            is ConnectorAuthorization.Receipt ->
                runAction(action) { finishAuthorization(action.target, step.connectionId) }
            is ConnectorAuthorization.DeviceVerification -> {
                val slug = action.target.slug ?: return
                runAction(action) {
                    val result =
                        try {
                            service.pollDevice(slug, step.attempt)
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            reportSessionFailure(error, currentCoroutineContext()[Job])
                            if (!authorized()) return@runAction
                            updateAction {
                                it.copy(
                                    problem =
                                        if (error is ApiFailure.Network)
                                            ConnectorProblem.VerificationNetwork
                                        else ConnectorProblem.VerificationPending,
                                )
                            }
                            return@runAction
                        }
                    when (result) {
                        is ConnectorDeviceResult.Waiting ->
                            updateAction { it.copy(problem = ConnectorProblem.VerificationPending) }
                        is ConnectorDeviceResult.Complete ->
                            finishAuthorization(action.target, result.connectionId)
                        is ConnectorDeviceResult.Terminal ->
                            endDeviceAuthorization(step, result.problem())
                    }
                }
            }
            is ConnectorAuthorization.Browser -> {
                if (!action.browserOpened) return
                val slug = action.target.slug ?: return
                runAction(action) {
                    var receipt = service.oauthCompletion(slug, step.attemptId)
                    if (receipt == null) {
                        delay(700)
                        receipt = service.oauthCompletion(slug, step.attemptId)
                    }
                    if (receipt != null) finishAuthorization(action.target, receipt)
                    else
                        updateAction {
                            it.copy(
                                authorization =
                                    it.authorization.takeUnless { authorizationExpired() },
                                problem = ConnectorProblem.AuthorizationIncomplete,
                            )
                        }
                }
            }
            else -> Unit
        }
    }

    private suspend fun finishAuthorization(target: ConnectorAccountTarget, receipt: String) {
        if (target.connectionId != null && target.connectionId != receipt) {
            updateAction { it.copy(authorization = null) }
            throw ApiFailure.IncompatibleResponse()
        }
        updateAction {
            val authorization =
                when (val previous = it.authorization) {
                    is ConnectorAuthorization.Browser ->
                        ConnectorAuthorization.Receipt(receipt, fromBrowser = true)
                    is ConnectorAuthorization.Device ->
                        ConnectorAuthorization.Receipt(receipt, deviceCode = previous.code)
                    is ConnectorAuthorization.External ->
                        ConnectorAuthorization.Receipt(
                            receipt,
                            externalCodeSessionId = previous.sessionId,
                        )
                    is ConnectorAuthorization.Receipt -> previous
                    null -> ConnectorAuthorization.Receipt(receipt, fromMethodForm = true)
                    else -> ConnectorAuthorization.Receipt(receipt)
                }
            it.copy(authorization = authorization)
        }
        val slug = target.slug ?: return
        val connected = service.accountIsConnected(slug, receipt)
        val accounts = readReceiptAccounts(target.target)
        if (!authorized()) return
        if (
            !connected ||
                accounts.none { it.id == receipt && it.status == ConnectorAccountStatus.Connected }
        ) {
            updateAction {
                it.copy(authorization = null, problem = ConnectorProblem.AuthorizationIncomplete)
            }
            return
        }
        invalidateConnectionReads()
        publishAccounts(target.target, accounts)
        complete(ConnectorAccountTarget(target.target, receipt), ConnectorResult.Authorized)
        if (isOpen()) {
            refreshDirectory.refresh(browse = true)
            refreshDetail()
        }
    }

    private suspend fun readReceiptAccounts(target: ConnectorTarget): List<ConnectorSavedAccount> {
        while (true) {
            try {
                return coroutineScope {
                    val job = coroutineContext.job
                    receiptAccountRead = job
                    try {
                        readAccounts(target)
                    } finally {
                        if (receiptAccountRead === job) receiptAccountRead = null
                    }
                }
            } catch (_: ReceiptAccountReadSuperseded) {
                // The grant already completed. Only its account read needs to run again.
                currentCoroutineContext().ensureActive()
            }
        }
    }

    fun invalidateReceiptAccountRead(target: ConnectorTarget, callerJob: Job? = null) {
        val read = receiptAccountRead ?: return
        if (read !== callerJob && mutableState.value.action?.target?.target == target) {
            read.cancel(ReceiptAccountReadSuperseded())
        }
    }

    fun dismissAction() {
        val state = mutableState.value
        val action = state.action
        if (action?.busy == true) return
        if (action?.reconciling == true) {
            val receipt = action.authorization as? ConnectorAuthorization.Receipt
            if (receipt?.externalCodeSessionId != null) {
                updateAction { it.copy(authorization = receipt.copy(externalCodeSessionId = null)) }
            }
            return
        }
        deviceJob?.cancel()
        deviceJob = null
        verificationJob?.cancel()
        verificationJob = null
        verificationFailures = 0
        verificationNotBefore = null
        authorizationDeadline = null
        pendingExternalCode = null
        pendingNativeReturnAttemptId = null
        mutableState.update { it.copy(action = null) }
        if (action?.startsAuthorization == true && isOpen() && isForeground()) {
            // Complete reads deferred by authorization when the screen is still waiting for them.
            if (state.connected.data == null && state.connected.failure == null) {
                refreshDirectory.refresh(browse = false)
            }
            if (
                state.target == action.target.target &&
                    state.accounts.data == null &&
                    state.accounts.failure == null
            ) {
                refreshDetail()
            }
        }
    }

    private fun authorizationExpired() = authorizationDeadline?.hasPassedNow() == true

    private fun runAction(
        action: ConnectorAction,
        mayAuthorize: Boolean = false,
        refreshOnFailure: Boolean = true,
        customFailure: (Exception) -> ConnectorProblem? = { null },
        block: suspend () -> Unit,
    ): Boolean {
        if (!authorized() || actionJob?.isActive == true) return false
        verificationJob?.cancel()
        verificationJob = null
        verificationNotBefore = null
        mutableState.update { it.copy(action = action.copy(busy = true, problem = null)) }
        reads.launchTracked({ actionJob = it }) {
            try {
                block()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                reportSessionFailure(error, coroutineContext.job)
                if (!authorized()) return@launchTracked
                val overrideProblem = customFailure(error)
                val definitive = error.isDefinitiveAuthorizationFailure()
                val connectionFailed = error.connectionFailed()
                val uncertain = error.hasUncertainResponse()
                val canRetryBrowserReceipt =
                    error.isTransientApiFailure() && !authorizationExpired()
                retryAfterDelayMillis(error.retryAfterSeconds())?.let {
                    verificationNotBefore = clock.markNow() + it.milliseconds
                }
                updateAction {
                    val checkExternalSession =
                        it.authorization is ConnectorAuthorization.External &&
                            (action.awaitingExternalReceipt || uncertain)
                    val verifying =
                        !definitive &&
                            (it.reconciling ||
                                it.awaitingBrowserReceipt && canRetryBrowserReceipt ||
                                checkExternalSession)
                    val problem =
                        overrideProblem
                            ?: when {
                                verifying && connectionFailed ->
                                    ConnectorProblem.VerificationNetwork
                                verifying -> ConnectorProblem.VerificationPending
                                connectionFailed -> ConnectorProblem.Network
                                (mayAuthorize || it.reconciling) && uncertain ->
                                    ConnectorProblem.AuthorizationUnconfirmed
                                else -> ConnectorProblem.Failed
                            }
                    val clearStep =
                        definitive && it.reconciling ||
                            problem == ConnectorProblem.AuthorizationUnconfirmed
                    it.copy(
                        authorization = if (clearStep) null else it.authorization,
                        problem = problem,
                    )
                }
                if (
                    mutableState.value.action?.problem == ConnectorProblem.AuthorizationUnconfirmed
                ) {
                    // The user can inspect the saved accounts after closing the form.
                    // A read started before the attempt cannot establish that list.
                    invalidateConnectionReads()
                    action.target.connectionId?.let {
                        cancelPolicyAccount(action.target.target, it)
                    }
                    mutableState.update { state ->
                        if (state.target != action.target.target) state
                        else
                            state.copy(
                                accounts = ConnectorRead(),
                                cachedAccounts =
                                    state.accounts.takeIf { it.data != null }
                                        ?: state.cachedAccounts,
                            )
                    }
                }
                if (refreshOnFailure && isOpen() && isForeground()) {
                    refreshDirectory.refresh(browse = true)
                    refreshDetail()
                }
            } finally {
                val currentJob = coroutineContext.job
                if (actionJob === currentJob) {
                    if (
                        action.authorization is ConnectorAuthorization.External &&
                            (!authorized() ||
                                mutableState.value.action?.awaitingExternalReceipt != true)
                    )
                        pendingExternalCode = null
                    mutableState.update { state ->
                        val current = state.action
                        if (current?.busy == true) state.copy(action = current.copy(busy = false))
                        else state
                    }
                    val pendingNativeReturn = pendingNativeReturnAttemptId
                    pendingNativeReturnAttemptId = null
                    val current = mutableState.value.action
                    val browser = current?.authorization as? ConnectorAuthorization.Browser
                    if (
                        currentJob.isActive &&
                            isOpen() &&
                            authorized() &&
                            pendingNativeReturn != null &&
                            current?.browserOpened == true &&
                            browser?.attemptId == pendingNativeReturn
                    ) {
                        actionJob = null
                        checkAuthorization()
                    } else {
                        scheduleVerification()
                    }
                }
            }
        }
        return true
    }

    private fun scheduleVerification(): Boolean {
        val action = mutableState.value.action
        val authReadback =
            action?.authorization is ConnectorAuthorization.Receipt ||
                action?.let {
                    it.awaitingBrowserReceipt &&
                        (it.problem == ConnectorProblem.VerificationPending ||
                            it.problem == ConnectorProblem.VerificationNetwork)
                } == true
        if (!isOpen() || !isForeground() || !authorized() || !authReadback) return false
        if (verificationJob?.isActive == true) return true
        val wait =
            verificationNotBefore?.let { -it.elapsedNow() }
                ?: continuousRetryDelayMillis(verificationFailures).milliseconds.also {
                    verificationFailures = nextContinuousRetryIndex(verificationFailures, null)
                }
        val completingAction = actionJob
        reads.launchTracked({ verificationJob = it }) {
            delay(wait)
            // Retry-After can be zero while the current action is still unwinding.
            completingAction?.join()
            if (verificationJob === coroutineContext.job) verificationJob = null
            if (authorized() && isOpen() && isForeground()) checkAuthorization()
        }
        return true
    }

    private fun complete(target: ConnectorAccountTarget, result: ConnectorResult) {
        authorizationDeadline = null
        verificationFailures = 0
        verificationNotBefore = null
        pendingNativeReturnAttemptId = null
        cancelPendingPolicy(target, result)
        mutableState.update { it.copy(action = ConnectorAction(target, result = result)) }
        if (
            result == ConnectorResult.Authorized ||
                result == ConnectorResult.Disconnected ||
                result == ConnectorResult.CustomDeleted
        ) {
            onAccountChanged?.invoke(target.target, target.connectionId)
        }
    }

    private fun cancelPendingPolicy(target: ConnectorAccountTarget, result: ConnectorResult) {
        val changedConnection =
            target.connectionId.takeIf {
                result == ConnectorResult.Authorized || result == ConnectorResult.Disconnected
            } ?: return
        cancelPolicyAccount(target.target, changedConnection)
    }

    private fun updateAction(update: (ConnectorAction) -> ConnectorAction) {
        if (authorized())
            mutableState.update { state -> state.copy(action = state.action?.let(update)) }
    }

    fun cancelJobsExcept(callerJob: Job?) {
        actionJob = cancelOtherJob(actionJob, callerJob)
        deviceJob = cancelOtherJob(deviceJob, callerJob)
        verificationJob = cancelOtherJob(verificationJob, callerJob)
    }

    fun resetOnEviction(keepCallerAction: Boolean) {
        if (!keepCallerAction) {
            authorizationDeadline = null
            pendingExternalCode = null
            pendingNativeReturnAttemptId = null
            verificationFailures = 0
            verificationNotBefore = null
        }
    }

    fun clearIfUnauthorized() {
        if (authorized()) return
        deviceJob?.cancel()
        deviceJob = null
        verificationJob?.cancel()
        verificationJob = null
        authorizationDeadline = null
        pendingExternalCode = null
        pendingNativeReturnAttemptId = null
        verificationFailures = 0
        verificationNotBefore = null
        mutableState.update { if (it.action == null) it else it.copy(action = null) }
    }
}

private fun ConnectorDeviceResult.Terminal.problem() =
    when (this) {
        ConnectorDeviceResult.Terminal.Denied -> ConnectorProblem.DeviceAuthorizationDenied
        ConnectorDeviceResult.Terminal.Expired -> ConnectorProblem.DeviceCodeExpired
        ConnectorDeviceResult.Terminal.Failed -> ConnectorProblem.DeviceAuthorizationFailed
    }

private val ConnectorAction.awaitingBrowserReceipt: Boolean
    get() = browserOpened && authorization is ConnectorAuthorization.Browser
