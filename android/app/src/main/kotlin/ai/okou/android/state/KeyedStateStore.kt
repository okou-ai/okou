package ai.okou.android.state

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Key-addressed read-only observation backed by on-demand [MutableStateFlow]s.
 *
 * Uncollected reads compute [snapshot] directly without retaining entries; active collectors share
 * one backing flow per key and detach as soon as the last collector stops.
 */
internal class KeyedStateStore<K, V>(
    private val snapshot: (K) -> V,
    private val onDetach: (K) -> Unit = {},
) {
    private class Entry<V>(val flow: MutableStateFlow<V>, var collectors: Int = 0)

    private val lock = Any()
    private val entries = mutableMapOf<K, Entry<V>>()

    fun observe(key: K): StateFlow<V> = Observed(key)

    fun isMounted(key: K): Boolean = synchronized(lock) { key in entries }

    fun publish(key: K, value: V) {
        val flow = synchronized(lock) { entries[key]?.flow } ?: return
        flow.value = value
    }

    fun updateIfMounted(key: K, transform: (V) -> V) {
        val flow = synchronized(lock) { entries[key]?.flow } ?: return
        flow.update(transform)
    }

    fun sync(key: K) {
        val flow = synchronized(lock) { entries[key]?.flow } ?: return
        flow.value = snapshot(key)
    }

    fun syncAll() {
        val mounted = synchronized(lock) { entries.entries.map { it.key to it.value.flow } }
        for ((key, flow) in mounted) {
            flow.value = snapshot(key)
        }
    }

    fun clear(resetValue: (K) -> V) {
        val mounted =
            synchronized(lock) {
                entries.entries.map { it.key to it.value.flow }.also { entries.clear() }
            }
        for ((key, flow) in mounted) {
            flow.value = resetValue(key)
        }
    }

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private inner class Observed(private val key: K) : StateFlow<V> {
        override val value: V
            get() = synchronized(lock) { entries[key]?.flow }?.value ?: snapshot(key)

        override val replayCache: List<V>
            get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<V>): Nothing {
            val entry =
                synchronized(lock) {
                    entries
                        .getOrPut(key) { Entry(MutableStateFlow(snapshot(key))) }
                        .also { it.collectors++ }
                }
            try {
                entry.flow.collect(collector)
            } finally {
                synchronized(lock) {
                    entry.collectors--
                    if (entry.collectors == 0 && entries[key] === entry) {
                        entries.remove(key)
                        onDetach(key)
                    }
                }
            }
        }
    }
}
