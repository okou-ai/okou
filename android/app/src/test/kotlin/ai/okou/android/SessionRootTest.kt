package ai.okou.android

import ai.okou.android.auth.*
import ai.okou.android.feature.account.R as AccountR
import ai.okou.android.feature.workspaceselection.R as SelectionR
import androidx.annotation.StringRes
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = PendingAuthenticationApplication::class)
internal class SessionRootTest : MainActivityComposeFixture {
    @get:Rule
    override val compose =
        createAndroidComposeRule<MainActivity>(ComposeUiTestConfig(inputMode = InputMode.Keyboard))

    private fun app() = ApplicationProvider.getApplicationContext<TestOkouApplication>()

    private fun auth() = app().authentication as TestAuthentication

    private fun string(@StringRes id: Int) = app().getString(id)

    private fun text(@StringRes id: Int) = text(string(id))

    private fun waitText(value: String) = waitExists(hasText(value), 5_000)

    private fun waitText(@StringRes id: Int) = waitText(string(id))

    private fun updateAuth(block: TestAuthentication.() -> Unit) = onIdle { auth().block() }

    private fun waitWorkspaceReady(workspaceName: String) {
        val label = "${string(R.string.auth_switch_workspace)}, $workspaceName"
        waitExists(hasContentDescription(label) and isEnabled(), 5_000)
    }

    @Test
    fun pendingAuthenticationShowsBrandWithoutWorkspaceContentAcrossRecreation() {
        desc("Restoring your session…").assertExists()
        assertMissing(tag("chat_list"), desc("Settings"))
        compose.activityRule.scenario.recreate()
        desc("Restoring your session…").assertExists()
        tag("chat_list").assertDoesNotExist()
    }

    @Test
    fun signInRetainsEmailAcrossRecreationAndTransitionsToWorkspace() {
        updateAuth { state.value = AuthenticationState(initialized = true) }
        waitText(AccountR.string.sign_in_welcome)
        desc(string(AccountR.string.sign_in_email))
            .performScrollTo()
            .performTextInput("member@example.com")
        text(AccountR.string.sign_in_continue).assertIsEnabled()
        tag("chat_list").assertDoesNotExist()

        compose.activityRule.scenario.recreate()
        waitText(AccountR.string.sign_in_welcome)
        desc(string(AccountR.string.sign_in_email)).assertTextContains("member@example.com")
        text(AccountR.string.sign_in_continue).assertIsEnabled()

        updateAuth { state.value = testAuthenticationState() }
        waitWorkspaceReady("Workspace A")
        text(AccountR.string.sign_in_welcome).assertDoesNotExist()

        updateAuth { state.value = AuthenticationState(initialized = true) }
        waitText(AccountR.string.sign_in_welcome)
        assertMissing(tag("chat_list"), desc("Settings"))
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
        text(SelectionR.string.auth_create_workspace).assertIsDisplayed()

        text("Join Invited Team").clickAndExpect { waitWorkspaceReady("Invited Team") }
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
        waitText(SelectionR.string.auth_create_workspace_failed)
        text(SelectionR.string.auth_no_workspace).assertIsDisplayed()
        val createButton = text(SelectionR.string.auth_create_workspace)
        createButton.assertDisplayedAndEnabled()
        text(SelectionR.string.auth_check_workspace).assertIsEnabled()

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
        val check = text(SelectionR.string.auth_check_workspace)
        val signOut = text(SelectionR.string.auth_sign_out)
        try {
            updateAuth {
                available = emptyList()
                state.value = testAuthenticationState(workspace = null)
            }
            waitText(SelectionR.string.auth_no_workspace)
            updateAuth {
                membershipsAction = {
                    requests.incrementAndGet()
                    response.await()
                    error("Workspace check failed")
                }
            }
            check.focus(assertSuccess = false).assertIsFocused()
            val bounds = check.bounds()
            check.press(Key.Enter)
            compose.waitUntil(5_000) { requests.get() > 0 }

            check.assertIsFocused().assertIsNotEnabled()
            assertFalse(
                "Static-label Check workspace button must not attach a duplicate polite live region",
                SemanticsProperties.LiveRegion in check.fetchSemanticsNode().config,
            )
            assertEquals(bounds, check.bounds())
            signOut.assertIsEnabled()
            text(SelectionR.string.auth_checking_workspace).assertExists()
            check.press(Key.Enter)

            response.signalAndAwait { waitText(SelectionR.string.auth_check_failed) }
            check.assertIsFocused().assertIsEnabled()
            assertEquals(bounds, check.bounds())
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
        val confirmation = text(SelectionR.string.settings_sign_out_title)
        val replacementWorkspaces = auth.available
        val replacementWorkspace = replacementWorkspaces.last()
        completeOnExit(check) {
            updateAuth {
                val base = testAuthenticationState(workspace = null)
                available = emptyList()
                val newSession = base.session?.copy(choosingWorkspace = true)
                state.value = base.copy(session = newSession, complete = false)
            }
            waitText(SelectionR.string.auth_no_workspace)
            updateAuth {
                membershipsAction = {
                    if (state.value.complete) restartedCheck.complete(Unit)
                    check.await()
                    error("Workspace check failed")
                }
            }
            text(SelectionR.string.auth_check_workspace).performClick()
            text(SelectionR.string.auth_checking_workspace).assertIsDisplayed()
            text(SelectionR.string.auth_sign_out).clickAndExpect {
                confirmation.assertIsDisplayed()
            }

            updateAuth { state.value = state.value.copy(complete = true) }
            compose.waitUntil(5_000) { restartedCheck.isCompleted }
            confirmation.assertIsDisplayed()

            check.signalAndAwait { waitText(SelectionR.string.auth_check_failed) }
            confirmation.assertIsDisplayed()

            updateAuth {
                available = replacementWorkspaces
                membershipsAction = { available }
                state.value = testAuthenticationState("user-b", "session-b", workspace = null)
            }
            waitText(replacementWorkspace.name)
            confirmation.assertDoesNotExist()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
internal class SessionEntryProgressTest : ComposeRuleFixture {
    private val motion = InitialSystemScale(mutableFloatStateOf(1f), 0f)

    @get:Rule override val compose = createComposeRule(ComposeUiTestConfig(motion))

    @Test
    fun workspacePreparationSurvivesFirstMotionScaleRead() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        compose.runWithManualClock {
            compose.setContent {
                val sessionUiState =
                    SessionUiState(
                        generation = 0,
                        stage = SessionStage.LoadingWorkspace,
                        working = true,
                    )
                SessionEntryScreen(
                    sessionUiState.entryState(),
                    retry = {},
                    chooseWorkspace = {},
                    signOut = {},
                )
            }
            advanceFrame()
            val title = text(app.getString(SelectionR.string.auth_preparing_workspace))
            val bounds = title.displayedBounds()

            advanceAndExpect(250) { title.assertIsDisplayed() }
            assertEquals(bounds, title.bounds())
        }
    }
}
