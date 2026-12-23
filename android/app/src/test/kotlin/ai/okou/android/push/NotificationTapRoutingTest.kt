package ai.okou.android.push

import ai.okou.android.ComposeRuleFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.TestAuthentication
import ai.okou.android.TestChatBackend
import ai.okou.android.TestChatService
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceThreadSpec
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.MembershipAccess
import ai.okou.android.auth.NativeSession
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.auth.awaitClerkWorkspaceSelection
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryPage
import ai.okou.android.chatEventWire
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.createdChatEvent
import ai.okou.android.decodeChatEvents
import ai.okou.android.desc
import ai.okou.android.hasAny
import ai.okou.android.openChatListSettings
import ai.okou.android.readyWorkspaceId
import ai.okou.android.replyEvent
import ai.okou.android.replyPage
import ai.okou.android.sessionModel
import ai.okou.android.tag
import ai.okou.android.testAuthenticationState
import ai.okou.android.text
import ai.okou.android.waitMainIdle
import ai.okou.android.waitMainNode
import ai.okou.android.waitMainTag
import ai.okou.android.waitMainText
import ai.okou.android.withMainController
import ai.okou.android.workspaceChatService
import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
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
internal class NotificationTapRoutingTest : ComposeRuleFixture {
    @get:Rule override val compose = createEmptyComposeRule()

    private val app: NotificationTapTestApplication
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun resetFixture() {
        app.notificationTaps.clear()
        app.chatServicesByWorkspace = emptyMap()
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

    private fun awaitPendingCleared() = waitMainIdle { app.notificationTaps.pending.value == null }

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
            listOf(WorkspaceThreadSpec(threadId, title, runId, replyText)),
            beforeHistory = beforeHistory,
        )

    private fun scriptedThreadAService(
        onHistoryRows: suspend (String, HistoryCursor) -> HistoryPage,
    ): TestChatBackend =
        workspaceChatService(
            listOf(WorkspaceThreadSpec(THREAD_A, "Thread A", RUN_A, "")),
            onHistoryRows = onHistoryRows,
        )

    private fun openConnectorsTab() {
        tag("workspace_search_entry").performClick()
        tag("search_type_Connectors").performScrollTo().performClick()
    }

