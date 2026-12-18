package ai.okou.android.preferences

import java.util.Locale

/** Use the same device language match for initialization and the Settings preview. */
fun initialLocale(locale: Locale): MemberLocale =
    when (locale.language) {
        "pt" -> MemberLocale.PT_BR
        "ja" -> MemberLocale.JA_JP
        "ko" -> MemberLocale.KO_KR
        "id",
        "in" -> MemberLocale.ID_ID
        "de" -> MemberLocale.DE_DE
        "es" -> MemberLocale.ES_ES
        "it" -> MemberLocale.IT_IT
        "fr" -> MemberLocale.FR_FR
        "hi" -> MemberLocale.HI_IN
        "zh" ->
            if (
                locale.script == "Hant" ||
                    locale.script != "Hans" && locale.country in setOf("TW", "HK", "MO")
            )
                MemberLocale.ZH_HANT
            else MemberLocale.ZH_HANS
        else -> MemberLocale.EN_US
    }
