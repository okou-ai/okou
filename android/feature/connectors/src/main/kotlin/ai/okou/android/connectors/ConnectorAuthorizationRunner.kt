package ai.okou.android.connectors

import ai.okou.android.api.continuousRetryDelayMillis
import ai.okou.android.api.isTransientApiFailure
import ai.okou.android.api.nextContinuousRetryIndex
import ai.okou.android.api.retryAfterDelayMillis
import ai.okou.android.api.retryAfterSeconds
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import okhttp3.HttpUrl

internal val OAUTH_AUTHORIZATION_WINDOW: Duration = 15.minutes
private const val OAUTH_COMPLETION_RECHECK_DELAY_MILLIS = 700L

internal data class ConnectorBrowserAttempt(val attemptId: String, val browserOpened: Boolean)

internal data class AuthorizationSnapshot(
    val reconciling: Boolean,
    val browserAttempt: ConnectorBrowserAttempt?,
    val problem: ConnectorProblem?,
    val canHandleNativeReturn: Boolean,
    val awaitingGoogleNativeReceipt: Boolean = false,
) {
    val shouldRetryVerification: Boolean
        get() =
            reconciling ||
                (browserAttempt?.browserOpened == true || awaitingGoogleNativeReceipt) &&
                    (problem == ConnectorProblem.VerificationPending ||
                        problem == ConnectorProblem.VerificationNetwork)
}

internal enum class BrowserLaunchOutcome {
    Expired,
    Unavailable,
    Opened,
}

internal data class AuthorizationFailureOutcome(
    val problem: ConnectorProblem,
    val clearStep: Boolean = false,
)

internal fun Exception.simpleActionProblem(): ConnectorProblem =
    if (connectionFailed()) ConnectorProblem.Network else ConnectorProblem.Failed

internal fun Exception.directStartFailure(mayAuthorize: Boolean): AuthorizationFailureOutcome {
    val unconfirmed = mayAuthorize && hasUncertainResponse()
    val problem =
        when {
            connectionFailed() -> ConnectorProblem.Network
            unconfirmed -> ConnectorProblem.AuthorizationUnconfirmed
            else -> ConnectorProblem.Failed
        }
    return AuthorizationFailureOutcome(problem = problem, clearStep = unconfirmed)
}

/**
 * Shared coroutine lifecycle, session-fencing boundary, browser OAuth completion, receipt readback,
 * verification retry scheduling, and native return handling for both built-in and custom connector
 * authorizations.
 */
