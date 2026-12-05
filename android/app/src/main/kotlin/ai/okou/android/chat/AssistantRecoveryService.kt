package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.EnabledFeatureSwitches
import ai.okou.android.api.generated.RecoveryBilling
import ai.okou.android.api.generated.RecoverySubscriptions
import ai.okou.android.api.generated.ResetSubscriptionResult
import ai.okou.android.api.generated.UserModels

interface AssistantRecoveryService {
    suspend fun userModels(): UserModels

    suspend fun featureSwitches(): EnabledFeatureSwitches

    suspend fun recoverySubscriptions(): RecoverySubscriptions

    suspend fun recoveryBilling(): RecoveryBilling

    suspend fun resetSubscription(
        accountId: String,
        idempotencyKey: String,
    ): ResetSubscriptionResult
}

internal suspend fun AssistantRecoveryService.readGoogleAiPilot(): Boolean =
    try {
        "_geminiAntigravity" in featureSwitches().enabled
    } catch (failure: ApiFailure) {
        if (
            failure is ApiFailure.Unauthenticated ||
                failure is ApiFailure.UpdateRequired ||
                failure is ApiFailure.Http && failure.status == 401
        )
            throw failure
        false
    }
