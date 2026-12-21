package ai.okou.android

import ai.okou.android.chat.AssistantRecoveryService
import ai.okou.android.settings.ModelAccountSubscriptions
import ai.okou.android.settings.SubscriptionResetResult
import ai.okou.android.settings.UserModelCatalog
import ai.okou.android.settings.WorkspaceBillingSummary

class TestAssistantRecoveryService : AssistantRecoveryService {
    override suspend fun userModels(): UserModelCatalog =
        error("No recovery backend in this fixture")

    override suspend fun recoverySubscriptions(): ModelAccountSubscriptions =
        error("No recovery backend in this fixture")

    override suspend fun recoveryBilling(): WorkspaceBillingSummary =
        error("No recovery backend in this fixture")

    override suspend fun resetSubscription(
        accountId: String,
        idempotencyKey: String,
    ): SubscriptionResetResult = error("No recovery backend in this fixture")
}
