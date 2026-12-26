package ai.okou.android.chat

import ai.okou.android.api.generated.IndicatorsThreadsValue

data class ChatListGroup(
    val project: ConfirmedProject?,
    val threads: List<ConfirmedChat>,
    val projectId: String? = project?.id,
)

internal enum class ChatRowStatus {
    Running,
    Unread,
    Muted,
    None,
}

internal fun chatRowStatus(
    indicator: IndicatorsThreadsValue?,
    muted: Boolean,
    unread: Boolean,
): ChatRowStatus =
    when {
        muted -> ChatRowStatus.Muted
        indicator == IndicatorsThreadsValue.ACTIVE -> ChatRowStatus.Running
        unread -> ChatRowStatus.Unread
        else -> ChatRowStatus.None
    }

internal data class ProjectActivity(val unread: Int, val running: Int) {
    val status: ChatRowStatus
        get() =
            when {
                unread > 0 -> ChatRowStatus.Unread
                running > 0 -> ChatRowStatus.Running
                else -> ChatRowStatus.None
            }
}

internal val EmptyProjectActivity = ProjectActivity(unread = 0, running = 0)

internal fun Map<String, IndicatorsThreadsValue>.activeChatIds(): Set<String> {
    if (isEmpty()) return emptySet()
    var active: MutableSet<String>? = null
    for ((id, value) in this) {
        if (value != IndicatorsThreadsValue.ACTIVE) continue
        val ids = active ?: hashSetOf<String>().also { active = it }
        ids.add(id)
    }
    return active ?: emptySet()
}

internal fun collapsedProjectActivity(
    threads: List<ConfirmedChat>,
    activeChatIds: Set<String>,
    unreadChatIds: Set<String>,
): ProjectActivity {
    if (activeChatIds.isEmpty() && unreadChatIds.isEmpty()) return EmptyProjectActivity
    var unread = 0
    var running = 0
    for (thread in threads) {
        if (thread.muted == true) continue
        if (thread.id in activeChatIds) running++ else if (thread.id in unreadChatIds) unread++
    }
    return if (unread == 0 && running == 0) EmptyProjectActivity
    else ProjectActivity(unread, running)
}

internal fun collapsedProjectActivity(
    threads: List<ConfirmedChat>,
    indicators: Map<String, IndicatorsThreadsValue>,
    unreadChatIds: Set<String>,
): ProjectActivity = collapsedProjectActivity(threads, indicators.activeChatIds(), unreadChatIds)

/** Replay already orders the pins first. Render a boundary only within the visible scope. */
internal fun ChatListGroup.pinnedTailIndex(hasProvisional: Boolean = false): Int {
    val firstOrdinary = threads.indexOfFirst { it.pinnedAt == null }
    return when {
        firstOrdinary > 0 -> firstOrdinary - 1
        firstOrdinary == -1 && hasProvisional -> threads.lastIndex
        else -> -1
    }
}

internal fun ChatListGroup.pinNeighbor(index: Int, step: Int): ConfirmedChat? =
    threads.getOrNull(index + step)?.takeIf { it.pinnedAt != null }

/** Indexes groups by [ChatListGroup.projectId], preserving the first group per key. */
internal fun List<ChatListGroup>.groupsByProjectId(): Map<String?, ChatListGroup> {
    return buildMap(size) {
        for (group in this@groupsByProjectId) {
            putIfAbsent(group.projectId, group)
        }
    }
}

/**
 * Resolves [thread]'s index in this live action group for [ChatListUiState.rowActions].
 *
 * Ordinary rows never read the index. During swipe exits [displayedGroup] only retains exiting rows
 * omitted from this group, so any surviving pinned row sits at or before [displayedIndex].
 */
internal fun ChatListGroup?.actionRowIndex(
    displayedGroup: ChatListGroup,
    thread: ConfirmedChat,
    displayedIndex: Int,
): Int {
    if (this == null || thread.pinnedAt == null) return -1
    if (this === displayedGroup) return displayedIndex
    if (threads.getOrNull(displayedIndex) == thread) return displayedIndex
    for (index in minOf(displayedIndex - 1, threads.lastIndex) downTo 0) {
        if (threads[index] == thread) return index
    }
    return -1
}

/** Hidden and archived pins retain their canonical place within the group. */
internal fun ChatListGroup.rankScope(state: ChatListUiState): List<ConfirmedChat> =
    state.threads.filter { it.projectId == projectId }

