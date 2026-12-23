package ai.okou.android.workflows

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.retryBoundedRead
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@Serializable
data class ComposerWorkflowSnapshot(
    val workflows: List<ComposerWorkflow>,
    val recent: List<String>,
) {
    // Derived from the confirmed commands. Keep server order for multi-command sends.
    private val byName by lazy { workflows.associateBy { it.name } }

    internal val byId by lazy { workflows.associateBy { it.id } }

    fun matches(command: ComposerWorkflow) = byName[command.name]?.id == command.id

    internal fun commandFor(id: String) = byId[id]

    internal fun covers(names: Set<String>) = byName.keys.containsAll(names)

    internal fun idsFor(names: Set<String>) =
        byName.values.mapNotNull { if (it.name in names) it.id else null }

    // A visible query keeps its labels and recent order. Refresh only names or IDs it showed.
    fun refreshTargets(current: ComposerWorkflowSnapshot): ComposerWorkflowSnapshot {
        if (workflows === current.workflows || workflows.all(current::matches)) return this
        val updated =
            current.workflows.mapNotNull { command ->
                val shown = byId[command.id]
                when {
                    shown?.name == command.name -> shown
                    shown != null || command.name in byName -> command
                    else -> null
                }
            }
        return copy(workflows = updated)
    }
}

data class WorkflowDirectoryState(
    val snapshot: ComposerWorkflowSnapshot? = null,
    val failed: Boolean = false,
    // A stopped collector can miss the denial and see only a subsequent successful read.
    val accessGeneration: Long = 0,
) {
    internal fun commandFor(detail: WorkflowDetail): ComposerWorkflow? {
        // A direct link can load its detail before either list has ever been read.
        if (snapshot != null) return snapshot.commandFor(detail.id)
        return if (detail.shadowedBy == null) detail.toCommand() else null
    }
}

