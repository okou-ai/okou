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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    fun matches(command: ComposerWorkflow) = byName[command.name]?.id == command.id

    internal fun commandFor(id: String) = byName.values.firstOrNull { it.id == id }

    internal fun covers(names: Set<String>) = byName.keys.containsAll(names)

    internal fun idsFor(names: Set<String>) =
        byName.values.mapNotNull { if (it.name in names) it.id else null }

    internal fun reassigns(previous: ComposerWorkflowSnapshot): Boolean =
        workflows !== previous.workflows &&
            previous.workflows.any { old -> byName[old.name]?.let { it.id != old.id } == true }
}

data class WorkflowDirectoryState(
    val snapshot: ComposerWorkflowSnapshot? = null,
    val failed: Boolean = false,
    // A stopped collector can miss the denial and see only a subsequent successful read.
    val accessGeneration: Long = 0,
    internal val catalog: List<WorkflowCatalogItem>? = null,
) {
    fun canRetain(previous: WorkflowDirectoryState): Boolean =
        accessGeneration == previous.accessGeneration &&
            snapshot != null &&
            previous.snapshot != null &&
            !snapshot.reassigns(previous.snapshot)

    internal fun commandFor(detail: WorkflowDetail): ComposerWorkflow? {
        // A direct link can load its detail before either list has ever been read.
        if (snapshot != null) return snapshot.commandFor(detail.id)
        return if (detail.shadowedBy == null) detail.toCommand() else null
    }
}

