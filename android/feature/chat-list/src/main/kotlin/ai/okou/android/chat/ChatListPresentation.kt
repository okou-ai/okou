package ai.okou.android.chat

import ai.okou.android.api.generated.IndicatorsThreadsValue
import kotlin.time.TimeMark

/** The list and its feedback share the rows left after hiding pending project children. */
data class ChatListPresentation(
    val state: ChatListUiState,
    val expandProjects: Set<String> = emptySet(),
    val startupFailed: Boolean = false,
) {
    internal val load = state.listLoad(startupFailed)
}

internal sealed interface ChatListLoad {
    data class Ready(val projectRetryOrder: Long?) : ChatListLoad

    data class Loading(val startedAt: TimeMark?) : ChatListLoad

    data class InlineRetry(val resource: ChatListResource) : ChatListLoad
}

private fun ChatListUiState.listLoad(startupFailed: Boolean): ChatListLoad =
    when {
        confirmedAt == null ->
            if (startupFailed || listReadFailure == ChatListReadFailure.NeedsRetry)
                ChatListLoad.InlineRetry(ChatListResource.Chats)
            else ChatListLoad.Loading(listSkeletonStartedAt)
        waitingForUnreadIndicators ->
            if (startupFailed || indicatorsPhase == ChatReadPhase.Failed)
                ChatListLoad.InlineRetry(ChatListResource.Unread)
            else ChatListLoad.Loading(indicatorsSkeletonStartedAt)
        filter == ChatListFilter.Inbox &&
            projectsSource == null &&
            projects.isEmpty() &&
            threads.none { !it.archived && it.hidden != true } &&
            acceptedNewChats.none { provisional ->
                threads.none { it.id == provisional.threadId }
            } ->
            if (startupFailed || projectsPhase == ChatReadPhase.Failed)
                ChatListLoad.InlineRetry(ChatListResource.Projects)
            else ChatListLoad.Loading(projectList.skeletonStartedAt)
        else -> ChatListLoad.Ready(projectList.refreshFailureOrder)
    }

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

internal data class ChatListSection(
    val group: ChatListGroup,
    /** Lazy item index, including the project header or the divider that opens this section. */
    val firstRow: Int,
    val collapsed: Boolean,
    val provisionalChats: List<ProvisionalChat>,
    /** Places the divider before the first chat outside Projects. */
    val closesProjects: Boolean = false,
) {
    val firstChatRow = if (group.project != null || closesProjects) firstRow + 1 else firstRow

    val childRowCount: Int
        get() = if (collapsed) 0 else group.threads.size + provisionalChats.size

    val pinTail =
        if (collapsed) -1 else group.pinnedTailIndex(hasProvisional = provisionalChats.isNotEmpty())

    // A divider has its own scroll position but does not count as a running indicator row.
    val dividerKey = if (pinTail < 0) null else "pin_divider_${group.projectId}"
    val firstPending = pinTail + 1

    fun confirmedIndex(index: Int): Int =
        if (index < firstPending) index else index - provisionalChats.size

    fun childKey(index: Int): String =
        provisionalChats.getOrNull(index - firstPending)?.threadId
            ?: group.threads[confirmedIndex(index)].id

    fun childItemOffset(rowsBefore: Int): Int =
        if (dividerKey != null && rowsBefore > pinTail) rowsBefore + 1 else rowsBefore

    val endRow = firstChatRow + childItemOffset(childRowCount)
}

