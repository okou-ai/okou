package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SettledRunUsage
import androidx.activity.ComponentDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@Config(qualifiers = "en-rUS-w400dp-h640dp")
internal class ReplyActionReturnFocusTest : ActivityComposeFixture() {
    private val modeCombinations =
        listOf(
            InputMode.Keyboard to InputMode.Keyboard,
            InputMode.Keyboard to InputMode.Touch,
            InputMode.Touch to InputMode.Keyboard,
            InputMode.Touch to InputMode.Touch,
        )

    @Test
    fun shareReturnUsesCurrentInputModeAndPreservesReadingPosition() = compose.withKeyboardInput {
        var mode by mutableStateOf(InputMode.Keyboard)
        var shareOpened by mutableStateOf(false)
        lateinit var focus: FocusManager
        val input = testInputModeManager({ mode })
        compose.setOkouContent {
            focus = LocalFocusManager.current
            CompositionLocalProvider(LocalInputModeManager provides input) {
                LazyColumn(Modifier.fillMaxSize().testTag("reply_timeline")) {
                    items(15) { index ->
                        Text("Earlier message $index", Modifier.fillMaxWidth().height(64.dp))
                    }
                    item("target") {
                        Column(Modifier.fillMaxWidth()) {
                            Text("Target reply")
                            ConversationReplyActions(
                                actions = ResolvedTurnActions(shareReplyId = "reply-1"),
                                onShare = {
                                    shareOpened = true
                                    true
                                },
                                shareOpened = shareOpened,
                            )
                        }
                    }
                }
                if (shareOpened) {
                    SettingsSheet(
                        title = "Share reply",
                        onDismiss = { shareOpened = false },
                        modifier = Modifier.testTag("test_share_panel"),
                    ) {
                        Button(onClick = { shareOpened = false }) { Text("Done") }
                    }
                }
            }
        }

        tag("reply_timeline").performScrollToIndex(15)
        val reply = text("Target reply").assertIsDisplayed()
        val replyBounds = reply.bounds()
        val trigger = desc("Share reply")

        for ((openMode, returnMode) in modeCombinations) {
            compose.runOnIdle {
                focus.clearFocus(force = true)
                mode = openMode
            }
            activateTrigger(trigger, openMode)
            tag("test_share_panel").assertIsDisplayed()
            compose.runOnIdle { mode = returnMode }
            text("Done").performClick()
            tag("test_share_panel").assertDoesNotExist()
            assertEquals(replyBounds, reply.assertIsDisplayed().bounds())
            assertReturnOutcome(trigger, returnMode) { mode = InputMode.Keyboard }
        }
    }

    @Test
    fun forkReturnUsesCurrentInputMode() = compose.withKeyboardInput {
        var mode by mutableStateOf(InputMode.Keyboard)
        var forkOpened by mutableStateOf(false)
        lateinit var focus: FocusManager
        val input = testInputModeManager({ mode })
        val reply = testReply("Forkable reply", id = "reply-1")
        compose.setOkouContent {
            focus = LocalFocusManager.current
            CompositionLocalProvider(LocalInputModeManager provides input) {
                ConversationReplyActions(
                    actions = ResolvedTurnActions(forkMessage = reply),
                    onFork = {
                        forkOpened = true
                        true
                    },
                    forkOpened = forkOpened,
                )
                if (forkOpened) {
                    SettingsSheet(
                        title = "Fork chat",
                        onDismiss = { forkOpened = false },
                        modifier = Modifier.testTag("test_fork_panel"),
                    ) {
                        Button(onClick = { forkOpened = false }) { Text("Done") }
                    }
                }
            }
        }

        val trigger = desc("More reply actions")
        for ((openMode, returnMode) in modeCombinations) {
            compose.runOnIdle {
                focus.clearFocus(force = true)
                mode = openMode
            }
            activateTrigger(trigger, openMode)
            text("Fork from here").performClick()
            tag("test_fork_panel").assertIsDisplayed()
            compose.runOnIdle { mode = returnMode }
            text("Done").performClick()
            tag("test_fork_panel").assertDoesNotExist()
            assertReturnOutcome(trigger, returnMode) { mode = InputMode.Keyboard }
        }
    }

