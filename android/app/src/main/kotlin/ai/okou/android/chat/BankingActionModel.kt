package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.BankingWorkspaceStatus
import ai.okou.android.api.generated.BankingWorkspaceStatusGrant
import ai.okou.android.api.generated.BankingWorkspaceStatusGrantStatus
import ai.okou.android.api.generated.BankingWorkspaceStatusSessionStatus
import ai.okou.android.api.generated.CreateBankingConnectSessionRequest
import ai.okou.android.api.generated.CreateBankingConnectSessionRequestMode
import ai.okou.android.api.generated.SaveBankingGrantRequest
import ai.okou.android.api.generated.SaveBankingGrantRequestDuration
import ai.okou.android.api.isAllowedTransportUrl
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class BankingAccessRequest(
    val threadId: String,
    val reason: String,
    val callbackPrompt: String,
)

internal data class BankingCardKey(val clientEventId: String, val sortEventId: String) {
    companion object {
        fun forCard(
            request: BankingAccessRequest,
            messageKey: String,
            url: String,
        ): BankingCardKey {
            val identity = listOf(request.threadId, messageKey, url).joinToString("\u0000")
            fun id(namespace: String) =
                UUID.nameUUIDFromBytes("$namespace\u0000$identity".toByteArray(Charsets.UTF_8))
                    .toString()
            return BankingCardKey(id("banking-access:client"), id("banking-access:sort"))
        }
    }
}

internal data class BankingConnectLaunch(
    val cardId: String,
    val sessionId: String,
    val url: HttpUrl?,
)

/** The same choice survives refresh only while the account stays continuously eligible. */
internal class BankingAccountChoice(val id: String)

private val BankingWorkspaceStatus?.healthyAccounts
    get() = this?.connection?.accounts.orEmpty().filterNot { it.repairRequired }

private val BankingWorkspaceStatus.activeDeadline: Instant?
    get() =
        grant
            ?.takeIf { it.status == BankingWorkspaceStatusGrantStatus.ACTIVE }
            ?.expiresAt
            ?.let { Instant.parseOrNull(it) }

internal data class BankingState(
    val status: BankingWorkspaceStatus? = null,
    val choices: Map<String, BankingAccountChoice> = emptyMap(),
    val locallyExpired: Boolean = false,
    val reading: Boolean = true,
    val failed: Boolean = false,
    val disabled: Boolean = false,
    val busy: Boolean = false,
    val writeFailed: Boolean = false,
    val saveRevision: Int = 0,
    val continuations: Map<String, FollowupState> = emptyMap(),
    val connectLaunch: BankingConnectLaunch? = null,
) {
    val healthyAccounts
        get() = status.healthyAccounts

    val hasManageableAccounts: Boolean
        get() = choices.isNotEmpty() || status?.connection?.repairInstitutions?.isNotEmpty() == true

    val grantExpired
        get() = locallyExpired || status?.grant?.status == BankingWorkspaceStatusGrantStatus.EXPIRED

    val activeGrant
        get() =
            status?.grant?.takeIf {
                !locallyExpired && it.status == BankingWorkspaceStatusGrantStatus.ACTIVE
            }

    val activeDeadline
        get() = status?.activeDeadline?.takeUnless { locallyExpired }

    val activeGrantAccountIds: Set<String>
        get() {
            val granted = activeGrant?.accountIds ?: return emptySet()
            return granted.filterTo(linkedSetOf()) { it in choices }
        }

    fun matches(request: BankingAccessRequest): Boolean =
        activeGrant?.purpose == request.reason && activeGrantAccountIds.isNotEmpty()

    val pendingConnection
        get() = status?.session?.status == BankingWorkspaceStatusSessionStatus.PENDING
}

internal data class BankingCardState(
    val workspace: BankingState,
    val followup: FollowupState = FollowupState.Idle,
)

