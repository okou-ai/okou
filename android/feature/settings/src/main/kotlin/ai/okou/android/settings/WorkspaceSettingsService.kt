package ai.okou.android.settings

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.settings.ActivateModelAccountRequest
import ai.okou.android.api.generated.settings.ActivatedModelAccount
import ai.okou.android.api.generated.settings.DefaultModelPreference as WireDefaultModelPreference
import ai.okou.android.api.generated.settings.DefaultModelPreferenceModelSettingsValueEffort
import ai.okou.android.api.generated.settings.DefaultModelPreferenceServiceTier
import ai.okou.android.api.generated.settings.EmailSubscription as WireEmailSubscription
import ai.okou.android.api.generated.settings.EmailSubscriptionDeliveryStatus
import ai.okou.android.api.generated.settings.EmailSubscriptionUpdate as WireEmailSubscriptionUpdate
import ai.okou.android.api.generated.settings.EnabledFeatureSwitches as WireEnabledFeatureSwitches
import ai.okou.android.api.generated.settings.FeatureSwitches as WireFeatureSwitches
import ai.okou.android.api.generated.settings.LabFeatureSwitches
import ai.okou.android.api.generated.settings.LabFeatureSwitchesItemsItem
import ai.okou.android.api.generated.settings.LabFeatureSwitchesItemsItemRolloutStage
import ai.okou.android.api.generated.settings.RecoveryBilling
import ai.okou.android.api.generated.settings.RecoveryBillingAutoRecharge
import ai.okou.android.api.generated.settings.RecoveryBillingAutoRechargeDisabledReason
import ai.okou.android.api.generated.settings.RecoveryBillingCreditBreakdownItem
import ai.okou.android.api.generated.settings.RecoveryBillingCreditBreakdownItemCategory
import ai.okou.android.api.generated.settings.RecoveryBillingCreditBreakdownItemTier
import ai.okou.android.api.generated.settings.RecoveryBillingCreditGrantsItem
import ai.okou.android.api.generated.settings.RecoverySubscriptions
import ai.okou.android.api.generated.settings.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.settings.RecoverySubscriptionsSubscriptionsItemFramework
import ai.okou.android.api.generated.settings.RecoverySubscriptionsSubscriptionsItemSubscriptionCredits
import ai.okou.android.api.generated.settings.RecoverySubscriptionsSubscriptionsItemSubscriptionUsage
import ai.okou.android.api.generated.settings.RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour
import ai.okou.android.api.generated.settings.RecoverySubscriptionsSubscriptionsItemSubscriptionUsageModelWindowsItem
import ai.okou.android.api.generated.settings.RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly
import ai.okou.android.api.generated.settings.RecoverySubscriptionsSubscriptionsItemType
import ai.okou.android.api.generated.settings.ResetSubscriptionRequest
import ai.okou.android.api.generated.settings.ResetSubscriptionResult as WireResetSubscriptionResult
import ai.okou.android.api.generated.settings.ResetSubscriptionResultOutcome
import ai.okou.android.api.generated.settings.SettingsApi
import ai.okou.android.api.generated.settings.SubscriptionTokenUsageQuery
import ai.okou.android.api.generated.settings.SubscriptionTokenUsageQueryRange
import ai.okou.android.api.generated.settings.UpdateDefaultModelPreference
import ai.okou.android.api.generated.settings.UpdateDefaultModelPreferenceModelSettingsPatch
import ai.okou.android.api.generated.settings.UpdateDefaultModelPreferenceModelSettingsPatchEffort
import ai.okou.android.api.generated.settings.UpdateDefaultModelPreferenceServiceTier
import ai.okou.android.api.generated.settings.UpdateEmailSubscriptionRequest
import ai.okou.android.api.generated.settings.UpdateFeatureSwitchesRequest
import ai.okou.android.api.generated.settings.UsageMembers
import ai.okou.android.api.generated.settings.UsageMembersMembersItem
import ai.okou.android.api.generated.settings.UsageMembersMembersItemBreakdownItem
import ai.okou.android.api.generated.settings.UsageMembersMembersItemBreakdownItemKind
import ai.okou.android.api.generated.settings.UsageMembersMembersItemBreakdownItemProvidersItem
import ai.okou.android.api.generated.settings.UsageMembersMembersItemBreakdownItemProvidersItemUsageKindsItem
import ai.okou.android.api.generated.settings.UsageMembersPeriod
import ai.okou.android.api.generated.settings.UsageMembersQuery
import ai.okou.android.api.generated.settings.UsageMembersQueryRange
import ai.okou.android.api.generated.settings.UsagePackCredits as WireUsagePackCredits
import ai.okou.android.api.generated.settings.UsagePackCreditsCreditGrantsItem
import ai.okou.android.api.generated.settings.UsagePackCreditsCreditGrantsItemGrantType
import ai.okou.android.api.generated.settings.UsagePackCreditsMemberCreditsItem
import ai.okou.android.api.generated.settings.UsagePackCreditsMemberCreditsItemCreditGrantsItem
import ai.okou.android.api.generated.settings.UsagePackCreditsMemberCreditsItemCreditGrantsItemGrantType
import ai.okou.android.api.generated.settings.UsageRecord
import ai.okou.android.api.generated.settings.UsageRecordPagination
import ai.okou.android.api.generated.settings.UsageRecordPeriod
import ai.okou.android.api.generated.settings.UsageRecordQuery
import ai.okou.android.api.generated.settings.UsageRecordQueryRange
import ai.okou.android.api.generated.settings.UsageRecordQueryScope
import ai.okou.android.api.generated.settings.UsageRecordRowsItem
import ai.okou.android.api.generated.settings.UsageRecordRowsItemBreakdownItem
import ai.okou.android.api.generated.settings.UsageRecordRowsItemBreakdownItemKind
import ai.okou.android.api.generated.settings.UsageRecordRowsItemBreakdownItemProvidersItem
import ai.okou.android.api.generated.settings.UsageRecordRowsItemBreakdownItemProvidersItemUsageKindsItem
import ai.okou.android.api.generated.settings.UsageSubscriptionTokens
import ai.okou.android.api.generated.settings.UsageSubscriptionTokensBucketsItem
import ai.okou.android.api.generated.settings.UsageSubscriptionTokensBucketsItemByModelItem
import ai.okou.android.api.generated.settings.UsageSubscriptionTokensGranularity
import ai.okou.android.api.generated.settings.UsageSubscriptionTokensModelsItem
import ai.okou.android.api.generated.settings.UsageSubscriptionTokensPeriod
import ai.okou.android.api.generated.settings.UsageSubscriptionTokensTotals
import ai.okou.android.api.generated.settings.UserModels
import ai.okou.android.api.generated.settings.UserModelsModelsItem
import ai.okou.android.api.generated.settings.UserModelsModelsItemAvailability
import ai.okou.android.api.generated.settings.UserModelsModelsItemDefaultEffort
import ai.okou.android.api.generated.settings.UserModelsModelsItemEffortsItem
import ai.okou.android.api.generated.settings.UserModelsModelsItemProvider
import ai.okou.android.api.generated.settings.UserModelsModelsItemTiersItem
import ai.okou.android.api.generated.settings.UserModelsPreference
import ai.okou.android.api.generated.settings.UserModelsPreferenceModelSettingsValueEffort
import ai.okou.android.api.generated.settings.UserModelsPreferenceServiceTier
import ai.okou.android.api.generated.settings.subscriptionTokenUsage
import ai.okou.android.api.generated.settings.usageMembers
import ai.okou.android.api.generated.settings.usageRecord
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.initialTimezone
import ai.okou.android.instructions.CanonicalPersonalInstructionsService
import ai.okou.android.instructions.PersonalInstructionsService
import ai.okou.android.preferences.CanonicalMemberPreferencesService
import ai.okou.android.preferences.MemberLocale
import ai.okou.android.preferences.MemberPreferencesService
import ai.okou.android.preferences.initialLocale
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.time.Instant
import okhttp3.HttpUrl

