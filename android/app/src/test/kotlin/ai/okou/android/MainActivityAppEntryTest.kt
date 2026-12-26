package ai.okou.android

import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.entry.*
import ai.okou.android.push.*
import ai.okou.android.share.IncomingShare
import ai.okou.android.widget.*
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.test.core.app.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import org.junit.*
import org.junit.Assert.*
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

internal data class WorkspaceThreadSpec(
    val threadId: String,
    val title: String,
    val runId: String,
    val replyText: String,
)

internal fun MainActivity.readyWorkspaceId(): String? =
    sessionModel().uiState.value.ready?.identity?.workspaceId

internal fun withMainController(
    intent: Intent = Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java),
    onBeforeDestroy: () -> Unit = {},
    block: (MainActivity, (Intent) -> Unit) -> Unit,
) {
    val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
    try {
        controller.setup()
        block(controller.get()) { controller.newIntent(it) }
    } finally {
        try {
            onBeforeDestroy()
        } finally {
            controller.pause().stop().destroy()
        }
    }
}

internal fun replyEvent(id: String, seq: Long, thread: String, run: String, replyText: String) =
    testHistoryEvent(id, seq, thread = thread, run = run, payload = """{"content":"$replyText"}""")

internal fun replyPage(id: String, seq: Long, thread: String, run: String, replyText: String) =
    HistoryPage(listOf(replyEvent(id, seq, thread, run, replyText)), HistoryCursor(id, seq), false)

internal fun createdChatEvent(
    seq: Long,
    thread: String,
    title: String,
    id: String = "10000000-0000-4000-8000-00000000000$seq",
) = chatEventWire(id, seq, thread, title = title)

internal fun decodeChatEvents(rawEvents: List<String>): ChatEvents =
    Json.decodeFromString("""{"events":[${rawEvents.joinToString(",")}],"hasMore":false}""")

internal fun workspaceChatService(
    threads: List<WorkspaceThreadSpec>,
    delayedThread: WorkspaceThreadSpec? = null,
    indicatorsResponse: Indicators = Indicators(emptyMap(), emptyMap()),
    beforeHistory: suspend () -> Unit = {},
    beforeEvents: suspend (Int) -> Unit = {},
    onChatEvents: (suspend (Long?) -> ChatEvents)? = null,
    onHistoryRows: (suspend (String, HistoryCursor) -> HistoryPage)? = null,
    includeDelayedThread: (Int) -> Boolean = { it >= 2 },
): TestChatBackend {
    val eventReadCount = AtomicInteger(0)
    val replies =
        (threads + listOfNotNull(delayedThread)).associate {
            it.threadId to (it.runId to it.replyText)
        }
    return object : TestChatService() {
        override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

        override suspend fun markRead(threadId: String, throughEventId: String?) =
            ReadState("2026-12-17T01:00:00Z")

        override suspend fun historySnapshot(threadId: String): HistorySnapshot =
            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

        override suspend fun indicators() = indicatorsResponse

        override suspend fun chatEvents(since: Long?): ChatEvents {
            if (onChatEvents != null) return onChatEvents(since)
            val readCount = eventReadCount.incrementAndGet()
            beforeEvents(readCount)
            val floor = since ?: 0L
            val rawEvents = buildList {
                threads.forEachIndexed { index, spec ->
                    val seq = (index + 1).toLong()
                    if (seq > floor) add(createdChatEvent(seq, spec.threadId, spec.title))
                }
                val added = delayedThread?.takeIf { includeDelayedThread(readCount) }
                val delayedSeq = (threads.size + 1).toLong()
                if (added != null && delayedSeq > floor)
                    add(
                        createdChatEvent(
                            delayedSeq,
                            added.threadId,
                            added.title,
                            "77777777-7777-4777-8777-777777777777",
                        ),
                    )
            }
            return decodeChatEvents(rawEvents)
        }

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            if (onHistoryRows != null) return onHistoryRows(threadId, cursor)
            beforeHistory()
            val (runId, replyText) =
                replies[threadId] ?: return HistoryPage(emptyList(), cursor, false)
            if (cursor.seqId >= 10L) return HistoryPage(emptyList(), cursor, false)
            return replyPage(
                "88888888-8888-4888-8888-888888888888",
                10L,
                threadId,
                runId,
                replyText,
            )
        }
    }
}

class AppEntryTestApplication : TestOkouApplication() {
    var chatServicesByWorkspace: Map<String, TestChatBackend> = emptyMap()

