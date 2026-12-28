package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.settings.CodexResetService
import ai.okou.android.settings.ModelAccountSubscription
import ai.okou.android.settings.SubscriptionResetResult
import ai.okou.android.settings.WorkspaceBillingSummary

class WorkspaceConversationActionService
internal constructor(
    internal val api: ApiClient,
    internal val readBilling: suspend () -> WorkspaceBillingSummary,
    private val readSubscription: suspend (String) -> ModelAccountSubscription,
    private val resetSubscription: suspend (String, String) -> SubscriptionResetResult,
) : CodexResetService {
    override suspend fun subscription(accountId: String): ModelAccountSubscription =
        readSubscription(accountId)

    override suspend fun resetSubscription(
        accountId: String,
        idempotencyKey: String,
    ): SubscriptionResetResult = resetSubscription.invoke(accountId, idempotencyKey)
}
