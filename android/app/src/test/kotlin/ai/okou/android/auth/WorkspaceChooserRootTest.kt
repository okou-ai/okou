package ai.okou.android.auth

import ai.okou.android.MainActivity
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.withKeyboardInput
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val CURRENT_WORKSPACE = "Workspace A"
private const val TARGET_WORKSPACE = "Workspace for international customer support and operations"

class WorkspaceChooserApplication : TestOkouApplication() {
    override fun createAuthentication(): Authentication =
        TestAuthentication().apply {
            available =
                (0..23).map { WorkspaceMembership("before-$it", "Workspace $it", "org:member") } +
                    listOf(
                        WorkspaceMembership("org-a", CURRENT_WORKSPACE, "org:member"),
                        WorkspaceMembership("org-b", TARGET_WORKSPACE, "org:member"),
                    ) +
                    (24..47).map { WorkspaceMembership("after-$it", "Workspace $it", "org:member") }
        }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w360dp-h480dp-mdpi",
    application = WorkspaceChooserApplication::class,
)
class WorkspaceChooserRootTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun settingsOpensOnTheCurrentWorkspaceAndRestoresTheTrigger() =
        compose.withKeyboardInput(recreate = true) {
            waitAvatar(CURRENT_WORKSPACE)
            compose.onNodeWithContentDescription("Settings").performClick()
            // The row under the Workspace header, not the option in its menu.
            val trigger = compose.onNode(hasText(CURRENT_WORKSPACE) and !isSelectable())
            trigger.focusAndEnter()

            val current = awaitCurrentOption()
            val target = option(TARGET_WORKSPACE)
            current.assertIsDisplayed().assertIsFocused().assertIsSelected()
            option("Workspace 0").assertIsNotDisplayed()
            current.press(Key.DirectionDown)
            target.assertIsFocused().assertIsNotSelected()
            current.assertIsSelected()
            target.press(Key.DirectionUp)
            current.assertIsFocused().press(Key.Enter)

            compose.onNodeWithText(label(R.string.auth_switch_workspace)).assertDoesNotExist()
            trigger.assertIsFocused()
        }

    @Test
    fun pendingKeepsTheRowWidthAndFailureStaysVisibleWithKeyboardFocus() =
        compose.withKeyboardInput(recreate = true) {
            val allowFailure = CompletableDeferred<Unit>()
            val avatar = waitAvatar(CURRENT_WORKSPACE)
            val authentication = auth()
            val select = authentication.selectAction
            var attempts = 0
            compose.runOnIdle {
                authentication.selectAction = { session, id ->
                    if (++attempts == 1) {
                        allowFailure.await()
                        error("Fixture rejected activation")
                    }
                    select(session, id)
                }
            }
            try {
                avatar.focusAndEnter()
                val current = awaitCurrentOption()
                val target = option(TARGET_WORKSPACE)
                current.assertIsFocused().press(Key.DirectionDown)
                val targetLabel = compose.onNodeWithText(TARGET_WORKSPACE, useUnmergedTree = true)
                val initialBounds = targetLabel.getUnclippedBoundsInRoot()

                target.assertIsFocused().press(Key.Enter)
                compose.waitUntilExactlyOneExists(
                    hasContentDescription(label(R.string.auth_switch_workspace_pending)),
                    5_000,
                )
                current.assertIsSelected().assertIsNotEnabled()
                target.assertIsNotSelected().assertIsNotEnabled()
                val pendingBounds = targetLabel.getUnclippedBoundsInRoot()
                assertEquals(
                    initialBounds.right - initialBounds.left,
                    pendingBounds.right - pendingBounds.left,
                )

                allowFailure.complete(Unit)
                val message = label(R.string.auth_switch_workspace_failed)
                waitText(message)
                compose.onNodeWithText(message).assertIsDisplayed()
                option("Workspace 47").assertIsNotDisplayed()
                current.assertIsSelected()
                target.assertIsFocused().press(Key.Enter)

                waitAvatar(TARGET_WORKSPACE).assertIsFocused()
                compose.runOnIdle { assertEquals(2, attempts) }
            } finally {
                allowFailure.complete(Unit)
                compose.runOnUiThread { authentication.selectAction = select }
            }
        }

    @Test
    fun chooserRefreshesPendingInvitationsJoinsAndCreatesWorkspaces() {
        val avatar = waitAvatar(CURRENT_WORKSPACE)
        val authentication = auth()
        val previousAvailable = authentication.available
        val previousInvitations = authentication.pendingInvitationsList
        val previousCanCreate = authentication.canCreateWorkspaceValue
        val previousAccept = authentication.acceptInvitationAction
        val previousCreate = authentication.createWorkspaceAction
        val invitation =
            WorkspaceInvitation("inv-chooser", "org-joined", "Joined Team", "org:member")
        try {
            compose.runOnIdle {
                authentication.available =
                    listOf(
                        WorkspaceMembership("org-a", CURRENT_WORKSPACE, "org:member"),
                        WorkspaceMembership("org-b", TARGET_WORKSPACE, "org:member"),
                    )
                authentication.pendingInvitationsList = listOf(invitation)
                authentication.canCreateWorkspaceValue = true
            }
            avatar.performClick()
            waitText("Joined Team")
            compose.onNodeWithText(label(R.string.auth_join_workspace)).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.auth_create_workspace)).assertIsDisplayed()

            var failJoin = true
            compose.runOnIdle {
                authentication.acceptInvitationAction = { session, id ->
                    if (failJoin) error("Join failed")
                    previousAccept(session, id)
                }
            }
            compose.onNodeWithText("Joined Team").performClick()
            waitText(label(R.string.auth_join_workspace_failed))

            compose.runOnIdle { failJoin = false }
            compose.onNodeWithText("Joined Team").performClick()
            waitAvatar("Joined Team").performClick()
            waitText(label(R.string.auth_create_workspace))
            compose.onNodeWithText(label(R.string.auth_create_workspace)).performClick()
            waitAvatar(label(R.string.auth_default_workspace_name))
        } finally {
            compose.runOnUiThread {
                authentication.available = previousAvailable
                authentication.pendingInvitationsList = previousInvitations
                authentication.canCreateWorkspaceValue = previousCanCreate
                authentication.acceptInvitationAction = previousAccept
                authentication.createWorkspaceAction = previousCreate
            }
        }
    }

    private fun auth() =
        (compose.activity.application as TestOkouApplication).authentication as TestAuthentication

    private fun option(name: String) = compose.onNode(hasText(name) and isSelectable())

    private fun awaitCurrentOption() =
        option(CURRENT_WORKSPACE).also {
            compose.waitUntilExactlyOneExists(
                hasText(CURRENT_WORKSPACE) and isSelectable() and isFocused(),
                5_000,
            )
        }

    private fun label(resource: Int) = compose.activity.getString(resource)

    private fun waitText(text: String) = compose.waitUntilExactlyOneExists(hasText(text), 5_000)

    private fun waitAvatar(name: String): SemanticsNodeInteraction {
        val desc = "${label(R.string.auth_switch_workspace)}, $name"
        compose.waitUntilExactlyOneExists(hasContentDescription(desc) and isEnabled(), 5_000)
        return compose.onNodeWithContentDescription(desc)
    }

    private fun SemanticsNodeInteraction.press(key: Key) = performKeyInput { pressKey(key) }

    private fun SemanticsNodeInteraction.focusAndEnter() =
        performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused().press(Key.Enter)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
class WorkspaceChooserRefreshTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun chooserRefreshesOnceWhenWorkspaceBecomesReadyAfterOpening() {
        val workspaces = listOf(WorkspaceMembership("org-a", CURRENT_WORKSPACE, "org:member"))
        var canSwitch by mutableStateOf(false)
        var generation by mutableIntStateOf(1)
        val openedGenerations = mutableListOf<Int>()
        compose.setContent {
            val currentGeneration = generation
            OkouTheme(false) {
                WorkspaceChooser(
                    currentId = "org-a",
                    memberships = workspaces,
                    workspaceSwitch = null,
                    canSwitch = canSwitch,
                    chooseWorkspace = {},
                    dismiss = {},
                    onOpen = { openedGenerations += currentGeneration },
                )
            }
        }

        compose.runOnIdle { assertEquals(emptyList<Int>(), openedGenerations) }

        compose.runOnIdle {
            generation = 2
            canSwitch = true
        }
        compose.runOnIdle { assertEquals(listOf(2), openedGenerations) }

        compose.runOnIdle { generation = 3 }
        compose.runOnIdle { assertEquals(listOf(2), openedGenerations) }
    }
}
