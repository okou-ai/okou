package ai.okou.android.settings

import ai.okou.android.*
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import org.junit.Test

internal class ModelPickerFocusTest : SettingsLayoutFixture() {
    @Test fun hiddenEffortReturnsToModelUsingCurrentMode() = checkPickerReturn("chat-model-effort")

    @Test fun hiddenSpeedReturnsToModelUsingCurrentMode() = checkPickerReturn("chat-model-speed")

    private fun checkPickerReturn(tag: String) =
        withTouchMode(false) {
            compose.activityRule.scenario.recreate()
            var mode by mutableStateOf(InputMode.Keyboard)
            val input = testInputModeManager({ mode })
            var interactive by mutableStateOf(true)
            val model =
                DefaultModelChoice(
                    id = "model",
                    label = "Test model",
                    canSelect = true,
                    efforts = listOf(ModelEffort.MEDIUM, ModelEffort.HIGH),
                    defaultEffort = ModelEffort.MEDIUM,
                    fastMultiplier = 2.0,
                )
            val reduced =
                if (tag == "chat-model-effort") model.copy(efforts = emptyList())
                else model.copy(fastMultiplier = null)
            var choice by mutableStateOf(model)
            compose.setContent {
                OkouTheme {
                    CompositionLocalProvider(
                        LocalInputModeManager provides input,
                        LocalDestinationInteractive provides interactive,
                    ) {
                        Column {
                            val back = remember { FocusRequester() }
                            Button(onClick = {}, modifier = Modifier.focusRequester(back)) {
                                Text("Back")
                            }
                            ModelPickerContent(
                                page = ModelPickerPage.Settings,
                                openPage = {},
                                choices = listOf(choice),
                                selectedId = model.id,
                                effort = ModelEffort.MEDIUM,
                                speed = ModelSpeed.Standard,
                                select = {},
                                selectEffort = {},
                                selectFast = {},
                                focusedModel = remember { mutableStateOf(null) },
                                backFocus = back,
                            )
                        }
                    }
                }
            }

            val picker = compose.onNodeWithTag(tag)
            val modelRow = compose.onNodeWithTag("chat-model-list")
            for ((replacement, returning) in focusReturnModes) {
                compose.runOnIdle { choice = model }
                picker.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                compose.runOnIdle {
                    mode = replacement
                    choice = reduced
                    interactive = false
                }
                picker.assertDoesNotExist()
                modelRow.assertIsNotFocused()
                compose.runOnIdle {
                    mode = returning
                    interactive = true
                }
                if (returning == InputMode.Keyboard) modelRow.assertIsFocused()
                else {
                    modelRow.assertIsNotFocused()
                    text("Back").assertIsNotFocused()
                    compose.runOnIdle { mode = InputMode.Keyboard }
                    modelRow.assertIsNotFocused()
                    text("Back").assertIsNotFocused()
                }
            }
        }
}
