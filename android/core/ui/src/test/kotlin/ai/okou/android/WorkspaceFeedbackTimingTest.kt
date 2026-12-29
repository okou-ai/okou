package ai.okou.android

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class WorkspaceFeedbackTimingTest : CoreUiActivityFixture() {

    @Test
    fun aDirectPanelFailurePreemptsAResultAndWaitsBehindAnEarlierFailure() {
        val snackbar = SnackbarHostState()
        val fail = mutableStateOf(false)
        compose.setContent {
            OkouTheme { WorkspaceFeedbackHost(snackbar, Modifier) }
            LaunchedEffect(snackbar) { snackbar.showFeedbackResult("Saved") }
            if (fail.value) {
                LaunchedEffect(snackbar) { snackbar.showFeedbackFailure("Could not open") }
                LaunchedEffect(snackbar) { snackbar.showFeedbackFailure("Could not refresh") }
            }
        }
        val result = compose.onNodeWithText("Saved").assertIsDisplayed()
        compose.runOnIdle { fail.value = true }
        val first = compose.onNodeWithText("Could not open").assertIsDisplayed()
        val second = compose.onNodeWithText("Could not refresh")
        result.assertDoesNotExist()
        second.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(5_300)
        first.assertDoesNotExist()
        second.assertIsDisplayed()
        compose.mainClock.advanceTimeBy(5_300)
        second.assertDoesNotExist()
        result.assertDoesNotExist()
    }

    @Test
    fun focusedDismissibleSnackbarRestoresPaneFocusOnTimeout() =
        testFocusedUndoSnackbar { dismiss, restored ->
            compose.mainClock.advanceTimeBy(5_500)
            dismiss.assertDoesNotExist()
            compose.onNodeWithTag("pane_target").assertIsFocused()
            assertEquals(listOf("thread-1"), restored)
        }

    @Test
    fun focusedDismissibleSnackbarRestoresPaneFocusOnDismissActivation() =
        testFocusedUndoSnackbar { dismiss, restored ->
            dismiss.performKeyInput { pressKey(Key.Enter) }
            dismiss.assertDoesNotExist()
            compose.onNodeWithTag("pane_target").assertIsFocused()
            assertEquals(listOf("thread-1"), restored)
        }

    @Test
    fun movingFocusOutOfSnackbarBeforeTimeoutPreservesManualFocus() =
        testFocusedUndoSnackbar(includeOtherTarget = true) { dismiss, restored ->
            val other = compose.onNodeWithTag("other_target")
            other.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            compose.mainClock.advanceTimeBy(5_500)
            dismiss.assertDoesNotExist()
            other.assertIsFocused()
            assertEquals(emptyList<String?>(), restored)
        }

    private fun testFocusedUndoSnackbar(
        includeOtherTarget: Boolean = false,
        verify: (dismiss: SemanticsNodeInteraction, restored: List<String?>) -> Unit,
    ) =
        compose.withKeyboardInput(recreate = true) {
            val snackbar = SnackbarHostState()
            val restored = mutableListOf<String?>()
            compose.setContent {
                val paneFocus = remember { FocusRequester() }
                OkouTheme {
                    Column {
                        val modifier = Modifier.focusRequester(paneFocus).testTag("pane_target")
                        Button({}, modifier) { Text("Pane") }
                        if (includeOtherTarget)
                            Button({}, Modifier.testTag("other_target")) { Text("Other") }
                        WorkspaceFeedbackHost(snackbar, Modifier) { threadId ->
                            restored += threadId
                            paneFocus.requestFocus()
                        }
                    }
                }
                LaunchedEffect(snackbar) { snackbar.showSnackbar(undoSnackbar("thread-1")) }
            }

            val dismiss = compose.onNodeWithContentDescription("Dismiss")
            dismiss.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            verify(dismiss, restored)
        }

    private fun undoSnackbar(threadId: String): ChatFeedbackSnackbar =
        ChatFeedbackSnackbar(
            mutableStateOf(
                ChatFeedbackContent("Chat archived", "Undo", enabled = true, showDismiss = true),
            ),
            UndoSnackbarTime(),
            undoThreadId = threadId,
        )
}
