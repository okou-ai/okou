package ai.okou.android.settings

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.settings.ForYouSources
import ai.okou.android.api.generated.settings.MorningBriefPreference
import ai.okou.android.api.generated.settings.MorningBriefPreferenceStatus
import ai.okou.android.api.generated.settings.ProactiveSuggestionsPreference
import ai.okou.android.api.generated.settings.ProactiveSuggestionsPreferenceStatus
import ai.okou.android.api.generated.settings.SetMorningBriefPreference
import ai.okou.android.api.generated.settings.SetProactiveSuggestionsPreference
import ai.okou.android.api.generated.settings.SettingsApi
import ai.okou.android.api.generated.settings.UpdateForYouSources
import ai.okou.android.api.readWithBoundedRetry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable

enum class ProactiveSetting(val cacheKey: String, val writesFeedSources: Boolean) {
    MorningBrief("morning-brief", false),
    Suggestions("suggestions-with-feed", true),
    WhatsNew("for-you-whats-new", true),
    Offers("for-you-offers", true),
    SystemUpdates("for-you-system-updates", true),
}

@Serializable
enum class ProactiveStatus {
    Preparing,
    Enabled,
    Paused,
    Error,
}

@Serializable
data class ProactivePreference(
    val enabled: Boolean,
    val status: ProactiveStatus,
    val needsTimezone: Boolean,
    val cardsEnabled: Boolean? = null,
) {
    val partial: Boolean
        get() = cardsEnabled != null && cardsEnabled != enabled

    fun matches(choice: Boolean) = !partial && enabled == choice
}

class ProactivePreferencesService
internal constructor(
    private val transport: ApiTransport,
    private val api: ApiTransport.Service<SettingsApi>,
) {
    constructor(transport: ApiTransport) : this(transport, transport.createService<SettingsApi>())

    internal suspend fun readFeedSources() = transport.read(api) { forYouSources(it) }

    internal suspend fun read(
        setting: ProactiveSetting,
        authorized: () -> Boolean,
        sources: suspend () -> ForYouSources,
    ): ProactivePreference? =
        when (setting) {
            ProactiveSetting.MorningBrief ->
                readWithBoundedRetry(authorized) {
                        transport.read(api) { morningBriefPreference(it) }
                    }
                    .toPreference()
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
                    readWithBoundedRetry(authorized) {
                        transport.read(api) { proactiveSuggestionsPreference(it) }
                    }
                schedule.toPreference(sources.await().suggestions)
            }
        } catch (error: ApiFailure.Http) {
            if (error.status == 403) null else throw error
        }
    }

    internal suspend fun update(setting: ProactiveSetting, enabled: Boolean): ProactivePreference =
        when (setting) {
            ProactiveSetting.MorningBrief ->
                transport
                    .write(api) {
                        updateMorningBriefPreference(it, SetMorningBriefPreference(enabled))
                    }
                    .toPreference()
            ProactiveSetting.Suggestions -> {
                val saved =
                    transport.write(api) {
                        updateProactiveSuggestionsWithFeed(
                            it,
                            SetProactiveSuggestionsPreference(enabled),
                        )
                    }
                // The response confirms the automation preference. The same transaction sets
                // card delivery to the requested value, even if schedule preparation failed.
                saved.toPreference(enabled)
            }
            ProactiveSetting.WhatsNew ->
                transport
                    .write(api) { updateForYouSources(it, UpdateForYouSources(whatsNew = enabled)) }
                    .whatsNew
                    .toSourcePreference()
            ProactiveSetting.Offers ->
                transport
                    .write(api) { updateForYouSources(it, UpdateForYouSources(offers = enabled)) }
                    .offers
                    .toSourcePreference()
            ProactiveSetting.SystemUpdates ->
                transport
                    .write(api) {
                        updateForYouSources(it, UpdateForYouSources(systemUpdates = enabled))
                    }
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
