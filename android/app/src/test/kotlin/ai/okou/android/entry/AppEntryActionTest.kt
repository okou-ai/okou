package ai.okou.android.entry

import ai.okou.android.MainActivity
import ai.okou.android.PendingAuthenticationApplication
import ai.okou.android.R
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.EmptyChatEvents
import ai.okou.android.chat.EmptyIndicators
import ai.okou.android.chat.FakeChatListService
import ai.okou.android.chat.InMemoryChatListCache
import ai.okou.android.chat.PendingComposerEntryKind as EntryKind
import ai.okou.android.chat.TestJson
import ai.okou.android.chat.composerSendActions
import ai.okou.android.chat.listOnlyModel
import ai.okou.android.chatEventWire
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.entry.AppEntryAction as Action
import ai.okou.android.launchAppEntry
import ai.okou.android.push.PushNotificationRenderer
import ai.okou.android.share.IncomingShare
import ai.okou.android.submitTestNotification
import ai.okou.android.testModel
import ai.okou.android.widget.InMemoryWidgetSnapshotStore
import ai.okou.android.widget.StatusChatsWidgetPublisher
import ai.okou.android.withTestMain
import android.app.PendingIntent
import android.content.*
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class AppEntryActionTest {
    private val context: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    private val actions =
        listOf(
            Action.NewChat,
            Action.VoiceInput,
            Action.TakePhoto,
            Action.PickPhotos,
            Action.PickFiles,
            Action.Search,
            Action.OpenChat("user-a", "org-a", VALID_THREAD_ID),
        )

    @Test
    @Config(sdk = [28, 35])
    fun privateActivityHandsOffEveryActionOnceAndLaunchesPlainMainActivity() {
        val component = ComponentName(context, AppEntryActivity::class.java)
        val info = context.packageManager.getActivityInfo(component, 0)
        assertFalse(info.exported)
        assertTrue(info.taskAffinity.isNullOrEmpty())
        val expectedFlags =
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        for (action in actions) {
            val intent = buildAppEntryIntent(context, action)
            assertEquals(component, intent.component)
            context.submitTestNotification(THREAD_A, "older")
            val forwarded = checkNotNull(launchAppEntry(intent))
            assertNull(context.notificationTaps.pending.value)
            val request = checkNotNull(context.appEntries.pending.value)
            assertEquals(action, context.appEntries.consume(request.id)?.action)
            assertNull(context.appEntries.pending.value)
            assertEquals(ComponentName(context, MainActivity::class.java), forwarded.component)
            assertEquals(expectedFlags, forwarded.flags and expectedFlags)
            assertNull(forwarded.action)
            assertNull(forwarded.extras)
        }
    }

    @Test
    @Config(application = PendingAuthenticationApplication::class)
    fun directMainActivityLaunchAndRedeliveryLeavePendingHandoffsIntact() {
        fun direct(action: Action) =
            buildAppEntryIntent(context, action).setClass(context, MainActivity::class.java)

        val share = IncomingShare(text = "Keep this share")
        context.incomingShares.submit(share)
        val launch = direct(Action.VoiceInput)
        Robolectric.buildActivity(MainActivity::class.java, launch).use { controller ->
            // setup() waits for idle, but the session restoration animation never stops here.
            controller.create()
            assertEquals(listOf(share), context.incomingShares.pending.value)
            assertNull(context.appEntries.pending.value)
            context.incomingShares.consume(share.id)
            context.submitTestNotification(THREAD_A, "queued")
            val queued = checkNotNull(context.notificationTaps.pending.value)

            fun deliver(intent: Intent) {
                controller.newIntent(intent)
                assertEquals(intent.action, controller.get().intent.action)
                assertSame(queued, context.notificationTaps.pending.value)
                assertNull(context.appEntries.pending.value)
            }

            for (action in actions) deliver(direct(action))
            deliver(
                direct(Action.TakePhoto).apply {
                    putExtra(PushNotificationRenderer.EXTRA_USER_ID, "user-a")
                    putExtra(PushNotificationRenderer.EXTRA_WORKSPACE_ID, "org-a")
                    putExtra(PushNotificationRenderer.EXTRA_THREAD_ID, THREAD_B)
                    putExtra(PushNotificationRenderer.EXTRA_RUN_ID, THREAD_C)
                    putExtra(PushNotificationRenderer.EXTRA_NOTIFICATION_ID, "different")
                },
            )
        }
    }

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
    fun invalidAndReplayedEntriesDoNotForwardOrDisplacePendingWork() {
        val share = IncomingShare(text = "Keep this share")
        context.incomingShares.submit(share)
        val voice = buildAppEntryIntent(context, Action.VoiceInput)
        assertNull(launchAppEntry(voice, Bundle()))
        assertNull(
            launchAppEntry(Intent(voice).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)),
        )
        assertNull(
            launchAppEntry(
                Intent(context, AppEntryActivity::class.java).setAction(ACTION_ENTRY_OPEN_CHAT),
            ),
        )
        assertEquals(listOf(share), context.incomingShares.pending.value)
        assertNull(context.appEntries.pending.value)
    }

    @Test
    @Config(sdk = [28, 35])
    fun staticShortcutsTargetPrivateEntryInTheInstalledPackage() {
        val shortcuts = mutableListOf<Action>()
        val resources = context.resources
        resources.getXml(R.xml.shortcuts).use { xml ->
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType != XmlPullParser.START_TAG || xml.name != "intent") continue
                val intent = Intent.parseIntent(resources, xml, xml)
                assertEquals(ComponentName(context, AppEntryActivity::class.java), intent.component)
                shortcuts += checkNotNull(extractAppEntryRequest(intent)).action
            }
        }
        assertEquals(listOf(Action.NewChat, Action.VoiceInput, Action.TakePhoto), shortcuts)
    }

    @Test
    fun inboxHandlesConsumeClearUnlessUserAndClearOpenChat() {
        val inbox = AppEntryInbox()
        val newChat = AppEntryRequest(id = "req-1", action = Action.NewChat)
        inbox.submit(newChat)
        assertNull(inbox.consume("other-id"))
        assertEquals(newChat, inbox.pending.value)
        inbox.clearOpenChat()
        assertEquals(newChat, inbox.pending.value)
        inbox.clearUnlessUser("user-b")
        assertEquals(newChat, inbox.pending.value)
        assertEquals(newChat, inbox.consume("req-1"))
        assertNull(inbox.pending.value)

        val openChat = AppEntryRequest("req-2", Action.OpenChat("user-a", "org-a", VALID_THREAD_ID))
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
        assertTrue(Action.NewChat.targetsNewChat)
        assertTrue(Action.VoiceInput.targetsNewChat)
        assertTrue(Action.TakePhoto.targetsNewChat)
        assertTrue(Action.PickPhotos.targetsNewChat)
        assertTrue(Action.PickFiles.targetsNewChat)
        assertFalse(Action.Search.targetsNewChat)
        assertFalse(Action.OpenChat("u", "w", VALID_THREAD_ID).targetsNewChat)

        assertEquals(EntryKind.FocusInput, Action.NewChat.toComposerEntryKind())
        assertEquals(EntryKind.StartVoice, Action.VoiceInput.toComposerEntryKind())
        assertEquals(EntryKind.TakePhoto, Action.TakePhoto.toComposerEntryKind())
        assertEquals(EntryKind.PickPhotos, Action.PickPhotos.toComposerEntryKind())
        assertEquals(EntryKind.PickFiles, Action.PickFiles.toComposerEntryKind())
        assertNull(Action.Search.toComposerEntryKind())
        assertNull(Action.OpenChat("u", "w", VALID_THREAD_ID).toComposerEntryKind())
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
    fun androidDynamicShortcutStoreReportsRateLimitedAndRuntimeFailuresAsFalse() {
        val entries = listOf(DynamicChatShortcut("user-a", "org-a", VALID_THREAD_ID, "Alpha"))
        var captured: List<ShortcutInfoCompat> = emptyList()
        val capturing =
            AndroidDynamicShortcutStore(
                context,
                applyShortcuts = {
                    captured = it
                    true
                },
            )
        assertTrue(capturing.setDynamicShortcuts(entries))
        assertEquals(1, captured.size)

        val rateLimited = AndroidDynamicShortcutStore(context, applyShortcuts = { false })
        assertFalse(rateLimited.setDynamicShortcuts(entries))

        val throwingSet =
            AndroidDynamicShortcutStore(
                context,
                applyShortcuts = { throw IllegalStateException("locked") },
            )
        assertFalse(throwingSet.setDynamicShortcuts(entries))

        val throwingClear =
            AndroidDynamicShortcutStore(
                context,
                removeAllShortcuts = { throw IllegalStateException("locked") },
                readShortcuts = { captured },
            )
        assertFalse(throwingClear.clear())
        assertFalse(throwingClear.clearIfMismatch("user-a", "org-b"))
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun homeScreenSyncRetriesRateLimitedShortcutsOnLaterConfirmationAndForeground() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val identity = WorkspaceIdentity("https://api.okou.test", "user-a", "session-a", "org-a")
        val viewModelStore = ViewModelStore()
        val journalDir = Files.createTempDirectory("entry-shortcut-sync").toFile()
        val syncScope = CoroutineScope(SupervisorJob() + dispatcher)
        var wallClock = 1_000L
        var maxSeq = 1L
        val allEvents =
            listOf(
                chatEventWire("a0000000-0000-4000-8000-000000000001", 1L, THREAD_A, title = "A"),
                chatEventWire("a0000000-0000-4000-8000-000000000002", 2L, THREAD_B, title = "B"),
                chatEventWire("a0000000-0000-4000-8000-000000000003", 3L, THREAD_C, title = "C"),
            )
        val listService = FakeChatListService()
        listService.statusRead = { EmptyIndicators }
        listService.eventsRead = { since ->
            val floor = since ?: 0L
            val slice = allEvents.filterIndexed { index, _ ->
                val seq = (index + 1).toLong()
                seq > floor && seq <= maxSeq
            }
            if (slice.isEmpty()) {
                EmptyChatEvents
            } else {
                val payload = """{"events":[${slice.joinToString(",")}],"hasMore":false}"""
                TestJson.decodeFromString(payload)
            }
        }
        val shortcutStore =
            object : DynamicShortcutStore {
                val calls = CopyOnWriteArrayList<List<DynamicChatShortcut>>()
                var persisted: List<DynamicChatShortcut> = emptyList()
                var acceptSet: Boolean = true

                override fun setDynamicShortcuts(entries: List<DynamicChatShortcut>): Boolean {
                    calls += entries
                    if (!acceptSet) return false
                    persisted = entries
                    return true
                }

                override fun clear(): Boolean {
                    persisted = emptyList()
                    return true
                }

                override fun clearIfMismatch(userId: String, workspaceId: String): Boolean = false
            }
        val publisher = OkouDynamicShortcutPublisher(shortcutStore, dispatcher) { "New chat" }
        val widgetStore = InMemoryWidgetSnapshotStore()
        val widgetPublisher =
            StatusChatsWidgetPublisher(
                store = widgetStore,
                untitledLabel = { "New chat" },
                onChanged = {},
                clock = { wallClock },
                ioDispatcher = dispatcher,
            )
        val sync =
            HomeScreenSync(
                scope = syncScope,
                dynamicShortcuts = { publisher },
                widgetSnapshot = { widgetPublisher },
                projectionDispatcher = dispatcher,
            )
        val owner = Any()
        val staleOwner = Any()
        withTestMain(dispatcher) {
            try {
                val cache = InMemoryChatListCache()
                val chats = viewModelStore.testModel {
                    listOnlyModel(
                        service = listService,
                        cache = cache,
                        projectCache = cache,
                        identity = identity,
                        dispatcher = dispatcher,
                        readDetail = { error("Unexpected thread detail") },
                        monotonicMillis = { testScheduler.currentTime },
                        wallMillis = { wallClock },
                        onFailure = { throw it },
                    )
                }
                val journalStore = ComposerJournalStore(context, journalDir, dispatcher)
                val composer = viewModelStore.testModel {
                    ChatComposerModel(
                        service = TestChatComposerService(),
                        store = journalStore,
                        identity = identity,
                        authorized = { true },
                        onFailure = { throw it },
                        accepted = {},
                        sendActions = chats.composerSendActions(),
                    )
                }

                sync.update(owner, HomeScreenSource.Active(identity, chats, composer))
                chats.refresh()
                advanceUntilIdle()
                assertEquals(1, shortcutStore.calls.size)
                assertEquals(listOf(THREAD_A), shortcutStore.persisted.map { it.threadId })
                assertEquals(1, widgetStore.writeCount)

                // Rate-limit the update introducing B.
                shortcutStore.acceptSet = false
                maxSeq = 2L
                wallClock = 2_000L
                chats.refreshList()
                advanceUntilIdle()
                assertEquals(2, shortcutStore.calls.size)
                assertEquals(listOf(THREAD_A), shortcutStore.persisted.map { it.threadId })
                assertEquals(2, widgetStore.writeCount)

                // Later confirmation with unchanged top chats installs B without widget rewrite.
                shortcutStore.acceptSet = true
                wallClock = 3_000L
                chats.refreshList()
                advanceUntilIdle()
                assertEquals(3, shortcutStore.calls.size)
                assertEquals(
                    listOf(THREAD_B, THREAD_A),
                    shortcutStore.persisted.map { it.threadId },
                )
                assertEquals(2, widgetStore.writeCount)

                // Another confirmation with the same installed entries is deduplicated.
                wallClock = 4_000L
                chats.refreshList()
                advanceUntilIdle()
                assertEquals(3, shortcutStore.calls.size)

                // Rate-limit a second update introducing C, then retry via foreground return only.
                shortcutStore.acceptSet = false
                maxSeq = 3L
                wallClock = 5_000L
                chats.refreshList()
                advanceUntilIdle()
                assertEquals(4, shortcutStore.calls.size)
                assertEquals(
                    listOf(THREAD_B, THREAD_A),
                    shortcutStore.persisted.map { it.threadId },
                )
                assertEquals(3, widgetStore.writeCount)

                shortcutStore.acceptSet = true
                sync.onForeground(staleOwner)
                advanceUntilIdle()
                assertEquals(4, shortcutStore.calls.size)

                sync.onForeground(owner)
                advanceUntilIdle()
                assertEquals(5, shortcutStore.calls.size)
                assertEquals(
                    listOf(THREAD_C, THREAD_B),
                    shortcutStore.persisted.map { it.threadId },
                )
                assertEquals(3, widgetStore.writeCount)

                sync.onForeground(owner)
                advanceUntilIdle()
                assertEquals(5, shortcutStore.calls.size)
            } finally {
                sync.close()
                syncScope.cancel()
                viewModelStore.clear()
                journalDir.deleteRecursively()
            }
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                assertEquals(service.getString(subtitleRes), tile.subtitle)
            service.onStopListening()
        }
    }

    @Test
    @Config(sdk = [28, 35])
    fun unlockedClickLaunchesMatchingPrivateEntryForBothTiles() {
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
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                    shadowOf(checkNotNull(launchedPending)).savedIntent
                else launchedLegacy
            assertEquals(expectedAction, intent?.action)
            assertEquals(ComponentName(service, AppEntryActivity::class.java), intent?.component)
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
