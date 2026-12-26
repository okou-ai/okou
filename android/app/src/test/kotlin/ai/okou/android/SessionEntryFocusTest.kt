package ai.okou.android

import ai.okou.android.auth.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h640dp")
internal class SessionEntryFocusTest : ActivityComposeFixture() {
    private val modeCombinations =
        listOf(
            InputMode.Keyboard to InputMode.Keyboard,
            InputMode.Keyboard to InputMode.Touch,
            InputMode.Touch to InputMode.Keyboard,
            InputMode.Touch to InputMode.Touch,
        )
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

    private fun render(
        includeExternalEditor: Boolean = false,
        onSignOut: () -> Unit = {},
    ) {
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
                val entry: @Composable () -> Unit = {
                    SessionEntryScreen(
                        state,
                        retry = {},
                        chooseWorkspace = {
                            state = SessionUiState(2, SessionStage.LoadingWorkspace, working = true)
                        },
                        signOut = onSignOut,
                    )
                }
                if (includeExternalEditor) {
                    Column(Modifier.fillMaxSize()) {
                        val draftState = rememberTextFieldState("Draft note")
                        OkouOutlinedTextField(
                            state = draftState,
                            label = "Draft",
                            modifier = Modifier.fillMaxWidth().testTag("external_editor"),
                        )
                        Box(Modifier.weight(1f).fillMaxWidth()) { entry() }
                    }
                } else {
                    entry()
                }
            }
        }
    }

    @Test
    fun failedSelectionRestoresTheKeyboardRow() = compose.withKeyboardInput {
        render()
        val row = text("Team 15").performScrollTo().focus(assertSuccess = false)
        row.assertIsFocused().press(Key.Enter)
        text("Preparing workspace…").assertIsDisplayed()
        onIdle {
            state = picker.copy(generation = 3, entryFailure = SessionEntryFailure.Selection)
        }
        row.assertDisplayedAndFocused()
    }

    @Test
    fun touchDuringSelectionKeepsTheReadingPositionWithoutReplayingFocus() =
        compose.withKeyboardInput {
            render()
            val row = text("Team 15").performScrollTo().focus(assertSuccess = false)
            val top = row.assertDisplayedAndFocused().bounds().top
            row.press(Key.Enter)
            text("Preparing workspace…").assertIsDisplayed()
            onIdle { mode = InputMode.Touch }
            onIdle {
                state = picker.copy(generation = 3, entryFailure = SessionEntryFailure.Selection)
            }
            assertEquals(top, row.assertIsDisplayed().assertIsNotFocused().bounds().top)
            onIdle { mode = InputMode.Keyboard }
            row.assertIsNotFocused()
            text("Sign out").assertIsNotFocused()
        }

    @Test
    fun touchWorkspaceSelectionUsesReturnModeAndRetiresMissingRow() = compose.withKeyboardInput {
        render()
        val row = text("Team 15").performScrollTo()
        val top = row.assertIsDisplayed().bounds().top

        // Touch open -> Keyboard return restores focus to the failed workspace row.
        onIdle {
            focus.clearFocus(force = true)
            mode = InputMode.Touch
        }
        row.assertIsNotFocused().performClick()
        text("Preparing workspace…").assertIsDisplayed()
        onIdle { mode = InputMode.Keyboard }
        onIdle {
            state = picker.copy(generation = 3, entryFailure = SessionEntryFailure.Selection)
        }
        assertEquals(top, row.assertDisplayedAndFocused().bounds().top)

        // Missing origin retires the pending return so later reappearance cannot replay it.
        onIdle {
            focus.clearFocus(force = true)
            mode = InputMode.Touch
        }
        row.performClick()
        text("Preparing workspace…").assertIsDisplayed()
        onIdle { mode = InputMode.Keyboard }
        onIdle {
            state =
                picker.copy(
                    generation = 4,
                    memberships = picker.memberships.filterNot { it.id == "id-15" },
                    entryFailure = SessionEntryFailure.Selection,
                )
        }
        text("Team 15").assertDoesNotExist()
        onIdle { state = picker.copy(generation = 5, entryFailure = SessionEntryFailure.Selection) }
        text("Team 15").performScrollTo().assertIsNotFocused()
    }

    @Test
    fun signOutCancellationChecksModeWhenTheWindowReturns() = compose.withKeyboardInput {
        render()
        val signOut = text("Sign out").performScrollTo().focus(assertSuccess = false)
        signOut.assertIsFocused().press(Key.Enter)
        text("Sign out of Okou?").assertIsDisplayed()
        onIdle {
            windowFocused = false
            focus.clearFocus(force = true)
        }
        text("Cancel").performTouchInput { click() }
        text("Sign out of Okou?").assertDoesNotExist()
        onIdle {
            mode = InputMode.Touch
            windowFocused = true
        }
        signOut.assertIsNotFocused()
        onIdle { mode = InputMode.Keyboard }
        signOut.assertIsNotFocused()
    }

    @Test
    fun signOutCancellationCoversAllInputModesAndDelayedWindowReadiness() =
        compose.withKeyboardInput {
            render()
            val signOut = text("Sign out").performScrollTo()
            val top = signOut.assertIsDisplayed().bounds().top

            for ((openMode, returnMode) in modeCombinations) {
                onIdle {
                    windowFocused = true
                    focus.clearFocus(force = true)
                    mode = openMode
                }
                if (openMode == InputMode.Keyboard) {
                    signOut.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
                } else {
                    signOut.assertIsNotFocused().performClick()
                }
                text("Sign out of Okou?").assertIsDisplayed()

                // Delay window focus across dismissal and switch to the return mode before ready.
                onIdle { windowFocused = false }
                text("Cancel").performClick()
                text("Sign out of Okou?").assertDoesNotExist()
                signOut.assertIsNotFocused()
                onIdle { mode = returnMode }
                signOut.assertIsNotFocused()
                onIdle { windowFocused = true }

                assertEquals(top, signOut.assertIsDisplayed().bounds().top)
                if (returnMode == InputMode.Keyboard) {
                    signOut.assertIsFocused()
                } else {
                    signOut.assertIsNotFocused()
                    onIdle { mode = InputMode.Keyboard }
                    signOut.assertIsNotFocused()
                }
            }
        }

    @Test
    fun signOutReturnRetiresWhenConfirmedOriginDisappearsOrAccountChanges() =
        compose.withKeyboardInput {
            var signOutCalls = 0
            render(
                onSignOut = {
                    signOutCalls++
                    state = state.copy(signingOut = true)
                },
            )
            val signOut = text("Sign out").performScrollTo()

            // Confirming sign-out retires cancel focus even if sign-out fails on the same page.
            onIdle {
                focus.clearFocus(force = true)
                mode = InputMode.Touch
            }
            signOut.performClick()
            text("Sign out of Okou?").assertIsDisplayed()
            onIdle { mode = InputMode.Keyboard }
            node(hasText("Sign out") and hasAnyAncestor(isDialog())).performClick()
            text("Sign out of Okou?").assertDoesNotExist()
            onIdle { assertEquals(1, signOutCalls) }
            onIdle {
                state =
                    picker.copy(
                        generation = 2,
                        signingOut = false,
                        entryFailure = SessionEntryFailure.SignOut,
                    )
            }
            signOut.performScrollTo().assertIsNotFocused()

            // Leaving to a stage without Sign out retires a pending confirmation and return.
            onIdle {
                windowFocused = true
                mode = InputMode.Touch
            }
            signOut.performClick()
            text("Sign out of Okou?").assertIsDisplayed()
            onIdle {
                windowFocused = false
                state =
                    SessionUiState(
                        generation = 3,
                        stage = SessionStage.LoadingWorkspace,
                        working = true,
                        entryPageGeneration = picker.entryPageGeneration,
                    )
            }
            text("Sign out of Okou?").assertDoesNotExist()
            onIdle {
                mode = InputMode.Keyboard
                state = picker.copy(generation = 4)
                windowFocused = true
            }
            text("Sign out of Okou?").assertDoesNotExist()
            signOut.performScrollTo().assertIsNotFocused()

            // Account replacement (new entryPageGeneration) retires a delayed cancel return.
            onIdle {
                windowFocused = true
                mode = InputMode.Touch
            }
            signOut.performClick()
            text("Sign out of Okou?").assertIsDisplayed()
            onIdle { windowFocused = false }
            text("Cancel").performClick()
            onIdle {
                mode = InputMode.Keyboard
                state = picker.copy(generation = 10, entryPageGeneration = 10)
                windowFocused = true
            }
            signOut.performScrollTo().assertIsNotFocused()
        }

    @Test
    fun touchSignOutCancelPreservesExternalEditorFocusAndSelection() = compose.withKeyboardInput {
        render(includeExternalEditor = true)
        onIdle { mode = InputMode.Touch }
        val editor = tag("external_editor")
        editor.performClick().assertIsFocused()
        editor.performTextInputSelection(TextRange(2, 7))
        assertEquals(TextRange(2, 7), editor.selectionRange())

        val signOut = text("Sign out").performScrollTo()
        signOut.performClick()
        text("Sign out of Okou?").assertIsDisplayed()
        onIdle { windowFocused = false }
        text("Cancel").performClick()
        text("Sign out of Okou?").assertDoesNotExist()
        onIdle { windowFocused = true }

        signOut.assertIsNotFocused()
        editor.assertIsFocused()
        assertEquals(TextRange(2, 7), editor.selectionRange())
        onIdle { mode = InputMode.Keyboard }
        signOut.assertIsNotFocused()
    }
}
