package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ApplyBrowserAuthorizationRequest
import ai.okou.android.api.generated.BrowserAuthorizationRequest

internal sealed interface ConversationWorkspaceRequest {
    data class Browser(val token: String, val threadId: String, val prompt: String?) :
        ConversationWorkspaceRequest

    data class Reset(val accountId: String, val idempotencyKey: String) :
        ConversationWorkspaceRequest
}

class WorkspaceConversationActionService internal constructor(private val api: ApiClient) :
    BrowserAuthorizationService, CodexResetService {
    internal suspend fun handoff(request: ConversationHandoff) = api.readHandoff(request)

    override suspend fun browserRequest(token: String): BrowserAuthorizationRequest = api.read {
        browserAuthorizationRequest(it, token)
    }

    override suspend fun allowBrowser(token: String) {
        api.write { applyBrowserAuthorizationRequest(it, token, ApplyBrowserAuthorizationRequest) }
    }

    override suspend fun subscription(accountId: String) = api.read {
        personalSubscription(it, accountId)
    }

    override suspend fun resetSubscription(accountId: String, idempotencyKey: String) =
        api.resetSubscription(accountId, idempotencyKey)
}

internal fun ApiFailure.targetUnavailable(): Boolean =
    this is ApiFailure.Http && status in setOf(403, 404, 410)
