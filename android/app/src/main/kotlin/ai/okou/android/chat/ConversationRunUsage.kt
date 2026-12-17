package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ApiHeaders.CHAT_THREAD_USAGE_RUN_LIMIT
import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.api.readWithBoundedRetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

fun interface ConversationRunUsageService {
    suspend fun read(threadId: String, runIds: List<String>): Map<String, SettledRunUsage>
}

internal data class RunUsageResult(val revision: Long, val usage: SettledRunUsage?)

internal data class ConversationUsageSnapshot(
    val threadId: String? = null,
    val results: Map<String, RunUsageResult> = emptyMap(),
)

/** One workspace owner keeps the selected history's demand and a bounded process cache. */
internal class ConversationRunUsageStore(
    private val service: ConversationRunUsageService,
    private val scope: CoroutineScope,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    private val onDenied: (String, Exception) -> Unit,
) {
    private data class RunKey(val threadId: String, val runId: String)

    private val cache = linkedMapOf<RunKey, RunUsageResult>()
    private val failures = mutableMapOf<String, Long>()
    private var latestRevision = 0L
    private var globalRevision = 0L
    // Only a read can register a chat. Workspace notifications may include unopened chats.
    private val threadRevisions = mutableMapOf<String, Long>()
    private val mutable = MutableStateFlow(ConversationUsageSnapshot())
    val state = mutable.asStateFlow()

    private var threadId: String? = null
    private var terminatedRuns: Set<String>? = null
    private var viewport: Any? = null
    private var visible = emptyList<String>()
    private var request: Job? = null

    fun historyChanged(threadId: String?, terminatedRuns: Set<String>?) {
        if (this.threadId == threadId && this.terminatedRuns == terminatedRuns) return
        if (this.threadId != threadId) endViewport()
        this.threadId = threadId
        this.terminatedRuns = terminatedRuns
        if (terminatedRuns != null) {
            cache.keys.removeAll { it.threadId == threadId && it.runId !in terminatedRuns }
            failures.keys.retainAll { it in terminatedRuns }
            releaseUnusedRevision()
        }
        publish()
        readNext()
    }

    fun invalidate(threadId: String? = null) {
        latestRevision++
        if (threadId == null) {
            globalRevision = latestRevision
            threadRevisions.replaceAll { _, _ -> globalRevision }
        } else {
            threadRevisions.replace(threadId, latestRevision)
        }
        if (threadId == null || this.threadId == threadId) {
            failures.clear()
            readNext()
            releaseUnusedRevision()
        }
    }

    fun show(threadId: String, viewport: Any, runIds: List<String>) {
        if (this.threadId != threadId) return
        this.viewport = viewport
        visible = runIds
        readNext()
    }

    fun hide(viewport: Any) {
        if (this.viewport !== viewport) return
        endViewport()
        publish()
    }

    fun forget(threadId: String) {
        cache.keys.removeAll { it.threadId == threadId }
        threadRevisions.remove(threadId)
        if (this.threadId == threadId) {
            endViewport()
            terminatedRuns = null
            publish()
        }
    }

    fun close() {
        endViewport()
        cache.clear()
        threadRevisions.clear()
        terminatedRuns = null
        threadId = null
        publish()
    }

    private fun endViewport() {
        request?.cancel()
        request = null
        viewport = null
        visible = emptyList()
        failures.clear()
        releaseUnusedRevision()
    }

    private fun releaseUnusedRevision() {
        val thread = threadId ?: return
        if (request != null || failures.isNotEmpty() || thread !in threadRevisions) return
        if (cache.keys.none { it.threadId == thread }) threadRevisions.remove(thread)
    }

    private fun readNext() {
        val thread = threadId ?: return
        val currentRuns = terminatedRuns ?: return
        if (request != null || visible.isEmpty() || !authorized()) return
        val revision = threadRevisions[thread] ?: globalRevision
        val batch =
            visible
                .asSequence()
                .distinct()
                .filter { run ->
                    run in currentRuns &&
                        cache[RunKey(thread, run)]?.revision != revision &&
                        failures[run] != revision
                }
                .take(CHAT_THREAD_USAGE_RUN_LIMIT)
                .toList()
        if (batch.isEmpty()) return

        threadRevisions[thread] = revision
        request =
            scope.launch(start = CoroutineStart.LAZY) {
                val job = coroutineContext.job
                fun current() = request === job && authorized()

                try {
                    val result = readWithBoundedRetry(::current) { service.read(thread, batch) }
                    ensureActive()
                    if (current()) {
                        val currentRevision = threadRevisions[thread]
                        for (run in batch) {
                            if (
                                terminatedRuns?.contains(run) != true || currentRevision != revision
                            )
                                continue
                            val key = RunKey(thread, run)
                            cache.remove(key)
                            cache[key] = RunUsageResult(revision, result[run])
                            failures.remove(run)
                        }
                        trimCache(thread)
                        publish()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (current()) {
                        if (
                            error is ApiFailure.Http && (error.status == 403 || error.status == 404)
                        ) {
                            forget(thread)
                            onDenied(thread, error)
                        } else {
                            onFailure(error)
                            if (current()) {
                                val currentRevision = threadRevisions[thread]
                                batch.forEach { run ->
                                    if (
                                        terminatedRuns?.contains(run) == true &&
                                            currentRevision == revision
                                    )
                                        failures[run] = revision
                                }
                                publish()
                            }
                        }
                    }
                } finally {
                    if (request === job) {
                        request = null
                        if (isActive) readNext()
                        releaseUnusedRevision()
                    }
                }
            }
        request?.start()
    }

    private fun trimCache(thread: String) {
        if (cache.size <= RecentRunUsageLimit) return
        val visibleKeys = visible.mapTo(hashSetOf()) { RunKey(thread, it) }
        val iterator = cache.keys.iterator()
        while (cache.size > RecentRunUsageLimit && iterator.hasNext()) {
            if (iterator.next() !in visibleKeys) iterator.remove()
        }
        threadRevisions.keys.retainAll(cache.keys.mapTo(hashSetOf(thread)) { it.threadId })
    }

    private fun publish() {
        val results = buildMap {
            for ((key, result) in cache) {
                if (key.threadId == threadId) put(key.runId, result)
            }
            for ((run, revision) in failures) put(run, RunUsageResult(revision, get(run)?.usage))
        }
        mutable.value = ConversationUsageSnapshot(threadId, results)
    }
}

private const val RecentRunUsageLimit = 2 * CHAT_THREAD_USAGE_RUN_LIMIT