internal fun chatListSections(
    groups: List<ChatListGroup>,
    expandedProjectIds: Set<String>,
    provisionalByProject: Map<String?, List<ProvisionalChat>> = emptyMap(),
): List<ChatListSection> {
    var row = 1 // The list header always occupies item zero.
    var inProjects = false
    return groups.map { group ->
        val collapsed = group.project != null && group.project.id !in expandedProjectIds
        val provisional = provisionalByProject[group.projectId].orEmpty()
        val closesProjects =
            inProjects &&
                group.project == null &&
                (group.threads.isNotEmpty() || provisional.isNotEmpty())
        if (group.project != null) inProjects = true
        if (closesProjects) inProjects = false
        val section = ChatListSection(group, row, collapsed, provisional, closesProjects)
        row = section.endRow
        section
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

internal inline fun ConfirmedChat.matchesFilter(
    filter: ChatListFilter,
    projectArchived: Boolean,
    unread: () -> Boolean,
): Boolean =
    hidden != true &&
        when (filter) {
            ChatListFilter.Inbox -> !archived && !projectArchived
            ChatListFilter.Archived -> archived || projectArchived
            ChatListFilter.Muted -> muted == true
            ChatListFilter.Unread -> !projectArchived && muted != true && unread()
        }

internal fun chatListGroups(
    threads: List<ConfirmedChat>,
    projects: List<ConfirmedProject>,
    filter: ChatListFilter,
    unreadChatIds: Set<String>,
    provisionalProjectIds: Set<String?>,
): List<ChatListGroup> =
    ChatListRows(threads, filter, projects.archivedIds(), unreadChatIds)
        .groups(projects, provisionalProjectIds)

internal fun List<ConfirmedProject>.archivedIds(): Set<String> =
    mapNotNullTo(hashSetOf()) { if (it.archived == true) it.id else null }

/** Project names and order can change without changing which chats belong in each group. */
internal class ChatListRows(
    threads: List<ConfirmedChat>,
    private val filter: ChatListFilter,
    archivedProjectIds: Set<String>,
    unreadChatIds: Set<String>,
) {
    private val byProject = linkedMapOf<String?, MutableList<ConfirmedChat>>()

    init {
        for (row in threads) {
            val archived = row.projectId in archivedProjectIds
            if (row.matchesFilter(filter, archived) { row.id in unreadChatIds }) {
                byProject.getOrPut(row.projectId) { mutableListOf() }.add(row)
            }
        }
    }

    fun groups(
        projects: List<ConfirmedProject>,
        provisionalProjectIds: Set<String?>,
    ): List<ChatListGroup> = buildList {
        val known = hashSetOf<String>()
        for (project in projects) {
            known.add(project.id)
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

internal class SwipingChat(
    val row: ConfirmedChat,
    val liveRowsBefore: Int,
    val unresolvedGroupsBefore: Int,
)

private class SwipeProject(val rows: List<ConfirmedChat>) {
    var next = 0
}

/**
 * Locate exits during the existing swipe lookup. Each project's live rows are an ordered
 * subsequence of the stream, so only its next live ID advances the insertion position.
 */
internal fun findSwipingChats(
    threads: List<ConfirmedChat>,
    swipes: Map<String, ChatSwipeTransition>,
    current: Map<String?, ChatListGroup>,
): Map<String, SwipingChat> {
    val projects = mutableMapOf<String?, SwipeProject>()
    for (swipe in swipes.values) {
        if (!swipe.leavesFilter) continue
        val id = swipe.thread.projectId
        projects[id] = SwipeProject(current[id]?.threads.orEmpty())
    }
    val trackUnresolved = projects.keys.any { it != null && current[it]?.project == null }
    val found = linkedMapOf<String, SwipingChat>()
    var unresolved = 0
    for (row in threads) {
        val id = row.projectId
        val project = projects[id]
        if (row.id in swipes) {
            found[row.id] = SwipingChat(row, project?.next ?: 0, unresolved)
            if (found.size == swipes.size) break
        }
        if (project != null && project.rows.getOrNull(project.next)?.id == row.id) project.next++
        if (trackUnresolved && id != null) {
            val group = current[id]
            if (
                group != null && group.project == null && group.threads.firstOrNull()?.id == row.id
            ) {
                unresolved++
            }
        }
    }
    return found
}

/** Insert only retained exits. Positions count live rows, so insert in reverse stream order. */
internal fun groupsWithSwipeExits(
    current: Map<String?, ChatListGroup>,
    projects: List<ConfirmedProject>,
    swiping: Map<String, SwipingChat>,
    exiting: Map<String, ChatSwipeTransition>,
): List<ChatListGroup> {
    val changed = mutableMapOf<String?, MutableList<ConfirmedChat>>()
    val ungrouped = mutableListOf<String?>()
    for (group in current.values) if (group.project == null) ungrouped.add(group.projectId)
    for (chat in swiping.values.toList().asReversed()) {
        val row = chat.row
        val swipe = exiting[row.id] ?: continue
        val id = row.projectId
        val group = current[id]
        val rows =
            changed.getOrPut(id) {
                val live = group?.threads.orEmpty()
                ArrayList<ConfirmedChat>(live.size + 1).apply {
                    for (thread in live) add(thread)
                }
            }
        val displayed =
            if (swipe.action == ChatRowAction.MarkRead) row
            else row.copy(archived = swipe.thread.archived)
        rows.add(chat.liveRowsBefore, displayed)
        // An earlier first match also moves a group whose metadata has not arrived yet.
        if (id != null && group?.project == null && chat.liveRowsBefore == 0) {
            ungrouped.add(chat.unresolvedGroupsBefore, id)
        }
    }
    return buildList {
        fun addGroup(id: String?, project: ConfirmedProject?) {
            val rows = changed[id]
            // Sync can archive the whole project while its child leaves the inbox.
            if (rows != null && project?.archived != true) add(ChatListGroup(project, rows, id))
            else current[id]?.let { add(it) }
        }
        val seen = hashSetOf<String?>()
        for (project in projects) {
            seen.add(project.id)
            addGroup(project.id, project)
        }
        for (id in ungrouped) if (seen.add(id)) addGroup(id, null)
    }
}
