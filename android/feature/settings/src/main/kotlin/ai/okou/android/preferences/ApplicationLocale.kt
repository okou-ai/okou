package ai.okou.android.preferences

import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

fun MemberLocale.languageTag(): String =
    Locale.forLanguageTag(name.replace('_', '-')).toLanguageTag()

/** Invoked on Main only after the root verifies the presented workspace generation. */
fun applyApplicationLocale(locale: MemberLocale) =
    updateApplicationLocales(LocaleListCompat.forLanguageTags(locale.languageTag()))

fun resetApplicationLocale() = updateApplicationLocales(LocaleListCompat.getEmptyLocaleList())

private fun updateApplicationLocales(requested: LocaleListCompat) {
    if (AppCompatDelegate.getApplicationLocales() != requested) {
        AppCompatDelegate.setApplicationLocales(requested)
    }
}
