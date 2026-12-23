package ai.okou.android.preferences

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.settings.InitializePreferencesRequest
import ai.okou.android.api.generated.settings.InitializePreferencesRequestLocale
import ai.okou.android.api.generated.settings.SettingsApi
import ai.okou.android.api.generated.settings.UpdatePreferencesRequest
import ai.okou.android.api.generated.settings.UpdatePreferencesRequestColorTheme
import ai.okou.android.api.generated.settings.UpdatePreferencesRequestDebugRunDuration
import ai.okou.android.api.generated.settings.UpdatePreferencesRequestLocale
import ai.okou.android.api.generated.settings.UpdatePreferencesRequestTheme
import ai.okou.android.api.generated.settings.UserPreferences
import ai.okou.android.api.generated.settings.UserPreferencesColorTheme
import ai.okou.android.api.generated.settings.UserPreferencesLocale
import ai.okou.android.api.generated.settings.UserPreferencesSupportedLocalesItem
import ai.okou.android.api.generated.settings.UserPreferencesTheme
import ai.okou.android.auth.initialTimezone
import java.util.Locale
import kotlin.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class MemberTheme {
    @SerialName("light") LIGHT,
    @SerialName("dark") DARK,
    @SerialName("system") SYSTEM,
}

@Serializable
enum class MemberColorTheme {
    @SerialName("default") DEFAULT,
    @SerialName("golden-hour") GOLDEN_HOUR,
    @SerialName("citrus-spark") CITRUS_SPARK,
    @SerialName("berry-blush") BERRY_BLUSH,
    @SerialName("cotton-sky") COTTON_SKY,
    @SerialName("blue-horizon") BLUE_HORIZON,
    @SerialName("daydream") DAYDREAM,
    @SerialName("deep-lagoon") DEEP_LAGOON,
}

@Serializable
enum class MemberLocale {
    @SerialName("en-US") EN_US,
    @SerialName("pt-BR") PT_BR,
    @SerialName("ja-JP") JA_JP,
    @SerialName("ko-KR") KO_KR,
    @SerialName("id-ID") ID_ID,
    @SerialName("de-DE") DE_DE,
    @SerialName("es-ES") ES_ES,
    @SerialName("it-IT") IT_IT,
    @SerialName("fr-FR") FR_FR,
    @SerialName("hi-IN") HI_IN,
    @SerialName("zh-Hans") ZH_HANS,
    @SerialName("zh-Hant") ZH_HANT,
}

enum class DebugRunDuration(val label: String) {
    OneMinute("1min"),
    FiveMinutes("5min"),
    OneHour("1h"),
    OneDay("24h"),
    SevenDays("7d"),
}

data class MemberPreferences(
    val timezone: String?,
    val locale: MemberLocale?,
    val supportedLocales: List<MemberLocale>,
    val theme: MemberTheme? = null,
    val colorTheme: MemberColorTheme? = null,
    val debugRunUntil: Instant? = null,
)

data class MemberPreferencesUpdate(
    val timezone: String? = null,
    val locale: MemberLocale? = null,
    val theme: MemberTheme? = null,
    val colorTheme: MemberColorTheme? = null,
    val debugRunDuration: DebugRunDuration? = null,
)

interface MemberPreferencesService {
    suspend fun preferences(): MemberPreferences

    suspend fun updatePreferences(update: MemberPreferencesUpdate): MemberPreferences
}

class CanonicalMemberPreferencesService
internal constructor(
    private val transport: ApiTransport,
    private val api: ApiTransport.Service<SettingsApi>,
    private val locale: MemberLocale = initialLocale(Locale.getDefault()),
    private val timezone: String? = initialTimezone(),
) : MemberPreferencesService {
    constructor(
        transport: ApiTransport,
        locale: MemberLocale = initialLocale(Locale.getDefault()),
        timezone: String? = initialTimezone(),
    ) : this(transport, transport.createService<SettingsApi>(), locale, timezone)

    override suspend fun preferences(): MemberPreferences {
        val existing =
            try {
                transport.read(api) { preferences(it) }
            } catch (error: ApiFailure.Http) {
                if (error.status != 409) throw error
                null
            }
        val wire =
            if (existing != null && existing.initialized()) existing
            else {
                transport.write(api) {
                    initializePreferences(
                        it,
                        InitializePreferencesRequest(
                            timezone = timezone,
                            locale = locale.toInitializeWire(),
                        ),
                    )
                }
            }
        check(wire.initialized()) { "Workspace initialization is incomplete" }
        return wire.toDomain()
    }

    override suspend fun updatePreferences(update: MemberPreferencesUpdate): MemberPreferences =
        transport
            .write(api) { updatePreferences(it, update.toWire()) }
            .also { check(it.initialized()) { "Workspace preferences are incomplete" } }
            .toDomain()
}

