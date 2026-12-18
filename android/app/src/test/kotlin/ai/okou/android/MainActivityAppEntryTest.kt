package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.MembershipAccess
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.auth.awaitClerkWorkspaceSelection
import ai.okou.android.chat.ChatListService
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPage
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.entry.AppEntryAction
import ai.okou.android.entry.DynamicChatShortcut
import ai.okou.android.entry.DynamicShortcutStore
import ai.okou.android.entry.OkouDynamicShortcutPublisher
import ai.okou.android.entry.buildAppEntryIntent
import ai.okou.android.entry.extractAppEntryRequest
import ai.okou.android.widget.StatusChatsWidgetPublisher
import ai.okou.android.widget.StatusChatsWidgetSnapshot
import ai.okou.android.widget.WidgetChatRow
import ai.okou.android.widget.WidgetChatState
import ai.okou.android.widget.WidgetSnapshotStore
import android.content.Intent
import android.os.Looper
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

open class AppEntryTestApplication : TestOkouApplication() {
    var chatServicesByWorkspace: Map<String, ChatListService> = emptyMap()

    override fun createWorkspaceSession(
        identity: WorkspaceIdentity,
        tokens: WorkspaceTokenProvider,
    ): WorkspaceSession {
        val scoped = chatServicesByWorkspace[identity.workspaceId]
        if (scoped != null) chatService = scoped
        return super.createWorkspaceSession(identity, tokens)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w411dp-h731dp-notnight",
    application = AppEntryTestApplication::class,
)
class MainActivityAppEntryTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val app: AppEntryTestApplication
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun resetFixture() {
        app.appEntries.clear()
        app.notificationTaps.clear()
        app.dynamicShortcutsOverride = null
        app.widgetSnapshotStoreOverride = null
        app.widgetSnapshotPublisherOverride = null
        app.chatServicesByWorkspace = emptyMap()
    }

