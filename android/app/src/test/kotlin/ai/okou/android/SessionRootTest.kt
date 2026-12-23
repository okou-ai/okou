package ai.okou.android

import ai.okou.android.auth.SessionEntryScreen
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.SessionUiState
import ai.okou.android.auth.WorkspaceInvitation
import androidx.annotation.StringRes
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = PendingAuthenticationApplication::class)
class SessionRootTest {
    @get:Rule
    val compose =
        createAndroidComposeRule<MainActivity>(ComposeUiTestConfig(inputMode = InputMode.Keyboard))

    private fun app() = ApplicationProvider.getApplicationContext<TestOkouApplication>()

    private fun auth() = app().authentication as TestAuthentication

    private fun string(@StringRes id: Int) = app().getString(id)

    private fun text(@StringRes id: Int) = compose.onNodeWithText(string(id))

    private fun waitText(value: String) = compose.waitUntilExactlyOneExists(hasText(value), 5_000)

    private fun waitText(@StringRes id: Int) = waitText(string(id))

    private fun updateAuth(block: TestAuthentication.() -> Unit) = compose.runOnIdle {
        auth().block()
    }

    private fun waitWorkspaceReady(workspaceName: String) {
        val label = "${string(R.string.auth_switch_workspace)}, $workspaceName"
        compose.waitUntilExactlyOneExists(hasContentDescription(label) and isEnabled(), 5_000)
    }

    @Test
    fun pendingAuthenticationShowsBrandWithoutWorkspaceContentAcrossRecreation() {
        compose.onNodeWithContentDescription("Restoring your session…").assertExists()
        compose.onNodeWithTag("chat_list").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").assertDoesNotExist()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithContentDescription("Restoring your session…").assertExists()
        compose.onNodeWithTag("chat_list").assertDoesNotExist()
    }

    @Test
    fun entryScreenShowsPendingInvitationsAndJoinsWorkspace() {
        val invitation = WorkspaceInvitation("inv-1", "org-invited", "Invited Team", "org:member")
        updateAuth {
            available = emptyList()
            pendingInvitationsList = listOf(invitation)
            canCreateWorkspaceValue = true
            state.value = testAuthenticationState(workspace = null)
        }
        waitText("Join Invited Team")
        text(R.string.auth_create_workspace).assertIsDisplayed()

        compose.onNodeWithText("Join Invited Team").performClick()
        waitWorkspaceReady("Invited Team")
    }

    @Test
    fun emptyEntryScreenOffersCreateWorkspaceWhenAutoCreateFailsAndRecovers() {
        var failCreate = true
        val originalCreate = auth().createWorkspaceAction
        updateAuth {
            available = emptyList()
            canCreateWorkspaceValue = true
            createWorkspaceAction = { session, name, deterministic ->
                if (failCreate) error("Create rejected")
                originalCreate(session, name, deterministic)
            }
            state.value = testAuthenticationState(workspace = null)
        }
        waitText(R.string.auth_create_workspace_failed)
        text(R.string.auth_no_workspace).assertIsDisplayed()
        val createButton = text(R.string.auth_create_workspace)
        createButton.assertIsDisplayed().assertIsEnabled()
        text(R.string.auth_check_workspace).assertIsEnabled()

        compose.runOnIdle { failCreate = false }
        createButton.performClick()
        waitWorkspaceReady(string(R.string.auth_default_workspace_name))
    }

