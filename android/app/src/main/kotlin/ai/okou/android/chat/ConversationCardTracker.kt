package ai.okou.android.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A request can be present in more than one mounted card. */
internal class VisibleConversationCards<K> {
    private val occurrences = MutableStateFlow<Map<K, Int>>(emptyMap())
    val keys: Set<K>
        get() = occurrences.value.keys

    fun enter(key: K): Boolean {
        val current = occurrences.value
        val previous = current[key] ?: 0
        occurrences.value = current + (key to previous + 1)
        return previous == 0
    }

    fun leave(key: K) {
        val current = occurrences.value
        val previous = current[key] ?: return
        occurrences.value = if (previous == 1) current - key else current + (key to previous - 1)
    }

    fun visibility(key: K) = occurrences.map { key in it }
}

/** Tracks ref-counted card visibility, bounded off-screen retention, and coalesced per-key work. */
internal class ConversationCardTracker<K>(
    private val scope: CoroutineScope,
    private val maxRetained: Int = DEFAULT_MAX_RETAINED,
) {
    val visible = VisibleConversationCards<K>()
    val visibleKeys: Set<K>
        get() = visible.keys

    private val recent = linkedSetOf<K>()
    private val jobs = mutableMapOf<K, Job>()
    private val pending = mutableSetOf<K>()

    fun isVisible(key: K): Boolean = key in visible.keys

    fun isRunning(key: K): Boolean = jobs[key]?.isActive == true

    fun hasJob(key: K): Boolean = key in jobs

    fun hasPending(key: K): Boolean = key in pending

    /** Returns true when [key] transitions from hidden to visible. */
    fun activate(key: K): Boolean {
        val entered = visible.enter(key)
        if (entered) recent.remove(key)
        return entered
    }

    /** Returns true when [key] transitions from visible to hidden (last mounted card left). */
    fun deactivate(key: K): Boolean {
        visible.leave(key)
        return key !in visible.keys
    }

    fun markActive(key: K) {
        recent.remove(key)
    }

    /** Records retention for an inactive [key] and returns any key that should be evicted. */
    fun keyToEvict(key: K, retain: Boolean): K? {
        recent.remove(key)
        if (!retain) return key
        recent.add(key)
        return if (recent.size > maxRetained) recent.first().also(recent::remove) else null
    }

    fun requestPending(key: K) {
        pending.add(key)
    }

    fun takePending(key: K): Boolean = pending.remove(key)

    fun clearPending(key: K) {
        pending.remove(key)
    }

    /**
     * Runs at most one coalesced job per [key] on [scope]. If work is already running (or [busy] is
     * true), marks [key] pending so one trailing run executes when the active operation finishes.
     */
    fun launchCoalesced(
        key: K,
        busy: Boolean = false,
        shouldContinue: () -> Boolean = { isVisible(key) },
        work: suspend CoroutineScope.() -> Unit,
    ): Boolean {
        if (!scope.isActive) return false
        if (isRunning(key) || busy) {
            pending.add(key)
            return false
        }
        pending.remove(key)
        lateinit var job: Job
        job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    if (!shouldContinue()) return@launch
                    do {
                        work()
                    } while (isActive && shouldContinue() && pending.remove(key))
                } finally {
                    if (jobs[key] === job) {
                        jobs.remove(key)
                    }
                }
            }
        jobs[key] = job
        job.start()
        return true
    }

    /** Runs one exclusive operation per [key] on [scope] with identity-guarded cleanup. */
    fun launchExclusive(
        key: K,
        onStarted: () -> Unit = {},
        onFinally: () -> Unit = {},
        work: suspend CoroutineScope.() -> Unit,
    ): Boolean {
        if (!scope.isActive || key in jobs) return false
        lateinit var job: Job
        job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    work()
                } finally {
                    if (jobs[key] === job) {
                        jobs.remove(key)
                        onFinally()
                    }
                }
            }
        jobs[key] = job
        onStarted()
        job.start()
        return true
    }

    fun cancel(key: K, clearPending: Boolean = true): Boolean {
        if (clearPending) pending.remove(key)
        val existing = jobs.remove(key) ?: return false
        existing.cancel()
        return true
    }

    fun clear() {
        val active = jobs.values.toList()
        jobs.clear()
        pending.clear()
        recent.clear()
        active.forEach { it.cancel() }
    }

    companion object {
        const val DEFAULT_MAX_RETAINED = 64
    }
}
