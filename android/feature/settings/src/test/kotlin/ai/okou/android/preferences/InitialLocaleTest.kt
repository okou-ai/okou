package ai.okou.android.preferences

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class InitialLocaleTest {
    @Test
    fun initialLocaleMapsChineseScriptsAndFallbacks() {
        assertEquals(
            MemberLocale.ZH_HANS,
            initialLocale(Locale.forLanguageTag("zh-Hans-CN")),
        )
        assertEquals(
            MemberLocale.ZH_HANS,
            initialLocale(Locale.forLanguageTag("zh-Hans-TW")),
        )
        assertEquals(
            MemberLocale.ZH_HANT,
            initialLocale(Locale.forLanguageTag("zh-TW")),
        )
        assertEquals(
            MemberLocale.ZH_HANT,
            initialLocale(Locale.forLanguageTag("zh-HK")),
        )
        assertEquals(
            MemberLocale.ID_ID,
            initialLocale(Locale.forLanguageTag("id-ID")),
        )
        assertEquals(
            MemberLocale.EN_US,
            initialLocale(Locale.forLanguageTag("sv-SE")),
        )
    }
}
