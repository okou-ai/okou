package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.BrowserUserActionState as ActionState
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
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

    private var mode by mutableStateOf(InputMode.Touch)
    private val input = testInputModeManager({ mode })
    private var response by mutableStateOf(CompletableDeferred<BrowserUserAction>())
    private val refresh = CompletableDeferred<BrowserUserAction>()
    private lateinit var currentModel: BrowserUserActionModel

    @Test
    fun checkedActionReturnsToContinueUsingModeWhenTheResponseArrives() = withActions {
        val check = compose.onNodeWithText("Check status")
        val next = compose.onNodeWithText("Continue")
        for ((opening, returning) in focusReturnModes) {
            compose.runOnIdle {
                response = CompletableDeferred()
                mode = opening
            }
            if (opening == InputMode.Keyboard) {
                check.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            } else check.assertIsNotFocused()
            check.performClick()
            val pending = compose.onNodeWithText("Checking…").assertIsNotEnabled()
            if (opening == InputMode.Keyboard) pending.assertIsFocused()
            completeCheck(returning)
            next.assertIsEnabled()
            if (returning == InputMode.Keyboard) next.assertIsFocused()
            else {
                next.assertIsNotFocused()
                compose.runOnIdle { mode = InputMode.Keyboard }
                next.assertIsNotFocused()
            }
        }
    }

    @Test
    fun finishingCheckLeavesFocusOnCloseAfterUserMovesAway() = withActions {
        startKeyboardCheck()
        finishCheckWithCloseFocused()
    }

    @Test
    fun tappedCheckLeavesFocusOnCloseAfterKeyboardNavigation() = withActions {
        compose.onNodeWithText("Check status").assertIsNotFocused().performClick()
        compose.onNodeWithText("Checking…").assertIsNotFocused()
        compose.runOnIdle { mode = InputMode.Keyboard }
        finishCheckWithCloseFocused()
    }

    private fun finishCheckWithCloseFocused() {
        val close = compose.onNodeWithText("Close")
        close.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        completeCheck(InputMode.Keyboard)
        compose.onNodeWithText("Continue").assertIsNotFocused()
        close.assertIsFocused()
    }

    @Test
    fun temporaryTouchModeDoesNotCancelAPendingCheckReturn() = withActions {
        startKeyboardCheck()
        compose.runOnIdle { mode = InputMode.Touch }
        compose.onNodeWithText("Checking…").assertIsNotFocused()
        completeCheck(InputMode.Keyboard)
        compose.onNodeWithText("Continue").assertIsFocused()
    }

    @Test
    fun queuedRefreshReturnsToContinueWhenItBecomesEnabled() = withActions {
        showContinueDuringRefresh()
        finishRefresh()
        compose.onNodeWithText("Continue").assertIsEnabled().assertIsFocused()
    }

    @Test
    fun queuedRefreshRespectsNavigationToCloseWhileContinueIsDisabled() = withActions {
        showContinueDuringRefresh()
        compose.runOnIdle { mode = InputMode.Keyboard }
        val close = compose.onNodeWithText("Close")
        close.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        finishRefresh()
        compose.onNodeWithText("Continue").assertIsEnabled().assertIsNotFocused()
        close.assertIsFocused()
    }

    private fun showContinueDuringRefresh() {
        compose.onNodeWithText("Check status").performClick()
        compose.onNodeWithText("Checking…").assertIsNotEnabled()
        compose.runOnIdle { currentModel.onChatChanges(ChatChanges(resync = true)) }
        completeCheck(InputMode.Touch)
        compose.onNodeWithText("Continue").assertIsNotEnabled().assert(isNotFocusable())
    }

    private fun finishRefresh() {
        compose.runOnIdle {
            mode = InputMode.Keyboard
            refresh.complete(browserInputResponse(state = ActionState.SUCCEEDED))
        }
    }

    private fun startKeyboardCheck() {
        compose.runOnIdle { mode = InputMode.Keyboard }
        compose
            .onNodeWithText("Check status")
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .assertIsFocused()
            .performClick()
        compose.onNodeWithText("Checking…").assertIsFocused()
    }

    private fun completeCheck(returning: InputMode) {
        compose.runOnIdle {
            mode = returning
            response.complete(browserInputResponse(state = ActionState.SUCCEEDED))
        }
    }

    private fun withActions(test: () -> Unit) =
        BrowserUserActionTestFixture().use { api ->
            compose.setContent {
                OkouTheme {
                    CompositionLocalProvider(LocalInputModeManager provides input) {
                        var sheetFocused by remember { mutableStateOf(false) }
                        Column(
                            Modifier.onFocusChanged { sheetFocused = it.hasFocus }.focusGroup(),
                        ) {
                            Button(onClick = {}) { Text("Close") }
                            key(response) { CheckButtons(api, response, sheetFocused) }
                        }
                    }
                }
            }
            test()
        }

    @Composable
    private fun CheckButtons(
        api: BrowserUserActionTestFixture,
        result: CompletableDeferred<BrowserUserAction>,
        sheetFocused: Boolean,
    ) {
        val scope = rememberCoroutineScope()
        val model = remember {
            val service =
                object : BrowserUserActionService by api.service {
                    var reads = 0

                    override suspend fun read(
                        request: BrowserUserActionRequest,
                    ): BrowserUserAction =
                        when (reads++) {
                            0 -> browserInputResponse(state = ActionState.APPLYING)
                            1 -> result.await()
                            else -> refresh.await()
                        }
                }
            BrowserUserActionModel(service, api.continuation, {}, { throw it }, scope)
        }
        SideEffect { currentModel = model }
        model.activeEntry(browserInputRequest)?.let { entry ->
            BrowserActionButtons(entry, model, sheetFocused, close = {})
        }
    }
}