private fun UserPreferences.initialized(): Boolean =
    memoryInitialized &&
        locale != null &&
        // The canonical API validates IANA names. Older Android tzdata must not reject newer zones.
        !timezone.isNullOrBlank()

private fun UserPreferences.toDomain(): MemberPreferences =
    MemberPreferences(
        timezone = timezone,
        locale = locale?.toDomain(),
        supportedLocales = supportedLocales.map { it.toDomain() },
        theme = theme?.toDomain(),
        colorTheme = colorTheme?.toDomain(),
        debugRunUntil = debugRunUntil?.let { Instant.parse(it) },
    )

private fun MemberPreferencesUpdate.toWire(): UpdatePreferencesRequest =
    UpdatePreferencesRequest(
        timezone = timezone,
        locale = locale?.toUpdateWire(),
        theme = theme?.toUpdateWire(),
        colorTheme = colorTheme?.toUpdateWire(),
        debugRunDuration = debugRunDuration?.toUpdateWire(),
    )

private fun DebugRunDuration.toUpdateWire(): UpdatePreferencesRequestDebugRunDuration =
    when (this) {
        DebugRunDuration.OneMinute -> UpdatePreferencesRequestDebugRunDuration.VALUE_1MIN
        DebugRunDuration.FiveMinutes -> UpdatePreferencesRequestDebugRunDuration.VALUE_5MIN
        DebugRunDuration.OneHour -> UpdatePreferencesRequestDebugRunDuration.VALUE_1H
        DebugRunDuration.OneDay -> UpdatePreferencesRequestDebugRunDuration.VALUE_24H
        DebugRunDuration.SevenDays -> UpdatePreferencesRequestDebugRunDuration.VALUE_7D
    }

private fun UserPreferencesTheme.toDomain(): MemberTheme =
    when (this) {
        UserPreferencesTheme.LIGHT -> MemberTheme.LIGHT
        UserPreferencesTheme.DARK -> MemberTheme.DARK
        UserPreferencesTheme.SYSTEM -> MemberTheme.SYSTEM
    }

private fun MemberTheme.toUpdateWire(): UpdatePreferencesRequestTheme =
    when (this) {
        MemberTheme.LIGHT -> UpdatePreferencesRequestTheme.LIGHT
        MemberTheme.DARK -> UpdatePreferencesRequestTheme.DARK
        MemberTheme.SYSTEM -> UpdatePreferencesRequestTheme.SYSTEM
    }

private fun UserPreferencesColorTheme.toDomain(): MemberColorTheme =
    when (this) {
        UserPreferencesColorTheme.DEFAULT -> MemberColorTheme.DEFAULT
        UserPreferencesColorTheme.GOLDEN_HOUR -> MemberColorTheme.GOLDEN_HOUR
        UserPreferencesColorTheme.CITRUS_SPARK -> MemberColorTheme.CITRUS_SPARK
        UserPreferencesColorTheme.BERRY_BLUSH -> MemberColorTheme.BERRY_BLUSH
        UserPreferencesColorTheme.COTTON_SKY -> MemberColorTheme.COTTON_SKY
        UserPreferencesColorTheme.BLUE_HORIZON -> MemberColorTheme.BLUE_HORIZON
        UserPreferencesColorTheme.DAYDREAM -> MemberColorTheme.DAYDREAM
        UserPreferencesColorTheme.DEEP_LAGOON -> MemberColorTheme.DEEP_LAGOON
    }

private fun MemberColorTheme.toUpdateWire(): UpdatePreferencesRequestColorTheme =
    when (this) {
        MemberColorTheme.DEFAULT -> UpdatePreferencesRequestColorTheme.DEFAULT
        MemberColorTheme.GOLDEN_HOUR -> UpdatePreferencesRequestColorTheme.GOLDEN_HOUR
        MemberColorTheme.CITRUS_SPARK -> UpdatePreferencesRequestColorTheme.CITRUS_SPARK
        MemberColorTheme.BERRY_BLUSH -> UpdatePreferencesRequestColorTheme.BERRY_BLUSH
        MemberColorTheme.COTTON_SKY -> UpdatePreferencesRequestColorTheme.COTTON_SKY
        MemberColorTheme.BLUE_HORIZON -> UpdatePreferencesRequestColorTheme.BLUE_HORIZON
        MemberColorTheme.DAYDREAM -> UpdatePreferencesRequestColorTheme.DAYDREAM
        MemberColorTheme.DEEP_LAGOON -> UpdatePreferencesRequestColorTheme.DEEP_LAGOON
    }

