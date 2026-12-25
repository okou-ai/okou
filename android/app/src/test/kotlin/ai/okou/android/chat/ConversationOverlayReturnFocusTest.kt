package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.connectors.MemberConfirmationCallback
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test

internal class ConversationOverlayReturnFocusTest : ConversationActionCardTestFixture() {
    private val backend = FakeMemberConfirmationBackend()
    override val memberConfirmations = backend.service()

    private val modeCombinations =
        listOf(
            InputMode.Keyboard to InputMode.Keyboard,
            InputMode.Keyboard to InputMode.Touch,
            InputMode.Touch to InputMode.Keyboard,
            InputMode.Touch to InputMode.Touch,
        )

    private class FakeOverlay(
        private val label: String,
        private val canOpen: Boolean = true,
        private val onClosing: () -> Unit = {},
    ) : ConversationReviewOverlay {
        override fun open(): Boolean = canOpen

        @Composable
        override fun Content(onBrowserUnavailable: ((String) -> Unit)?, onDismiss: () -> Unit) {
            Button(
                onClick = {
                    onClosing()
                    onDismiss()
                },
                modifier = Modifier.testTag("overlay-close-$label"),
            ) {
                Text("Close $label")
            }
        }
    }

    @Test
    fun optionsOverlayReturnUsesCurrentInputModeAndPreservesReadingPosition() =
        compose.withKeyboardInput {
            var mode by mutableStateOf(InputMode.Keyboard)
            lateinit var focus: FocusManager
            val request = optionsFixtureRequest()
            render(onFollowup = {}, inputModeManager = testInputModeManager({ mode })) {
                focus = LocalFocusManager.current
                LazyColumn(Modifier.fillMaxSize().testTag("options_timeline")) {
                    items(15) { index ->
                        Text("Earlier message $index", Modifier.fillMaxWidth().height(64.dp))
                    }
                    item("options") { OptionsActionCard(request) }
                }
            }

            tag("options_timeline").performScrollToIndex(15)
            await(hasTestTag("options-action-selector") and isEnabled())
            val title = text("Choose outreach angle").assertIsDisplayed()
            val titleBounds = title.bounds()
            val selector = tag("options-action-selector")

            for ((openMode, returnMode) in modeCombinations) {
                onIdle {
                    focus.clearFocus(force = true)
                    mode = openMode
                }
                if (openMode == InputMode.Keyboard) {
                    selector.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
                } else {
                    selector.assertIsNotFocused().performClick()
                }
                await("Opens with mutual context")
                onIdle { mode = returnMode }
                dismissByDragHandle()
                waitGone(hasText("Opens with mutual context"), 5_000)
                compose.waitForIdle()
                assertEquals(titleBounds, title.assertIsDisplayed().bounds())
                if (returnMode == InputMode.Keyboard) {
                    selector.assertIsFocused()
                } else {
                    selector.assertIsNotFocused()
                    onIdle { mode = InputMode.Keyboard }
                    selector.assertIsNotFocused()
                }
            }
        }

    @Test
    fun optionsOverlayTouchReturnPreservesExternalEditorFocusAndSelection() =
        compose.withKeyboardInput {
            val request = optionsFixtureRequest()
            render(onFollowup = {}, inputModeManager = testInputModeManager({ InputMode.Touch })) {
                val draftState = rememberTextFieldState("Draft note")
                Column(Modifier.fillMaxSize()) {
                    OptionsActionCard(request)
                    OkouOutlinedTextField(
                        state = draftState,
                        label = "Draft",
                        modifier = Modifier.fillMaxWidth().testTag("external_editor"),
                    )
                }
            }

            await(hasTestTag("options-action-selector") and isEnabled())
            val editor = tag("external_editor")
            editor.performClick().assertIsFocused()
            editor.performTextInputSelection(TextRange(2, 7))
            assertEquals(TextRange(2, 7), editor.selectionRange())

            val selector = tag("options-action-selector")
            selector.performClick()
            await("Opens with mutual context")
            text("Warm intro").performClick()
            waitGone(hasText("Opens with mutual context"), 5_000)
            compose.waitForIdle()

            selector.assertIsNotFocused()
            editor.assertIsFocused()
            assertEquals(TextRange(2, 7), editor.selectionRange())
        }