interface DefaultModelService {
    suspend fun userModels(): UserModelCatalog

    suspend fun updateDefaultModelPreference(
        update: DefaultModelPreferenceUpdate,
    ): DefaultModelPreference
}

interface EmailSubscriptionService {
    suspend fun emailSubscription(): EmailSubscription

    suspend fun updateEmailSubscription(subscribed: Boolean): EmailSubscriptionUpdate
}

interface FeatureSwitchService {
    suspend fun labFeatureSwitches(): LabFeatureSwitchCatalog

    suspend fun updateFeatureSwitches(switches: Map<String, Boolean>): EffectiveFeatureSwitches

    suspend fun resetFeatureSwitches()
}

interface ModelUsageService {
    suspend fun subscriptionTokenUsage(
        range: ModelUsageRange,
        timezone: String,
    ): ModelUsageSnapshot
}

interface CreditBalanceService {
    suspend fun usagePackCredits(): UsagePackCreditsResponse

    suspend fun recoveryBilling(): WorkspaceBillingSummary

    suspend fun orgMembers(): List<WorkspaceMemberProfile>
}

interface CreditUsageService {
    suspend fun usageRecord(
        range: ModelUsageRange,
        timezone: String,
        page: Int,
        pageSize: Int = 20,
    ): CreditUsageRecordPage

    suspend fun usageMembers(
        range: ModelUsageRange,
        timezone: String,
    ): TeamUsageSnapshot
}

interface WorkspaceSettingsService :
    AssistantRecoveryService,
    DefaultModelService,
    EmailSubscriptionService,
    FeatureSwitchService,
    ModelUsageService,
    CreditBalanceService,
    CreditUsageService {
    val modelAccountService: ModelAccountService

    val proactivePreferences: ProactivePreferencesService?
        get() = null

    val builtInTools: BuiltInToolsService?
        get() = null

    suspend fun activateModelAccount(accountId: String): ModelAccountActivation

    suspend fun featureSwitches(): EnabledFeatureSwitches
}

