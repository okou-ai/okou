package ai.okou.android.chat

/** Tracks recency for settled, off-screen entries. Each model owns its retention policy. */
internal class RecentConversationEntries<K> {
    private val keys = linkedSetOf<K>()

    fun remove(key: K) {
        keys.remove(key)
    }

    fun keyToEvict(key: K, retain: Boolean): K? {
        remove(key)
        if (!retain) return key
        keys.add(key)
        return if (keys.size > 64) keys.first().also(::remove) else null
    }
}