    override fun createWorkspaceSession(
        identity: WorkspaceIdentity,
        tokens: WorkspaceTokenProvider,
    ): WorkspaceSession {
        val scoped = chatServicesByWorkspace[identity.workspaceId]
        if (scoped != null) testChats = scoped
        return super.createWorkspaceSession(identity, tokens)
    }
}

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w411dp-h731dp-notnight",
    application = AppEntryTestApplication::class,
)
internal class MainActivityAppEntryTest : EmptyComposeFixture() {
    private val app: AppEntryTestApplication
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun resetFixture() {
        app.incomingShares.clear()
        app.appEntries.clear()
        app.notificationTaps.clear()
        app.dynamicShortcutsOverride = null
        app.widgetSnapshotStoreOverride = null
        app.widgetSnapshotPublisherOverride = null
        app.chatServicesByWorkspace = emptyMap()
    }

    private fun entryIntent(action: AppEntryAction) = buildAppEntryIntent(app, action)

    private fun openChatIntent(
        threadId: String,
        workspaceId: String = "org-a",
        userId: String = "user-a",
    ) = entryIntent(AppEntryAction.OpenChat(userId, workspaceId, threadId))

    private fun withManualDestroyController(
        block: (ActivityController<MainActivity>, destroy: () -> Unit) -> Unit,
    ) {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        var destroyed = false
        fun destroyNow() {
            if (!destroyed) {
                destroyed = true
                controller.pause().stop().destroy()
            }
        }
        try {
            block(controller, ::destroyNow)
        } finally {
            destroyNow()
        }
    }

    private fun installWidgetStore(
        widgets: RecordingWidgetSnapshotStore = RecordingWidgetSnapshotStore(),
    ): RecordingWidgetSnapshotStore {
        app.widgetSnapshotStoreOverride = widgets
        app.widgetSnapshotPublisherOverride =
            StatusChatsWidgetPublisher(widgets, untitledLabel = { "New chat" }, onChanged = {})
        return widgets
    }

    private fun installHomeScreenStores(
        shortcuts: RecordingShortcutStore = RecordingShortcutStore(),
        widgets: RecordingWidgetSnapshotStore = RecordingWidgetSnapshotStore(),
    ): Pair<RecordingShortcutStore, RecordingWidgetSnapshotStore> {
        app.dynamicShortcutsOverride = OkouDynamicShortcutPublisher(shortcuts) { "New chat" }
        installWidgetStore(widgets)
        return shortcuts to widgets
    }

    private fun defaultThreadA(title: String = "Thread A", reply: String = "Answer A") =
        WorkspaceThreadSpec(THREAD_A, title, RUN_A, reply)

    private fun defaultThreadB(title: String = "Thread B", reply: String = "Answer B") =
        WorkspaceThreadSpec(THREAD_B, title, RUN_B, reply)

    private fun seedSingleWorkspace(
        threads: List<WorkspaceThreadSpec> = listOf(defaultThreadA()),
        indicatorsResponse: Indicators = Indicators(emptyMap(), emptyMap()),
        beforeEvents: suspend (Int) -> Unit = {},
        wrap: (TestChatBackend) -> TestChatBackend = { it },
    ) {
        val service =
            workspaceChatService(
                threads,
                indicatorsResponse = indicatorsResponse,
                beforeEvents = beforeEvents,
            )
        app.chatServicesByWorkspace = mapOf("org-a" to wrap(service))
    }

