package ai.okou.android

import ai.okou.android.auth.SessionEntryScreen
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.SessionUiState
import ai.okou.android.auth.WorkspaceInvitation
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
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

    @Test
    fun pendingAuthenticationShowsBrandWithoutWorkspaceContentAcrossRecreation() {
        compose.onNodeWithText("Okou").assertExists()
        compose.onNodeWithTag("chat_list").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").assertDoesNotExist()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithText("Okou").assertExists()
        compose.onNodeWithTag("chat_list").assertDoesNotExist()
    }

    @Test
    fun entryScreenShowsPendingInvitationsAndJoinsWorkspace() {
        val app = compose.activity.application as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val invitation = WorkspaceInvitation("inv-1", "org-invited", "Invited Team", "org:member")
        compose.runOnIdle {
            auth.available = emptyList()
            auth.pendingInvitationsList = listOf(invitation)
            auth.canCreateWorkspaceValue = true
            auth.state.value = testAuthenticationState(workspace = null)
        }
        compose.waitUntilExactlyOneExists(hasText("Invited Team"), 5_000)
        compose.onNodeWithText(app.getString(R.string.auth_invitations_section)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.auth_create_workspace)).assertIsDisplayed()

        compose.onNodeWithText("Invited Team").performClick()
        val avatarLabel = "${app.getString(R.string.auth_switch_workspace)}, Invited Team"
        compose.waitUntilExactlyOneExists(
            hasContentDescription(avatarLabel) and isEnabled(),
            5_000,
        )
    }

    @Test
    fun emptyEntryScreenOffersCreateWorkspaceWhenAutoCreateFailsAndRecovers() {
        val app = compose.activity.application as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        var failCreate = true
        val originalCreate = auth.createWorkspaceAction
        compose.runOnIdle {
            auth.available = emptyList()
            auth.canCreateWorkspaceValue = true
            auth.createWorkspaceAction = { session, name, deterministic ->
                if (failCreate) error("Create rejected")
                originalCreate(session, name, deterministic)
            }
            auth.state.value = testAuthenticationState(workspace = null)
        }
        compose.waitUntilExactlyOneExists(
            hasText(app.getString(R.string.auth_create_workspace_failed)),
            5_000,
        )
        compose.onNodeWithText(app.getString(R.string.auth_no_workspace)).assertIsDisplayed()
        val createButton = compose.onNodeWithText(app.getString(R.string.auth_create_workspace))
        createButton.assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText(app.getString(R.string.auth_check_workspace)).assertIsEnabled()

        compose.runOnIdle { failCreate = false }
        createButton.performClick()
        val switchPrefix = app.getString(R.string.auth_switch_workspace)
        val workspaceName = app.getString(R.string.auth_default_workspace_name)
        val avatarLabel = "$switchPrefix, $workspaceName"
        compose.waitUntilExactlyOneExists(
            hasContentDescription(avatarLabel) and isEnabled(),
            5_000,
        )
    }

    @Test
    fun keyboardCheckKeepsFocusAndBoundsWhilePendingAndAfterFailure() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val auth = app.authentication as TestAuthentication
        val previousState = auth.state.value
        val previousWorkspaces = auth.available
        val previousMemberships = auth.membershipsAction
        val response = CompletableDeferred<Unit>()
        val requests = AtomicInteger()
        val check = compose.onNodeWithText(app.getString(R.string.auth_check_workspace))
        val signOut = compose.onNodeWithText(app.getString(R.string.auth_sign_out))
        try {
            compose.runOnIdle {
                auth.available = emptyList()
                auth.state.value = testAuthenticationState(workspace = null)
            }
            compose.waitUntilExactlyOneExists(
                hasText(app.getString(R.string.auth_no_workspace)),
                5_000,
            )
            compose.runOnIdle {
                auth.membershipsAction = {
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
            assertEquals(bounds, check.getUnclippedBoundsInRoot())
            signOut.assertIsEnabled()
            compose.onNodeWithText(app.getString(R.string.auth_checking_workspace)).assertExists()
            check.performKeyInput { pressKey(Key.Enter) }

            response.complete(Unit)
            compose.waitUntilExactlyOneExists(
                hasText(app.getString(R.string.auth_check_failed)),
                5_000,
            )
            check.assertIsFocused().assertIsEnabled()
            assertEquals(bounds, check.getUnclippedBoundsInRoot())
            assertEquals(1, requests.get())
        } finally {
            response.complete(Unit)
            compose.runOnIdle {
                auth.membershipsAction = previousMemberships
                auth.available = previousWorkspaces
                auth.state.value = previousState
            }
        }
    }

    @Test
    fun inPlaceCheckFailureKeepsTheSignOutConfirmationForTheSameSession() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val auth = app.authentication as TestAuthentication
        val check = CompletableDeferred<Unit>()
        val restartedCheck = CompletableDeferred<Unit>()
        val confirmation = compose.onNodeWithText(app.getString(R.string.settings_sign_out_title))
        val empty = app.getString(R.string.auth_no_workspace)
        val replacementWorkspaces = auth.available
        val replacementWorkspace = replacementWorkspaces.last()
        try {
            compose.runOnIdle {
                val base = testAuthenticationState(workspace = null)
                auth.available = emptyList()
                auth.state.value =
                    base.copy(
                        session = base.session?.copy(choosingWorkspace = true),
                        complete = false,
                    )
            }
            compose.waitUntilExactlyOneExists(hasText(empty), 5_000)
            compose.runOnIdle {
                auth.membershipsAction = {
                    if (auth.state.value.complete) restartedCheck.complete(Unit)
                    check.await()
                    error("Workspace check failed")
                }
            }
            compose.onNodeWithText(app.getString(R.string.auth_check_workspace)).performClick()
            compose
                .onNodeWithText(app.getString(R.string.auth_checking_workspace))
                .assertIsDisplayed()
            compose.onNodeWithText(app.getString(R.string.auth_sign_out)).performClick()
            confirmation.assertIsDisplayed()

            compose.runOnIdle { auth.state.value = auth.state.value.copy(complete = true) }
            compose.waitUntil(5_000) { restartedCheck.isCompleted }
            confirmation.assertIsDisplayed()

            check.complete(Unit)
            compose.waitUntilExactlyOneExists(
                hasText(app.getString(R.string.auth_check_failed)),
                5_000,
            )
            confirmation.assertIsDisplayed()

            compose.runOnIdle {
                auth.available = replacementWorkspaces
                auth.membershipsAction = { auth.available }
                auth.state.value = testAuthenticationState("user-b", "session-b", workspace = null)
            }
            compose.waitUntilExactlyOneExists(hasText(replacementWorkspace.name), 5_000)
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
        compose.mainClock.autoAdvance = false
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
