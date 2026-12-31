package ai.okou.android.settings

import ai.okou.android.chat.isAutoDefaultModel

enum class ModelSpeed {
    Standard,
    Fast,
    Ultrafast,
}

/** Only Auto uses a null ID. An unknown model must keep its identity without a catalog row. */
fun modelPickerId(id: String?): String? = id?.takeUnless(::isAutoDefaultModel)

data class DefaultModelOptions(val choices: List<DefaultModelChoice>) {
    val hasSelectableChoices: Boolean
        get() = choices.any { it.canSelect }

    /** A restricted model still has a label and provider to display. */
    fun choice(id: String?): DefaultModelChoice? = choices.firstOrNull { it.id == id }

    fun selectableChoice(id: String?): DefaultModelChoice? = choice(id)?.takeIf { it.canSelect }
}

data class DefaultModelChoice(
    val id: String,
    val label: String,
    val canSelect: Boolean,
    val efforts: List<ModelEffort>,
    val defaultEffort: ModelEffort?,
    val fastMultiplier: Double?,
    val supportsFast: Boolean = false,
    val supportsUltrafast: Boolean = false,
    val reconnectRequired: Boolean = false,
    val provider: ModelProvider = ModelProvider.BUILT_IN,
    val providerLabel: String? = null,
) {
    fun canSelectEffort(effort: ModelEffort): Boolean = canSelect && effort in efforts

    fun resolveEffort(saved: ModelEffort?): ModelEffort? =
        saved?.takeIf { it in efforts } ?: defaultEffort

    fun preservesSpeedOnEffortChange(speed: ModelSpeed): Boolean =
        when (speed) {
            ModelSpeed.Ultrafast -> supportsUltrafast
            ModelSpeed.Fast -> supportsFast
            // Another client may have selected a speed since we saw Standard.
            ModelSpeed.Standard -> supportsFast || supportsUltrafast
        }
}

/** Defaults and drafts can request Fast. Existing chats display their actual server tier. */
fun DefaultModelChoice?.resolveFast(requested: Boolean): Boolean =
    requested && this?.supportsFast == true

internal fun UserModelCatalog.modelOptions(): DefaultModelOptions {
    val choices = models.mapNotNull { model ->
        if (isAutoDefaultModel(model.id)) {
            return@mapNotNull null
        }
        val canSelect = model.availability != ModelAvailability.PLAN_RESTRICTED
        val reconnectRequired = model.availability == ModelAvailability.RECONNECT_REQUIRED
        val efforts = model.efforts.orEmpty()
        val defaultEffort = model.defaultEffort?.takeIf { it in efforts }
        val tiers = model.tiers.orEmpty()
        DefaultModelChoice(
            model.id,
            model.name,
            canSelect,
            efforts,
            defaultEffort,
            fastMultiplier = model.fastMultiplier?.takeIf { it.isFinite() && it > 0 },
            supportsFast = canSelect && ModelTier.PRIORITY in tiers,
            supportsUltrafast = ModelTier.ULTRAFAST in tiers,
            reconnectRequired = reconnectRequired,
            provider = model.provider,
            providerLabel = providerLabels[model.provider.key],
        )
    }
    return DefaultModelOptions(choices)
}
