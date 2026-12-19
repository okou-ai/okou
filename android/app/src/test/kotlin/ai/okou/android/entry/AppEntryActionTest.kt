package ai.okou.android.entry

import ai.okou.android.MainActivity
import ai.okou.android.TestOkouApplication
import android.content.ComponentName
import android.content.Context
import android.content.Intent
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
@Config(sdk = [35], application = TestOkouApplication::class)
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

    private companion object {
        const val VALID_THREAD_ID = "11111111-1111-4111-8111-111111111111"
    }
}
