package ai.okou.android.push

import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.TestAuthentication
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
import ai.okou.android.chat.ChatListService
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPage
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import ai.okou.android.testAuthenticationState
import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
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
    application = NotificationTapTestApplication::class,
)
class NotificationTapRoutingTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val app: NotificationTapTestApplication
        get() = ApplicationProvider.getApplicationContext()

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

    private fun workspaceChatService(
        threads: List<Triple<String, String, Pair<String, String>>>,
        delayedThread: Triple<String, String, Pair<String, String>>? = null,
        beforeHistory: suspend () -> Unit = {},
        beforeEvents: suspend (Int) -> Unit = {},
    ): ChatListService {
        var eventReadCount = 0
        val replies =
            (threads + listOfNotNull(delayedThread)).associate { (threadId, _, runPair) ->
                threadId to runPair
            }
        return object : TestChatService() {
            override suspend fun chatEvents(since: Long?): ChatEvents {
                eventReadCount++
                beforeEvents(eventReadCount)
                val floor = since ?: 0L
                val rawEvents = buildList {
                    threads.forEachIndexed { index, (id, title, _) ->
                        val seq = (index + 1).toLong()
                        if (seq > floor) {
                            add(
                                chatEventWire(
                                    id = "10000000-0000-4000-8000-00000000000${index + 1}",
                                    seq = seq,
                                    thread = id,
                                    kind = "created",
                                    title = title,
                                ),
                            )
                        }
                    }
                    val added = delayedThread?.takeIf { eventReadCount >= 2 }
                    val delayedSeq = (threads.size + 1).toLong()
                    if (added != null && delayedSeq > floor) {
                        add(
                            chatEventWire(
                                id = "77777777-7777-4777-8777-777777777777",
                                seq = delayedSeq,
                                thread = added.first,
                                kind = "created",
                                title = added.second,
                            ),
                        )
                    }
                }
                return Json.decodeFromString(
                    """{"events":[${rawEvents.joinToString(",")}],"hasMore":false}""",
                )
            }

            override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

            override suspend fun markRead(threadId: String, throughEventId: String?): ReadState =
                ReadState("2026-11-13T01:00:00Z")

            override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

            override suspend fun historyRows(
                threadId: String,
                cursor: HistoryCursor,
            ): HistoryPage {
                beforeHistory()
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
                return HistoryPage(
                    listOf(event),
                    HistoryCursor("88888888-8888-4888-8888-888888888888", 10L),
                    false,
                )
            }
        }
    }

    @Test
    fun rendererAttachesDistinctTapExtrasAndExtractionRejectsHistoryReplayAndMalformedExtras() =
        kotlinx.coroutines.test.runTest {
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val nm = app.getSystemService(NotificationManager::class.java)
            shadowOf(nm).setNotificationsEnabled(true)

            val payload1 =
                AndroidPushPayload(
                    version = 1,
                    userId = "user-a",
                    workspaceId = "org-a",
                    threadId = THREAD_A,
                    runId = RUN_A,
                    status = AndroidPushRunStatus.Completed,
                    notificationId = "$RUN_A:completed",
                    title = "Okou",
                    body = "Run A finished",
                )
            val payload2 =
                AndroidPushPayload(
                    version = 1,
                    userId = "user-a",
                    workspaceId = "org-b",
                    threadId = THREAD_B,
                    runId = RUN_B,
                    status = AndroidPushRunStatus.Completed,
                    notificationId = "$RUN_B:completed",
                    title = "Okou",
                    body = "Run B finished",
                )
            assertEquals(payload1.notificationId.hashCode(), payload2.notificationId.hashCode())
            assertEquals(NotificationPostResult.Posted, app.notificationTray.post(payload1))
            assertEquals(NotificationPostResult.Posted, app.notificationTray.post(payload2))

            val n1 =
                shadowOf(nm)
                    .getNotification(
                        notificationTag("user-a", "$RUN_A:completed"),
                        PushNotificationRenderer.NOTIFICATION_ID_CHAT_RUN,
                    )
            val n2 =
                shadowOf(nm)
                    .getNotification(
                        notificationTag("user-a", payload2.notificationId),
                        PushNotificationRenderer.NOTIFICATION_ID_CHAT_RUN,
                    )
            val intent1 = shadowOf(n1.contentIntent).savedIntent
            val intent2 = shadowOf(n2.contentIntent).savedIntent

            val dest1 = extractNotificationDestination(intent1)
            val dest2 = extractNotificationDestination(intent2)
            assertNotNull(dest1)
            assertNotNull(dest2)
            assertEquals(THREAD_A, dest1?.threadId)
            assertEquals(RUN_A, dest1?.runId)
            assertEquals("org-b", dest2?.workspaceId)
            assertEquals(THREAD_B, dest2?.threadId)

            // Recents relaunch flag must be rejected.
            val fromHistory = Intent(intent1).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
            assertNull(extractNotificationDestination(fromHistory))

            // Non-UUID threadId or runId must be rejected.
            val badUuid =
                Intent(intent1).apply {
                    putExtra(PushNotificationRenderer.EXTRA_THREAD_ID, "not-a-uuid")
                }
            assertNull(extractNotificationDestination(badUuid))

            // Oversized untrusted userId or workspaceId extras must be rejected.
            val oversizedUser =
                Intent(intent1).apply {
                    putExtra(PushNotificationRenderer.EXTRA_USER_ID, "u".repeat(513))
                }
            assertNull(extractNotificationDestination(oversizedUser))
            val oversizedWorkspace =
                Intent(intent1).apply {
                    putExtra(PushNotificationRenderer.EXTRA_WORKSPACE_ID, "w".repeat(513))
                }
            assertNull(extractNotificationDestination(oversizedWorkspace))

            // Clearing extras strips all notification keys.
            clearNotificationDestinationExtras(intent1)
            assertNull(extractNotificationDestination(intent1))
        }

    @Test
    fun coldStartNotificationTapOpensTargetChatBackReturnsToListAndRecreateDoesNotReplay() {
        val catchupStarted = CompletableDeferred<Unit>()
        val allowCatchup = CompletableDeferred<Unit>()
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    workspaceChatService(
                        threads = emptyList(),
                        delayedThread =
                            Triple(THREAD_A, "Target Thread A", RUN_A to "Completed answer A"),
                    ) { read ->
                        if (read >= 2) {
                            catchupStarted.complete(Unit)
                            allowCatchup.await()
                        }
                    },
            )
        val scenario =
            ActivityScenario.launch<MainActivity>(
                notificationTapIntent(workspaceId = "org-a", threadId = THREAD_A, runId = RUN_A),
            )
        try {
            waitUntilIdle { catchupStarted.isCompleted }
            scenario.recreate()
            allowCatchup.complete(Unit)
            waitUntilIdle {
                compose
                    .onAllNodes(hasText("Completed answer A", substring = true))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            assertNull(app.notificationTaps.pending.value)
            scenario.onActivity { activity ->
                assertNull(extractNotificationDestination(activity.intent))
            }

            // Back from notification-opened chat returns to workspace list.
            compose.onNodeWithContentDescription("Back").performClick()
            waitUntilIdle {
                compose.onAllNodes(hasText("New chat")).fetchSemanticsNodes().isNotEmpty()
            }

            // Configuration change (recreate) must not replay the consumed launch tap and must pass
            // Debug SavedStatePolicy verification.
            scenario.recreate()
            waitUntilIdle {
                compose.onAllNodes(hasText("New chat")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Completed answer A", substring = true).assertDoesNotExist()
        } finally {
            allowCatchup.complete(Unit)
            scenario.close()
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
        auth.available =
            listOf(
                WorkspaceMembership("org-a", "Workspace A", "org:member"),
                WorkspaceMembership("org-b", "Workspace B", "org:member"),
            )
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    workspaceChatService(
                        listOf(Triple(THREAD_A, "Thread A", RUN_A to "Answer in A")),
                    ),
                "org-b" to
                    workspaceChatService(
                        threads = emptyList(),
                        delayedThread =
                            Triple(THREAD_B, "New Thread B", RUN_B to "Fresh reply in B"),
                    ),
            )

        val controller =
            Robolectric.buildActivity(
                MainActivity::class.java,
                Intent(app, MainActivity::class.java),
            )
        try {
            controller.setup()
            val activity = controller.get()
            waitUntilIdle {
                compose
                    .onAllNodes(hasContentDescription("Settings"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithContentDescription("Settings").performClick()
            compose.onNodeWithText("Display mode").assertIsDisplayed()

            // Deliver warm onNewIntent targeting org-b and newly created THREAD_B.
            controller.newIntent(
                notificationTapIntent(
                    userId = "user-a",
                    workspaceId = "org-b",
                    threadId = THREAD_B,
                    runId = RUN_B,
                ),
            )

            waitUntilIdle { sdkWorkspace.value == "org-b" }
            // The SDK switched before the app's combined authentication flow published it.
            assertNotNull(app.notificationTaps.pending.value)
            val previous = auth.state.value
            auth.state.value =
                previous.copy(session = checkNotNull(previous.session).copy(workspaceId = "org-b"))
            waitUntilIdle {
                compose
                    .onAllNodes(hasText("Fresh reply in B", substring = true))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithText("Display mode").assertDoesNotExist()
            waitUntilIdle {
                ViewModelProvider(activity)[SessionModel::class.java]
                    .uiState
                    .value
                    .ready
                    ?.identity
                    ?.workspaceId == "org-b"
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun missingThreadTapShowsUnavailableFeedbackOnWorkspaceList() {
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    workspaceChatService(
                        listOf(Triple(THREAD_A, "Existing Thread", RUN_A to "Existing reply")),
                    ),
            )
        val missingMessage = app.getString(R.string.history_missing)
        val scenario =
            ActivityScenario.launch<MainActivity>(
                notificationTapIntent(
                    workspaceId = "org-a",
                    threadId = THREAD_MISSING,
                    runId = RUN_B,
                ),
            )
        try {
            waitUntilIdle {
                compose
                    .onAllNodes(hasText(missingMessage, substring = true))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithText("New chat").assertIsDisplayed()
            assertNull(app.notificationTaps.pending.value)
        } finally {
            scenario.close()
        }
    }

    @Test
    fun mismatchedUserUnauthorizedWorkspaceAndColdStartAuthRestorationFailClosedOrResume() {
        val auth = app.authentication as TestAuthentication
        auth.state.value = AuthenticationState(initialized = false)
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    workspaceChatService(
                        listOf(Triple(THREAD_A, "Thread A", RUN_A to "Restored reply A")),
                    ),
            )

        // Cold-start tap submitted before auth initializes must survive until auth restores user-a.
        val controller =
            Robolectric.buildActivity(
                MainActivity::class.java,
                notificationTapIntent(
                    userId = "user-a",
                    workspaceId = "org-a",
                    threadId = THREAD_A,
                    runId = RUN_A,
                ),
            )
        try {
            controller.setup()
            val activity = controller.get()
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(app.notificationTaps.pending.value)

            auth.state.value = testAuthenticationState("user-a", "session-a", "org-a")
            waitUntilIdle {
                compose
                    .onAllNodes(hasText("Restored reply A", substring = true))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            // Mismatched userId tap must be dropped without leaving the workspace.
            controller.newIntent(
                notificationTapIntent(
                    userId = "user-other",
                    workspaceId = "org-b",
                    threadId = THREAD_B,
                    runId = RUN_B,
                ),
            )
            waitUntilIdle { app.notificationTaps.pending.value == null }
            val switchFailure = app.getString(R.string.auth_switch_workspace_failed)
            compose.onNodeWithText(switchFailure).assertDoesNotExist()
            assertEquals(
                "org-a",
                ViewModelProvider(activity)[SessionModel::class.java]
                    .uiState
                    .value
                    .ready
                    ?.identity
                    ?.workspaceId,
            )

            // An unavailable membership reports why the tap stayed in its original workspace.
            controller.newIntent(
                notificationTapIntent(
                    userId = "user-a",
                    workspaceId = "org-unauthorized",
                    threadId = THREAD_B,
                    runId = RUN_B,
                ),
            )
            waitUntilIdle {
                compose.onAllNodes(hasText(switchFailure)).fetchSemanticsNodes().isNotEmpty()
            }
            assertNull(app.notificationTaps.pending.value)
            assertEquals(
                "org-a",
                ViewModelProvider(activity)[SessionModel::class.java]
                    .uiState
                    .value
                    .ready
                    ?.identity
                    ?.workspaceId,
            )

            // Non-sticking selectWorkspace drops the tap instead of looping.
            var selectAttempts = 0
            auth.selectAction = { _, _ -> selectAttempts++ }
            controller.newIntent(
                notificationTapIntent(
                    userId = "user-a",
                    workspaceId = "org-b",
                    threadId = THREAD_B,
                    runId = RUN_B,
                ),
            )
            waitUntilIdle { app.notificationTaps.pending.value == null }
            assertEquals(1, selectAttempts)
            assertEquals(
                "org-a",
                ViewModelProvider(activity)[SessionModel::class.java]
                    .uiState
                    .value
                    .ready
                    ?.identity
                    ?.workspaceId,
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun notificationThreadReadFailureShowsLoadFailureOnTheInbox() {
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    object : TestChatService() {
                        override suspend fun chatEvents(since: Long?): ChatEvents =
                            throw ApiFailure.Network(IOException("offline"))
                    },
            )
        val missingMessage = app.getString(R.string.history_missing)
        val readFailure = app.getString(R.string.history_failed)
        val scenario =
            ActivityScenario.launch<MainActivity>(
                notificationTapIntent(
                    workspaceId = "org-a",
                    threadId = THREAD_MISSING,
                    runId = RUN_B,
                ),
            )
        try {
            waitUntilIdle {
                compose.onAllNodes(hasText(readFailure)).fetchSemanticsNodes().isNotEmpty()
            }
            assertNull(app.notificationTaps.pending.value)
            compose.onNodeWithText(missingMessage, substring = true).assertDoesNotExist()
        } finally {
            scenario.close()
        }
    }

    @Test
    fun notificationRunMissWaitsForConfirmedHistoryAndKeepsTheConversationOpen() {
        val holdHistory = CompletableDeferred<Unit>()
        val historyEntered = CompletableDeferred<Unit>()
        val releaseHistory = CompletableDeferred<Unit>()
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    workspaceChatService(
                        listOf(Triple(THREAD_A, "Thread A", RUN_A to "Known reply")),
                        beforeHistory = {
                            if (holdHistory.isCompleted) {
                                historyEntered.complete(Unit)
                                releaseHistory.await()
                            }
                        },
                    ),
            )
        val controller =
            Robolectric.buildActivity(MainActivity::class.java, notificationTapIntent())
        val missingRun = app.getString(R.string.chat_search_message_unavailable)
        try {
            controller.setup()
            waitUntilIdle {
                compose
                    .onAllNodes(hasText("Known reply", substring = true))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            holdHistory.complete(Unit)
            controller.newIntent(notificationTapIntent(runId = RUN_B))
            waitUntilIdle { historyEntered.isCompleted }
            compose.onNodeWithText("Known reply", substring = true).assertIsDisplayed()
            compose.onNodeWithText(missingRun).assertDoesNotExist()

            releaseHistory.complete(Unit)
            waitUntilIdle {
                compose.onAllNodes(hasText(missingRun)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Known reply", substring = true).assertIsDisplayed()
        } finally {
            releaseHistory.complete(Unit)
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun sameThreadNotificationTapWaitsForFollowUpHistoryReadBeforeReportingMissingRun() {
        val firstReadEntered = CompletableDeferred<Unit>()
        val releaseFirstRead = CompletableDeferred<Unit>()
        val secondReadEntered = CompletableDeferred<Unit>()
        val releaseSecondRead = CompletableDeferred<Unit>()
        var historyCalls = 0
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    object : TestChatService() {
                        override suspend fun chatEvents(since: Long?): ChatEvents =
                            if ((since ?: 0L) >= 1L) {
                                Json.decodeFromString("""{"events":[],"hasMore":false}""")
                            } else {
                                Json.decodeFromString(
                                    """{"events":[${
                                        chatEventWire(
                                            id = "10000000-0000-4000-8000-000000000001",
                                            seq = 1L,
                                            thread = THREAD_A,
                                            kind = "created",
                                            title = "Thread A",
                                        )
                                    }],"hasMore":false}""",
                                )
                            }

                        override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

                        override suspend fun markRead(
                            threadId: String,
                            throughEventId: String?,
                        ): ReadState = ReadState("2026-11-13T01:00:00Z")

                        override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                        override suspend fun historyRows(
                            threadId: String,
                            cursor: HistoryCursor,
                        ): HistoryPage {
                            val call = ++historyCalls
                            if (call == 1) {
                                firstReadEntered.complete(Unit)
                                releaseFirstRead.await()
                                val event =
                                    HistoryEvent.decode(
                                        historyEventWire(
                                            id = "88888888-8888-4888-8888-888888888881",
                                            seq = 10L,
                                            thread = threadId,
                                            run = RUN_A,
                                            payload = """{"content":"First reply"}""",
                                        ),
                                    )
                                return HistoryPage(
                                    listOf(event),
                                    HistoryCursor("88888888-8888-4888-8888-888888888881", 10L),
                                    false,
                                )
                            }
                            if (call == 2) {
                                // Confirm the cold read tail so the first read finishes before the
                                // queued follow-up refresh starts.
                                return HistoryPage(emptyList(), cursor, false)
                            }
                            if (call == 3) {
                                secondReadEntered.complete(Unit)
                                releaseSecondRead.await()
                                val event =
                                    HistoryEvent.decode(
                                        historyEventWire(
                                            id = "88888888-8888-4888-8888-888888888882",
                                            seq = 20L,
                                            thread = threadId,
                                            run = RUN_B,
                                            payload = """{"content":"Second reply"}""",
                                        ),
                                    )
                                return HistoryPage(
                                    listOf(event),
                                    HistoryCursor("88888888-8888-4888-8888-888888888882", 20L),
                                    false,
                                )
                            }
                            return HistoryPage(emptyList(), cursor, false)
                        }
                    },
            )
        val controller =
            Robolectric.buildActivity(MainActivity::class.java, notificationTapIntent())
        val missingRun = app.getString(R.string.chat_search_message_unavailable)
        try {
            controller.setup()
            waitUntilIdle { firstReadEntered.isCompleted }

            controller.newIntent(notificationTapIntent(runId = RUN_B))
            waitUntilIdle { app.notificationTaps.pending.value == null }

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
            waitUntilIdle {
                compose
                    .onAllNodes(hasText("Second reply", substring = true))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithText(missingRun).assertDoesNotExist()
        } finally {
            releaseFirstRead.complete(Unit)
            releaseSecondRead.complete(Unit)
            controller.pause().stop().destroy()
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
        val scenario =
            ActivityScenario.launch<MainActivity>(notificationTapIntent(workspaceId = "org-b"))
        try {
            waitUntilIdle {
                compose.onAllNodes(hasText(switchFailure)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Workspace A").assertIsDisplayed()
            assertNull(app.notificationTaps.pending.value)
        } finally {
            scenario.close()
        }
    }

    @Test
    fun manualWorkspaceSelectionCancelsInFlightNotificationWorkspaceSwitch() {
        val auth = app.authentication as TestAuthentication
        val membershipsEntered = CompletableDeferred<Unit>()
        val releaseMemberships = CompletableDeferred<Unit>()
        auth.available =
            listOf(
                WorkspaceMembership("org-a", "Workspace A", "org:member"),
                WorkspaceMembership("org-b", "Workspace B", "org:member"),
            )
        val extraMemberships =
            auth.available + WorkspaceMembership("org-c", "Workspace C", "org:member")
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    workspaceChatService(
                        listOf(Triple(THREAD_A, "Thread A", RUN_A to "Reply A")),
                    ),
                "org-b" to
                    workspaceChatService(
                        listOf(Triple(THREAD_B, "Thread B", RUN_B to "Reply B")),
                    ),
            )

        val controller =
            Robolectric.buildActivity(
                MainActivity::class.java,
                Intent(app, MainActivity::class.java),
            )
        try {
            controller.setup()
            val activity = controller.get()
            val model = ViewModelProvider(activity)[SessionModel::class.java]
            waitUntilIdle { model.uiState.value.ready?.identity?.workspaceId == "org-a" }

            // Gate the live membership lookup triggered by a tap for newly joined org-c.
            auth.membershipsAction = {
                membershipsEntered.complete(Unit)
                releaseMemberships.await()
                extraMemberships
            }
            controller.newIntent(
                notificationTapIntent(
                    userId = "user-a",
                    workspaceId = "org-c",
                    threadId = THREAD_B,
                    runId = RUN_B,
                ),
            )
            waitUntilIdle { membershipsEntered.isCompleted }

            // User explicitly chooses org-b before org-c lookup resolves; manual choice must win.
            auth.membershipsAction = { auth.available }
            model.chooseWorkspace("org-b", model.uiState.value.generation)
            releaseMemberships.complete(Unit)

            waitUntilIdle { model.uiState.value.ready?.identity?.workspaceId == "org-b" }
            assertNull(app.notificationTaps.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
        } finally {
            releaseMemberships.complete(Unit)
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun sameThreadWarmTapDismissesOpenConversationActionsMenuAndRefreshesNewRun() {
        var secondRunReady = false
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    object : TestChatService() {
                        override suspend fun chatEvents(since: Long?): ChatEvents {
                            val floor = since ?: 0L
                            val raw =
                                if (1L > floor) {
                                    chatEventWire(
                                        id = "10000000-0000-4000-8000-000000000001",
                                        seq = 1L,
                                        thread = THREAD_A,
                                        kind = "created",
                                        title = "Thread A",
                                    )
                                } else ""
                            return Json.decodeFromString("""{"events":[$raw],"hasMore":false}""")
                        }

                        override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

                        override suspend fun markRead(
                            threadId: String,
                            throughEventId: String?,
                        ): ReadState = ReadState("2026-11-13T01:00:00Z")

                        override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                        override suspend fun historyRows(
                            threadId: String,
                            cursor: HistoryCursor,
                        ): HistoryPage {
                            val events = buildList {
                                if (cursor.seqId < 10L) {
                                    add(
                                        HistoryEvent.decode(
                                            historyEventWire(
                                                id = "88888888-8888-4888-8888-888888888888",
                                                seq = 10L,
                                                thread = THREAD_A,
                                                run = RUN_A,
                                                payload = """{"content":"Open reply A"}""",
                                            ),
                                        ),
                                    )
                                }
                                if (secondRunReady && cursor.seqId < 20L) {
                                    add(
                                        HistoryEvent.decode(
                                            historyEventWire(
                                                id = "99999999-9999-4999-8999-999999999999",
                                                seq = 20L,
                                                thread = THREAD_A,
                                                run = RUN_B,
                                                payload = """{"content":"Fresh run B reply"}""",
                                            ),
                                        ),
                                    )
                                }
                            }
                            val nextCursor =
                                events.lastOrNull()?.let { HistoryCursor(it.id, it.seqId) }
                                    ?: cursor
                            return HistoryPage(events, nextCursor, false)
                        }
                    },
            )
        val controller =
            Robolectric.buildActivity(
                MainActivity::class.java,
                notificationTapIntent(workspaceId = "org-a", threadId = THREAD_A, runId = RUN_A),
            )
        try {
            controller.setup()
            waitUntilIdle {
                compose
                    .onAllNodes(hasText("Open reply A", substring = true))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            val renameLabel = app.getString(R.string.chat_rename)
            compose.onNodeWithContentDescription("Chat actions").performClick()
            waitUntilIdle {
                compose.onAllNodes(hasText(renameLabel)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(renameLabel).assertIsDisplayed()

            secondRunReady = true
            controller.newIntent(
                notificationTapIntent(workspaceId = "org-a", threadId = THREAD_A, runId = RUN_B),
            )
            waitUntilIdle { app.notificationTaps.pending.value == null }
            waitUntilIdle {
                compose.onAllNodes(hasText(renameLabel)).fetchSemanticsNodes().isEmpty()
            }
            waitUntilIdle {
                compose
                    .onAllNodes(hasText("Fresh run B reply", substring = true))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun userNavigationInCurrentWorkspacePreservesAnInFlightTapToAnotherWorkspace() {
        val auth = app.authentication as TestAuthentication
        val membershipsEntered = CompletableDeferred<Unit>()
        val releaseMemberships = CompletableDeferred<Unit>()
        auth.available =
            listOf(
                WorkspaceMembership("org-a", "Workspace A", "org:member"),
                WorkspaceMembership("org-b", "Workspace B", "org:member"),
            )
        val extraMemberships =
            auth.available + WorkspaceMembership("org-c", "Workspace C", "org:member")
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    workspaceChatService(
                        listOf(Triple(THREAD_A, "Thread A", RUN_A to "Reply A")),
                    ),
                "org-c" to
                    workspaceChatService(
                        listOf(Triple(THREAD_B, "Thread C", RUN_B to "Reply C")),
                    ),
            )

        val controller =
            Robolectric.buildActivity(
                MainActivity::class.java,
                Intent(app, MainActivity::class.java),
            )
        try {
            controller.setup()
            val activity = controller.get()
            val model = ViewModelProvider(activity)[SessionModel::class.java]
            waitUntilIdle {
                model.uiState.value.ready?.identity?.workspaceId == "org-a" &&
                    compose
                        .onAllNodes(hasTestTag("workspace_search_entry"))
                        .fetchSemanticsNodes()
                        .isNotEmpty()
            }

            auth.membershipsAction = {
                membershipsEntered.complete(Unit)
                releaseMemberships.await()
                extraMemberships
            }
            controller.newIntent(
                notificationTapIntent(
                    userId = "user-a",
                    workspaceId = "org-c",
                    threadId = THREAD_B,
                    runId = RUN_B,
                ),
            )
            waitUntilIdle { membershipsEntered.isCompleted }

            // User opens Connectors in org-a while org-c membership verification is still pending.
            compose.onNodeWithTag("workspace_search_entry").performClick()
            compose.onNodeWithTag("search_type_Connectors").performScrollTo().performClick()
            compose.onNodeWithTag("search_type_Connectors").assertIsSelected()
            assertEquals("org-c", app.notificationTaps.pending.value?.workspaceId)

            releaseMemberships.complete(Unit)
            waitUntilIdle {
                compose
                    .onAllNodes(hasText("Reply C", substring = true))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            assertEquals("org-c", model.uiState.value.ready?.identity?.workspaceId)
            assertNull(app.notificationTaps.pending.value)
        } finally {
            releaseMemberships.complete(Unit)
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun openingConnectorsAndRecreatingDuringCatchUpCancelsTapAndKeepsConnectorsOpen() {
        val catchupStarted = CompletableDeferred<Unit>()
        val allowCatchup = CompletableDeferred<Unit>()
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    workspaceChatService(
                        threads = emptyList(),
                        delayedThread =
                            Triple(THREAD_A, "Delayed Thread A", RUN_A to "Should not hijack"),
                    ) { read ->
                        if (read >= 2) {
                            catchupStarted.complete(Unit)
                            allowCatchup.await()
                        }
                    },
            )
        val scenario =
            ActivityScenario.launch<MainActivity>(
                notificationTapIntent(workspaceId = "org-a", threadId = THREAD_A, runId = RUN_A),
            )
        try {
            waitUntilIdle { catchupStarted.isCompleted }
            waitUntilIdle {
                compose
                    .onAllNodes(hasTestTag("workspace_search_entry"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithTag("workspace_search_entry").performClick()
            compose.onNodeWithTag("search_type_Connectors").performScrollTo().performClick()
            waitUntilIdle { app.notificationTaps.pending.value == null }

            scenario.recreate()
            allowCatchup.complete(Unit)
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()

            // Connectors stays open across recreation and is not hijacked by the cancelled tap.
            compose.onNodeWithTag("search_type_Connectors").assertIsSelected()
            compose.onNodeWithText("Should not hijack", substring = true).assertDoesNotExist()
            assertNull(app.notificationTaps.pending.value)
        } finally {
            allowCatchup.complete(Unit)
            scenario.close()
        }
    }

    @Test
    fun notificationTapFromRemotelyDeletedOpenChatStillRoutesToTargetThread() {
        var deleteThreadA = false
        var eventReadCount = 0
        app.chatServicesByWorkspace =
            mapOf(
                "org-a" to
                    object : TestChatService() {
                        override suspend fun chatEvents(since: Long?): ChatEvents {
                            eventReadCount++
                            val floor = since ?: 0L
                            val raw = buildList {
                                if (1L > floor) {
                                    add(
                                        chatEventWire(
                                            id = "10000000-0000-4000-8000-000000000001",
                                            seq = 1L,
                                            thread = THREAD_A,
                                            kind = "created",
                                            title = "Soon Deleted A",
                                        ),
                                    )
                                }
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
                                    if (3L > floor) {
                                        add(
                                            chatEventWire(
                                                id = "10000000-0000-4000-8000-000000000003",
                                                seq = 3L,
                                                thread = THREAD_B,
                                                kind = "created",
                                                title = "Arrived Thread B",
                                            ),
                                        )
                                    }
                                }
                            }
                            return Json.decodeFromString(
                                """{"events":[${raw.joinToString(",")}],"hasMore":false}""",
                            )
                        }

                        override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

                        override suspend fun markRead(
                            threadId: String,
                            throughEventId: String?,
                        ): ReadState = ReadState("2026-11-13T01:00:00Z")

                        override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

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
                            val event =
                                HistoryEvent.decode(
                                    historyEventWire(
                                        id = "88888888-8888-4888-8888-888888888888",
                                        seq = 10L,
                                        thread = threadId,
                                        run = runId,
                                        payload = """{"content":"$text"}""",
                                    ),
                                )
                            return HistoryPage(
                                listOf(event),
                                HistoryCursor("88888888-8888-4888-8888-888888888888", 10L),
                                false,
                            )
                        }
                    },
            )
        val missingMessage = app.getString(R.string.history_missing)
        val controller =
            Robolectric.buildActivity(
                MainActivity::class.java,
                notificationTapIntent(workspaceId = "org-a", threadId = THREAD_A, runId = RUN_A),
            )
        try {
            controller.setup()
            waitUntilIdle {
                compose
                    .onAllNodes(hasText("Old reply in A", substring = true))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            // While viewing THREAD_A, THREAD_A is deleted remotely and a notification for THREAD_B
            // is tapped. Catch-up must still route into THREAD_B without false missing feedback.
            deleteThreadA = true
            controller.newIntent(
                notificationTapIntent(workspaceId = "org-a", threadId = THREAD_B, runId = RUN_B),
            )
            waitUntilIdle { eventReadCount >= 2 && app.notificationTaps.pending.value == null }
            waitUntilIdle {
                compose
                    .onAllNodes(hasText("New reply in B", substring = true))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithText(missingMessage, substring = true).assertDoesNotExist()
        } finally {
            controller.pause().stop().destroy()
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
