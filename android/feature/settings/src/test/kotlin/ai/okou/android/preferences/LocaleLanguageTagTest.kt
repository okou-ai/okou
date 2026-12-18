package ai.okou.android.preferences

import org.junit.Assert.assertEquals
import org.junit.Test

class LocaleLanguageTagTest {
    @Test
    fun memberLocaleNamesPreserveChineseScriptsAndCanonicalLanguageTags() {
        assertEquals("zh-Hans", MemberLocale.ZH_HANS.languageTag())
        assertEquals("zh-Hant", MemberLocale.ZH_HANT.languageTag())
        assertEquals("pt-BR", MemberLocale.PT_BR.languageTag())
        assertEquals("id-ID", MemberLocale.ID_ID.languageTag())
    }
}
