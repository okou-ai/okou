package ai.okou.android.chat

import ai.okou.android.api.generated.ReadState

/** Explicit reads cover the thread, displayed reads stop at the acknowledged event. */
interface ChatReadWriter {
    suspend fun markRead(threadId: String, throughEventId: String? = null): ReadState
}

interface ChatReadMutationService : ChatReadWriter {
    suspend fun markUnread(threadId: String): ReadState

    suspend fun markAllRead()
}
