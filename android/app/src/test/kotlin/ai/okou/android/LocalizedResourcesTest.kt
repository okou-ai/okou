package ai.okou.android

import ai.okou.android.chat.WorkDuration
import ai.okou.android.chat.formatWorkDuration
import ai.okou.android.connectors.formatConnectorPolicyDuration
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.feature.settings.R as SettingsR
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35])
class LocalizedResourcesTest {
    @Test
    fun nativeLocaleMatchingSupportsEveryLanguageAndChineseScriptFallback() {
        val cases =
            listOf(
                Triple("en-US", "Settings", "Follow system"),
                Triple("pt-BR", "Configurações", "Seguir o sistema"),
                Triple("ja-JP", "設定", "システム設定に従う"),
                Triple("ko-KR", "설정", "시스템 설정 따르기"),
                Triple("id-ID", "Setelan", "Ikuti sistem"),
                Triple("de-DE", "Einstellungen", "Systemeinstellung"),
                Triple("es-ES", "Ajustes", "Seguir el sistema"),
                Triple("it-IT", "Impostazioni", "Segui il sistema"),
                Triple("fr-FR", "Paramètres", "Suivre le système"),
                Triple("hi-IN", "सेटिंग", "सिस्टम के अनुसार"),
                Triple("zh-CN", "设置", "跟随系统"),
                Triple("zh-TW", "設定", "跟隨系統"),
                Triple("zh-Hans", "设置", "跟随系统"),
                Triple("zh-Hant", "設定", "跟隨系統"),
                Triple("zh-HK", "設定", "跟隨系統"),
                Triple("fr-CA", "Paramètres", "Suivre le système"),
            )
        for ((tag, settings, system) in cases) {
            val resources = resourcesFor(tag)
            assertEquals(tag, settings, resources.getString(R.string.settings))
            assertEquals(tag, system, resources.getString(SettingsR.string.appearance_system))
            assertEquals(tag, "Okou", resources.getString(UiR.string.app_name))
        }

        // Verify androidResources.localeFilters retains third-party library translations for
        // supported locales (including zh-rCN/zh-rTW/zh-rHK, pt-rBR, and values-in) while pruning
        // unsupported library-only locales back to English.
        val englishNavigateUp =
            resourcesFor("en-US").getString(AppCompatR.string.abc_action_bar_up_description)
        val englishPlayEnable =
            resourcesFor("en-US")
                .getString(PlayServicesBaseR.string.common_google_play_services_enable_button)
        val englishClerkSignUp = resourcesFor("en-US").getString(ClerkUiR.string.clerk_sign_up)

        val simplifiedUp =
            resourcesFor("zh-CN").getString(AppCompatR.string.abc_action_bar_up_description)
        val traditionalUp =
            resourcesFor("zh-TW").getString(AppCompatR.string.abc_action_bar_up_description)
        assertTrue(simplifiedUp.isNotBlank() && simplifiedUp != englishNavigateUp)
        assertTrue(traditionalUp.isNotBlank() && traditionalUp != englishNavigateUp)
        assertTrue(simplifiedUp != traditionalUp)
        assertEquals(
            simplifiedUp,
            resourcesFor("zh-Hans").getString(AppCompatR.string.abc_action_bar_up_description),
        )
        assertEquals(
            traditionalUp,
            resourcesFor("zh-Hant").getString(AppCompatR.string.abc_action_bar_up_description),
        )
        assertEquals(
            traditionalUp,
            resourcesFor("zh-HK").getString(AppCompatR.string.abc_action_bar_up_description),
        )
        assertTrue(
            resourcesFor("zh-CN").getString(ClerkUiR.string.clerk_sign_up) != englishClerkSignUp,
        )
        assertTrue(
            resourcesFor("zh-Hans").getString(ClerkUiR.string.clerk_sign_up) != englishClerkSignUp,
        )

        for (tag in listOf("pt-BR", "id-ID", "zh-CN", "zh-TW", "zh-HK")) {
            val playEnable =
                resourcesFor(tag)
                    .getString(PlayServicesBaseR.string.common_google_play_services_enable_button)
            assertTrue(tag, playEnable.isNotBlank() && playEnable != englishPlayEnable)
        }
        for (prunedTag in listOf("ru-RU", "ar-SA")) {
            val pruned = resourcesFor(prunedTag)
            assertEquals(
                prunedTag,
                englishNavigateUp,
                pruned.getString(AppCompatR.string.abc_action_bar_up_description),
            )
            assertEquals(
                prunedTag,
                englishPlayEnable,
                pruned.getString(
                    PlayServicesBaseR.string.common_google_play_services_enable_button,
                ),
            )
            assertEquals(
                prunedTag,
                englishClerkSignUp,
                pruned.getString(ClerkUiR.string.clerk_sign_up),
            )
        }
    }

