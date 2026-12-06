package ai.okou.android

import android.os.SystemClock
import kotlin.time.AbstractLongTimeSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.DurationUnit
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val memorySnapshotLifetime = 10.minutes

/** Snapshot age includes time spent in device sleep. */
internal object MemorySnapshotClock : AbstractLongTimeSource(DurationUnit.MILLISECONDS) {
    fun nowMillis(): Long = SystemClock.elapsedRealtime()

    override fun read(): Long = nowMillis()
}

internal fun monotonicTimeSource(nowMillis: () -> Long): TimeSource =
    if (nowMillis == MemorySnapshotClock::nowMillis) MemorySnapshotClock
    else
        object : AbstractLongTimeSource(DurationUnit.MILLISECONDS) {
            override fun read(): Long = nowMillis()
        }

/** Entry-time eligibility for a confirmed, scope-matched in-memory snapshot. */
internal fun Long?.isFreshMemorySnapshot(nowMillis: Long): Boolean =
    this != null && (nowMillis - this).milliseconds.isFreshMemorySnapshot()

internal fun TimeMark?.isFreshMemorySnapshot(): Boolean =
    this != null && elapsedNow().isFreshMemorySnapshot()

private fun Duration.isFreshMemorySnapshot(): Boolean =
    this >= Duration.ZERO && this < memorySnapshotLifetime

internal fun freshestMemorySnapshotMark(vararg marks: TimeMark?): TimeMark? =
    freshestMemorySnapshotMark(marks.asList())

internal fun freshestMemorySnapshotMark(marks: Iterable<TimeMark?>): TimeMark? =
    marks
        .asSequence()
        .filterNotNull()
        .filter { it.isFreshMemorySnapshot() }
        .minByOrNull {
            it.elapsedNow()
        }

/** Confirmed in-memory snapshot evaluated against a monotonic clock at destination entry. */
internal data class TimedMemorySnapshot<out T>(val value: T, val confirmedAt: TimeMark) {
    fun isFresh(): Boolean = confirmedAt.isFreshMemorySnapshot()

    fun valueIfFresh(): T? = value.takeIf { isFresh() }

    fun forEntry(): TimedMemorySnapshot<T>? = takeIf { isFresh() }
}

/** Bounded LRU container for 10-minute monotonic memory snapshots. */
internal class TimedLruSnapshots<K, V>(
    private val capacity: Int,
    private val clock: TimeSource = MemorySnapshotClock,
) {
    init {
        require(capacity > 0) { "Snapshot cache capacity must be positive" }
    }

    private val entries = LinkedHashMap<K, TimedMemorySnapshot<V>>(capacity, 0.75f, true)

    val keys: Set<K>
        get() = entries.keys

    val size: Int
        get() = entries.size

    fun put(key: K, value: V): TimedMemorySnapshot<V> =
        TimedMemorySnapshot(value, clock.markNow()).also { putSnapshot(key, it) }

    fun putSnapshot(key: K, snapshot: TimedMemorySnapshot<V>) {
        pruneExpired()
        if (!snapshot.isFresh()) {
            entries.remove(key)
            return
        }
        entries[key] = snapshot
        evictOverflow()
    }

    fun getFresh(key: K): V? = getSnapshotIfFresh(key)?.value

    fun getSnapshotIfFresh(key: K): TimedMemorySnapshot<V>? {
        val snapshot = entries[key] ?: return null
        if (snapshot.isFresh()) return snapshot
        entries.remove(key)
        return null
    }

    fun remove(key: K): TimedMemorySnapshot<V>? = entries.remove(key)

    fun clear() {
        entries.clear()
    }

    fun pruneExpired() {
        entries.entries.removeAll { !it.value.isFresh() }
    }

    fun updateValues(transform: (K, V) -> V) {
        entries.replaceAll { key, snapshot ->
            val updated = transform(key, snapshot.value)
            if (updated === snapshot.value) snapshot else snapshot.copy(value = updated)
        }
    }

    fun retainEntries(transform: (K, TimedMemorySnapshot<V>) -> TimedMemorySnapshot<V>?) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val next = transform(entry.key, entry.value)?.takeIf { it.isFresh() }
            if (next == null) iterator.remove() else entry.setValue(next)
        }
    }

    private fun evictOverflow() {
        while (entries.size > capacity) {
            val eldest = entries.keys.firstOrNull() ?: return
            entries.remove(eldest)
        }
    }
}
