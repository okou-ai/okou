package ai.okou.android.api

import ai.okou.android.api.generated.InitializePreferencesRequestLocale
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class InitialLocaleTest {
    @Test
    fun initialLocaleMapsChineseScriptsAndFallbacks() {
        assertEquals(
            InitializePreferencesRequestLocale.ZH_HANS,
            initialLocale(Locale.forLanguageTag("zh-Hans-CN")),
        )
        assertEquals(
            InitializePreferencesRequestLocale.ZH_HANT,
            initialLocale(Locale.forLanguageTag("zh-TW")),
        )
        assertEquals(
            InitializePreferencesRequestLocale.ID_ID,
            initialLocale(Locale.forLanguageTag("id-ID")),
        )
        assertEquals(
            InitializePreferencesRequestLocale.EN_US,
            initialLocale(Locale.forLanguageTag("sv-SE")),
        )
    }
}
