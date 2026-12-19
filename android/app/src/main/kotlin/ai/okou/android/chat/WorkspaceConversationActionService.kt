package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ApplyBrowserAuthorizationRequest
import ai.okou.android.api.generated.BrowserAuthorizationRequest
import ai.okou.android.settings.ModelAccountSubscription
import ai.okou.android.settings.SubscriptionResetResult
import ai.okou.android.settings.WorkspaceBillingSummary

internal sealed interface ConversationWorkspaceRequest {
    data class Browser(val token: String, val threadId: String, val prompt: String?) :
        ConversationWorkspaceRequest

    data class Reset(val accountId: String, val idempotencyKey: String) :
        ConversationWorkspaceRequest
}

class WorkspaceConversationActionService
internal constructor(
    private val api: ApiClient,
    private val readBilling: suspend () -> WorkspaceBillingSummary,
    private val readSubscription: suspend (String) -> ModelAccountSubscription,
    private val resetSubscription: suspend (String, String) -> SubscriptionResetResult,
) : BrowserAuthorizationService, CodexResetService {
    internal suspend fun handoff(request: ConversationHandoff) =
        api.readHandoff(request, readBilling)

    override suspend fun browserRequest(token: String): BrowserAuthorizationRequest = api.read {
        browserAuthorizationRequest(it, token)
    }

    override suspend fun allowBrowser(token: String) {
        api.write { applyBrowserAuthorizationRequest(it, token, ApplyBrowserAuthorizationRequest) }
    }

    override suspend fun subscription(accountId: String): ModelAccountSubscription =
        readSubscription(accountId)

    override suspend fun resetSubscription(
        accountId: String,
        idempotencyKey: String,
    ): SubscriptionResetResult = resetSubscription.invoke(accountId, idempotencyKey)
}

internal fun ApiFailure.targetUnavailable(): Boolean =
    this is ApiFailure.Http && status in setOf(403, 404, 410)