/** Owns the single shared [SettingsApi] proxy for one workspace session. */
class CanonicalWorkspaceSettingsService(
    private val transport: ApiTransport,
    origin: HttpUrl,
    private val readOrgMembers: suspend () -> List<WorkspaceMemberProfile> = { emptyList() },
) : WorkspaceSettingsService, AutoCloseable {
    private val api = transport.createService<SettingsApi>()
    override val modelAccountService = ModelAccountService(transport, api)
    override val proactivePreferences = ProactivePreferencesService(transport, api)
    private val builtInToolsService = CanonicalBuiltInToolsService(transport, api, origin)
    override val builtInTools: BuiltInToolsService
        get() = builtInToolsService

    fun memberPreferences(
        locale: MemberLocale = initialLocale(Locale.getDefault()),
        timezone: String? = initialTimezone(),
    ): MemberPreferencesService =
        CanonicalMemberPreferencesService(transport, api, locale, timezone)

    fun personalInstructions(identity: WorkspaceIdentity): PersonalInstructionsService =
        CanonicalPersonalInstructionsService(transport, api, identity)

    suspend fun personalSubscription(accountId: String): ModelAccountSubscription =
        transport.read(api) { personalSubscription(it, accountId) }.toDomain()

    override suspend fun userModels(): UserModelCatalog =
        transport.read(api) { userModels(it) }.toDomain()

    override suspend fun updateDefaultModelPreference(
        update: DefaultModelPreferenceUpdate,
    ): DefaultModelPreference =
        transport.write(api) { updateDefaultModelPreference(it, update.toWire()) }.toDomain()

    override suspend fun emailSubscription(): EmailSubscription =
        transport.read(api) { emailSubscription(it) }.toDomain()

    override suspend fun updateEmailSubscription(subscribed: Boolean): EmailSubscriptionUpdate =
        transport
            .write(api) { updateEmailSubscription(it, UpdateEmailSubscriptionRequest(subscribed)) }
            .toDomain()

    override suspend fun featureSwitches(): EnabledFeatureSwitches =
        transport.read(api) { enabledFeatureSwitches(it) }.toDomain()

    override suspend fun labFeatureSwitches(): LabFeatureSwitchCatalog =
        transport.read(api) { labFeatureSwitches(it) }.toDomain()

    override suspend fun updateFeatureSwitches(
        switches: Map<String, Boolean>,
    ): EffectiveFeatureSwitches =
        transport
            .write(api) { updateFeatureSwitches(it, UpdateFeatureSwitchesRequest(switches)) }
            .toDomain()

    override suspend fun resetFeatureSwitches() {
        transport.write(api) { resetFeatureSwitches(it) }
    }

    override suspend fun usagePackCredits(): UsagePackCreditsResponse =
        transport.read(api) { usagePackCredits(it) }.toDomain()

    override suspend fun recoveryBilling(): WorkspaceBillingSummary =
        transport.read(api) { recoveryBilling(it) }.toDomain()

    override suspend fun orgMembers(): List<WorkspaceMemberProfile> = readOrgMembers()

    override suspend fun recoverySubscriptions(): ModelAccountSubscriptions =
        transport.read(api) { recoverySubscriptions(it) }.toDomain()

    override suspend fun subscriptionTokenUsage(
        range: ModelUsageRange,
        timezone: String,
    ): ModelUsageSnapshot =
        transport
            .read(api) {
                subscriptionTokenUsage(it, SubscriptionTokenUsageQuery(range.toWire(), timezone))
            }
            .toDomain()

    override suspend fun usageRecord(
        range: ModelUsageRange,
        timezone: String,
        page: Int,
        pageSize: Int,
    ): CreditUsageRecordPage =
        transport
            .read(api) {
                usageRecord(
                    it,
                    UsageRecordQuery(
                        page = page.toLong(),
                        pageSize = pageSize.toLong(),
                        scope = UsageRecordQueryScope.MINE,
                        range = range.toUsageRecordWire(),
                        tz = timezone,
                    ),
                )
            }
            .toDomain()

    override suspend fun usageMembers(
        range: ModelUsageRange,
        timezone: String,
    ): TeamUsageSnapshot =
        transport
            .read(api) { usageMembers(it, UsageMembersQuery(range.toUsageMembersWire(), timezone)) }
            .toDomain()

    override suspend fun activateModelAccount(accountId: String): ModelAccountActivation =
        transport
            .write(api) { activateModelAccount(it, accountId, ActivateModelAccountRequest) }
            .toDomain()

    override suspend fun resetSubscription(
        accountId: String,
        idempotencyKey: String,
    ): SubscriptionResetResult =
        transport
            .write(api) {
                resetSubscription(it, accountId, ResetSubscriptionRequest(idempotencyKey))
            }
            .toDomain()

    override fun close() = builtInToolsService.close()
}

private fun UserModels.toDomain(): UserModelCatalog =
    UserModelCatalog(
        preference = preference.toDomain(),
        models = models.mapNotNull { it.toDomain() },
        providerLabels =
            providerClis.orEmpty().mapValues { (_, cli) -> "${cli.name} ${cli.version}" },
    )

private fun UserModelsPreference.toDomain(): DefaultModelPreference =
    DefaultModelPreference(
        updatedAt = updatedAt?.let { Instant.parseOrNull(it) },
        selectedModel = selectedModel,
        serviceTier = serviceTier?.toDomain(),
        modelSettings =
            modelSettings.mapValues { (_, value) -> ModelSetting(value.effort?.toDomain()) },
        selectedImageModel = selectedImageModel,
        selectedExpandedImageModel = selectedExpandedImageModel,
    )

private fun UserModelsPreferenceServiceTier.toDomain(): ModelServiceTier =
    when (this) {
        UserModelsPreferenceServiceTier.PRIORITY -> ModelServiceTier.PRIORITY
    }

private fun UserModelsPreferenceModelSettingsValueEffort.toDomain(): ModelEffort =
    when (this) {
        UserModelsPreferenceModelSettingsValueEffort.LOW -> ModelEffort.LOW
        UserModelsPreferenceModelSettingsValueEffort.MEDIUM -> ModelEffort.MEDIUM
        UserModelsPreferenceModelSettingsValueEffort.HIGH -> ModelEffort.HIGH
        UserModelsPreferenceModelSettingsValueEffort.XHIGH -> ModelEffort.XHIGH
        UserModelsPreferenceModelSettingsValueEffort.MAX -> ModelEffort.MAX
        UserModelsPreferenceModelSettingsValueEffort.ULTRA -> ModelEffort.ULTRA
        UserModelsPreferenceModelSettingsValueEffort.EXTRA -> ModelEffort.EXTRA
        UserModelsPreferenceModelSettingsValueEffort.ULTRACODE -> ModelEffort.ULTRACODE
    }

