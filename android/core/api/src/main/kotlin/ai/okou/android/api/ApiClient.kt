package ai.okou.android.api

import ai.okou.android.api.generated.CanonicalApi
import ai.okou.android.api.generated.CanonicalZero
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.ChatThreadUsageRequest
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.ConditionalThreadDraft
import ai.okou.android.api.generated.CreateConversationShareRequest
import ai.okou.android.api.generated.CreateProjectRequest
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.DeleteProjectRequest
import ai.okou.android.api.generated.DraftReceipt
import ai.okou.android.api.generated.FollowupSuggestionRequest
import ai.okou.android.api.generated.ForYouCardsQuery
import ai.okou.android.api.generated.ForYouCardsQueryCreditExpiry
import ai.okou.android.api.generated.ForYouConsumeRequest
import ai.okou.android.api.generated.ForYouFeedbackRequest
import ai.okou.android.api.generated.ForYouSummaryQuery
import ai.okou.android.api.generated.ForYouSummaryQueryCreditExpiry
import ai.okou.android.api.generated.HistoryCatchUpRequestItem
import ai.okou.android.api.generated.HistoryRowsQueryVariant1
import ai.okou.android.api.generated.HistoryRowsQueryVariant2
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.MarkAllReadRequest
import ai.okou.android.api.generated.MoveThreadToProjectRequest
import ai.okou.android.api.generated.OrgMembers
import ai.okou.android.api.generated.OrgMembersQuery
import ai.okou.android.api.generated.OrgMembersQueryView
import ai.okou.android.api.generated.Organization
import ai.okou.android.api.generated.ProjectEvents
import ai.okou.android.api.generated.ProjectSnapshot
import ai.okou.android.api.generated.RenameProjectRequest
import ai.okou.android.api.generated.RenameThreadRequest
import ai.okou.android.api.generated.ReorderPinnedThreadRequest
import ai.okou.android.api.generated.ReorderProjectRequest
import ai.okou.android.api.generated.RunActivityRequest
import ai.okou.android.api.generated.RunsQueue
import ai.okou.android.api.generated.SaveThreadDraft
import ai.okou.android.api.generated.SaveWorkspaceDraft
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.UpdateConversationShareVisibilityRequest
import ai.okou.android.api.generated.forYouCards
import ai.okou.android.api.generated.forYouSummary
import ai.okou.android.api.generated.historyRows
import ai.okou.android.api.generated.orgMembers
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.ServerDraftTarget
import java.io.Closeable
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.HttpUrl
import okhttp3.MultipartBody
import retrofit2.Response