    @Test
    fun cardOverlayModeSwitchWhileBusyUsesModeWhenReady() = compose.withKeyboardInput {
        var mode by mutableStateOf(InputMode.Touch)
        var busy by mutableStateOf(false)
        lateinit var focus: FocusManager
        val input = testInputModeManager({ mode })
        compose.setContent {
            val scope = rememberCoroutineScope()
            val coordinator = remember(scope) { ConversationOverlayCoordinator(scope) }
            val builtIn = remember(coordinator) { ConversationBuiltInCards(overlays = coordinator) }
            focus = LocalFocusManager.current
            CompositionLocalProvider(
                LocalInputModeManager provides input,
                LocalConversationBuiltInCards provides builtIn,
            ) {
                OkouTheme(dark = false) {
                    val cardFocus =
                        rememberCardOverlayFocus(
                            overlays = coordinator,
                            key = "busy-card",
                            busy = busy,
                            enabled = !busy,
                        )
                    Button(
                        onClick = {
                            cardFocus.open(FakeOverlay("busy", onClosing = { busy = true }))
                        },
                        enabled = !busy,
                        modifier = cardFocus.modifier.testTag("overlay-trigger"),
                    ) {
                        Text("Open overlay")
                    }
                    ConversationOverlayContentHost(coordinator)
                }
            }
        }

        val trigger = tag("overlay-trigger")

        // Touch open -> close into busy -> switch to Keyboard while busy -> ready focuses trigger.
        onIdle {
            focus.clearFocus(force = true)
            mode = InputMode.Touch
        }
        trigger.assertIsNotFocused().performClick()
        tag("overlay-close-busy").assertIsDisplayed().performClick()
        tag("overlay-close-busy").assertDoesNotExist()
        trigger.assertIsNotEnabled().assert(isFocused().not())
        onIdle { mode = InputMode.Keyboard }
        trigger.assertIsNotEnabled().assert(isFocused().not())
        onIdle { busy = false }
        trigger.assertIsFocused()

        // Keyboard open -> close into busy -> switch to Touch while busy -> ready leaves unfocused
        // and switching back to Keyboard afterward does not replay.
        trigger.press(Key.Enter)
        tag("overlay-close-busy").assertIsDisplayed().performClick()
        tag("overlay-close-busy").assertDoesNotExist()
        onIdle { mode = InputMode.Touch }
        trigger.assertIsNotEnabled().assert(isFocused().not())
        onIdle { busy = false }
        trigger.assertIsNotFocused()
        onIdle { mode = InputMode.Keyboard }
        trigger.assertIsNotFocused()

        // Keyboard open -> close into busy -> Touch while busy -> back to Keyboard before ready ->
        // ready restores focus.
        trigger.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        tag("overlay-close-busy").assertIsDisplayed().performClick()
        tag("overlay-close-busy").assertDoesNotExist()
        onIdle { mode = InputMode.Touch }
        trigger.assertIsNotEnabled().assert(isFocused().not())
        onIdle { mode = InputMode.Keyboard }
        trigger.assertIsNotEnabled().assert(isFocused().not())
        onIdle { busy = false }
        trigger.assertIsFocused()
    }