private fun UserModelsModelsItem.toDomain(): ModelCatalogItem? {
    val supportedProvider = provider.toDomain() ?: return null
    return ModelCatalogItem(
        id = id,
        name = name,
        provider = supportedProvider,
        shortName = shortName,
        availability = availability?.toDomain(),
        efforts = efforts?.map { it.toDomain() },
        defaultEffort = defaultEffort?.toDomain(),
        tiers = tiers?.map { it.toDomain() },
        fastMultiplier = fastMultiplier,
    )
}

private fun UserModelsModelsItemProvider.toDomain(): ModelProvider? =
    when (this) {
        UserModelsModelsItemProvider.BUILT_IN -> ModelProvider.BUILT_IN
        UserModelsModelsItemProvider.CLAUDE -> ModelProvider.CLAUDE
        UserModelsModelsItemProvider.CODEX -> ModelProvider.CODEX
        UserModelsModelsItemProvider.ANTIGRAVITY -> ModelProvider.ANTIGRAVITY
        // Android cannot offer a Grok selection until it supports the account flow.
        UserModelsModelsItemProvider.GROK -> null
    }

private fun UserModelsModelsItemAvailability.toDomain(): ModelAvailability =
    when (this) {
        UserModelsModelsItemAvailability.AVAILABLE -> ModelAvailability.AVAILABLE
        UserModelsModelsItemAvailability.RECONNECT_REQUIRED -> ModelAvailability.RECONNECT_REQUIRED
        UserModelsModelsItemAvailability.PLAN_RESTRICTED -> ModelAvailability.PLAN_RESTRICTED
    }

private fun UserModelsModelsItemEffortsItem.toDomain(): ModelEffort =
    when (this) {
        UserModelsModelsItemEffortsItem.LOW -> ModelEffort.LOW
        UserModelsModelsItemEffortsItem.MEDIUM -> ModelEffort.MEDIUM
        UserModelsModelsItemEffortsItem.HIGH -> ModelEffort.HIGH
        UserModelsModelsItemEffortsItem.XHIGH -> ModelEffort.XHIGH
        UserModelsModelsItemEffortsItem.MAX -> ModelEffort.MAX
        UserModelsModelsItemEffortsItem.ULTRA -> ModelEffort.ULTRA
        UserModelsModelsItemEffortsItem.EXTRA -> ModelEffort.EXTRA
        UserModelsModelsItemEffortsItem.ULTRACODE -> ModelEffort.ULTRACODE
    }

private fun UserModelsModelsItemDefaultEffort.toDomain(): ModelEffort =
    when (this) {
        UserModelsModelsItemDefaultEffort.LOW -> ModelEffort.LOW
        UserModelsModelsItemDefaultEffort.MEDIUM -> ModelEffort.MEDIUM
        UserModelsModelsItemDefaultEffort.HIGH -> ModelEffort.HIGH
        UserModelsModelsItemDefaultEffort.XHIGH -> ModelEffort.XHIGH
        UserModelsModelsItemDefaultEffort.MAX -> ModelEffort.MAX
        UserModelsModelsItemDefaultEffort.ULTRA -> ModelEffort.ULTRA
        UserModelsModelsItemDefaultEffort.EXTRA -> ModelEffort.EXTRA
        UserModelsModelsItemDefaultEffort.ULTRACODE -> ModelEffort.ULTRACODE
    }

private fun UserModelsModelsItemTiersItem.toDomain(): ModelTier =
    when (this) {
        UserModelsModelsItemTiersItem.PRIORITY -> ModelTier.PRIORITY
        UserModelsModelsItemTiersItem.ULTRAFAST -> ModelTier.ULTRAFAST
    }

private fun WireDefaultModelPreference.toDomain(): DefaultModelPreference =
    DefaultModelPreference(
        updatedAt = updatedAt?.let { Instant.parseOrNull(it) },
        selectedModel = selectedModel,
        serviceTier = serviceTier?.toDomain(),
        modelSettings =
            modelSettings.mapValues { (_, value) -> ModelSetting(value.effort?.toDomain()) },
        selectedImageModel = selectedImageModel,
        selectedExpandedImageModel = selectedExpandedImageModel,
    )

private fun DefaultModelPreferenceServiceTier.toDomain(): ModelServiceTier =
    when (this) {
        DefaultModelPreferenceServiceTier.PRIORITY -> ModelServiceTier.PRIORITY
    }

private fun DefaultModelPreferenceModelSettingsValueEffort.toDomain(): ModelEffort =
    when (this) {
        DefaultModelPreferenceModelSettingsValueEffort.LOW -> ModelEffort.LOW
        DefaultModelPreferenceModelSettingsValueEffort.MEDIUM -> ModelEffort.MEDIUM
        DefaultModelPreferenceModelSettingsValueEffort.HIGH -> ModelEffort.HIGH
        DefaultModelPreferenceModelSettingsValueEffort.XHIGH -> ModelEffort.XHIGH
        DefaultModelPreferenceModelSettingsValueEffort.MAX -> ModelEffort.MAX
        DefaultModelPreferenceModelSettingsValueEffort.ULTRA -> ModelEffort.ULTRA
        DefaultModelPreferenceModelSettingsValueEffort.EXTRA -> ModelEffort.EXTRA
        DefaultModelPreferenceModelSettingsValueEffort.ULTRACODE -> ModelEffort.ULTRACODE
    }

