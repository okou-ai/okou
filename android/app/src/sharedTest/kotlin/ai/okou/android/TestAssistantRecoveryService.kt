package ai.okou.android

import ai.okou.android.api.generated.EnabledFeatureSwitches
import ai.okou.android.api.generated.RecoveryBilling
import ai.okou.android.api.generated.RecoverySubscriptions
import ai.okou.android.api.generated.ResetSubscriptionResult
import ai.okou.android.api.generated.UserModels
import ai.okou.android.chat.AssistantRecoveryService

class TestAssistantRecoveryService : AssistantRecoveryService {
    override suspend fun userModels(): UserModels = error("No recovery backend in this fixture")

    override suspend fun featureSwitches(): EnabledFeatureSwitches =
        error("No recovery backend in this fixture")

    override suspend fun recoverySubscriptions(): RecoverySubscriptions =
        error("No recovery backend in this fixture")

    override suspend fun recoveryBilling(): RecoveryBilling =
        error("No recovery backend in this fixture")

    override suspend fun resetSubscription(
        accountId: String,
        idempotencyKey: String,
    ): ResetSubscriptionResult = error("No recovery backend in this fixture")
}