    @Test
    fun keyboardCheckKeepsFocusAndBoundsWhilePendingAndAfterFailure() {
        val auth = auth()
        val previousState = auth.state.value
        val previousWorkspaces = auth.available
        val previousMemberships = auth.membershipsAction
        val response = CompletableDeferred<Unit>()
        val requests = AtomicInteger()
        val check = text(R.string.auth_check_workspace)
        val signOut = text(R.string.auth_sign_out)
        try {
            updateAuth {
                available = emptyList()
                state.value = testAuthenticationState(workspace = null)
            }
            waitText(R.string.auth_no_workspace)
            updateAuth {
                membershipsAction = {
                    requests.incrementAndGet()
                    response.await()
                    error("Workspace check failed")
                }
            }
            check.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            val bounds = check.getUnclippedBoundsInRoot()
            check.performKeyInput { pressKey(Key.Enter) }
            compose.waitUntil(5_000) { requests.get() > 0 }

            check.assertIsFocused().assertIsNotEnabled()
            assertFalse(
                "Static-label Check workspace button must not attach a duplicate polite live region",
                SemanticsProperties.LiveRegion in check.fetchSemanticsNode().config,
            )
            assertEquals(bounds, check.getUnclippedBoundsInRoot())
            signOut.assertIsEnabled()
            text(R.string.auth_checking_workspace).assertExists()
            check.performKeyInput { pressKey(Key.Enter) }

            response.complete(Unit)
            waitText(R.string.auth_check_failed)
            check.assertIsFocused().assertIsEnabled()
            assertEquals(bounds, check.getUnclippedBoundsInRoot())
            assertEquals(1, requests.get())
        } finally {
            response.complete(Unit)
            compose.runOnUiThread {
                auth.membershipsAction = previousMemberships
                auth.available = previousWorkspaces
                auth.state.value = previousState
            }
        }
    }

    @Test
    fun inPlaceCheckFailureKeepsTheSignOutConfirmationForTheSameSession() {
        val auth = auth()
        val check = CompletableDeferred<Unit>()
        val restartedCheck = CompletableDeferred<Unit>()
        val confirmation = text(R.string.settings_sign_out_title)
        val replacementWorkspaces = auth.available
        val replacementWorkspace = replacementWorkspaces.last()
        try {
            updateAuth {
                val base = testAuthenticationState(workspace = null)
                available = emptyList()
                state.value =
                    base.copy(
                        session = base.session?.copy(choosingWorkspace = true),
                        complete = false,
                    )
            }
            waitText(R.string.auth_no_workspace)
            updateAuth {
                membershipsAction = {
                    if (state.value.complete) restartedCheck.complete(Unit)
                    check.await()
                    error("Workspace check failed")
                }
            }
            text(R.string.auth_check_workspace).performClick()
            text(R.string.auth_checking_workspace).assertIsDisplayed()
            text(R.string.auth_sign_out).performClick()
            confirmation.assertIsDisplayed()

            updateAuth { state.value = state.value.copy(complete = true) }
            compose.waitUntil(5_000) { restartedCheck.isCompleted }
            confirmation.assertIsDisplayed()

            check.complete(Unit)
            waitText(R.string.auth_check_failed)
            confirmation.assertIsDisplayed()

            updateAuth {
                available = replacementWorkspaces
                membershipsAction = { available }
                state.value = testAuthenticationState("user-b", "session-b", workspace = null)
            }
            waitText(replacementWorkspace.name)
            confirmation.assertDoesNotExist()
        } finally {
            check.complete(Unit)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
class SessionEntryProgressTest {
    private val motion =
        object : MotionDurationScale {
            private val scale = mutableFloatStateOf(1f)
            private var observing = false

            override val scaleFactor: Float
                get() {
                    if (!observing) {
                        // The Android recomposer publishes the system value on first access.
                        scale.floatValue = 0f
                        observing = true
                    }
                    return scale.floatValue
                }
        }

    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(motion))

    @Test
    fun workspacePreparationSurvivesFirstMotionScaleRead() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        compose.runWithManualClock {
            compose.setContent {
                SessionEntryScreen(
                    SessionUiState(
                        generation = 0,
                        stage = SessionStage.LoadingWorkspace,
                        working = true,
                    ),
                    retry = {},
                    chooseWorkspace = {},
                    signOut = {},
                )
            }
            compose.mainClock.advanceTimeByFrame()
            val title = compose.onNodeWithText(app.getString(R.string.auth_preparing_workspace))
            val bounds = title.assertIsDisplayed().getUnclippedBoundsInRoot()

            compose.mainClock.advanceTimeBy(250)
            title.assertIsDisplayed()
            assertEquals(bounds, title.getUnclippedBoundsInRoot())
        }
    }
}