private fun DefaultModelPreferenceUpdate.toWire(): UpdateDefaultModelPreference =
    UpdateDefaultModelPreference(
        selectedModel = selectedModel,
        serviceTier = serviceTier?.toWire(),
        modelSettingsPatch =
            modelSettingsPatch?.let {
                UpdateDefaultModelPreferenceModelSettingsPatch(it.model, it.effort.toPatchWire())
            },
    )

private fun ModelServiceTier.toWire(): UpdateDefaultModelPreferenceServiceTier =
    when (this) {
        ModelServiceTier.PRIORITY -> UpdateDefaultModelPreferenceServiceTier.PRIORITY
    }

private fun ModelEffort.toPatchWire(): UpdateDefaultModelPreferenceModelSettingsPatchEffort =
    when (this) {
        ModelEffort.LOW -> UpdateDefaultModelPreferenceModelSettingsPatchEffort.LOW
        ModelEffort.MEDIUM -> UpdateDefaultModelPreferenceModelSettingsPatchEffort.MEDIUM
        ModelEffort.HIGH -> UpdateDefaultModelPreferenceModelSettingsPatchEffort.HIGH
        ModelEffort.XHIGH -> UpdateDefaultModelPreferenceModelSettingsPatchEffort.XHIGH
        ModelEffort.MAX -> UpdateDefaultModelPreferenceModelSettingsPatchEffort.MAX
        ModelEffort.ULTRA -> UpdateDefaultModelPreferenceModelSettingsPatchEffort.ULTRA
        ModelEffort.EXTRA -> UpdateDefaultModelPreferenceModelSettingsPatchEffort.EXTRA
        ModelEffort.ULTRACODE -> UpdateDefaultModelPreferenceModelSettingsPatchEffort.ULTRACODE
    }

private fun WireEmailSubscription.toDomain(): EmailSubscription =
    EmailSubscription(
        subscribed = subscribed,
        email = email,
        deliveryStatus = deliveryStatus.toDomain(),
    )

private fun EmailSubscriptionDeliveryStatus.toDomain(): EmailDeliveryStatus =
    when (this) {
        EmailSubscriptionDeliveryStatus.AVAILABLE -> EmailDeliveryStatus.AVAILABLE
        EmailSubscriptionDeliveryStatus.SUPPRESSED -> EmailDeliveryStatus.SUPPRESSED
        EmailSubscriptionDeliveryStatus.NO_EMAIL -> EmailDeliveryStatus.NO_EMAIL
    }

private fun WireEmailSubscriptionUpdate.toDomain(): EmailSubscriptionUpdate =
    EmailSubscriptionUpdate(subscribed = subscribed)

private fun WireEnabledFeatureSwitches.toDomain(): EnabledFeatureSwitches =
    EnabledFeatureSwitches(enabled = enabled)

private fun WireFeatureSwitches.toDomain(): EffectiveFeatureSwitches =
    EffectiveFeatureSwitches(effectiveSwitches = effectiveSwitches)

private fun LabFeatureSwitches.toDomain(): LabFeatureSwitchCatalog =
    LabFeatureSwitchCatalog(items = items.map { it.toDomain() })

private fun LabFeatureSwitchesItemsItem.toDomain(): LabFeatureSwitch =
    LabFeatureSwitch(
        key = key,
        enabled = enabled,
        maintainer = maintainer,
        description = description,
        rolloutStage = rolloutStage.toDomain(),
    )

private fun LabFeatureSwitchesItemsItemRolloutStage.toDomain(): FeatureSwitchRolloutStage =
    when (this) {
        LabFeatureSwitchesItemsItemRolloutStage.RELEASED -> FeatureSwitchRolloutStage.RELEASED
        LabFeatureSwitchesItemsItemRolloutStage.BETA -> FeatureSwitchRolloutStage.BETA
        LabFeatureSwitchesItemsItemRolloutStage.ALPHA -> FeatureSwitchRolloutStage.ALPHA
        LabFeatureSwitchesItemsItemRolloutStage.INTERNAL -> FeatureSwitchRolloutStage.INTERNAL
    }

private fun WireUsagePackCredits.toDomain(): UsagePackCreditsResponse =
    UsagePackCreditsResponse(
        personal =
            UsagePackCredits(
                totalCredits = totalCredits,
                purchasedCredits = purchasedCredits,
                bonusCredits = bonusCredits,
                creditGrants = creditGrants.map { it.toDomain() },
                hasUsagePack = hasUsagePack,
            ),
        memberCredits = memberCredits?.map { it.toDomain() },
    )

private fun UsagePackCreditsCreditGrantsItem.toDomain(): UsagePackCreditGrant =
    UsagePackCreditGrant(
        id = id,
        grantType = grantType.toDomain(),
        amount = amount,
        remaining = remaining,
        createdAt = createdAt,
        expiresAt = expiresAt,
    )

private fun UsagePackCreditsCreditGrantsItemGrantType.toDomain(): UsagePackGrantType =
    when (this) {
        UsagePackCreditsCreditGrantsItemGrantType.PURCHASED -> UsagePackGrantType.PURCHASED
        UsagePackCreditsCreditGrantsItemGrantType.BONUS -> UsagePackGrantType.BONUS
    }

private fun UsagePackCreditsMemberCreditsItem.toDomain(): UsagePackMemberCredits =
    UsagePackMemberCredits(
        memberId = memberId,
        totalCredits = totalCredits,
        purchasedCredits = purchasedCredits,
        bonusCredits = bonusCredits,
        creditGrants = creditGrants.map { it.toDomain() },
    )

