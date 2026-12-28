package ai.okou.android.settings

import ai.okou.android.*
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import org.junit.Test

internal class ModelPickerFocusTest : SettingsLayoutFixture() {
    private var mode by mutableStateOf(InputMode.Keyboard)
    private var interactive by mutableStateOf(true)
    private val model =
        DefaultModelChoice(
            id = "model",
            label = "Test model",
            canSelect = true,
            efforts = listOf(ModelEffort.MEDIUM, ModelEffort.HIGH),
            defaultEffort = ModelEffort.MEDIUM,
            fastMultiplier = 2.0,
            supportsFast = true,
        )

    private var choice by mutableStateOf(model)
    private val modelRow
        get() = compose.onNodeWithTag("chat-model-list")

    @Test fun hiddenEffortReturnsToModelUsingCurrentMode() = checkPickerReturn("chat-model-effort")

    @Test fun hiddenSpeedReturnsToModelUsingCurrentMode() = checkPickerReturn("chat-model-speed")

    @Test
    fun removingEffortWithItsMenuOpenReturnsToModelUsingCurrentMode() =
        checkPickerReturn("chat-model-effort", openMenu = true)

    @Test
    fun removingSpeedWithItsMenuOpenReturnsToModelUsingCurrentMode() =
        checkPickerReturn("chat-model-speed", openMenu = true)

    @Test
    fun hidingAPickerAfterItsMenuReturnedFocusLeavesBackFocused() = withModel {
        val picker = compose.onNodeWithTag("chat-model-effort")
        picker.performClick()
        text("High").performClick()
        picker.assertIsFocused()
        text("Back").performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        compose.runOnIdle { choice = model.copy(efforts = emptyList()) }
        picker.assertDoesNotExist()
        modelRow.assertIsNotFocused()
        text("Back").assertIsFocused()
    }

    @Test
    fun eachFocusedPickerReturnsToModelWhenBothDisappearInSuccession() = withModel {
        val speed = compose.onNodeWithTag("chat-model-speed")
        val effort = compose.onNodeWithTag("chat-model-effort")
        speed.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        compose.runOnIdle { choice = model.copy(supportsFast = false) }
        speed.assertDoesNotExist()
        modelRow.assertIsFocused()

        effort.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        compose.runOnIdle { choice = choice.copy(efforts = emptyList()) }
        effort.assertDoesNotExist()
        modelRow.assertIsFocused()
    }

    @Test
    fun hidingTheOtherPickerDoesNotDiscardAPendingReturn() = withModel {
        val speed = compose.onNodeWithTag("chat-model-speed")
        speed.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        compose.runOnIdle {
            interactive = false
            choice = model.copy(supportsFast = false)
        }
        speed.assertDoesNotExist()
        compose.runOnIdle { choice = choice.copy(efforts = emptyList()) }
        compose.onNodeWithTag("chat-model-effort").assertDoesNotExist()
        modelRow.assertIsNotFocused()
        compose.runOnIdle { interactive = true }
        modelRow.assertIsFocused()
    }

    private fun withModel(test: () -> Unit) =
        withTouchMode(false) {
            compose.activityRule.scenario.recreate()
            compose.setContent {
                OkouTheme {
                    FocusReturnTestContent(mode, interactive) {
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

            test()
        }

    private fun checkPickerReturn(tag: String, openMenu: Boolean = false) = withModel {
        val reduced =
            if (tag == "chat-model-effort") model.copy(efforts = emptyList())
            else model.copy(supportsFast = false)
        val picker = compose.onNodeWithTag(tag)
        for ((replacement, returning) in focusReturnModes) {
            compose.runOnIdle { choice = model }
            if (!openMenu || replacement == InputMode.Keyboard) {
                picker.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            } else {
                text("Anchor").performSemanticsAction(SemanticsActions.RequestFocus)
            }
            if (openMenu) {
                compose.runOnIdle { mode = replacement }
                picker.performClick()
                compose.onNodeWithTag("workspace_popup").assertIsDisplayed()
                picker.assertIsNotFocused()
            }
            compose.runOnIdle {
                mode = replacement
                choice = reduced
                interactive = false
            }
            picker.assertDoesNotExist()
            compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
            modelRow.assertIsNotFocused()
            compose.runOnIdle { mode = returning }
            modelRow.assertIsNotFocused()
            compose.runOnIdle { interactive = true }
            if (returning == InputMode.Keyboard) modelRow.assertIsFocused()
            else {
                modelRow.assertIsNotFocused()
                text("Back").assertIsNotFocused()
                compose.runOnIdle { mode = InputMode.Keyboard }
                modelRow.assertIsNotFocused()
                text("Back").assertIsNotFocused()
                compose.runOnIdle { choice = model }
                picker.assertIsNotFocused()
                modelRow.assertIsNotFocused()
            }
        }
    }
}
