package ai.okou.android

import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.feature.artifacts.R as ArtifactsR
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
class ZipLocalizedResourcesTest {
    private fun resourcesFor(tag: String): Resources {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val configuration =
            Configuration(context.resources.configuration).apply {
                setLocales(LocaleList.forLanguageTags(tag))
            }
        return context.createConfigurationContext(configuration).resources
    }

    @Test
    fun zipCopyResolvesNonBlankAndLocalizedAcrossAllTwelveAndroidLocales() {
        val expectedEnglish =
            mapOf(
                ArtifactsR.string.artifact_zip to "Archive",
                ArtifactsR.string.artifact_zip_encrypted_label to "Encrypted",
                ArtifactsR.string.artifact_zip_all_encrypted_notice to
                    "All files in this archive are encrypted and can’t be previewed.",
                R.string.artifact_zip_entry_encrypted to
                    "This file is encrypted and can’t be previewed",
                ArtifactsR.string.artifact_zip_empty to "This archive is empty",
                ArtifactsR.string.artifact_zip_too_large to
                    "Archives over 32 MB can’t be previewed",
                ArtifactsR.string.artifact_zip_invalid to "Couldn’t open this archive",
                ArtifactsR.string.artifact_zip_too_many_entries to
                    "This archive has too many files to preview",
                R.string.artifact_zip_entry_too_large to "This file is too large to preview",
                R.string.artifact_zip_entry_unsafe to "This file can’t be previewed safely",
                R.string.artifact_zip_entry_load_failed to "Couldn’t open this file",
                R.string.artifact_zip_back to "Back to archive",
            )
        val allowedEnglishCognates = setOf("fr-FR" to ArtifactsR.string.artifact_zip)
        val english = resourcesFor("en-US")
        for ((id, label) in expectedEnglish) {
            assertEquals(label, english.getString(id))
            assertTrue("en-US should omit ZIP wording: $label", "ZIP" !in label)
        }

        for (locale in UserPreferencesLocale.entries) {
            if (locale == UserPreferencesLocale.EN_US) continue
            val tag = locale.languageTag()
            val localized = resourcesFor(tag)
            for ((id, englishLabel) in expectedEnglish) {
                val value = localized.getString(id)
                val cognateAllowed = (tag to id) in allowedEnglishCognates
                assertTrue(
                    "$tag ${english.getResourceEntryName(id)}: $value",
                    value.isNotBlank() &&
                        (cognateAllowed || value != englishLabel) &&
                        "ZIP" !in value,
                )
            }
        }
        assertEquals("压缩包", resourcesFor("zh-Hans").getString(ArtifactsR.string.artifact_zip))
        assertEquals(
            "无法打开此压缩包",
            resourcesFor("zh-Hans").getString(ArtifactsR.string.artifact_zip_invalid),
        )
        assertEquals("Archive", resourcesFor("fr-FR").getString(ArtifactsR.string.artifact_zip))
    }

    @Test
    fun zipPluralsResolveCorrectlyForSingularAndPluralAcrossLocales() {
        val english = resourcesFor("en-US")
        assertEquals(
            "1 file",
            english.getQuantityString(ArtifactsR.plurals.artifact_zip_file_count, 1, 1),
        )
        assertEquals(
            "3 files",
            english.getQuantityString(ArtifactsR.plurals.artifact_zip_file_count, 3, 3),
        )
        assertEquals(
            "1 encrypted",
            english.getQuantityString(ArtifactsR.plurals.artifact_zip_encrypted_count, 1, 1),
        )
        assertEquals(
            "2 encrypted",
            english.getQuantityString(ArtifactsR.plurals.artifact_zip_encrypted_count, 2, 2),
        )

        for (locale in UserPreferencesLocale.entries) {
            if (locale == UserPreferencesLocale.EN_US) continue
            val tag = locale.languageTag()
            val localized = resourcesFor(tag)
            for (count in listOf(1, 2)) {
                val fileCount =
                    localized.getQuantityString(
                        ArtifactsR.plurals.artifact_zip_file_count,
                        count,
                        count,
                    )
                assertTrue(
                    "$tag file_count($count): $fileCount",
                    fileCount.contains(count.toString()),
                )
                if (count > 1) {
                    assertTrue(
                        "$tag file_count($count) should be localized: $fileCount",
                        fileCount !=
                            english.getQuantityString(
                                ArtifactsR.plurals.artifact_zip_file_count,
                                count,
                                count,
                            ),
                    )
                }
                val encryptedCount =
                    localized.getQuantityString(
                        ArtifactsR.plurals.artifact_zip_encrypted_count,
                        count,
                        count,
                    )
                assertTrue(
                    "$tag encrypted_count($count): $encryptedCount",
                    encryptedCount.contains(count.toString()) &&
                        encryptedCount !=
                            english.getQuantityString(
                                ArtifactsR.plurals.artifact_zip_encrypted_count,
                                count,
                                count,
                            ),
                )
            }
        }
    }

    @Test
    fun truncatedPreviewCopyResolvesNonBlankAndLocalizedAcrossAllTwelveAndroidLocales() {
        val expectedEnglish =
            mapOf(
                ArtifactsR.string.artifact_text_truncated_of_total_exportable to
                    "Showing first %1\$s of %2\$s. Save or open the file for the full content.",
                ArtifactsR.string.artifact_text_truncated_of_total to
                    "Showing first %1\$s of %2\$s.",
                ArtifactsR.string.artifact_text_truncated_exportable to
                    "Showing first %1\$s. Save or open the file for the full content.",
                ArtifactsR.string.artifact_text_truncated to "Showing first %1\$s.",
                ArtifactsR.string.artifact_table_truncated_of_total_exportable to
                    "Showing first %1\$s rows of %2\$s. Save or open the file for the full table.",
                ArtifactsR.string.artifact_table_truncated_of_total to
                    "Showing first %1\$s rows of %2\$s.",
                ArtifactsR.string.artifact_table_truncated_exportable to
                    "Showing first %1\$s rows. Save or open the file for the full table.",
                ArtifactsR.string.artifact_table_truncated to "Showing first %1\$s rows.",
            )
        val english = resourcesFor("en-US")
        for ((id, expected) in expectedEnglish) {
            assertEquals(expected, english.getString(id))
        }

        for (locale in UserPreferencesLocale.entries) {
            if (locale == UserPreferencesLocale.EN_US) continue
            val tag = locale.languageTag()
            val localized = resourcesFor(tag)
            for ((id, englishTemplate) in expectedEnglish) {
                val formatted = localized.getString(id, "262 kB", "4.2 MB")
                val englishFormatted = english.getString(id, "262 kB", "4.2 MB")
                assertTrue(
                    "$tag ${english.getResourceEntryName(id)}: $formatted",
                    formatted.isNotBlank() &&
                        formatted != englishFormatted &&
                        formatted != englishTemplate,
                )
            }
        }
    }
}