private fun UsagePackCreditsMemberCreditsItemCreditGrantsItem.toDomain(): UsagePackCreditGrant =
    UsagePackCreditGrant(
        id = id,
        grantType = grantType.toDomain(),
        amount = amount,
        remaining = remaining,
        createdAt = createdAt,
        expiresAt = expiresAt,
    )

private fun UsagePackCreditsMemberCreditsItemCreditGrantsItemGrantType.toDomain():
    UsagePackGrantType =
    when (this) {
        UsagePackCreditsMemberCreditsItemCreditGrantsItemGrantType.PURCHASED ->
            UsagePackGrantType.PURCHASED
        UsagePackCreditsMemberCreditsItemCreditGrantsItemGrantType.BONUS -> UsagePackGrantType.BONUS
    }

private fun RecoveryBilling.toDomain(): WorkspaceBillingSummary =
    WorkspaceBillingSummary(
        credits = credits,
        creditBreakdown = creditBreakdown.map { it.toDomain() },
        planKey = planKey,
        tier = tier,
        restrictedBuiltInModels = restrictedBuiltInModels,
        autoRecharge = autoRecharge.toDomain(),
        creditGrants = creditGrants.map { it.toDomain() },
    )

private fun RecoveryBillingAutoRecharge.toDomain(): WorkspaceAutoRechargeSummary =
    WorkspaceAutoRechargeSummary(
        enabled = enabled,
        threshold = threshold,
        amount = amount,
        disabledReason = disabledReason?.toDomain(),
    )

private fun RecoveryBillingAutoRechargeDisabledReason.toDomain():
    WorkspaceAutoRechargeDisabledReason =
    when (this) {
        RecoveryBillingAutoRechargeDisabledReason.CONSECUTIVE_FAILURES ->
            WorkspaceAutoRechargeDisabledReason.CONSECUTIVE_FAILURES
    }

private fun RecoveryBillingCreditGrantsItem.toDomain(): WorkspaceCreditGrant =
    WorkspaceCreditGrant(
        id = id,
        source = source,
        label = label,
        amount = amount,
        remaining = remaining,
        overdraftApplied = overdraftApplied,
        createdAt = createdAt,
        expiresAt = expiresAt,
    )

private fun RecoveryBillingCreditBreakdownItem.toDomain(): WorkspaceCreditBreakdownItem =
    WorkspaceCreditBreakdownItem(
        category = category.toDomain(),
        label = label,
        credits = credits,
        tier = tier?.toWireString(),
    )

private fun RecoveryBillingCreditBreakdownItemCategory.toDomain(): WorkspaceBillingCategory =
    when (this) {
        RecoveryBillingCreditBreakdownItemCategory.PLAN -> WorkspaceBillingCategory.PLAN
        RecoveryBillingCreditBreakdownItemCategory.FREE -> WorkspaceBillingCategory.FREE
        RecoveryBillingCreditBreakdownItemCategory.PROMOTIONAL ->
            WorkspaceBillingCategory.PROMOTIONAL
        RecoveryBillingCreditBreakdownItemCategory.PAYASYOUGO -> WorkspaceBillingCategory.PAYASYOUGO
    }

private fun RecoveryBillingCreditBreakdownItemTier.toWireString(): String =
    when (this) {
        RecoveryBillingCreditBreakdownItemTier.PRO -> "pro"
        RecoveryBillingCreditBreakdownItemTier.TEAM -> "team"
    }

private fun RecoverySubscriptions.toDomain(): ModelAccountSubscriptions =
    ModelAccountSubscriptions(subscriptions = subscriptions.map { it.toDomain() })

private fun RecoverySubscriptionsSubscriptionsItem.toDomain(): ModelAccountSubscription =
    ModelAccountSubscription(
        id = id,
        modelProviderId = modelProviderId,
        isActive = isActive,
        type = type.toDomain(),
        framework = framework.toDomain(),
        createdAt = createdAt,
        updatedAt = updatedAt,
        accountEmail = accountEmail,
        workspaceName = workspaceName,
        planType = planType,
        subscriptionResetPeriod = subscriptionResetPeriod,
        subscriptionNextResetAt = subscriptionNextResetAt,
        subscriptionUsage = subscriptionUsage?.toDomain(),
        subscriptionUsageCachedAt = subscriptionUsageCachedAt,
        subscriptionCredits =
            when (val credits = subscriptionCredits) {
                CanonicalOptional.Absent -> CanonicalOptional.Absent
                is CanonicalOptional.Present -> CanonicalOptional.Present(credits.value?.toDomain())
            },
        subscriptionResetSupported = subscriptionResetSupported,
        subscriptionResetCredits = subscriptionResetCredits,
        subscriptionResetCreditsNextExpiresAt = subscriptionResetCreditsNextExpiresAt,
        needsReconnect = needsReconnect,
        lastRefreshErrorCode = lastRefreshErrorCode,
    )

private fun RecoverySubscriptionsSubscriptionsItemType.toDomain(): ModelAccountType =
    when (this) {
        RecoverySubscriptionsSubscriptionsItemType.CLAUDE_CODE_OAUTH_TOKEN ->
            ModelAccountType.CLAUDE_CODE_OAUTH_TOKEN
        RecoverySubscriptionsSubscriptionsItemType.OPENROUTER_CODEX ->
            ModelAccountType.OPENROUTER_CODEX
        RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN ->
            ModelAccountType.CODEX_OAUTH_TOKEN
        RecoverySubscriptionsSubscriptionsItemType.ANTIGRAVITY -> ModelAccountType.ANTIGRAVITY
        RecoverySubscriptionsSubscriptionsItemType.BUILT_IN -> ModelAccountType.BUILT_IN
    }

