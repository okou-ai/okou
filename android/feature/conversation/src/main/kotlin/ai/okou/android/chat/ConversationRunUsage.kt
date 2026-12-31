package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.InterruptibleRetryWait
import ai.okou.android.api.boundedApiRetryDelayMillis
import ai.okou.android.api.finiteReadRetryDelays
import ai.okou.android.api.generated.ApiHeaders.CHAT_THREAD_USAGE_RUN_LIMIT
import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.api.isWorkspaceSessionFailure
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

fun interface ConversationRunUsageService {
    suspend fun read(threadId: String, runIds: List<String>): Map<String, SettledRunUsage>
}

data class RunUsageResult(val revision: Long, val usage: SettledRunUsage?)

data class ConversationUsageSnapshot(
    val threadId: String? = null,
    val results: Map<String, RunUsageResult> = emptyMap(),
)

/** One workspace owner keeps the selected history's demand and a bounded process cache. */
class ConversationRunUsageStore(
    private val service: ConversationRunUsageService,
    private val scope: CoroutineScope,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    private val onDenied: (String, Exception) -> Unit,
    private val clock: TimeSource,
) {
    private data class RunKey(val threadId: String, val runId: String)

    private class Retry(val deadline: TimeMark, var dispatched: Int)

    private val cache = linkedMapOf<RunKey, RunUsageResult>()
    private val failures = mutableMapOf<String, Long>()
    private val retries = mutableMapOf<String, Retry>()
    private val retryWait = InterruptibleRetryWait()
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
    private var inFlight: MutableList<String>? = null

    fun historyChanged(threadId: String?, terminatedRuns: Set<String>?) {
        if (this.threadId == threadId && this.terminatedRuns == terminatedRuns) return
        if (this.threadId != threadId) endViewport()
        this.threadId = threadId
        this.terminatedRuns = terminatedRuns
        if (terminatedRuns != null) {
            cache.keys.removeAll { it.threadId == threadId && it.runId !in terminatedRuns }
            failures.keys.retainAll { it in terminatedRuns }
            retries.keys.retainAll { it in terminatedRuns }
            inFlight?.retainAll(terminatedRuns)
            if (inFlight?.isEmpty() == true) cancelRequest()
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
        visible = runIds.distinct()
        readNext()
    }

    fun hide(viewport: Any) {
        if (this.viewport !== viewport) return
        // Pause and share selection replace the viewport within the same authorized history.
        endViewport(keepRetries = authorized())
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

    private fun cancelRequest() {
        request?.cancel()
        request = null
        inFlight = null
    }

    private fun endViewport(keepRetries: Boolean = false) {
        cancelRequest()
        viewport = null
        visible = emptyList()
        if (keepRetries) {
            // Cancelling the last retry leaves no attempt to dispatch on resume.
            retries.entries.removeAll { (run, retry) ->
                val exhausted = retry.dispatched == finiteReadRetryDelays.size
                if (exhausted) failures[run] = checkNotNull(threadRevisions[threadId])
                exhausted
            }
        } else {
            failures.clear()
            retries.clear()
        }
        releaseUnusedRevision()
    }

    private fun releaseUnusedRevision() {
        val thread = threadId ?: return
        if (
            request != null ||
                failures.isNotEmpty() ||
                retries.isNotEmpty() ||
                thread !in threadRevisions
        )
            return
        if (cache.keys.none { it.threadId == thread }) threadRevisions.remove(thread)
    }

    private fun readNext() {
        if (request != null) {
            // Only wake a sleeping reader. An in-flight call finishes against its own revision.
            retryWait.advance()
            return
        }
        val thread = threadId ?: return
        val currentRuns = terminatedRuns ?: return
        if (visible.isEmpty() || !authorized()) return
        val revision = threadRevisions[thread] ?: globalRevision
        if (visible.none { it in currentRuns && needsRead(thread, revision, it) }) return
        request =
            scope.launch(start = CoroutineStart.LAZY) {
                val job = coroutineContext.job
                try {
                    readVisible(thread, job)
                } finally {
                    if (request === job) {
                        request = null
                        releaseUnusedRevision()
                    }
                }
            }
        request?.start()
    }

    private fun current(job: Job) = request === job && job.isActive && authorized()

    private fun needsRead(thread: String, revision: Long, run: String) =
        cache[RunKey(thread, run)]?.revision != revision && failures[run] != revision

    private suspend fun readVisible(thread: String, job: Job) {
        while (current(job)) {
            val currentRuns = terminatedRuns ?: return
            val revision = threadRevisions[thread] ?: globalRevision
            val batch = mutableListOf<String>()
            var waitMillis: Long? = null
            for (run in visible) {
                if (run !in currentRuns || !needsRead(thread, revision, run)) continue

                val retry = retries[run]
                if (retry != null) {
                    val remaining = -retry.deadline.elapsedNow()
                    if (remaining.isPositive()) {
                        waitMillis =
                            minOf(waitMillis ?: Long.MAX_VALUE, remaining.inWholeMilliseconds)
                        continue
                    }
                    retry.dispatched++
                }
                batch += run
                if (batch.size == CHAT_THREAD_USAGE_RUN_LIMIT) break
            }

            if (batch.isNotEmpty()) {
                readBatch(thread, job, revision, batch)
            } else if (waitMillis != null) {
                retryWait.await(waitMillis.coerceAtLeast(1))
            } else return
        }
    }

    private suspend fun readBatch(
        thread: String,
        job: Job,
        revision: Long,
        batch: MutableList<String>,
    ) {
        threadRevisions[thread] = revision
        // History can retire individual runs without changing the IDs sent to the service.
        inFlight = batch
        val result =
            try {
                service.read(thread, batch.toList())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!current(job)) return
                if (error is ApiFailure.Http && (error.status == 403 || error.status == 404)) {
                    forget(thread)
                    onDenied(thread, error)
                    return
                }
                val failed = scheduleRetries(batch, error)
                if (failed.isEmpty()) return
                // A refresh queued during the last attempt cannot restart its retry budget.
                val failureRevision = threadRevisions.getValue(thread)
                if (error.isWorkspaceSessionFailure()) onFailure(error)
                if (current(job) && threadRevisions[thread] == failureRevision) {
                    for (run in failed) {
                        if (terminatedRuns?.contains(run) == true) failures[run] = failureRevision
                    }
                    publish()
                }
                return
            } finally {
                if (inFlight === batch) inFlight = null
            }

        if (!current(job)) return
        batch.forEach { retries.remove(it) }
        if (threadRevisions[thread] != revision) return
        for (run in batch) {
            if (terminatedRuns?.contains(run) != true) continue
            val key = RunKey(thread, run)
            cache.remove(key)
            cache[key] = RunUsageResult(revision, result[run])
            failures.remove(run)
        }
        trimCache(thread)
        publish()
    }

    // A returning run can share a batch with one making its first attempt.
    private fun scheduleRetries(batch: List<String>, error: Exception): List<String> {
        val failed = mutableListOf<String>()
        val now = clock.markNow()
        for (run in batch) {
            val dispatched = retries[run]?.dispatched ?: 0
            val wait = error.boundedApiRetryDelayMillis(dispatched)
            if (wait == null) {
                retries.remove(run)
                failed += run
            } else if (terminatedRuns?.contains(run) == true) {
                retries[run] = Retry(now + wait.milliseconds, dispatched)
            }
        }
        return failed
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
