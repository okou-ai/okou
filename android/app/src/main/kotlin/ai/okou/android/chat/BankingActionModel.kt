package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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

internal enum class BankingContinuation {
    Ready,
    Sending,
    Unconfirmed,
    Sent,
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

internal data class BankingState(
    val status: BankingWorkspaceStatus? = null,
    val reading: Boolean = true,
    val failed: Boolean = false,
    val disabled: Boolean = false,
    val busy: Boolean = false,
    val unconfirmed: BankingWrite? = null,
    val writeFailed: Boolean = false,
    val continuations: Map<String, BankingContinuation> = emptyMap(),
    val connectLaunch: BankingConnectLaunch? = null,
) {
    val healthyAccounts
        get() = status?.connection?.accounts.orEmpty().filterNot { it.repairRequired }

    val activeGrant
        get() = status?.grant?.takeIf { it.status == BankingWorkspaceStatusGrantStatus.ACTIVE }

    fun matches(request: BankingAccessRequest): Boolean =
        activeGrant?.let { grant ->
            grant.purpose == request.reason && healthyAccounts.any { it.id in grant.accountIds }
        } == true

    val pendingConnection
        get() = status?.session?.status == BankingWorkspaceStatusSessionStatus.PENDING
}

/** One workspace owner serializes writes and coalesces visible cards' canonical reads. */
class BankingActionModel
internal constructor(
    private val service: BankingActionService,
    composer: ChatComposerService,
    changes: Flow<Unit>,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    recovered: Map<String, BankingRecovery> = emptyMap(),
) : ViewModel() {
    private val continuation = ChatActionContinuation(composer)
    private val mutable =
        MutableStateFlow(
            BankingState(
                unconfirmed = recovered.values.firstNotNullOfOrNull { it.write?.kind },
                continuations =
                    recovered
                        .filterValues { it.followup }
                        .mapValues { BankingContinuation.Unconfirmed },
            ),
        )
    internal val state = mutable.asStateFlow()
    private val visible = VisibleConversationCards<BankingCardKey>()
    private val requests = mutableMapOf<BankingCardKey, BankingAccessRequest>()
    private var read: Job? = null
    private var invalidated = false
    private var pending: BankingPendingWrite? = recovered.values.firstNotNullOfOrNull { it.write }
    private var writeCard: String? = recovered.entries.firstOrNull { it.value.write != null }?.key

    init {
        viewModelScope.launch { changes.collect { refresh() } }
    }

    internal fun activate(key: BankingCardKey, request: BankingAccessRequest) {
        requests[key] = request
        if (visible.enter(key)) {
            val retained = visible.keys.map { it.clientEventId }.toSet()
            mutable.update { state ->
                state.copy(
                    continuations =
                        state.continuations.filter { (id, phase) ->
                            id in retained ||
                                phase == BankingContinuation.Sending ||
                                phase == BankingContinuation.Unconfirmed
                        },
                )
            }
            refresh()
        }
    }

    internal fun deactivate(key: BankingCardKey) {
        visible.leave(key)
        if (key !in visible.keys) requests.remove(key)
        if (visible.keys.isEmpty()) {
            invalidated = false
            read?.cancel()
            read = null
        }
    }

    internal fun refresh() {
        invalidated = true
        if (mutable.value.busy || read?.isActive == true || visible.keys.isEmpty()) return
        lateinit var job: Job
        job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    while (isActive && visible.keys.isNotEmpty() && invalidated) {
                        invalidated = false
                        mutable.update { it.copy(reading = true, failed = false) }
                        try {
                            val result =
                                readWithBoundedRetry({ isActive && visible.keys.isNotEmpty() }) {
                                    service.status()
                                }
                            ensureActive()
                            publish(result)
                            for (key in visible.keys.toList()) {
                                if (
                                    mutable.value.continuations[key.clientEventId] ==
                                        BankingContinuation.Sent
                                )
                                    continue
                                if (
                                    continuation.isRecorded(
                                        requests[key]?.threadId ?: continue,
                                        key.clientEventId,
                                    )
                                ) {
                                    setContinuation(key, BankingContinuation.Sent)
                                } else if (
                                    mutable.value.continuations[key.clientEventId] ==
                                        BankingContinuation.Unconfirmed
                                ) {
                                    // An explicit retry still reuses the original idempotent input
                                    // IDs.
                                    setContinuation(key, BankingContinuation.Ready)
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

    private fun publish(status: BankingWorkspaceStatus) {
        val operation = pending
        val confirmed =
            when (operation?.kind) {
                BankingWrite.Save ->
                    status.grant?.let { grant ->
                        grant.status == BankingWorkspaceStatusGrantStatus.ACTIVE &&
                            targetCommitment(grant) == operation.target &&
                            grantCommitment(grant) != operation.before
                    } == true
                BankingWrite.Revoke ->
                    status.grant?.status != BankingWorkspaceStatusGrantStatus.ACTIVE
                BankingWrite.Connect ->
                    status.session != null &&
                        bankingCommitment(status.session.id) != operation.before
                null -> false
            }
        if (confirmed) {
            pending = null
            writeCard = null
        }
        mutable.update {
            it.copy(
                status = status,
                reading = false,
                failed = false,
                disabled = false,
                unconfirmed = if (confirmed) null else it.unconfirmed,
            )
        }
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
        read?.cancel()
        read = null
        mutable.update { it.copy(busy = true, reading = false, writeFailed = false) }
        return true
    }

    internal fun startConnect(key: BankingCardKey, institutionLoginId: String? = null) {
        if (!begin()) return
        writeCard = key.clientEventId
        val before = mutable.value.status
        viewModelScope.launch {
            try {
                pending =
                    BankingPendingWrite(
                        BankingWrite.Connect,
                        bankingCommitment(before?.session?.id.orEmpty()),
                    )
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
                val url = result.url.toHttpUrlOrNull()?.takeIf(::isAllowedTransportUrl)
                pending = null
                writeCard = null
                mutable.update {
                    it.copy(
                        connectLaunch =
                            BankingConnectLaunch(key.clientEventId, result.sessionId, url),
                        writeFailed = url == null,
                    )
                }
            } catch (error: ApiFailure) {
                writeFailure(error)
            } finally {
                finish()
            }
        }
    }

    internal fun consumeConnectLaunch(sessionId: String): BankingConnectLaunch? {
        val launch =
            mutable.value.connectLaunch?.takeIf { it.sessionId == sessionId } ?: return null
        mutable.update { it.copy(connectLaunch = null) }
        return launch
    }

    internal fun saveGrant(
        key: BankingCardKey,
        request: BankingAccessRequest,
        accountIds: Set<String>,
        duration: SaveBankingGrantRequestDuration,
    ) {
        val current = mutable.value
        if (
            accountIds.isEmpty() ||
                !current.healthyAccounts.map { it.id }.containsAll(accountIds) ||
                !begin()
        )
            return
        val body = SaveBankingGrantRequest(accountIds.toList(), duration, request.reason)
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
                pending = null
                writeCard = null
                publish(result)
            } catch (error: ApiFailure) {
                writeFailure(error)
            } finally {
                finish()
            }
        }
    }

    internal fun revokeGrant(key: BankingCardKey) {
        if (!begin()) return
        writeCard = key.clientEventId
        pending = BankingPendingWrite(BankingWrite.Revoke)
        viewModelScope.launch {
            try {
                val result = service.revoke()
                ensureActive()
                pending = null
                writeCard = null
                publish(result)
            } catch (error: ApiFailure) {
                writeFailure(error)
            } finally {
                finish()
            }
        }
    }

    private suspend fun writeFailure(error: ApiFailure) {
        if (error.definitivelyRejectedWrite() || error is ApiFailure.Http && error.status == 409) {
            pending = null
            writeCard = null
            failure(error, reading = false)
        } else {
            mutable.update { it.copy(unconfirmed = pending?.kind) }
            if (error.isWorkspaceSessionFailure()) {
                failure(error, reading = false)
                return
            }
            try {
                publish(readWithBoundedRetry({ viewModelScope.isActive }) { service.status() })
            } catch (readError: ApiFailure) {
                failure(readError, reading = true)
            }
        }
    }

    internal fun continueRequest(key: BankingCardKey, request: BankingAccessRequest) {
        val phase = mutable.value.continuations[key.clientEventId]
        if (phase == BankingContinuation.Sent || !begin()) return
        setContinuation(key, BankingContinuation.Sending)
        viewModelScope.launch {
            try {
                val delivery =
                    continuation.sendIfAllowed(
                        request.threadId,
                        key.clientEventId,
                        request.callbackPrompt,
                        key.sortEventId,
                    ) {
                        val status = service.status()
                        ensureActive()
                        publish(status)
                        mutable.value.matches(request)
                    }
                ensureActive()
                setContinuation(
                    key,
                    when (delivery) {
                        FollowupDelivery.Sent -> BankingContinuation.Sent
                        FollowupDelivery.Unconfirmed -> BankingContinuation.Unconfirmed
                        FollowupDelivery.PrerequisiteLost -> BankingContinuation.Ready
                    },
                )
                if (delivery == FollowupDelivery.Sent) onAccepted(request.threadId)
            } catch (error: ApiFailure) {
                setContinuation(key, BankingContinuation.Unconfirmed)
                failure(error, reading = false)
            } finally {
                finish()
            }
        }
    }

    private fun finish() {
        mutable.update { it.copy(busy = false) }
        refresh()
    }

    private fun setContinuation(key: BankingCardKey, phase: BankingContinuation) {
        mutable.update { it.copy(continuations = it.continuations + (key.clientEventId to phase)) }
    }

    private fun failure(error: ApiFailure, reading: Boolean) {
        val disabled = error is ApiFailure.Http && error.status == 403 && error.code == "FORBIDDEN"
        val sessionFailure = !disabled && error.isWorkspaceSessionFailure()
        mutable.update {
            it.copy(
                status = it.status.takeUnless { sessionFailure || disabled },
                reading = false,
                failed = reading && !disabled,
                writeFailed = !reading && !disabled,
                disabled = disabled,
                connectLaunch = it.connectLaunch.takeUnless { sessionFailure || disabled },
            )
        }
        if (sessionFailure) {
            invalidated = false
            onSessionFailure(error)
        }
    }

    internal fun recoverEntries(): Map<String, BankingRecovery> = buildMap {
        val current = mutable.value
        for ((id, phase) in current.continuations) {
            if (phase == BankingContinuation.Sending || phase == BankingContinuation.Unconfirmed)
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