/** One workspace owner serializes writes and coalesces visible cards' canonical reads. */
class BankingActionModel
internal constructor(
    private val service: BankingActionService,
    composer: ChatComposerService,
    changes: Flow<Unit>,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val clock: Clock = Clock.System,
    private val history: StateFlow<ConversationUiState>? = null,
) : ViewModel() {
    private val continuation = ChatActionContinuation(composer, history)
    private val mutable = MutableStateFlow(BankingState())
    internal val state = mutable.asStateFlow()

    internal fun currentCard(key: BankingCardKey, request: BankingAccessRequest): BankingCardState =
        projectCard(key, mutable.value, continuation.recorded(request.threadId, key.clientEventId))

    internal fun observe(
        key: BankingCardKey,
        request: BankingAccessRequest,
    ): Flow<BankingCardState> {
        val receipts =
            history
                ?.map { continuation.recorded(request.threadId, key.clientEventId, it) }
                ?.distinctUntilChanged()
        return (receipts?.let {
                combine(mutable, it) { state, recorded -> projectCard(key, state, recorded) }
            } ?: mutable.map { projectCard(key, it, recorded = null) })
            .distinctUntilChanged()
    }

    private fun projectCard(
        key: BankingCardKey,
        state: BankingState,
        recorded: FollowupDelivery?,
    ): BankingCardState {
        val stored = state.continuations[key.clientEventId] ?: FollowupState.Idle
        return BankingCardState(
            workspace =
                state.copy(
                    continuations = emptyMap(),
                    connectLaunch = state.connectLaunch?.takeIf { it.cardId == key.clientEventId },
                ),
            followup = stored.reconcile(recorded),
        )
    }

    // Only resumed cards drive reads. Visible, paused cards still observe local expiry.
    private val visible = VisibleConversationCards<BankingCardKey>()
    private val requests = mutableMapOf<BankingCardKey, BankingAccessRequest>()
    private var read: Job? = null
    private var expiryObservers = 0
    private var expiry: Job? = null
    private var queuedRefresh = false
    private var queuedSettleFollowup = false
    private var preserveWriteFailedOnNextRead = false

    init {
        viewModelScope.launch { changes.collect { refresh(settleFollowup = false) } }
    }

    internal fun activate(key: BankingCardKey, request: BankingAccessRequest) {
        requests[key] = request
        if (visible.enter(key)) {
            refreshExpiry()
            val retained = visible.keys.map { it.clientEventId }.toSet()
            mutable.update { state ->
                state.copy(
                    continuations =
                        state.continuations.filter { (id, phase) ->
                            id in retained ||
                                phase == FollowupState.Sending ||
                                phase == FollowupState.Unconfirmed
                        },
                )
            }
            refresh(settleFollowup = true)
        }
    }

    internal fun deactivate(key: BankingCardKey) {
        visible.leave(key)
        if (key !in visible.keys) {
            requests.remove(key)
            if (mutable.value.connectLaunch?.cardId == key.clientEventId) {
                mutable.update {
                    if (it.connectLaunch?.cardId == key.clientEventId) it.copy(connectLaunch = null)
                    else it
                }
            }
        }
        if (visible.keys.isEmpty()) {
            queuedRefresh = false
            queuedSettleFollowup = false
            preserveWriteFailedOnNextRead = false
            read?.cancel()
            read = null
        }
    }

    internal fun refresh() = refresh(settleFollowup = true)

    internal fun startObservingExpiry() {
        expiryObservers++
        if (expiryObservers == 1) refreshExpiry()
    }

    internal fun stopObservingExpiry() {
        expiryObservers--
        if (expiryObservers == 0) cancelExpiry()
    }

    private fun cancelExpiry() {
        expiry?.cancel()
        expiry = null
    }

    private fun refreshExpiry() {
        cancelExpiry()
        val deadline = mutable.value.activeDeadline ?: return
        val remaining = deadline - clock.now()
        if (!remaining.isPositive()) {
            mutable.update { it.copy(locallyExpired = true) }
        } else if (expiryObservers > 0) {
            expiry = viewModelScope.launch {
                // A wall-clock correction can leave time on the grant after the delay.
                var wait = remaining
                while (wait.isPositive()) {
                    delay(wait)
                    wait = deadline - clock.now()
                }
                mutable.update { it.copy(locallyExpired = true) }
            }
        }
    }

    private fun refresh(
        settleFollowup: Boolean,
        preserveWriteFailed: Boolean = false,
    ) {
        if (visible.keys.isEmpty()) return
        queuedRefresh = true
        if (settleFollowup) queuedSettleFollowup = true
        if (preserveWriteFailed) preserveWriteFailedOnNextRead = true
        if (mutable.value.busy || read?.isActive == true) return
        lateinit var job: Job
        job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    while (isActive && visible.keys.isNotEmpty() && queuedRefresh) {
                        queuedRefresh = false
                        val settleUnconfirmed = queuedSettleFollowup
                        queuedSettleFollowup = false
                        val keepWriteFailed = preserveWriteFailedOnNextRead
                        preserveWriteFailedOnNextRead = false
                        mutable.update { it.copy(reading = true, failed = false) }
                        try {
                            val result =
                                readWithBoundedRetry({ isActive && visible.keys.isNotEmpty() }) {
                                    service.status()
                                }
                            ensureActive()
                            publish(
                                result,
                                finishRead = false,
                                clearWriteFailed = !keepWriteFailed,
                            )
                            var receiptSessionFailed = false
                            var receiptFailed = false
                            for (key in visible.keys.toList()) {
                                val previous = mutable.value.continuations[key.clientEventId]
                                if (previous?.isSettled == true) continue
                                val threadId = requests[key]?.threadId ?: continue
                                val recorded =
                                    try {
                                        readWithBoundedRetry({
                                            isActive && visible.keys.isNotEmpty()
                                        }) {
                                            continuation.receipt(threadId, key.clientEventId)
                                        }
                                    } catch (error: ApiFailure) {
                                        ensureActive()
                                        if (error.isWorkspaceSessionFailure()) {
                                            failure(error, reading = true, allowDisabled = false)
                                            receiptSessionFailed = true
                                            break
                                        }
                                        receiptFailed = true
                                        continue
                                    }
                                ensureActive()
                                if (recorded != null) {
                                    setContinuation(key, recorded.toFollowupState())
                                    if (
                                        previous == FollowupState.Unconfirmed &&
                                            recorded == FollowupDelivery.Sent
                                    ) {
                                        onAccepted(threadId)
                                    }
                                } else if (
                                    settleUnconfirmed && previous == FollowupState.Unconfirmed
                                ) {
                                    // Checking on entry or on demand settles an unrecorded send so
                                    // the next Continue reuses the original idempotent input IDs.
                                    setContinuation(key, FollowupState.Ready)
                                }
                            }
                            if (!receiptSessionFailed) {
                                mutable.update {
                                    it.copy(
                                        reading = false,
                                        failed = it.failed || receiptFailed,
                                    )
                                }
                            }
                        } catch (error: ApiFailure) {
                            ensureActive()
                            failure(error, reading = true)
                        }
                    }
                } finally {
                    if (read === job) read = null
                }
            }
        read = job
        job.start()
    }

    private fun publish(
        status: BankingWorkspaceStatus,
        finishRead: Boolean = true,
        clearWriteFailed: Boolean = true,
        saved: Boolean = false,
        revoked: Boolean = false,
    ) {
        val now = clock.now()
        mutable.update {
            // A confirmed revoke also retires healthy choices, even for taps from an older frame.
            val previous = if (revoked) emptyMap() else it.choices
            it.copy(
                status = status,
                choices =
                    status.healthyAccounts.associate { account ->
                        account.id to (previous[account.id] ?: BankingAccountChoice(account.id))
                    },
                locallyExpired = status.activeDeadline?.let { deadline -> deadline <= now } == true,
                reading = if (finishRead) false else it.reading,
                failed = false,
                writeFailed = if (clearWriteFailed) false else it.writeFailed,
                disabled = false,
                saveRevision = if (saved) it.saveRevision + 1 else it.saveRevision,
            )
        }
        refreshExpiry()
    }

    private fun begin(): Boolean {
        val current = mutable.value
        if (current.busy || current.disabled || current.status == null) return false
        queuedRefresh = false
        queuedSettleFollowup = false
        preserveWriteFailedOnNextRead = false
        read?.cancel()
        read = null
        mutable.update { it.copy(busy = true, reading = false, writeFailed = false) }
        return true
    }

    internal fun startConnect(key: BankingCardKey, institutionLoginId: String? = null) {
        if (!begin()) return
        val beforeSessionId = mutable.value.status?.session?.id
        viewModelScope.launch {
            var needsRefresh = false
            var keepWriteFailed = false
            try {
                val result =
                    service.connect(
                        CreateBankingConnectSessionRequest(
                            if (institutionLoginId == null)
                                CreateBankingConnectSessionRequestMode.CONNECT
                            else CreateBankingConnectSessionRequestMode.FIX,
                            institutionLoginId,
                        ),
                    )
                ensureActive()
                val url =
                    result.url.toHttpUrlOrNull()?.takeIf {
                        isAllowedTransportUrl(it, allowLoopbackCleartext = BuildConfig.DEBUG)
                    }
                keepWriteFailed = url == null
                needsRefresh = true
                mutable.update {
                    it.copy(
                        connectLaunch =
                            if (key in visible.keys)
                                BankingConnectLaunch(key.clientEventId, result.sessionId, url)
                            else null,
                        writeFailed = keepWriteFailed,
                    )
                }
            } catch (error: ApiFailure) {
                writeFailure(error) { refreshed ->
                    val session = refreshed.session
                    if (session != null && session.id != beforeSessionId) {
                        publish(refreshed, clearWriteFailed = true)
                    } else {
                        publish(refreshed, clearWriteFailed = false)
                    }
                }
            } finally {
                finish(needsRefresh = needsRefresh, preserveWriteFailed = keepWriteFailed)
            }
        }
    }

    internal fun consumeConnectLaunch(sessionId: String): BankingConnectLaunch? {
        while (true) {
            val current = mutable.value
            val launch = current.connectLaunch?.takeIf { it.sessionId == sessionId } ?: return null
            if (mutable.compareAndSet(current, current.copy(connectLaunch = null))) return launch
        }
    }

    internal fun saveGrant(
        key: BankingCardKey,
        request: BankingAccessRequest,
        selection: Set<BankingAccountChoice>,
        duration: SaveBankingGrantRequestDuration,
    ) {
        val current = mutable.value
        if (selection.isEmpty() || selection.any { current.choices[it.id] !== it } || !begin())
            return
        val beforeGrant = current.status?.grant?.normalized()
        val body = SaveBankingGrantRequest(selection.map { it.id }, duration, request.reason)
        val submittedIds = body.accountIds.toSet()
        viewModelScope.launch {
            try {
                val result = service.save(body)
                ensureActive()
                publish(result, saved = true)
            } catch (error: ApiFailure) {
                writeFailure(error) { refreshed ->
                    val applied =
                        refreshed.grant?.let { grant ->
                            grant.status == BankingWorkspaceStatusGrantStatus.ACTIVE &&
                                grant.accountIds.toSet() == submittedIds &&
                                grant.purpose == body.purpose &&
                                grant.normalized() != beforeGrant
                        } == true
                    publish(refreshed, clearWriteFailed = applied, saved = applied)
                }
            } finally {
                finish(needsRefresh = false)
            }
        }
    }

    // An action on the displayed grant can arrive before the timer or the next UI frame.
    internal fun recheckGrant(displayed: BankingWorkspaceStatusGrant): Boolean {
        refreshExpiry()
        return mutable.value.activeGrant == displayed
    }

    internal fun revokeGrant(key: BankingCardKey, confirmedGrant: BankingWorkspaceStatusGrant) {
        if (!recheckGrant(confirmedGrant) || !begin()) return
        viewModelScope.launch {
            try {
                val result = service.revoke()
                ensureActive()
                publish(result, revoked = true)
            } catch (error: ApiFailure) {
                writeFailure(error) { refreshed ->
                    val revoked =
                        refreshed.grant?.status != BankingWorkspaceStatusGrantStatus.ACTIVE
                    publish(refreshed, clearWriteFailed = revoked, revoked = revoked)
                }
            } finally {
                finish(needsRefresh = false)
            }
        }
    }

    private suspend fun writeFailure(
        error: ApiFailure,
        reconcileAmbiguous: (BankingWorkspaceStatus) -> Unit,
    ) {
        val rejected =
            error.definitivelyRejectedWrite() ||
                error.canRetryUnexecutedWrite() ||
                error is ApiFailure.Http && error.status == 409
        val terminal = failure(error, reading = false)
        if (!terminal && visible.keys.isNotEmpty()) {
            try {
                val refreshed =
                    readWithBoundedRetry({ viewModelScope.isActive && visible.keys.isNotEmpty() }) {
                        service.status()
                    }
                currentCoroutineContext().ensureActive()
                if (rejected) publish(refreshed, clearWriteFailed = false)
                else reconcileAmbiguous(refreshed)
            } catch (readError: ApiFailure) {
                currentCoroutineContext().ensureActive()
                failure(readError, reading = true)
            }
        }
    }

    internal fun continueRequest(key: BankingCardKey, request: BankingAccessRequest) {
        val previousPhase =
            (mutable.value.continuations[key.clientEventId] ?: FollowupState.Idle).reconcile(
                continuation.recorded(request.threadId, key.clientEventId),
            )
        if (previousPhase.isSettled || !begin()) return
        setContinuation(key, FollowupState.Sending)
        viewModelScope.launch {
            var submitted = false
            var bankingError: ApiFailure? = null
            try {
                val delivery =
                    continuation.sendIfAllowed(
                        request.threadId,
                        key.clientEventId,
                        request.callbackPrompt,
                        key.sortEventId,
                    ) {
                        val status =
                            try {
                                service.status()
                            } catch (error: ApiFailure) {
                                bankingError = error
                                throw error
                            }
                        ensureActive()
                        publish(status)
                        val matched = mutable.value.matches(request)
                        submitted = matched
                        matched
                    }
                ensureActive()
                setContinuation(key, delivery.toFollowupState())
                if (delivery == FollowupDelivery.Sent) onAccepted(request.threadId)
            } catch (error: ApiFailure) {
                ensureActive()
                setContinuation(
                    key,
                    if (submitted) FollowupState.Unconfirmed
                    else
                        previousPhase.takeUnless { it == FollowupState.Idle }
                            ?: FollowupState.Ready,
                )
                if (!submitted || error.isWorkspaceSessionFailure()) {
                    failure(error, reading = !submitted, allowDisabled = error === bankingError)
                }
            } finally {
                finish(needsRefresh = false)
            }
        }
    }

    private fun finish(needsRefresh: Boolean, preserveWriteFailed: Boolean = false) {
        mutable.update { it.copy(busy = false) }
        if (!viewModelScope.isActive || mutable.value.disabled) return
        if (needsRefresh || queuedRefresh) {
            refresh(
                settleFollowup = queuedSettleFollowup,
                preserveWriteFailed = preserveWriteFailed,
            )
        }
    }

    private fun setContinuation(key: BankingCardKey, phase: FollowupState) {
        mutable.update { it.copy(continuations = it.continuations + (key.clientEventId to phase)) }
    }

    private fun failure(
        error: ApiFailure,
        reading: Boolean,
        allowDisabled: Boolean = true,
    ): Boolean {
        val disabled =
            allowDisabled &&
                error is ApiFailure.Http &&
                error.status == 403 &&
                error.code == "FORBIDDEN"
        val sessionFailure = !disabled && error.isWorkspaceSessionFailure()
        mutable.update {
            it.copy(
                status = it.status.takeUnless { sessionFailure || disabled },
                choices = if (sessionFailure || disabled) emptyMap() else it.choices,
                locallyExpired = !sessionFailure && !disabled && it.locallyExpired,
                reading = false,
                failed = reading && !disabled,
                writeFailed = !reading && !disabled,
                disabled = disabled,
                connectLaunch = it.connectLaunch.takeUnless { sessionFailure || disabled },
            )
        }
        if (sessionFailure || disabled) {
            cancelExpiry()
            queuedRefresh = false
            queuedSettleFollowup = false
            preserveWriteFailedOnNextRead = false
        }
        if (sessionFailure) {
            onSessionFailure(error)
        }
        return sessionFailure || disabled
    }
}

private fun BankingWorkspaceStatusGrant.normalized(): BankingWorkspaceStatusGrant =
    copy(accountIds = accountIds.distinct().sorted())
