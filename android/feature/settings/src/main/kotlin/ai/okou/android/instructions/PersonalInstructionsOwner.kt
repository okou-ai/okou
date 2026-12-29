package ai.okou.android.instructions

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isUnauthenticatedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.retryBoundedReadWithRemaining
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.markContentReadStart
import ai.okou.android.nextPaneFeedbackOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One main-thread transaction owner per attached origin/user/workspace, shared by Activities. */
internal class PersonalInstructionsOwner(
    private val store: PersonalInstructionsDraftStore,
    identity: WorkspaceIdentity,
) {
    var identity = identity
        private set

    class Connection(
        val service: PersonalInstructionsService,
        val scope: CoroutineScope,
        val authorized: () -> Boolean,
        val onFailure: (Exception) -> Unit,
        val foreground: () -> Boolean = { true },
    ) {
        var retired = false
            private set

        var awaitingForegroundRead = false

        fun current() = !retired && scope.isActive && authorized()

        fun canRefresh() = current() && foreground()

        fun retire() {
            retired = true
        }
    }

    private class Operation(val connection: Connection, val before: PersonalInstructionsState) {
        var job: Job? = null
        var handoffEligible = true
    }

    private var mutable = MutableStateFlow(PersonalInstructionsState())
    val uiState
        get() = mutable.asStateFlow()

    private val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val connections = mutableSetOf<Connection>()
    private val openPanels = mutableSetOf<Connection>()
    private var operation: Operation? = null
    private val pendingRefreshes = linkedSetOf<Connection>()
    private val handoffs = linkedSetOf<Connection>()
    private var restored = false
    private var journalPresent = false
    private var pendingJournal: Deferred<InstructionsCommit>? = null
    private var refreshBeforeSave = false

    fun attach(next: WorkspaceIdentity, connection: Connection) {
        if (identity != next) {
            pendingRefreshes.clear()
            handoffs.clear()
            store.forgetConfirmed(identity)
            connections.forEach(Connection::retire)
            openPanels.clear()
            // Keep the workspace draft and its journal. Older windows keep observing the
            // evicted flow and cannot read or change the replacement scope's confirmations.
            mutable =
                MutableStateFlow(
                    mutable.value.copy(
                        saved = null,
                        read = InstructionsRead.Idle,
                        refreshFailure = null,
                        saveConfirmed = false,
                    ),
                )
            identity = next
        }
        connections += connection
    }

    fun evictConfirmed() {
        pendingRefreshes.clear()
        handoffs.clear()
        operation?.let(::interrupt)
        val state = mutable.value
        if (
            state.saved == null &&
                state.refreshFailure == null &&
                state.read != InstructionsRead.Ready &&
                state.read != InstructionsRead.RefreshFailed
        ) {
            return
        }
        mutable.value =
            state.copy(
                saved = null,
                read =
                    when {
                        state.read == InstructionsRead.Unavailable -> InstructionsRead.Unavailable
                        openPanels.any { it.current() } -> InstructionsRead.Failed
                        else -> InstructionsRead.Idle
                    },
                refreshFailure = null,
            )
    }

    private fun interrupt(op: Operation) {
        finish(op, interrupted = true)
        op.job?.cancel()
    }

    fun detach(connection: Connection): Boolean {
        closePanel(connection, clearFeedback = true)
        operation?.takeIf { it.connection === connection }?.let(::interrupt)
        connections -= connection
        if (connections.isNotEmpty()) return false
        localScope.cancel()
        return true
    }

    private fun current(op: Operation) = operation === op && op.connection.current()

    private suspend fun requireCurrent(op: Operation) {
        currentCoroutineContext().ensureActive()
        if (!current(op)) throw CancellationException("Instructions request retired")
    }

    private fun replaceDraft(
        draft: InstructionsDraft?,
        state: PersonalInstructionsState = mutable.value,
    ): Deferred<InstructionsCommit>? {
        val journal = draft?.takeIf { it.attempted }
        val needsWrite = journal != null || journalPresent
        if (!needsWrite) {
            mutable.value = state.copy(draft = draft)
            return null
        }
        journalPresent = true
        return store.persist(identity, journal).also { pending ->
            pendingJournal = pending
            mutable.value = state.copy(draft = draft, persistence = InstructionsPersistence.Pending)
            localScope.launch {
                val result =
                    try {
                        pending.await()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                if (pendingJournal === pending) {
                    pendingJournal = null
                    if (result == InstructionsCommit.Committed && journal == null)
                        journalPresent = false
                    mutable.value =
                        mutable.value.copy(
                            persistence =
                                if (result == InstructionsCommit.Committed)
                                    InstructionsPersistence.Durable
                                else InstructionsPersistence.Failed,
                        )
                }
            }
        }
    }

    fun edit(connection: Connection, content: String) {
        val state = mutable.value
        if (!connection.current() || !state.canEdit || content == state.content) return
        val base = state.saved ?: state.draft?.base ?: return
        val next =
            state.copy(
                draftRevision = state.draftRevision + 1,
                saveRejected = false,
                saveConfirmed = false,
            )
        if (state.saved != null && content == base.content && state.read != InstructionsRead.Failed)
            replaceDraft(null, next)
        else if (state.draft?.attempted == true)
            replaceDraft(InstructionsDraft(content, base), next)
        else mutable.value = next.copy(draft = InstructionsDraft(content, base))
    }

    fun discardEdits(connection: Connection, draftRevision: Long): Boolean {
        val state = mutable.value
        if (!connection.current() || state.saveInProgress) return false
        if (state.draft == null || state.read == InstructionsRead.Unavailable) return false
        // The read may settle a journal entry without replacing the user's edit.
        if (state.draftRevision != draftRevision) return false
        replaceDraft(null, state.copy(saveRejected = false))
        return true
    }

    fun refreshFromForeground(connection: Connection) {
        if (connection !in openPanels || !connection.canRefresh()) return
        connection.awaitingForegroundRead = true
        if (mutable.value.saveInProgress) pendingRefreshes += connection else refresh(connection)
    }

    fun open(connection: Connection, restoring: Boolean) {
        if (!connection.current()) return
        val joining = openPanels.any { it !== connection && it.current() }
        openPanels += connection
        val state = mutable.value
        if (restoring || state.busy) {
            if (
                state.request == InstructionsRequest.Reading ||
                    state.request == InstructionsRequest.Refreshing
            ) {
                if (operation?.connection === connection) {
                    operation?.handoffEligible = true
                } else {
                    handoffs += connection
                }
            }
            return
        }
        if (!joining) {
            val cached = if (restored) store.freshConfirmed(identity) else null
            mutable.value =
                state.copy(
                    saved = cached,
                    read = if (cached == null) InstructionsRead.Idle else InstructionsRead.Ready,
                    refreshFailure = null,
                )
        }
        refresh(connection)
    }

    fun closePanel(connection: Connection, clearFeedback: Boolean = false) {
        openPanels -= connection
        connection.awaitingForegroundRead = false
        if (operation?.connection === connection) {
            operation?.handoffEligible = false
        }
        pendingRefreshes.removeAll { it === connection || !it.current() }
        handoffs.removeAll { it === connection || !it.current() }
        if (
            clearFeedback &&
                openPanels.none { it.current() } &&
                mutable.value.refreshFailure != null
        ) {
            mutable.value = mutable.value.copy(refreshFailure = null)
        }
    }

    fun refresh(connection: Connection) {
        val before = mutable.value
        if (!connection.current()) return
        if (before.busy) {
            if (
                before.request == InstructionsRequest.Reading ||
                    before.request == InstructionsRequest.Refreshing
            ) {
                if (operation?.connection === connection) {
                    operation?.handoffEligible = true
                }
                pendingRefreshes += connection
            }
            return
        }
        pendingRefreshes.clear()
        handoffs.clear()
        // A shared post-save read may need to move to another window if this one retires.
        openPanels.filterTo(handoffs) { it !== connection && it.awaitingForegroundRead }
        startRefresh(connection, continuing = null)
    }

    private fun startRefresh(connection: Connection, continuing: PersonalInstructionsState?) {
        val before = continuing ?: mutable.value
        val op = Operation(connection, before)
        operation = op
        val background =
            if (continuing != null && continuing.request == InstructionsRequest.Reading) {
                before.saved != null && store.freshConfirmed(identity) != null
            } else {
                before.saved != null &&
                    (before.read == InstructionsRead.Ready ||
                        before.read == InstructionsRead.RefreshFailed)
            }
        val initialReadStartedAt =
            if (background) null
            else continuing?.initialReadStartedAt ?: markContentReadStart(store.clock)
        mutable.value =
            before.copy(
                request =
                    if (background) InstructionsRequest.Refreshing else InstructionsRequest.Reading,
                read = if (background) InstructionsRead.Ready else before.read,
                refreshFailure = null,
                initialReadStartedAt = initialReadStartedAt,
            )
        val job =
            connection.scope.launch(start = CoroutineStart.LAZY) {
                try {
                    if (!restored) {
                        val local = store.load(identity)
                        requireCurrent(op)
                        restored = true
                        journalPresent = local.draft != null || !local.durable
                        refreshBeforeSave = local.draft?.attempted == true
                        val cached = store.freshConfirmed(identity)
                        mutable.value =
                            mutable.value.copy(
                                saved = cached ?: local.draft?.base,
                                draft = local.draft,
                                request =
                                    if (cached != null) InstructionsRequest.Refreshing
                                    else InstructionsRequest.Reading,
                                read =
                                    if (cached != null || local.draft != null)
                                        InstructionsRead.Ready
                                    else InstructionsRead.Idle,
                                persistence =
                                    if (local.durable) InstructionsPersistence.Durable
                                    else InstructionsPersistence.Failed,
                                saveRejected = refreshBeforeSave,
                                initialReadStartedAt =
                                    initialReadStartedAt.takeIf { cached == null },
                            )
                    }
                    read(op)
                } catch (cancelled: CancellationException) {
                    finish(op, interrupted = true)
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    failRead(op, error)
                } finally {
                    if (operation === op) finish(op, interrupted = !isActive || !current(op))
                }
            }
        op.job = job
        job.invokeOnCompletion { if (operation === op) finish(op, interrupted = true) }
        if (operation === op) job.start()
    }

    private fun rememberConfirmed(saved: PersonalInstructions): PersonalInstructionsState {
        store.rememberConfirmed(identity, saved)
        refreshBeforeSave = false
        return mutable.value.copy(
            saved = saved,
            read = InstructionsRead.Ready,
            refreshFailure = null,
        )
    }

    private fun acceptRead(saved: PersonalInstructions) {
        val next = rememberConfirmed(saved)
        val draft = next.draft
        when {
            draft == null && next.localFailure -> replaceDraft(null, next)
            draft == null -> mutable.value = next
            draft.content == saved.content ->
                replaceDraft(null, next.copy(saveRejected = false, saveConfirmed = false))
            draft.attempted ->
                replaceDraft(draft.copy(attempted = false), next.copy(saveRejected = true))
            else -> mutable.value = next
        }
    }

    fun save(connection: Connection) {
        val before = mutable.value
        if (!connection.current() || !before.canSave) return
        val attempt =
            checkNotNull(before.draft).copy(base = checkNotNull(before.saved), attempted = true)
        pendingRefreshes.clear()
        // Save cancels the active read. A version conflict won't publish another member notice.
        openPanels.filterTo(pendingRefreshes) { it.awaitingForegroundRead }
        handoffs.clear()
        val op = Operation(connection, before)
        val refresh = operation
        operation = op
        refresh?.job?.cancel()
        mutable.value =
            before.copy(
                request = InstructionsRequest.Preparing,
                saveRejected = false,
                saveConfirmed = false,
            )
        // Accept a known-base intent synchronously, before a presentation can retire.
        val durable = if (refreshBeforeSave) null else checkNotNull(replaceDraft(attempt))
        val job =
            connection.scope.launch(start = CoroutineStart.LAZY) {
                try {
                    submit(op, attempt, durable)
                } catch (cancelled: CancellationException) {
                    finish(op, interrupted = true)
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    rejectSave(op, error)
                } finally {
                    if (operation === op) finish(op, interrupted = !isActive || !current(op))
                }
            }
        op.job = job
        job.invokeOnCompletion { if (operation === op) finish(op, interrupted = true) }
        if (operation === op) job.start()
    }

    private suspend fun submit(
        op: Operation,
        initialAttempt: InstructionsDraft,
        initialReceipt: Deferred<InstructionsCommit>?,
    ) {
        var attempt = initialAttempt
        val receipt =
            initialReceipt
                ?: run {
                    // A new Save can refresh a stale base before sending its one conditional write.
                    val latest = op.connection.service.personalInstructions()
                    requireCurrent(op)
                    val confirmed = rememberConfirmed(latest)
                    if (latest.content == attempt.content) {
                        replaceDraft(null, confirmed.copy(saveConfirmed = true))
                        return
                    }
                    attempt = attempt.copy(base = latest)
                    checkNotNull(replaceDraft(attempt, confirmed))
                }
        val result = receipt.await()
        requireCurrent(op)
        if (result != InstructionsCommit.Committed) return
        mutable.value = mutable.value.copy(request = InstructionsRequest.Sending)
        val saved =
            op.connection.service.updatePersonalInstructions(attempt.content, attempt.base.version)
        requireCurrent(op)
        if (saved.content != attempt.content || saved.version == attempt.base.version)
            throw ApiFailure.IncompatibleResponse()
        replaceDraft(null, rememberConfirmed(saved).copy(saveConfirmed = true))
    }

    private fun rejectSave(op: Operation, error: Exception) {
        if (!current(op)) return
        val state = mutable.value
        val status = (error as? ApiFailure.Http)?.status
        val unauthenticated = error.isUnauthenticatedFailure()
        val denied = status == 403 || status == 404
        if (denied || error.isWorkspaceSessionFailure()) pendingRefreshes.clear()
        val next =
            state.copy(
                saved = if (unauthenticated || denied) null else state.saved,
                read =
                    when {
                        denied -> InstructionsRead.Unavailable
                        unauthenticated -> InstructionsRead.Failed
                        else -> state.read
                    },
                refreshFailure = if (unauthenticated || denied) null else state.refreshFailure,
                saveRejected = true,
            )
        if (state.request == InstructionsRequest.Sending) {
            refreshBeforeSave =
                unauthenticated ||
                    denied ||
                    status == null ||
                    status == 408 ||
                    status == 409 ||
                    status >= 500
            replaceDraft(state.draft?.copy(attempted = false), next)
        } else mutable.value = next
        finish(op)
        if (unauthenticated || denied) store.forgetConfirmed(identity)
        report(op.connection, error)
    }

    private suspend fun read(op: Operation) {
        requireCurrent(op)
        suspend fun attempt(remainingRetries: Int): Exception? =
            try {
                if (pendingRefreshes.isNotEmpty()) {
                    for (queued in pendingRefreshes) {
                        if (queued !== op.connection && queued.current()) handoffs += queued
                    }
                    pendingRefreshes.clear()
                }
                val saved = op.connection.service.personalInstructions()
                requireCurrent(op)
                acceptRead(saved)
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                requireCurrent(op)
                if (remainingRetries == 0) pendingRefreshes.clear()
                error
            }
        val error = retryBoundedReadWithRemaining(canRead = { current(op) }, attempt = ::attempt)
        if (error != null) failRead(op, error)
    }

    private fun failRead(op: Operation, error: Exception) {
        if (!current(op)) return
        val status = (error as? ApiFailure.Http)?.status
        val unauthenticated = error.isUnauthenticatedFailure()
        val denied = status == 403 || status == 404
        val sessionFailure = error.isWorkspaceSessionFailure()
        if (sessionFailure || denied) {
            pendingRefreshes.clear()
            handoffs.clear()
        } else if (queuedRefresh() != null) {
            finish(op)
            return
        }
        val state = mutable.value
        val saved = if (unauthenticated || denied) null else state.saved
        val read =
            when {
                denied || state.read == InstructionsRead.Unavailable -> InstructionsRead.Unavailable
                unauthenticated -> InstructionsRead.Failed
                saved != null &&
                    (state.request == InstructionsRequest.Refreshing ||
                        state.draft?.attempted == true ||
                        store.freshConfirmed(identity) != null) -> InstructionsRead.RefreshFailed
                else -> InstructionsRead.Failed
            }
        val hasOpenPanel = openPanels.any { it.current() }
        mutable.value =
            state.copy(
                saved = saved,
                read = read,
                refreshFailure =
                    if (read == InstructionsRead.RefreshFailed && hasOpenPanel)
                        nextPaneFeedbackOrder()
                    else null,
            )
        finish(op)
        if (unauthenticated || denied) store.forgetConfirmed(identity)
        report(op.connection, error)
    }

    private fun report(connection: Connection, error: Exception) {
        if (error.isWorkspaceSessionFailure()) connection.onFailure(error)
    }

    private fun queuedRefresh() = pendingRefreshes.firstOrNull(Connection::canRefresh)

    private fun finish(op: Operation, interrupted: Boolean = false) {
        if (operation !== op) return
        val state = mutable.value
        val reading =
            state.request == InstructionsRequest.Reading ||
                state.request == InstructionsRequest.Refreshing
        val queued =
            queuedRefresh()
                ?: handoffs.takeIf { reading && interrupted }?.firstOrNull(Connection::canRefresh)
        val carryHandoffs =
            if (reading && queued != null) {
                buildList {
                    if (op.handoffEligible && op.connection !== queued && op.connection.current()) {
                        add(op.connection)
                    }
                    for (candidate in pendingRefreshes) {
                        if (candidate !== queued && candidate.current()) add(candidate)
                    }
                    for (candidate in handoffs) {
                        if (candidate !== queued && candidate.current()) add(candidate)
                    }
                }
            } else emptyList()
        pendingRefreshes.clear()
        handoffs.clear()
        operation = null
        if (reading && queued != null) {
            handoffs.addAll(carryHandoffs)
            startRefresh(queued, continuing = state)
            return
        }
        if (queued == null) openPanels.forEach { it.awaitingForegroundRead = false }
        val interruptedRead = interrupted && reading && state.read != InstructionsRead.Unavailable
        val next =
            state.copy(
                request = InstructionsRequest.None,
                initialReadStartedAt = null,
                read = if (interruptedRead) InstructionsRead.Failed else state.read,
                refreshFailure = if (interruptedRead) null else state.refreshFailure,
            )
        when {
            state.request == InstructionsRequest.Preparing && !state.saveConfirmed ->
                replaceDraft(op.before.draft, next)
            interrupted && state.request == InstructionsRequest.Sending -> {
                refreshBeforeSave = true
                mutable.value = next.copy(saveRejected = true)
            }
            else -> mutable.value = next
        }
        if (queued != null) refreshFromForeground(queued)
    }
}