private fun UserPreferencesLocale.toDomain(): MemberLocale =
    when (this) {
        UserPreferencesLocale.EN_US -> MemberLocale.EN_US
        UserPreferencesLocale.PT_BR -> MemberLocale.PT_BR
        UserPreferencesLocale.JA_JP -> MemberLocale.JA_JP
        UserPreferencesLocale.KO_KR -> MemberLocale.KO_KR
        UserPreferencesLocale.ID_ID -> MemberLocale.ID_ID
        UserPreferencesLocale.DE_DE -> MemberLocale.DE_DE
        UserPreferencesLocale.ES_ES -> MemberLocale.ES_ES
        UserPreferencesLocale.IT_IT -> MemberLocale.IT_IT
        UserPreferencesLocale.FR_FR -> MemberLocale.FR_FR
        UserPreferencesLocale.HI_IN -> MemberLocale.HI_IN
        UserPreferencesLocale.ZH_HANS -> MemberLocale.ZH_HANS
        UserPreferencesLocale.ZH_HANT -> MemberLocale.ZH_HANT
    }

private fun UserPreferencesSupportedLocalesItem.toDomain(): MemberLocale =
    when (this) {
        UserPreferencesSupportedLocalesItem.EN_US -> MemberLocale.EN_US
        UserPreferencesSupportedLocalesItem.PT_BR -> MemberLocale.PT_BR
        UserPreferencesSupportedLocalesItem.JA_JP -> MemberLocale.JA_JP
        UserPreferencesSupportedLocalesItem.KO_KR -> MemberLocale.KO_KR
        UserPreferencesSupportedLocalesItem.ID_ID -> MemberLocale.ID_ID
        UserPreferencesSupportedLocalesItem.DE_DE -> MemberLocale.DE_DE
        UserPreferencesSupportedLocalesItem.ES_ES -> MemberLocale.ES_ES
        UserPreferencesSupportedLocalesItem.IT_IT -> MemberLocale.IT_IT
        UserPreferencesSupportedLocalesItem.FR_FR -> MemberLocale.FR_FR
        UserPreferencesSupportedLocalesItem.HI_IN -> MemberLocale.HI_IN
        UserPreferencesSupportedLocalesItem.ZH_HANS -> MemberLocale.ZH_HANS
        UserPreferencesSupportedLocalesItem.ZH_HANT -> MemberLocale.ZH_HANT
    }

private fun MemberLocale.toInitializeWire(): InitializePreferencesRequestLocale =
    when (this) {
        MemberLocale.EN_US -> InitializePreferencesRequestLocale.EN_US
        MemberLocale.PT_BR -> InitializePreferencesRequestLocale.PT_BR
        MemberLocale.JA_JP -> InitializePreferencesRequestLocale.JA_JP
        MemberLocale.KO_KR -> InitializePreferencesRequestLocale.KO_KR
        MemberLocale.ID_ID -> InitializePreferencesRequestLocale.ID_ID
        MemberLocale.DE_DE -> InitializePreferencesRequestLocale.DE_DE
        MemberLocale.ES_ES -> InitializePreferencesRequestLocale.ES_ES
        MemberLocale.IT_IT -> InitializePreferencesRequestLocale.IT_IT
        MemberLocale.FR_FR -> InitializePreferencesRequestLocale.FR_FR
        MemberLocale.HI_IN -> InitializePreferencesRequestLocale.HI_IN
        MemberLocale.ZH_HANS -> InitializePreferencesRequestLocale.ZH_HANS
        MemberLocale.ZH_HANT -> InitializePreferencesRequestLocale.ZH_HANT
    }

private fun MemberLocale.toUpdateWire(): UpdatePreferencesRequestLocale =
    when (this) {
        MemberLocale.EN_US -> UpdatePreferencesRequestLocale.EN_US
        MemberLocale.PT_BR -> UpdatePreferencesRequestLocale.PT_BR
        MemberLocale.JA_JP -> UpdatePreferencesRequestLocale.JA_JP
        MemberLocale.KO_KR -> UpdatePreferencesRequestLocale.KO_KR
        MemberLocale.ID_ID -> UpdatePreferencesRequestLocale.ID_ID
        MemberLocale.DE_DE -> UpdatePreferencesRequestLocale.DE_DE
        MemberLocale.ES_ES -> UpdatePreferencesRequestLocale.ES_ES
        MemberLocale.IT_IT -> UpdatePreferencesRequestLocale.IT_IT
        MemberLocale.FR_FR -> UpdatePreferencesRequestLocale.FR_FR
        MemberLocale.HI_IN -> UpdatePreferencesRequestLocale.HI_IN
        MemberLocale.ZH_HANS -> UpdatePreferencesRequestLocale.ZH_HANS
        MemberLocale.ZH_HANT -> UpdatePreferencesRequestLocale.ZH_HANT
    }