    @Test
    fun replyDurationUsesEachLanguagePatternForBothCompoundUnits() {
        val cases =
            listOf(
                Triple("en-US", "1 hr 29 min", "1 min 24 sec"),
                Triple("de-DE", "1 h 29 min", "1 min 24 s"),
                Triple("es-ES", "1 h 29 min", "1 min 24 s"),
                Triple("fr-FR", "1\u00A0h\u00A029\u00A0min", "1\u00A0min\u00A024\u00A0s"),
                Triple("hi-IN", "1 घं॰ 29 मि॰", "1 मि॰ 24 से॰"),
                Triple("id-ID", "1 jam 29 menit", "1 menit 24 detik"),
                Triple("it-IT", "1 h 29 min", "1 min 24 s"),
                Triple("ja-JP", "1時間29分", "1分24秒"),
                Triple("ko-KR", "1시간 29분", "1분 24초"),
                Triple("pt-BR", "1 h 29 min", "1 min 24 s"),
                Triple("zh-Hans", "1 小时 29 分钟", "1 分钟 24 秒"),
                Triple("zh-Hant", "1 小時 29 分鐘", "1 分鐘 24 秒"),
            )
        for ((tag, hoursAndMinutes, minutesAndSeconds) in cases) {
            val resources = resourcesFor(tag)
            assertEquals(
                tag,
                hoursAndMinutes,
                formatWorkDuration(resources, WorkDuration(1, 29, 0)),
            )
            assertEquals(
                tag,
                minutesAndSeconds,
                formatWorkDuration(resources, WorkDuration(0, 1, 24)),
            )
        }
    }

    @Test
    fun replyDurationOmitsZeroTrailingUnitsAndKeepsTheElapsedSuffixAttachedInJapanese() {
        val resources = resourcesFor("ja-JP")
        assertEquals("0秒", formatWorkDuration(resources, WorkDuration(0, 0, 0)))
        assertEquals("46秒", formatWorkDuration(resources, WorkDuration(0, 0, 46)))
        assertEquals("1分", formatWorkDuration(resources, WorkDuration(0, 1, 0)))
        assertEquals("2時間", formatWorkDuration(resources, WorkDuration(2, 0, 0)))
        assertEquals(
            "1分24秒作業中",
            resources.getString(
                R.string.conversation_work_elapsed,
                formatWorkDuration(resources, WorkDuration(0, 1, 24)),
            ),
        )
    }

    @Test
    fun connectorPolicyDurationShowsDaysAndOmitsZeroParts() {
        assertEquals("7 days", formatConnectorPolicyDuration(Locale.US, 7.days - 1.milliseconds))
        assertEquals("1 hour", formatConnectorPolicyDuration(Locale.US, 1.hours))
        assertEquals("1 minute", formatConnectorPolicyDuration(Locale.US, 1.seconds))
        val withHours = formatConnectorPolicyDuration(Locale.US, 6.days + 23.hours + 16.minutes)
        assertTrue(withHours.contains("6 days") && withHours.contains("23 hours"))
        val withMinutes = formatConnectorPolicyDuration(Locale.US, 1.hours + 3.minutes)
        assertTrue(withMinutes.contains("1 hour") && withMinutes.contains("3 minutes"))
        assertEquals(
            "允许 · 剩余 7天",
            resourcesFor("zh-Hans").getString(ConnectorsR.string.connector_access_timed, "7天"),
        )
        assertEquals(
            "允許 · 剩餘 7天",
            resourcesFor("zh-Hant").getString(ConnectorsR.string.connector_access_timed, "7天"),
        )
    }

