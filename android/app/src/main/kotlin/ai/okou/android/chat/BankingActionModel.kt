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

internal data class BankingEditor(
    val key: BankingCardKey,
    val request: BankingAccessRequest,
    // A null selection shows the summary. Only Change may prefill a selection.
    val selectedAccountIds: Set<String>? = null,
    val duration: SaveBankingGrantRequestDuration = SaveBankingGrantRequestDuration.VALUE_7D,
    val confirmingRevoke: BankingWorkspaceStatusGrant? = null,
)

private val BankingWorkspaceStatus?.healthyAccounts
    get() = this?.connection?.accounts.orEmpty().filterNot { it.repairRequired }

private val BankingWorkspaceStatus.activeDeadline: Instant?
    get() =
        grant
            ?.takeIf { it.status == BankingWorkspaceStatusGrantStatus.ACTIVE }
            ?.expiresAt
            ?.let { Instant.parseOrNull(it) }

internal enum class BankingWrite {
    Save,
    Connect,
    Revoke,
    Continue,
}

internal data class BankingState(
    val status: BankingWorkspaceStatus? = null,
    val locallyExpired: Boolean = false,
    val reading: Boolean = true,
    val failed: Boolean = false,
    val disabled: Boolean = false,
    val activeWrite: BankingWrite? = null,
    val activeWriteCardId: String? = null,
    val activeConnectInstitutionId: String? = null,
    val failedWrite: BankingWrite? = null,
    val writeFailedCardId: String? = null,
    val editor: BankingEditor? = null,
    val continuations: Map<String, FollowupState> = emptyMap(),
    val connectLaunch: BankingConnectLaunch? = null,
) {
    val busy: Boolean
        get() = activeWrite != null

    val writeFailed: Boolean
        get() = failedWrite != null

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
        val cardFailedWrite =
            state.failedWrite?.takeIf {
                state.writeFailedCardId == null || state.writeFailedCardId == key.clientEventId
            }
        return BankingCardState(
            workspace =
                state.copy(
                    failedWrite = cardFailedWrite,
                    writeFailedCardId = state.writeFailedCardId.takeIf { cardFailedWrite != null },
                    editor = state.editor?.takeIf { it.key == key },
                    continuations = emptyMap(),
                    connectLaunch = state.connectLaunch?.takeIf { it.cardId == key.clientEventId },
                ),
            followup = stored.reconcile(recorded),
        )
    }

    private val visible = VisibleConversationCards<BankingCardKey>()
    private val reads = ConversationCardTracker<Unit>(scope)

    internal fun onChatChanges(changes: ChatChanges) {
        if (changes.resync || changes.bankingAccess) refresh()
    }

    internal fun activate(key: BankingCardKey) {
        if (visible.enter(key)) {
            checkExpiry()
            pruneContinuations()
            refresh()
        }
    }

    internal fun deactivate(key: BankingCardKey) {
        visible.leave(key)
        if (key !in visible.keys) {
            if (mutable.value.connectLaunch?.cardId == key.clientEventId) {
                mutable.update {
                    if (it.connectLaunch?.cardId == key.clientEventId) it.copy(connectLaunch = null)
                    else it
                }
            }
            pruneContinuations()
        }
        if (visible.keys.isEmpty()) reads.cancel(Unit)
    }

    internal fun refresh() {
        if (visible.keys.isEmpty()) return
        reads.launchCoalesced(
            Unit,
            busy = mutable.value.busy,
            shouldContinue = { visible.keys.isNotEmpty() },
        ) {
            mutable.update { it.copy(reading = true, failed = false) }
            try {
                val result =
                    readWithBoundedRetry({ isActive && visible.keys.isNotEmpty() }) {
                        service.status()
                    }
                ensureActive()
                publish(result)
            } catch (error: ApiFailure) {
                ensureActive()
                failure(error, reading = true)
            }
        }
    }

    private fun checkExpiry() {
        val deadline = mutable.value.activeDeadline ?: return
        if (deadline <= clock.now()) {
            mutable.update {
                val updated =
                    it.copy(
                        locallyExpired = true,
                        continuations =
                            it.continuations.filterValues { phase ->
                                phase != FollowupState.Failed
                            },
                    )
                updated.copy(editor = updated.editor?.reconcile(updated))
            }
        }
    }

    private fun BankingEditor.reconcile(
        state: BankingState,
        resetSelection: Boolean = false,
    ): BankingEditor {
        val matches = state.matches(request)
        val healthyIds = state.healthyAccountIds
        val nextSelection =
            when {
                resetSelection -> if (matches) null else emptySet()
                selectedAccountIds == null -> if (matches) null else emptySet()
                else -> selectedAccountIds.filterTo(linkedSetOf()) { it in healthyIds }
            }
        val nextConfirmingRevoke = confirmingRevoke?.takeIf {
            !resetSelection && !state.disabled && state.activeGrant == it
        }
        return if (
            nextSelection == selectedAccountIds && nextConfirmingRevoke == confirmingRevoke
        ) {
            this
        } else {
            copy(selectedAccountIds = nextSelection, confirmingRevoke = nextConfirmingRevoke)
        }
    }

    internal fun openEditor(key: BankingCardKey, request: BankingAccessRequest): Boolean {
        checkExpiry()
        var opened = false
        mutable.update { state ->
            opened = false
            if (state.disabled || state.editor != null) return@update state
            opened = true
            state.copy(
                editor =
                    BankingEditor(
                        key = key,
                        request = request,
                        selectedAccountIds = if (state.matches(request)) null else emptySet(),
                    ),
            )
        }
        return opened
    }

    internal fun dismissEditor(key: BankingCardKey): Boolean {
        if (mutable.value.busy) return false
        closeEditor(key)
        return true
    }

    internal fun closeEditor(key: BankingCardKey? = null) {
        mutable.update { state ->
            val editor = state.editor ?: return@update state
            if (key != null && editor.key != key) state else state.copy(editor = null)
        }
    }

    internal fun beginChange(key: BankingCardKey, displayed: BankingWorkspaceStatusGrant) {
        if (!recheckGrant(displayed)) return
        mutable.update { state ->
            val editor = state.editor?.takeIf { it.key == key } ?: return@update state
            if (state.busy || state.disabled || state.activeGrant != displayed) return@update state
            state.copy(
                editor =
                    editor.copy(
                        selectedAccountIds =
                            state.activeGrantAccountIds.toCollection(linkedSetOf()),
                        confirmingRevoke = null,
                    ),
            )
        }
    }

    internal fun beginRevoke(key: BankingCardKey, displayed: BankingWorkspaceStatusGrant) {
        if (!recheckGrant(displayed)) return
        mutable.update { state ->
            val editor = state.editor?.takeIf { it.key == key } ?: return@update state
            if (state.busy || state.disabled || state.activeGrant != displayed) return@update state
            state.copy(editor = editor.copy(confirmingRevoke = displayed))
        }
    }

    internal fun dismissRevoke(key: BankingCardKey) {
        mutable.update { state ->
            val editor = state.editor?.takeIf { it.key == key } ?: return@update state
            if (editor.confirmingRevoke == null) state
            else state.copy(editor = editor.copy(confirmingRevoke = null))
        }
    }

    internal fun confirmRevoke(key: BankingCardKey, displayed: BankingWorkspaceStatusGrant) {
        dismissRevoke(key)
        revokeGrant(displayed, key.clientEventId)
    }

    internal fun toggleAccount(key: BankingCardKey, accountId: String, checked: Boolean) {
        mutable.update { state ->
            val editor = state.editor?.takeIf { it.key == key } ?: return@update state
            if (state.busy || state.disabled) return@update state
            val healthyIds = state.healthyAccountIds
            val current =
                editor.selectedAccountIds.orEmpty().filterTo(linkedSetOf()) { it in healthyIds }
            val next =
                if (checked && accountId in healthyIds) current + accountId else current - accountId
            state.copy(editor = editor.copy(selectedAccountIds = next))
        }
    }

    internal fun selectDuration(key: BankingCardKey, duration: SaveBankingGrantRequestDuration) {
        mutable.update { state ->
            val editor = state.editor?.takeIf { it.key == key } ?: return@update state
            if (state.busy || state.disabled) return@update state
            state.copy(editor = editor.copy(duration = duration))
        }
    }

    internal fun saveEditorGrant(key: BankingCardKey) {
        val editor = mutable.value.editor?.takeIf { it.key == key } ?: return
        saveGrant(
            editor.request,
            editor.selectedAccountIds.orEmpty(),
            editor.duration,
            cardId = key.clientEventId,
        )
    }

    private fun publish(
        status: BankingWorkspaceStatus,
        resetDraft: Boolean = false,
    ) {
        val now = clock.now()
        val expired = status.activeDeadline?.let { deadline -> deadline <= now } == true
        mutable.update {
            val clearFailedFollowups = resetDraft || expired || it.status?.grant != status.grant
            val updated =
                it.copy(
                    status = status,
                    locallyExpired = expired,
                    reading = false,
                    failed = false,
                    failedWrite = null,
                    writeFailedCardId = null,
                    disabled = false,
                    continuations =
                        if (clearFailedFollowups)
                            it.continuations.filterValues { phase -> phase != FollowupState.Failed }
                        else it.continuations,
                )
            updated.copy(editor = updated.editor?.reconcile(updated, resetSelection = resetDraft))
        }
    }

    private fun begin(
        write: BankingWrite,
        connectInstitutionId: String? = null,
        cardId: String? = null,
    ): Boolean {
        val current = mutable.value
        if (current.busy || current.disabled || current.status == null) return false
        reads.cancel(Unit)
        mutable.update {
            it.copy(
                activeWrite = write,
                activeWriteCardId = cardId,
                activeConnectInstitutionId =
                    connectInstitutionId.takeIf { write == BankingWrite.Connect },
                reading = false,
                failedWrite = null,
                writeFailedCardId = null,
            )
        }
        return true
    }

    internal fun startConnect(key: BankingCardKey, institutionLoginId: String? = null) {
        if (!begin(BankingWrite.Connect, institutionLoginId, cardId = key.clientEventId)) return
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
                            if (key in visible.keys)
                                BankingConnectLaunch(key.clientEventId, result.sessionId, url)
                            else null,
                        failedWrite = if (url == null) BankingWrite.Connect else null,
                        writeFailedCardId = key.clientEventId.takeIf { url == null },
                    )
                }
            } catch (error: ApiFailure) {
                ensureActive()
                failure(
                    error,
                    reading = false,
                    write = BankingWrite.Connect,
                    cardId = key.clientEventId,
                )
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
        cardId: String? = null,
    ) {
        val eligible = mutable.value.healthyAccountIds
        val filtered = accountIds.filter { it in eligible }
        if (filtered.isEmpty() || !begin(BankingWrite.Save, cardId = cardId)) return
        val body = SaveBankingGrantRequest(filtered, duration, request.reason)
        scope.launch {
            try {
                val result = service.save(body)
                ensureActive()
                publish(result, resetDraft = true)
            } catch (error: ApiFailure) {
                ensureActive()
                failure(error, reading = false, write = BankingWrite.Save, cardId = cardId)
            } finally {
                finish(needsRefresh = false)
            }
        }
    }

    internal fun recheckGrant(displayed: BankingWorkspaceStatusGrant): Boolean {
        checkExpiry()
        return mutable.value.activeGrant == displayed
    }

    internal fun revokeGrant(
        confirmedGrant: BankingWorkspaceStatusGrant,
        cardId: String? = null,
    ) {
        if (!recheckGrant(confirmedGrant) || !begin(BankingWrite.Revoke, cardId = cardId)) return
        scope.launch {
            try {
                val result = service.revoke()
                ensureActive()
                publish(result, resetDraft = true)
            } catch (error: ApiFailure) {
                ensureActive()
                failure(error, reading = false, write = BankingWrite.Revoke, cardId = cardId)
            } finally {
                finish(needsRefresh = false)
            }
        }
    }

    internal fun continueRequest(key: BankingCardKey, request: BankingAccessRequest) {
        checkExpiry()
        val current = currentCard(key, request)
        if (
            current.followup.isReceipt ||
                !current.workspace.matches(request) ||
                !begin(BankingWrite.Continue, cardId = key.clientEventId)
        ) {
            return
        }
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
                val settled =
                    continuation.recorded(request.threadId, key.clientEventId)?.toFollowupState()
                        ?: FollowupState.Failed
                setContinuation(key, settled)
                if (error.isWorkspaceSessionFailure()) {
                    failure(
                        error,
                        reading = false,
                        write = BankingWrite.Continue,
                        cardId = key.clientEventId,
                    )
                }
            } finally {
                finish(needsRefresh = false)
            }
        }
    }

    private fun finish(needsRefresh: Boolean) {
        mutable.update {
            it.copy(
                activeWrite = null,
                activeWriteCardId = null,
                activeConnectInstitutionId = null,
            )
        }
        if (!scope.isActive || mutable.value.disabled) return
        if (needsRefresh || reads.takePending(Unit)) refresh()
    }

    private fun setContinuation(key: BankingCardKey, phase: FollowupState) {
        mutable.update {
            it.copy(
                continuations =
                    (it.continuations - key.clientEventId) + (key.clientEventId to phase),
            )
        }
        if (phase != FollowupState.Sending && key !in visible.keys) pruneContinuations()
    }

    private fun pruneContinuations() {
        val retained = visible.keys.map { it.clientEventId }.toSet()
        mutable.update { state ->
            val offscreen =
                state.continuations.entries.filter { (id, phase) ->
                    id !in retained && phase != FollowupState.Sending
                }
            if (offscreen.size <= ConversationCardTracker.DEFAULT_MAX_RETAINED) {
                return@update state
            }
            val drop =
                offscreen.take(offscreen.size - ConversationCardTracker.DEFAULT_MAX_RETAINED).mapTo(
                    mutableSetOf(),
                ) {
                    it.key
                }
            state.copy(continuations = state.continuations - drop)
        }
    }

    private fun failure(
        error: ApiFailure,
        reading: Boolean,
        write: BankingWrite? = null,
        cardId: String? = null,
    ) {
        val disabled = error is ApiFailure.Http && error.status == 403 && error.code == "FORBIDDEN"
        val sessionFailure = !disabled && error.isWorkspaceSessionFailure()
        val failedWrite = write?.takeUnless { reading || disabled || it == BankingWrite.Continue }
        mutable.update {
            it.copy(
                status = it.status.takeUnless { sessionFailure || disabled },
                locallyExpired = !sessionFailure && !disabled && it.locallyExpired,
                reading = false,
                failed = reading && !disabled,
                failedWrite = failedWrite,
                writeFailedCardId = cardId.takeIf { failedWrite != null },
                disabled = disabled,
                editor = it.editor.takeUnless { sessionFailure || disabled },
                connectLaunch = it.connectLaunch.takeUnless { sessionFailure || disabled },
            )
        }
        if (sessionFailure || disabled) reads.clearPending(Unit)
        if (sessionFailure) onSessionFailure(error)
    }
}
