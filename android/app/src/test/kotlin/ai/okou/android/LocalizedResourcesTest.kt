package ai.okou.android

import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.chat.WorkDuration
import ai.okou.android.chat.formatWorkDuration
import ai.okou.android.connectors.formatConnectorPolicyDuration
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.feature.remotedevices.R as RemoteDevicesR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.feature.workflows.R as WorkflowsR
import ai.okou.android.preferences.languageTag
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
    fun proactiveSourceCopyResolvesInEveryAndroidLocale() {
        val strings =
            listOf(
                SettingsR.string.settings_whats_new,
                SettingsR.string.settings_whats_new_detail,
                SettingsR.string.settings_whats_new_save_failed,
                SettingsR.string.settings_offers,
                SettingsR.string.settings_offers_detail,
                SettingsR.string.settings_offers_save_failed,
                SettingsR.string.settings_system_updates,
                SettingsR.string.settings_system_updates_detail,
                SettingsR.string.settings_system_updates_save_failed,
            )
        val english = resourcesFor("en-US")
        val locales =
            listOf(
                "de-DE",
                "es-ES",
                "fr-FR",
                "hi-IN",
                "id-ID",
                "it-IT",
                "ja-JP",
                "ko-KR",
                "pt-BR",
                "zh-Hans",
                "zh-Hant",
            )
        for (tag in locales) {
            val localized = resourcesFor(tag)
            for (id in strings) {
                val text = localized.getString(id)
                assertTrue(
                    "$tag ${english.getResourceEntryName(id)}",
                    text.isNotBlank() && text != english.getString(id),
                )
            }
        }
    }

    @Test
    fun composerMentionCopyUsesEnglishProjectCapitalizationAndResolvesInEveryLocale() {
        val englishLabels =
            mapOf(
                R.string.composer_mention_title to "Mention a chat or Project",
                R.string.composer_mention_search to "Search chats and Projects",
                R.string.composer_mention_empty to "No chats or Projects available",
                R.string.composer_mention_no_match to "No matching chats or Projects",
            )
        val title = "Research"
        val englishProjectLabel = "Research, Project"
        val english = resourcesFor("en-US")
        for ((id, label) in englishLabels) {
            assertEquals(label, english.getString(id))
        }
        assertEquals(
            englishProjectLabel,
            english.getString(R.string.composer_mention_project_item, title),
        )

        for (locale in UserPreferencesLocale.entries) {
            if (locale == UserPreferencesLocale.EN_US) continue
            val tag = locale.languageTag()
            val localized = resourcesFor(tag)
            for ((id, englishLabel) in englishLabels) {
                val text = localized.getString(id)
                assertTrue(
                    "$tag ${english.getResourceEntryName(id)}",
                    text.isNotBlank() && text != englishLabel,
                )
            }
            val projectLabel = localized.getString(R.string.composer_mention_project_item, title)
            val chatLabel = localized.getString(R.string.composer_mention_chat_item, title)
            assertTrue(tag, title in projectLabel && projectLabel != englishProjectLabel)
            assertTrue(tag, title in chatLabel && chatLabel != projectLabel)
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
    fun conversationDeletionPreservesFrenchNarrowSpacing() {
        val french = resourcesFor("fr-FR")
        assertEquals("Supprimer la discussion\u202F?", french.getString(R.string.chat_delete_title))
    }

    @Test
    fun shortTitlesAndFullSentenceConnectorFeedbackUseLocalePunctuation() {
        val locales = UserPreferencesLocale.entries.map { it.languageTag() }
        val punctuation = setOf('.', '。', '।')
        val english = resourcesFor("en-US")
        val englishLicensesUnavailable =
            english.getString(SettingsR.string.settings_licenses_unavailable)
        for (locale in locales) {
            val copy = resourcesFor(locale)
            val sentence = copy.getString(ConnectorsR.string.connector_load_failed)
            assertTrue(locale, sentence.last() in punctuation)
            assertEquals(
                locale,
                sentence.dropLast(1),
                copy.getString(ConnectorsR.string.connector_load_failed_title),
            )
            assertTrue(locale, copy.getString(R.string.auth_update_required).last() !in punctuation)
            assertTrue(locale, copy.getString(R.string.history_empty).last() !in punctuation)
            val licensesUnavailable = copy.getString(SettingsR.string.settings_licenses_unavailable)
            assertTrue(
                "$locale: $licensesUnavailable",
                licensesUnavailable.isNotEmpty() &&
                    licensesUnavailable == licensesUnavailable.trim() &&
                    licensesUnavailable.last() !in punctuation,
            )
            if (locale != "en-US") {
                assertTrue(
                    "$locale: $licensesUnavailable",
                    licensesUnavailable != englishLicensesUnavailable,
                )
            }
        }
        assertEquals("No messages yet", english.getString(R.string.history_empty))
        assertEquals("Update Okou to continue", english.getString(R.string.auth_update_required))
        assertEquals(
            "Couldn’t load connectors",
            english.getString(ConnectorsR.string.connector_load_failed_title),
        )
        assertEquals(
            "Couldn’t read the bundled licenses",
            englishLicensesUnavailable,
        )
        assertEquals(
            "Couldn’t refresh feature switches. Showing the last loaded feature switches.",
            english.getString(SettingsR.string.settings_feature_switches_refresh_failed),
        )
        assertEquals(
            "Calendar event canceled",
            english.getString(WorkflowsR.string.workflow_event_cancelled),
        )
        assertTrue(
            english.getString(SettingsR.string.settings_morning_brief_detail).contains("time zone"),
        )
    }

    @Test
    fun conciseScopeAndSharingHintsResolveInEveryAndroidLocale() {
        val workspace = "Acme"
        val english = resourcesFor("en-US")
        val englishToolScope = english.getString(SettingsR.string.settings_tool_scope, workspace)
        val englishShareHint = english.getString(R.string.conversation_share_snapshot_hint)
        val englishConnectorScope =
            english.getString(ConnectorsR.string.connector_permissions_scope)
        assertEquals("Applies in “Acme”. These tools use credits.", englishToolScope)
        assertEquals(
            "Shares a snapshot of selected messages, attachments, and linked artifacts. New messages aren’t included.",
            englishShareHint,
        )
        assertEquals(
            "Applies to all accounts and chats for this connector in this workspace.",
            englishConnectorScope,
        )

        for (locale in UserPreferencesLocale.entries) {
            if (locale == UserPreferencesLocale.EN_US) continue
            val tag = locale.languageTag()
            val localized = resourcesFor(tag)
            val toolScope = localized.getString(SettingsR.string.settings_tool_scope, workspace)
            val shareHint = localized.getString(R.string.conversation_share_snapshot_hint)
            val connectorScope = localized.getString(ConnectorsR.string.connector_permissions_scope)
            assertTrue(
                "$tag settings_tool_scope: $toolScope",
                workspace in toolScope && toolScope != englishToolScope,
            )
            assertTrue(
                "$tag conversation_share_snapshot_hint: $shareHint",
                shareHint.isNotBlank() && shareHint != englishShareHint,
            )
            assertTrue(
                "$tag connector_permissions_scope: $connectorScope",
                connectorScope.isNotBlank() && connectorScope != englishConnectorScope,
            )
        }
        assertEquals(
            "S’applique dans «\u00A0Acme\u00A0». Ces outils consomment des crédits.",
            resourcesFor("fr-FR").getString(SettingsR.string.settings_tool_scope, workspace),
        )
    }

    @Test
    fun modelWeeklyQuotaCopyResolvesInEveryAndroidLocale() {
        val model = "Fable"
        val english = resourcesFor("en-US")
        val englishLabel = english.getString(SettingsR.string.settings_model_weekly_quota, model)
        assertEquals("Fable weekly quota", englishLabel)

        for (locale in UserPreferencesLocale.entries) {
            if (locale == UserPreferencesLocale.EN_US) continue
            val tag = locale.languageTag()
            val label =
                resourcesFor(tag).getString(SettingsR.string.settings_model_weekly_quota, model)
            assertTrue(
                "$tag settings_model_weekly_quota: $label",
                model in label && label != englishLabel,
            )
        }
        assertEquals(
            "Fable 周额度",
            resourcesFor("zh-Hans").getString(SettingsR.string.settings_model_weekly_quota, model),
        )
        assertEquals(
            "Fable 周額度",
            resourcesFor("zh-Hant").getString(SettingsR.string.settings_model_weekly_quota, model),
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35])
class MailLocalizedResourcesTest {
    @Test
    fun mailQueuedCountsAreLocalizedAndPortugueseActionsUseBrazilianTerms() {
        val locales =
            listOf(
                "de-DE",
                "es-ES",
                "fr-FR",
                "hi-IN",
                "id-ID",
                "it-IT",
                "ja-JP",
                "ko-KR",
                "pt-BR",
                "zh-Hans",
                "zh-Hant",
            )
        for (tag in locales) {
            val localized = resourcesFor(tag)
            for (count in listOf(1, 2)) {
                val label =
                    localized.getQuantityString(R.plurals.mail_review_queued_count, count, count)
                assertTrue(tag, label.any(Char::isDigit) && label != "$count queued")
            }
        }
        val portuguese = resourcesFor("pt-BR")
        assertEquals("Excluir", portuguese.getString(R.string.mail_review_delete))
        assertEquals("Excluído", portuguese.getString(R.string.mail_review_deleted))
        assertEquals("Excluindo…", portuguese.getString(R.string.mail_review_deleting))
        assertEquals("Próxima", portuguese.getString(R.string.mail_review_next_page))
        assertEquals(
            "2 na fila",
            portuguese.getQuantityString(R.plurals.mail_review_queued_count, 2, 2),
        )
    }

    @Test
    fun mailBatchFilterAndBulkActionCopyResolvesInEveryAndroidLocale() {
        val english = resourcesFor("en-US")
        val stringIds =
            listOf(
                R.string.mail_review_filter_all,
                R.string.mail_review_filter_drafts,
                R.string.mail_review_filter_sent,
                R.string.mail_review_filter_empty,
                R.string.mail_review_filter_no_drafts,
                R.string.mail_review_select_all_ready,
                R.string.mail_review_discard,
                R.string.mail_review_discarding,
                R.string.mail_review_batch_send_separate,
                R.string.mail_review_batch_discard_description,
                R.string.mail_review_batch_switch_check_failed,
                R.string.mail_review_batch_row_failed,
                R.string.mail_review_batch_row_unconfirmed,
                R.string.mail_review_batch_row_rate_limited,
            )
        val pluralIds =
            listOf(
                R.plurals.mail_review_selected_count,
                R.plurals.mail_review_send_count,
                R.plurals.mail_review_batch_send_title,
                R.plurals.mail_review_batch_send_more,
                R.plurals.mail_review_batch_discard_title,
                R.plurals.mail_review_result_sent,
                R.plurals.mail_review_result_discarded,
                R.plurals.mail_review_result_deleted,
                R.plurals.mail_review_result_failed,
                R.plurals.mail_review_result_unconfirmed,
                R.plurals.mail_review_result_not_sent,
                R.plurals.mail_review_result_not_discarded,
                R.plurals.mail_review_result_skipped,
            )
        for (locale in UserPreferencesLocale.entries) {
            if (locale == UserPreferencesLocale.EN_US) continue
            val tag = locale.languageTag()
            val localized = resourcesFor(tag)
            for (id in stringIds) {
                val value = localized.getString(id)
                assertTrue(
                    "$tag ${english.getResourceEntryName(id)}",
                    value.isNotBlank() && value != english.getString(id),
                )
            }
            val selectEmail = localized.getString(R.string.mail_review_select_email, "Update")
            assertTrue(
                "$tag mail_review_select_email",
                "Update" in selectEmail && selectEmail != "Select Update",
            )
            val progress = localized.getString(R.string.mail_review_batch_discarding_progress, 1, 3)
            assertTrue(
                "$tag mail_review_batch_discarding_progress",
                '1' in progress && '3' in progress && progress != "Discarding 1 of 3…",
            )
            for (pluralId in pluralIds) {
                for (count in listOf(1, 2)) {
                    val value = localized.getQuantityString(pluralId, count, count)
                    assertTrue(
                        "$tag ${english.getResourceEntryName(pluralId)}($count)",
                        value.any(Char::isDigit) &&
                            value != english.getQuantityString(pluralId, count, count),
                    )
                }
            }
        }
        val portuguese = resourcesFor("pt-BR")
        assertEquals("Descartar", portuguese.getString(R.string.mail_review_discard))
        assertEquals(
            "Descartar 2 rascunhos?",
            portuguese.getQuantityString(R.plurals.mail_review_batch_discard_title, 2, 2),
        )
        val french = resourcesFor("fr-FR")
        assertEquals(
            "Envoyer 2 e-mails\u00A0?",
            french.getQuantityString(R.plurals.mail_review_batch_send_title, 2, 2),
        )
        assertEquals(
            "Supprimer 2 brouillons\u00A0?",
            french.getQuantityString(R.plurals.mail_review_batch_discard_title, 2, 2),
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35])
class ChatCardLocalizedResourcesTest {
    @Test
    fun browserSessionLoadingCopyResolvesInEveryAndroidLocale() {
        val english = resourcesFor("en-US")
        val englishLabel = english.getString(R.string.conversation_browser_session_loading)
        assertEquals("Loading browser details…", englishLabel)

        for (locale in UserPreferencesLocale.entries) {
            if (locale == UserPreferencesLocale.EN_US) continue
            val tag = locale.languageTag()
            val label = resourcesFor(tag).getString(R.string.conversation_browser_session_loading)
            assertTrue(
                "$tag conversation_browser_session_loading: $label",
                label.isNotBlank() && label != englishLabel,
            )
        }
    }

    @Test
    fun chatCardProgressAndFailureCopyResolvesInEveryAndroidLocale() {
        val expectedEnglish =
            mapOf(
                R.string.banking_connecting to "Starting bank connection…",
                R.string.banking_revoking to "Revoking banking access…",
                RemoteDevicesR.string.chat_remote_approval_failed to "Couldn’t allow access.",
                R.string.conversation_reset_applying to "Resetting Codex usage…",
                R.string.recovery_reset_newer_message to
                    "Usage reset. Sent messages will continue as usual.",
                R.string.mail_review_batch_read_failed to "Couldn’t load this mail batch.",
            )
        val english = resourcesFor("en-US")
        for ((id, label) in expectedEnglish) {
            assertEquals(label, english.getString(id))
        }

        for (locale in UserPreferencesLocale.entries) {
            if (locale == UserPreferencesLocale.EN_US) continue
            val tag = locale.languageTag()
            val localized = resourcesFor(tag)
            for ((id, englishLabel) in expectedEnglish) {
                val label = localized.getString(id)
                assertTrue(
                    "$tag ${english.getResourceEntryName(id)}: $label",
                    label.isNotBlank() && label != englishLabel,
                )
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35])
class ContractionLocalizedResourcesTest {
    @Test
    fun naturalContractionCopyResolvesInEnglishAndEveryAndroidLocale() {
        val english = resourcesFor("en-US")
        val plain =
            mapOf(
                R.string.updates_error_download to "The download didn’t finish.",
                R.string.updates_error_identity to
                    "This package can’t update this installation of Okou.",
                ConnectorsR.string.connector_permissions_other_endpoints_copy to
                    "Requests that don’t match a listed permission.",
            )
        for ((id, expected) in plain) {
            assertEquals(expected, english.getString(id))
        }
        val englishExcludes =
            english.getString(WorkflowsR.string.workflow_mail_match_excludes, "Subject", "“draft”")
        val englishExcludesAll =
            english.getString(
                WorkflowsR.string.workflow_mail_match_excludes_all_terms,
                "Body",
                "“draft”, “internal”",
            )
        val englishResetConfirm =
            english.getString(SettingsR.string.settings_account_reset_confirm, "Codex", "2")
        assertEquals("Subject doesn’t contain “draft”", englishExcludes)
        assertEquals("Body doesn’t contain any of “draft”, “internal”", englishExcludesAll)
        assertEquals(
            "Use 1 reset credit to reset current usage windows for Codex (2 remaining). This can’t be undone.",
            englishResetConfirm,
        )

        for (locale in UserPreferencesLocale.entries) {
            if (locale == UserPreferencesLocale.EN_US) continue
            val tag = locale.languageTag()
            val localized = resourcesFor(tag)
            for ((id, englishText) in plain) {
                val text = localized.getString(id)
                assertTrue(
                    "$tag ${english.getResourceEntryName(id)}: $text",
                    text.isNotBlank() && text != englishText,
                )
            }
            val excludes =
                localized.getString(
                    WorkflowsR.string.workflow_mail_match_excludes,
                    "Subject",
                    "“draft”",
                )
            val excludesAll =
                localized.getString(
                    WorkflowsR.string.workflow_mail_match_excludes_all_terms,
                    "Body",
                    "“draft”, “internal”",
                )
            val resetConfirm =
                localized.getString(SettingsR.string.settings_account_reset_confirm, "Codex", "2")
            assertTrue(
                "$tag workflow_mail_match_excludes: $excludes",
                "Subject" in excludes && "“draft”" in excludes && excludes != englishExcludes,
            )
            assertTrue(
                "$tag workflow_mail_match_excludes_all_terms: $excludesAll",
                "Body" in excludesAll &&
                    "“draft”, “internal”" in excludesAll &&
                    excludesAll != englishExcludesAll,
            )
            assertTrue(
                "$tag settings_account_reset_confirm: $resetConfirm",
                "Codex" in resetConfirm &&
                    "2" in resetConfirm &&
                    resetConfirm != englishResetConfirm,
            )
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
