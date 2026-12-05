package ai.okou.android.chat

import ai.okou.android.api.generated.RecoveryBilling
import ai.okou.android.api.generated.RecoverySubscriptions
import ai.okou.android.api.generated.ResetSubscriptionResult
import ai.okou.android.api.generated.UserModels

interface AssistantRecoveryService {
    suspend fun userModels(): UserModels

    suspend fun recoverySubscriptions(): RecoverySubscriptions

    suspend fun recoveryBilling(): RecoveryBilling

    suspend fun resetSubscription(
        accountId: String,
        idempotencyKey: String,
    ): ResetSubscriptionResult
}
