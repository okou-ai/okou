package ai.okou.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import org.junit.Assert.assertTrue
import org.junit.Test

internal class InboxAndQueueReturnFocusTest : WorkspaceReturnFocusFixture() {
    // Keep the rule's touch window to prevent automatic focus on Filter or the timeline.
    // LocalInputModeManager drives the opening and return modes independently.
    private var mode by mutableStateOf(InputMode.Touch)
    private val project = hasText("Research") and inTag("chat_list")
    private val chat = hasChatRow()
    private val filter = hasTestTag("chat_list_filter")

    private fun openTrigger(target: SemanticsMatcher, row: Boolean) {
        val trigger = awaitMatch(target).assertIsDisplayed()
        if (mode == InputMode.Keyboard) {
            trigger
                .focus(assertSuccess = false)
                .assertIsFocused()
                .press(if (row) Key.Menu else Key.Enter)
        } else {
            trigger.assertIsNotFocused()
            if (row) trigger.performSemanticsAction(SemanticsActions.OnLongClick)
            else trigger.performClick()
        }
    }

    private fun assertReturn(target: SemanticsMatcher, returnMode: InputMode) {
        if (returnMode == InputMode.Keyboard) {
            awaitMatch(target and isFocused()).assertIsDisplayed()
        } else {
            node(target).assertIsDisplayed().assertIsNotFocused()
            onIdle { mode = InputMode.Keyboard }
            node(target).assertIsNotFocused()
        }
    }

    private fun checkMenuReturn(
        target: SemanticsMatcher,
        openPanel: () -> Unit = {},
        dismiss: (InputMode) -> Unit = { dismissMenu(it) },
    ) {
        ChatListApiFixture().use { api ->
            withWorkspaceApp(api, { mode }, includeManage = true) { focus ->
                waitExists(project)
                waitExists(chat)
                for ((openMode, returnMode) in modeCombinations) {
                    onIdle {
                        focus.clearFocus(force = true)
                        mode = openMode
                    }
                    openTrigger(target, row = target != filter)
                    waitTag("workspace_popup")
                    openPanel()
                    node(target).assertIsNotFocused()
                    onIdle { mode = returnMode }
                    dismiss(returnMode)
                    assertReturn(target, returnMode)
                }
            }
        }
    }

    @Test fun projectMenuReturnsToItsRow() = checkMenuReturn(project)

    @Test fun chatMenuReturnsToItsRow() = checkMenuReturn(chat)

    @Test
    fun projectRenameReturnsToItsRow() =
        checkMenuReturn(
            project,
            openPanel = { text("Rename").performClick() },
            dismiss = { cancelPanel(hasContentDescription("Project name")) },
        )

    @Test
    fun projectDeleteCancellationReturnsToItsRow() =
        checkMenuReturn(
            project,
            openPanel = { text("Delete project").performClick() },
            dismiss = { cancelPanel(hasText("Delete project?")) },
        )

    @Test
    fun filterCreationCancellationReturnsToFilter() =
        checkMenuReturn(
            filter,
            openPanel = { text("New project").performClick() },
            dismiss = { cancelPanel(hasContentDescription("Project name")) },
        )

    @Test
    fun chatManagementReturnsToItsRow() =
        checkMenuReturn(
            chat,
            openPanel = {
                text("Manage chat").performClick()
                waitExists(hasText("Rename"))
            },
            dismiss = {
                dismissByDragHandle()
                waitGone(hasText("Rename"))
            },
        )

    @Test
    fun chatRenameReturnsToItsRow() =
        checkMenuReturn(
            chat,
            openPanel = { clickThrough("Manage chat", "Rename") },
            dismiss = { cancelPanel(hasContentDescription("Chat title")) },
        )

    @Test
    fun chatDeleteCancellationReturnsToItsRow() =
        checkMenuReturn(
            chat,
            openPanel = { clickThrough("Manage chat", "Delete chat") },
            dismiss = { cancelPanel(hasText("Delete chat?")) },
        )

    private fun cancelPanel(content: SemanticsMatcher) {
        awaitMatch(content).assertIsDisplayed()
        text("Cancel").performClick()
        waitGone(content)
    }

    @Test fun moveFromTouchToTouch() = checkMove(InputMode.Touch, InputMode.Touch)

    @Test fun moveFromTouchToKeyboard() = checkMove(InputMode.Touch, InputMode.Keyboard)

    @Test fun moveFromKeyboardToTouch() = checkMove(InputMode.Keyboard, InputMode.Touch)

    @Test fun moveFromKeyboardToKeyboard() = checkMove(InputMode.Keyboard, InputMode.Keyboard)

    private fun checkMove(openMode: InputMode, returnMode: InputMode) {
        ChatListApiFixture().use { api ->
            api.installProjectMoveCommand()
            mode = openMode
            withWorkspaceApp(api, { mode }, includeManage = true) {
                waitExists(project)
                openTrigger(chat, row = true)
                clickThrough("Manage chat", "Move to project")
                val choose =
                    awaitMatch(hasText("Research") and hasAnyAncestor(isDialog())).clickAction()
                // Change mode after dispatch but before Compose can place the destination.
                onIdle {
                    assertTrue(choose())
                    mode = returnMode
                }
                waitGone(chat)
                node(project).assert(keyDefined(SemanticsActions.Expand))
                assertReturn(project, returnMode)
            }
        }
    }
}