    @Test
    fun cardOverlayFailedOpenReplacedTargetAndConversationSwitchLeaveNoStaleReturn() =
        compose.withKeyboardInput {
            var mode by mutableStateOf(InputMode.Keyboard)
            var busyA by mutableStateOf(false)
            var canOpenA by mutableStateOf(false)
            lateinit var coordinator: ConversationOverlayCoordinator
            lateinit var focus: FocusManager
            val input = testInputModeManager({ mode })
            compose.setContent {
                val scope = rememberCoroutineScope()
                coordinator = remember(scope) { ConversationOverlayCoordinator(scope) }
                val builtIn =
                    remember(coordinator) { ConversationBuiltInCards(overlays = coordinator) }
                focus = LocalFocusManager.current
                CompositionLocalProvider(
                    LocalInputModeManager provides input,
                    LocalConversationBuiltInCards provides builtIn,
                ) {
                    OkouTheme(dark = false) {
                        Column {
                            val focusA =
                                rememberCardOverlayFocus(
                                    overlays = coordinator,
                                    key = "card-a",
                                    busy = busyA,
                                    enabled = !busyA,
                                )
                            val focusB =
                                rememberCardOverlayFocus(
                                    overlays = coordinator,
                                    key = "card-b",
                                    busy = false,
                                    enabled = true,
                                )
                            Button(
                                onClick = {
                                    focusA.open(
                                        FakeOverlay(
                                            "a",
                                            canOpen = canOpenA,
                                            onClosing = { busyA = true },
                                        ),
                                    )
                                },
                                enabled = !busyA,
                                modifier = focusA.modifier.testTag("trigger-a"),
                            ) {
                                Text("Trigger A")
                            }
                            Button(
                                onClick = { focusB.open(FakeOverlay("b")) },
                                modifier = focusB.modifier.testTag("trigger-b"),
                            ) {
                                Text("Trigger B")
                            }
                        }
                        ConversationOverlayContentHost(coordinator)
                    }
                }
            }

            val triggerA = tag("trigger-a")
            val triggerB = tag("trigger-b")

            // Failed open leaves no pending return.
            onIdle { focus.clearFocus(force = true) }
            triggerA.performClick()
            tag("overlay-close-a").assertDoesNotExist()
            triggerA.assertIsNotFocused()

            // Replaced target clears the superseded return even while Trigger A is still busy.
            onIdle { canOpenA = true }
            triggerA.performClick()
            tag("overlay-close-a").assertIsDisplayed().performClick()
            tag("overlay-close-a").assertDoesNotExist()
            onIdle { mode = InputMode.Touch }
            triggerB.performClick()
            tag("overlay-close-b").assertIsDisplayed().performClick()
            tag("overlay-close-b").assertDoesNotExist()
            onIdle {
                mode = InputMode.Keyboard
                busyA = false
            }
            triggerA.assertIsNotFocused()
            triggerB.assertIsNotFocused()

            // Switching conversations clears any pending overlay return.
            onIdle { coordinator.onConversationChanged("thread-a") }
            triggerA.performClick()
            tag("overlay-close-a").assertIsDisplayed().performClick()
            tag("overlay-close-a").assertDoesNotExist()
            onIdle {
                coordinator.onConversationChanged("thread-b")
                busyA = false
            }
            triggerA.assertIsNotFocused()
        }

    private fun setupFailingElicitationSheet() {
        val fields = """"reason":{"type":"string","title":"Reason"}"""
        val formPayload = memberPayload(fields = fields, required = """"reason"""")
        backend.onRead = { _, _ -> pendingMemberForm(formPayload) }
        backend.onAnswer = { _, _, _, _ ->
            MemberConfirmationCallback("Saved approval message", refused = false)
        }
        api.send = { throw ApiFailure.Network(IOException("chat offline")) }
    }

    @Test
    fun elicitationSavedDecisionFallbackFocusesOnTouchToKeyboardReturn() =
        compose.withKeyboardInput {
            setupFailingElicitationSheet()
            var mode by mutableStateOf(InputMode.Touch)
            lateinit var focus: FocusManager
            val request = memberConfirmationFixtureRequest()
            render(inputModeManager = testInputModeManager({ mode })) {
                focus = LocalFocusManager.current
                ElicitationActionCard(request)
            }
            await(openableCard)
            onIdle { focus.clearFocus(force = true) }
            node(openableCard).assertIsNotFocused().performClick()
            tag("elicitation-action-sheet").assertIsDisplayed()
            node(hasSetTextAction()).performTextInput("Audit")
            onIdle { mode = InputMode.Keyboard }
            node(hasText("Submit") and inSheet).performClick()
            await("Tell Okou I approved")
            tag("elicitation-action-sheet").assertDoesNotExist()
            text("Tell Okou I approved").assertIsFocused()
        }

    @Test
    fun elicitationSavedDecisionFallbackStaysUnfocusedOnKeyboardToTouchReturn() =
        compose.withKeyboardInput {
            setupFailingElicitationSheet()
            var mode by mutableStateOf(InputMode.Keyboard)
            val request = memberConfirmationFixtureRequest()
            render(inputModeManager = testInputModeManager({ mode })) {
                ElicitationActionCard(request)
            }
            await(openableCard)
            node(openableCard).focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
            tag("elicitation-action-sheet").assertIsDisplayed()
            node(hasSetTextAction()).performTextInput("Audit")
            onIdle { mode = InputMode.Touch }
            node(hasText("Submit") and inSheet).performClick()
            await("Tell Okou I approved")
            tag("elicitation-action-sheet").assertDoesNotExist()
            text("Tell Okou I approved").assertIsNotFocused()
            onIdle { mode = InputMode.Keyboard }
            text("Tell Okou I approved").assertIsNotFocused()
        }
}