    private fun seedTwoWorkspaces(replyA: String = "Answer A", replyB: String = "Answer B") {
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to workspaceChatService(listOf(defaultThreadA(reply = replyA))),
                "org-b" to workspaceChatService(listOf(defaultThreadB(reply = replyB))),
            )
    }

    private fun configureTwoWorkspaces(
        membershipAccess: List<MembershipAccess> =
            listOf(MembershipAccess("org-a", "org:member", emptyList())),
        cachedBySession: Boolean = false,
        selectAction: (suspend TestAuthentication.(NativeSession, String) -> Unit)? = null,
    ): TestAuthentication {
        val auth = app.authentication as TestAuthentication
        if (selectAction != null)
            auth.selectAction = { expected, workspaceId ->
                selectAction.invoke(auth, expected, workspaceId)
            }
        auth.state.value = testAuthenticationState().copy(membershipAccess = membershipAccess)
        auth.available =
            listOf(
                WorkspaceMembership("org-a", "Workspace A", "org:member"),
                WorkspaceMembership("org-b", "Workspace B", "org:member"),
            )
        auth.cachedMembership =
            if (cachedBySession) {
                { session -> auth.available.firstOrNull { it.id == session.workspaceId } }
            } else {
                { WorkspaceMembership("org-a", "Workspace A", "org:member") }
            }
        return auth
    }

    @Test
    fun coldStartNewChatOpensComposerStripsIntentAndRecreateDoesNotReplay() {
        seedSingleWorkspace()
        ActivityScenario.launch<MainActivity>(entryIntent(AppEntryAction.NewChat)).use { scenario ->
            waitMainTag("message_input")
            waitMainIdle { app.appEntries.pending.value == null }
            scenario.onActivity { assertNull(extractAppEntryRequest(it.intent)) }
            clickBackAndExpect { waitMainText("Thread A") }
            scenario.recreate()
            waitMainText("Thread A")
            tag("message_input").assertDoesNotExist()
        }
    }

    @Test
    fun warmNewChatEntryPreservesExistingUnsentDraft() {
        seedSingleWorkspace()
        withMainController { _, sendNewIntent ->
            waitMainText("New Message")
            text("New Message").clickAndExpect { waitMainTag("message_input") }
            tag("message_input").performTextInput("Keep my draft")
            text("Keep my draft").assertIsDisplayed()
            clickBackAndExpect { waitMainText("Thread A") }
            sendNewIntent(entryIntent(AppEntryAction.NewChat))
            waitMainTag("message_input")
            assertDisplayed("Keep my draft")
            assertNull(app.appEntries.pending.value)
        }
    }

    @Test
    fun warmSearchEntryDismissesSettingsAndOpensWorkspaceSearch() {
        seedSingleWorkspace()
        withMainController { _, sendNewIntent ->
            waitMainNode(hasContentDescription("Settings"))
            compose.openChatListSettings()
            text("Appearance").scrollAndAssertDisplayed()
            sendNewIntent(entryIntent(AppEntryAction.Search))
            waitMainTag("chat_search_query")
            assertMissing("Appearance")
            assertNull(app.appEntries.pending.value)
        }
    }

    @Test
    fun warmOpenChatEntrySwitchesWorkspaceDismissesSettingsAndOpensThread() {
        val sdkWorkspace = MutableStateFlow<String?>("org-a")
        val auth = configureTwoWorkspaces { expected, workspaceId ->
            sdkWorkspace.value = workspaceId
            awaitClerkWorkspaceSelection(expected, workspaceId, sdkWorkspace, state)
        }
        val widgetStore = installWidgetStore()
        seedTwoWorkspaces(replyA = "Answer in A", replyB = "Answer in B")
        withMainController { activity, sendNewIntent ->
            waitMainNode(hasContentDescription("Settings"))
            waitMainIdle { widgetStore.latest?.workspaceId == "org-a" }
            compose.openChatListSettings()
            text("Appearance").scrollAndAssertDisplayed()
            sendNewIntent(openChatIntent(THREAD_B, workspaceId = "org-b"))
            waitMainIdle { sdkWorkspace.value == "org-b" }
            val previous = auth.state.value
            auth.state.value =
                previous.copy(session = checkNotNull(previous.session).copy(workspaceId = "org-b"))
            waitMainText("Answer in B", substring = true)
            assertMissing("Appearance")
            waitMainIdle {
                activity.readyWorkspaceId() == "org-b" &&
                    widgetStore.clearCount >= 1 &&
                    widgetStore.latest?.workspaceId == "org-b" &&
                    widgetStore.threadIds() == listOf(THREAD_B)
            }
            assertNull(app.appEntries.pending.value)
        }
    }

    @Test
    fun missingThreadOpenChatShowsUnavailableFeedbackOnList() {
        seedSingleWorkspace(listOf(defaultThreadA("Existing Thread", "Existing reply")))
        val missingMessage = app.getString(UiR.string.history_missing)
        ActivityScenario.launch<MainActivity>(openChatIntent(THREAD_MISSING)).use {
            waitMainText(missingMessage, substring = true)
            assertDisplayed("New Message")
            assertNull(app.appEntries.pending.value)
        }
    }

    @Test
    fun mismatchedUserOpenChatIsDroppedWithoutSwitchingWorkspace() {
        seedSingleWorkspace()
        withMainController { activity, sendNewIntent ->
            waitMainIdle { activity.readyWorkspaceId() == "org-a" }
            sendNewIntent(openChatIntent(THREAD_B, workspaceId = "org-b", userId = "user-other"))
            waitMainIdle { app.appEntries.pending.value == null }
            assertEquals("org-a", activity.readyWorkspaceId())
        }
    }

    @Test
    fun confirmedChatsPublishDynamicShortcutsAndSignOutClearsThem() {
        val (store, widgetStore) = installHomeScreenStores()
        seedSingleWorkspace(
            threads =
                listOf(
                    defaultThreadA("Regular Chat", "Reply A"),
                    defaultThreadB("Unread Chat", "Reply B"),
                ),
            indicatorsResponse =
                Indicators(
                    threads = mapOf(THREAD_B to IndicatorsThreadsValue.UNREAD),
                    unreadAt = mapOf(THREAD_B to "2026-12-17T02:00:00Z"),
                ),
        )
        withMainController { activity, _ ->
            waitMainIdle {
                store.threadIds() == listOf(THREAD_B, THREAD_A) &&
                    widgetStore.threadIds() == listOf(THREAD_B, THREAD_A)
            }
            assertEquals("Unread Chat", store.latest.first().title)
            assertEquals(1, widgetStore.latest?.unreadCount)
            val model = activity.sessionModel()
            model.signOut(model.uiState.value.generation)
            waitMainIdle {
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
        val staleRow =
            WidgetChatRow(THREAD_B, "Stale org secret", WidgetChatState.Unread, false, 900L)
        val staleSnapshot =
            StatusChatsWidgetSnapshot(
                version = STATUS_CHATS_SNAPSHOT_VERSION,
                userId = "user-a",
                sessionId = "session-a",
                workspaceId = "org-stale",
                updatedAtMillis = 1_000L,
                chats = listOf(staleRow),
                unreadThreadIds = setOf(THREAD_B),
                workingThreadIds = emptySet(),
            )
        val (shortcutStore, widgetStore) =
            installHomeScreenStores(
                RecordingShortcutStore(
                    listOf(
                        DynamicChatShortcut("user-a", "org-stale", THREAD_B, "Stale org secret"),
                    ),
                ),
                RecordingWidgetSnapshotStore(staleSnapshot),
            )
        val allowChatEvents = CompletableDeferred<Unit>()
        seedSingleWorkspace(beforeEvents = { allowChatEvents.await() })
        completeOnExit(allowChatEvents) {
            withMainController { _, _ ->
                waitMainIdle {
                    shortcutStore.clearCount == 1 &&
                        shortcutStore.latest.isEmpty() &&
                        widgetStore.clearCount == 1 &&
                        widgetStore.latest == null
                }
                assertTrue(shortcutStore.latest.isEmpty())
                assertNull(widgetStore.latest)
                allowChatEvents.complete(Unit)
                waitMainIdle {
                    shortcutStore.threadIds() == listOf(THREAD_A) &&
                        widgetStore.latest?.workspaceId == "org-a" &&
                        widgetStore.threadIds() == listOf(THREAD_A)
                }
            }
        }
    }

    @Test
    fun restoringSessionDoesNotClearDynamicShortcutsUntilSignedOut() {
        val (store, widgetStore) = installHomeScreenStores()
        val auth = app.authentication as TestAuthentication
        auth.state.value = AuthenticationState()
        withMainController { activity, _ ->
            waitMainIdle { activity.sessionModel().uiState.value.stage == SessionStage.Restoring }
            assertEquals(0, store.clearCount)
            assertEquals(0, widgetStore.clearCount)
            auth.state.value = AuthenticationState(initialized = true)
            waitMainIdle { activity.sessionModel().uiState.value.stage == SessionStage.SignIn }
            waitMainIdle { widgetStore.clearCount == 1 }
            assertEquals(1, store.clearCount)
            assertEquals(1, widgetStore.clearCount)
        }
    }

    @Test
    fun composerKeystrokesDoNotRepublishDynamicShortcutsOrWidgetSnapshots() {
        val (store, widgetStore) = installHomeScreenStores()
        seedSingleWorkspace()
        withMainController { activity, _ ->
            waitMainIdle {
                store.setCount == 1 &&
                    widgetStore.writeCount == 1 &&
                    widgetStore.threadIds() == listOf(THREAD_A)
            }
            val composer = requireNotNull(activity.sessionModel().uiState.value.ready).composer
            val inputMatcher = hasTestTag("message_input") and isEnabled()
            val input = node(inputMatcher)
            fun draftText(key: String) = composer.uiState.value.journal?.drafts?.get(key)?.text
            text("New Message").clickAndExpect { waitMainNode(inputMatcher) }
            input.performClick().performTextInput("Hello")
            input.performTextInput(" ")
            input.performTextInput("world")
            waitMainText("Hello world")
            waitMainIdle { draftText("new:") == "Hello world" }
            assertEquals(1, store.setCount)
            assertEquals(1, widgetStore.writeCount)
            clickBack()
            awaitMainMatch(hasText("Thread A")).performClick()
            waitMainText("Answer A", substring = true)
            waitMainNode(inputMatcher)
            val setsBeforeDraft = store.setCount
            val writesBeforeDraft = widgetStore.writeCount
            // First character flips hasDraft false -> true (widget updates once, shortcuts skip).
            input.performClick().performTextInput("Draft")
            waitMainText("Draft")
            waitMainIdle { draftText("thread:$THREAD_A") == "Draft" }
            waitMainIdle { widgetStore.latest?.chats?.firstOrNull()?.hasDraft == true }
            assertEquals(writesBeforeDraft + 1, widgetStore.writeCount)
            assertEquals(setsBeforeDraft, store.setCount)
            // Additional keystrokes inside the same thread trigger zero shortcut or widget writes.
            input.performTextInput(" one")
            input.performTextInput(" two")
            waitMainText("Draft one two")
            waitMainIdle { draftText("thread:$THREAD_A") == "Draft one two" }
            assertEquals(setsBeforeDraft, store.setCount)
            assertEquals(writesBeforeDraft + 1, widgetStore.writeCount)
        }
    }

    @Test
    fun rateLimitedDynamicShortcutRetriesOnForegroundResumeWithoutRetryingOnKeystrokes() {
        val shortcutStore = RecordingShortcutStore()
        val (_, widgetStore) = installHomeScreenStores(shortcuts = shortcutStore)
        val includeThreadB = AtomicBoolean(false)
        val holdResumeRead = AtomicBoolean(false)
        val resumeReadEntered = CompletableDeferred<Unit>()
        val allowResumeEvents = CompletableDeferred<Unit>()
        val service =
            workspaceChatService(
                threads = listOf(defaultThreadA()),
                delayedThread = defaultThreadB(),
                beforeEvents = {
                    if (holdResumeRead.get()) {
                        resumeReadEntered.signalAndAwait { allowResumeEvents.await() }
                    }
                },
                includeDelayedThread = { includeThreadB.get() },
            )
        app.chatServicesByWorkspace = mapOf("org-a" to service)
        completeOnExit(allowResumeEvents) {
            withManualDestroyController { controller, _ ->
                controller.setup()
                waitMainIdle {
                    val chats = controller.get().sessionModel().uiState.value.ready?.chats
                    chats?.uiState?.value?.listPhase == ChatReadPhase.Ready &&
                        shortcutStore.setCount == 1 &&
                        shortcutStore.threadIds() == listOf(THREAD_A) &&
                        widgetStore.threadIds() == listOf(THREAD_A)
                }

                // Rate-limit the update introducing chat B.
                shortcutStore.acceptSet = false
                includeThreadB.set(true)
                val ready = requireNotNull(controller.get().sessionModel().uiState.value.ready)
                ready.chats.refreshList()
                waitMainIdle {
                    ready.chats.uiState.value.listPhase == ChatReadPhase.Ready &&
                        shortcutStore.setCount >= 2 &&
                        widgetStore.threadIds() == listOf(THREAD_A, THREAD_B)
                }
                val setsAfterRateLimit = shortcutStore.setCount
                assertEquals(listOf(THREAD_A), shortcutStore.threadIds())
                val confirmedBeforeDraft = requireNotNull(ready.chats.uiState.value.confirmedAt)

                // Composer keystrokes update the widget draft flag without retrying shortcuts.
                val inputMatcher = hasTestTag("message_input") and isEnabled()
                awaitMainMatch(hasText("Thread A")).performClick()
                waitMainText("Answer A", substring = true)
                waitMainNode(inputMatcher)
                val writesBeforeDraft = widgetStore.writeCount
                node(inputMatcher).performClick().performTextInput("Draft")
                waitMainText("Draft")
                waitMainIdle { widgetStore.writeCount == writesBeforeDraft + 1 }
                assertEquals(setsAfterRateLimit, shortcutStore.setCount)
                assertEquals(listOf(THREAD_A), shortcutStore.threadIds())

                // Returning to the foreground retries while the next list refresh is still held.
                shortcutStore.acceptSet = true
                holdResumeRead.set(true)
                val writesBeforeResume = widgetStore.writeCount
                controller.pause()
                controller.resume()
                waitMainIdle {
                    resumeReadEntered.isCompleted &&
                        shortcutStore.setCount == setsAfterRateLimit + 1 &&
                        shortcutStore.threadIds() == listOf(THREAD_A, THREAD_B)
                }
                assertEquals(writesBeforeResume, widgetStore.writeCount)

                // Releasing the pending confirmation completes without duplicating shortcut writes.
                allowResumeEvents.complete(Unit)
                waitMainIdle {
                    requireNotNull(ready.chats.uiState.value.confirmedAt) > confirmedBeforeDraft
                }
                assertEquals(setsAfterRateLimit + 1, shortcutStore.setCount)
            }
        }
    }

    @Test
    fun privacyClearCompletesAfterActivityDestroyedMidSignOut() {
        val clearGate = SuspendGate()
        val clearCompleted = CountDownLatch(1)
        val (store, widgetStore) =
            installHomeScreenStores(
                widgets =
                    RecordingWidgetSnapshotStore(
                        onClear = { clearGate.hold() },
                        afterClear = { clearCompleted.countDown() },
                    ),
            )
        seedSingleWorkspace()
        withManualDestroyController { controller, destroy ->
            completeOnExit(clearGate.release) {
                controller.setup()
                waitMainIdle { store.setCount == 1 && widgetStore.writeCount == 1 }
                val model = controller.get().sessionModel()
                model.signOut(model.uiState.value.generation)
                waitMainIdle { clearGate.started.isCompleted }
                // Destroy Activity and SessionModel while widget clear is still suspended.
                destroy()

                clearGate.release.complete(Unit)
                assertTrue(clearCompleted.await(5, TimeUnit.SECONDS))
                assertAllTrue(store.clearCount >= 1, widgetStore.clearCount >= 1)
                assertTrue(store.latest.isEmpty())
                assertNull(widgetStore.latest)
            }
        }
    }

    @Test
    fun recreatedActivityWaitsForPriorSessionClearBeforePublishing() {
        val blockFirstClear = AtomicBoolean(true)
        val clearEntered = CountDownLatch(1)
        val allowClearFinish = CountDownLatch(1)
        val (store, widgetStore) =
            installHomeScreenStores(
                shortcuts =
                    RecordingShortcutStore {
                        if (blockFirstClear.compareAndSet(true, false)) {
                            clearEntered.countDown()
                            allowClearFinish.await(5, TimeUnit.SECONDS)
                        }
                    },
            )
        val membershipAccess =
            listOf(
                MembershipAccess("org-a", "org:member", emptyList()),
                MembershipAccess("org-b", "org:member", emptyList()),
            )
        val auth = configureTwoWorkspaces(membershipAccess, cachedBySession = true)
        seedTwoWorkspaces()
        withManualDestroyController { controller1, destroy1 ->
            releaseLatches(allowClearFinish) {
                controller1.setup()
                waitMainIdle {
                    store.setCount == 1 &&
                        widgetStore.writeCount == 1 &&
                        widgetStore.latest?.workspaceId == "org-a"
                }
                // Switching workspace starts SessionModel #1's clear on HomeScreenSync.
                auth.state.value =
                    testAuthenticationState("user-a", "session-a", "org-b")
                        .copy(membershipAccess = membershipAccess)
                waitMainIdle { clearEntered.count == 0L }
                // Destroy Activity #1 before its clear reaches widgetSnapshot.clear().
                destroy1()
                // Recreate Activity #2 in the same process; it must wait for SessionModel #1's
                // clear so the retired clear cannot wipe Activity #2's freshly published org-b
                // widget state.
                withMainController(onBeforeDestroy = { allowClearFinish.countDown() }) { second, _
                    ->
                    waitMainIdle {
                        val ready = second.sessionModel().uiState.value.ready
                        ready?.identity?.workspaceId == "org-b" &&
                            ready.chats.uiState.value.confirmedAt != null
                    }
                    assertEquals(1, widgetStore.writeCount)
                    assertEquals("org-a", widgetStore.latest?.workspaceId)
                    allowClearFinish.countDown()
                    waitMainIdle {
                        widgetStore.latest?.workspaceId == "org-b" &&
                            store.threadIds() == listOf(THREAD_B)
                    }
                    assertEquals(1, widgetStore.clearCount)
                    assertEquals(2, widgetStore.writeCount)
                    assertEquals(listOf(THREAD_B), widgetStore.threadIds())
                    assertEquals(1, store.clearCount)
                    assertEquals(listOf(THREAD_B), store.threadIds())
                }
            }
        }
    }

    @Test
    fun reboundSameWorkspaceRestartsShortcutAndWidgetSyncOnNewChatModel() {
        val (store, widgetStore) = installHomeScreenStores()
        seedSingleWorkspace()
        withMainController { activity, _ ->
            waitMainIdle {
                store.threadIds() == listOf(THREAD_A) && widgetStore.threadIds() == listOf(THREAD_A)
            }
            val model = activity.sessionModel()
            val initialReady = requireNotNull(model.uiState.value.ready)
            // Rebind the exact same WorkspaceIdentity with a new ChatListModel via retry().
            seedSingleWorkspace(listOf(defaultThreadA(), defaultThreadB()))
            model.retry(model.uiState.value.generation)
            waitMainIdle {
                val rebound = model.uiState.value.ready
                rebound != null &&
                    rebound.chats !== initialReady.chats &&
                    store.threadIds() == listOf(THREAD_A, THREAD_B) &&
                    widgetStore.threadIds() == listOf(THREAD_A, THREAD_B)
            }
            val reboundReady = requireNotNull(model.uiState.value.ready)
            assertEquals(initialReady.identity, reboundReady.identity)
            assertTrue(reboundReady.chats !== initialReady.chats)
            assertEquals(0, store.clearCount)
            assertEquals(0, widgetStore.clearCount)
        }
    }

    @Test
    fun crossInboxEntriesClearStalePendingSharesAndCancelPendingWorkspaceSwitch() {
        // ShareEntryActivity clears stale pending notification taps and app entries on submit.
        app.notificationTaps.submit(
            NotificationDestination(
                userId = "user-a",
                workspaceId = "org-b",
                threadId = THREAD_B,
                runId = RUN_B,
                notificationId = "stale-notif",
            ),
        )
        val request = AppEntryRequest(action = AppEntryAction.OpenChat("user-a", "org-b", THREAD_B))
        app.appEntries.submit(request)
        val shareIntent =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "From share sheet")
            }
        Robolectric.buildActivity(ShareEntryActivity::class.java, shareIntent).create().destroy()
        assertAllNull(app.notificationTaps.pending.value, app.appEntries.pending.value)
        assertEquals("From share sheet", app.incomingShares.pending.value.single().text)
        app.incomingShares.clear()

        val switchGate = SuspendGate()
        configureTwoWorkspaces { _, _ -> switchGate.hold() }
        seedTwoWorkspaces()
        completeOnExit(switchGate.release) {
            withMainController { activity, sendNewIntent ->
                waitMainIdle { activity.readyWorkspaceId() == "org-a" }
                // Start a cross-workspace OpenChat switch and supersede it with an incoming share.
                sendNewIntent(openChatIntent(THREAD_B, workspaceId = "org-b"))
                waitMainIdle { switchGate.started.isCompleted }
                app.incomingShares.submit(IncomingShare(text = "Share cancels switch"))
                waitMainText("Share cancels switch")
                assertNull(app.appEntries.pending.value)
                assertEquals("org-a", activity.readyWorkspaceId())
                // Incoming notification tap or app entry clears any pending incoming shares.
                app.incomingShares.submit(IncomingShare(text = "Stale share before app entry"))
                app.incomingShares.submit(IncomingShare(text = "Second stale share before entry"))
                assertEquals(2, app.incomingShares.pending.value.size)
                sendNewIntent(entryIntent(AppEntryAction.Search))
                assertTrue(app.incomingShares.pending.value.isEmpty())
                waitMainTag("chat_search_query")
                app.incomingShares.submit(IncomingShare(text = "Stale share before notification"))
                app.incomingShares.submit(IncomingShare(text = "Second stale share before notif"))
                assertEquals(2, app.incomingShares.pending.value.size)
                val notificationIntent =
                    Intent(app, MainActivity::class.java).apply {
                        putExtra(PushNotificationRenderer.EXTRA_USER_ID, "user-a")
                        putExtra(PushNotificationRenderer.EXTRA_WORKSPACE_ID, "org-a")
                        putExtra(PushNotificationRenderer.EXTRA_THREAD_ID, THREAD_A)
                        putExtra(PushNotificationRenderer.EXTRA_RUN_ID, RUN_A)
                        putExtra(PushNotificationRenderer.EXTRA_NOTIFICATION_ID, "notif-a")
                    }
                sendNewIntent(notificationIntent)
                assertTrue(app.incomingShares.pending.value.isEmpty())
                waitMainText("Answer A", substring = true)
            }
        }
    }

    @Test
    fun openChatDeepLinkDismissesNonRouteSheetOpenedDuringThreadResolution() {
        val resolveGate = SuspendGate()
        val openChatSent = AtomicBoolean(false)
        seedSingleWorkspace(listOf(defaultThreadA(), defaultThreadB())) { delegate ->
            object : TestChatBackend by delegate {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    if (since == null) {
                        val firstOnly = delegate.chatEvents(null)
                        return ChatEvents(events = firstOnly.events.take(1), hasMore = false)
                    }
                    if (!openChatSent.get()) return ChatEvents(emptyList(), hasMore = false)
                    resolveGate.hold()
                    return delegate.chatEvents(since)
                }
            }
        }
        completeOnExit(resolveGate.release) {
            withMainController { activity, sendNewIntent ->
                waitMainText("Thread A")
                openChatSent.set(true)
                sendNewIntent(openChatIntent(THREAD_B))
                waitMainIdle { resolveGate.started.isCompleted }
                // Open a non-route dialog (Rename chat) while resolveThread is suspended.
                text("Thread A").performSemanticsAction(SemanticsActions.OnLongClick)
                waitMainText("Manage chat")
                text("Manage chat").clickAndExpect { waitMainText("Rename") }
                text("Rename").clickAndExpect { waitMainText("Save") }
                assertNotNull(activity.sessionModel().uiState.value.ready?.namePresentation?.editor)

                resolveGate.release.signalAndAwait { waitMainText("Answer B", substring = true) }
                assertMissing("Save")
                assertNull(activity.sessionModel().uiState.value.ready?.namePresentation?.editor)
                assertNull(app.appEntries.pending.value)
            }
        }
    }

    private class RecordingWidgetSnapshotStore(
        initial: StatusChatsWidgetSnapshot? = null,
        var onClear: (suspend () -> Unit)? = null,
        var afterClear: (() -> Unit)? = null,
    ) : WidgetSnapshotStore {
        @Volatile var latest: StatusChatsWidgetSnapshot? = initial
        @Volatile var writeCount: Int = 0
        @Volatile var clearCount: Int = 0
        override val hasCachedValue: Boolean = true

        fun threadIds(): List<String> = latest?.chats?.map { it.threadId }.orEmpty()

        override fun peekCached(): StatusChatsWidgetSnapshot? = latest

        override suspend fun read(): StatusChatsWidgetSnapshot? = latest

        override suspend fun write(snapshot: StatusChatsWidgetSnapshot): Boolean {
            latest = snapshot
            writeCount++
            return true
        }

        override suspend fun clear(): Boolean {
            onClear?.invoke()
            latest = null
            clearCount++
            afterClear?.invoke()
            return true
        }
    }

    private class RecordingShortcutStore(
        initial: List<DynamicChatShortcut> = emptyList(),
        var onClear: (() -> Unit)? = null,
    ) : DynamicShortcutStore {
        @Volatile var latest: List<DynamicChatShortcut> = initial
        @Volatile var setCount: Int = 0
        @Volatile var clearCount: Int = 0
        @Volatile var acceptSet: Boolean = true

        fun threadIds(): List<String> = latest.map { it.threadId }

        override fun setDynamicShortcuts(entries: List<DynamicChatShortcut>): Boolean {
            setCount++
            if (!acceptSet) return false
            latest = entries
            return true
        }

        override fun clear(): Boolean {
            onClear?.invoke()
            latest = emptyList()
            clearCount++
            return true
        }

        override fun clearIfMismatch(userId: String, workspaceId: String): Boolean {
            if (latest.isEmpty()) return false
            val mismatched = latest.any { it.userId != userId || it.workspaceId != workspaceId }
            if (!mismatched) return false
            return clear()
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