    @Test
    fun creditUsageReturnUsesCurrentInputMode() = compose.withKeyboardInput {
        var mode by mutableStateOf(InputMode.Keyboard)
        var usageOpened by mutableStateOf(false)
        lateinit var focus: FocusManager
        val input = testInputModeManager({ mode })
        val usage = SettledRunUsage(CanonicalInteger1, 148, "2026-12-25T00:00:00Z", emptyList())
        compose.setOkouContent {
            focus = LocalFocusManager.current
            CompositionLocalProvider(LocalInputModeManager provides input) {
                ConversationReplyActions(
                    actions =
                        ResolvedTurnActions(
                            usageRunId = "run-1",
                            usageResult = RunUsageResult(1, usage),
                        ),
                    onUsage = { usageOpened = true },
                    usageOpened = usageOpened,
                )
                if (usageOpened) {
                    ConversationUsagePanel(usage, onDismiss = { usageOpened = false })
                }
            }
        }

        val trigger = desc("Credit usage")
        for ((openMode, returnMode) in modeCombinations) {
            compose.runOnIdle {
                focus.clearFocus(force = true)
                mode = openMode
            }
            activateTrigger(trigger, openMode)
            tag("conversation_credit_usage_panel").assertIsDisplayed()
            compose.runOnIdle { mode = returnMode }
            val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() as ComponentDialog }
            compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
            tag("conversation_credit_usage_panel").assertDoesNotExist()
            assertReturnOutcome(trigger, returnMode) { mode = InputMode.Keyboard }
        }
    }

    @Test
    fun badResponseFeedbackReturnUsesCurrentInputModeOnDismissAndSubmit() =
        compose.withKeyboardInput {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                var saved: ResponseRating? = null
                val model =
                    ResponseFeedbackModel(
                        service =
                            object : ResponseFeedbackService {
                                override suspend fun ratings(threadId: String) =
                                    saved?.let { mapOf("run-1" to it) }.orEmpty()

                                override suspend fun update(
                                    threadId: String,
                                    runId: String,
                                    feedback: ResponseFeedback?,
                                ) {
                                    saved = feedback?.rating
                                }
                            },
                        scope = scope,
                        authorized = { true },
                    )
                compose.runOnUiThread {
                    model.historyChanged(CHAT_PERSONAL, setOf("run-1"))
                    model.load(CHAT_PERSONAL)
                }
                var mode by mutableStateOf(InputMode.Keyboard)
                lateinit var focus: FocusManager
                val input = testInputModeManager({ mode })
                compose.setOkouContent {
                    focus = LocalFocusManager.current
                    val feedbackState by model.state.collectAsStateWithLifecycle()
                    CompositionLocalProvider(LocalInputModeManager provides input) {
                        ConversationReplyActions(
                            actions =
                                ResolvedTurnActions(
                                    feedback = ReplyFeedback("run-1", feedbackState, model),
                                ),
                        )
                        ResponseFeedbackSheet(feedbackState, model)
                    }
                }

                val trigger = desc("Bad response")
                for ((openMode, returnMode) in modeCombinations) {
                    compose.runOnIdle {
                        focus.clearFocus(force = true)
                        mode = openMode
                    }
                    activateTrigger(trigger, openMode)
                    tag("response_feedback_sheet").assertIsDisplayed()
                    compose.runOnIdle { mode = returnMode }
                    text("Cancel").performClick()
                    tag("response_feedback_sheet").assertDoesNotExist()
                    assertReturnOutcome(trigger, returnMode) { mode = InputMode.Keyboard }
                }

                // Touch open -> keyboard submit focuses Bad response; toggling it off keeps focus.
                compose.runOnIdle {
                    focus.clearFocus(force = true)
                    mode = InputMode.Touch
                }
                trigger.assertIsNotFocused().performClick()
                tag("response_feedback_sheet").assertIsDisplayed()
                compose.runOnIdle { mode = InputMode.Keyboard }
                text("Submit feedback").performClick()
                tag("response_feedback_sheet").assertDoesNotExist()
                trigger.assertIsOn().assertIsFocused()

                trigger.press(Key.Enter)
                tag("response_feedback_sheet").assertDoesNotExist()
                trigger.assertIsOff().assertIsFocused()

                // Keyboard open -> touch submit leaves Bad response unfocused without replay.
                trigger.press(Key.Enter)
                tag("response_feedback_sheet").assertIsDisplayed()
                compose.runOnIdle { mode = InputMode.Touch }
                text("Submit feedback").performClick()
                tag("response_feedback_sheet").assertDoesNotExist()
                trigger.assertIsOn().assertIsNotFocused()
                compose.runOnIdle { mode = InputMode.Keyboard }
                trigger.assertIsNotFocused()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun touchReplyPanelReturnPreservesExternalEditorFocusAndSelection() =
        compose.withKeyboardInput {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                val model =
                    ResponseFeedbackModel(
                        service =
                            object : ResponseFeedbackService {
                                override suspend fun ratings(threadId: String) =
                                    emptyMap<String, ResponseRating>()

                                override suspend fun update(
                                    threadId: String,
                                    runId: String,
                                    feedback: ResponseFeedback?,
                                ) {}
                            },
                        scope = scope,
                        authorized = { true },
                    )
                compose.runOnUiThread {
                    model.historyChanged(CHAT_PERSONAL, setOf("run-1"))
                    model.load(CHAT_PERSONAL)
                }
                var shareOpened by mutableStateOf(false)
                val input = testInputModeManager({ InputMode.Touch })
                compose.setOkouContent {
                    val feedbackState by model.state.collectAsStateWithLifecycle()
                    val draftState = rememberTextFieldState("Draft note")
                    CompositionLocalProvider(LocalInputModeManager provides input) {
                        Column(Modifier.fillMaxSize()) {
                            ConversationReplyActions(
                                actions =
                                    ResolvedTurnActions(
                                        shareReplyId = "reply-1",
                                        feedback = ReplyFeedback("run-1", feedbackState, model),
                                    ),
                                onShare = {
                                    shareOpened = true
                                    true
                                },
                                shareOpened = shareOpened,
                            )
                            OkouOutlinedTextField(
                                state = draftState,
                                label = "Draft",
                                modifier = Modifier.fillMaxWidth().testTag("external_editor"),
                            )
                        }
                        if (shareOpened) {
                            SettingsSheet(
                                title = "Share reply",
                                onDismiss = { shareOpened = false },
                                modifier = Modifier.testTag("test_share_panel"),
                            ) {
                                Button(onClick = { shareOpened = false }) { Text("Done") }
                            }
                        }
                        ResponseFeedbackSheet(feedbackState, model)
                    }
                }

                val editor = tag("external_editor")
                editor.performClick().assertIsFocused()
                editor.performTextInputSelection(TextRange(2, 7))
                assertEquals(TextRange(2, 7), editor.selectionRange())

                val share = desc("Share reply")
                share.performClick()
                tag("test_share_panel").assertIsDisplayed()
                text("Done").performClick()
                tag("test_share_panel").assertDoesNotExist()
                share.assertIsNotFocused()
                editor.assertIsFocused()
                assertEquals(TextRange(2, 7), editor.selectionRange())

                val bad = desc("Bad response")
                bad.performClick()
                tag("response_feedback_sheet").assertIsDisplayed()
                text("Cancel").performClick()
                tag("response_feedback_sheet").assertDoesNotExist()
                bad.assertIsNotFocused()
                editor.assertIsFocused()
                assertEquals(TextRange(2, 7), editor.selectionRange())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun failedOpenDoesNotRetainAReturnTarget() = compose.withKeyboardInput {
        var usageOpened by mutableStateOf(false)
        lateinit var focus: FocusManager
        val input = testInputModeManager({ InputMode.Keyboard })
        val reply = testReply("Answer", id = "reply-1")
        compose.setOkouContent {
            focus = LocalFocusManager.current
            CompositionLocalProvider(LocalInputModeManager provides input) {
                ConversationReplyActions(
                    actions = ResolvedTurnActions(shareReplyId = "reply-1", forkMessage = reply),
                    onShare = { false },
                    onFork = { false },
                    usageOpened = usageOpened,
                )
            }
        }

        val share = desc("Share reply")
        val more = desc("More reply actions")
        compose.runOnIdle { focus.clearFocus(force = true) }
        share.performClick()
        compose.runOnIdle { usageOpened = true }
        compose.runOnIdle { usageOpened = false }
        share.assertIsNotFocused()

        more.performClick()
        text("Fork from here").performClick()
        compose.runOnIdle { usageOpened = true }
        compose.runOnIdle { usageOpened = false }
        more.assertIsNotFocused()
    }

    private fun activateTrigger(trigger: SemanticsNodeInteraction, openMode: InputMode) {
        if (openMode == InputMode.Keyboard) {
            trigger.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        } else {
            trigger.assertIsNotFocused().performClick()
        }
    }

    private fun assertReturnOutcome(
        trigger: SemanticsNodeInteraction,
        returnMode: InputMode,
        switchToKeyboard: () -> Unit,
    ) {
        if (returnMode == InputMode.Keyboard) {
            trigger.assertIsFocused()
        } else {
            trigger.assertIsNotFocused()
            compose.runOnIdle(switchToKeyboard)
            trigger.assertIsNotFocused()
        }
    }
}
