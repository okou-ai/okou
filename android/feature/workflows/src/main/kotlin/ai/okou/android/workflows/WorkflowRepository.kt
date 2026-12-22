package ai.okou.android.workflows

import ai.okou.android.api.ApiFailure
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
)

data class WorkflowDirectoryState(
    val snapshot: ComposerWorkflowSnapshot? = null,
    val failed: Boolean = false,
    // A stopped collector can miss the denial and see only a subsequent successful read.
    val accessGeneration: Long = 0,
    internal val catalog: List<WorkflowCatalogItem>? = null,
)

/** One directory per authorized workspace. Only command fields and confirmed recents reach disk. */
class WorkflowRepository(
    private val service: ComposerWorkflowService,
    private val file: File?,
    private val scope: CoroutineScope,
    private val authorized: () -> Boolean,
    private val report: (Exception) -> Unit,
    private val onAccessDenied: () -> Unit = {},
) {
    private val mutable = MutableStateFlow(WorkflowDirectoryState())
    val state = mutable.asStateFlow()
    private val cacheUpdates = Mutex()
    private val recentUpdates = Mutex()
    private var commandRead: Job? = null
    internal val catalogRead = WorkflowRangeRead()
    internal val catalog
        get() = state.value.catalog

    private var recentRead: Job? = null
    private var hydrated = false
    private var confirmedRecent = emptyList<String>()
    private val recentGeneration = AtomicLong(0L)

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
            if (updates.isEmpty()) directory
            else
                directory.mapNotNull { row ->
                    if (row.id in updates) updates[row.id]?.applyTo(row) else row
                }
        val ids = rows.mapTo(mutableSetOf()) { it.id }
        val removed = state.value.snapshot?.workflows?.any { it.id !in ids } == true
        publish(rows, rows.commands(), removed)
        commandRead?.cancel()
        return rows
    }

    internal fun update(id: String, update: WorkflowDirectoryUpdate?) {
        val rows = catalog?.mapNotNull { if (it.id == id) update?.applyTo(it) else it }
        val commands =
            rows?.commands()
                ?: state.value.snapshot?.workflows?.mapNotNull {
                    if (it.id == id) update?.applyTo(it) else it
                }
        if (commands == null) {
            // A single detail cannot seed a complete list. Restart only an outstanding cold read.
            if (commandRead?.isActive == true) {
                commandRead?.cancel()
                val _ = refreshCatalog()
            }
            return
        }
        val changed = update == null || commands != state.value.snapshot?.workflows
        publish(rows, commands, removed = update == null)
        if (changed) commandRead?.cancel()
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

    private fun receiveCommands(commands: List<ComposerWorkflow>) {
        // Retain management metadata only when the server still offers the same commands.
        // Never infer the new owner or visibility of a same-name replacement.
        val rows = catalog?.let { current ->
            val byId = commands.associateBy { it.id }
            if (current.count { it.canUse } != byId.size) return@let null
            current.map { row ->
                if (row.canUse) {
                    row.copy(command = byId[row.id] ?: return@let null)
                } else {
                    val shadow = checkNotNull(row.shadowedBy)
                    val owner = byId[shadow.id] ?: return@let null
                    row.copy(shadowedBy = WorkflowShadow(owner.id, owner.name, owner.displayName))
                }
            }
        }
        publish(rows, commands, removed = false)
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
                // A successful directory read publishes commands and cancels this job. If the
                // directory closes or fails instead, the composer still needs its own answer.
                catalogRead.job?.join()
                hydrate()
                val failure =
                    retryBoundedRead(authorized) {
                        val workflows =
                            try {
                                service.composerWorkflows()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                reportSessionFailure(error)
                                return@retryBoundedRead error
                            }
                        currentCoroutineContext().ensureActive()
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
                val pending = commandRead?.takeIf { it.isActive } ?: catalogRead.job
                if (pending != null) pending.join()
                else if (
                    mutable.value.snapshot?.workflows.orEmpty().count { it.name in commands } <
                        commands.size
                )
                    refreshCatalog()?.join()
                val snapshot = mutable.value.snapshot ?: return@withLock
                val ids = snapshot.workflows.filter { it.name in commands }.map { it.id }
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

private fun List<WorkflowCatalogItem>.commands() = mapNotNull {
    if (it.canUse) it.command else null
}