private fun RecoverySubscriptionsSubscriptionsItemFramework.toDomain(): ModelAccountFramework =
    when (this) {
        RecoverySubscriptionsSubscriptionsItemFramework.CLAUDE_CODE ->
            ModelAccountFramework.CLAUDE_CODE
        RecoverySubscriptionsSubscriptionsItemFramework.CODEX -> ModelAccountFramework.CODEX
    }

private fun RecoverySubscriptionsSubscriptionsItemSubscriptionUsage.toDomain(): SubscriptionUsage =
    SubscriptionUsage(
        fiveHour = fiveHour?.toDomain(),
        weekly = weekly?.toDomain(),
        modelWindows = modelWindows?.map { it.toDomain() },
    )

private fun RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour.toDomain():
    SubscriptionQuotaWindow =
    SubscriptionQuotaWindow(
        usedPercent = usedPercent,
        remainingPercent = remainingPercent,
        resetAt = resetAt,
        windowSeconds = windowSeconds,
    )

private fun RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly.toDomain():
    SubscriptionQuotaWindow =
    SubscriptionQuotaWindow(
        usedPercent = usedPercent,
        remainingPercent = remainingPercent,
        resetAt = resetAt,
        windowSeconds = windowSeconds,
    )

private fun RecoverySubscriptionsSubscriptionsItemSubscriptionUsageModelWindowsItem.toDomain():
    SubscriptionModelWindow =
    SubscriptionModelWindow(
        usedPercent = usedPercent,
        remainingPercent = remainingPercent,
        resetAt = resetAt,
        windowSeconds = windowSeconds,
        key = key,
        label = label,
    )

private fun RecoverySubscriptionsSubscriptionsItemSubscriptionCredits.toDomain():
    SubscriptionCredits = SubscriptionCredits(balance = balance, unlimited = unlimited)

private fun ActivatedModelAccount.toDomain(): ModelAccountActivation =
    ModelAccountActivation(id = id, isActive = isActive)

private fun WireResetSubscriptionResult.toDomain(): SubscriptionResetResult =
    SubscriptionResetResult(outcome = outcome.toDomain())

private fun ResetSubscriptionResultOutcome.toDomain(): SubscriptionResetOutcome =
    when (this) {
        ResetSubscriptionResultOutcome.RESET -> SubscriptionResetOutcome.RESET
        ResetSubscriptionResultOutcome.NOTHINGTORESET -> SubscriptionResetOutcome.NOTHINGTORESET
        ResetSubscriptionResultOutcome.NOCREDIT -> SubscriptionResetOutcome.NOCREDIT
        ResetSubscriptionResultOutcome.ALREADYREDEEMED -> SubscriptionResetOutcome.ALREADYREDEEMED
    }

private fun ModelUsageRange.toWire(): SubscriptionTokenUsageQueryRange =
    when (this) {
        ModelUsageRange.Today -> SubscriptionTokenUsageQueryRange.TODAY
        ModelUsageRange.Yesterday -> SubscriptionTokenUsageQueryRange.YESTERDAY
        ModelUsageRange.Last24Hours -> SubscriptionTokenUsageQueryRange.VALUE_24H
        ModelUsageRange.Last7Days -> SubscriptionTokenUsageQueryRange.VALUE_7D
        ModelUsageRange.BillingPeriod -> SubscriptionTokenUsageQueryRange.BILLINGPERIOD
    }

private fun ModelUsageRange.toUsageRecordWire(): UsageRecordQueryRange =
    when (this) {
        ModelUsageRange.Today -> UsageRecordQueryRange.TODAY
        ModelUsageRange.Yesterday -> UsageRecordQueryRange.YESTERDAY
        ModelUsageRange.Last24Hours -> UsageRecordQueryRange.VALUE_24H
        ModelUsageRange.Last7Days -> UsageRecordQueryRange.VALUE_7D
        ModelUsageRange.BillingPeriod -> UsageRecordQueryRange.BILLINGPERIOD
    }

private fun ModelUsageRange.toUsageMembersWire(): UsageMembersQueryRange =
    when (this) {
        ModelUsageRange.Today -> UsageMembersQueryRange.TODAY
        ModelUsageRange.Yesterday -> UsageMembersQueryRange.YESTERDAY
        ModelUsageRange.Last24Hours -> UsageMembersQueryRange.VALUE_24H
        ModelUsageRange.Last7Days -> UsageMembersQueryRange.VALUE_7D
        ModelUsageRange.BillingPeriod -> UsageMembersQueryRange.BILLINGPERIOD
    }

private fun UsageRecord.toDomain(): CreditUsageRecordPage =
    CreditUsageRecordPage(
        period = period?.toDomain(),
        rows = rows.map { it.toDomain() },
        totalCredits = totalCredits,
        pagination = pagination.toDomain(),
    )

private fun UsageRecordPeriod.toDomain(): ModelUsagePeriod =
    ModelUsagePeriod(start = start, end = end)

private fun UsageRecordPagination.toDomain(): CreditUsagePagination =
    CreditUsagePagination(
        page = page.roundToInt(),
        pageSize = pageSize.roundToInt(),
        total = total.roundToInt(),
    )

private fun UsageRecordRowsItem.toDomain(): CreditUsageRecordRow =
    CreditUsageRecordRow(
        threadId = threadId,
        title = title,
        credits = credits,
        tokens = tokens,
        breakdown = breakdown.map { it.toDomain() },
        lastActivityAt = lastActivityAt,
    )

