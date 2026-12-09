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

internal data class RunUsageResult(val hint: String, val usage: SettledRunUsage?)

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
    private val failures = mutableMapOf<String, String>()
    private val mutable = MutableStateFlow(ConversationUsageSnapshot())
    val state = mutable.asStateFlow()

    private var threadId: String? = null
    private var hints: Map<String, String>? = null
    private var viewport: Any? = null
    private var visible = emptyList<String>()
    private var request: Job? = null

    fun historyChanged(threadId: String?, hints: Map<String, String>?) {
        if (this.threadId == threadId && this.hints == hints) return
        if (this.threadId != threadId) endViewport()
        this.threadId = threadId
        this.hints = hints
        if (hints != null) {
            cache.keys.removeAll { it.threadId == threadId && it.runId !in hints }
            failures.entries.retainAll { (run, hint) -> hints[run] == hint }
        }
        publish()
        readNext()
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
        if (this.threadId == threadId) {
            endViewport()
            hints = null
            publish()
        }
    }

    fun close() {
        endViewport()
        cache.clear()
        hints = null
        threadId = null
        publish()
    }

    private fun endViewport() {
        request?.cancel()
        request = null
        viewport = null
        visible = emptyList()
        failures.clear()
    }

    private fun readNext() {
        val thread = threadId ?: return
        val currentHints = hints ?: return
        if (request != null || visible.isEmpty() || !authorized()) return
        val batch =
            visible
                .asSequence()
                .distinct()
                .mapNotNull { run ->
                    val hint = currentHints[run] ?: return@mapNotNull null
                    if (cache[RunKey(thread, run)]?.hint == hint || failures[run] == hint) null
                    else run to hint
                }
                .take(CHAT_THREAD_USAGE_RUN_LIMIT)
                .toMap()
        if (batch.isEmpty()) return

        request =
            scope.launch(start = CoroutineStart.LAZY) {
                val job = coroutineContext.job
                fun current() = request === job && authorized()

                try {
                    val result =
                        readWithBoundedRetry(::current) {
                            service.read(thread, batch.keys.toList())
                        }
                    ensureActive()
                    if (current()) {
                        for ((run, hint) in batch) {
                            if (hints?.get(run) != hint) continue
                            val key = RunKey(thread, run)
                            cache.remove(key)
                            cache[key] = RunUsageResult(hint, result[run])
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
                                batch.forEach { (run, hint) ->
                                    if (hints?.get(run) == hint) failures[run] = hint
                                }
                                publish()
                            }
                        }
                    }
                } finally {
                    if (request === job) {
                        request = null
                        if (isActive) readNext()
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
    }

    private fun publish() {
        val results = buildMap {
            for ((key, result) in cache) {
                if (key.threadId == threadId) put(key.runId, result)
            }
            for ((run, hint) in failures) put(run, RunUsageResult(hint, get(run)?.usage))
        }
        mutable.value = ConversationUsageSnapshot(threadId, results)
    }
}

private const val RecentRunUsageLimit = 2 * CHAT_THREAD_USAGE_RUN_LIMIT