/** Workspace command choices and recent IDs. Management fields stay in WorkflowModel. */
class WorkflowRepository(
    private val service: ComposerWorkflowService,
    private val file: File?,
    private val scope: CoroutineScope,
    private val authorized: () -> Boolean,
    private val report: (Exception) -> Unit,
    private val onAccessDenied: () -> Unit = {},
    private val onCommandsReceived: (Map<String, ComposerWorkflow>) -> Unit = {},
) {
    private val mutable = MutableStateFlow(WorkflowDirectoryState())
    val state = mutable.asStateFlow()
    private val cacheUpdates = Mutex()
    private val recentUpdates = Mutex()
    private val suggestionVisits = mutableMapOf<Job, String?>()
    private var commandRead: Job? = null
    private var commandReadForSend = false
    private var pendingCommands: WorkflowRangeAttempt? = null
    private var commandRefreshPending = false
    private var commandIdsInvalidated = false
    private var sequence = 0L
    private var commandSequence = 0L
    internal val catalogRead = WorkflowRangeRead()

    private var recentRead: Job? = null
    private var hydrated = false
    private var confirmedRecent = emptyList<String>()
    private val recentGeneration = AtomicLong(0L)

    // Order overlapping reads by dispatch, including command lookups after an accepted send.
    internal fun nextSequence() = ++sequence

    internal fun commandsAfter(start: Long) =
        state.value.snapshot?.takeIf { commandSequence > start }

    // A successful full read satisfies any pending command lookup, including its waiters.
    internal fun replaceCatalog(
        rows: List<WorkflowCatalogItem>,
        changes: WorkflowDirectoryChanges,
    ) {
        val commands = rows.mapNotNull { if (it.canUse) it.command else null }
        commandIdsInvalidated = false
        publish(changes.commands(commands, ::cachedCommand))
        commandRead?.cancel()
    }

    private fun cachedCommand(id: String) = state.value.snapshot?.commandFor(id)

    internal fun confirm(
        item: WorkflowCatalogItem,
        sequence: Long,
        cached: (String) -> ComposerWorkflow?,
    ): WorkflowDirectoryChanges {
        catalogRead.pending?.confirm(item, sequence)
        pendingCommands?.confirm(item, sequence)
        val changes = WorkflowDirectoryChanges().apply { confirm(item) }
        state.value.snapshot?.let { publish(changes.commands(it.workflows, cached)) }
        return changes
    }

    internal fun remove(id: String) {
        catalogRead.pending?.changes?.deny(id)
        pendingCommands?.changes?.deny(id)
        val previous = state.value.snapshot ?: return
        publish(previous.workflows.filterNot { it.id == id })
    }

    internal fun denyAccess() {
        clear()
        onAccessDenied()
    }

    internal fun clear() {
        commandRead?.cancel()
        recentRead?.cancel()
        val _ = recentGeneration.incrementAndGet()
        hydrated = true
        mutable.value =
            WorkflowDirectoryState(
                failed = true,
                accessGeneration = state.value.accessGeneration + 1,
            )
        confirmedRecent = emptyList()
        persist()
    }

    private fun publish(commands: List<ComposerWorkflow>): ComposerWorkflowSnapshot {
        val current = state.value
        val snapshot = ComposerWorkflowSnapshot(commands, current.snapshot?.recent.orEmpty())
        mutable.value = current.copy(snapshot = snapshot, failed = false)
        if (current.snapshot != snapshot) persist()
        return snapshot
    }

    private suspend fun readCommands(): Exception? {
        val attempt = WorkflowRangeAttempt(nextSequence())
        commandRefreshPending = false
        pendingCommands = attempt
        val commands =
            try {
                service.composerWorkflows()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (authorized()) reportSessionFailure(error)
                return error
            } finally {
                if (pendingCommands === attempt) pendingCommands = null
            }
        currentCoroutineContext().ensureActive()
        if (!commandRefreshPending && authorized()) {
            commandSequence = attempt.sequence
            commandIdsInvalidated = attempt.invalidated
            val workflows = attempt.changes.commands(commands, ::cachedCommand)
            onCommandsReceived(publish(workflows).byId)
        }
        return null
    }

    private fun canReadRecent(): Boolean {
        val current = state.value
        return authorized() && !current.failed && !current.snapshot?.workflows.isNullOrEmpty()
    }

    suspend fun showSuggestions(threadId: String?) {
        val visit = currentCoroutineContext().job
        suggestionVisits[visit] = threadId
        try {
            refresh()
            awaitCancellation()
        } finally {
            suggestionVisits.remove(visit)
        }
    }

    internal fun invalidateCommands() {
        // A private command can take over a cached name while the picker is closed.
        commandIdsInvalidated = true
        // A picker can reopen before a read from its previous visit finishes.
        pendingCommands?.let {
            it.invalidated = true
            // An accepted send still needs the IDs after the picker has closed.
            if (commandReadForSend) commandRefreshPending = true
        }
        catalogRead.pending?.invalidated = true
    }

    internal fun refreshSuggestions(threads: Set<String>, resync: Boolean) {
        if (suggestionVisits.values.any { resync || it in threads }) refreshCatalog()
    }

    fun refresh() {
        val pendingCatalog = refreshCatalog() ?: return
        if (recentRead?.isActive == true) return
        recentRead = scope.launch {
            pendingCatalog.join()
            // A management read can supply the commands before the first disk restore.
            hydrate()
            val generation = recentUpdates.withLock {
                if (!canReadRecent()) return@launch
                recentGeneration.get()
            }
            val recent =
                try {
                    readWithBoundedRetry({
                        canReadRecent() && recentGeneration.get() == generation
                    }) {
                        service.recentComposerWorkflows()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    reportSessionFailure(error)
                    return@launch
                }
            recentUpdates.withLock {
                if (!canReadRecent() || recentGeneration.get() != generation) return@withLock
                updateRecent(recent, confirmed = true)
            }
        }
    }

    private fun refreshCatalog(forSend: Boolean = false): Job? {
        if (!authorized()) return null
        val pending = commandRead
        if (pending?.isActive == true) {
            // Keep accepted sends waiting on this job. Only new demand needs a trailing read.
            if (forSend) commandReadForSend = true
            if (pendingCommands?.invalidated == true) commandRefreshPending = true
            return pending
        }
        commandReadForSend = forSend
        mutable.value = mutable.value.copy(failed = false)
        return scope
            .launch {
                hydrate()
                // A signal during the final attempt still needs a fresh read if that attempt fails.
                do {
                    // A current directory result satisfies this lookup. If search closes or
                    // fails instead, the composer still needs its own answer.
                    catalogRead.job?.join()
                    val failure = retryBoundedRead(authorized, ::readCommands)
                    currentCoroutineContext().ensureActive()
                    if (!authorized()) return@launch
                    if (failure is ApiFailure.Http && failure.status in setOf(403, 404)) {
                        denyAccess()
                        return@launch
                    }
                    if (
                        failure != null &&
                            (!commandRefreshPending || failure.isWorkspaceSessionFailure())
                    ) {
                        mutable.value = mutable.value.copy(failed = true)
                        return@launch
                    }
                } while (commandRefreshPending)
            }
            .also { commandRead = it }
    }

    fun recordUse(commands: Set<String>) {
        if (!authorized() || commands.isEmpty()) return
        // A denial retires sends waiting for either a previous write or the command lookup.
        val access = state.value.accessGeneration
        // Search may already be superseding a composer read. Later visits need not delay this send.
        val search = catalogRead.job
        val catalogAtSend = catalogRead.receipt
        val commandsAtSend = commandSequence
        fun canRecord() = authorized() && state.value.accessGeneration == access

        scope.launch {
            hydrate()
            recentUpdates.withLock {
                search?.join()
                if (!canRecord()) return@withLock
                // Either list may have settled the names while waiting for search or a prior send.
                val refreshed =
                    catalogRead.receipt !== catalogAtSend || commandSequence != commandsAtSend
                val missing = !refreshed && state.value.snapshot?.covers(commands) != true
                if (commandIdsInvalidated || missing || commandRead?.isActive == true)
                    refreshCatalog(forSend = true)?.join()
                if (!canRecord() || commandIdsInvalidated) return@withLock
                val snapshot = mutable.value.snapshot ?: return@withLock
                val ids = snapshot.idsFor(commands)
                if (ids.isEmpty()) return@withLock
                // Recording returns the full order, superseding even a read still awaiting IDs.
                recentRead?.cancel()
                val generation = recentGeneration.incrementAndGet()
                val recent =
                    try {
                        service.recordComposerWorkflowUse(ids)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        reportSessionFailure(error)
                        if (generation == recentGeneration.get())
                            updateRecent((ids + snapshot.recent).distinct(), confirmed = false)
                        return@withLock
                    }
                if (generation == recentGeneration.get()) updateRecent(recent, confirmed = true)
            }
        }
    }

    // Keep a local promotion after an accepted send, and cache only the server's ordering.
    private fun updateRecent(recent: List<String>, confirmed: Boolean) {
        val state = mutable.value
        val snapshot = state.snapshot ?: return
        if (!authorized()) return
        mutable.value = state.copy(snapshot = snapshot.copy(recent = recent))
        if (confirmed && confirmedRecent != recent) {
            confirmedRecent = recent
            persist()
        }
    }

    private fun reportSessionFailure(error: Exception) {
        if (error.isWorkspaceSessionFailure()) report(error)
    }

    internal suspend fun hydrate() {
        // Once restored, callers must not queue behind a pending cache write.
        if (!hydrated && file != null) restore(file)
    }

    private suspend fun restore(file: File) = cacheUpdates.withLock {
        if (hydrated || !authorized()) return@withLock
        val saved =
            withContext(cacheIo) {
                try {
                    Json.decodeFromString<ComposerWorkflowSnapshot>(
                        AtomicFile(file).readFully().decodeToString(),
                    )
                } catch (_: IOException) {
                    null
                } catch (_: SerializationException) {
                    null
                }
            }
        if (!hydrated && authorized() && saved != null) {
            confirmedRecent = saved.recent
            val current = state.value
            val restored = current.snapshot?.copy(recent = saved.recent) ?: saved
            mutable.value = current.copy(snapshot = restored)
        }
        hydrated = true
    }

    private fun persist() {
        if (file == null) return
        scope.launch {
            hydrate()
            cacheUpdates.withLock {
                if (authorized()) save(state.value.snapshot?.copy(recent = confirmedRecent))
            }
        }
    }

    private suspend fun save(snapshot: ComposerWorkflowSnapshot?) {
        if (file == null) return
        withContext(cacheIo) {
            val atomic = AtomicFile(file)
            if (snapshot == null) {
                atomic.delete()
                return@withContext
            }
            try {
                val output = atomic.startWrite()
                try {
                    output.write(Json.encodeToString(snapshot).encodeToByteArray())
                    atomic.finishWrite(output)
                } catch (error: IOException) {
                    atomic.failWrite(output)
                    throw error
                }
            } catch (_: IOException) {
                // A confirmed response remains usable in memory when the cache cannot be written.
            }
        }
    }

    private companion object {
        // Replacement sessions with the same scope can reopen the same atomic file.
        val cacheIo = Dispatchers.IO.limitedParallelism(1)
    }
}
