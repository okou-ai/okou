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
                            options = DefaultModelOptions(listOf(choice)),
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
}