    private fun waitUntilIdle(timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        compose.waitUntil(timeoutMillis) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    private fun waitForNode(matcher: SemanticsMatcher, timeoutMillis: Long = 5_000) {
        waitUntilIdle(timeoutMillis) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitForText(text: String, substring: Boolean = false) {
        waitForNode(hasText(text, substring = substring))
    }

    private fun sessionModel(activity: MainActivity): SessionModel =
        ViewModelProvider(activity)[SessionModel::class.java]

    private fun readyWorkspaceId(activity: MainActivity): String? =
        sessionModel(activity).uiState.value.ready?.identity?.workspaceId

    private fun withMainController(
        intent: Intent = Intent(app, MainActivity::class.java),
        block: (MainActivity, (Intent) -> Unit) -> Unit,
    ) {
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        try {
            controller.setup()
            block(controller.get()) { controller.newIntent(it) }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun workspaceChatService(
        threads: List<Triple<String, String, Pair<String, String>>>,
        indicatorsResponse: Indicators = Indicators(emptyMap(), emptyMap()),
    ): ChatListService {
        val replies = threads.associate { (threadId, _, runPair) -> threadId to runPair }
        return object : TestChatService() {
            override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

            override suspend fun markRead(threadId: String, throughEventId: String?): ReadState =
                ReadState("2026-12-17T01:00:00Z")

            override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

            override suspend fun indicators(): Indicators = indicatorsResponse

            override suspend fun chatEvents(since: Long?): ChatEvents {
                val floor = since ?: 0L
                val rawEvents = buildList {
                    threads.forEachIndexed { index, (id, title, _) ->
                        val seq = (index + 1).toLong()
                        if (seq > floor) {
                            add(
                                chatEventWire(
                                    id = "10000000-0000-4000-8000-00000000000$seq",
                                    seq = seq,
                                    thread = id,
                                    kind = "created",
                                    title = title,
                                ),
                            )
                        }
                    }
                }
                return Json.decodeFromString(
                    """{"events":[${rawEvents.joinToString(",")}],"hasMore":false}""",
                )
            }

            override suspend fun historyRows(
                threadId: String,
                cursor: HistoryCursor,
            ): HistoryPage {
                val (runId, replyText) =
                    replies[threadId] ?: return HistoryPage(emptyList(), cursor, false)
                if (cursor.seqId >= 10L) return HistoryPage(emptyList(), cursor, false)
                val event =
                    HistoryEvent.decode(
                        historyEventWire(
                            id = "88888888-8888-4888-8888-888888888888",
                            seq = 10L,
                            thread = threadId,
                            run = runId,
                            payload = """{"content":"$replyText"}""",
                        ),
                    )
                return HistoryPage(listOf(event), HistoryCursor(event.id, event.seqId), false)
            }
        }
    }

    @Test
    fun coldStartNewChatOpensComposerStripsIntentAndRecreateDoesNotReplay() {
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    workspaceChatService(
                        listOf(Triple(THREAD_A, "Thread A", RUN_A to "Answer A")),
                    ),
            )
        val launch = buildAppEntryIntent(app, AppEntryAction.NewChat)
        ActivityScenario.launch<MainActivity>(launch).use { scenario ->
            waitForNode(hasTestTag("message_input"))
            waitUntilIdle { app.appEntries.pending.value == null }
            scenario.onActivity { activity ->
                assertNull(extractAppEntryRequest(activity.intent))
            }

            compose.onNodeWithContentDescription("Back").performClick()
            waitForText("Thread A")

            scenario.recreate()
            waitForText("Thread A")
            compose.onNodeWithTag("message_input").assertDoesNotExist()
        }
    }

    @Test
    fun warmNewChatEntryPreservesExistingUnsentDraft() {
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    workspaceChatService(
                        listOf(Triple(THREAD_A, "Thread A", RUN_A to "Answer A")),
                    ),
            )
        withMainController { _, sendNewIntent ->
            waitForText("New chat")
            compose.onNodeWithText("New chat").performClick()
            waitForNode(hasTestTag("message_input"))
            compose.onNodeWithTag("message_input").performTextInput("Keep my draft")
            compose.onNodeWithText("Keep my draft").assertIsDisplayed()

            compose.onNodeWithContentDescription("Back").performClick()
            waitForText("Thread A")

            sendNewIntent(buildAppEntryIntent(app, AppEntryAction.NewChat))
            waitForNode(hasTestTag("message_input"))
            compose.onNodeWithText("Keep my draft").assertIsDisplayed()
            assertNull(app.appEntries.pending.value)
        }
    }

    @Test
    fun warmSearchEntryDismissesSettingsAndOpensWorkspaceSearch() {
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    workspaceChatService(
                        listOf(Triple(THREAD_A, "Thread A", RUN_A to "Answer A")),
                    ),
            )
        withMainController { _, sendNewIntent ->
            waitForNode(hasContentDescription("Settings"))
            compose.onNodeWithContentDescription("Settings").performClick()
            compose.onNodeWithText("Display mode").assertIsDisplayed()

            sendNewIntent(buildAppEntryIntent(app, AppEntryAction.Search))
            waitForNode(hasTestTag("chat_search_query"))
            compose.onNodeWithText("Display mode").assertDoesNotExist()
            assertNull(app.appEntries.pending.value)
        }
    }

    @Test
    fun warmOpenChatEntrySwitchesWorkspaceDismissesSettingsAndOpensThread() {
        val auth = app.authentication as TestAuthentication
        val sdkWorkspace = MutableStateFlow<String?>("org-a")
        auth.selectAction = { expected, workspaceId ->
            sdkWorkspace.value = workspaceId
            awaitClerkWorkspaceSelection(expected, workspaceId, sdkWorkspace, auth.state)
        }
        auth.state.value =
            testAuthenticationState(user = "user-a", session = "session-a", workspace = "org-a")
                .copy(
                    membershipAccess = listOf(MembershipAccess("org-a", "org:member", emptyList())),
                )
        auth.cachedMembership = { WorkspaceMembership("org-a", "Workspace A", "org:member") }
        auth.available =
            listOf(
                WorkspaceMembership("org-a", "Workspace A", "org:member"),
                WorkspaceMembership("org-b", "Workspace B", "org:member"),
            )
        val widgetStore = RecordingWidgetSnapshotStore()
        app.widgetSnapshotStoreOverride = widgetStore
        app.widgetSnapshotPublisherOverride =
            StatusChatsWidgetPublisher(
                store = widgetStore,
                untitledLabel = { "New chat" },
                onChanged = {},
            )
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    workspaceChatService(
                        listOf(Triple(THREAD_A, "Thread A", RUN_A to "Answer in A")),
                    ),
                "org-b" to
                    workspaceChatService(
                        listOf(Triple(THREAD_B, "Thread B", RUN_B to "Answer in B")),
                    ),
            )

        withMainController { activity, sendNewIntent ->
            waitForNode(hasContentDescription("Settings"))
            waitUntilIdle { widgetStore.latest?.workspaceId == "org-a" }
            compose.onNodeWithContentDescription("Settings").performClick()
            compose.onNodeWithText("Display mode").assertIsDisplayed()

            sendNewIntent(
                buildAppEntryIntent(
                    app,
                    AppEntryAction.OpenChat(
                        userId = "user-a",
                        workspaceId = "org-b",
                        threadId = THREAD_B,
                    ),
                ),
            )
            waitUntilIdle { sdkWorkspace.value == "org-b" }
            val previous = auth.state.value
            auth.state.value =
                previous.copy(session = checkNotNull(previous.session).copy(workspaceId = "org-b"))

            waitForText("Answer in B", substring = true)
            compose.onNodeWithText("Display mode").assertDoesNotExist()
            waitUntilIdle {
                readyWorkspaceId(activity) == "org-b" &&
                    widgetStore.clearCount >= 1 &&
                    widgetStore.latest?.workspaceId == "org-b" &&
                    widgetStore.latest?.chats?.map { it.threadId } == listOf(THREAD_B)
            }
            assertNull(app.appEntries.pending.value)
        }
    }

