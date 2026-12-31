package ai.okou.android.settings

interface AssistantRecoveryService {
    suspend fun userModels(): UserModelCatalog

    suspend fun recoverySubscriptions(): ModelAccountSubscriptions

    suspend fun recoveryBilling(): WorkspaceBillingSummary

    suspend fun resetSubscription(
        accountId: String,
        idempotencyKey: String,
    ): SubscriptionResetResult
}
