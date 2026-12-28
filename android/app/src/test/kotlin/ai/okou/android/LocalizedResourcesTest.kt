package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.feature.foryou.R as ForYouR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.feature.signin.R as SignInR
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
    @Test
    @Config(sdk = [28, 35])
    fun nativeLocaleMatchingSupportsEveryLanguageAndChineseScriptFallback() {
        val cases =
            listOf(
                Triple("en-US", "Settings", "System"),
                Triple("pt-BR", "Configurações", "Sistema"),
                Triple("ja-JP", "設定", "システム"),
                Triple("ko-KR", "설정", "시스템"),
                Triple("id-ID", "Setelan", "Sistem"),
                Triple("de-DE", "Einstellungen", "System"),
                Triple("es-ES", "Ajustes", "Sistema"),
                Triple("it-IT", "Impostazioni", "Sistema"),
                Triple("fr-FR", "Paramètres", "Système"),
                Triple("hi-IN", "सेटिंग", "सिस्टम"),
                Triple("zh-CN", "设置", "跟随系统"),
                Triple("zh-TW", "設定", "跟隨系統"),
                Triple("zh-Hans", "设置", "跟随系统"),
                Triple("zh-Hant", "設定", "跟隨系統"),
                Triple("zh-HK", "設定", "跟隨系統"),
                Triple("fr-CA", "Paramètres", "Système"),
            )
        for ((tag, settings, system) in cases) {
            val resources = resourcesFor(tag)
            assertEquals(tag, settings, resources.getString(R.string.settings))
            assertEquals(tag, system, resources.getString(SettingsR.string.appearance_system))
            assertEquals(tag, "Okou", resources.getString(UiR.string.app_name))
            val caughtUp = resources.getString(ForYouR.string.for_you_empty)
            val signInWelcome = resources.getString(SignInR.string.sign_in_welcome)
            if (tag == "en-US") {
                assertEquals(tag, "All caught up", caughtUp)
                assertEquals(tag, "Welcome to Okou", signInWelcome)
            } else {
                assertTrue(tag, caughtUp.isNotBlank() && caughtUp != "All caught up")
                assertTrue(tag, signInWelcome.isNotBlank() && signInWelcome != "Welcome to Okou")
            }
        }

        // Verify androidResources.localeFilters retains third-party library translations for
        // supported locales (including zh-rCN/zh-rTW/zh-rHK, pt-rBR, and values-in) while pruning
        // unsupported library-only locales back to English.
        val navigateUp = AppCompatR.string.abc_action_bar_up_description
        val playEnable = PlayServicesBaseR.string.common_google_play_services_enable_button
        val clerkSignUp = ClerkUiR.string.clerk_sign_up
        val english = resourcesFor("en-US")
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
    fun replyDurationUsesEachLanguagePatternForTheCompoundUnit() {
        val cases =
            listOf(
                "en-US" to "1 hr 29 min",
                "de-DE" to "1 h 29 min",
                "es-ES" to "1 h 29 min",
                "fr-FR" to "1\u00A0h\u00A029\u00A0min",
                "hi-IN" to "1 घं॰ 29 मि॰",
                "id-ID" to "1 jam 29 menit",
                "it-IT" to "1 h 29 min",
                "ja-JP" to "1時間29分",
                "ko-KR" to "1시간 29분",
                "pt-BR" to "1 h 29 min",
                "zh-Hans" to "1 小时 29 分钟",
                "zh-Hant" to "1 小時 29 分鐘",
            )
        for ((tag, hoursAndMinutes) in cases) {
            val resources = resourcesFor(tag)
            assertEquals(
                tag,
                hoursAndMinutes,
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
        val cases =
            listOf(
                Triple("en-US", "Name your Gmail account", "Skip"),
                Triple("zh-Hans", "给你的Gmail账号起个名字", "跳过"),
                Triple("zh-Hant", "給你的Gmail帳號起個名字", "跳過"),
                Triple("de-DE", "Gmail-Konto benennen", "Überspringen"),
                Triple("es-ES", "Asigna un nombre a tu cuenta de Gmail", "Omitir"),
                Triple("fr-FR", "Nommer votre compte Gmail", "Ignorer"),
                Triple("hi-IN", "अपने Gmail खाते को नाम दें", "छोड़ें"),
                Triple("id-ID", "Beri nama akun Gmail Anda", "Lewati"),
                Triple("it-IT", "Assegna un nome al tuo account Gmail", "Salta"),
                Triple("ja-JP", "Gmail アカウントに名前を付ける", "スキップ"),
                Triple("ko-KR", "Gmail 계정 이름 지정", "건너뛰기"),
                Triple("pt-BR", "Nomeie sua conta do Gmail", "Pular"),
            )
        val presetIds =
            listOf(
                ConnectorsR.string.connector_name_preset_primary,
                ConnectorsR.string.connector_name_preset_secondary,
                ConnectorsR.string.connector_name_preset_personal,
                ConnectorsR.string.connector_name_preset_work,
                ConnectorsR.string.connector_name_preset_customer,
                ConnectorsR.string.connector_name_preset_company,
            )
        for ((tag, expectedTitle, expectedSkip) in cases) {
            val resources = resourcesFor(tag)
            val title = resources.getString(ConnectorsR.string.connector_name_prompt_title, "Gmail")
            val description =
                resources.getString(ConnectorsR.string.connector_name_prompt_description)
            val skip = resources.getString(ConnectorsR.string.connector_name_skip)
            assertEquals(tag, expectedTitle, title)
            assertEquals(tag, expectedSkip, skip)
            assertTrue(tag, description.isNotBlank())
            val presets = presetIds.map(resources::getString)
            assertTrue(tag, presets.all(String::isNotBlank))
            assertEquals(tag, 6, presets.toSet().size)
        }
    }

    @Test
    fun previewFindAndBrowserActionsResolveAcrossAllSupportedLocales() {
        data class Labels(val tag: String, val find: String, val hint: String, val browser: String)

        val cases =
            listOf(
                Labels("en-US", "Find", "Find in preview", "Open browser"),
                Labels("zh-Hans", "查找", "在预览中查找", "打开浏览器"),
                Labels("zh-Hant", "尋找", "在預覽中尋找", "開啟瀏覽器"),
                Labels("de-DE", "Suchen", "In Vorschau suchen", "Browser öffnen"),
                Labels("es-ES", "Buscar", "Buscar en la vista previa", "Abrir navegador"),
                Labels("fr-FR", "Rechercher", "Rechercher dans l’aperçu", "Ouvrir le navigateur"),
                Labels("hi-IN", "खोजें", "प्रीव्यू में खोजें", "ब्राउज़र खोलें"),
                Labels("id-ID", "Cari", "Cari di pratinjau", "Buka browser"),
                Labels("it-IT", "Cerca", "Cerca nell’anteprima", "Apri il browser"),
                Labels("ja-JP", "検索", "プレビュー内を検索", "ブラウザを開く"),
                Labels("ko-KR", "찾기", "미리보기에서 찾기", "브라우저 열기"),
                Labels("pt-BR", "Buscar", "Buscar na visualização", "Abrir navegador"),
            )
        for ((tag, expectedFind, expectedHint, browser) in cases) {
            val resources = resourcesFor(tag)
            val find = resources.getString(MediaR.string.artifact_find)
            val hint = resources.getString(ArtifactsR.string.artifact_find_hint)
            assertEquals(tag, expectedFind, find)
            assertEquals(tag, expectedHint, hint)
            assertEquals(
                tag,
                browser,
                resources.getString(ConversationR.string.conversation_open_browser),
            )
            for (id in
                listOf(
                    ArtifactsR.string.artifact_find_no_matching_files,
                    ArtifactsR.string.artifact_find_no_matching_rows,
                )) assertTrue(tag, resources.getString(id).isNotBlank())
            for (id in
                listOf(
                    ArtifactsR.plurals.artifact_find_filtered_files,
                    ArtifactsR.plurals.artifact_find_filtered_rows,
                )) assertTrue(tag, resources.getQuantityString(id, 3, 1, 3).isNotBlank())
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
