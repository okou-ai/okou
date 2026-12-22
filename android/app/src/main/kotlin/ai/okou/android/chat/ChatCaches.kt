package ai.okou.android.chat

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job

/** Consumers share a workspace lease. Only the workspace can retire it. */
internal interface ChatListCache {
    val databaseEpoch: Long

    suspend fun load(): CachedChats?

    suspend fun saveWithEpoch(checkpoint: ChatCheckpoint, confirmedAt: Long): Long?

    suspend fun renewChatConfirmation(saved: CachedChats)

    suspend fun loadUnread(): CachedUnread?

    suspend fun saveUnread(snapshot: CachedUnread): Boolean
}

internal interface ProjectListCache {
    val databaseEpoch: Long

    suspend fun loadProjects(): CachedProjects?

    suspend fun saveProjectsWithEpoch(checkpoint: ProjectCheckpoint, confirmedAt: Long): Long?
}

internal interface ConversationHistoryCache {
    suspend fun loadReadingAnchor(threadId: String): ConversationAnchor?

    suspend fun saveReadingAnchor(threadId: String, anchor: ConversationAnchor?): Boolean

    fun pendingWarmWrite(threadId: String): Deferred<Set<String>>?

    fun trackPendingHistory(history: CachedHistory, baseline: CachedHistory?): PendingHistory

    suspend fun restoreHistory(
        threadId: String,
        retained: CachedHistory?,
        pending: PendingHistory?,
    ): CachedHistory?

    suspend fun loadHistory(threadId: String, minimum: HistoryCursor? = null): CachedHistory?

    suspend fun saveHistory(
        checkpoint: HistoryCheckpoint,
        confirmedAt: Long,
        baseline: CachedHistory? = null,
    ): CachedHistory?

    fun beginHistoryRead(threadId: String): HistoryReadRequest

    fun beginDetailRead(threadId: String): HistoryReadRequest

    fun isDetailAccessSuperseded(request: HistoryReadRequest): Boolean

    fun acceptsHistoryRead(threadId: String, request: HistoryReadRequest): Boolean

    fun confirmAccess(threadId: String, request: HistoryReadRequest)

    suspend fun deleteHistory(
        threadId: String,
        expected: HistoryReadRequest? = null,
        precedingPositionWrite: Job? = null,
        onAccepted: () -> Unit = {},
    )
}

internal interface ChatHistoryWarmingCache {
    suspend fun historyBaselines(threadIds: List<String>): Map<String, HistoryWarmBaseline>

    fun beginRecoveryRequest(
        previous: HistoryWarmBaseline,
        startsSnapshot: Boolean,
    ): HistoryWarmBaseline

    suspend fun appendWarmedHistories(
        expected: Map<String, HistoryWarmBaseline>,
        events: Map<String, List<HistoryEvent>>,
        confirmedAt: Long,
        selected: () -> String?,
    )

    suspend fun saveWarmedHistory(
        checkpoint: HistoryCheckpoint,
        confirmedAt: Long,
        expected: HistoryWarmBaseline,
        selected: () -> String?,
    )
}
