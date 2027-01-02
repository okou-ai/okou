package ai.okou.android.auth

import ai.okou.android.OkouTheme
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h640dp-mdpi", fontScale = 1.5f)
internal class SessionEntryScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun invitationsLeadThePickerAndRemainReachableAfterAFailedJoin() {
        val choices =
            EntryWorkspaces(
                listOf(WorkspaceMembership("work", "Design", "org:member")),
                listOf(WorkspaceInvitation("invite", "new", "Customer support", "org:member")),
                canCreateWorkspace = true,
            )
        val picker =
            SessionEntryState(
                stage = SessionStage.ChooseWorkspace,
                entryPageGeneration = 1,
                choices = choices,
                working = false,
                checkingWorkspace = false,
                entryFailure = null,
                entryReadFailed = false,
                retrying = false,
                signingOut = false,
            )
        var state by mutableStateOf(picker)
        val attempts = mutableListOf<String>()
        compose.setContent {
            OkouTheme {
                SessionEntryScreen(
                    state,
                    retry = {},
                    chooseWorkspace = {},
                    signOut = {},
                    acceptInvitation = {
                        attempts += it
                        state = picker.copy(stage = SessionStage.LoadingWorkspace, working = true)
                    },
                )
            }
        }

        val join = compose.onNodeWithText("Join Customer support")
        val member = compose.onNodeWithText("Design")
        val create = compose.onNodeWithText("Create workspace")
        val signOut = compose.onNodeWithText("Sign out")
        assertTrue(join.getUnclippedBoundsInRoot().bottom <= member.getUnclippedBoundsInRoot().top)
        assertTrue(
            member.getUnclippedBoundsInRoot().bottom <= create.getUnclippedBoundsInRoot().top,
        )
        assertTrue(
            create.getUnclippedBoundsInRoot().bottom <= signOut.getUnclippedBoundsInRoot().top,
        )
        join.performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("Preparing workspace…").assertIsDisplayed()
        compose.runOnIdle { state = picker.copy(entryFailure = SessionEntryFailure.Join) }
        compose
            .onNodeWithText("Couldn’t join this workspace.")
            .performScrollTo()
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            )
        join.performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("invite", "invite"), attempts) }
    }
}
