package ai.okou.android.settings

import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.settings.MorningBriefPreference
import ai.okou.android.api.generated.settings.MorningBriefPreferenceStatus
import ai.okou.android.api.generated.settings.ProactiveSuggestionsPreference
import ai.okou.android.api.generated.settings.ProactiveSuggestionsPreferenceStatus
import ai.okou.android.api.generated.settings.SetMorningBriefPreference
import ai.okou.android.api.generated.settings.SetProactiveSuggestionsPreference
import ai.okou.android.api.generated.settings.SettingsApi
import ai.okou.android.api.generated.settings.UpdateForYouSources
import kotlinx.serialization.Serializable
import retrofit2.Response

enum class ProactiveSetting(val cacheKey: String, val usesFeedSources: Boolean) {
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

    internal suspend fun readFeedSources(onDispatch: () -> Unit = {}) =
        transport.read(api) {
            // Token lookup can suspend, and renewal can dispatch this GET a second time.
            onDispatch()
            forYouSources(it)
        }

    internal suspend fun readMorningBrief() =
        transport.read(api) { morningBriefPreference(it) }.toPreference()

    internal suspend fun readSuggestionsSchedule() =
        transport.read(api) { proactiveSuggestionsPreference(it) }

    internal suspend fun update(
        setting: ProactiveSetting,
        enabled: Boolean,
        onDispatch: () -> Unit = {},
    ): ProactivePreference {
        suspend fun <T> write(request: suspend SettingsApi.(String) -> Response<T>) =
            transport.write(api) {
                onDispatch()
                request(it)
            }

        return when (setting) {
            ProactiveSetting.MorningBrief ->
                write { updateMorningBriefPreference(it, SetMorningBriefPreference(enabled)) }
                    .toPreference()
            ProactiveSetting.Suggestions -> {
                val saved = write {
                    updateProactiveSuggestionsWithFeed(
                        it,
                        SetProactiveSuggestionsPreference(enabled),
                    )
                }
                // The response confirms the automation preference. The same transaction sets
                // card delivery to the requested value, even if schedule preparation failed.
                saved.toPreference(cardsEnabled = enabled)
            }
            ProactiveSetting.WhatsNew ->
                write { updateForYouSources(it, UpdateForYouSources(whatsNew = enabled)) }
                    .whatsNew
                    .toSourcePreference()
            ProactiveSetting.Offers ->
                write { updateForYouSources(it, UpdateForYouSources(offers = enabled)) }
                    .offers
                    .toSourcePreference()
            ProactiveSetting.SystemUpdates ->
                write { updateForYouSources(it, UpdateForYouSources(systemUpdates = enabled)) }
                    .systemUpdates
                    .toSourcePreference()
        }
    }
}

internal fun Boolean.toSourcePreference() =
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

internal fun ProactiveSuggestionsPreference.toPreference(cardsEnabled: Boolean) =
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
