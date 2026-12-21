package ai.okou.android.chat

import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail

interface ConversationHistoryService : ConversationHistoryReader {
    val responseFeedback: ResponseFeedbackService?
        get() = null

    suspend fun threadDetail(threadId: String): ThreadDetail

    suspend fun markRead(threadId: String, throughEventId: String? = null): ReadState

    suspend fun summarizeRunActivity(threadId: String, runId: String): String? = null

    /** The follow-up for a completed user input key, or null when none is available for it. */
    suspend fun suggestFollowup(threadId: String, userEventId: String): ConversationFollowup? = null
}
