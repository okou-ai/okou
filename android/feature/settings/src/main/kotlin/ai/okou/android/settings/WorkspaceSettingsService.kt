package ai.okou.android.settings

import ai.okou.android.api.generated.ActivatedModelAccount
import ai.okou.android.api.generated.DefaultModelPreference
import ai.okou.android.api.generated.DeletedFeatureSwitches
import ai.okou.android.api.generated.EmailSubscription
import ai.okou.android.api.generated.EmailSubscriptionUpdate
import ai.okou.android.api.generated.EnabledFeatureSwitches
import ai.okou.android.api.generated.FeatureSwitches
import ai.okou.android.api.generated.LabFeatureSwitches
import ai.okou.android.api.generated.RecoveryBilling
import ai.okou.android.api.generated.RecoverySubscriptions
import ai.okou.android.api.generated.ResetSubscriptionResult
import ai.okou.android.api.generated.SubscriptionTokenUsageQuery
import ai.okou.android.api.generated.UpdateDefaultModelPreference
import ai.okou.android.api.generated.UsagePackCredits
import ai.okou.android.api.generated.UsageSubscriptionTokens
import ai.okou.android.api.generated.UserModels

interface DefaultModelService {
    suspend fun userModels(): UserModels

    suspend fun updateDefaultModelPreference(
        update: UpdateDefaultModelPreference,
    ): DefaultModelPreference
}

interface EmailSubscriptionService {
    suspend fun emailSubscription(): EmailSubscription

    suspend fun updateEmailSubscription(subscribed: Boolean): EmailSubscriptionUpdate
}

interface FeatureSwitchService {
    suspend fun labFeatureSwitches(): LabFeatureSwitches

    suspend fun updateFeatureSwitches(switches: Map<String, Boolean>): FeatureSwitches

    suspend fun resetFeatureSwitches(): DeletedFeatureSwitches
}

interface ModelUsageService {
    suspend fun subscriptionTokenUsage(query: SubscriptionTokenUsageQuery): UsageSubscriptionTokens
}

interface WorkspaceSettingsService :
    DefaultModelService, EmailSubscriptionService, FeatureSwitchService, ModelUsageService {
    val proactivePreferences: ProactivePreferencesService?
        get() = null

    val builtInTools: BuiltInToolsService?
        get() = null

    suspend fun usagePackCredits(): UsagePackCredits

    suspend fun recoveryBilling(): RecoveryBilling

    suspend fun recoverySubscriptions(): RecoverySubscriptions

    suspend fun activateModelAccount(accountId: String): ActivatedModelAccount

    suspend fun resetSubscription(
        accountId: String,
        idempotencyKey: String,
    ): ResetSubscriptionResult

    suspend fun featureSwitches(): EnabledFeatureSwitches
}
