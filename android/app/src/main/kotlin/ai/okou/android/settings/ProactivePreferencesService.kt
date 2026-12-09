package ai.okou.android.settings

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ForYouSources
import ai.okou.android.api.generated.MorningBriefPreference
import ai.okou.android.api.generated.MorningBriefPreferenceStatus
import ai.okou.android.api.generated.ProactiveSuggestionsPreference
import ai.okou.android.api.generated.ProactiveSuggestionsPreferenceStatus
import ai.okou.android.api.generated.UpdateForYouSources
import ai.okou.android.api.readWithBoundedRetry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable

internal enum class ProactiveSetting(val cacheKey: String, val writesFeedSources: Boolean) {
    MorningBrief("morning-brief", false),
    Suggestions("suggestions-with-feed", true),
    WhatsNew("for-you-whats-new", true),
    Offers("for-you-offers", true),
    SystemUpdates("for-you-system-updates", true),
}

@Serializable
internal enum class ProactiveStatus {
    Preparing,
    Enabled,
    Paused,
    Error,
}

@Serializable
internal data class ProactivePreference(
    val enabled: Boolean,
    val status: ProactiveStatus,
    val needsTimezone: Boolean,
    val cardsEnabled: Boolean? = null,
) {
    val partial: Boolean
        get() = cardsEnabled != null && cardsEnabled != enabled

    fun matches(choice: Boolean) = !partial && enabled == choice
}

class ProactivePreferencesService internal constructor(private val api: ApiClient) {
    internal suspend fun readFeedSources() = api.forYouSources()

    internal suspend fun read(
        setting: ProactiveSetting,
        authorized: () -> Boolean,
        sources: suspend () -> ForYouSources,
    ): ProactivePreference? =
        when (setting) {
            ProactiveSetting.MorningBrief ->
                readWithBoundedRetry(authorized) { api.morningBriefPreference() }.toPreference()
            ProactiveSetting.Suggestions -> readSuggestions(authorized, sources)
            ProactiveSetting.WhatsNew -> sources().whatsNew.toSourcePreference()
            ProactiveSetting.Offers -> sources().offers.toSourcePreference()
            ProactiveSetting.SystemUpdates -> sources().systemUpdates.toSourcePreference()
        }

    private suspend fun readSuggestions(
        authorized: () -> Boolean,
        readSources: suspend () -> ForYouSources,
    ): ProactivePreference? {
        return try {
            coroutineScope {
                val sources = async(start = CoroutineStart.UNDISPATCHED) { readSources() }
                val schedule =
                    readWithBoundedRetry(authorized) { api.proactiveSuggestionsPreference() }
                schedule.toPreference(sources.await().suggestions)
            }
        } catch (error: ApiFailure.Http) {
            if (error.status == 403) null else throw error
        }
    }

    internal suspend fun update(setting: ProactiveSetting, enabled: Boolean): ProactivePreference =
        when (setting) {
            ProactiveSetting.MorningBrief -> api.setMorningBriefPreference(enabled).toPreference()
            ProactiveSetting.Suggestions -> {
                val saved = api.setProactiveSuggestionsWithFeed(enabled)
                // The response confirms the automation preference. The same transaction sets
                // card delivery to the requested value, even if schedule preparation failed.
                saved.toPreference(enabled)
            }
            ProactiveSetting.WhatsNew ->
                api.updateForYouSources(UpdateForYouSources(whatsNew = enabled))
                    .whatsNew
                    .toSourcePreference()
            ProactiveSetting.Offers ->
                api.updateForYouSources(UpdateForYouSources(offers = enabled))
                    .offers
                    .toSourcePreference()
            ProactiveSetting.SystemUpdates ->
                api.updateForYouSources(UpdateForYouSources(systemUpdates = enabled))
                    .systemUpdates
                    .toSourcePreference()
        }
}

private fun Boolean.toSourcePreference() =
    ProactivePreference(
        enabled = this,
        status = if (this) ProactiveStatus.Enabled else ProactiveStatus.Paused,
        needsTimezone = false,
    )

private fun MorningBriefPreference.toPreference() =
    ProactivePreference(
        enabled,
        when (status) {
            MorningBriefPreferenceStatus.PREPARING -> ProactiveStatus.Preparing
            MorningBriefPreferenceStatus.ENABLED -> ProactiveStatus.Enabled
            MorningBriefPreferenceStatus.PAUSED -> ProactiveStatus.Paused
            MorningBriefPreferenceStatus.ERROR -> ProactiveStatus.Error
        },
        unavailableReason != null,
    )

private fun ProactiveSuggestionsPreference.toPreference(cardsEnabled: Boolean) =
    ProactivePreference(
        enabled,
        when (status) {
            ProactiveSuggestionsPreferenceStatus.PREPARING -> ProactiveStatus.Preparing
            ProactiveSuggestionsPreferenceStatus.ENABLED -> ProactiveStatus.Enabled
            ProactiveSuggestionsPreferenceStatus.PAUSED -> ProactiveStatus.Paused
            ProactiveSuggestionsPreferenceStatus.ERROR -> ProactiveStatus.Error
        },
        unavailableReason != null,
        cardsEnabled,
    )
