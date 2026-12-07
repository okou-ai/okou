package ai.okou.android.instructions

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.PersonalInstructions
import ai.okou.android.api.retryBoundedRead
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.workspaceStorageKey
import ai.okou.android.markContentReadStart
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
import kotlinx.coroutines.launch

/** One main-thread transaction owner per attached origin/user/workspace, shared by Activities. */
internal class PersonalInstructionsOwner(
    private val store: PersonalInstructionsDraftStore,
    initialIdentity: WorkspaceIdentity,
) {
    class Connection(
        val identity: WorkspaceIdentity,
        val service: PersonalInstructionsService,
        val scope: CoroutineScope,
        val authorized: () -> Boolean,
        val onFailure: (Exception) -> Unit,
    ) {
        var retired = false
            private set

        fun current() = !retired && authorized()

        fun retire() {
            retired = true
        }
    }

    private class Operation(val connection: Connection, val before: PersonalInstructionsState) {
        var job: Job? = null
    }

    private val mutable = MutableStateFlow(PersonalInstructionsState())
    val uiState = mutable.asStateFlow()
    private val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val connections = mutableSetOf<Connection>()
    private val openPanels = mutableSetOf<Connection>()
    private var identity = initialIdentity
    private var savedIdentity: WorkspaceIdentity? = null
    private var operation: Operation? = null
    private var restored = false
    private var journalPresent = false
    private var pendingJournal: Deferred<InstructionsCommit>? = null
    private var started = false
    private var refreshBeforeSave = false

    fun attach(connection: Connection) {
        identity = connection.identity
        operation
            ?.takeIf { !it.connection.identity.sameConfirmedScope(connection.identity) }
            ?.let {
                finish(it, interrupted = true)
                it.job?.cancel()
            }
        if (savedIdentity?.sameConfirmedScope(connection.identity) == false) {
            store.forgetConfirmed(connection.identity)
            evictConfirmed()
        }
        connections += connection
    }

    fun evictConfirmed() {
        savedIdentity = null
        val state = mutable.value
        if (
            state.saved == null &&
                state.refreshFailure == null &&
                state.read != InstructionsRead.Ready &&
                state.read != InstructionsRead.RefreshFailed
        ) {
            return
        }
        val refreshing = state.request == InstructionsRequest.Refreshing
        val hasOpenPanel = openPanels.any { it.current() }
        mutable.value =
            state.copy(
                saved = null,
                request = if (refreshing) InstructionsRequest.Reading else state.request,
                read =
                    when {
                        state.read == InstructionsRead.Unavailable -> InstructionsRead.Unavailable
                        refreshing || state.request == InstructionsRequest.Reading ->
                            InstructionsRead.Idle
                        hasOpenPanel -> InstructionsRead.Failed
                        else -> InstructionsRead.Idle
                    },
                refreshFailure = null,
                initialReadStartedAt =
                    if (refreshing) state.initialReadStartedAt ?: markContentReadStart()
                    else state.initialReadStartedAt,
            )
    }

    fun detach(connection: Connection): Boolean {
        closePanel(connection, clearFeedback = true)
        operation
            ?.takeIf { it.connection === connection }
            ?.let {
                finish(it, interrupted = true)
                it.job?.cancel()
            }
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
        if (state.draft == null) return true
        // The read may settle a journal entry without replacing the user's edit.
        if (state.draftRevision != draftRevision) return false
        replaceDraft(null, state.copy(saveRejected = false))
        return true
    }

    fun refreshFromForeground(connection: Connection) {
        if (started) refresh(connection)
    }

    fun open(connection: Connection, restoring: Boolean) {
        if (!connection.current()) return
        val joining = openPanels.any { it !== connection && it.current() }
        openPanels += connection
        val state = mutable.value
        if (restoring || state.busy) return
        if (!joining && state.draft == null) {
            val cached = if (restored) store.freshConfirmed(connection.identity) else null
            savedIdentity = connection.identity.takeIf { cached != null }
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
        if (!connection.current() || before.busy) return
        started = true
        val op = Operation(connection, before)
        operation = op
        val background =
            before.saved != null &&
                (before.read == InstructionsRead.Ready ||
                    before.read == InstructionsRead.RefreshFailed)
        val initialReadStartedAt = if (background) null else markContentReadStart()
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
                        val local = store.load(connection.identity)
                        requireCurrent(op)
                        restored = true
                        journalPresent = local.draft != null || !local.durable
                        refreshBeforeSave = local.draft?.attempted == true
                        val cached = store.freshConfirmed(connection.identity)
                        savedIdentity = connection.identity.takeIf { cached != null }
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
                    if (operation === op) finish(op)
                }
            }
        op.job = job
        job.start()
    }

    private fun rememberConfirmed(
        confirmedIdentity: WorkspaceIdentity,
        saved: PersonalInstructions,
    ): PersonalInstructionsState {
        identity = confirmedIdentity
        savedIdentity = confirmedIdentity
        store.rememberConfirmed(confirmedIdentity, saved)
        refreshBeforeSave = false
        return mutable.value.copy(
            saved = saved,
            read = InstructionsRead.Ready,
            refreshFailure = null,
        )
    }

    private fun acceptRead(confirmedIdentity: WorkspaceIdentity, saved: PersonalInstructions) {
        val next = rememberConfirmed(confirmedIdentity, saved)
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
                    finish(op)
                }
            }
        op.job = job
        job.start()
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
                    val confirmed = rememberConfirmed(op.connection.identity, latest)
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
        replaceDraft(
            null,
            rememberConfirmed(op.connection.identity, saved).copy(saveConfirmed = true),
        )
    }

    private fun rejectSave(op: Operation, error: Exception) {
        if (!current(op)) return
        val state = mutable.value
        val status = (error as? ApiFailure.Http)?.status
        val unauthenticated = error is ApiFailure.Unauthenticated || status == 401
        val denied = status == 403 || status == 404
        if (unauthenticated || denied) store.forgetConfirmed(op.connection.identity)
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
        report(op.connection, error)
    }

    private suspend fun read(op: Operation) {
        requireCurrent(op)
        suspend fun attempt(): Exception? =
            try {
                val saved = op.connection.service.personalInstructions()
                requireCurrent(op)
                acceptRead(op.connection.identity, saved)
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                error
            }
        val error = retryBoundedRead({ current(op) }, ::attempt)
        if (error != null) failRead(op, error)
    }

    private fun failRead(op: Operation, error: Exception) {
        if (!current(op)) return
        val state = mutable.value
        val status = (error as? ApiFailure.Http)?.status
        val unauthenticated = error is ApiFailure.Unauthenticated || status == 401
        val denied = status == 403 || status == 404
        if (unauthenticated || denied) store.forgetConfirmed(op.connection.identity)
        val saved = if (unauthenticated || denied) null else state.saved
        val read =
            when {
                denied || state.read == InstructionsRead.Unavailable -> InstructionsRead.Unavailable
                unauthenticated -> InstructionsRead.Failed
                saved != null &&
                    (state.request == InstructionsRequest.Refreshing ||
                        state.draft?.attempted == true ||
                        store.freshConfirmed(op.connection.identity) != null) ->
                    InstructionsRead.RefreshFailed
                else -> InstructionsRead.Failed
            }
        val hasOpenPanel = openPanels.any { it.current() }
        mutable.value =
            state.copy(
                saved = saved,
                read = read,
                refreshFailure =
                    if (read == InstructionsRead.RefreshFailed && hasOpenPanel) Any() else null,
            )
        finish(op)
        report(op.connection, error)
    }

    private fun report(connection: Connection, error: Exception) {
        if (
            error is ApiFailure.Unauthenticated ||
                error is ApiFailure.UpdateRequired ||
                error is ApiFailure.Http && error.status == 401
        )
            connection.onFailure(error)
    }

    private fun finish(op: Operation, interrupted: Boolean = false) {
        if (operation !== op) return
        val state = mutable.value
        val reading =
            state.request == InstructionsRequest.Reading ||
                state.request == InstructionsRequest.Refreshing
        operation = null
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
    }
}

private fun WorkspaceIdentity.sameConfirmedScope(other: WorkspaceIdentity): Boolean =
    workspaceStorageKey() == other.workspaceStorageKey() &&
        sessionId == other.sessionId &&
        authorizationScope == other.authorizationScope
