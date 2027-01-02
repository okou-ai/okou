package ai.okou.android.chat

import android.os.Debug
import android.os.Trace
import androidx.compose.runtime.*
import java.util.concurrent.CountDownLatch

object InboxProbe {
    class Sample(
        val baseline: Boolean,
        val state: ChatListUiState,
        val archiveId: String,
        val revision: Long,
    ) {
        val afterArchive =
            state.copy(
                threads =
                    state.threads.map {
                        if (it.id == archiveId) it.copy(archived = true) else it
                    },
            )
        val ready = CountDownLatch(1)
    }

    var sample by mutableStateOf<Sample?>(null)
    @Volatile var lastOpened = ""

    fun show(live: ChatListPresentation): ChatListPresentation {
        val test = sample ?: return live
        val archived = live.state.threads.any { it.id == test.archiveId && it.archived }
        val state = if (archived) test.afterArchive else test.state
        return ChatListPresentation(
            state.copy(
                filter = live.state.filter,
                pendingRowActions = live.state.pendingRowActions,
                confirmationRevision = test.revision,
            ),
            setOf(state.projects.first().id),
        )
    }

    fun point(name: String) {
        Trace.beginSection("IB:" + name)
        Trace.endSection()
    }

    fun begin(name: String): Long {
        Trace.beginSection("IB:" + name)
        return Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: -1L
    }

    fun end(name: String, bytes: Long) {
        val delta = (Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: -1L) - bytes
        Trace.endSection()
        point("alloc:" + name + ":" + delta)
    }
}

internal fun oldGroups(
    threads: List<ConfirmedChat>,
    projects: List<ConfirmedProject>,
    filter: ChatListFilter,
    unreadChatIds: Set<String>,
    provisionalProjectIds: Set<String?>,
): List<ChatListGroup> {
    val known = projects.associateBy { it.id }
    val byProject = linkedMapOf<String?, MutableList<ConfirmedChat>>()
    for (row in threads) {
        val projectArchived = known[row.projectId]?.archived == true
        if (row.matchesFilter(filter, projectArchived) { row.id in unreadChatIds }) {
            byProject.getOrPut(row.projectId) { mutableListOf() }.add(row)
        }
    }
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
