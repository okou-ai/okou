package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.OkouJson
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.CreateProjectRequest
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.ReorderProjectRequest
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.SyncFrontierStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream

class CanonicalChatListService(
    private val api: ApiClient,
    private val transfers: SignedTransferClient,
    private val chatThreadsFrontier: suspend () -> SyncFrontierStream? = { null },
    private val projectsFrontier: suspend () -> SyncFrontierStream? = { null },
) : ChatListService {
    override suspend fun takeChatThreadsFrontier() = chatThreadsFrontier()

    override suspend fun takeProjectsFrontier() = projectsFrontier()

    override suspend fun chatSnapshot() = api.chatSnapshot()

    override suspend fun chatEvents(since: Long?) = api.chatEvents(since)

    override suspend fun indicators() = api.indicators()

    override suspend fun projectSnapshot() = api.projectSnapshot()

    override suspend fun projectEvents(since: Long) = api.projectEvents(since)

    override suspend fun chatArchive(url: String): ChatArchive = archive(url)

    override suspend fun projectArchive(url: String): ProjectArchive = archive(url)

    @OptIn(ExperimentalSerializationApi::class)
    private suspend inline fun <reified T> archive(url: String): T =
        transfers.downloadArchive(url) { OkouJson.decodeFromStream<T>(it) }

    override suspend fun markRead(threadId: String, throughEventId: String?) =
        api.markRead(threadId, throughEventId)

    override suspend fun markUnread(threadId: String) = api.markUnread(threadId)

    override suspend fun markAllRead() = api.markAllRead()

    override suspend fun setMuted(threadId: String, muted: Boolean, eventId: String) =
        api.setMuted(threadId, muted, eventId)

    override suspend fun setArchived(threadId: String, archived: Boolean, eventId: String) =
        api.setArchived(threadId, archived, eventId)

    override suspend fun deleteThread(threadId: String, eventId: String) =
        api.deleteThread(threadId, eventId)

    override suspend fun createProject(request: CreateProjectRequest) =
        api.createProject(request).asConfirmedProject(request.id)

    override suspend fun projectDetail(projectId: String) =
        api.projectDetail(projectId).asConfirmedProject(projectId)

    override suspend fun renameProject(projectId: String, name: String, eventId: String) =
        api.renameProject(projectId, name, eventId).asConfirmedProject(projectId)

    override suspend fun setProjectArchived(projectId: String, archived: Boolean, eventId: String) {
        api.setProjectArchived(projectId, archived, eventId).asConfirmedProject(projectId)
    }

    override suspend fun reorderProject(projectId: String, request: ReorderProjectRequest) =
        api.reorderProject(projectId, request)

    override suspend fun moveThreadToProject(
        threadId: String,
        projectId: String?,
        eventId: String,
    ) = api.moveThreadToProject(threadId, projectId, eventId)

    override suspend fun deleteProject(projectId: String, eventId: String) =
        api.deleteProject(projectId, eventId)

    override suspend fun renameThread(threadId: String, title: String, eventId: String) =
        api.renameThread(threadId, title, eventId)

    override suspend fun setThreadModel(threadId: String, request: SetThreadModelRequest) =
        api.setThreadModel(threadId, request)

    override suspend fun setPinned(threadId: String, pinOrder: String?, eventId: String) =
        api.setPinned(threadId, pinOrder, eventId)

    override suspend fun reorderPinnedThread(threadId: String, pinOrder: String, eventId: String) =
        api.reorderPinnedThread(threadId, pinOrder, eventId)
}
