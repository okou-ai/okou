package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.generated.CreateConversationShareRequest
import ai.okou.android.api.generated.FollowupSuggestionFollowupKind
import ai.okou.android.api.generated.FollowupSuggestionStatus
import ai.okou.android.api.generated.RunActivitySummaryStatus
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.UpdateConversationShareVisibilityRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Foreground reads, warming and control reconciliation share one workspace's clients. */
class CanonicalConversationService(
    private val api: ApiClient,
    private val transfers: SignedTransferClient,
    readWriter: ChatReadWriter,
    override val responseFeedback: ResponseFeedbackService?,
) :
    RunControlService,
    ChatHistoryWarmingService,
    ChatReadWriter by readWriter,
    ConversationRunUsageService,
    ConversationShareService {
    override suspend fun historySnapshot(threadId: String) = api.historySnapshot(threadId)

    override suspend fun historyCatchUp(cursors: Map<String, HistoryCursor>): HistoryBatch =
        withContext(Dispatchers.Default) { api.historyCatchUp(cursors).toHistoryBatch() }

    override suspend fun threadDetail(threadId: String) = api.threadDetail(threadId)

    override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage =
        withContext(Dispatchers.Default) { api.historyRows(threadId, cursor).toHistoryPage() }

    override suspend fun historyArchive(url: String): List<HistoryEvent> =
        transfers.downloadChatArchive(url, ::readHistoryNdjson)

    suspend fun searchMessages(keyword: String): List<SearchMessageHit> {
        val results = api.searchChatMessages(keyword).results
        if (results.isEmpty()) return emptyList()
        return withContext(Dispatchers.Default) {
            results.mapNotNull { result ->
                ensureActive()
                result.toSearchMessageHit()
            }
        }
    }

    override suspend fun sendControl(request: SendRequest) = api.sendInput(request)

    override suspend fun read(threadId: String, runIds: List<String>) =
        api.chatThreadUsage(threadId, runIds).runs.associate { it.runId to it.usage }

    override suspend fun summarizeRunActivity(threadId: String, runId: String): String? {
        val summary = api.summarizeRunActivity(threadId, runId)
        if (summary.runId != runId) throw ApiFailure.IncompatibleResponse()
        return summary.messages
            .firstOrNull { it.text.isNotBlank() }
            ?.text
            .takeIf { summary.status == RunActivitySummaryStatus.AVAILABLE }
    }

    override suspend fun suggestFollowup(
        threadId: String,
        userEventId: String,
    ): ConversationFollowup? {
        val suggestion =
            try {
                api.suggestFollowup(threadId, userEventId)
            } catch (refused: ApiFailure.Http) {
                // An inaccessible thread or key has no follow-up. Authentication still fails.
                if (refused.status == 403 || refused.status == 404) return null
                throw refused
            }
        if (suggestion.status != FollowupSuggestionStatus.AVAILABLE) return null
        val followup = suggestion.followup ?: return null
        return ConversationFollowup(
            followup.prompt,
            when (followup.kind) {
                FollowupSuggestionFollowupKind.TALK -> ConversationFollowupKind.Talk
                FollowupSuggestionFollowupKind.GENERATE -> ConversationFollowupKind.Generate
                FollowupSuggestionFollowupKind.WORKFLOW -> ConversationFollowupKind.Workflow
                FollowupSuggestionFollowupKind.EMAIL -> ConversationFollowupKind.Email
            },
        )
    }

    override suspend fun createConversationShare(
        threadId: String,
        request: CreateConversationShareRequest,
    ) = api.createConversationShare(threadId, request)

    override suspend fun conversationShareVisibility(id: String) =
        api.conversationShareVisibility(id)

    override suspend fun updateConversationShareVisibility(
        id: String,
        request: UpdateConversationShareVisibilityRequest,
    ) = api.updateConversationShareVisibility(id, request)
}
