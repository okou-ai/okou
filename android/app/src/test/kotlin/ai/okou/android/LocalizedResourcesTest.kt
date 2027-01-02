package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.account.R as AccountR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.feature.authenticatedweb.R as AuthenticatedWebR
import ai.okou.android.feature.composer.R as ComposerR
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.feature.foryou.R as ForYouR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.feature.workspaceselection.R as SelectionR
import ai.okou.android.preferences.MemberLocale
import ai.okou.android.preferences.languageTag
import android.content.Context
import android.content.res.*
import android.os.LocaleList
import androidx.appcompat.R as AppCompatR
import androidx.test.core.app.ApplicationProvider
import com.clerk.ui.R as ClerkUiR
import com.google.android.gms.base.R as PlayServicesBaseR
import java.util.Locale
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalizedResourcesTest {
    private val supportedTags = MemberLocale.entries.map { it.languageTag() }

    @Test
    @Config(sdk = [28, 35])
    fun nativeLocaleMatchingSupportsEveryLanguageAndChineseScriptFallback() {
        val english = resourcesFor("en-US")
        // Pick a label from each module whose translations differ from its English fallback.
        val labels =
            listOf(
                R.string.settings,
                SettingsR.string.appearance_dark,
                ForYouR.string.for_you_empty,
                AccountR.string.sign_in_welcome,
                SelectionR.string.auth_choose_workspace,
                ComposerR.string.chat_attachment_unavailable,
                ConnectorsR.string.connector_name_skip,
                CardsR.string.conversation_action_unavailable_title,
                MediaR.string.artifact_find,
                MediaR.string.result_loading_preview,
                ArtifactsR.string.artifact_find_hint,
                ArtifactsR.string.result_view_all,
                AuthenticatedWebR.string.authenticated_web_load_failed,
                ConversationR.string.conversation_open_browser,
            )
        for (tag in supportedTags) {
            val resources = resourcesFor(tag)
            assertEquals(tag, "Okou", resources.getString(UiR.string.app_name))
            for (id in labels) {
                val label = resources.getString(id)
                val message = "$tag ${resources.getResourceEntryName(id)}"
                assertTrue(message, label.isNotBlank())
                if (tag != "en-US") assertNotEquals(message, english.getString(id), label)
            }
        }

        val aliases =
            mapOf(
                "zh-CN" to "zh-Hans",
                "zh-TW" to "zh-Hant",
                "zh-HK" to "zh-Hant",
                "fr-CA" to "fr-FR",
            )
        for ((tag, expected) in aliases) {
            val actual = resourcesFor(tag)
            val canonical = resourcesFor(expected)
            for (id in labels) assertEquals(tag, canonical.getString(id), actual.getString(id))
        }
        assertNotEquals(
            resourcesFor("zh-Hans").getString(R.string.settings),
            resourcesFor("zh-Hant").getString(R.string.settings),
        )

        // Verify androidResources.localeFilters retains third-party library translations for
        // supported locales (including zh-rCN/zh-rTW/zh-rHK, pt-rBR, and values-in) while pruning
        // unsupported library-only locales back to English.
        val navigateUp = AppCompatR.string.abc_action_bar_up_description
        val playEnable = PlayServicesBaseR.string.common_google_play_services_enable_button
        val clerkSignUp = ClerkUiR.string.clerk_sign_up
        val englishNavigateUp = english.getString(navigateUp)
        val englishPlayEnable = english.getString(playEnable)
        val englishClerkSignUp = english.getString(clerkSignUp)

        val simplifiedUp = resourcesFor("zh-CN").getString(navigateUp)
        val traditionalUp = resourcesFor("zh-TW").getString(navigateUp)
        assertTrue(simplifiedUp.isNotBlank() && simplifiedUp != englishNavigateUp)
        assertTrue(traditionalUp.isNotBlank() && traditionalUp != englishNavigateUp)
        assertTrue(simplifiedUp != traditionalUp)
        assertEquals(simplifiedUp, resourcesFor("zh-Hans").getString(navigateUp))
        assertEquals(traditionalUp, resourcesFor("zh-Hant").getString(navigateUp))
        assertEquals(traditionalUp, resourcesFor("zh-HK").getString(navigateUp))
        for (tag in listOf("zh-CN", "zh-Hans")) assertTrue(
            tag,
            resourcesFor(tag).getString(clerkSignUp) != englishClerkSignUp,
        )
        for (tag in listOf("pt-BR", "id-ID", "zh-CN", "zh-TW", "zh-HK")) {
            val translated = resourcesFor(tag).getString(playEnable)
            assertTrue(tag, translated.isNotBlank() && translated != englishPlayEnable)
        }
        for (prunedTag in listOf("ru-RU", "ar-SA")) {
            val pruned = resourcesFor(prunedTag)
            assertEquals(prunedTag, englishNavigateUp, pruned.getString(navigateUp))
            assertEquals(prunedTag, englishPlayEnable, pruned.getString(playEnable))
            assertEquals(prunedTag, englishClerkSignUp, pruned.getString(clerkSignUp))
        }
    }

    @Test
    fun imageStacksUseTheLocalizedImageCount() {
        val images = MediaR.plurals.result_images
        val english = resourcesFor("en-US")
        assertEquals("1 image", english.getQuantityString(images, 1, 1))
        assertEquals("2 images", english.getQuantityString(images, 2, 2))
        assertEquals("2 张图片", resourcesFor("zh-Hans").getQuantityString(images, 2, 2))
    }

    @Test
    fun replyDurationUsesEachLanguagePatternForTheCompoundUnit() {
        for (tag in supportedTags) {
            val resources = resourcesFor(tag)
            val hours = resources.getString(ConversationR.string.conversation_work_hours, 1)
            val minutes = resources.getString(ConversationR.string.conversation_work_minutes, 29)
            val separator =
                when (tag) {
                    "ja-JP" -> ""
                    "fr-FR" -> "\u00A0"
                    else -> " "
                }
            assertEquals(
                tag,
                hours + separator + minutes,
                formatWorkDuration(resources, WorkDuration(1, 29, 0)),
            )
        }
    }

    @Test
    fun replyDurationOmitsZeroTrailingUnitsAndKeepsTheElapsedSuffixAttachedInJapanese() {
        val resources = resourcesFor("ja-JP")
        assertEquals("1秒", formatWorkDuration(resources, WorkDuration(0, 0, 1)))
        assertEquals("46秒", formatWorkDuration(resources, WorkDuration(0, 0, 46)))
        val minute = formatWorkDuration(resources, WorkDuration(0, 1, 0))
        assertEquals("1分", minute)
        assertEquals("2時間", formatWorkDuration(resources, WorkDuration(2, 0, 0)))
        assertEquals(
            "1分作業中",
            resources.getString(ConversationR.string.conversation_work_elapsed, minute),
        )
    }

    @Test
    @Config(sdk = [28, 35])
    fun connectorPolicyDurationShowsDaysAndOmitsZeroParts() {
        for (seconds in listOf(-5, 0, 1, 10)) assertEquals(
            "1 minute",
            formatRemainingDuration(Locale.US, seconds.seconds),
        )
        assertEquals("45 minutes", formatRemainingDuration(Locale.US, 45.minutes))
        assertEquals("7 days", formatRemainingDuration(Locale.US, 7.days - 1.milliseconds))
        assertEquals("1 hour", formatRemainingDuration(Locale.US, 1.hours))
        val withHours = formatRemainingDuration(Locale.US, 6.days + 23.hours + 16.minutes)
        assertTrue(withHours.contains("6 days") && withHours.contains("23 hours"))
        val expectedText = "2 hours, 30 minutes"
        assertEquals(expectedText, formatRemainingDuration(Locale.US, 2.hours + 30.minutes))
        assertEquals("1 day, 2 hours", formatRemainingDuration(Locale.US, 26.hours))
        val withMinutes = formatRemainingDuration(Locale.US, 1.hours + 3.minutes)
        assertTrue(withMinutes.contains("1 hour") && withMinutes.contains("3 minutes"))
        val actual = resourcesFor("zh-Hans").getString(UiR.string.okou_access_timed, "7天")
        assertEquals("允许 · 剩余 7天", actual)
        val actualValue = resourcesFor("zh-Hant").getString(UiR.string.okou_access_timed, "7天")
        assertEquals("允許 · 剩餘 7天", actualValue)
    }

    @Test
    fun connectorAccountNamingPromptAndPresetsResolveAcrossAllSupportedLocales() {
        val presetIds =
            listOf(
                ConnectorsR.string.connector_name_preset_primary,
                ConnectorsR.string.connector_name_preset_secondary,
                ConnectorsR.string.connector_name_preset_personal,
                ConnectorsR.string.connector_name_preset_work,
                ConnectorsR.string.connector_name_preset_customer,
                ConnectorsR.string.connector_name_preset_company,
            )
        for (tag in supportedTags) {
            val resources = resourcesFor(tag)
            val title =
                resources.getString(ConnectorsR.string.connector_name_prompt_title, "TestMail")
            assertTrue(tag, "TestMail" in title)
            assertTrue(
                tag,
                resources
                    .getString(ConnectorsR.string.connector_name_prompt_description)
                    .isNotBlank(),
            )
            val presets = presetIds.map(resources::getString)
            assertTrue(tag, presets.all(String::isNotBlank))
            assertEquals(tag, presetIds.size, presets.toSet().size)
        }
    }

    @Test
    fun previewFindShowsEmptyStatesAndBothCountsAcrossAllSupportedLocales() {
        for (tag in supportedTags) {
            val resources = resourcesFor(tag)
            for (id in
                listOf(
                    ArtifactsR.string.artifact_find_no_matching_files,
                    ArtifactsR.string.artifact_find_no_matching_rows,
                )) assertTrue(tag, resources.getString(id).isNotBlank())
            for (id in
                listOf(
                    ArtifactsR.plurals.artifact_find_filtered_files,
                    ArtifactsR.plurals.artifact_find_filtered_rows,
                )) {
                val counts = resources.getQuantityString(id, 37, 12, 37)
                assertTrue("$tag $counts", "12" in counts && "37" in counts)
            }
        }
    }
}

private fun resourcesFor(tag: String): Resources {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val configuration =
        Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags(tag))
        }
    return context.createConfigurationContext(configuration).resources
}
