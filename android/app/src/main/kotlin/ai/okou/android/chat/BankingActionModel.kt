package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.api.ApiFailure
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
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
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

    val healthyAccountIds: Set<String>
        get() = healthyAccounts.mapTo(linkedSetOf()) { it.id }

    val hasManageableAccounts: Boolean
        get() =
            healthyAccounts.isNotEmpty() ||
                status?.connection?.repairInstitutions?.isNotEmpty() == true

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
            val healthy = healthyAccountIds
            return granted.filterTo(linkedSetOf()) { it in healthy }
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
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    private val history: StateFlow<ConversationUiState>? = null,
) {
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

    private val cards = ConversationCardTracker<BankingCardKey>(scope)
    private var read: Job? = null
    private var queuedRefresh = false

    internal fun onChatChanges(changes: ChatChanges) {
        if (changes.resync || changes.bankingAccess) refresh()
    }

    internal fun activate(key: BankingCardKey, request: BankingAccessRequest) {
        if (cards.activate(key)) {
            checkExpiry()
            val retained = cards.visibleKeys.map { it.clientEventId }.toSet()
            mutable.update { state ->
                state.copy(
                    continuations =
                        state.continuations.filter { (id, phase) ->
                            id in retained || phase == FollowupState.Sending
                        },
                )
            }
            refresh()
        }
    }

    internal fun deactivate(key: BankingCardKey) {
        if (cards.deactivate(key)) {
            if (mutable.value.connectLaunch?.cardId == key.clientEventId) {
                mutable.update {
                    if (it.connectLaunch?.cardId == key.clientEventId) it.copy(connectLaunch = null)
                    else it
                }
            }
        }
        if (cards.visibleKeys.isEmpty()) {
            queuedRefresh = false
            read?.cancel()
            read = null
        }
    }

    internal fun refresh() {
        if (cards.visibleKeys.isEmpty()) return
        queuedRefresh = true
        if (mutable.value.busy || read?.isActive == true) return
        lateinit var job: Job
        job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    while (isActive && cards.visibleKeys.isNotEmpty() && queuedRefresh) {
                        queuedRefresh = false
                        mutable.update { it.copy(reading = true, failed = false) }
                        try {
                            val result =
                                readWithBoundedRetry({
                                    isActive && cards.visibleKeys.isNotEmpty()
                                }) {
                                    service.status()
                                }
                            ensureActive()
                            publish(result)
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

    private fun checkExpiry() {
        val deadline = mutable.value.activeDeadline ?: return
        if (deadline <= clock.now()) {
            mutable.update {
                it.copy(
                    locallyExpired = true,
                    continuations =
                        it.continuations.filterValues { phase -> phase != FollowupState.Failed },
                )
            }
        }
    }

    private fun publish(
        status: BankingWorkspaceStatus,
        resetDraft: Boolean = false,
    ) {
        val now = clock.now()
        val expired = status.activeDeadline?.let { deadline -> deadline <= now } == true
        mutable.update {
            val clearFailedFollowups = resetDraft || expired || it.status?.grant != status.grant
            it.copy(
                status = status,
                locallyExpired = expired,
                reading = false,
                failed = false,
                writeFailed = false,
                disabled = false,
                saveRevision = if (resetDraft) it.saveRevision + 1 else it.saveRevision,
                continuations =
                    if (clearFailedFollowups)
                        it.continuations.filterValues { phase -> phase != FollowupState.Failed }
                    else it.continuations,
            )
        }
    }

    private fun begin(): Boolean {
        val current = mutable.value
        if (current.busy || current.disabled || current.status == null) return false
        queuedRefresh = false
        read?.cancel()
        read = null
        mutable.update { it.copy(busy = true, reading = false, writeFailed = false) }
        return true
    }

    internal fun startConnect(key: BankingCardKey, institutionLoginId: String? = null) {
        if (!begin()) return
        scope.launch {
            var needsRefresh = false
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
                needsRefresh = url != null
                mutable.update {
                    it.copy(
                        connectLaunch =
                            if (cards.isVisible(key))
                                BankingConnectLaunch(key.clientEventId, result.sessionId, url)
                            else null,
                        writeFailed = url == null,
                    )
                }
            } catch (error: ApiFailure) {
                ensureActive()
                failure(error, reading = false)
            } finally {
                finish(needsRefresh = needsRefresh)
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
        request: BankingAccessRequest,
        accountIds: Set<String>,
        duration: SaveBankingGrantRequestDuration,
    ) {
        val eligible = mutable.value.healthyAccountIds
        val filtered = accountIds.filter { it in eligible }
        if (filtered.isEmpty() || !begin()) return
        val body = SaveBankingGrantRequest(filtered, duration, request.reason)
        scope.launch {
            try {
                val result = service.save(body)
                ensureActive()
                publish(result, resetDraft = true)
            } catch (error: ApiFailure) {
                ensureActive()
                failure(error, reading = false)
            } finally {
                finish(needsRefresh = false)
            }
        }
    }

    internal fun recheckGrant(displayed: BankingWorkspaceStatusGrant): Boolean {
        checkExpiry()
        return mutable.value.activeGrant == displayed
    }

    internal fun revokeGrant(confirmedGrant: BankingWorkspaceStatusGrant) {
        if (!recheckGrant(confirmedGrant) || !begin()) return
        scope.launch {
            try {
                val result = service.revoke()
                ensureActive()
                publish(result, resetDraft = true)
            } catch (error: ApiFailure) {
                ensureActive()
                failure(error, reading = false)
            } finally {
                finish(needsRefresh = false)
            }
        }
    }

    internal fun continueRequest(key: BankingCardKey, request: BankingAccessRequest) {
        checkExpiry()
        val current = currentCard(key, request)
        if (current.followup.isReceipt || !current.workspace.matches(request) || !begin()) return
        setContinuation(key, FollowupState.Sending)
        scope.launch {
            try {
                val delivery =
                    continuation.send(
                        request.threadId,
                        key.clientEventId,
                        request.callbackPrompt,
                        key.sortEventId,
                    )
                ensureActive()
                setContinuation(key, delivery.toFollowupState())
                if (delivery == FollowupDelivery.Sent) onAccepted(request.threadId)
            } catch (error: ApiFailure) {
                ensureActive()
                setContinuation(key, FollowupState.Failed)
                if (error.isWorkspaceSessionFailure()) {
                    failure(error, reading = false, allowDisabled = false)
                }
            } finally {
                finish(needsRefresh = false)
            }
        }
    }

    private fun finish(needsRefresh: Boolean) {
        mutable.update { it.copy(busy = false) }
        if (!scope.isActive || mutable.value.disabled) return
        if (needsRefresh || queuedRefresh) refresh()
    }

    private fun setContinuation(key: BankingCardKey, phase: FollowupState) {
        mutable.update { it.copy(continuations = it.continuations + (key.clientEventId to phase)) }
    }

    private fun failure(
        error: ApiFailure,
        reading: Boolean,
        allowDisabled: Boolean = true,
    ) {
        val disabled =
            allowDisabled &&
                error is ApiFailure.Http &&
                error.status == 403 &&
                error.code == "FORBIDDEN"
        val sessionFailure = !disabled && error.isWorkspaceSessionFailure()
        mutable.update {
            it.copy(
                status = it.status.takeUnless { sessionFailure || disabled },
                locallyExpired = !sessionFailure && !disabled && it.locallyExpired,
                reading = false,
                failed = reading && !disabled,
                writeFailed = !reading && !disabled,
                disabled = disabled,
                connectLaunch = it.connectLaunch.takeUnless { sessionFailure || disabled },
            )
        }
        if (sessionFailure || disabled) queuedRefresh = false
        if (sessionFailure) onSessionFailure(error)
    }
}
