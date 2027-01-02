package ai.okou.android.settings

import ai.okou.android.chat.isAutoDefaultModel

data class RecoveryModel(
    val provider: ModelProvider?,
    val supportsPriority: Boolean,
)

fun UserModelCatalog.recoveryModel(id: String?): RecoveryModel {
    val selected = id?.let { selectedId -> models.firstOrNull { it.id == selectedId } }
    return RecoveryModel(
        provider = selected?.provider?.takeUnless { it == ModelProvider.BUILT_IN },
        supportsPriority = id == "auto" || selected != null,
    )
}

fun UserModelCatalog.isRecoveryReplacement(id: String?): Boolean =
    isAutoDefaultModel(id) ||
        models.any {
            it.id == id &&
                (it.availability == null || it.availability == ModelAvailability.AVAILABLE)
        }

data class RecoveryUsage(
    val account: ModelAccountSubscription? = null,
    val resetTimes: List<String> = emptyList(),
    val canResetAccount: Boolean = false,
) {
    // An uncertain reset can consume the last credit. Only a new reset requires credit.
    val resetAccount: ModelAccountSubscription?
        get() = account?.takeIf { canResetAccount && (it.subscriptionResetCredits ?: 0) > 0 }
}

suspend fun AssistantRecoveryService.recoveryUsage(
    model: RecoveryModel,
    provider: ModelProvider?,
    period: QuotaPeriod?,
    limitModel: String?,
): RecoveryUsage {
    val account =
        if (provider != null && provider == model.provider)
            recoverySubscriptions().subscriptions.firstOrNull {
                it.matchesRecoveryProvider(provider)
            }
        else null
    return RecoveryUsage(
        account = account,
        resetTimes =
            account?.parsedSubscriptionUsage()?.recoveryResetTimes(period, limitModel).orEmpty(),
        canResetAccount = provider == ModelProvider.CODEX && period != QuotaPeriod.ModelWeek,
    )
}

private fun ModelAccountSubscription.matchesRecoveryProvider(provider: ModelProvider): Boolean =
    !needsReconnect &&
        isActive != false &&
        when (provider) {
            ModelProvider.CODEX ->
                type == ModelAccountType.CODEX_OAUTH_TOKEN &&
                    framework == ModelAccountFramework.CODEX
            ModelProvider.CLAUDE ->
                type == ModelAccountType.CLAUDE_CODE_OAUTH_TOKEN &&
                    framework == ModelAccountFramework.CLAUDE_CODE
            ModelProvider.ANTIGRAVITY -> type == ModelAccountType.ANTIGRAVITY
            ModelProvider.GROK ->
                type == ModelAccountType.GROK && framework == ModelAccountFramework.GROK
            ModelProvider.BUILT_IN -> false
        }

private fun ParsedSubscriptionUsage.recoveryResetTimes(
    period: QuotaPeriod?,
    limitModel: String?,
): List<String> =
    when (period) {
        QuotaPeriod.Short -> listOfNotNull(fiveHour?.rawResetAt)
        QuotaPeriod.Week -> listOfNotNull(weekly?.rawResetAt)
        QuotaPeriod.Month -> listOfNotNull(monthly?.rawResetAt)
        QuotaPeriod.ModelWeek -> listOfNotNull(limitModel?.let { modelWindow(it)?.rawResetAt })
        QuotaPeriod.Unknown ->
            listOfNotNull(
                fiveHour?.takeIf { it.isExhausted }?.rawResetAt,
                weekly?.takeIf { it.isExhausted }?.rawResetAt,
                monthly?.takeIf { it.isExhausted }?.rawResetAt,
            )
        null -> emptyList()
    }