    @Test
    fun missingThreadOpenChatShowsUnavailableFeedbackOnList() {
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    workspaceChatService(
                        listOf(Triple(THREAD_A, "Existing Thread", RUN_A to "Existing reply")),
                    ),
            )
        val missingMessage = app.getString(UiR.string.history_missing)
        val intent =
            buildAppEntryIntent(
                app,
                AppEntryAction.OpenChat("user-a", "org-a", THREAD_MISSING),
            )
        ActivityScenario.launch<MainActivity>(intent).use {
            waitForText(missingMessage, substring = true)
            compose.onNodeWithText("New chat").assertIsDisplayed()
            assertNull(app.appEntries.pending.value)
        }
    }

    @Test
    fun mismatchedUserOpenChatIsDroppedWithoutSwitchingWorkspace() {
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    workspaceChatService(
                        listOf(Triple(THREAD_A, "Thread A", RUN_A to "Answer A")),
                    ),
            )
        withMainController { activity, sendNewIntent ->
            waitUntilIdle { readyWorkspaceId(activity) == "org-a" }
            sendNewIntent(
                buildAppEntryIntent(
                    app,
                    AppEntryAction.OpenChat("user-other", "org-b", THREAD_B),
                ),
            )
            waitUntilIdle { app.appEntries.pending.value == null }
            assertEquals("org-a", readyWorkspaceId(activity))
        }
    }

    @Test
    fun confirmedChatsPublishDynamicShortcutsAndSignOutClearsThem() {
        val store = RecordingShortcutStore()
        val widgetStore = RecordingWidgetSnapshotStore()
        app.dynamicShortcutsOverride = OkouDynamicShortcutPublisher(store) { "New chat" }
        app.widgetSnapshotStoreOverride = widgetStore
        app.widgetSnapshotPublisherOverride =
            StatusChatsWidgetPublisher(
                store = widgetStore,
                untitledLabel = { "New chat" },
                onChanged = {},
            )
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    workspaceChatService(
                        threads =
                            listOf(
                                Triple(THREAD_A, "Regular Chat", RUN_A to "Reply A"),
                                Triple(THREAD_B, "Unread Chat", RUN_B to "Reply B"),
                            ),
                        indicatorsResponse =
                            Indicators(
                                threads = mapOf(THREAD_B to IndicatorsThreadsValue.UNREAD),
                                unreadAt = mapOf(THREAD_B to "2026-12-17T02:00:00Z"),
                            ),
                    ),
            )
        withMainController { activity, _ ->
            waitUntilIdle {
                store.latest.map { it.threadId } == listOf(THREAD_B, THREAD_A) &&
                    widgetStore.latest?.chats?.map { it.threadId } == listOf(THREAD_B, THREAD_A)
            }
            assertEquals("Unread Chat", store.latest.first().title)
            assertEquals(1, widgetStore.latest?.unreadCount)

            val model = sessionModel(activity)
            model.signOut(model.uiState.value.generation)
            waitUntilIdle {
                store.clearCount > 0 &&
                    store.latest.isEmpty() &&
                    widgetStore.clearCount > 0 &&
                    widgetStore.latest == null
            }
            assertTrue(store.latest.isEmpty())
            assertNull(widgetStore.latest)
        }
    }

    @Test
    fun coldStartWithStaleWidgetSnapshotForAnotherWorkspaceClearsBeforeNewWorkspaceConfirms() {
        val shortcutStore = RecordingShortcutStore()
        shortcutStore.latest =
            listOf(DynamicChatShortcut("user-a", "org-stale", THREAD_B, "Stale org secret"))
        val widgetStore = RecordingWidgetSnapshotStore()
        widgetStore.latest =
            StatusChatsWidgetSnapshot(
                userId = "user-a",
                workspaceId = "org-stale",
                unreadCount = 1,
                workingCount = 0,
                updatedAtMillis = 1_000L,
                chats =
                    listOf(
                        WidgetChatRow(
                            threadId = THREAD_B,
                            title = "Stale org secret",
                            state = WidgetChatState.Unread,
                            hasDraft = false,
                            sortAtMillis = 900L,
                        ),
                    ),
            )
        app.dynamicShortcutsOverride = OkouDynamicShortcutPublisher(shortcutStore) { "New chat" }
        app.widgetSnapshotStoreOverride = widgetStore
        app.widgetSnapshotPublisherOverride =
            StatusChatsWidgetPublisher(
                store = widgetStore,
                untitledLabel = { "New chat" },
                onChanged = {},
            )
        val allowChatEvents = CompletableDeferred<Unit>()
        val delegate =
            workspaceChatService(
                listOf(Triple(THREAD_A, "Thread A", RUN_A to "Answer A")),
            )
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    object : ChatListService by delegate {
                        override suspend fun chatEvents(since: Long?): ChatEvents {
                            allowChatEvents.await()
                            return delegate.chatEvents(since)
                        }
                    },
            )
        try {
            withMainController { _, _ ->
                waitUntilIdle {
                    shortcutStore.clearCount == 1 &&
                        shortcutStore.latest.isEmpty() &&
                        widgetStore.clearCount == 1 &&
                        widgetStore.latest == null
                }
                assertTrue(shortcutStore.latest.isEmpty())
                assertNull(widgetStore.latest)

                allowChatEvents.complete(Unit)
                waitUntilIdle {
                    shortcutStore.latest.map { it.threadId } == listOf(THREAD_A) &&
                        widgetStore.latest?.workspaceId == "org-a" &&
                        widgetStore.latest?.chats?.map { it.threadId } == listOf(THREAD_A)
                }
            }
        } finally {
            allowChatEvents.complete(Unit)
        }
    }

    @Test
    fun restoringSessionDoesNotClearDynamicShortcutsUntilSignedOut() {
        val store = RecordingShortcutStore()
        val widgetStore = RecordingWidgetSnapshotStore()
        app.dynamicShortcutsOverride = OkouDynamicShortcutPublisher(store) { "New chat" }
        app.widgetSnapshotStoreOverride = widgetStore
        app.widgetSnapshotPublisherOverride =
            StatusChatsWidgetPublisher(
                store = widgetStore,
                untitledLabel = { "New chat" },
                onChanged = {},
            )
        val auth = app.authentication as TestAuthentication
        auth.state.value = AuthenticationState(initialized = false)

        withMainController { activity, _ ->
            waitUntilIdle { sessionModel(activity).uiState.value.stage == SessionStage.Restoring }
            assertEquals(0, store.clearCount)
            assertEquals(0, widgetStore.clearCount)

            auth.state.value = AuthenticationState(initialized = true)
            waitUntilIdle { sessionModel(activity).uiState.value.stage == SessionStage.SignIn }
            waitUntilIdle { widgetStore.clearCount == 1 }
            assertEquals(1, store.clearCount)
            assertEquals(1, widgetStore.clearCount)
        }
    }

    private class RecordingWidgetSnapshotStore : WidgetSnapshotStore {
        @Volatile var latest: StatusChatsWidgetSnapshot? = null
        @Volatile var clearCount: Int = 0

        override val hasCachedValue: Boolean = true

        override fun peekCached(): StatusChatsWidgetSnapshot? = latest

        override suspend fun read(): StatusChatsWidgetSnapshot? = latest

        override suspend fun write(snapshot: StatusChatsWidgetSnapshot) {
            latest = snapshot
        }

        override suspend fun clear() {
            latest = null
            clearCount++
        }
    }

    private class RecordingShortcutStore : DynamicShortcutStore {
        @Volatile var latest: List<DynamicChatShortcut> = emptyList()
        @Volatile var clearCount: Int = 0

        override fun setDynamicShortcuts(entries: List<DynamicChatShortcut>) {
            latest = entries
        }

        override fun clear() {
            latest = emptyList()
            clearCount++
        }

        override fun clearIfMismatch(userId: String, workspaceId: String): Boolean {
            if (latest.isEmpty()) return false
            val mismatched = latest.any { it.userId != userId || it.workspaceId != workspaceId }
            if (!mismatched) return false
            clear()
            return true
        }
    }

    private companion object {
        const val THREAD_A = "11111111-1111-4111-8111-111111111111"
        const val THREAD_B = "22222222-2222-4222-8222-222222222222"
        const val THREAD_MISSING = "33333333-3333-4333-8333-333333333333"
        const val RUN_A = "44444444-4444-4444-8444-444444444444"
        const val RUN_B = "55555555-5555-4555-8555-555555555555"
    }
}
