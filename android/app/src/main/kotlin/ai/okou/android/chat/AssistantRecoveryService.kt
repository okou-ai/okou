package ai.okou.android.chat

import ai.okou.android.settings.ModelAccountSubscriptions
import ai.okou.android.settings.SubscriptionResetResult
import ai.okou.android.settings.UserModelCatalog
import ai.okou.android.settings.WorkspaceBillingSummary

interface AssistantRecoveryService {
    suspend fun userModels(): UserModelCatalog

    suspend fun recoverySubscriptions(): ModelAccountSubscriptions

    suspend fun recoveryBilling(): WorkspaceBillingSummary

    suspend fun resetSubscription(
        accountId: String,
        idempotencyKey: String,
    ): SubscriptionResetResult
}
