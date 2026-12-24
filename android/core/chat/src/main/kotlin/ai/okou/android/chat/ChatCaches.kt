package ai.okou.android.chat

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.serialization.Serializable

data class CachedChats(
    val checkpoint: ChatCheckpoint,
    val confirmedAt: Long,
    val databaseEpoch: Long = 0,
)

data class CachedProjects(
    val checkpoint: ProjectCheckpoint,
    val confirmedAt: Long,
    val hasArchiveMetadata: Boolean,
    val rows: List<ConfirmedProject>? = null,
    val databaseEpoch: Long = 0,
)

class HistoryCacheRevision(val threadId: String, val databaseEpoch: Long)

class HistoryReadRequest(
    val order: Long,
    val detailOnly: Boolean,
    val detailThreadId: String? = null,
)

// Even a chat with no stored rows belongs to a request. Local read failures and database
// recovery can invalidate an incremental cursor, but cannot reconfirm access.
class HistoryWarmBaseline(
    val threadId: String,
    val cursor: HistoryCursor?,
    val request: HistoryReadRequest,
    val canPublish: Boolean = true,
) {
    // An absent history and a confirmed empty history both fetch from the beginning.
    val requestCursor = cursor ?: HistoryCursor()

    // Two warmers can read the same WAL snapshot. If one has since committed, the
    // other can continue only where its validated rows include that exact cursor.
    fun continuationIndex(current: HistoryCursor?, rows: List<HistoryEvent>): Int? {
        if (current == null) return if (cursor == null) 0 else null
        if (current == requestCursor) return 0
        val start = firstHistoryRowAfter(rows, current.seqId)
        val overlap = rows.getOrNull(start - 1) ?: return null
        return start.takeIf { overlap.seqId == current.seqId && overlap.id == current.eventId }
    }
}

/** The message can start past the reading edge when a status row is partially visible below it. */
@Serializable data class ConversationAnchor(val eventId: String, val offsetDp: Float)

data class CachedHistory(
    val checkpoint: HistoryCheckpoint,
    val confirmedAt: Long,
    val cacheRevision: HistoryCacheRevision? = null,
)

// The observation can expire while a save is outstanding. It cannot certify the unsaved rows.
class PendingHistory(val history: CachedHistory, val observed: HistoryCacheRevision)

@Serializable data class CachedUnread(val confirmedAt: Long, val unreadAt: Map<String, String>)

fun firstHistoryRowAfter(rows: List<HistoryEvent>, seqId: Long): Int {
    if (rows.isEmpty() || rows.last().seqId <= seqId) return rows.size
    var lo = 0
    var hi = rows.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (rows[mid].seqId <= seqId) lo = mid + 1 else hi = mid
    }
    return lo
}

/** Consumers share a workspace lease. Only the workspace can retire it. */
interface ChatListCache {
    val databaseEpoch: Long

    suspend fun load(): CachedChats?

    suspend fun saveWithEpoch(checkpoint: ChatCheckpoint, confirmedAt: Long): Long?

    suspend fun renewChatConfirmation(saved: CachedChats)

    suspend fun loadUnread(): CachedUnread?

    suspend fun saveUnread(snapshot: CachedUnread): Boolean
}

interface ProjectListCache {
    val databaseEpoch: Long

    suspend fun loadProjects(): CachedProjects?

    suspend fun saveProjectsWithEpoch(checkpoint: ProjectCheckpoint, confirmedAt: Long): Long?
}

interface ConversationHistoryCache {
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

interface ChatHistoryWarmingCache {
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
