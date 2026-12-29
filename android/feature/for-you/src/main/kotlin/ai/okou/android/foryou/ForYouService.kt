package ai.okou.android.foryou

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatThreadMetadata
import ai.okou.android.api.generated.ForYouCards
import ai.okou.android.api.generated.ForYouConsumeRequest
import ai.okou.android.api.generated.ForYouFeedbackRequest

interface ForYouService {
    suspend fun unreadCount(): Long

    suspend fun cards(): ForYouCards

    suspend fun reflection(): String?

    suspend fun markRead(id: String)

    suspend fun source(id: String): ChatThreadMetadata?

    suspend fun consume(id: String, request: ForYouConsumeRequest)

    suspend fun feedback(id: String, request: ForYouFeedbackRequest)

    suspend fun dismissEvent(id: String)

    suspend fun enableAutomation(id: String)
}

class CanonicalForYouService(
    private val api: ApiClient,
    private val enableAutomationAction: suspend (String) -> Unit,
) : ForYouService {
    override suspend fun unreadCount() = api.forYouUnreadCount()

    override suspend fun cards() = api.forYouCards()

    override suspend fun reflection() = api.forYouReflection()?.takeIf { it.isNotBlank() }

    override suspend fun markRead(id: String) {
        api.markForYouRead(id)
    }

    override suspend fun source(id: String): ChatThreadMetadata? =
        try {
            api.chatThreadMetadata(id).also {
                if (it.id != id) throw ApiFailure.IncompatibleResponse()
            }
        } catch (error: ApiFailure.Http) {
            if (error.status == 404) null else throw error
        }

    override suspend fun consume(id: String, request: ForYouConsumeRequest) {
        api.forYouConsume(id, request)
    }

    override suspend fun feedback(id: String, request: ForYouFeedbackRequest) {
        api.forYouFeedback(id, request)
    }

    override suspend fun dismissEvent(id: String) {
        api.dismissForYouEvent(id)
    }

    override suspend fun enableAutomation(id: String) {
        enableAutomationAction(id)
    }
}
