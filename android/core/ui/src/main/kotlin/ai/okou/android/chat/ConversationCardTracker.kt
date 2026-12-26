package ai.okou.android.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A request can be present in more than one mounted card. */
class VisibleConversationCards<K> {
    private val occurrences = mutableMapOf<K, Int>()
    val keys: Set<K>
        get() = occurrences.keys.toSet()

    operator fun contains(key: K): Boolean = key in occurrences

    fun isEmpty(): Boolean = occurrences.isEmpty()

    fun isNotEmpty(): Boolean = occurrences.isNotEmpty()

    fun any(predicate: (K) -> Boolean): Boolean = occurrences.keys.any(predicate)

    fun enter(key: K): Boolean {
        val previous = occurrences[key] ?: 0
        occurrences[key] = previous + 1
        return previous == 0
    }

    fun leave(key: K) {
        val previous = occurrences[key] ?: return
        if (previous == 1) occurrences.remove(key) else occurrences[key] = previous - 1
    }
}

/** Tracks ref-counted card visibility, bounded off-screen retention, and coalesced per-key work. */
class ConversationCardTracker<K>(
    private val scope: CoroutineScope,
    private val maxRetained: Int = DEFAULT_MAX_RETAINED,
) {
    private val visible = VisibleConversationCards<K>()
    val visibleKeys: Set<K>
        get() = visible.keys

    private val recent = linkedSetOf<K>()
    private val jobs = mutableMapOf<K, Job>()
    private val pending = mutableSetOf<K>()

    fun isVisible(key: K): Boolean = key in visible

    private fun isRunning(key: K): Boolean = jobs[key]?.isActive == true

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
        return key !in visible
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
        onFinally: () -> Unit = {},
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
                        onFinally()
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
