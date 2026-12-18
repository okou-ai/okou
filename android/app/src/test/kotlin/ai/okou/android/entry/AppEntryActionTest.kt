package ai.okou.android.entry

import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.preferences.languageTag
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.LocaleList
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = TestOkouApplication::class)
class AppEntryActionTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun buildAndExtractRoundTripsEveryEntryAction() {
        val actions =
            listOf(
                AppEntryAction.NewChat,
                AppEntryAction.VoiceInput,
                AppEntryAction.TakePhoto,
                AppEntryAction.PickPhotos,
                AppEntryAction.PickFiles,
                AppEntryAction.Search,
                AppEntryAction.OpenChat("user-a", "org-a", VALID_THREAD_ID),
            )
        for (action in actions) {
            val intent = buildAppEntryIntent(context, action)
            assertEquals(
                ComponentName(context, MainActivity::class.java),
                intent.component,
            )
            val request = extractAppEntryRequest(intent)
            assertNotNull("Expected request for $action", request)
            assertEquals(action, request?.action)
        }
    }

    @Test
    fun extractRejectsHistoryReplayMalformedIdsAndUnknownActions() {
        val validNewChat = buildAppEntryIntent(context, AppEntryAction.NewChat)
        assertNull(
            extractAppEntryRequest(
                Intent(validNewChat).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY),
            ),
        )
        assertNull(extractAppEntryRequest(Intent(context, MainActivity::class.java)))
        assertNull(extractAppEntryRequest(Intent("ai.okou.android.action.UNKNOWN")))

        val validOpenChat =
            buildAppEntryIntent(
                context,
                AppEntryAction.OpenChat("user-a", "org-a", VALID_THREAD_ID),
            )
        val badMutations =
            listOf(
                Intent(validOpenChat).putExtra(EXTRA_ENTRY_THREAD_ID, "not-a-uuid"),
                Intent(validOpenChat).putExtra(EXTRA_ENTRY_USER_ID, "   "),
                Intent(validOpenChat).putExtra(EXTRA_ENTRY_USER_ID, "u".repeat(513)),
                Intent(validOpenChat).putExtra(EXTRA_ENTRY_WORKSPACE_ID, "w".repeat(513)),
                Intent(validOpenChat).apply { removeExtra(EXTRA_ENTRY_WORKSPACE_ID) },
            )
        for (mutated in badMutations) {
            assertNull(extractAppEntryRequest(mutated))
        }
    }

    @Test
    fun clearAppEntryExtrasStripsEntryActionAndExtrasWithoutTouchingMainAction() {
        val entryIntent =
            buildAppEntryIntent(
                context,
                AppEntryAction.OpenChat("user-a", "org-a", VALID_THREAD_ID),
            )
        clearAppEntryExtras(entryIntent)
        assertNull(entryIntent.action)
        assertNull(entryIntent.getStringExtra(EXTRA_ENTRY_USER_ID))
        assertNull(entryIntent.getStringExtra(EXTRA_ENTRY_WORKSPACE_ID))
        assertNull(entryIntent.getStringExtra(EXTRA_ENTRY_THREAD_ID))
        assertNull(extractAppEntryRequest(entryIntent))

        val mainIntent =
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .putExtra(EXTRA_ENTRY_THREAD_ID, VALID_THREAD_ID)
        clearAppEntryExtras(mainIntent)
        assertEquals(Intent.ACTION_MAIN, mainIntent.action)
        assertNull(mainIntent.getStringExtra(EXTRA_ENTRY_THREAD_ID))
    }

    @Test
    fun inboxHandlesConsumeClearUnlessUserAndClearOpenChat() {
        val inbox = AppEntryInbox()
        val newChat = AppEntryRequest(id = "req-1", action = AppEntryAction.NewChat)
        inbox.submit(newChat)
        assertNull(inbox.consume("other-id"))
        assertEquals(newChat, inbox.pending.value)
        inbox.clearOpenChat()
        assertEquals(newChat, inbox.pending.value)
        inbox.clearUnlessUser("user-b")
        assertEquals(newChat, inbox.pending.value)
        assertEquals(newChat, inbox.consume("req-1"))
        assertNull(inbox.pending.value)

        val openChat =
            AppEntryRequest(
                id = "req-2",
                action = AppEntryAction.OpenChat("user-a", "org-a", VALID_THREAD_ID),
            )
        inbox.submit(openChat)
        inbox.clearUnlessUser("user-a")
        assertEquals(openChat, inbox.pending.value)
        inbox.clearUnlessUser("user-b")
        assertNull(inbox.pending.value)

        inbox.submit(openChat)
        inbox.clearOpenChat()
        assertNull(inbox.pending.value)
    }

    @Test
    fun targetsNewChatAndComposerKindMappingsCoverEveryAction() {
        assertTrue(AppEntryAction.NewChat.targetsNewChat)
        assertTrue(AppEntryAction.VoiceInput.targetsNewChat)
        assertTrue(AppEntryAction.TakePhoto.targetsNewChat)
        assertTrue(AppEntryAction.PickPhotos.targetsNewChat)
        assertTrue(AppEntryAction.PickFiles.targetsNewChat)
        assertFalse(AppEntryAction.Search.targetsNewChat)
        assertFalse(AppEntryAction.OpenChat("u", "w", VALID_THREAD_ID).targetsNewChat)

        assertEquals(
            PendingComposerEntryKind.FocusInput,
            AppEntryAction.NewChat.toComposerEntryKind(),
        )
        assertEquals(
            PendingComposerEntryKind.StartVoice,
            AppEntryAction.VoiceInput.toComposerEntryKind(),
        )
        assertEquals(
            PendingComposerEntryKind.TakePhoto,
            AppEntryAction.TakePhoto.toComposerEntryKind(),
        )
        assertEquals(
            PendingComposerEntryKind.PickPhotos,
            AppEntryAction.PickPhotos.toComposerEntryKind(),
        )
        assertEquals(
            PendingComposerEntryKind.PickFiles,
            AppEntryAction.PickFiles.toComposerEntryKind(),
        )
        assertNull(AppEntryAction.Search.toComposerEntryKind())
        assertNull(AppEntryAction.OpenChat("u", "w", VALID_THREAD_ID).toComposerEntryKind())
    }

    @Test
    fun manifestRegistersShortcutsMetadataAndProtectedQuickSettingsTiles() {
        val pm = context.packageManager
        val activityInfo =
            pm.getActivityInfo(
                ComponentName(context, MainActivity::class.java),
                PackageManager.GET_META_DATA,
            )
        assertEquals(
            R.xml.shortcuts,
            activityInfo.metaData?.getInt("android.app.shortcuts", 0),
        )

        for (tileClass in
            listOf(OkouNewChatTileService::class.java, OkouVoiceTileService::class.java)) {
            val serviceInfo = pm.getServiceInfo(ComponentName(context, tileClass), 0)
            assertTrue(tileClass.simpleName, serviceInfo.exported)
            assertEquals(
                tileClass.simpleName,
                "android.permission.BIND_QUICK_SETTINGS_TILE",
                serviceInfo.permission,
            )
        }
    }

    @Test
    fun homeScreenEntryStringsResolveInEverySupportedLocale() {
        val stringIds =
            listOf(
                R.string.shortcut_new_chat_short,
                R.string.shortcut_new_chat_long,
                R.string.shortcut_voice_short,
                R.string.shortcut_voice_long,
                R.string.shortcut_camera_short,
                R.string.shortcut_camera_long,
                R.string.shortcut_disabled_message,
                R.string.qs_tile_new_chat_label,
                R.string.qs_tile_new_chat_subtitle,
                R.string.qs_tile_voice_label,
                R.string.qs_tile_voice_subtitle,
            )
        val english = resourcesFor("en-US")
        for (id in stringIds) {
            assertTrue(english.getString(id).isNotBlank())
        }
        for (locale in UserPreferencesLocale.entries) {
            if (locale == UserPreferencesLocale.EN_US) continue
            val tag = locale.languageTag()
            val localized = resourcesFor(tag)
            for (id in stringIds) {
                val value = localized.getString(id)
                assertTrue(
                    "$tag ${english.getResourceEntryName(id)}: $value",
                    value.isNotBlank() && value != english.getString(id),
                )
            }
        }
    }

    @Test
    fun androidDynamicShortcutStoreClearsOnlyMismatchedPersistedShortcuts() {
        val store = AndroidDynamicShortcutStore(context)
        try {
            store.setDynamicShortcuts(
                listOf(DynamicChatShortcut("user-a", "org-a", VALID_THREAD_ID, "Alpha")),
            )
            assertEquals(1, ShortcutManagerCompat.getDynamicShortcuts(context).size)

            assertFalse(store.clearIfMismatch("user-a", "org-a"))
            assertEquals(1, ShortcutManagerCompat.getDynamicShortcuts(context).size)

            assertTrue(store.clearIfMismatch("user-a", "org-b"))
            assertTrue(ShortcutManagerCompat.getDynamicShortcuts(context).isEmpty())

            store.setDynamicShortcuts(
                listOf(DynamicChatShortcut("user-a", "org-a", VALID_THREAD_ID, "Alpha")),
            )
            assertTrue(store.clearIfMismatch("user-b", "org-a"))
            assertTrue(ShortcutManagerCompat.getDynamicShortcuts(context).isEmpty())
        } finally {
            store.clear()
        }
    }

    private fun resourcesFor(tag: String) =
        context
            .createConfigurationContext(
                Configuration(context.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(tag))
                },
            )
            .resources

    private companion object {
        const val VALID_THREAD_ID = "11111111-1111-4111-8111-111111111111"
    }
}
