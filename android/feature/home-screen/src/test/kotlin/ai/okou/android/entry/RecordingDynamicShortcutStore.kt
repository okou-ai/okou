package ai.okou.android.entry

internal class RecordingDynamicShortcutStore : DynamicShortcutStore {
    val publishCalls = mutableListOf<List<DynamicChatShortcut>>()
    var persisted = emptyList<DynamicChatShortcut>()
    var acceptSet = true
    var acceptClear = true
    var clearCount = 0

    override fun setDynamicShortcuts(entries: List<DynamicChatShortcut>): Boolean {
        publishCalls += entries
        if (!acceptSet) return false
        persisted = entries
        return true
    }

    override fun clear(): Boolean {
        clearCount++
        if (!acceptClear) return false
        persisted = emptyList()
        return true
    }

    override fun clearIfMismatch(userId: String, workspaceId: String): Boolean {
        val mismatched = persisted.any { it.userId != userId || it.workspaceId != workspaceId }
        return mismatched && clear()
    }
}
