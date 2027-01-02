package ai.okou.android.auth

import ai.okou.android.OkouTheme
import ai.okou.android.designsystem.foundations.OkouDarkColors
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h800dp-mdpi")
internal class WorkspaceChooserTest {
    @get:Rule val compose = createComposeRule()

    private fun SemanticsNodeInteraction.textLayoutResult(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        return layouts.single()
    }

    @Test
    fun openChooserRefreshesOnceAndEnablesJoinWhenWorkspaceBecomesReady() {
        val workspaces = listOf(WorkspaceMembership("org-a", "Workspace A", "org:member"))
        val invitation = WorkspaceInvitation("inv", "org-b", "New Team", "org:member")
        var canSwitch by mutableStateOf(false)
        var generation by mutableIntStateOf(1)
        val openedGenerations = mutableListOf<Int>()
        compose.setContent {
            val currentGeneration = generation
            OkouTheme(dark = true) {
                WorkspaceChooser(
                    currentId = "org-a",
                    choices = EntryWorkspaces(workspaces, listOf(invitation), false),
                    workspaceSwitch = null,
                    canSwitch = canSwitch,
                    chooseWorkspace = {},
                    dismiss = {},
                    onOpen = { openedGenerations += currentGeneration },
                )
            }
        }
        val join = compose.onNodeWithText("Join", useUnmergedTree = true)
        assertEquals(
            OkouDarkColors.scheme.onSurface.copy(alpha = 0.38f),
            join.textLayoutResult().layoutInput.style.color,
        )
        compose.runOnIdle { assertEquals(emptyList<Int>(), openedGenerations) }
        compose.runOnIdle {
            generation = 2
            canSwitch = true
        }
        assertEquals(
            OkouDarkColors.tokens.brandTextHover,
            join.textLayoutResult().layoutInput.style.color,
        )
        compose.runOnIdle { assertEquals(listOf(2), openedGenerations) }
        compose.runOnIdle { generation = 3 }
        compose.runOnIdle { assertEquals(listOf(2), openedGenerations) }
    }

    @Test
    fun onlyTheAttemptedTargetShowsFailureUntilTheChooserCloses() {
        val choices =
            EntryWorkspaces(
                listOf(WorkspaceMembership("a", "Alpha", "org:member")),
                listOf(WorkspaceInvitation("inv", "b", "Beta", "org:member")),
                canCreateWorkspace = true,
            )
        var expanded by mutableStateOf(true)
        var switching by mutableStateOf<WorkspaceSwitch?>(null)
        compose.setContent {
            OkouTheme {
                WorkspaceChooser(
                    currentId = "a",
                    choices = choices,
                    workspaceSwitch = switching,
                    canSwitch = true,
                    chooseWorkspace = {},
                    dismiss = { expanded = false },
                    acceptInvitation = {
                        switching =
                            WorkspaceSwitch(
                                invitationTargetKey(it.id),
                                kind = WorkspaceSwitchKind.Join,
                            )
                    },
                    expanded = expanded,
                )
            }
        }
        val current = compose.onNodeWithText("Alpha")
        val join = compose.onNodeWithText("Beta")
        val create = compose.onNodeWithText("Create workspace")
        current.assertIsSelected()
        assertTrue(current.getUnclippedBoundsInRoot().bottom <= join.getUnclippedBoundsInRoot().top)
        assertTrue(join.getUnclippedBoundsInRoot().bottom <= create.getUnclippedBoundsInRoot().top)
        join.performClick()
        compose.onNodeWithContentDescription("Joining workspace…").assertIsDisplayed()
        current.assertIsNotEnabled()
        create.assertIsNotEnabled()
        join.assertIsNotEnabled()

        compose.runOnIdle { switching = WorkspaceSwitch("other", failed = true) }
        compose.onNodeWithText("Couldn’t switch to this workspace.").assertDoesNotExist()
        compose.runOnIdle {
            switching =
                WorkspaceSwitch(
                    invitationTargetKey("inv"),
                    failed = true,
                    kind = WorkspaceSwitchKind.Join,
                )
        }
        val failure = compose.onNodeWithText("Couldn’t join this workspace.")
        failure.assertIsDisplayed()
        join.assertIsEnabled()
        current.performClick()
        compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
        compose.runOnIdle { expanded = true }
        join.assertIsDisplayed()
        failure.assertDoesNotExist()
    }
}
