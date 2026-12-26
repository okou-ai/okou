package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.BrowserUserActionState as ActionState
import androidx.compose.runtime.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.CompletableDeferred
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = BrowserTestApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp",
)
class BrowserActionFocusTest {
    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(inputMode = InputMode.Keyboard))

    @Test
    fun checkedActionReturnsToContinueUsingModeWhenTheResponseArrives() {
        BrowserUserActionTestFixture().use { api ->
            var mode by mutableStateOf(InputMode.Touch)
            val input = testInputModeManager({ mode })
            var attempt by mutableIntStateOf(0)
            val results = focusReturnModes.map { CompletableDeferred<BrowserUserAction>() }
            compose.setContent {
                OkouTheme {
                    CompositionLocalProvider(LocalInputModeManager provides input) {
                        key(attempt) {
                            val scope = rememberCoroutineScope()
                            val model = remember {
                                val result = results[attempt]
                                val service =
                                    object : BrowserUserActionService by api.service {
                                        var initial = true

                                        override suspend fun read(
                                            request: BrowserUserActionRequest,
                                        ): BrowserUserAction {
                                            if (!initial) return result.await()
                                            initial = false
                                            return browserInputResponse(
                                                state = ActionState.APPLYING,
                                            )
                                        }
                                    }
                                BrowserUserActionModel(
                                    service,
                                    api.continuation,
                                    {},
                                    { throw it },
                                    scope,
                                )
                            }
                            model.activeEntry(browserInputRequest)?.let { entry ->
                                BrowserActionButtons(entry, model, close = {})
                            }
                        }
                    }
                }
            }

            val check = compose.onNodeWithText("Check status")
            val next = compose.onNodeWithText("Continue")
            for ((index, modes) in focusReturnModes.withIndex()) {
                val (opening, returning) = modes
                compose.runOnIdle {
                    attempt = index
                    mode = opening
                }
                if (opening == InputMode.Keyboard) {
                    check.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                } else check.assertIsNotFocused()
                check.performClick()
                val pending = compose.onNodeWithText("Checking…").assertIsNotEnabled()
                if (opening == InputMode.Keyboard) pending.assertIsFocused()
                compose.runOnIdle {
                    mode = returning
                    results[index].complete(browserInputResponse(state = ActionState.SUCCEEDED))
                }
                next.assertIsEnabled()
                if (returning == InputMode.Keyboard) next.assertIsFocused()
                else {
                    next.assertIsNotFocused()
                    compose.runOnIdle { mode = InputMode.Keyboard }
                    next.assertIsNotFocused()
                }
            }
        }
    }
}
