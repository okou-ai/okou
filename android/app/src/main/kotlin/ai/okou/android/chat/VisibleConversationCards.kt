package ai.okou.android.chat

/** A request can be present in more than one mounted card. */
internal class VisibleConversationCards<K> {
    private val occurrences = mutableMapOf<K, Int>()
    val keys: Set<K>
        get() = occurrences.keys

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
