package ai.okou.android

import ai.okou.android.chat.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import org.junit.Test
import org.robolectric.annotation.Config

internal class ConversationMenuAndRecoveryReturnFocusTest : WorkspaceReturnFocusFixture() {
    private fun openMenuItem(
        focus: FocusManager,
        openMode: InputMode,
        setMode: (InputMode) -> Unit,
        itemLabel: String,
    ) {
        val actions = desc("Chat actions")
        onIdle {
            focus.clearFocus(force = true)
            setMode(openMode)
        }
        if (openMode == InputMode.Keyboard) {
            actions.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        } else {
            actions.assertIsNotFocused().performClick()
        }
        awaitLabel(itemLabel, 5_000).performClick()
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun switchingConversationClearsPendingMenuAndRecoveryReturns() {
        ChatListApiFixture().use { api ->
            api.events = { request ->
                if (request.requestUrl?.queryParameter("sinceSeqId") != null)
                    """{"events":[],"hasMore":false}""".toJsonResponse()
                else {
                    val secondChat =
                        chatEventWire(
                            id = "77777777-7777-4777-8777-777777777777",
                            seq = 23,
                            thread = CHAT_IN_PROJECT,
                            title = "Second chat",
                        )
                    """{"events":[${chatEventWire()},$secondChat],"hasMore":false}"""
                        .toJsonResponse()
                }
            }
            api.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    RecoveryApiFixture.input(1),
                    RecoveryApiFixture.failure("reconnect_required", seq = 2),
                ),
            )
            var mode by mutableStateOf(InputMode.Keyboard)
            withWorkspaceApp(
                api,
                { mode },
                includeRecovery = true,
                includeArtifacts = true,
                secondChatButtonInSettings = true,
            ) { focus ->
                openPersonalChat()
                waitExists(hasText("Open Subscriptions") and isEnabled(), 5_000)

                // Leaving Resources to another conversation does not focus the other chat's menu.
                openMenuItem(focus, InputMode.Keyboard, { mode = it }, "Chat resources")
                waitTag("chat_artifact_resources", 5_000)
                awaitTagNode("chat_$CHAT_IN_PROJECT", 5_000).performClick()
                waitGone(hasTestTag("chat_artifact_resources"), 5_000)
                compose.waitForIdle()
                desc("Chat actions").assertIsNotFocused()

                // Navigating from Subscriptions to another conversation clears the recovery return.
                awaitTagNode("chat_$CHAT_PERSONAL", 5_000).performClick()
                waitExists(hasText("Open Subscriptions") and isEnabled(), 5_000)
                text("Open Subscriptions")
                    .focus(assertSuccess = false)
                    .assertIsFocused()
                    .press(Key.Enter)
                waitTag("settings_open_second", 5_000)
                tag("settings_open_second").performClick()
                waitGone(hasTestTag("settings_ModelAccounts"), 5_000)
                awaitTagNode("chat_$CHAT_PERSONAL", 5_000).performClick()
                waitExists(hasText("Open Subscriptions") and isEnabled(), 5_000)
                compose.waitForIdle()
                text("Open Subscriptions").assertIsNotFocused()
            }
        }
    }
}