/** Lazy, origin-bound canonical API client backed by a shared or owned [ApiTransport]. */
class ApiClient
private constructor(val transport: ApiTransport, private val ownsTransport: Boolean) : Closeable {
    constructor(transport: ApiTransport) : this(transport, ownsTransport = false)

    constructor(
        origin: HttpUrl,
        tokens: WorkspaceTokenProvider,
        version: String,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        callTimeout: Duration = DEFAULT_CALL_TIMEOUT,
        onUpdateRequired: (RequiredUpdate) -> Unit = {},
        allowLoopbackCleartext: Boolean = false,
    ) : this(
        ApiTransport(
            origin = origin,
            tokens = tokens,
            version = version,
            dispatcher = dispatcher,
            callTimeout = callTimeout,
            onUpdateRequired = onUpdateRequired,
            allowLoopbackCleartext = allowLoopbackCleartext,
        ),
        ownsTransport = true,
    )

    val updateRequired = transport.updateRequired
    private val service = transport.createService<CanonicalApi>()

    suspend fun organization(): Organization = read { organization(it) }

    suspend fun orgMembers(): OrgMembers = read {
        orgMembers(it, OrgMembersQuery(view = OrgMembersQueryView.MEMBERS))
    }

    suspend fun runsQueue(): RunsQueue = read { runsQueue(it) }

    suspend fun forYouUnreadCount() = read {
        forYouSummary(it, ForYouSummaryQuery(creditExpiry = ForYouSummaryQueryCreditExpiry.VALUE_1))
    }
        .unreadCount

    suspend fun forYouCards() = read {
        forYouCards(it, ForYouCardsQuery(creditExpiry = ForYouCardsQueryCreditExpiry.VALUE_1))
    }

    suspend fun markForYouRead(id: String) = write { markForYouRead(it, id) }

    suspend fun forYouConsume(id: String, body: ForYouConsumeRequest) = write {
        forYouConsume(it, id, body)
    }

    suspend fun forYouFeedback(id: String, body: ForYouFeedbackRequest) = write {
        forYouFeedback(it, id, body)
    }

    suspend fun dismissForYouEvent(id: String) = writeNoContent {
        dismissForYouEvent(it, id)
    }

    suspend fun chatThreadMetadata(id: String) = read { chatThreadMetadata(it, id) }

    suspend fun realtimeToken(): String {
        val token = read { realtimeJwt(it) }.token
        if (token.isEmpty()) throw ApiFailure.IncompatibleResponse()
        return token
    }

    suspend fun chatSnapshot(): ChatSnapshot = read { chatSnapshot(it) }

    suspend fun chatEvents(since: Long?): ChatEvents = read { chatEvents(it, since) }

    suspend fun indicators(): Indicators = read { indicators(it) }

    suspend fun createThread(body: CreateThreadRequest) = write(201) { createThread(it, body) }

    suspend fun sendInput(body: SendRequest) = write(201) { sendInput(it, body) }

    suspend fun inputStatus(threadId: String, eventId: String) = read {
        inputStatus(it, threadId, eventId)
    }

    suspend fun reverify() = transport.reverify { read { reverification(it) }.required }

    suspend fun onboardingStatus() = read { onboardingStatus(it) }

    suspend fun composerDraft(target: ServerDraftTarget): ComposerDraft = read {
        if (target.threadId != null) threadDraft(it, target.threadId) else workspaceDraft(it)
    }

    suspend fun saveComposerDocument(target: ServerDraftTarget, body: JsonObject) {
        writeNoContent {
            if (target.threadId != null)
                saveThreadDraft(
                    it,
                    target.threadId,
                    OkouJson.decodeFromJsonElement<SaveThreadDraft>(body),
                )
            else
                saveWorkspaceDraft(
                    it,
                    OkouJson.decodeFromJsonElement<SaveWorkspaceDraft>(body),
                )
        }
    }

    suspend fun commitDraft(target: ServerDraftTarget, body: JsonObject): DraftReceipt =
        transport
            .sendWrite(service, 200, renewOnUnauthorized = false) {
                val threadId = target.threadId
                val sent = body["sent"]
                when {
                    threadId == null ->
                        syncWorkspaceDraft(
                            it,
                            OkouJson.decodeFromJsonElement<SaveWorkspaceDraft>(body),
                        )
                    sent == JsonPrimitive(true) || sent is JsonPrimitive && sent.isString -> {
                        // Thread clears and independent replacements require an exact version.
                        val conditional =
                            if (sent == JsonPrimitive(true))
                                JsonObject(body + ("sent" to JsonPrimitive("ifUnchanged")))
                            else body
                        commitThreadDraftIfUnchanged(
                            it,
                            threadId,
                            OkouJson.decodeFromJsonElement<ConditionalThreadDraft>(conditional),
                        )
                    }
                    else ->
                        syncThreadDraft(
                            it,
                            threadId,
                            OkouJson.decodeFromJsonElement<SaveThreadDraft>(body),
                        )
                }
            }
            .body() ?: throw ApiFailure.IncompatibleResponse()

    /** No recognized speech is a successful 204. Reject an empty or malformed 200. */
    suspend fun transcribeVoice(body: MultipartBody): String? {
        val response =
            transport.sendWrite(
                service,
                success = 200,
                renewOnUnauthorized = false,
                allowNoContent = true,
            ) {
                transcribeVoice(it, body)
            }
        if (response.code() == 204) return null
        return response.body()?.transcript ?: throw ApiFailure.IncompatibleResponse()
    }

    suspend fun resolveChatUpload(id: String) = read { chatUploadedFile(it, id) }

    suspend fun projectSnapshot(): ProjectSnapshot = read { projectSnapshot(it) }

    suspend fun projectEvents(since: Long): ProjectEvents = read {
        projectEvents(it, since)
    }

    suspend fun historySnapshot(threadId: String) = read {
        historySnapshot(it, threadId)
    }

    suspend fun historyCatchUp(cursors: Map<String, HistoryCursor>) = read { token ->
        historyCatchUp(
            token,
            cursors.map { (threadId, cursor) ->
                cursor.validate()
                HistoryCatchUpRequestItem(threadId, cursor.seqId)
            },
        )
    }

    suspend fun historyRows(threadId: String, cursor: HistoryCursor) = read {
        cursor.validate()
        val query =
            if (cursor.eventId == null) HistoryRowsQueryVariant1(CanonicalZero, 50.0)
            else HistoryRowsQueryVariant2(cursor.seqId, cursor.eventId, 50.0)
        historyRows(it, threadId, query)
    }

    suspend fun chatThreadUsage(threadId: String, runIds: List<String>) = read {
        chatThreadUsage(it, threadId, ChatThreadUsageRequest(chatEventIds = runIds))
    }

    suspend fun threadDetail(threadId: String) = read { threadDetail(it, threadId) }

    suspend fun summarizeRunActivity(threadId: String, runId: String) = read {
        summarizeRunActivity(it, threadId, RunActivityRequest(runId))
    }

    suspend fun suggestFollowup(threadId: String, userEventId: String) = read {
        suggestFollowup(it, threadId, FollowupSuggestionRequest(userEventId))
    }

    suspend fun createConversationShare(
        threadId: String,
        request: CreateConversationShareRequest,
    ) =
        write(201) {
            createConversationShare(it, threadId, request)
        }

    suspend fun conversationShareVisibility(id: String) = read {
        conversationShareVisibility(it, id)
    }

    suspend fun updateConversationShareVisibility(
        id: String,
        request: UpdateConversationShareVisibilityRequest,
    ) = write {
        updateConversationShareVisibility(it, id, request)
    }

    suspend fun relatedCreatedChats(threadId: String) = read {
        relatedCreatedChats(it, threadId)
    }

    suspend fun relatedCommunicatingChats(threadId: String) = read {
        relatedCommunicatingChats(it, threadId)
    }

    suspend fun searchChatMessages(keyword: String) = read {
        searchChatMessages(it, keyword)
    }

    suspend fun markRead(threadId: String, throughEventId: String? = null) = write {
        markRead(it, threadId, throughEventId)
    }

    suspend fun markUnread(threadId: String) = write { markUnread(it, threadId) }

    suspend fun markAllRead() = writeNoContent { markAllRead(it, MarkAllReadRequest) }

    suspend fun setMuted(threadId: String, muted: Boolean, eventId: String) {
        writeNoContent {
            if (muted) muteThread(it, threadId, eventId) else unmuteThread(it, threadId, eventId)
        }
    }

    suspend fun setArchived(threadId: String, archived: Boolean, eventId: String) {
        writeNoContent {
            if (archived) archiveThread(it, threadId, eventId)
            else unarchiveThread(it, threadId, eventId)
        }
    }

    suspend fun deleteThread(threadId: String, eventId: String) {
        writeNoContent { deleteThread(it, threadId, eventId) }
    }

    suspend fun createProject(projectId: String, name: String, fromThreadId: String?) =
        write(201) {
            createProject(
                it,
                CreateProjectRequest(
                    id = projectId,
                    eventId = projectId,
                    name = name,
                    fromThreadId = fromThreadId,
                ),
            )
        }

    suspend fun projectDetail(projectId: String) = read { projectDetail(it, projectId) }

    suspend fun renameProject(projectId: String, name: String, eventId: String) = write {
        renameProject(it, projectId, RenameProjectRequest(eventId = eventId, name = name))
    }

    suspend fun setProjectArchived(projectId: String, archived: Boolean, eventId: String) = write {
        renameProject(it, projectId, RenameProjectRequest(eventId = eventId, archived = archived))
    }

    suspend fun reorderProject(projectId: String, request: ReorderProjectRequest) {
        writeNoContent { reorderProject(it, projectId, request) }
    }

    suspend fun moveThreadToProject(threadId: String, projectId: String?, eventId: String) {
        val membership = write {
            moveThreadToProject(it, threadId, MoveThreadToProjectRequest(eventId, projectId))
        }
        if (membership.threadId != threadId || membership.projectId != projectId)
            throw ApiFailure.IncompatibleResponse()
    }

    suspend fun deleteProject(projectId: String, eventId: String) {
        writeNoContent { deleteProject(it, projectId, DeleteProjectRequest(eventId)) }
    }

    suspend fun renameThread(threadId: String, title: String, eventId: String) {
        writeNoContent { renameThread(it, threadId, RenameThreadRequest(title, eventId)) }
    }

    suspend fun setThreadModel(threadId: String, request: SetThreadModelRequest) {
        writeNoContent { setThreadModel(it, threadId, request) }
    }

    suspend fun setPinned(threadId: String, pinOrder: String?, eventId: String) {
        writeNoContent {
            if (pinOrder != null) pinThread(it, threadId, eventId, pinOrder)
            else unpinThread(it, threadId, eventId)
        }
    }

    suspend fun reorderPinnedThread(threadId: String, pinOrder: String, eventId: String) {
        writeNoContent {
            reorderPinnedThread(it, threadId, ReorderPinnedThreadRequest(pinOrder, eventId))
        }
    }

    suspend fun <T> read(request: suspend CanonicalApi.(String) -> Response<T>): T =
        transport.read(service, request)

    suspend fun <T> write(request: suspend CanonicalApi.(String) -> Response<T>): T =
        write(200, request)

    private suspend fun <T> write(
        success: Int,
        request: suspend CanonicalApi.(String) -> Response<T>,
    ): T = transport.write(service, success, request)

    private suspend fun writeNoContent(request: suspend CanonicalApi.(String) -> Response<Unit>) {
        transport.writeNoContent(service, request)
    }

    override fun close() {
        if (ownsTransport) transport.close()
    }
}
