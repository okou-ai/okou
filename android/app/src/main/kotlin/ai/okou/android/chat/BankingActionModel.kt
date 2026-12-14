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
import java.security.MessageDigest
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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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

internal enum class BankingWrite {
    Connect,
    Save,
    Revoke,
}

/** Comparison commitments retain no bank identifiers, purpose, account metadata or URLs. */
internal data class BankingPendingWrite(
    val kind: BankingWrite,
    val before: String? = null,
    val target: String? = null,
)

internal data class BankingRecovery(
    val write: BankingPendingWrite? = null,
    val followup: Boolean = false,
)

private fun bankingCommitment(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString(
        "",
    ) {
        it.toInt().and(255).toString(16).padStart(2, '0')
    }

private fun grantCommitment(grant: BankingWorkspaceStatusGrant?): String =
    bankingCommitment(
        Json.encodeToString(grant?.copy(accountIds = grant.accountIds.distinct().sorted())),
    )

private fun targetCommitment(grant: BankingWorkspaceStatusGrant): String =
    grantCommitment(grant.copy(expiresAt = null))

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
    val unconfirmed: BankingWrite? = null,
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
    recovered: Map<String, BankingRecovery> = emptyMap(),
    private val history: StateFlow<ConversationUiState>? = null,
) : ViewModel() {
    private enum class StatusCheck {
        Passive,
        Activation,
        Explicit,
    }

    private val continuation = ChatActionContinuation(composer, history)
    private val mutable =
        MutableStateFlow(
            BankingState(
                unconfirmed = recovered.values.firstNotNullOfOrNull { it.write?.kind },
                continuations =
                    recovered.filterValues { it.followup }.mapValues { FollowupState.Unconfirmed },
            ),
        )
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
    private var queuedCheck: StatusCheck? = null
    private var preserveWriteFailedOnNextRead = false
    private var pending: BankingPendingWrite? = recovered.values.firstNotNullOfOrNull { it.write }
    private var writeCard: String? = recovered.entries.firstOrNull { it.value.write != null }?.key

    init {
        viewModelScope.launch { changes.collect { refresh(StatusCheck.Passive) } }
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
            refresh(StatusCheck.Activation)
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
            queuedCheck = null
            preserveWriteFailedOnNextRead = false
            read?.cancel()
            read = null
        }
    }

    internal fun refresh() = refresh(StatusCheck.Explicit)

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
        check: StatusCheck,
        preserveWriteFailed: Boolean = false,
    ) {
        if (visible.keys.isEmpty()) return
        // Keep the strongest trigger when another refresh is already in progress.
        queuedCheck = maxOf(queuedCheck ?: StatusCheck.Passive, check)
        if (preserveWriteFailed) preserveWriteFailedOnNextRead = true
        if (mutable.value.busy || read?.isActive == true) return
        lateinit var job: Job
        job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    while (isActive && visible.keys.isNotEmpty()) {
                        val requestedCheck = queuedCheck ?: break
                        queuedCheck = null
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
                                check = requestedCheck,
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
                                    requestedCheck != StatusCheck.Passive &&
                                        previous == FollowupState.Unconfirmed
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
        writeSucceeded: Boolean = false,
        check: StatusCheck = StatusCheck.Passive,
    ) {
        val operation = pending
        val confirmed =
            writeSucceeded ||
                when (operation?.kind) {
                    BankingWrite.Save ->
                        status.grant?.let { grant ->
                            grant.status == BankingWorkspaceStatusGrantStatus.ACTIVE &&
                                targetCommitment(grant) == operation.target &&
                                grantCommitment(grant) != operation.before
                        } == true
                    BankingWrite.Revoke ->
                        status.grant?.status != BankingWorkspaceStatusGrantStatus.ACTIVE
                    BankingWrite.Connect -> {
                        val session = status.session
                        session != null && bankingCommitment(session.id) != operation.before
                    }
                    null -> false
                }
        val settled =
            confirmed ||
                when (operation?.kind) {
                    BankingWrite.Save,
                    BankingWrite.Revoke -> check == StatusCheck.Explicit
                    BankingWrite.Connect -> check != StatusCheck.Passive
                    null -> false
                }
        val didSave = confirmed && operation?.kind == BankingWrite.Save
        val didRevoke = confirmed && operation?.kind == BankingWrite.Revoke
        if (settled) {
            pending = null
            writeCard = null
        }
        val now = clock.now()
        mutable.update {
            // A confirmed revoke also retires healthy choices, even for taps from an older frame.
            val previous = if (didRevoke) emptyMap() else it.choices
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
                unconfirmed = if (settled) null else it.unconfirmed,
                saveRevision = if (didSave) it.saveRevision + 1 else it.saveRevision,
            )
        }
        refreshExpiry()
    }

    private fun begin(): Boolean {
        val current = mutable.value
        if (
            current.busy ||
                current.unconfirmed != null ||
                current.disabled ||
                current.status == null
        )
            return false
        queuedCheck = null
        preserveWriteFailedOnNextRead = false
        read?.cancel()
        read = null
        mutable.update { it.copy(busy = true, reading = false, writeFailed = false) }
        return true
    }

    internal fun startConnect(key: BankingCardKey, institutionLoginId: String? = null) {
        if (!begin()) return
        val before = mutable.value.status
        writeCard = key.clientEventId
        pending =
            BankingPendingWrite(
                BankingWrite.Connect,
                bankingCommitment(before?.session?.id.orEmpty()),
            )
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
                pending = null
                writeCard = null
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
                writeFailure(error)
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
        val body = SaveBankingGrantRequest(selection.map { it.id }, duration, request.reason)
        writeCard = key.clientEventId
        pending =
            BankingPendingWrite(
                BankingWrite.Save,
                grantCommitment(current.status?.grant),
                targetCommitment(
                    BankingWorkspaceStatusGrant(
                        BankingWorkspaceStatusGrantStatus.ACTIVE,
                        body.accountIds,
                        body.purpose,
                        null,
                    ),
                ),
            )
        viewModelScope.launch {
            try {
                val result = service.save(body)
                ensureActive()
                publish(result, writeSucceeded = true)
            } catch (error: ApiFailure) {
                writeFailure(error)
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
        writeCard = key.clientEventId
        pending = BankingPendingWrite(BankingWrite.Revoke)
        viewModelScope.launch {
            try {
                val result = service.revoke()
                ensureActive()
                publish(result, writeSucceeded = true)
            } catch (error: ApiFailure) {
                writeFailure(error)
            } finally {
                finish(needsRefresh = false)
            }
        }
    }

    private suspend fun writeFailure(error: ApiFailure) {
        if (
            error.definitivelyRejectedWrite() ||
                error.canRetryUnexecutedWrite() ||
                error is ApiFailure.Http && error.status == 409
        ) {
            pending = null
            writeCard = null
            val terminal = failure(error, reading = false)
            if (!terminal && visible.keys.isNotEmpty()) {
                try {
                    val refreshed =
                        readWithBoundedRetry({
                            viewModelScope.isActive && visible.keys.isNotEmpty()
                        }) {
                            service.status()
                        }
                    currentCoroutineContext().ensureActive()
                    publish(refreshed, clearWriteFailed = false)
                } catch (readError: ApiFailure) {
                    currentCoroutineContext().ensureActive()
                    failure(readError, reading = true)
                }
            }
        } else {
            mutable.update { it.copy(unconfirmed = pending?.kind) }
            try {
                val reconciled =
                    readWithBoundedRetry({ viewModelScope.isActive }) { service.status() }
                currentCoroutineContext().ensureActive()
                publish(reconciled)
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
        if (needsRefresh || queuedCheck != null) {
            refresh(
                queuedCheck ?: StatusCheck.Passive,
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
            queuedCheck = null
            preserveWriteFailedOnNextRead = false
        }
        if (sessionFailure) {
            onSessionFailure(error)
        }
        return sessionFailure || disabled
    }

    internal fun recoverEntries(): Map<String, BankingRecovery> = buildMap {
        val current = mutable.value
        for ((id, phase) in current.continuations) {
            if (phase == FollowupState.Sending || phase == FollowupState.Unconfirmed)
                put(id, BankingRecovery(followup = true))
        }
        writeCard?.let { id ->
            put(
                id,
                (get(id) ?: BankingRecovery()).copy(write = pending),
            )
        }
    }
}
