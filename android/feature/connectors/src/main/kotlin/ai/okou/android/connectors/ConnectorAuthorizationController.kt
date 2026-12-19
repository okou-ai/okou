package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isTransientApiFailure
import ai.okou.android.api.retryAfterDelayMillis
import ai.okou.android.api.retryAfterSeconds
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
    scope: CoroutineScope,
    private val mutableState: MutableStateFlow<ConnectorUiState>,
    clock: TimeSource,
    authorized: () -> Boolean,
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
    private var receiptAccountRead: Job? = null
    private var deviceJob: Job? = null
    private var pendingExternalCode: String? = null
    private var dropboxSuspended: Boolean = false

    private val runner =
        ConnectorAuthorizationRunner(
            scope = scope,
            clock = clock,
            authorized = authorized,
            canScheduleVerification = { isOpen() && isForeground() },
            readSnapshot = {
                mutableState.value.action?.let { action ->
                    val browserAttempt =
                        when (val step = action.authorization) {
                            is ConnectorAuthorization.Browser ->
                                ConnectorBrowserAttempt(step.attemptId, action.browserOpened)
                            is ConnectorAuthorization.StravaNative ->
                                ConnectorBrowserAttempt(step.attemptId, action.browserOpened)
                            else -> null
                        }
                    AuthorizationSnapshot(
                        reconciling = action.reconciling,
                        browserAttempt = browserAttempt,
                        problem = action.problem,
                        canHandleNativeReturn = isOpen(),
                        awaitingNativeCodeReceipt =
                            action.authorization is ConnectorAuthorization.NativeCodeVerification,
                    )
                }
            },
            reportSessionFailure = reportSessionFailure,
            setBusy = { busy ->
                mutableState.update { state ->
                    val current = state.action
                    if (current != null && current.busy != busy) {
                        state.copy(action = current.copy(busy = busy))
                    } else {
                        state
                    }
                }
            },
            onClearState = {
                deviceJob = null
                pendingExternalCode = null
                dropboxSuspended = false
                mutableState.update { if (it.action == null) it else it.copy(action = null) }
            },
            onTriggerCheckAuthorization = ::checkAuthorization,
        )

    fun isCallerAction(callerJob: Job?): Boolean = runner.isCallerAction(callerJob)

    fun canStart(): Boolean =
        runner.isAuthorized() &&
            isOpen() &&
            isForeground() &&
            !runner.isActionActive &&
            mutableState.value.canChangeAccounts

    fun canStartDefinition(): Boolean =
        runner.isAuthorized() &&
            isOpen() &&
            isForeground() &&
            !runner.isActionActive &&
            mutableState.value.canChangeDefinition

    fun pendingTarget(): ConnectorAccountTarget? =
        mutableState.value.action
            ?.takeIf { action ->
                val starting = action.startsAuthorization && action.busy && action.problem == null
                starting || action.authorization != null
            }
            ?.target

    fun pauseVerification() {
        val action = mutableState.value.action
        if (
            action != null &&
                !action.busy &&
                action.nativeLaunched &&
                action.authorization is ConnectorAuthorization.DropboxNative
        ) {
            dropboxSuspended = true
        }
        runner.pauseVerification()
    }

    fun refreshPendingVerification() {
        val action = mutableState.value.action
        if (
            dropboxSuspended &&
                action != null &&
                !action.busy &&
                action.nativeLaunched &&
                action.authorization is ConnectorAuthorization.DropboxNative
        ) {
            dropboxSuspended = false
            dismissAction()
            return
        }
        runner.refreshPendingVerification()
    }

    fun onNativeAuthorizationReturn(attemptId: String): Boolean =
        runner.onNativeAuthorizationReturn(attemptId)

    fun change(
        target: ConnectorAccountTarget,
        result: ConnectorResult,
        write: suspend () -> Unit,
    ): Boolean {
        if (!canStart()) return false
        return runMutation(
            target = target,
            result = result,
            onFailure = { error ->
                when {
                    error is ApiFailure.Http && error.status == 404 ->
                        target.connectionId?.let { cancelPolicyAccount(target.target, it) }
                    error.hasUncertainResponse() -> cancelPendingPolicy(target, result)
                }
                null
            },
            afterSuccess = {
                if (isOpen() && isForeground()) {
                    refreshDirectory.refresh(browse = true)
                    refreshDetail()
                }
            },
            write = write,
        )
    }

    fun changeDefinition(
        target: ConnectorTarget.Custom,
        result: ConnectorResult,
        onFailure: (Exception) -> ConnectorProblem? = { null },
        write: suspend () -> Unit,
    ): Boolean {
        if (!canStartDefinition()) return false
        return runMutation(
            target = ConnectorAccountTarget(target, null),
            result = result,
            onFailure = onFailure,
            write = write,
        )
    }

    fun startAuthorization(
        id: String?,
        methodId: String,
        values: Map<String, String>,
        allowNativeApp: Boolean = true,
        nativeAppClientId: String? = null,
    ) {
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
        runAuthorization(
            action = ConnectorAction(target, startsAuthorization = true),
            classifyFailure = { error -> error.directStartFailure(mayAuthorize) },
        ) {
            // A directory read can observe the grant before its receipt reaches this action.
            cancelAccountReads()
            mutableState.update { current ->
                if (current.connected.startedAt == null) current
                else current.copy(connected = current.connected.copy(startedAt = null))
            }
            when (
                val step = runner.fenced {
                    service.start(target, method, values, allowNativeApp, nativeAppClientId)
                }
            ) {
                is ConnectorAuthorization.Receipt ->
                    finishAuthorization(
                        target,
                        step.connectionId,
                        mayAuthorizeOnMismatch = mayAuthorize,
                    )
                else -> {
                    val duration =
                        when (step) {
                            is ConnectorAuthorization.Device -> step.expiresIn
                            is ConnectorAuthorization.External -> step.expiresIn
                            else -> OAUTH_AUTHORIZATION_WINDOW
                        }
                    val deadline = runner.setDeadline(duration)
                    updateAction { it.copy(authorization = step) }
                    if (step is ConnectorAuthorization.Device) {
                        trackDeviceAuthorization(target, step, deadline)
                    }
                }
            }
        }
    }

    fun openBrowser(launch: (HttpUrl) -> Boolean) {
        if (!runner.ensureAuthorized()) return
        val action = mutableState.value.action ?: return
        if (!isOpen() || action.busy || action.awaitingExternalReceipt) return
        val step = action.authorization ?: return
        if (step is ConnectorAuthorization.Device && action.browserOpened) return
        val url =
            when (step) {
                is ConnectorAuthorization.Browser -> step.url
                is ConnectorAuthorization.Device -> step.url
                is ConnectorAuthorization.External -> step.url
                else -> return
            }
        when (runner.launchBrowser(url, launch)) {
            BrowserLaunchOutcome.Expired -> {
                // The device job may still be receiving the result of a poll sent before expiry.
                if (step !is ConnectorAuthorization.Device) {
                    updateAction {
                        it.copy(
                            authorization = null,
                            browserOpened = false,
                            problem = ConnectorProblem.AuthorizationIncomplete,
                        )
                    }
                }
            }
            BrowserLaunchOutcome.Unavailable ->
                updateAction { it.copy(problem = ConnectorProblem.BrowserUnavailable) }
            BrowserLaunchOutcome.Opened ->
                updateAction { it.copy(browserOpened = true, problem = null) }
        }
    }

    fun openStravaNative(attemptId: String, launch: (HttpUrl) -> Boolean) {
        if (!runner.ensureAuthorized()) return
        val action = mutableState.value.action ?: return
        val step = action.authorization as? ConnectorAuthorization.StravaNative ?: return
        if (!isOpen() || action.busy || runner.isActionActive || step.attemptId != attemptId) return
        when (runner.launchBrowser(step.url, launch)) {
            BrowserLaunchOutcome.Expired ->
                updateAction {
                    it.copy(
                        authorization = null,
                        browserOpened = false,
                        problem = ConnectorProblem.AuthorizationIncomplete,
                    )
                }
            BrowserLaunchOutcome.Unavailable -> fallbackNativeToBrowser(attemptId)
            BrowserLaunchOutcome.Opened ->
                updateAction { it.copy(browserOpened = true, problem = null) }
        }
    }

    fun launchDropboxNative(
        attemptId: String,
        launch: (ConnectorAuthorization.DropboxNative) -> Boolean,
    ) {
        if (!runner.ensureAuthorized()) return
        val action = mutableState.value.action ?: return
        val step = action.authorization as? ConnectorAuthorization.DropboxNative ?: return
        if (
            !isOpen() ||
                action.busy ||
                runner.isActionActive ||
                action.nativeLaunched ||
                step.attemptId != attemptId
        ) {
            return
        }
        if (runner.isExpired()) {
            updateAction {
                it.copy(
                    authorization = null,
                    nativeLaunched = false,
                    problem = ConnectorProblem.AuthorizationIncomplete,
                )
            }
            return
        }
        dropboxSuspended = false
        if (launch(step)) {
            updateAction { it.copy(nativeLaunched = true, problem = null) }
        } else {
            fallbackNativeToBrowser(attemptId)
        }
    }

    fun completeDropboxNativeAuthorization(authState: String, code: String): Boolean {
        if (!runner.ensureAuthorized()) return false
        val action = mutableState.value.action ?: return false
        val step = action.authorization as? ConnectorAuthorization.DropboxNative ?: return false
        if (action.busy || runner.isActionActive || !action.nativeLaunched) return false
        if (!constantTimeEquals(step.expectedAuthState, authState)) return false
        val trimmed = code.trim()
        if (trimmed.isEmpty()) return false
        dropboxSuspended = false
        if (runner.isExpired()) {
            updateAction {
                it.copy(
                    authorization = null,
                    nativeLaunched = false,
                    problem = ConnectorProblem.AuthorizationIncomplete,
                )
            }
            return true
        }
        completeNativeCodeAuthorization(action, step.attemptId, step.state, trimmed)
        return true
    }

    fun beginGoogleNativeAuthorization(attemptId: String): Boolean {
        if (!runner.ensureAuthorized()) return false
        val action = mutableState.value.action ?: return false
        val step = action.authorization as? ConnectorAuthorization.GoogleNative ?: return false
        if (
            !isOpen() ||
                action.busy ||
                runner.isActionActive ||
                action.nativeLaunched ||
                step.attemptId != attemptId
        ) {
            return false
        }
        if (runner.isExpired()) {
            updateAction {
                it.copy(
                    authorization = null,
                    nativeLaunched = false,
                    problem = ConnectorProblem.AuthorizationIncomplete,
                )
            }
            return false
        }
        updateAction { it.copy(nativeLaunched = true, problem = null) }
        return true
    }

    fun resetGoogleNativeLaunch(attemptId: String) {
        val action = mutableState.value.action ?: return
        val step = action.authorization as? ConnectorAuthorization.GoogleNative ?: return
        if (action.busy || !action.nativeLaunched || step.attemptId != attemptId) return
        updateAction { it.copy(nativeLaunched = false) }
    }

    fun fallbackNativeToBrowser(attemptId: String) {
        if (!runner.ensureAuthorized()) return
        val action = mutableState.value.action ?: return
        val step = action.authorization as? ConnectorAuthorization.NativeApp ?: return
        if (!isOpen() || action.busy || step.attemptId != attemptId) return
        dropboxSuspended = false
        if (runner.isExpired()) {
            updateAction {
                it.copy(
                    authorization = null,
                    browserOpened = false,
                    nativeLaunched = false,
                    problem = ConnectorProblem.AuthorizationIncomplete,
                )
            }
            return
        }
        runAuthorization(
            action =
                action.copy(
                    authorization = null,
                    browserOpened = false,
                    nativeLaunched = false,
                ),
            classifyFailure = { error -> error.directStartFailure(mayAuthorize = false) },
        ) {
            val browser = runner.fenced {
                service.startBrowserOAuthFallback(action.target, step.methodId)
            }
            runner.setDeadline(OAUTH_AUTHORIZATION_WINDOW)
            updateAction {
                it.copy(
                    authorization = browser,
                    browserOpened = false,
                    nativeLaunched = false,
                    problem = null,
                )
            }
        }
    }

    fun cancelGoogleNativeAuthorization(attemptId: String) {
        val action = mutableState.value.action ?: return
        val step = action.authorization as? ConnectorAuthorization.GoogleNative ?: return
        if (action.busy || step.attemptId != attemptId) return
        dismissAction()
    }

    fun completeGoogleNativeAuthorization(attemptId: String, serverAuthCode: String) {
        if (!runner.ensureAuthorized()) return
        val action = mutableState.value.action ?: return
        val step = action.authorization as? ConnectorAuthorization.GoogleNative ?: return
        if (!isOpen() || action.busy || step.attemptId != attemptId) return
        val trimmed = serverAuthCode.trim()
        if (trimmed.isEmpty()) {
            fallbackNativeToBrowser(attemptId)
            return
        }
        if (runner.isExpired()) {
            updateAction {
                it.copy(
                    authorization = null,
                    nativeLaunched = false,
                    problem = ConnectorProblem.AuthorizationIncomplete,
                )
            }
            return
        }
        completeNativeCodeAuthorization(action, step.attemptId, step.state, trimmed)
    }

    private fun completeNativeCodeAuthorization(
        action: ConnectorAction,
        attemptId: String,
        state: String,
        code: String,
    ) {
        val slug = action.target.slug ?: return
        runner.runExclusive(
            onStart = { startBusyAction(action) },
            onFailure = { error -> handleNativeCodeFailure(action.target, error) },
        ) {
            runner.fenced { service.completeNativeCode(slug, state, code) }
            runner.clearDeadline()
            updateAction {
                it.copy(
                    authorization = ConnectorAuthorization.NativeCodeVerification(attemptId),
                    nativeLaunched = false,
                )
            }
            checkNativeCodeReceipt(action.target, slug, attemptId)
        }
    }

    private fun trackDeviceAuthorization(
        target: ConnectorAccountTarget,
        step: ConnectorAuthorization.Device,
        deadline: TimeMark,
    ) {
        val slug = target.slug ?: return
        deviceJob?.cancel()
        runner.launchAuxiliary({ deviceJob = it }) {
            val opened =
                withTimeoutOrNull(-deadline.elapsedNow()) {
                    mutableState.first {
                        it.action?.authorization == step && it.action.browserOpened
                    }
                }
            if (opened == null) {
                if (runner.ensureAuthorized()) {
                    endDeviceAuthorization(step, ConnectorProblem.DeviceCodeExpired)
                }
                return@launchAuxiliary
            }
            var interval = step.interval
            var nextWaitOverride: Duration? = null
            var outcomeUncertain = false
            while (runner.isAuthorized() && !deadline.hasPassedNow()) {
                val plannedWait = nextWaitOverride ?: interval.coerceAtLeast(1.seconds)
                nextWaitOverride = null
                delay(minOf(plannedWait, -deadline.elapsedNow()))
                if (!runner.ensureAuthorized() || deadline.hasPassedNow()) break
                try {
                    when (val result = runner.fenced { service.pollDevice(slug, step) }) {
                        is ConnectorDeviceResult.Waiting -> interval = result.interval
                        is ConnectorDeviceResult.Complete -> {
                            val action = mutableState.value.action ?: return@launchAuxiliary
                            runner.runExclusive(onStart = { startBusyAction(action) }) {
                                finishAuthorization(target, result.connectionId)
                            }
                            return@launchAuxiliary
                        }
                        is ConnectorDeviceResult.Terminal -> {
                            endDeviceAuthorization(step, result.problem())
                            return@launchAuxiliary
                        }
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    reportSessionFailure(error, coroutineContext.job)
                    if (!runner.ensureAuthorized()) return@launchAuxiliary
                    currentCoroutineContext().ensureActive()
                    outcomeUncertain = outcomeUncertain || error.hasUncertainResponse()
                    if (!error.isTransientApiFailure()) {
                        if (outcomeUncertain) break
                        endDeviceAuthorization(step, ConnectorProblem.DeviceAuthorizationFailed)
                        return@launchAuxiliary
                    }
                    val retryAfter = retryAfterDelayMillis(error.retryAfterSeconds())?.milliseconds
                    if (retryAfter != null) {
                        nextWaitOverride = retryAfter
                    } else {
                        interval = maxOf(interval, 5.seconds)
                    }
                }
            }
            if (!runner.ensureAuthorized()) return@launchAuxiliary
            if (outcomeUncertain && mutableState.value.action?.authorization == step) {
                runner.clearDeadline()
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
        runner.clearDeadline()
        updateAction { it.copy(authorization = null, browserOpened = false, problem = problem) }
    }

    fun completeExternal(code: String) {
        if (!runner.ensureAuthorized()) return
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
        if (runner.isExpired()) {
            updateAction {
                it.copy(
                    authorization = null,
                    browserOpened = false,
                    problem = ConnectorProblem.AuthorizationIncomplete,
                )
            }
            return
        }
        submitExternalCode(action, step, trimmed)
    }

    fun checkExternalAuthorization() {
        if (!runner.ensureAuthorized()) return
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
        val alreadyAwaitingReceipt = action.awaitingExternalReceipt
        runAuthorization(
            action = action,
            classifyFailure = { error ->
                classifyExternalCodeFailure(error, alreadyAwaitingReceipt)
            },
            onFinish = {
                if (mutableState.value.action?.awaitingExternalReceipt != true) {
                    pendingExternalCode = null
                }
            },
        ) {
            pendingExternalCode = code
            val connectionId =
                try {
                    runner.fenced { service.completeExternal(slug, step, code) }
                } catch (error: ApiFailure.Http) {
                    if (!alreadyAwaitingReceipt || error.status != 400) throw error
                    // A 400 can also mean that the original exchange is still completing.
                    updateAction { it.copy(problem = ConnectorProblem.VerificationPending) }
                    return@runAuthorization
                }
            pendingExternalCode = null
            finishAuthorization(action.target, connectionId, mayAuthorizeOnMismatch = true)
        }
    }

    fun checkAuthorization() {
        if (!runner.ensureAuthorized()) return
        val action = mutableState.value.action ?: return
        if (!isOpen() || action.busy || runner.isActionActive) return
        when (val step = action.authorization) {
            is ConnectorAuthorization.Receipt ->
                runner.runExclusive(onStart = { startBusyAction(action) }) {
                    finishAuthorization(action.target, step.connectionId)
                }
            is ConnectorAuthorization.DeviceVerification -> {
                val slug = action.target.slug ?: return
                runner.runExclusive(
                    onStart = { startBusyAction(action) },
                    onFailure = { error ->
                        updateAction {
                            it.copy(
                                problem =
                                    if (error is ApiFailure.Network)
                                        ConnectorProblem.VerificationNetwork
                                    else ConnectorProblem.VerificationPending,
                            )
                        }
                    },
                ) {
                    when (val result = runner.fenced { service.pollDevice(slug, step.attempt) }) {
                        is ConnectorDeviceResult.Waiting ->
                            updateAction { it.copy(problem = ConnectorProblem.VerificationPending) }
                        is ConnectorDeviceResult.Complete ->
                            finishAuthorization(action.target, result.connectionId)
                        is ConnectorDeviceResult.Terminal ->
                            endDeviceAuthorization(step, result.problem())
                    }
                }
            }
            is ConnectorAuthorization.Browser -> checkBrowserAttempt(action, step.attemptId)
            is ConnectorAuthorization.StravaNative -> checkBrowserAttempt(action, step.attemptId)
            is ConnectorAuthorization.NativeCodeVerification -> {
                val slug = action.target.slug ?: return
                runner.runExclusive(
                    onStart = { startBusyAction(action) },
                    onFailure = { error -> handleNativeCodeFailure(action.target, error) },
                ) {
                    checkNativeCodeReceipt(action.target, slug, step.attemptId)
                }
            }
            else -> Unit
        }
    }

    private fun checkBrowserAttempt(action: ConnectorAction, attemptId: String) {
        if (!action.browserOpened) return
        val slug = action.target.slug ?: return
        runner.checkBrowserCompletion(
            onStart = { startBusyAction(action) },
            readCompletion = { service.oauthCompletion(slug, attemptId) },
            onReceipt = { receipt -> finishAuthorization(action.target, receipt) },
            onIncomplete = { expired ->
                updateAction {
                    it.copy(
                        authorization = it.authorization.takeUnless { expired },
                        browserOpened = it.browserOpened && !expired,
                        problem = ConnectorProblem.AuthorizationIncomplete,
                    )
                }
            },
            onFailure = { outcome -> applyAuthorizationFailure(action.target, outcome) },
        )
    }

    private suspend fun checkNativeCodeReceipt(
        target: ConnectorAccountTarget,
        slug: String,
        attemptId: String,
    ) {
        val receipt = runner.readOauthCompletion { service.oauthCompletion(slug, attemptId) }
        if (receipt != null) {
            finishAuthorization(target, receipt)
        } else {
            updateAction { it.copy(problem = ConnectorProblem.AuthorizationIncomplete) }
        }
    }

    private suspend fun finishAuthorization(
        target: ConnectorAccountTarget,
        receipt: String,
        mayAuthorizeOnMismatch: Boolean = false,
    ) {
        val slug = target.slug ?: return
        runner.verifyReceipt(
            receipt = receipt,
            expectedConnectionId = target.connectionId,
            mayAuthorizeOnMismatch = mayAuthorizeOnMismatch,
            onEnterReceipt = {
                updateAction {
                    val authorization =
                        when (val previous = it.authorization) {
                            is ConnectorAuthorization.Browser,
                            is ConnectorAuthorization.StravaNative ->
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
            },
            verify = {
                val connected = runner.fenced { service.accountIsConnected(slug, receipt) }
                val accounts = runner.fenced { readReceiptAccounts(target.target) }
                if (
                    connected &&
                        accounts.any {
                            it.id == receipt && it.status == ConnectorAccountStatus.Connected
                        }
                ) {
                    accounts
                } else {
                    null
                }
            },
            onIncomplete = {
                updateAction {
                    it.copy(
                        authorization = null,
                        browserOpened = false,
                        problem = ConnectorProblem.AuthorizationIncomplete,
                    )
                }
            },
            onConfirmed = { accounts ->
                invalidateConnectionReads()
                publishAccounts(target.target, accounts)
                complete(ConnectorAccountTarget(target.target, receipt), ConnectorResult.Authorized)
                if (isOpen()) {
                    refreshDirectory.refresh(browse = true)
                    refreshDetail()
                }
            },
            onFailure = { outcome -> applyAuthorizationFailure(target, outcome) },
        )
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
        runner.cancelAllWork()
        deviceJob = null
        pendingExternalCode = null
        dropboxSuspended = false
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

    private fun startBusyAction(action: ConnectorAction) {
        mutableState.update { it.copy(action = action.copy(busy = true, problem = null)) }
    }

    private fun runMutation(
        target: ConnectorAccountTarget,
        result: ConnectorResult,
        onFailure: (Exception) -> ConnectorProblem? = { null },
        afterSuccess: () -> Unit = {},
        write: suspend () -> Unit,
    ): Boolean =
        runner.runExclusive(
            onStart = { startBusyAction(ConnectorAction(target)) },
            onFailure = { error ->
                val problem = onFailure(error) ?: error.simpleActionProblem()
                updateAction { it.copy(problem = problem) }
            },
        ) {
            runner.fenced { write() }
            complete(target, result)
            afterSuccess()
        }

    private fun handleNativeCodeFailure(target: ConnectorAccountTarget, error: Exception) {
        val current = mutableState.value.action?.authorization
        val definitive = error.isDefinitiveAuthorizationFailure()
        val connectionFailed = error.connectionFailed()
        val pendingNativeAttemptId =
            when (current) {
                is ConnectorAuthorization.GoogleNative -> current.attemptId
                is ConnectorAuthorization.DropboxNative -> current.attemptId
                else -> null
            }
        if (pendingNativeAttemptId != null && !definitive && error.hasUncertainResponse()) {
            runner.clearDeadline()
            runner.recordRetryAfter(error)
            updateAction {
                it.copy(
                    authorization =
                        ConnectorAuthorization.NativeCodeVerification(pendingNativeAttemptId),
                    nativeLaunched = false,
                    problem = ConnectorProblem.VerificationPending,
                )
            }
            if (isOpen() && isForeground()) {
                refreshDirectory.refresh(browse = true)
                refreshDetail()
            }
            return
        }
        if (
            current is ConnectorAuthorization.NativeCodeVerification &&
                error.isTransientApiFailure()
        ) {
            runner.recordRetryAfter(error)
            val problem =
                if (connectionFailed) ConnectorProblem.VerificationNetwork
                else ConnectorProblem.VerificationPending
            applyAuthorizationFailure(
                target,
                AuthorizationFailureOutcome(problem = problem, clearStep = false),
            )
            return
        }
        val problem = if (connectionFailed) ConnectorProblem.Network else ConnectorProblem.Failed
        applyAuthorizationFailure(
            target,
            AuthorizationFailureOutcome(problem = problem, clearStep = true),
        )
    }

    private fun runAuthorization(
        action: ConnectorAction,
        classifyFailure: (Exception) -> AuthorizationFailureOutcome,
        onFinish: () -> Unit = {},
        block: suspend () -> Unit,
    ): Boolean =
        runner.runExclusive(
            onStart = { startBusyAction(action) },
            onFailure = { error ->
                applyAuthorizationFailure(action.target, classifyFailure(error))
            },
            onFinish = onFinish,
            block = block,
        )

    private fun applyAuthorizationFailure(
        target: ConnectorAccountTarget,
        outcome: AuthorizationFailureOutcome,
    ) {
        if (outcome.clearStep) runner.resetTracking()
        updateAction {
            it.copy(
                authorization = if (outcome.clearStep) null else it.authorization,
                browserOpened = if (outcome.clearStep) false else it.browserOpened,
                nativeLaunched = if (outcome.clearStep) false else it.nativeLaunched,
                problem = outcome.problem,
            )
        }
        if (outcome.problem == ConnectorProblem.AuthorizationUnconfirmed) {
            // The user can inspect the saved accounts after closing the form.
            // A read started before the attempt cannot establish that list.
            invalidateConnectionReads()
            target.connectionId?.let { cancelPolicyAccount(target.target, it) }
            mutableState.update { state ->
                if (state.target != target.target) state
                else
                    state.copy(
                        accounts = ConnectorRead(),
                        cachedAccounts =
                            state.accounts.takeIf { it.data != null } ?: state.cachedAccounts,
                    )
            }
        }
        if (isOpen() && isForeground()) {
            refreshDirectory.refresh(browse = true)
            refreshDetail()
        }
    }

    private fun classifyExternalCodeFailure(
        error: Exception,
        alreadyAwaitingReceipt: Boolean,
    ): AuthorizationFailureOutcome {
        val definitive = error.isDefinitiveAuthorizationFailure()
        val uncertain = error.hasUncertainResponse()
        val verifying = !definitive && (alreadyAwaitingReceipt || uncertain)
        val problem =
            when {
                verifying && error.connectionFailed() -> ConnectorProblem.VerificationNetwork
                verifying -> ConnectorProblem.VerificationPending
                error.connectionFailed() -> ConnectorProblem.Network
                uncertain -> ConnectorProblem.AuthorizationUnconfirmed
                else -> ConnectorProblem.Failed
            }
        return AuthorizationFailureOutcome(
            problem = problem,
            clearStep = problem == ConnectorProblem.AuthorizationUnconfirmed,
        )
    }

    private fun complete(target: ConnectorAccountTarget, result: ConnectorResult) {
        runner.resetTracking()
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
        if (runner.isAuthorized()) {
            mutableState.update { state -> state.copy(action = state.action?.let(update)) }
        }
    }

    fun cancelJobsExcept(callerJob: Job?) {
        runner.cancelJobsExcept(callerJob)
        if (deviceJob !== callerJob) deviceJob = null
    }

    fun resetOnEviction(keepCallerAction: Boolean) {
        if (!keepCallerAction) {
            pendingExternalCode = null
            dropboxSuspended = false
            runner.resetTracking()
        }
    }

    fun clearIfUnauthorized() {
        runner.ensureAuthorized()
    }
}

private fun ConnectorDeviceResult.Terminal.problem() =
    when (this) {
        ConnectorDeviceResult.Terminal.Denied -> ConnectorProblem.DeviceAuthorizationDenied
        ConnectorDeviceResult.Terminal.Expired -> ConnectorProblem.DeviceCodeExpired
        ConnectorDeviceResult.Terminal.Failed -> ConnectorProblem.DeviceAuthorizationFailed
    }
