package ai.okou.android.push

import ai.okou.android.*
import ai.okou.android.WorkspaceThreadSpec as ThreadSpec
import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.feature.workspaceselection.R as SelectionR
import android.content.Intent
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.test.core.app.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.*
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w411dp-h731dp-notnight",
    application = AppEntryTestApplication::class,
)
internal class NotificationTapRoutingTest : EmptyComposeFixture() {
    private val app: AppEntryTestApplication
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
            putExtra(PushNotificationRenderer.EXTRA_NOTIFICATION_ID, "$runId:completed")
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
            listOf(ThreadSpec(threadId, title, runId, replyText)),
            beforeHistory = beforeHistory,
        )

    private fun openConnectorsTab() {
        tag("workspace_search_entry").performClick()
        tag("search_type_Connectors").scrollAndClick()
    }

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
        val catchupGate = SuspendGate()
        setWorkspaceService(
            workspaceChatService(
                emptyList(),
                delayedThread = ThreadSpec(THREAD_A, title, RUN_A, replyText),
                beforeEvents = { if (it >= 2) catchupGate.hold() },
            ),
        )
        ActivityScenario.launch<MainActivity>(notificationTapIntent()).use { scenario ->
            completeOnExit(catchupGate.release) {
                block(scenario, catchupGate.started, catchupGate.release)
            }
        }
    }

    private fun withGatedOrgCMembership(
        otherWorkspace: Pair<String, TestChatBackend>,
        block: (MainActivity, () -> Unit, TestAuthentication, CompletableDeferred<Unit>) -> Unit,
    ) {
        val auth = app.authentication as TestAuthentication
        val membershipsGate = SuspendGate()
        auth.available = twoWorkspaces()
        val extraMemberships =
            auth.available + WorkspaceMembership("org-c", "Workspace C", "org:member")
        app.chatServicesByWorkspace =
            mapOf("org-a" to singleThreadService("Reply A"), otherWorkspace)
        withMainController(onBeforeDestroy = { membershipsGate.release.complete(Unit) }) {
            activity,
            sendNewIntent ->
            val triggerGate = {
                auth.membershipsAction = {
                    membershipsGate.hold()
                    extraMemberships
                }
                sendNewIntent(
                    notificationTapIntent(
                        workspaceId = "org-c",
                        threadId = THREAD_B,
                        runId = RUN_B,
                    ),
                )
                waitMainIdle { membershipsGate.started.isCompleted }
            }
            block(activity, triggerGate, auth, membershipsGate.release)
        }
    }

    @Test
    fun coldStartNotificationTapOpensTargetChatBackReturnsToListAndRecreateDoesNotReplay(): Unit =
        withDelayedCatchup("Target Thread A", "Completed answer A") {
            scenario,
            catchupStarted,
            allowCatchup ->
            waitMainIdle { catchupStarted.isCompleted }
            scenario.recreate()
            allowCatchup.complete(Unit)
            waitMainText("Completed answer A", substring = true)
            assertNull(app.notificationTaps.pending.value)
            scenario.onActivity { assertNull(extractNotificationDestination(it.intent)) }
            // Back from notification-opened chat returns to workspace list.
            clickBackAndExpect { waitMainText("New Message") }

            // Configuration change (recreate) must not replay the consumed launch tap and must
            // pass Debug SavedStatePolicy verification.
            scenario.recreate()
            waitMainText("New Message")
            partialText("Completed answer A").assertDoesNotExist()
        }

    @Test
    fun missingNotificationRunIsReportedInTheOpenChatOnlyAfterHistoryArrives() {
        val history = SuspendGate()
        setWorkspaceService(singleThreadService("Earlier reply", beforeHistory = history::hold))
        withMainController(
            notificationTapIntent(runId = RUN_B),
            onBeforeDestroy = { history.release.complete(Unit) },
        ) { _, _ ->
            waitMainIdle {
                history.started.isCompleted &&
                    hasAny(hasContentDescription("Loading conversation…"))
            }
            val missing = conversationFeedback("This message is unavailable.")
            node(missing).assertDoesNotExist()

            history.release.complete(Unit)
            waitMainNode(missing)
            node(missing).assertIsDisplayed()
            waitMainText("Earlier reply", substring = true)
            assertNull(app.notificationTaps.pending.value)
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
            testAuthenticationState()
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
                            ThreadSpec(THREAD_B, "New Thread B", RUN_B, "Fresh reply in B"),
                    ),
            )
        withMainController { activity, sendNewIntent ->
            waitMainNode(hasContentDescription("Settings"))
            compose.openChatListSettings()
            compose.settingsRow("Appearance")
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
            assertMissing("Appearance")
            waitMainIdle { activity.readyWorkspaceId() == "org-b" }
        }
    }

    @Test
    fun mismatchedUserUnauthorizedWorkspaceAndColdStartAuthRestorationFailClosedOrResume() {
        val auth = app.authentication as TestAuthentication
        auth.state.value = AuthenticationState()
        setWorkspaceService(singleThreadService("Restored reply A"))
        // Cold-start tap submitted before auth initializes must survive until auth restores user-a.
        withMainController(notificationTapIntent()) { activity, sendNewIntent ->
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(app.notificationTaps.pending.value)
            auth.state.value = testAuthenticationState("user-a", "session-a")
            waitMainText("Restored reply A", substring = true)
            // Mismatched userId tap must be dropped without leaving the workspace.
            sendNewIntent(notificationTapIntent("user-other", "org-b", THREAD_B, RUN_B))
            awaitPendingCleared()
            val switchFailure = app.getString(SelectionR.string.auth_switch_workspace_failed)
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
            waitMainNode(hasText(switchFailure) and inTag("conversation_feedback"))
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
    fun manualWorkspaceSelectionCancelsInFlightNotificationWorkspaceSwitch() =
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

    @Test
    fun userNavigationInCurrentWorkspacePreservesAnInFlightTapToAnotherWorkspace() =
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

    private companion object {
        const val THREAD_A = "11111111-1111-4111-8111-111111111111"
        const val THREAD_B = "22222222-2222-4222-8222-222222222222"
        const val THREAD_MISSING = "33333333-3333-4333-8333-333333333333"
        // Different canonical run IDs can produce the same 32-bit PendingIntent request code.
        const val RUN_A = "bb2ced3f-0db7-4a95-be5f-24a3155878da"
        const val RUN_B = "5e4346e0-942d-4c49-9a9d-7051fad14340"
    }
}
