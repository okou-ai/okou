package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.connectors.MemberConfirmationCallback
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import java.io.IOException
import org.junit.Test

internal class ConversationOverlayReturnFocusTest : ConversationActionCardTestFixture() {
    private val backend = FakeMemberConfirmationBackend()
    override val memberConfirmations = backend.service()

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
    @KeyboardInput
    fun elicitationSavedDecisionFallbackStaysUnfocusedOnKeyboardToTouchReturn() {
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
