package ai.okou.android.chat

import ai.okou.android.*
import androidx.compose.runtime.*
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h640dp")
internal class ReplyActionReturnFocusTest : ActivityComposeFixture() {
    private lateinit var focus: FocusManager

    @Test
    fun failedOpenDoesNotRetainAReturnTarget() = compose.withKeyboardInput {
        var usageOpened by mutableStateOf(false)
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
        onIdle { focus.clearFocus(force = true) }
        share.performClick()
        onIdle { usageOpened = true }
        onIdle { usageOpened = false }
        share.assertIsNotFocused()

        clickThrough(more, text("Fork from here"))
        onIdle { usageOpened = true }
        onIdle { usageOpened = false }
        more.assertIsNotFocused()
    }
}