    private fun pushPayload(workspaceId: String, threadId: String, runId: String, body: String) =
        AndroidPushPayload(
            1,
            "user-a",
            workspaceId,
            threadId,
            runId,
            AndroidPushRunStatus.Completed,
            "$runId:completed",
            "Okou",
            body,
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
                emptyList(),
                delayedThread = WorkspaceThreadSpec(THREAD_A, title, RUN_A, replyText),
                beforeEvents = { read ->
                    if (read >= 2) {
                        catchupStarted.complete(Unit)
                        allowCatchup.await()
                    }
                },
            ),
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
        block: (MainActivity, () -> Unit, TestAuthentication, CompletableDeferred<Unit>) -> Unit,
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
                waitMainIdle { membershipsEntered.isCompleted }
            }
            block(activity, triggerGate, auth, releaseMemberships)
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
            waitMainIdle { catchupStarted.isCompleted }
            scenario.recreate()
            allowCatchup.complete(Unit)
            waitMainText("Completed answer A", substring = true)
            assertNull(app.notificationTaps.pending.value)
            scenario.onActivity { activity ->
                assertNull(extractNotificationDestination(activity.intent))
            }

            // Back from notification-opened chat returns to workspace list.
            desc("Back").performClick()
            waitMainText("New chat")

            // Configuration change (recreate) must not replay the consumed launch tap and must
            // pass Debug SavedStatePolicy verification.
            scenario.recreate()
            waitMainText("New chat")
            text("Completed answer A", substring = true).assertDoesNotExist()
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
                        emptyList(),
                        delayedThread =
                            WorkspaceThreadSpec(
                                THREAD_B,
                                "New Thread B",
                                RUN_B,
                                "Fresh reply in B",
                            ),
                    ),
            )

        withMainController { activity, sendNewIntent ->
            waitMainNode(hasContentDescription("Settings"))
            compose.openChatListSettings()
            text("Display mode").assertIsDisplayed()

            // Deliver warm onNewIntent targeting org-b and newly created THREAD_B.
            sendNewIntent(
                notificationTapIntent(workspaceId = "org-b", threadId = THREAD_B, runId = RUN_B),
            )

            waitMainIdle { sdkWorkspace.value == "org-b" }
            // The SDK switched before the app's combined authentication flow published it.
            assertNotNull(app.notificationTaps.pending.value)
            val previous = auth.state.value
            auth.state.value =
                previous.copy(session = checkNotNull(previous.session).copy(workspaceId = "org-b"))
            waitMainText("Fresh reply in B", substring = true)
            text("Display mode").assertDoesNotExist()
            waitMainIdle { activity.readyWorkspaceId() == "org-b" }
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
                waitMainText(missingMessage, substring = true)
                text("New chat").assertIsDisplayed()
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
            waitMainText("Restored reply A", substring = true)

            // Mismatched userId tap must be dropped without leaving the workspace.
            sendNewIntent(
                notificationTapIntent("user-other", "org-b", THREAD_B, RUN_B),
            )
            awaitPendingCleared()
            val switchFailure = app.getString(R.string.auth_switch_workspace_failed)
            text(switchFailure).assertDoesNotExist()
            assertEquals("org-a", activity.readyWorkspaceId())

            // An unavailable membership reports why the tap stayed in its original workspace.
            sendNewIntent(
                notificationTapIntent(
                    workspaceId = "org-unauthorized",
                    threadId = THREAD_B,
                    runId = RUN_B,
                ),
            )
            waitMainNode(
                hasText(switchFailure) and hasAnyAncestor(hasTestTag("conversation_feedback")),
            )
            text(switchFailure).assertIsDisplayed()
            assertNull(app.notificationTaps.pending.value)
            assertEquals("org-a", activity.readyWorkspaceId())

            // Non-sticking selectWorkspace drops the tap instead of looping.
            var selectAttempts = 0
            auth.selectAction = { _, _ -> selectAttempts++ }
            sendNewIntent(
                notificationTapIntent(workspaceId = "org-b", threadId = THREAD_B, runId = RUN_B),
            )
            awaitPendingCleared()
            assertEquals(1, selectAttempts)
            assertEquals("org-a", activity.readyWorkspaceId())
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
                waitMainText(readFailure)
                assertNull(app.notificationTaps.pending.value)
                text(missingMessage, substring = true).assertDoesNotExist()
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
            waitMainText("Known reply", substring = true)

            holdHistory.complete(Unit)
            sendNewIntent(notificationTapIntent(runId = RUN_B))
            waitMainIdle { historyEntered.isCompleted }
            text("Known reply", substring = true).assertIsDisplayed()
            text(missingRun).assertDoesNotExist()

            releaseHistory.complete(Unit)
            waitMainText(missingRun)
            text("Known reply", substring = true).assertIsDisplayed()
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
            scriptedThreadAService { threadId, cursor ->
                when (++historyCalls) {
                    1 -> {
                        firstReadEntered.complete(Unit)
                        releaseFirstRead.await()
                        replyPage(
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
                        replyPage(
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
            waitMainIdle { firstReadEntered.isCompleted }

            sendNewIntent(notificationTapIntent(runId = RUN_B))
            awaitPendingCleared()

            releaseFirstRead.complete(Unit)
            waitMainIdle {
                secondReadEntered.isCompleted && hasAny(hasText("First reply", substring = true))
            }
            text(missingRun).assertDoesNotExist()

            releaseSecondRead.complete(Unit)
            waitMainText("Second reply", substring = true)
            text(missingRun).assertDoesNotExist()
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
            waitMainText(switchFailure)
            text("Workspace A").assertIsDisplayed()
            assertNull(app.notificationTaps.pending.value)
        }
    }

    @Test
    fun manualWorkspaceSelectionCancelsInFlightNotificationWorkspaceSwitch() {
        withGatedOrgCMembership(
            "org-b" to singleThreadService("Reply B", "Thread B", THREAD_B, RUN_B),
        ) { activity, sendGatedOrgCTap, auth, releaseMemberships ->
            val model = activity.sessionModel()
            waitMainIdle { activity.readyWorkspaceId() == "org-a" }

            // Gate the live membership lookup triggered by a tap for newly joined org-c.
            sendGatedOrgCTap()

            // User explicitly chooses org-b before org-c lookup resolves; manual choice must
            // win.
            auth.membershipsAction = { auth.available }
            model.chooseWorkspace("org-b", model.uiState.value.generation)
            releaseMemberships.complete(Unit)

            waitMainIdle { activity.readyWorkspaceId() == "org-b" }
            assertNull(app.notificationTaps.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
        }
    }

    @Test
    fun sameThreadWarmTapDismissesOpenConversationActionsMenuAndRefreshesNewRun() {
        var secondRunReady = false
        setWorkspaceService(
            scriptedThreadAService { _, cursor ->
                val events = buildList {
                    if (cursor.seqId < 10L) {
                        add(
                            replyEvent(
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
                            replyEvent(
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
                HistoryPage(events, nextCursor, false)
            },
        )
        withMainController(notificationTapIntent()) { _, sendNewIntent ->
            waitMainText("Open reply A", substring = true)
            val renameLabel = app.getString(R.string.chat_rename)
            desc("Chat actions").performClick()
            val manageLabel = app.getString(R.string.chat_manage)
            waitMainText(manageLabel)
            text(manageLabel).performClick()
            waitMainText(renameLabel)
            text(renameLabel).assertIsDisplayed()

            secondRunReady = true
            sendNewIntent(notificationTapIntent(runId = RUN_B))
            awaitPendingCleared()
            waitMainIdle { !hasAny(hasText(renameLabel)) }
            waitMainText("Fresh run B reply", substring = true)
        }
    }

    @Test
    fun userNavigationInCurrentWorkspacePreservesAnInFlightTapToAnotherWorkspace() {
        withGatedOrgCMembership(
            "org-c" to singleThreadService("Reply C", "Thread C", THREAD_B, RUN_B),
        ) { activity, sendGatedOrgCTap, _, releaseMemberships ->
            waitMainIdle {
                activity.readyWorkspaceId() == "org-a" &&
                    hasAny(hasTestTag("workspace_search_entry"))
            }
            sendGatedOrgCTap()

            // User opens Connectors in org-a while org-c membership verification is still
            // pending.
            openConnectorsTab()
            tag("search_type_Connectors").assertIsSelected()
            assertEquals("org-c", app.notificationTaps.pending.value?.workspaceId)

            releaseMemberships.complete(Unit)
            waitMainText("Reply C", substring = true)
            assertEquals("org-c", activity.readyWorkspaceId())
            assertNull(app.notificationTaps.pending.value)
        }
    }

    @Test
    fun openingConnectorsAndRecreatingDuringCatchUpCancelsTapAndKeepsConnectorsOpen() {
        withDelayedCatchup("Delayed Thread A", "Should not hijack") {
            scenario,
            catchupStarted,
            allowCatchup ->
            waitMainIdle { catchupStarted.isCompleted }
            waitMainTag("workspace_search_entry")
            openConnectorsTab()
            awaitPendingCleared()

            scenario.recreate()
            allowCatchup.complete(Unit)
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()

            // Connectors stays open across recreation and is not hijacked by the cancelled tap.
            tag("search_type_Connectors").assertIsSelected()
            text("Should not hijack", substring = true).assertDoesNotExist()
            assertNull(app.notificationTaps.pending.value)
        }
    }

    @Test
    fun notificationTapFromRemotelyDeletedOpenChatStillRoutesToTargetThread() {
        var deleteThreadA = false
        var eventReadCount = 0
        setWorkspaceService(
            workspaceChatService(
                threads =
                    listOf(
                        WorkspaceThreadSpec(THREAD_A, "Soon Deleted A", RUN_A, "Old reply in A"),
                        WorkspaceThreadSpec(THREAD_B, "Arrived Thread B", RUN_B, "New reply in B"),
                    ),
                onChatEvents = { since ->
                    eventReadCount++
                    val floor = since ?: 0L
                    val raw = buildList {
                        if (1L > floor) add(createdChatEvent(1L, THREAD_A, "Soon Deleted A"))
                        if (deleteThreadA) {
                            if (2L > floor) {
                                add(
                                    chatEventWire(
                                        "10000000-0000-4000-8000-000000000002",
                                        2L,
                                        THREAD_A,
                                        kind = "deleted",
                                    ),
                                )
                            }
                            if (3L > floor) add(createdChatEvent(3L, THREAD_B, "Arrived Thread B"))
                        }
                    }
                    decodeChatEvents(raw)
                },
            ),
        )
        val missingMessage = app.getString(UiR.string.history_missing)
        withMainController(notificationTapIntent()) { _, sendNewIntent ->
            waitMainText("Old reply in A", substring = true)

            // While viewing THREAD_A, THREAD_A is deleted remotely and a notification for THREAD_B
            // is tapped. Catch-up must still route into THREAD_B without false missing feedback.
            deleteThreadA = true
            sendNewIntent(notificationTapIntent(threadId = THREAD_B, runId = RUN_B))
            waitMainIdle { eventReadCount >= 2 && app.notificationTaps.pending.value == null }
            waitMainText("New reply in B", substring = true)
            text(missingMessage, substring = true).assertDoesNotExist()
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
