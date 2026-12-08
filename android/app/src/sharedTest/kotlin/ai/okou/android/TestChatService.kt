package ai.okou.android

import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.ProjectEvents
import ai.okou.android.api.generated.ProjectSnapshot
import ai.okou.android.api.generated.ReorderProjectRequest
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.chat.ChatListService
import ai.okou.android.chat.ConfirmedProject
import kotlinx.serialization.json.Json

/** Empty external workspace data for shell/preferences tests. */
open class TestChatService : ChatListService {
    override suspend fun historyCatchUp(cursors: Map<String, ai.okou.android.chat.HistoryCursor>) =
        ai.okou.android.chat.HistoryBatch(cursors.mapValues { emptyList() }, emptyList())

    override suspend fun historySnapshot(
        threadId: String,
    ): ai.okou.android.api.generated.HistorySnapshot = error("Unexpected history request")

    override suspend fun historyArchive(url: String): List<ai.okou.android.chat.HistoryEvent> =
        error("Unexpected history archive")

    override suspend fun historyRows(
        threadId: String,
        cursor: ai.okou.android.chat.HistoryCursor,
    ): ai.okou.android.chat.HistoryPage = error("Unexpected history tail")

    override suspend fun threadDetail(
        threadId: String,
    ): ai.okou.android.api.generated.ThreadDetail = error("Unexpected thread detail")

    override suspend fun markRead(
        threadId: String,
        throughEventId: String?,
    ): ai.okou.android.api.generated.ReadState = error("Unexpected mark read")

    override suspend fun markUnread(threadId: String): ai.okou.android.api.generated.ReadState =
        error("Unexpected mark unread")

    override suspend fun markAllRead(): Unit = error("Unexpected mark all read")

    override suspend fun setMuted(threadId: String, muted: Boolean, eventId: String): Unit =
        error("Unexpected mute change")

    override suspend fun setArchived(threadId: String, archived: Boolean, eventId: String): Unit =
        error("Unexpected archive change")

    override suspend fun deleteThread(threadId: String, eventId: String): Unit =
        error("Unexpected deletion")

    override suspend fun createProject(
        projectId: String,
        name: String,
        fromThreadId: String?,
    ): ConfirmedProject = error("Unexpected Project creation")

    override suspend fun projectDetail(projectId: String): ConfirmedProject =
        error("Unexpected Project lookup")

    override suspend fun renameProject(
        projectId: String,
        name: String,
        eventId: String,
    ): ConfirmedProject = error("Unexpected Project rename")

    override suspend fun setProjectArchived(
        projectId: String,
        archived: Boolean,
        eventId: String,
    ): Unit = error("Unexpected Project archive change")

    override suspend fun reorderProject(projectId: String, request: ReorderProjectRequest): Unit =
        error("Unexpected Project reorder")

    override suspend fun moveThreadToProject(
        threadId: String,
        projectId: String?,
        eventId: String,
    ): Unit = error("Unexpected Project move")

    override suspend fun deleteProject(projectId: String, eventId: String): Unit =
        error("Unexpected Project deletion")

    override suspend fun renameThread(threadId: String, title: String, eventId: String): Unit =
        error("Unexpected rename")

    override suspend fun setThreadModel(threadId: String, request: SetThreadModelRequest): Unit =
        error("Unexpected model change")

    override suspend fun setPinned(threadId: String, pinOrder: String?, eventId: String): Unit =
        error("Unexpected pin change")

    override suspend fun reorderPinnedThread(
        threadId: String,
        pinOrder: String,
        eventId: String,
    ): Unit = error("Unexpected pin reorder")

    override suspend fun chatSnapshot() =
        Json.decodeFromString<ChatSnapshot>(
            """{"chatThreads":[],"latestEventId":null,"latestSeqId":null}""",
        )

    override suspend fun chatArchive(url: String): ChatArchive = error("Unexpected archive request")

    override suspend fun chatEvents(since: Long?) = ChatEvents(emptyList(), false)

    override suspend fun indicators() = Indicators(emptyMap(), emptyMap())

    override suspend fun draftThreadIds() = emptyList<String>()

    override suspend fun projectSnapshot() =
        Json.decodeFromString<ProjectSnapshot>(
            """{"projects":[],"latestEventId":null,"latestSeqId":0}""",
        )

    override suspend fun projectArchive(url: String): ProjectArchive =
        error("Unexpected archive request")

    override suspend fun projectEvents(since: Long) = ProjectEvents(emptyList(), false)
}
