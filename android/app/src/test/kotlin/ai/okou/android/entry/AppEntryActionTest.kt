package ai.okou.android.entry

import ai.okou.android.MainActivity
import ai.okou.android.TestOkouApplication
import ai.okou.android.entry.AppEntryAction as Action
import android.content.*
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class AppEntryActionTest {
    private val context: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun extractRejectsHistoryReplayMalformedIdsAndUnknownActions() {
        val validNewChat = buildAppEntryIntent(context, Action.NewChat)
        val intent = Intent(validNewChat).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        assertNull(extractAppEntryRequest(intent))
        assertNull(extractAppEntryRequest(Intent(context, MainActivity::class.java)))
        assertNull(extractAppEntryRequest(Intent("ai.okou.android.action.UNKNOWN")))

        val validOpenChat =
            buildAppEntryIntent(context, Action.OpenChat("user-a", "org-a", VALID_THREAD_ID))
        val badMutations =
            listOf(
                Intent(validOpenChat).putExtra(EXTRA_ENTRY_THREAD_ID, "not-a-uuid"),
                Intent(validOpenChat).putExtra(EXTRA_ENTRY_USER_ID, "   "),
                Intent(validOpenChat).putExtra(EXTRA_ENTRY_USER_ID, "u".repeat(513)),
                Intent(validOpenChat).putExtra(EXTRA_ENTRY_WORKSPACE_ID, "w".repeat(513)),
                Intent(validOpenChat).apply { removeExtra(EXTRA_ENTRY_WORKSPACE_ID) },
            )
        for (mutated in badMutations) assertNull(extractAppEntryRequest(mutated))
    }

    @Test
    @Config(sdk = [28, 35])
    fun androidDynamicShortcutStoreClearsOnlyMismatchedPersistedShortcuts() {
        val store = AndroidDynamicShortcutStore(context)
        try {
            val entries = listOf(DynamicChatShortcut("user-a", "org-a", VALID_THREAD_ID, "Alpha"))
            assertTrue(store.setDynamicShortcuts(entries))
            val shortcut = ShortcutManagerCompat.getDynamicShortcuts(context).single()
            assertEquals(
                ComponentName(context, AppEntryActivity::class.java),
                shortcut.intent.component,
            )

            assertFalse(store.clearIfMismatch("user-a", "org-a"))
            assertEquals(1, ShortcutManagerCompat.getDynamicShortcuts(context).size)

            assertTrue(store.clearIfMismatch("user-a", "org-b"))
            assertTrue(ShortcutManagerCompat.getDynamicShortcuts(context).isEmpty())

            val dynamicChatShortcuts =
                listOf(DynamicChatShortcut("user-a", "org-a", VALID_THREAD_ID, "Alpha"))
            assertTrue(store.setDynamicShortcuts(dynamicChatShortcuts))
            assertTrue(store.clearIfMismatch("user-b", "org-a"))
            assertTrue(ShortcutManagerCompat.getDynamicShortcuts(context).isEmpty())
        } finally {
            store.clear()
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

        assertFalse(launched)
        checkNotNull(unlockRunnable).run()
        assertTrue(launched)
    }

    private companion object {
        const val VALID_THREAD_ID = "11111111-1111-4111-8111-111111111111"
        const val THREAD_A = "33333333-3333-4333-8333-333333333333"
        const val THREAD_B = "22222222-2222-4222-8222-222222222222"
        const val THREAD_C = "11111111-1111-4111-8111-111111111111"
    }
}