internal data class ChatListSection(
    val group: ChatListGroup,
    val firstRow: Int,
    val collapsed: Boolean,
    val provisionalChats: List<ProvisionalChat>,
    /**
     * As on iOS, a hairline closes the projects before the first chats outside them, or before the
     * inbox's empty line. It has its own lazy item ahead of this section's rows.
     */
    val closesProjects: Boolean = false,
    /** The inbox has projects but no chats of its own, so it says so below their hairline. */
    val showsInboxEmptyLine: Boolean = false,
) {
    val firstChatRow: Int
        get() = if (group.project == null) firstRow else firstRow + 1

    val childRowCount: Int
        get() = if (collapsed) 0 else group.threads.size + provisionalChats.size

    val pinTail =
        if (collapsed) -1 else group.pinnedTailIndex(hasProvisional = provisionalChats.isNotEmpty())

    // A divider has its own scroll position but does not count as a running indicator row.
    val dividerKey = if (pinTail < 0) null else "pin_divider_${group.projectId}"

    fun childItemOffset(rowsBefore: Int): Int =
        if (dividerKey != null && rowsBefore > pinTail) rowsBefore + 1 else rowsBefore
}

internal fun chatListSections(
    groups: List<ChatListGroup>,
    expandedProjectIds: Set<String>,
    provisionalByProject: Map<String?, List<ProvisionalChat>> = emptyMap(),
    hasConfirmedChatList: Boolean,
    inbox: Boolean = false,
): List<ChatListSection> {
    var row = 0
    val sections = groups.map { group ->
        val collapsed = group.project != null && group.project.id !in expandedProjectIds
        val provisional = provisionalByProject[group.projectId].orEmpty()
        val section = ChatListSection(group, row, collapsed, provisional)
        row = section.firstChatRow + section.childRowCount
        section
    }
    val firstChats = sections.indexOfFirst { it.group.project == null && it.childRowCount > 0 }
    val ownChats = sections.lastIndex.takeIf { sections.lastOrNull()?.group?.projectId == null }
    val emptyInbox =
        inbox &&
            hasConfirmedChatList &&
            firstChats < 0 &&
            ownChats != null &&
            sections.any { it.group.project != null }
    val closing = if (emptyInbox) ownChats else firstChats
    if (closing <= 0) return sections
    if (sections.subList(0, closing).none { it.group.project != null }) return sections
    return sections.mapIndexed { index, section ->
        if (index == closing) section.copy(closesProjects = true, showsInboxEmptyLine = emptyInbox)
        else section
    }
}

fun chatListGroups(
    state: ChatListUiState,
    filter: ChatListFilter = state.filter,
    provisionalProjectIds: Set<String?> = emptySet(),
): List<ChatListGroup> =
    chatListGroups(
        state.threads,
        state.projects,
        filter,
        if (filter == ChatListFilter.Unread) state.projectUnreadChatIds() else emptySet(),
        provisionalProjectIds,
    )

/** The chat stream owns membership. Project metadata supplies the header when available. */
internal fun chatListGroups(
    threads: List<ConfirmedChat>,
    projects: List<ConfirmedProject>,
    filter: ChatListFilter,
    unreadChatIds: Set<String>,
    provisionalProjectIds: Set<String?>,
): List<ChatListGroup> {
    val known = projects.associateBy { it.id }
    val matches: (ConfirmedChat) -> Boolean = { row ->
        val projectArchived = known[row.projectId]?.archived == true
        when (filter) {
            ChatListFilter.Inbox -> !row.archived && !projectArchived
            ChatListFilter.Archived -> row.archived || projectArchived
            ChatListFilter.Muted -> row.muted == true
            ChatListFilter.Unread ->
                !projectArchived && row.muted != true && row.id in unreadChatIds
        }
    }
    val byProject = threads.filter { it.hidden != true && matches(it) }.groupBy { it.projectId }
    return buildList {
        for (project in projects) {
            val rows = byProject[project.id].orEmpty()
            if (
                rows.isNotEmpty() ||
                    (filter == ChatListFilter.Inbox && project.archived != true) ||
                    (filter == ChatListFilter.Archived && project.archived == true)
            ) {
                add(ChatListGroup(project, rows))
            }
        }
        for (id in byProject.keys + provisionalProjectIds) {
            if (id != null && id !in known) {
                add(ChatListGroup(null, byProject[id].orEmpty(), id))
            }
        }
        add(ChatListGroup(null, byProject[null].orEmpty()))
    }
}
