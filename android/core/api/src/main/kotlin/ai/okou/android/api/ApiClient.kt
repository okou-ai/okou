package ai.okou.android.api

import ai.okou.android.api.generated.ActivateModelAccountRequest
import ai.okou.android.api.generated.CanonicalApi
import ai.okou.android.api.generated.CanonicalZero
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.ChatThreadUsageRequest
import ai.okou.android.api.generated.ComposerDraft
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
import ai.okou.android.api.generated.InitializePreferencesRequest
import ai.okou.android.api.generated.MailReviewItem
import ai.okou.android.api.generated.MarkAllReadRequest
import ai.okou.android.api.generated.MoveThreadToProjectRequest
import ai.okou.android.api.generated.Organization
import ai.okou.android.api.generated.PersonalInstructions
import ai.okou.android.api.generated.ProjectEvents
import ai.okou.android.api.generated.ProjectSnapshot
import ai.okou.android.api.generated.RenameProjectRequest
import ai.okou.android.api.generated.RenameThreadRequest
import ai.okou.android.api.generated.ReorderPinnedThreadRequest
import ai.okou.android.api.generated.ReorderProjectRequest
import ai.okou.android.api.generated.RunActivityRequest
import ai.okou.android.api.generated.SaveThreadDraft
import ai.okou.android.api.generated.SaveWorkspaceDraft
import ai.okou.android.api.generated.SendMailDraftsRequest
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.SetMorningBriefPreference
import ai.okou.android.api.generated.SetProactiveSuggestionsPreference
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.SubscriptionTokenUsageQuery
import ai.okou.android.api.generated.UpdateConversationShareVisibilityRequest
import ai.okou.android.api.generated.UpdateDefaultModelPreference
import ai.okou.android.api.generated.UpdateEmailSubscriptionRequest
import ai.okou.android.api.generated.UpdateForYouSources
import ai.okou.android.api.generated.UpdateInstructionsRequest
import ai.okou.android.api.generated.UpdatePreferencesRequest
import ai.okou.android.api.generated.UsageSubscriptionTokens
import ai.okou.android.api.generated.UserPreferences
import ai.okou.android.api.generated.forYouCards
import ai.okou.android.api.generated.forYouSummary
import ai.okou.android.api.generated.historyRows
import ai.okou.android.api.generated.subscriptionTokenUsage
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.ServerDraftTarget
import java.io.Closeable
import java.io.File
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.HttpUrl
import okhttp3.MultipartBody
import okhttp3.ResponseBody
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

    suspend fun composerWorkflows() = read { composerWorkflows(it) }

    suspend fun recentComposerWorkflows() = read {
        recentComposerWorkflows(it)
    }
        .workflowIds
        .orEmpty()

    suspend fun recordComposerWorkflowUse(ids: List<String>) = write {
        recordComposerWorkflowUse(
            it,
            ai.okou.android.api.generated.RecordComposerWorkflowUseRequest(ids),
        )
    }
        .workflowIds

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

    suspend fun personalInstructions(): PersonalInstructions = read {
        personalInstructions(it)
    }

    suspend fun updatePersonalInstructions(body: UpdateInstructionsRequest): PersonalInstructions =
        write {
            updatePersonalInstructions(it, body)
        }

    suspend fun chatSnapshot(): ChatSnapshot = read { chatSnapshot(it) }

    suspend fun chatEvents(since: Long?): ChatEvents = read { chatEvents(it, since) }

    suspend fun indicators(): Indicators = read { indicators(it) }

    suspend fun draftThreadIds(): List<String> = read { chatDraftIndex(it) }.draftThreadIds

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
                    transport.json.decodeFromJsonElement<SaveThreadDraft>(body),
                )
            else
                saveWorkspaceDraft(
                    it,
                    transport.json.decodeFromJsonElement<SaveWorkspaceDraft>(body),
                )
        }
    }

    suspend fun commitDraft(target: ServerDraftTarget, body: JsonObject): DraftReceipt =
        transport
            .sendWrite(service, 200, renewOnUnauthorized = false) {
                if (target.threadId != null)
                    syncThreadDraft(
                        it,
                        target.threadId,
                        transport.json.decodeFromJsonElement<SaveThreadDraft>(body),
                    )
                else
                    syncWorkspaceDraft(
                        it,
                        transport.json.decodeFromJsonElement<SaveWorkspaceDraft>(body),
                    )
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

    suspend fun userModels() = read { userModels(it) }

    suspend fun recoverySubscriptions() = read { recoverySubscriptions(it) }

    suspend fun recoveryBilling() = read { recoveryBilling(it) }

    suspend fun usagePackCredits() = read { usagePackCredits(it) }

    suspend fun subscriptionTokenUsage(
        query: SubscriptionTokenUsageQuery,
    ): UsageSubscriptionTokens = read {
        subscriptionTokenUsage(it, query)
    }

    suspend fun activateModelAccount(accountId: String) = write {
        activateModelAccount(it, accountId, ActivateModelAccountRequest)
    }

    suspend fun resetSubscription(accountId: String, idempotencyKey: String) = write {
        resetSubscription(
            it,
            accountId,
            ai.okou.android.api.generated.ResetSubscriptionRequest(idempotencyKey),
        )
    }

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

    suspend fun preferences(): UserPreferences = read { preferences(it) }

    suspend fun updateDefaultModelPreference(update: UpdateDefaultModelPreference) = write {
        updateDefaultModelPreference(it, update)
    }

    suspend fun emailSubscription() = read { emailSubscription(it) }

    suspend fun updateEmailSubscription(subscribed: Boolean) = write {
        updateEmailSubscription(it, UpdateEmailSubscriptionRequest(subscribed))
    }

    suspend fun featureSwitches() = read { enabledFeatureSwitches(it) }

    suspend fun labFeatureSwitches() = read { labFeatureSwitches(it) }

    suspend fun updateFeatureSwitches(switches: Map<String, Boolean>) = write {
        updateFeatureSwitches(
            it,
            ai.okou.android.api.generated.UpdateFeatureSwitchesRequest(switches),
        )
    }

    suspend fun resetFeatureSwitches() = write { resetFeatureSwitches(it) }

    suspend fun morningBriefPreference() = read { morningBriefPreference(it) }

    suspend fun setMorningBriefPreference(enabled: Boolean) = write {
        updateMorningBriefPreference(it, SetMorningBriefPreference(enabled))
    }

    suspend fun proactiveSuggestionsPreference() = read {
        proactiveSuggestionsPreference(it)
    }

    suspend fun setProactiveSuggestionsWithFeed(enabled: Boolean) = write {
        updateProactiveSuggestionsWithFeed(it, SetProactiveSuggestionsPreference(enabled))
    }

    suspend fun forYouSources() = read { forYouSources(it) }

    suspend fun updateForYouSources(patch: UpdateForYouSources) = write {
        updateForYouSources(it, patch)
    }

    suspend fun initializePreferences(body: InitializePreferencesRequest): UserPreferences = write {
        initializePreferences(it, body)
    }

    suspend fun updatePreferences(body: UpdatePreferencesRequest): UserPreferences = write {
        updatePreferences(it, body)
    }

    suspend fun <T> read(request: suspend CanonicalApi.(String) -> Response<T>): T =
        transport.read(service, request)

    suspend fun <T> write(request: suspend CanonicalApi.(String) -> Response<T>): T =
        write(200, request)

    suspend fun getMailDraft(id: String) = read { mailDraft(it, id) }

    suspend fun getMailDraftBatch(id: String) = read { mailDraftBatch(it, id) }

    suspend fun reviewMailDraftBatch(id: String, onItem: suspend (MailReviewItem) -> Unit) {
        coroutineScope {
            val items = Channel<MailReviewItem>(Channel.BUFFERED)
            val producer = launch {
                var failure: Throwable? = null
                try {
                    read { token ->
                        val request = reviewMailDraftBatch(token, id).request()
                        transport.executeRead(request) { response ->
                            if (response.code != 200) throw ApiFailure.IncompatibleResponse()
                            val source = checkNotNull(response.body).source()
                            while (true) {
                                val line = source.readUtf8Line() ?: break
                                if (line.isBlank()) continue
                                val item =
                                    transport.json.decodeFromString(
                                        MailReviewItem.serializer(),
                                        line,
                                    )
                                if (items.trySendBlocking(item).isClosed) break
                            }
                            Response.success(Unit)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: ApiFailure) {
                    failure = error
                } finally {
                    items.close(failure)
                }
            }
            try {
                for (item in items) {
                    onItem(item)
                }
            } finally {
                items.cancel()
                producer.cancel()
            }
        }
    }

    suspend fun submitMailDraft(id: String) = write { sendMailDraft(it, id) }

    suspend fun submitMailDrafts(ids: List<String>) = write {
        sendMailDrafts(it, SendMailDraftsRequest(ids))
    }

    suspend fun discardMailDraft(id: String) = writeNoContent { deleteMailDraft(it, id) }

    suspend fun getMailDraftPart(id: String, partId: String, limit: Long): ByteArray =
        readMailDraftPart(id, partId, limit) { it.bytes() }

    suspend fun copyMailDraftPart(id: String, partId: String, file: File, limit: Long) {
        withContext(transport.dispatcher) {
            file.outputStream().use { output ->
                readMailDraftPart(id, partId, limit) { body -> body.byteStream().copyTo(output) }
            }
        }
    }

    private suspend fun <T> readMailDraftPart(
        id: String,
        partId: String,
        limit: Long,
        consume: (ResponseBody) -> T,
    ): T = read { token ->
        val request = mailDraftPart(token, id, partId).request()
        // Keep cancellation active while the binary body is being consumed.
        transport.executeRead(request) { response ->
            if (response.code != 200) throw ApiFailure.IncompatibleResponse()
            val body = checkNotNull(response.body)
            val result =
                try {
                    body.bounded(limit).use(consume)
                } catch (_: ResponseLimitExceeded) {
                    throw ApiFailure.IncompatibleResponse()
                }
            Response.success(result)
        }
    }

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
