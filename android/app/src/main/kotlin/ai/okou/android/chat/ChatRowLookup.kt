package ai.okou.android.chat

internal fun findChatsByIds(
    rows: List<ConfirmedChat>,
    ids: Set<String>,
): Map<String, ConfirmedChat> {
    if (ids.isEmpty() || rows.isEmpty()) return emptyMap()
    val found = HashMap<String, ConfirmedChat>(ids.size * 2)
    val targetCount = ids.size
    for (row in rows) {
        if (row.id in ids) {
            found[row.id] = row
            if (found.size == targetCount) break
        }
    }
    return found
}

internal fun findPresentChatIds(
    rows: List<ConfirmedChat>,
    ids: Set<String>,
): Set<String> {
    if (ids.isEmpty() || rows.isEmpty()) return emptySet()
    val found = HashSet<String>(ids.size * 2)
    val targetCount = ids.size
    for (row in rows) {
        if (row.id in ids && found.add(row.id) && found.size == targetCount) break
    }
    return found
}
