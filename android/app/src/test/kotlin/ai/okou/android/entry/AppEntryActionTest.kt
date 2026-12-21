package ai.okou.android.entry

import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.core.ui.R as UiR
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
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

    @Test
    @Config(sdk = [28, 35])
    fun tilesSetInactiveStateLabelAndSubtitle() {
        val cases =
            listOf(
                Triple(
                    OkouNewChatTileService::class.java,
                    R.string.qs_tile_new_chat_label,
                    UiR.string.composer_new,
                ),
                Triple(
                    OkouVoiceTileService::class.java,
                    R.string.qs_tile_voice_label,
                    R.string.qs_tile_voice_subtitle,
                ),
            )
        for ((serviceClass, labelRes, subtitleRes) in cases) {
            val service = Robolectric.buildService(serviceClass).create().get()
            service.onStartListening()
            val tile = checkNotNull(service.qsTile)
            assertEquals(Tile.STATE_INACTIVE, tile.state)
            assertEquals(service.getString(labelRes), tile.label)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                assertEquals(service.getString(subtitleRes), tile.subtitle)
            }
            service.onStopListening()
        }
    }

    @Test
    @Config(sdk = [28, 35])
    fun unlockedClickLaunchesMatchingMainActivityEntryForBothTiles() {
        val cases =
            listOf(
                OkouNewChatTileService::class.java to ACTION_ENTRY_NEW_CHAT,
                OkouVoiceTileService::class.java to ACTION_ENTRY_VOICE_INPUT,
            )
        for ((serviceClass, expectedAction) in cases) {
            val service = Robolectric.buildService(serviceClass).create().get()
            service.lockedCheck = { false }
            var launchedLegacy: Intent? = null
            var launchedPending: PendingIntent? = null
            service.legacyLauncher = { launchedLegacy = it }
            service.pendingIntentLauncher = { launchedPending = it }

            service.onClick()

            val intent =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    assertNotNull(launchedPending)
                    shadowOf(launchedPending).savedIntent
                } else {
                    launchedLegacy
                }
            assertNotNull(intent)
            assertEquals(expectedAction, intent?.action)
            assertEquals(ComponentName(service, MainActivity::class.java), intent?.component)
        }
    }

    @Test
    fun lockedClickRequestsUnlockBeforeLaunchingEntryActivity() {
        val service = Robolectric.buildService(OkouVoiceTileService::class.java).create().get()
        service.lockedCheck = { true }
        var unlockRunnable: Runnable? = null
        var launched = false
        service.unlockRunner = { unlockRunnable = it }
        service.legacyLauncher = { launched = true }
        service.pendingIntentLauncher = { launched = true }

        service.onClick()

        assertNotNull(unlockRunnable)
        assertTrue(!launched)
        checkNotNull(unlockRunnable).run()
        assertTrue(launched)
    }

    private companion object {
        const val VALID_THREAD_ID = "11111111-1111-4111-8111-111111111111"
    }
}
