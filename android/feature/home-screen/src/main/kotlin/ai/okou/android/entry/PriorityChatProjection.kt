package ai.okou.android.entry

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.parseApiTimestampMillis
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject

enum class PriorityChatState {
    Unread,
    Working,
    Idle,
}

data class PriorityChat(
    val thread: ConfirmedChat,
    val state: PriorityChatState,
    val sortAtMillis: Long?,
)

private fun priorityTier(thread: ConfirmedChat, state: PriorityChatState): Int =
    when (state) {
        PriorityChatState.Unread -> 0
        PriorityChatState.Working -> 1
        PriorityChatState.Idle -> if (thread.pinnedAt != null) 2 else 3
    }

private val PriorityChat.tier: Int
    get() = priorityTier(thread, state)

private const val INVALID_SORT_TIME = Long.MIN_VALUE

private fun PriorityChat.ranksAfter(candidateTier: Int, time: Long, id: String): Boolean {
    if (tier != candidateTier) return tier > candidateTier
    val currentTime = sortAtMillis ?: INVALID_SORT_TIME
    if (currentTime != time) return currentTime < time
    return thread.id > id
}

data class PriorityChatProjection(
    val unreadThreadIds: Set<String>,
    val workingThreadIds: Set<String>,
    val chats: List<PriorityChat>,
) {
    val unreadCount: Int
        get() = unreadThreadIds.size

    val workingCount: Int
        get() = workingThreadIds.size
}

/**
 * Ranks eligible chats and collects status counts for both home-screen surfaces in one pass. Chats
 * can restore before Projects, so a grouped chat needs a matching non-archived Project.
 */
fun projectPriorityChats(
    threads: List<ConfirmedChat>,
    projects: List<ConfirmedProject>,
    indicators: Map<String, IndicatorsThreadsValue>,
    unreadChatIds: Set<String>,
    limit: Int,
): PriorityChatProjection {
    if (threads.isEmpty()) {
        return PriorityChatProjection(
            unreadThreadIds = emptySet(),
            workingThreadIds = emptySet(),
            chats = emptyList(),
        )
    }
    val activeProjectIds =
        projects.asSequence().filter { it.archived != true }.mapTo(hashSetOf()) { it.id }
    val unreadThreadIds = linkedSetOf<String>()
    val workingThreadIds = linkedSetOf<String>()
    val selected = ArrayList<PriorityChat>(limit.coerceIn(0, threads.size))
    for (thread in threads) {
        val isEligible =
            !thread.archived &&
                thread.hidden != true &&
                thread.muted != true &&
                (thread.projectId == null || thread.projectId in activeProjectIds)
        if (!isEligible) continue
        val isActive = indicators[thread.id] == IndicatorsThreadsValue.ACTIVE
        val state =
            when {
                !isActive && thread.id in unreadChatIds -> {
                    unreadThreadIds.add(thread.id)
                    PriorityChatState.Unread
                }
                isActive -> {
                    workingThreadIds.add(thread.id)
                    PriorityChatState.Working
                }
                else -> PriorityChatState.Idle
            }
        // Only ranking is capped. The widget needs status IDs even for offscreen chats.
        if (limit <= 0) continue
        val tier = priorityTier(thread, state)
        val full = selected.size == limit
        if (full && tier > selected.last().tier) continue
        val time =
            try {
                parseApiTimestampMillis(thread.sortAt)
            } catch (_: ApiFailure.IncompatibleResponse) {
                INVALID_SORT_TIME
            }
        // The display limit is 2 or 12. Start at the cutoff so most rows need one comparison.
        var index = selected.size
        while (index > 0 && selected[index - 1].ranksAfter(tier, time, thread.id)) {
            index--
        }
        if (index == limit) continue
        if (full) selected.removeAt(selected.lastIndex)
        selected.add(
            index,
            PriorityChat(thread, state, time.takeUnless { it == INVALID_SORT_TIME }),
        )
    }
    return PriorityChatProjection(
        unreadThreadIds = unreadThreadIds,
        workingThreadIds = workingThreadIds,
        chats = selected,
    )
}
