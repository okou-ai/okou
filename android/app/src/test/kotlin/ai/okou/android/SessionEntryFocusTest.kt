package ai.okou.android

import ai.okou.android.auth.SessionEntryFailure
import ai.okou.android.auth.SessionEntryScreen
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.SessionUiState
import ai.okou.android.auth.WorkspaceMembership
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h640dp")
internal class SessionEntryFocusTest : ActivityComposeFixture() {
    private var mode by mutableStateOf(InputMode.Keyboard)
    private var windowFocused by mutableStateOf(true)
    private lateinit var focus: FocusManager
    private val picker =
        SessionUiState(
            generation = 1,
            stage = SessionStage.ChooseWorkspace,
            memberships = List(18) { WorkspaceMembership("id-$it", "Team $it", "org:member") },
        )
    private var state by mutableStateOf(picker)

    private fun render() {
        val input = testInputModeManager({ mode })
        compose.setOkouContent {
            focus = LocalFocusManager.current
            val window = LocalWindowInfo.current
            CompositionLocalProvider(
                LocalInputModeManager provides input,
                LocalWindowInfo provides
                    object : WindowInfo by window {
                        override val isWindowFocused: Boolean
                            get() = windowFocused
                    },
            ) {
                SessionEntryScreen(
                    state,
                    retry = {},
                    chooseWorkspace = {
                        state = SessionUiState(2, SessionStage.LoadingWorkspace, working = true)
                    },
                    signOut = {},
                )
            }
        }
    }

    @Test
    fun failedSelectionRestoresTheKeyboardRow() = compose.withKeyboardInput {
        render()
        val row = text("Team 15").performScrollTo().focus(assertSuccess = false)
        row.assertIsFocused().press(Key.Enter)
        text("Preparing workspace…").assertIsDisplayed()
        compose.runOnIdle {
            state = picker.copy(generation = 3, entryFailure = SessionEntryFailure.Selection)
        }
        row.assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun touchDuringSelectionKeepsTheReadingPositionWithoutReplayingFocus() =
        compose.withKeyboardInput {
            render()
            val row = text("Team 15").performScrollTo().focus(assertSuccess = false)
            val top = row.assertIsDisplayed().assertIsFocused().bounds().top
            row.press(Key.Enter)
            text("Preparing workspace…").assertIsDisplayed()
            compose.runOnIdle { mode = InputMode.Touch }
            compose.runOnIdle {
                state = picker.copy(generation = 3, entryFailure = SessionEntryFailure.Selection)
            }
            assertEquals(top, row.assertIsDisplayed().assertIsNotFocused().bounds().top)
            compose.runOnIdle { mode = InputMode.Keyboard }
            row.assertIsNotFocused()
            text("Sign out").assertIsNotFocused()
        }

    @Test
    fun signOutCancellationChecksModeWhenTheWindowReturns() = compose.withKeyboardInput {
        render()
        val signOut = text("Sign out").performScrollTo().focus(assertSuccess = false)
        signOut.assertIsFocused().press(Key.Enter)
        text("Sign out of Okou?").assertIsDisplayed()
        compose.runOnIdle {
            windowFocused = false
            focus.clearFocus(force = true)
        }
        text("Cancel").performTouchInput { click() }
        text("Sign out of Okou?").assertDoesNotExist()
        compose.runOnIdle {
            mode = InputMode.Touch
            windowFocused = true
        }
        signOut.assertIsNotFocused()
        compose.runOnIdle { mode = InputMode.Keyboard }
        signOut.assertIsNotFocused()
    }
}