internal class ConnectorAuthorizationRunner(
    scope: CoroutineScope,
    private val clock: TimeSource,
    private val authorized: () -> Boolean,
    private val canScheduleVerification: () -> Boolean,
    private val readSnapshot: () -> AuthorizationSnapshot?,
    private val reportSessionFailure: (Exception, Job?) -> Unit,
    private val setBusy: (Boolean) -> Unit,
    private val onClearState: () -> Unit,
    private val onTriggerCheckAuthorization: () -> Unit,
) {
    private val workJob = SupervisorJob(scope.coroutineContext[Job])
    private val workScope = CoroutineScope(scope.coroutineContext + workJob)
    private var actionJob: Job? = null
    private var verificationJob: Job? = null
    private var verificationFailures = 0
    private var verificationNotBefore: TimeMark? = null
    private var authorizationDeadline: TimeMark? = null
    private var pendingNativeReturnAttemptId: String? = null
    private var proof: ConnectorOAuthProof? = null
    private var returnTicket: String? = null
    private var expiryJob: Job? = null

    fun retainProof(value: ConnectorOAuthProof) {
        clearProof()
        proof = value
        expiryJob = workScope.launch {
            delay(OAUTH_AUTHORIZATION_WINDOW)
            proof = null
            returnTicket = null
        }
    }

    private fun clearProof() {
        expiryJob?.cancel()
        expiryJob = null
        proof = null
        returnTicket = null
    }

    fun takeProof(): ConnectorOAuthProof? {
        val current = proof
        clearProof()
        return current.takeUnless { isExpired() }
    }

    val isActionActive: Boolean
        get() = actionJob?.isActive == true

    fun isAuthorized(): Boolean = authorized()

    fun isCallerAction(callerJob: Job?): Boolean = callerJob != null && actionJob === callerJob

    fun ensureAuthorized(): Boolean {
        if (authorized()) return true
        clearAll()
        return false
    }

    suspend fun <T> fenced(block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        if (!ensureAuthorized()) throw CancellationException("Session unauthorized")
        val value = block()
        currentCoroutineContext().ensureActive()
        if (!ensureAuthorized()) throw CancellationException("Session unauthorized")
        return value
    }

    fun setDeadline(duration: Duration): TimeMark =
        (clock.markNow() + duration).also { authorizationDeadline = it }

    fun clearDeadline() {
        authorizationDeadline = null
    }

    fun isExpired(): Boolean = authorizationDeadline?.hasPassedNow() == true

    fun launchBrowser(url: HttpUrl, launch: (HttpUrl) -> Boolean): BrowserLaunchOutcome =
        when {
            isExpired() -> BrowserLaunchOutcome.Expired
            !launch(url) -> BrowserLaunchOutcome.Unavailable
            else -> BrowserLaunchOutcome.Opened
        }

    fun pauseVerification() {
        cancelVerification()
    }

    fun refreshPendingVerification(notBefore: TimeMark? = verificationNotBefore) {
        if (!ensureAuthorized()) return
        verificationNotBefore = notBefore
        if (notBefore == null) onTriggerCheckAuthorization() else scheduleVerification()
    }

    fun onNativeAuthorizationReturn(attemptId: String, ticket: String?): Boolean {
        if (!ensureAuthorized()) return false
        val browser = readSnapshot()?.browserAttempt ?: return false
        if (!browser.browserOpened || !browser.attemptId.equals(attemptId, ignoreCase = true)) {
            return false
        }
        if (ticket != null && !isExpired() && proof != null && returnTicket == null) {
            returnTicket = ticket
        }
        cancelVerification()
        verificationNotBefore = null
        verificationFailures = 0
        if (actionJob?.isActive == true) {
            pendingNativeReturnAttemptId = browser.attemptId
        } else {
            pendingNativeReturnAttemptId = null
            onTriggerCheckAuthorization()
        }
        return true
    }

    fun launchAuxiliary(assign: (Job) -> Unit, block: suspend CoroutineScope.() -> Unit): Job =
        workScope
            .launch(start = CoroutineStart.LAZY) { block() }
            .also {
                assign(it)
                it.start()
            }

    fun runExclusive(
        onStart: () -> Unit,
        onFailure: (Exception) -> Unit = {},
        onFinish: () -> Unit = {},
        block: suspend () -> Unit,
    ): Boolean {
        if (!ensureAuthorized() || actionJob?.isActive == true) return false
        cancelVerification()
        verificationNotBefore = null
        onStart()
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                try {
                    block()
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    reportSessionFailure(error, coroutineContext.job)
                    if (!ensureAuthorized()) return@launch
                    currentCoroutineContext().ensureActive()
                    onFailure(error)
                } finally {
                    val currentJob = coroutineContext.job
                    if (actionJob === currentJob) {
                        actionJob = null
                        onFinish()
                        if (ensureAuthorized()) {
                            setBusy(false)
                            val pendingNativeReturn = pendingNativeReturnAttemptId
                            pendingNativeReturnAttemptId = null
                            val snapshot = readSnapshot()
                            val browser = snapshot?.browserAttempt
                            if (
                                currentJob.isActive &&
                                    snapshot?.canHandleNativeReturn == true &&
                                    pendingNativeReturn != null &&
                                    browser != null &&
                                    browser.browserOpened &&
                                    browser.attemptId == pendingNativeReturn
                            ) {
                                onTriggerCheckAuthorization()
                            } else if (
                                currentJob.isActive && snapshot?.shouldRetryVerification == true
                            ) {
                                scheduleVerification(completingAction = currentJob)
                            }
                        }
                    }
                }
            }
        actionJob = job
        job.start()
        return true
    }

    suspend fun readOauthCompletion(readCompletion: suspend () -> String?): String? {
        var receipt = fenced { readCompletion() }
        if (receipt == null) {
            delay(OAUTH_COMPLETION_RECHECK_DELAY_MILLIS)
            receipt = fenced { readCompletion() }
        }
        return receipt
    }

    fun checkBrowserCompletion(
        service: ConnectorService,
        attemptId: String,
        onStart: () -> Unit,
        readCompletion: suspend () -> String?,
        onReceipt: suspend (String) -> Unit,
        onIncomplete: (expired: Boolean) -> Unit,
        onFailure: (AuthorizationFailureOutcome) -> Unit,
    ): Boolean =
        runExclusive(
            onStart = onStart,
            onFailure = { onFailure(classifyBrowserCompletionFailure(it)) },
        ) {
            // A duplicate link or an uncertain response can trigger only
            // receipt reads. Never repeat the provider exchange.
            val ticket = returnTicket
            if (ticket != null) {
                takeProof()?.let { current ->
                    fenced { service.completeOAuth(current.browser(attemptId, ticket)) }
                }
            }
            val receipt = readOauthCompletion(readCompletion)
            if (receipt != null) {
                clearProof()
                onReceipt(receipt)
            } else {
                val expired = isExpired()
                if (expired) resetTracking()
                onIncomplete(expired)
            }
        }

    suspend fun <T : Any> verifyReceipt(
        receipt: String,
        expectedConnectionId: String?,
        ignoreCaseConnectionId: Boolean = false,
        mayAuthorizeOnMismatch: Boolean = false,
        onEnterReceipt: () -> Unit,
        verify: suspend () -> T?,
        onIncomplete: () -> Unit,
        onConfirmed: (T) -> Unit,
        onFailure: (AuthorizationFailureOutcome) -> Unit,
    ) {
        val mismatched =
            expectedConnectionId != null &&
                !expectedConnectionId.equals(receipt, ignoreCase = ignoreCaseConnectionId)
        if (mismatched) {
            val problem =
                if (mayAuthorizeOnMismatch) ConnectorProblem.AuthorizationUnconfirmed
                else ConnectorProblem.Failed
            onFailure(AuthorizationFailureOutcome(problem = problem, clearStep = true))
            return
        }
        onEnterReceipt()
        val verified =
            try {
                fenced { verify() }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                reportSessionFailure(error, currentCoroutineContext()[Job])
                if (!ensureAuthorized()) return
                currentCoroutineContext().ensureActive()
                onFailure(classifyReceiptFailure(error))
                return
            }
        resetTracking()
        if (verified == null) onIncomplete() else onConfirmed(verified)
    }

    private fun scheduleVerification(completingAction: Job? = actionJob) {
        if (!canScheduleVerification() || !authorized() || verificationJob?.isActive == true) return
        val wait =
            verificationNotBefore?.let { -it.elapsedNow() }
                ?: continuousRetryDelayMillis(verificationFailures).milliseconds.also {
                    verificationFailures = nextContinuousRetryIndex(verificationFailures, null)
                }
        val job =
            workScope.launch(start = CoroutineStart.LAZY) {
                delay(wait)
                // Retry-After can be zero while the current action is still unwinding.
                completingAction?.join()
                if (verificationJob === coroutineContext.job) verificationJob = null
                if (ensureAuthorized() && canScheduleVerification()) onTriggerCheckAuthorization()
            }
        verificationJob = job
        job.start()
    }

    fun cancelJobsExcept(callerJob: Job?) {
        clearProof()
        for (child in workJob.children) {
            if (child !== callerJob) child.cancel()
        }
        if (actionJob !== callerJob) actionJob = null
        if (verificationJob !== callerJob) verificationJob = null
    }

    fun cancelAllWork() {
        workJob.cancelChildren()
        actionJob = null
        verificationJob = null
        resetTracking()
    }

    fun resetTracking() {
        clearProof()
        verificationFailures = 0
        verificationNotBefore = null
        authorizationDeadline = null
        pendingNativeReturnAttemptId = null
    }

    fun clearAll() {
        cancelAllWork()
        onClearState()
    }

    private fun classifyBrowserCompletionFailure(error: Exception): AuthorizationFailureOutcome {
        val canRetry = error.isTransientApiFailure() && !isExpired()
        if (canRetry) recordRetryAfter(error)
        val problem =
            when {
                canRetry && error.connectionFailed() -> ConnectorProblem.VerificationNetwork
                canRetry -> ConnectorProblem.VerificationPending
                error.connectionFailed() -> ConnectorProblem.Network
                else -> ConnectorProblem.Failed
            }
        // Once the proof has been spent, a rejected grant cannot produce a receipt.
        // Return to the start action instead of offering to verify it forever.
        return AuthorizationFailureOutcome(
            problem = problem,
            clearStep = proof == null && error.isDefinitiveAuthorizationFailure(),
        )
    }

    private fun classifyReceiptFailure(error: Exception): AuthorizationFailureOutcome {
        if (!error.isDefinitiveAuthorizationFailure()) {
            recordRetryAfter(error)
            val problem =
                if (error.connectionFailed()) ConnectorProblem.VerificationNetwork
                else ConnectorProblem.VerificationPending
            return AuthorizationFailureOutcome(problem = problem, clearStep = false)
        }
        val problem =
            if (error.hasUncertainResponse()) ConnectorProblem.AuthorizationUnconfirmed
            else ConnectorProblem.Failed
        return AuthorizationFailureOutcome(problem = problem, clearStep = true)
    }

    private fun cancelVerification() {
        verificationJob?.cancel()
        verificationJob = null
    }

    fun retryAfterDeadline(error: Exception): TimeMark? =
        retryAfterDelayMillis(error.retryAfterSeconds())?.let {
            clock.markNow() + it.milliseconds
        }

    internal fun recordRetryAfter(error: Exception) {
        verificationNotBefore = retryAfterDeadline(error)
    }
}
