package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isAllowedTransportUrl
import ai.okou.android.api.isAuthorizationLostFailure
import ai.okou.android.api.isWorkspaceSessionFailure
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

data class BankingAccessRequest(
    val threadId: String,
    val reason: String,
    val callbackPrompt: String,
)

data class BankingCardKey(val clientEventId: String, val sortEventId: String) {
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

data class BankingConnectLaunch(
    val cardId: String,
    val sessionId: String,
    val url: HttpUrl?,
)

enum class BankingSelectionSource {
    Grant,
    User,
}

data class BankingEditor(
    val key: BankingCardKey,
    val request: BankingAccessRequest,
    // A null selection shows the summary. Only Change may prefill a selection.
    val selection: Map<String, BankingSelectionSource>? = null,
    val duration: BankingGrantDuration = BankingGrantDuration.VALUE_7D,
    val confirmingRevoke: BankingGrant? = null,
) {
    val selectedAccountIds: Set<String>?
        get() = selection?.keys
}

private val BankingWorkspaceSnapshot?.healthyAccounts
    get() = this?.connection?.accounts.orEmpty().filterNot { it.repairRequired }

private val BankingWorkspaceSnapshot.activeDeadline: Instant?
    get() =
        grant
            ?.takeIf { it.status == BankingGrantStatus.ACTIVE }
            ?.expiresAt
            ?.let { Instant.parseOrNull(it) }

enum class BankingWrite {
    Save,
    Connect,
    Revoke,
    Continue,
}

data class BankingState(
    val status: BankingWorkspaceSnapshot? = null,
    val grantInvalidated: Boolean = false,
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
        get() = locallyExpired || status?.grant?.status == BankingGrantStatus.EXPIRED

    val activeGrant
        get() =
            status?.grant?.takeIf {
                !locallyExpired && it.status == BankingGrantStatus.ACTIVE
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

    val canSaveEditorGrant: Boolean
        get() {
            val selection = editor?.selection ?: return false
            return !busy &&
                !disabled &&
                selection.isNotEmpty() &&
                (!grantInvalidated || BankingSelectionSource.Grant !in selection.values)
        }

    fun canRevoke(displayed: BankingGrant): Boolean =
        !busy && !disabled && !grantInvalidated && activeGrant == displayed

    val pendingConnection
        get() = status?.session?.status == BankingSessionStatus.PENDING
}

data class BankingCardState(
    val workspace: BankingState,
    val followup: FollowupState = FollowupState.Idle,
)

/** One workspace owner serializes writes and coalesces visible cards' canonical reads. */
class BankingActionModel(
    private val service: BankingActionService,
    private val continuation: ConversationActionContinuation,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    private val allowLoopbackCleartext: Boolean = false,
) {
    private val mutable = MutableStateFlow(BankingState())
    val state: StateFlow<BankingState> = mutable.asStateFlow()

    fun currentCard(key: BankingCardKey, request: BankingAccessRequest): BankingCardState =
        projectCard(key, mutable.value, continuation.recorded(request.threadId, key.clientEventId))

    fun observe(
        key: BankingCardKey,
        request: BankingAccessRequest,
    ): Flow<BankingCardState> {
        val receipts = continuation.observeRecorded(request.threadId, key.clientEventId)
        return (receipts?.let {
                combine(mutable, it) { state, recorded -> projectCard(key, state, recorded) }
            }
                ?: mutable.map {
                    projectCard(key, it, continuation.recorded(request.threadId, key.clientEventId))
                })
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
    private var refreshAfterWrite = false
    private val statusRead =
        CoalescedRead(
            scope = scope,
            canRead = { visible.isNotEmpty() && !mutable.value.busy },
            onStart = { mutable.update { it.copy(reading = true, failed = false) } },
            read = service::status,
            onSuccess = { publish(it) },
            onFailure = { error, _ ->
                if (error !is ApiFailure) throw error
                failure(error, reading = true)
            },
        )

    fun onChatChanges(changes: ChatChanges) {
        if (!changes.resync && !changes.bankingAccess) return
        mutable.update { it.copy(grantInvalidated = true) }
        refresh()
    }

    fun activate(key: BankingCardKey) {
        if (visible.enter(key)) {
            checkExpiry()
            pruneContinuations()
            if (mutable.value.busy) refreshAfterWrite = true else statusRead.join()
        }
    }

    fun deactivate(key: BankingCardKey) {
        visible.leave(key)
        if (key !in visible) {
            if (mutable.value.connectLaunch?.cardId == key.clientEventId) {
                mutable.update {
                    if (it.connectLaunch?.cardId == key.clientEventId) it.copy(connectLaunch = null)
                    else it
                }
            }
            pruneContinuations()
        }
        if (visible.isEmpty()) statusRead.cancel(keepScheduledRetry = true)
    }

    fun refresh() {
        // A write can outlive the last card. The read itself checks visibility.
        if (mutable.value.busy) refreshAfterWrite = true else statusRead.refresh()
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
        val nextSelection =
            if (resetSelection || selection == null) {
                if (state.matches(request)) null else emptyMap()
            } else {
                val healthy = state.healthyAccountIds
                val grant = state.activeGrant?.takeIf { it.purpose == request.reason }
                val granted = grant?.accountIds.orEmpty().toSet()
                selection.filter { (id, source) ->
                    id in healthy && (source == BankingSelectionSource.User || id in granted)
                }
            }
        return copy(
            selection = nextSelection,
            confirmingRevoke =
                confirmingRevoke?.takeIf {
                    !resetSelection && !state.disabled && state.activeGrant == it
                },
        )
    }

    fun openEditor(key: BankingCardKey, request: BankingAccessRequest): Boolean {
        checkExpiry()
        var opened = false
        mutable.update { state ->
            opened = false
            if (state.disabled || state.editor != null) return@update state
            opened = true
            state.copy(editor = BankingEditor(key, request).reconcile(state))
        }
        return opened
    }

    fun dismissEditor(key: BankingCardKey): Boolean {
        if (mutable.value.busy) return false
        closeEditor(key)
        return true
    }

    fun closeEditor(key: BankingCardKey? = null) {
        mutable.update { state ->
            val editor = state.editor ?: return@update state
            if (key != null && editor.key != key) state else state.copy(editor = null)
        }
    }

    fun beginChange(key: BankingCardKey, displayed: BankingGrant) {
        if (!recheckGrant(displayed)) return
        mutable.update { state ->
            val editor =
                state.editor?.takeIf { it.key == key && it.selection == null }
                    ?: return@update state
            if (state.busy || state.disabled || state.activeGrant != displayed) return@update state
            val initial = state.activeGrantAccountIds.associateWith { BankingSelectionSource.Grant }
            state.copy(editor = editor.copy(selection = initial, confirmingRevoke = null))
        }
    }

    fun beginRevoke(key: BankingCardKey, displayed: BankingGrant) {
        checkExpiry()
        mutable.update { state ->
            val editor = state.editor?.takeIf { it.key == key } ?: return@update state
            if (!state.canRevoke(displayed)) return@update state
            state.copy(editor = editor.copy(confirmingRevoke = displayed))
        }
    }

    fun dismissRevoke(key: BankingCardKey) {
        mutable.update { state ->
            val editor = state.editor?.takeIf { it.key == key } ?: return@update state
            if (editor.confirmingRevoke == null) state
            else state.copy(editor = editor.copy(confirmingRevoke = null))
        }
    }

    fun toggleAccount(key: BankingCardKey, accountId: String, checked: Boolean) {
        checkExpiry()
        mutable.update { state ->
            val editor = state.editor?.takeIf { it.key == key } ?: return@update state
            if (state.busy || state.disabled) return@update state
            val current = editor.selection ?: return@update state
            val next =
                if (checked && accountId in state.healthyAccountIds)
                    current + (accountId to BankingSelectionSource.User)
                else current - accountId
            state.copy(editor = editor.copy(selection = next))
        }
    }

    fun selectDuration(key: BankingCardKey, duration: BankingGrantDuration) {
        mutable.update { state ->
            val editor = state.editor?.takeIf { it.key == key } ?: return@update state
            if (state.busy || state.disabled) return@update state
            state.copy(editor = editor.copy(duration = duration))
        }
    }

    fun saveEditorGrant(key: BankingCardKey) {
        checkExpiry()
        val state = mutable.value
        val editor = state.editor?.takeIf { it.key == key } ?: return
        if (!state.canSaveEditorGrant) return
        saveGrant(
            editor.request,
            editor.selectedAccountIds.orEmpty(),
            editor.duration,
            cardId = key.clientEventId,
        )
    }

    private fun publish(
        status: BankingWorkspaceSnapshot,
        resetDraft: Boolean = false,
    ) {
        val now = clock.now()
        val expired = status.activeDeadline?.let { deadline -> deadline <= now } == true
        mutable.update {
            val clearFailedFollowups = resetDraft || expired || it.status?.grant != status.grant
            val updated =
                it.copy(
                    status = status,
                    // A change received after dispatch still needs the trailing read.
                    grantInvalidated =
                        it.grantInvalidated && (statusRead.pending || refreshAfterWrite),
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
        statusRead.cancel()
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

    fun startConnect(key: BankingCardKey, institutionLoginId: String? = null) {
        if (!begin(BankingWrite.Connect, institutionLoginId, cardId = key.clientEventId)) return
        scope.launch {
            var needsRefresh = false
            try {
                val result =
                    service.connect(
                        mode =
                            if (institutionLoginId == null) BankingConnectMode.CONNECT
                            else BankingConnectMode.FIX,
                        institutionLoginId = institutionLoginId,
                    )
                ensureActive()
                val url =
                    result.url.toHttpUrlOrNull()?.takeIf {
                        isAllowedTransportUrl(it, allowLoopbackCleartext = allowLoopbackCleartext)
                    }
                needsRefresh = url != null
                mutable.update {
                    it.copy(
                        connectLaunch =
                            if (key in visible)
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

    fun consumeConnectLaunch(sessionId: String): BankingConnectLaunch? {
        while (true) {
            val current = mutable.value
            val launch = current.connectLaunch?.takeIf { it.sessionId == sessionId } ?: return null
            if (mutable.compareAndSet(current, current.copy(connectLaunch = null))) return launch
        }
    }

    fun saveGrant(
        request: BankingAccessRequest,
        accountIds: Set<String>,
        duration: BankingGrantDuration,
        cardId: String? = null,
    ) {
        val eligible = mutable.value.healthyAccountIds
        val filtered = accountIds.filter { it in eligible }
        if (filtered.isEmpty() || !begin(BankingWrite.Save, cardId = cardId)) return
        scope.launch {
            try {
                val result = service.save(filtered, duration, request.reason)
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

    fun recheckGrant(displayed: BankingGrant): Boolean {
        checkExpiry()
        return mutable.value.activeGrant == displayed
    }

    fun confirmRevoke(key: BankingCardKey, displayed: BankingGrant) {
        checkExpiry()
        val state = mutable.value
        val editor = state.editor?.takeIf { it.key == key } ?: return
        if (editor.confirmingRevoke != displayed || !state.canRevoke(displayed)) return
        dismissRevoke(key)
        val cardId = key.clientEventId
        if (!begin(BankingWrite.Revoke, cardId = cardId)) return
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

    fun continueRequest(key: BankingCardKey, request: BankingAccessRequest) {
        checkExpiry()
        val current = currentCard(key, request)
        if (
            current.followup.isReceipt ||
                current.workspace.grantInvalidated ||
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
        val refreshRequested = needsRefresh || refreshAfterWrite || mutable.value.grantInvalidated
        refreshAfterWrite = false
        mutable.update {
            it.copy(
                activeWrite = null,
                activeWriteCardId = null,
                activeConnectInstitutionId = null,
            )
        }
        if (refreshRequested && scope.isActive && !mutable.value.disabled) refresh()
    }

    private fun setContinuation(key: BankingCardKey, phase: FollowupState) {
        mutable.update {
            it.copy(
                continuations =
                    (it.continuations - key.clientEventId) + (key.clientEventId to phase),
            )
        }
        if (phase != FollowupState.Sending && key !in visible) pruneContinuations()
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
        val clearCached = error.isAuthorizationLostFailure()
        val failedWrite = write?.takeUnless { reading || disabled || it == BankingWrite.Continue }
        mutable.update {
            it.copy(
                status = it.status.takeUnless { clearCached },
                grantInvalidated = !clearCached && it.grantInvalidated,
                locallyExpired = !clearCached && it.locallyExpired,
                reading = false,
                failed = reading && !disabled,
                failedWrite = failedWrite,
                writeFailedCardId = cardId.takeIf { failedWrite != null },
                disabled = disabled,
                editor = it.editor.takeUnless { clearCached },
                connectLaunch = it.connectLaunch.takeUnless { clearCached },
            )
        }
        if (clearCached) refreshAfterWrite = false
        if (sessionFailure) onSessionFailure(error)
    }
}
