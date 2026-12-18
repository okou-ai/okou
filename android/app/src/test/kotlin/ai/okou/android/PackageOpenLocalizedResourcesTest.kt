package ai.okou.android

import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.preferences.languageTag
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35])
class PackageOpenLocalizedResourcesTest {
    private fun resourcesFor(tag: String): Resources {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val configuration =
            Configuration(context.resources.configuration).apply {
                setLocales(LocaleList.forLanguageTags(tag))
            }
        return context.createConfigurationContext(configuration).resources
    }

    @Test
    fun packageOpenConfirmationCopyResolvesNonBlankAndLocalizedAcrossAllTwelveLocales() {
        val english = resourcesFor("en-US")
        val expectedPlain =
            mapOf(
                MediaR.string.artifact_open_package_title to "Open app package?",
                MediaR.string.artifact_open_package_confirm to "Open anyway",
            )
        for ((id, expected) in expectedPlain) {
            assertEquals(expected, english.getString(id))
        }
        val sampleFile = "release-build.apk"
        val englishMessage =
            english.getString(MediaR.string.artifact_open_package_message, sampleFile)
        assertEquals(
            "release-build.apk is an Android app package and may install an app on your device. Only open it if you trust the source.",
            englishMessage,
        )

        for (locale in UserPreferencesLocale.entries) {
            if (locale == UserPreferencesLocale.EN_US) continue
            val tag = locale.languageTag()
            val localized = resourcesFor(tag)
            for ((id, englishValue) in expectedPlain) {
                val value = localized.getString(id)
                assertTrue(
                    "$tag ${english.getResourceEntryName(id)}: $value",
                    value.isNotBlank() && value != englishValue,
                )
            }
            val message =
                localized.getString(MediaR.string.artifact_open_package_message, sampleFile)
            assertTrue(
                "$tag artifact_open_package_message: $message",
                message.isNotBlank() && sampleFile in message && message != englishMessage,
            )
        }
    }
}
