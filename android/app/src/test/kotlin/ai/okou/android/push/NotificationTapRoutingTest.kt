package ai.okou.android.push

import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.TestAuthentication
import ai.okou.android.TestChatBackend
import ai.okou.android.TestChatService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.MembershipAccess
import ai.okou.android.auth.NativeSession
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.auth.awaitClerkWorkspaceSelection
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPage
import ai.okou.android.chatEventWire
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.historyEventWire
import ai.okou.android.openChatListSettings
import ai.okou.android.testAuthenticationState
import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

open class NotificationTapTestApplication : TestOkouApplication() {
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

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w411dp-h731dp-notnight",
    application = NotificationTapTestApplication::class,
)
class NotificationTapRoutingTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val app: NotificationTapTestApplication
        get() = ApplicationProvider.getApplicationContext()

    private data class ThreadSpec(
        val threadId: String,
        val title: String,
        val runId: String,
        val replyText: String,
    )

    @After
    fun resetFixture() {
        app.notificationTaps.clear()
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

    private fun twoWorkspaces(): List<WorkspaceMembership> =
        listOf(
            WorkspaceMembership("org-a", "Workspace A", "org:member"),
            WorkspaceMembership("org-b", "Workspace B", "org:member"),
        )

    private fun notificationTapIntent(
        userId: String = "user-a",
        workspaceId: String = "org-a",
        threadId: String = THREAD_A,
        runId: String = RUN_A,
        notificationId: String = "$runId:completed",
    ): Intent =
        Intent(app, MainActivity::class.java).apply {
            flags =
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(PushNotificationRenderer.EXTRA_USER_ID, userId)
            putExtra(PushNotificationRenderer.EXTRA_WORKSPACE_ID, workspaceId)
            putExtra(PushNotificationRenderer.EXTRA_THREAD_ID, threadId)
            putExtra(PushNotificationRenderer.EXTRA_RUN_ID, runId)
            putExtra(PushNotificationRenderer.EXTRA_NOTIFICATION_ID, notificationId)
        }

    private fun awaitPendingCleared() = waitUntilIdle { app.notificationTaps.pending.value == null }

    private fun setWorkspaceService(service: TestChatBackend) {
        app.chatServicesByWorkspace = mapOf("org-a" to service)
    }

    private fun singleThreadService(
        replyText: String,
        title: String = "Thread A",
        threadId: String = THREAD_A,
        runId: String = RUN_A,
        beforeHistory: suspend () -> Unit = {},
    ): TestChatBackend =
        workspaceChatService(
            listOf(ThreadSpec(threadId, title, runId, replyText)),
            beforeHistory = beforeHistory,
        )

    private fun openConnectorsTab() {
        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("search_type_Connectors").performScrollTo().performClick()
    }

    private fun pushPayload(
        workspaceId: String,
        threadId: String,
        runId: String,
        body: String,
    ) =
        AndroidPushPayload(
            version = 1,
            userId = "user-a",
            workspaceId = workspaceId,
            threadId = threadId,
            runId = runId,
            status = AndroidPushRunStatus.Completed,
            notificationId = "$runId:completed",
            title = "Okou",
            body = body,
        )

    private fun withDelayedCatchup(
        title: String,
        replyText: String,
        block:
            (
                ActivityScenario<MainActivity>,
                CompletableDeferred<Unit>,
                CompletableDeferred<Unit>,
            ) -> Unit,
    ) {
        val catchupStarted = CompletableDeferred<Unit>()
        val allowCatchup = CompletableDeferred<Unit>()
        setWorkspaceService(
            workspaceChatService(
                threads = emptyList(),
                delayedThread = ThreadSpec(THREAD_A, title, RUN_A, replyText),
            ) { read ->
                if (read >= 2) {
                    catchupStarted.complete(Unit)
                    allowCatchup.await()
                }
            },
        )
        ActivityScenario.launch<MainActivity>(notificationTapIntent()).use { scenario ->
            try {
                block(scenario, catchupStarted, allowCatchup)
            } finally {
                allowCatchup.complete(Unit)
            }
        }
    }

    private fun withGatedOrgCMembership(
        otherWorkspace: Pair<String, TestChatBackend>,
        block:
            (
                MainActivity,
                () -> Unit,
                TestAuthentication,
                CompletableDeferred<Unit>,
            ) -> Unit,
    ) {
        val auth = app.authentication as TestAuthentication
        val membershipsEntered = CompletableDeferred<Unit>()
        val releaseMemberships = CompletableDeferred<Unit>()
        auth.available = twoWorkspaces()
        val extraMemberships =
            auth.available + WorkspaceMembership("org-c", "Workspace C", "org:member")
        app.chatServicesByWorkspace =
            mapOf("org-a" to singleThreadService("Reply A"), otherWorkspace)
        withMainController(onBeforeDestroy = { releaseMemberships.complete(Unit) }) {
            activity,
            sendNewIntent ->
            val triggerGate = {
                auth.membershipsAction = {
                    membershipsEntered.complete(Unit)
                    releaseMemberships.await()
                    extraMemberships
                }
                sendNewIntent(
                    notificationTapIntent(
                        workspaceId = "org-c",
                        threadId = THREAD_B,
                        runId = RUN_B,
                    ),
                )
                waitUntilIdle { membershipsEntered.isCompleted }
            }
            block(activity, triggerGate, auth, releaseMemberships)
        }
    }

    private abstract class BaseNotificationChatService : TestChatService() {
        override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

        override suspend fun markRead(threadId: String, throughEventId: String?): ReadState =
            ReadState("2026-11-13T01:00:00Z")

        override suspend fun historySnapshot(threadId: String): HistorySnapshot =
            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

        protected fun decodeReplyEvent(
            id: String,
            seq: Long,
            thread: String,
            run: String,
            replyText: String,
        ): HistoryEvent =
            HistoryEvent.decode(
                historyEventWire(
                    id = id,
                    seq = seq,
                    thread = thread,
                    run = run,
                    payload = """{"content":"$replyText"}""",
                ),
            )

        protected fun singleReplyPage(
            id: String,
            seq: Long,
            thread: String,
            run: String,
            replyText: String,
        ): HistoryPage =
            HistoryPage(
                listOf(decodeReplyEvent(id, seq, thread, run, replyText)),
                HistoryCursor(id, seq),
                false,
            )

        protected fun createdEvent(
            seq: Long,
            thread: String,
            title: String,
            id: String = "10000000-0000-4000-8000-00000000000$seq",
        ): String =
            chatEventWire(id = id, seq = seq, thread = thread, kind = "created", title = title)

        protected fun singleThreadEvents(since: Long?, title: String = "Thread A"): ChatEvents =
            decodeChatEvents(
                if ((since ?: 0L) < 1L) listOf(createdEvent(1L, THREAD_A, title)) else emptyList(),
            )

        protected fun decodeChatEvents(rawEvents: List<String>): ChatEvents =
            Json.decodeFromString("""{"events":[${rawEvents.joinToString(",")}],"hasMore":false}""")
    }

    private fun workspaceChatService(
        threads: List<ThreadSpec>,
        delayedThread: ThreadSpec? = null,
        beforeHistory: suspend () -> Unit = {},
        beforeEvents: suspend (Int) -> Unit = {},
    ): TestChatBackend {
        var eventReadCount = 0
        val replies =
            (threads + listOfNotNull(delayedThread)).associate { spec ->
                spec.threadId to (spec.runId to spec.replyText)
            }
        return object : BaseNotificationChatService() {
            override suspend fun chatEvents(since: Long?): ChatEvents {
                eventReadCount++
                beforeEvents(eventReadCount)
                val floor = since ?: 0L
                val rawEvents = buildList {
                    threads.forEachIndexed { index, spec ->
                        val seq = (index + 1).toLong()
                        if (seq > floor) add(createdEvent(seq, spec.threadId, spec.title))
                    }
                    val added = delayedThread?.takeIf { eventReadCount >= 2 }
                    val delayedSeq = (threads.size + 1).toLong()
                    if (added != null && delayedSeq > floor) {
                        add(
                            createdEvent(
                                delayedSeq,
                                added.threadId,
                                added.title,
                                "77777777-7777-4777-8777-777777777777",
                            ),
                        )
                    }
                }
                return decodeChatEvents(rawEvents)
            }

            override suspend fun historyRows(
                threadId: String,
                cursor: HistoryCursor,
            ): HistoryPage {
                beforeHistory()
                val (runId, replyText) =
                    replies[threadId] ?: return HistoryPage(emptyList(), cursor, false)
                if (cursor.seqId >= 10L) return HistoryPage(emptyList(), cursor, false)
                return singleReplyPage(
                    "88888888-8888-4888-8888-888888888888",
                    10L,
                    threadId,
                    runId,
                    replyText,
                )
            }
        }
    }

    @Test
    fun rendererAttachesDistinctTapExtrasAndExtractionRejectsHistoryReplayAndMalformedExtras() =
        runTest {
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val nm = app.getSystemService(NotificationManager::class.java)
            shadowOf(nm).setNotificationsEnabled(true)

            val payload1 = pushPayload("org-a", THREAD_A, RUN_A, "Run A finished")
            val payload2 = pushPayload("org-b", THREAD_B, RUN_B, "Run B finished")
            assertEquals(payload1.notificationId.hashCode(), payload2.notificationId.hashCode())
            assertEquals(NotificationPostResult.Posted, app.notificationTray.post(payload1))
            assertEquals(NotificationPostResult.Posted, app.notificationTray.post(payload2))

            fun savedIntent(notificationId: String) =
                shadowOf(
                        shadowOf(nm)
                            .getNotification(
                                notificationTag("user-a", notificationId),
                                PushNotificationRenderer.NOTIFICATION_ID_CHAT_RUN,
                            )
                            .contentIntent,
                    )
                    .savedIntent

            val intent1 = savedIntent(payload1.notificationId)
            val intent2 = savedIntent(payload2.notificationId)
            val dest1 = extractNotificationDestination(intent1)
            val dest2 = extractNotificationDestination(intent2)
            assertNotNull(dest1)
            assertNotNull(dest2)
            assertEquals(THREAD_A, dest1?.threadId)
            assertEquals(RUN_A, dest1?.runId)
            assertEquals("org-b", dest2?.workspaceId)
            assertEquals(THREAD_B, dest2?.threadId)

            // Recents relaunch flag must be rejected.
            assertNull(
                extractNotificationDestination(
                    Intent(intent1).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY),
                ),
            )
            // Non-UUID threadId or runId and oversized untrusted userId/workspaceId must be
            // rejected.
            listOf(
                    PushNotificationRenderer.EXTRA_THREAD_ID to "not-a-uuid",
                    PushNotificationRenderer.EXTRA_USER_ID to "u".repeat(513),
                    PushNotificationRenderer.EXTRA_WORKSPACE_ID to "w".repeat(513),
                )
                .forEach { (key, value) ->
                    assertNull(
                        extractNotificationDestination(Intent(intent1).putExtra(key, value)),
                    )
                }

            // Clearing extras strips all notification keys.
            clearNotificationDestinationExtras(intent1)
            assertNull(extractNotificationDestination(intent1))
        }

    @Test
    fun coldStartNotificationTapOpensTargetChatBackReturnsToListAndRecreateDoesNotReplay() {
        withDelayedCatchup("Target Thread A", "Completed answer A") {
            scenario,
            catchupStarted,
            allowCatchup ->
            waitUntilIdle { catchupStarted.isCompleted }
            scenario.recreate()
            allowCatchup.complete(Unit)
            waitForText("Completed answer A", substring = true)
            assertNull(app.notificationTaps.pending.value)
            scenario.onActivity { activity ->
                assertNull(extractNotificationDestination(activity.intent))
            }

            // Back from notification-opened chat returns to workspace list.
            compose.onNodeWithContentDescription("Back").performClick()
            waitForText("New Message")

            // Configuration change (recreate) must not replay the consumed launch tap and must
            // pass Debug SavedStatePolicy verification.
            scenario.recreate()
            waitForText("New Message")
            compose.onNodeWithText("Completed answer A", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun warmTapFromSettingsSwitchesWorkspaceDuringFastPathAndResolvesNewlyCreatedThread() {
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
        auth.available = twoWorkspaces()
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to singleThreadService("Answer in A"),
                "org-b" to
                    workspaceChatService(
                        threads = emptyList(),
                        delayedThread =
                            ThreadSpec(THREAD_B, "New Thread B", RUN_B, "Fresh reply in B"),
                    ),
            )

        withMainController { activity, sendNewIntent ->
            waitForNode(hasContentDescription("Settings"))
            compose.openChatListSettings()
            compose.onNodeWithText("Appearance").performScrollTo().assertIsDisplayed()

            // Deliver warm onNewIntent targeting org-b and newly created THREAD_B.
            sendNewIntent(
                notificationTapIntent(workspaceId = "org-b", threadId = THREAD_B, runId = RUN_B),
            )

            waitUntilIdle { sdkWorkspace.value == "org-b" }
            // The SDK switched before the app's combined authentication flow published it.
            assertNotNull(app.notificationTaps.pending.value)
            val previous = auth.state.value
            auth.state.value =
                previous.copy(session = checkNotNull(previous.session).copy(workspaceId = "org-b"))
            waitForText("Fresh reply in B", substring = true)
            compose.onNodeWithText("Appearance").assertDoesNotExist()
            waitUntilIdle { readyWorkspaceId(activity) == "org-b" }
        }
    }

    @Test
    fun missingThreadTapShowsUnavailableFeedbackOnWorkspaceList() {
        setWorkspaceService(singleThreadService("Existing reply", title = "Existing Thread"))
        val missingMessage = app.getString(UiR.string.history_missing)
        ActivityScenario.launch<MainActivity>(
                notificationTapIntent(threadId = THREAD_MISSING, runId = RUN_B),
            )
            .use {
                waitForText(missingMessage, substring = true)
                compose.onNodeWithText("New Message").assertIsDisplayed()
                assertNull(app.notificationTaps.pending.value)
            }
    }

    @Test
    fun mismatchedUserUnauthorizedWorkspaceAndColdStartAuthRestorationFailClosedOrResume() {
        val auth = app.authentication as TestAuthentication
        auth.state.value = AuthenticationState(initialized = false)
        setWorkspaceService(singleThreadService("Restored reply A"))

        // Cold-start tap submitted before auth initializes must survive until auth restores user-a.
        withMainController(notificationTapIntent()) { activity, sendNewIntent ->
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(app.notificationTaps.pending.value)

            auth.state.value = testAuthenticationState("user-a", "session-a", "org-a")
            waitForText("Restored reply A", substring = true)

            // Mismatched userId tap must be dropped without leaving the workspace.
            sendNewIntent(
                notificationTapIntent(
                    userId = "user-other",
                    workspaceId = "org-b",
                    threadId = THREAD_B,
                    runId = RUN_B,
                ),
            )
            awaitPendingCleared()
            val switchFailure = app.getString(R.string.auth_switch_workspace_failed)
            compose.onNodeWithText(switchFailure).assertDoesNotExist()
            assertEquals("org-a", readyWorkspaceId(activity))

            // An unavailable membership reports why the tap stayed in its original workspace.
            sendNewIntent(
                notificationTapIntent(
                    workspaceId = "org-unauthorized",
                    threadId = THREAD_B,
                    runId = RUN_B,
                ),
            )
            waitForText(switchFailure)
            assertNull(app.notificationTaps.pending.value)
            assertEquals("org-a", readyWorkspaceId(activity))

            // Non-sticking selectWorkspace drops the tap instead of looping.
            var selectAttempts = 0
            auth.selectAction = { _, _ -> selectAttempts++ }
            sendNewIntent(
                notificationTapIntent(workspaceId = "org-b", threadId = THREAD_B, runId = RUN_B),
            )
            awaitPendingCleared()
            assertEquals(1, selectAttempts)
            assertEquals("org-a", readyWorkspaceId(activity))
        }
    }

    @Test
    fun notificationThreadReadFailureShowsLoadFailureOnTheInbox() {
        setWorkspaceService(
            object : TestChatService() {
                override suspend fun chatEvents(since: Long?): ChatEvents =
                    throw ApiFailure.Network(IOException("offline"))
            },
        )
        val missingMessage = app.getString(UiR.string.history_missing)
        val readFailure = app.getString(R.string.history_failed)
        ActivityScenario.launch<MainActivity>(
                notificationTapIntent(threadId = THREAD_MISSING, runId = RUN_B),
            )
            .use {
                waitForText(readFailure)
                assertNull(app.notificationTaps.pending.value)
                compose.onNodeWithText(missingMessage, substring = true).assertDoesNotExist()
            }
    }

    @Test
    fun notificationRunMissWaitsForConfirmedHistoryAndKeepsTheConversationOpen() {
        val holdHistory = CompletableDeferred<Unit>()
        val historyEntered = CompletableDeferred<Unit>()
        val releaseHistory = CompletableDeferred<Unit>()
        setWorkspaceService(
            singleThreadService("Known reply") {
                if (holdHistory.isCompleted) {
                    historyEntered.complete(Unit)
                    releaseHistory.await()
                }
            },
        )
        val missingRun = app.getString(R.string.chat_search_message_unavailable)
        withMainController(
            notificationTapIntent(),
            onBeforeDestroy = { releaseHistory.complete(Unit) },
        ) { _, sendNewIntent ->
            waitForText("Known reply", substring = true)

            holdHistory.complete(Unit)
            sendNewIntent(notificationTapIntent(runId = RUN_B))
            waitUntilIdle { historyEntered.isCompleted }
            compose.onNodeWithText("Known reply", substring = true).assertIsDisplayed()
            compose.onNodeWithText(missingRun).assertDoesNotExist()

            releaseHistory.complete(Unit)
            waitForText(missingRun)
            compose.onNodeWithText("Known reply", substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun sameThreadNotificationTapWaitsForFollowUpHistoryReadBeforeReportingMissingRun() {
        val firstReadEntered = CompletableDeferred<Unit>()
        val releaseFirstRead = CompletableDeferred<Unit>()
        val secondReadEntered = CompletableDeferred<Unit>()
        val releaseSecondRead = CompletableDeferred<Unit>()
        var historyCalls = 0
        setWorkspaceService(
            object : BaseNotificationChatService() {
                override suspend fun chatEvents(since: Long?) = singleThreadEvents(since)

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage =
                    when (++historyCalls) {
                        1 -> {
                            firstReadEntered.complete(Unit)
                            releaseFirstRead.await()
                            singleReplyPage(
                                "88888888-8888-4888-8888-888888888881",
                                10L,
                                threadId,
                                RUN_A,
                                "First reply",
                            )
                        }
                        // Confirm the cold read tail so the first read finishes before the
                        // queued follow-up refresh starts.
                        2 -> HistoryPage(emptyList(), cursor, false)
                        3 -> {
                            secondReadEntered.complete(Unit)
                            releaseSecondRead.await()
                            singleReplyPage(
                                "88888888-8888-4888-8888-888888888882",
                                20L,
                                threadId,
                                RUN_B,
                                "Second reply",
                            )
                        }
                        else -> HistoryPage(emptyList(), cursor, false)
                    }
            },
        )
        val missingRun = app.getString(R.string.chat_search_message_unavailable)
        withMainController(
            notificationTapIntent(),
            onBeforeDestroy = {
                releaseFirstRead.complete(Unit)
                releaseSecondRead.complete(Unit)
            },
        ) { _, sendNewIntent ->
            waitUntilIdle { firstReadEntered.isCompleted }

            sendNewIntent(notificationTapIntent(runId = RUN_B))
            awaitPendingCleared()

            releaseFirstRead.complete(Unit)
            waitUntilIdle {
                secondReadEntered.isCompleted &&
                    compose
                        .onAllNodes(hasText("First reply", substring = true))
                        .fetchSemanticsNodes()
                        .isNotEmpty()
            }
            compose.onNodeWithText(missingRun).assertDoesNotExist()

            releaseSecondRead.complete(Unit)
            waitForText("Second reply", substring = true)
            compose.onNodeWithText(missingRun).assertDoesNotExist()
        }
    }

    @Test
    fun notificationSwitchFailureIsVisibleOnTheInitialWorkspacePicker() {
        val auth = app.authentication as TestAuthentication
        auth.state.value =
            AuthenticationState(
                initialized = true,
                session =
                    NativeSession(
                        "user-a",
                        "session-a",
                        workspaceId = null,
                        active = true,
                        choosingWorkspace = true,
                    ),
            )
        auth.selectAction = { _, _ -> throw ApiFailure.Network(IOException("offline")) }
        val switchFailure = app.getString(R.string.auth_switch_workspace_failed)
        ActivityScenario.launch<MainActivity>(notificationTapIntent(workspaceId = "org-b")).use {
            waitForText(switchFailure)
            compose.onNodeWithText("Workspace A").assertIsDisplayed()
            assertNull(app.notificationTaps.pending.value)
        }
    }

    @Test
    fun manualWorkspaceSelectionCancelsInFlightNotificationWorkspaceSwitch() {
        withGatedOrgCMembership(
            "org-b" to singleThreadService("Reply B", "Thread B", THREAD_B, RUN_B),
        ) { activity, sendGatedOrgCTap, auth, releaseMemberships ->
            val model = sessionModel(activity)
            waitUntilIdle { readyWorkspaceId(activity) == "org-a" }

            // Gate the live membership lookup triggered by a tap for newly joined org-c.
            sendGatedOrgCTap()

            // User explicitly chooses org-b before org-c lookup resolves; manual choice must
            // win.
            auth.membershipsAction = { auth.available }
            model.chooseWorkspace("org-b", model.uiState.value.generation)
            releaseMemberships.complete(Unit)

            waitUntilIdle { readyWorkspaceId(activity) == "org-b" }
            assertNull(app.notificationTaps.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
        }
    }

    @Test
    fun sameThreadWarmTapDismissesOpenConversationActionsMenuAndRefreshesNewRun() {
        var secondRunReady = false
        setWorkspaceService(
            object : BaseNotificationChatService() {
                override suspend fun chatEvents(since: Long?) = singleThreadEvents(since)

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage {
                    val events = buildList {
                        if (cursor.seqId < 10L) {
                            add(
                                decodeReplyEvent(
                                    "88888888-8888-4888-8888-888888888888",
                                    10L,
                                    THREAD_A,
                                    RUN_A,
                                    "Open reply A",
                                ),
                            )
                        }
                        if (secondRunReady && cursor.seqId < 20L) {
                            add(
                                decodeReplyEvent(
                                    "99999999-9999-4999-8999-999999999999",
                                    20L,
                                    THREAD_A,
                                    RUN_B,
                                    "Fresh run B reply",
                                ),
                            )
                        }
                    }
                    val nextCursor =
                        events.lastOrNull()?.let { HistoryCursor(it.id, it.seqId) } ?: cursor
                    return HistoryPage(events, nextCursor, false)
                }
            },
        )
        withMainController(notificationTapIntent()) { _, sendNewIntent ->
            waitForText("Open reply A", substring = true)
            val renameLabel = app.getString(R.string.chat_rename_confirm)
            compose.onNodeWithContentDescription("Chat actions").performClick()
            val manageLabel = app.getString(R.string.chat_manage)
            waitForText(manageLabel)
            compose.onNodeWithText(manageLabel).performClick()
            waitForText(renameLabel)
            compose.onNodeWithText(renameLabel).assertIsDisplayed()

            secondRunReady = true
            sendNewIntent(notificationTapIntent(runId = RUN_B))
            awaitPendingCleared()
            waitUntilIdle {
                compose.onAllNodes(hasText(renameLabel)).fetchSemanticsNodes().isEmpty()
            }
            waitForText("Fresh run B reply", substring = true)
        }
    }

    @Test
    fun userNavigationInCurrentWorkspacePreservesAnInFlightTapToAnotherWorkspace() {
        withGatedOrgCMembership(
            "org-c" to singleThreadService("Reply C", "Thread C", THREAD_B, RUN_B),
        ) { activity, sendGatedOrgCTap, _, releaseMemberships ->
            waitUntilIdle {
                readyWorkspaceId(activity) == "org-a" &&
                    compose
                        .onAllNodes(hasTestTag("workspace_search_entry"))
                        .fetchSemanticsNodes()
                        .isNotEmpty()
            }
            sendGatedOrgCTap()

            // User opens Connectors in org-a while org-c membership verification is still
            // pending.
            openConnectorsTab()
            compose.onNodeWithTag("search_type_Connectors").assertIsSelected()
            assertEquals("org-c", app.notificationTaps.pending.value?.workspaceId)

            releaseMemberships.complete(Unit)
            waitForText("Reply C", substring = true)
            assertEquals("org-c", readyWorkspaceId(activity))
            assertNull(app.notificationTaps.pending.value)
        }
    }

    @Test
    fun openingConnectorsAndRecreatingDuringCatchUpCancelsTapAndKeepsConnectorsOpen() {
        withDelayedCatchup("Delayed Thread A", "Should not hijack") {
            scenario,
            catchupStarted,
            allowCatchup ->
            waitUntilIdle { catchupStarted.isCompleted }
            waitForNode(hasTestTag("workspace_search_entry"))
            openConnectorsTab()
            awaitPendingCleared()

            scenario.recreate()
            allowCatchup.complete(Unit)
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()

            // Connectors stays open across recreation and is not hijacked by the cancelled tap.
            compose.onNodeWithTag("search_type_Connectors").assertIsSelected()
            compose.onNodeWithText("Should not hijack", substring = true).assertDoesNotExist()
            assertNull(app.notificationTaps.pending.value)
        }
    }

    @Test
    fun notificationTapFromRemotelyDeletedOpenChatStillRoutesToTargetThread() {
        var deleteThreadA = false
        var eventReadCount = 0
        setWorkspaceService(
            object : BaseNotificationChatService() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    eventReadCount++
                    val floor = since ?: 0L
                    val raw = buildList {
                        if (1L > floor) add(createdEvent(1L, THREAD_A, "Soon Deleted A"))
                        if (deleteThreadA) {
                            if (2L > floor) {
                                add(
                                    chatEventWire(
                                        id = "10000000-0000-4000-8000-000000000002",
                                        seq = 2L,
                                        thread = THREAD_A,
                                        kind = "deleted",
                                    ),
                                )
                            }
                            if (3L > floor) add(createdEvent(3L, THREAD_B, "Arrived Thread B"))
                        }
                    }
                    return decodeChatEvents(raw)
                }

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage {
                    if (cursor.seqId >= 10L) return HistoryPage(emptyList(), cursor, false)
                    val (runId, text) =
                        when (threadId) {
                            THREAD_A -> RUN_A to "Old reply in A"
                            THREAD_B -> RUN_B to "New reply in B"
                            else -> return HistoryPage(emptyList(), cursor, false)
                        }
                    return singleReplyPage(
                        "88888888-8888-4888-8888-888888888888",
                        10L,
                        threadId,
                        runId,
                        text,
                    )
                }
            },
        )
        val missingMessage = app.getString(UiR.string.history_missing)
        withMainController(notificationTapIntent()) { _, sendNewIntent ->
            waitForText("Old reply in A", substring = true)

            // While viewing THREAD_A, THREAD_A is deleted remotely and a notification for THREAD_B
            // is tapped. Catch-up must still route into THREAD_B without false missing feedback.
            deleteThreadA = true
            sendNewIntent(notificationTapIntent(threadId = THREAD_B, runId = RUN_B))
            waitUntilIdle { eventReadCount >= 2 && app.notificationTaps.pending.value == null }
            waitForText("New reply in B", substring = true)
            compose.onNodeWithText(missingMessage, substring = true).assertDoesNotExist()
        }
    }

    private companion object {
        const val THREAD_A = "11111111-1111-4111-8111-111111111111"
        const val THREAD_B = "22222222-2222-4222-8222-222222222222"
        const val THREAD_MISSING = "33333333-3333-4333-8333-333333333333"
        // Different canonical run IDs can produce the same 32-bit PendingIntent request code.
        const val RUN_A = "bb2ced3f-0db7-4a95-be5f-24a3155878da"
        const val RUN_B = "5e4346e0-942d-4c49-9a9d-7051fad14340"
    }
}
