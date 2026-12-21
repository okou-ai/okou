package ai.okou.android.chat

import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ReorderProjectRequest
import ai.okou.android.api.generated.SetThreadModelRequest

/** The workspace list reads and explicit row commands. */
interface ChatListService : ConversationHistoryService, ChatMetadataReader, ProjectMetadataReader {
    suspend fun markUnread(threadId: String): ReadState

    suspend fun markAllRead()

    suspend fun setMuted(threadId: String, muted: Boolean, eventId: String)

    suspend fun setArchived(threadId: String, archived: Boolean, eventId: String)

    suspend fun deleteThread(threadId: String, eventId: String)

    suspend fun createProject(
        projectId: String,
        name: String,
        fromThreadId: String?,
    ): ConfirmedProject

    suspend fun projectDetail(projectId: String): ConfirmedProject

    suspend fun renameProject(projectId: String, name: String, eventId: String): ConfirmedProject

    suspend fun setProjectArchived(projectId: String, archived: Boolean, eventId: String)

    suspend fun reorderProject(projectId: String, request: ReorderProjectRequest)

    suspend fun moveThreadToProject(threadId: String, projectId: String?, eventId: String)

    suspend fun deleteProject(projectId: String, eventId: String)

    suspend fun renameThread(threadId: String, title: String, eventId: String)

    suspend fun setThreadModel(threadId: String, request: SetThreadModelRequest)

    suspend fun setPinned(threadId: String, pinOrder: String?, eventId: String)

    suspend fun reorderPinnedThread(threadId: String, pinOrder: String, eventId: String)

    suspend fun historyCatchUp(cursors: Map<String, HistoryCursor>): HistoryBatch

    suspend fun indicators(): Indicators

    suspend fun draftThreadIds(): List<String>
}
