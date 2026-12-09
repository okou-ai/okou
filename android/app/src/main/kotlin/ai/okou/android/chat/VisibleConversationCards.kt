package ai.okou.android.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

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

    suspend fun awaitHidden(key: K) {
        occurrences.first { key !in it }
    }
}