/** One directory per authorized workspace. Only command fields and confirmed recents reach disk. */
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
    private var commandRead: Job? = null
    private var pendingCommands: WorkflowRangeAttempt? = null
    private var sequence = 0L
    private var commandSequence = 0L
    internal val catalogRead = WorkflowRangeRead()
    internal val catalog
        get() = state.value.catalog

    private var recentRead: Job? = null
    private var hydrated = false
    private var confirmedRecent = emptyList<String>()
    private val recentGeneration = AtomicLong(0L)

    // Order overlapping reads by dispatch, including command lookups after an accepted send.
    internal fun nextSequence() = ++sequence

    internal fun commandsAfter(start: Long) =
        state.value.snapshot?.takeIf { commandSequence > start }

    internal fun catalogOnEntry(): List<WorkflowCatalogItem>? {
        if (!catalogRead.isFresh && catalog != null) {
            // The management range expires independently of the persisted commands.
            mutable.value = state.value.copy(catalog = null)
        }
        return catalog
    }

    // A management read covers the entire visible workspace, including shadowed rows.
    // A command read cannot supply visibility, ownership or evidence of a deletion.
    internal fun replaceCatalog(
        directory: List<WorkflowCatalogItem>,
        updates: Map<String, WorkflowDirectoryUpdate?>,
    ): List<WorkflowCatalogItem> {
        val rows =
            updates.entries.fold(directory) { current, (id, update) ->
                current.updated(id, update)
            }
        val ids = rows.mapTo(mutableSetOf()) { it.id }
        val removed = state.value.snapshot?.workflows?.any { it.id !in ids } == true
        publish(rows, rows.commands(), removed)
        commandRead?.cancel()
        return rows
    }

    internal fun update(id: String, update: WorkflowDirectoryUpdate?, fromSequence: Long) {
        // A single detail can correct a pending command list, but cannot satisfy its waiters.
        if (update?.includesMetadata != false) pendingCommands?.record(id, update, fromSequence)
        val previous = state.value.snapshot?.workflows ?: return
        val rows = catalog?.updated(id, update)
        // A command refresh can discover IDs whose management fields have not arrived yet.
        val commands = previous.updatedCommands(id, update)
        // A detail can retire a command without supplying the replacement's full command.
        val removed = update == null || (update.item.shadowedBy != null && commands != previous)
        publish(rows, commands, removed)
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

    private fun publish(
        rows: List<WorkflowCatalogItem>?,
        commands: List<ComposerWorkflow>,
        removed: Boolean,
    ) {
        val current = state.value
        val snapshot = ComposerWorkflowSnapshot(commands, current.snapshot?.recent.orEmpty())
        mutable.value =
            WorkflowDirectoryState(
                snapshot = snapshot,
                catalog = rows,
                accessGeneration = current.accessGeneration + if (removed) 1 else 0,
            )
        if (current.snapshot != snapshot) persist()
    }

    private suspend fun readCommands(): List<ComposerWorkflow> {
        val attempt = WorkflowRangeAttempt(nextSequence())
        pendingCommands = attempt
        try {
            val commands = service.composerWorkflows()
            currentCoroutineContext().ensureActive()
            commandSequence = attempt.sequence
            return attempt.updates.entries.fold(commands) { current, (id, update) ->
                current.updatedCommands(id, update)
            }
        } finally {
            if (pendingCommands === attempt) pendingCommands = null
        }
    }

    private fun receiveCommands(commands: List<ComposerWorkflow>) {
        // Keep confirmed rows by ID. A new command cannot inherit a namesake's permissions.
        val byId = commands.associateBy { it.id }
        val rows =
            catalog
                ?.mapNotNull { row ->
                    val command = byId[row.id]
                    if (command != null)
                        return@mapNotNull row.copy(command = command, shadowedBy = null)
                    val owner = row.shadowedBy?.let { byId[it.id] } ?: return@mapNotNull null
                    if (owner.name != row.name) return@mapNotNull null
                    row.copy(shadowedBy = WorkflowShadow(owner.id, owner.name, owner.displayName))
                }
                ?.takeIf { it.isNotEmpty() || commands.isEmpty() }
        publish(rows, commands, removed = false)
        onCommandsReceived(byId)
    }

    private fun canReadRecent(): Boolean {
        val current = state.value
        return authorized() && !current.failed && !current.snapshot?.workflows.isNullOrEmpty()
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

    private fun refreshCatalog(): Job? {
        if (!authorized()) return null
        val pending = commandRead
        if (pending?.isActive == true) return pending
        mutable.value = mutable.value.copy(failed = false)
        return scope
            .launch {
                hydrate()
                // A successful directory read publishes commands and cancels this job. If the
                // directory closes or fails instead, the composer still needs its own answer.
                catalogRead.job?.join()
                val failure =
                    retryBoundedRead(authorized) {
                        val workflows =
                            try {
                                readCommands()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                reportSessionFailure(error)
                                return@retryBoundedRead error
                            }
                        if (authorized()) receiveCommands(workflows)
                        null
                    }
                if (failure == null || !authorized()) return@launch
                currentCoroutineContext().ensureActive()
                if (failure is ApiFailure.Http && failure.status in setOf(403, 404)) {
                    denyAccess()
                } else {
                    mutable.value = mutable.value.copy(failed = true)
                }
            }
            .also { commandRead = it }
    }

    fun recordUse(commands: Set<String>) {
        if (!authorized() || commands.isEmpty()) return
        scope.launch {
            hydrate()
            recentUpdates.withLock {
                // Missing IDs need the same handoff as a query if a search closes mid-read.
                val pending = commandRead?.takeIf { it.isActive }
                when {
                    pending != null -> pending.join()
                    mutable.value.snapshot?.covers(commands) != true -> refreshCatalog()?.join()
                    else -> catalogRead.job?.join()
                }
                val snapshot = mutable.value.snapshot ?: return@withLock
                val ids = snapshot.idsFor(commands)
                if (!authorized() || ids.isEmpty()) return@withLock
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

private fun List<WorkflowCatalogItem>.updated(
    id: String,
    update: WorkflowDirectoryUpdate?,
): List<WorkflowCatalogItem> {
    if (update == null) return filterNot { it.id == id }
    val rows = mapNotNullTo(mutableListOf(), update::applyTo)
    if (update.includesMetadata && rows.none { it.id == id }) rows.add(update.item)
    return rows
}

// The disk snapshot knows just the winning command, without management metadata.
private fun List<ComposerWorkflow>.updatedCommands(
    id: String,
    update: WorkflowDirectoryUpdate?,
): List<ComposerWorkflow> {
    if (update == null) return filterNot { it.id == id }
    if (!update.includesMetadata) return this
    val item = update.item
    // A rename can match two distinct rows, one by ID and another by the new name.
    val commands =
        mapNotNullTo(mutableListOf()) { previous ->
            when {
                previous.id == id -> item.command.takeIf { item.canUse }
                previous.name != item.name || previous.id == item.shadowedBy?.id -> previous
                else -> null
            }
        }
    if (item.canUse && commands.none { it.id == id }) commands.add(item.command)
    return commands
}

private fun List<WorkflowCatalogItem>.commands() = mapNotNull {
    if (it.canUse) it.command else null
}
