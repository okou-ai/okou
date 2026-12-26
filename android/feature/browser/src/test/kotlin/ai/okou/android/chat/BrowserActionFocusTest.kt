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
import kotlinx.coroutines.flow.MutableSharedFlow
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
    // Keep the host in touch mode so Android doesn't auto-focus selectable sheet text.
    // The provided input manager controls when the sheet's buttons can take keyboard focus.
    @get:Rule val compose = createComposeRule()

    private var mode by mutableStateOf(InputMode.Touch)
    private val input = testInputModeManager({ mode })
    private val response = CompletableDeferred<BrowserUserAction>()
    private val refresh = CompletableDeferred<BrowserUserAction>()
    private val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
    private val inSheet = hasAnyAncestor(hasTestTag(ConversationApprovalSheetTag))

    private fun action(label: String) = compose.onNode(hasText(label) and inSheet)

    private fun assertTouchCheck() {
        action("Checking…").assertIsNotEnabled().assertIsNotFocused()
        compose.onNode(inSheet and isFocused()).assertDoesNotExist()
    }

    @Test
    fun touchCheckFinishingInTouchModeLeavesContinueUnfocused() =
        checkReturn(InputMode.Touch, InputMode.Touch)

    @Test
    fun touchCheckFinishingInKeyboardModeFocusesContinue() =
        checkReturn(InputMode.Touch, InputMode.Keyboard)

    @Test
    fun keyboardCheckFinishingInTouchModeLeavesContinueUnfocused() =
        checkReturn(InputMode.Keyboard, InputMode.Touch)

    @Test
    fun keyboardCheckFinishingInKeyboardModeFocusesContinue() =
        checkReturn(InputMode.Keyboard, InputMode.Keyboard)

    private fun checkReturn(opening: InputMode, returning: InputMode) =
        withCheck(opening) {
            completeCheck(returning)
            val next = action("Continue").assertIsEnabled()
            if (returning == InputMode.Keyboard) next.assertIsFocused()
            else {
                next.assertIsNotFocused()
                compose.runOnIdle { mode = InputMode.Keyboard }
                next.assertIsNotFocused()
            }
        }

    @Test
    fun finishingCheckLeavesFocusOnCloseAfterUserMovesAway() =
        withCheck(InputMode.Keyboard) { finishCheckWithCloseFocused() }

    @Test
    fun tappedCheckLeavesFocusOnCloseAfterKeyboardNavigation() =
        withCheck(InputMode.Touch) { finishCheckWithCloseFocused() }

    private fun finishCheckWithCloseFocused() {
        val close = focusClose()
        completeCheck(InputMode.Keyboard)
        action("Continue").assertIsEnabled().assertIsNotFocused()
        close.assertIsFocused()
    }

    private fun focusClose(): SemanticsNodeInteraction {
        compose.runOnIdle { mode = InputMode.Keyboard }
        return compose
            .onNode(hasContentDescription("Close") and inSheet)
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .assertIsFocused()
    }

    @Test
    fun temporaryTouchModeDoesNotCancelAPendingCheckReturn() =
        withCheck(InputMode.Keyboard) {
            compose.runOnIdle { mode = InputMode.Touch }
            assertTouchCheck()
            completeCheck(InputMode.Keyboard)
            action("Continue").assertIsEnabled().assertIsFocused()
        }

    @Test
    fun queuedRefreshReturnsToContinueWhenItBecomesEnabled() = withQueuedRefresh {
        finishRefresh()
        action("Continue").assertIsEnabled().assertIsFocused()
    }

    @Test
    fun queuedRefreshRespectsNavigationToCloseWhileContinueIsDisabled() = withQueuedRefresh {
        val close = focusClose()
        finishRefresh()
        action("Continue").assertIsEnabled().assertIsNotFocused()
        close.assertIsFocused()
    }

    private fun withQueuedRefresh(test: () -> Unit) =
        withCheck(InputMode.Touch) {
            compose.runOnIdle { check(changes.tryEmit(ChatChanges(resync = true))) }
            completeCheck(InputMode.Touch)
            action("Continue").assertIsNotEnabled().assert(isNotFocusable())
            test()
        }

    private fun finishRefresh() {
        compose.runOnIdle {
            mode = InputMode.Keyboard
            refresh.complete(browserInputResponse(state = ActionState.SUCCEEDED))
        }
    }

    private fun completeCheck(returning: InputMode) {
        compose.runOnIdle {
            mode = returning
            response.complete(browserInputResponse(state = ActionState.SUCCEEDED))
        }
    }

    private fun withCheck(opening: InputMode, test: () -> Unit) =
        BrowserUserActionTestFixture().use { api ->
            mode = opening
            val service =
                object : BrowserUserActionService by api.service {
                    var reads = 0

                    override suspend fun read(
                        request: BrowserUserActionRequest,
                    ): BrowserUserAction =
                        when (reads++) {
                            0 -> browserInputResponse(state = ActionState.APPLYING)
                            1 -> response.await()
                            else -> refresh.await()
                        }
                }
            compose.setContent {
                val scope = rememberCoroutineScope()
                val model = remember {
                    BrowserUserActionModel(service, api.continuation, {}, { throw it }, scope)
                }
                LaunchedEffect(model) { changes.collect(model::onChatChanges) }
                OkouTheme {
                    CompositionLocalProvider(LocalInputModeManager provides input) {
                        BrowserUserActionCard(browserInputRequest, model)
                    }
                }
            }
            compose.onNodeWithTag("browser-user-action-card").assertIsEnabled().performClick()
            val check = action("Check status")
            if (opening == InputMode.Keyboard) {
                check.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            } else check.assertIsNotFocused()
            check.performClick()
            if (opening == InputMode.Keyboard)
                action("Checking…").assertIsNotEnabled().assertIsFocused()
            else assertTouchCheck()
            test()
        }
}