private fun UsageRecordRowsItemBreakdownItem.toDomain(): CreditUsageKindBreakdown =
    CreditUsageKindBreakdown(
        kind = kind.toDomain(),
        credits = credits,
        providers = providers.map { it.toDomain() },
    )

private fun UsageRecordRowsItemBreakdownItemKind.toDomain(): CreditUsageKind =
    when (this) {
        UsageRecordRowsItemBreakdownItemKind.MODEL -> CreditUsageKind.MODEL
        UsageRecordRowsItemBreakdownItemKind.IMAGE -> CreditUsageKind.IMAGE
        UsageRecordRowsItemBreakdownItemKind.VIDEO -> CreditUsageKind.VIDEO
        UsageRecordRowsItemBreakdownItemKind.CONNECTOR -> CreditUsageKind.CONNECTOR
        UsageRecordRowsItemBreakdownItemKind.OTHER -> CreditUsageKind.OTHER
    }

private fun UsageRecordRowsItemBreakdownItemProvidersItem.toDomain(): CreditUsageProviderBreakdown =
    CreditUsageProviderBreakdown(
        provider = provider,
        displayName = displayName,
        credits = credits,
        usageKinds = usageKinds.map { it.toDomain() },
    )

private fun UsageRecordRowsItemBreakdownItemProvidersItemUsageKindsItem.toDomain():
    CreditUsageKindCount = CreditUsageKindCount(kind = kind, credits = credits)

private fun UsageMembers.toDomain(): TeamUsageSnapshot =
    TeamUsageSnapshot(
        period = period?.toDomain(),
        members = members.map { it.toDomain() },
    )

private fun UsageMembersPeriod.toDomain(): ModelUsagePeriod =
    ModelUsagePeriod(start = start, end = end)

private fun UsageMembersMembersItem.toDomain(): TeamMemberUsageItem =
    TeamMemberUsageItem(
        userId = userId,
        email = email,
        creditsCharged = creditsCharged,
        breakdown = breakdown.map { it.toDomain() },
    )

private fun UsageMembersMembersItemBreakdownItem.toDomain(): CreditUsageKindBreakdown =
    CreditUsageKindBreakdown(
        kind = kind.toDomain(),
        credits = credits,
        providers = providers.map { it.toDomain() },
    )

private fun UsageMembersMembersItemBreakdownItemKind.toDomain(): CreditUsageKind =
    when (this) {
        UsageMembersMembersItemBreakdownItemKind.MODEL -> CreditUsageKind.MODEL
        UsageMembersMembersItemBreakdownItemKind.IMAGE -> CreditUsageKind.IMAGE
        UsageMembersMembersItemBreakdownItemKind.VIDEO -> CreditUsageKind.VIDEO
        UsageMembersMembersItemBreakdownItemKind.CONNECTOR -> CreditUsageKind.CONNECTOR
        UsageMembersMembersItemBreakdownItemKind.OTHER -> CreditUsageKind.OTHER
    }

private fun UsageMembersMembersItemBreakdownItemProvidersItem.toDomain():
    CreditUsageProviderBreakdown =
    CreditUsageProviderBreakdown(
        provider = provider,
        displayName = displayName,
        credits = credits,
        usageKinds = usageKinds.map { it.toDomain() },
    )

private fun UsageMembersMembersItemBreakdownItemProvidersItemUsageKindsItem.toDomain():
    CreditUsageKindCount = CreditUsageKindCount(kind = kind, credits = credits)

private fun UsageSubscriptionTokens.toDomain(): ModelUsageSnapshot =
    ModelUsageSnapshot(
        period = period?.toDomain(),
        granularity = granularity.toDomain(),
        timezone = timezone,
        totals = totals.toDomain(),
        models = models.map { it.toDomain() },
        buckets = buckets.map { it.toDomain() },
    )

private fun UsageSubscriptionTokensPeriod.toDomain(): ModelUsagePeriod =
    ModelUsagePeriod(start = start, end = end)

private fun UsageSubscriptionTokensGranularity.toDomain(): ModelUsageGranularity =
    when (this) {
        UsageSubscriptionTokensGranularity.HOUR -> ModelUsageGranularity.HOUR
        UsageSubscriptionTokensGranularity.DAY -> ModelUsageGranularity.DAY
    }

private fun UsageSubscriptionTokensTotals.toDomain(): ModelUsageTotals =
    ModelUsageTotals(
        totalTokens = totalTokens,
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        cacheReadTokens = cacheReadTokens,
        cacheWriteTokens = cacheWriteTokens,
        requests = requests,
    )

private fun UsageSubscriptionTokensModelsItem.toDomain(): ModelUsageModelSummary =
    ModelUsageModelSummary(
        modelKey = modelKey,
        label = label,
        totalTokens = totalTokens,
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        cacheReadTokens = cacheReadTokens,
        cacheWriteTokens = cacheWriteTokens,
        requests = requests,
    )

private fun UsageSubscriptionTokensBucketsItem.toDomain(): ModelUsageBucket =
    ModelUsageBucket(
        bucketStart = bucketStart,
        bucketKey = bucketKey,
        label = label,
        totalTokens = totalTokens,
        requests = requests,
        byModel = byModel.map { it.toDomain() },
    )

private fun UsageSubscriptionTokensBucketsItemByModelItem.toDomain(): ModelUsageBucketModel =
    ModelUsageBucketModel(
        modelKey = modelKey,
        totalTokens = totalTokens,
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        cacheReadTokens = cacheReadTokens,
        cacheWriteTokens = cacheWriteTokens,
        requests = requests,
    )