    @Test
    fun connectorAccountNamingPromptAndPresetsResolveAcrossAllSupportedLocales() {
        val englishTitle =
            resourcesFor("en-US").getString(ConnectorsR.string.connector_name_prompt_title, "Gmail")
        val englishSkip = resourcesFor("en-US").getString(ConnectorsR.string.connector_name_skip)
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
            if (tag != "en-US") {
                assertTrue(tag, title != englishTitle)
                assertTrue(tag, skip != englishSkip)
            }
            val presets = presetIds.map(resources::getString)
            assertTrue(tag, presets.all(String::isNotBlank))
            assertEquals(tag, 6, presets.toSet().size)
        }
    }

    @Test
    fun previewFindStringsAndPluralsResolveAcrossAllSupportedLocales() {
        val englishFind = resourcesFor("en-US").getString(MediaR.string.artifact_find)
        val englishHint = resourcesFor("en-US").getString(ArtifactsR.string.artifact_find_hint)
        val cases =
            listOf(
                Triple("en-US", "Find", "Find in preview"),
                Triple("zh-Hans", "查找", "在预览中查找"),
                Triple("zh-Hant", "尋找", "在預覽中尋找"),
                Triple("de-DE", "Suchen", "In Vorschau suchen"),
                Triple("es-ES", "Buscar", "Buscar en la vista previa"),
                Triple("fr-FR", "Rechercher", "Rechercher dans l’aperçu"),
                Triple("hi-IN", "खोजें", "प्रीव्यू में खोजें"),
                Triple("id-ID", "Cari", "Cari di pratinjau"),
                Triple("it-IT", "Cerca", "Cerca nell’anteprima"),
                Triple("ja-JP", "検索", "プレビュー内を検索"),
                Triple("ko-KR", "찾기", "미리보기에서 찾기"),
                Triple("pt-BR", "Buscar", "Buscar na visualização"),
            )
        for ((tag, expectedFind, expectedHint) in cases) {
            val resources = resourcesFor(tag)
            val find = resources.getString(MediaR.string.artifact_find)
            val hint = resources.getString(ArtifactsR.string.artifact_find_hint)
            assertEquals(tag, expectedFind, find)
            assertEquals(tag, expectedHint, hint)
            if (tag != "en-US") {
                assertTrue(tag, find != englishFind)
                assertTrue(tag, hint != englishHint)
            }
            assertTrue(
                tag,
                resources.getString(ArtifactsR.string.artifact_find_no_matching_files).isNotBlank(),
            )
            assertTrue(
                tag,
                resources.getString(ArtifactsR.string.artifact_find_no_matching_rows).isNotBlank(),
            )
            assertTrue(
                tag,
                resources
                    .getQuantityString(ArtifactsR.plurals.artifact_find_filtered_files, 3, 1, 3)
                    .isNotBlank(),
            )
            assertTrue(
                tag,
                resources
                    .getQuantityString(ArtifactsR.plurals.artifact_find_filtered_rows, 3, 1, 3)
                    .isNotBlank(),
            )
        }
    }

    @Test
    fun conversationOpenBrowserResolvesAcrossAllSupportedLocales() {
        val english = resourcesFor("en-US").getString(R.string.conversation_open_browser)
        val cases =
            listOf(
                "en-US" to "Open browser",
                "zh-Hans" to "打开浏览器",
                "zh-Hant" to "開啟瀏覽器",
                "de-DE" to "Browser öffnen",
                "es-ES" to "Abrir navegador",
                "fr-FR" to "Ouvrir le navigateur",
                "hi-IN" to "ब्राउज़र खोलें",
                "id-ID" to "Buka browser",
                "it-IT" to "Apri il browser",
                "ja-JP" to "ブラウザを開く",
                "ko-KR" to "브라우저 열기",
                "pt-BR" to "Abrir navegador",
            )
        for ((tag, expected) in cases) {
            val actual = resourcesFor(tag).getString(R.string.conversation_open_browser)
            assertEquals(tag, expected, actual)
            if (tag != "en-US") {
                assertTrue(tag, actual != english)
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
