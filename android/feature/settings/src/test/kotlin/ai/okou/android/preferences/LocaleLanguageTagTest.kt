package ai.okou.android.preferences

import ai.okou.android.api.generated.UserPreferencesLocale
import org.junit.Assert.assertEquals
import org.junit.Test

class LocaleLanguageTagTest {
    @Test
    fun generatedLocaleNamesPreserveChineseScriptsAndCanonicalLanguageTags() {
        assertEquals("zh-Hans", UserPreferencesLocale.ZH_HANS.languageTag())
        assertEquals("zh-Hant", UserPreferencesLocale.ZH_HANT.languageTag())
        assertEquals("pt-BR", UserPreferencesLocale.PT_BR.languageTag())
        assertEquals("id-ID", UserPreferencesLocale.ID_ID.languageTag())
    }
}
