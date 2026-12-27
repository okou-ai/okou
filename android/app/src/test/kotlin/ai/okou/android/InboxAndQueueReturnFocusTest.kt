package ai.okou.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import org.junit.Assert.assertTrue
import org.junit.Test

internal class InboxAndQueueReturnFocusTest : WorkspaceReturnFocusFixture() {
    // Keep the rule's touch window to prevent automatic focus on Filter or the timeline.
    // LocalInputModeManager drives the opening and return modes independently.
    private var mode by mutableStateOf(InputMode.Touch)
    private val project = hasText("Research") and inTag("chat_list")
    private val chat = hasChatRow()
    private val filter = hasTestTag("chat_list_filter")

    private fun openTrigger(target: SemanticsMatcher, row: Boolean) {
        val trigger = awaitMatch(target).assertIsDisplayed()
        if (mode == InputMode.Keyboard) {
            trigger
                .focus(assertSuccess = false)
                .assertIsFocused()
                .press(if (row) Key.Menu else Key.Enter)
        } else {
            trigger.assertIsNotFocused()
            if (row) trigger.performSemanticsAction(SemanticsActions.OnLongClick)
            else trigger.performClick()
        }
    }

    private fun assertReturn(target: SemanticsMatcher, returnMode: InputMode) {
        if (returnMode == InputMode.Keyboard) {
            awaitMatch(target and isFocused()).assertIsDisplayed()
        } else {
            node(target).assertIsDisplayed().assertIsNotFocused()
            onIdle { mode = InputMode.Keyboard }
            node(target).assertIsNotFocused()
        }
    }

    private fun checkMenuReturn(
        target: SemanticsMatcher,
        openPanel: () -> Unit = {},
        dismiss: (InputMode) -> Unit = { dismissMenu(it) },
    ) {
        ChatListApiFixture().use { api ->
            withWorkspaceApp(api, { mode }, includeManage = true) { focus ->
                waitExists(project)
                waitExists(chat)
                for ((openMode, returnMode) in modeCombinations) {
                    onIdle {
                        focus.clearFocus(force = true)
                        mode = openMode
                    }
                    openTrigger(target, row = target != filter)
                    waitTag("workspace_popup")
                    openPanel()
                    node(target).assertIsNotFocused()
                    onIdle { mode = returnMode }
                    dismiss(returnMode)
                    assertReturn(target, returnMode)
                }
            }
        }
    }

    @Test
    fun settingsAvatarUsesTheModeWhenTheInboxReturns() {
        val avatar = hasTestTag("workspace_settings")
        ChatListApiFixture().use { api ->
            withWorkspaceApp(api, { mode }) { focus ->
                for ((opening, returning) in modeCombinations) {
                    onIdle {
                        focus.clearFocus(force = true)
                        mode = opening
                    }
                    openTrigger(avatar, row = false)
                    waitTag("settings_Overview")
                    onIdle { mode = returning }
                    compose.pressBackAndExpect { waitGone(hasTestTag("settings_Overview")) }
                    assertReturn(avatar, returning)
                }
            }
        }
    }

    @Test fun projectMenuReturnsToItsRow() = checkMenuReturn(project)

    @Test fun chatMenuReturnsToItsRow() = checkMenuReturn(chat)

    @Test
    fun projectRenameReturnsToItsRow() =
        checkMenuReturn(
            project,
            openPanel = { text("Rename").performClick() },
            dismiss = { cancelPanel(hasContentDescription("Project name")) },
        )

    @Test
    fun projectDeleteCancellationReturnsToItsRow() =
        checkMenuReturn(
            project,
            openPanel = { text("Delete project").performClick() },
            dismiss = { cancelPanel(hasText("Delete project?")) },
        )

    @Test
    fun filterCreationCancellationReturnsToFilter() =
        checkMenuReturn(
            filter,
            openPanel = { text("New project").performClick() },
            dismiss = { cancelPanel(hasContentDescription("Project name")) },
        )

    @Test
    fun chatManagementReturnsToItsRow() =
        checkMenuReturn(
            chat,
            openPanel = {
                text("Manage chat").performClick()
                waitExists(hasText("Rename"))
            },
            dismiss = {
                dismissByDragHandle()
                waitGone(hasText("Rename"))
            },
        )

    @Test
    fun chatRenameReturnsToItsRow() =
        checkMenuReturn(
            chat,
            openPanel = { clickThrough("Manage chat", "Rename") },
            dismiss = { cancelPanel(hasContentDescription("Chat title")) },
        )

    @Test
    fun chatDeleteCancellationReturnsToItsRow() =
        checkMenuReturn(
            chat,
            openPanel = { clickThrough("Manage chat", "Delete chat") },
            dismiss = { cancelPanel(hasText("Delete chat?")) },
        )

    private fun cancelPanel(content: SemanticsMatcher) {
        awaitMatch(content).assertIsDisplayed()
        text("Cancel").performClick()
        waitGone(content)
    }

    @Test fun moveFromTouchToTouch() = checkMove(InputMode.Touch, InputMode.Touch)

    @Test fun moveFromTouchToKeyboard() = checkMove(InputMode.Touch, InputMode.Keyboard)

    @Test fun moveFromKeyboardToTouch() = checkMove(InputMode.Keyboard, InputMode.Touch)

    @Test fun moveFromKeyboardToKeyboard() = checkMove(InputMode.Keyboard, InputMode.Keyboard)

    private fun checkMove(openMode: InputMode, returnMode: InputMode) {
        ChatListApiFixture().use { api ->
            api.installProjectMoveCommand()
            mode = openMode
            withWorkspaceApp(api, { mode }, includeManage = true) {
                waitExists(project)
                openTrigger(chat, row = true)
                clickThrough("Manage chat", "Move to project")
                val choose =
                    awaitMatch(hasText("Research") and hasAnyAncestor(isDialog())).clickAction()
                // Change mode after dispatch but before Compose can place the destination.
                onIdle {
                    assertTrue(choose())
                    mode = returnMode
                }
                waitGone(chat)
                node(project).assert(keyDefined(SemanticsActions.Expand))
                assertReturn(project, returnMode)
            }
        }
    }

    @Test fun queueFromTouchToTouch() = checkQueue(InputMode.Touch, InputMode.Touch)

    @Test fun queueFromTouchToKeyboard() = checkQueue(InputMode.Touch, InputMode.Keyboard)

    @Test fun queueFromKeyboardToTouch() = checkQueue(InputMode.Keyboard, InputMode.Touch)

    @Test fun queueFromKeyboardToKeyboard() = checkQueue(InputMode.Keyboard, InputMode.Keyboard)

    private fun checkQueue(openMode: InputMode, returnMode: InputMode) {
        ChatListApiFixture().use { api ->
            val queued =
                historyEventWire(
                    seq = 1,
                    type = "input.automation",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Brief"}]}}""",
                    run = null,
                )
            api.setChatHistory(queued)
            api.interceptCommandPath("/api/chat/events", "POST") { request ->
                val body = request.jsonBody()
                api.setChatHistory(
                    queued,
                    historyEventWire(
                        id = body.str("clientEventId"),
                        seq = 2,
                        type = "control.revoke",
                        payload = "null",
                        run = null,
                        revoke = body.str("revokesEventId"),
                    ),
                )
                """{"threadId":"$CHAT_PERSONAL"}""".toJsonResponse(201)
            }
            withWorkspaceApp(api, { mode }) {
                openPersonalChat()
                val trigger = hasTestTag("open_conversation_queue")
                val timeline = hasTestTag("conversation")
                waitExists(trigger)
                for (drain in listOf(false, true)) {
                    // A keyboard jump can leave the timeline focused before a touch opens Queue.
                    onIdle { mode = InputMode.Keyboard }
                    node(timeline).focus(assertSuccess = false).assertIsFocused()
                    onIdle { mode = openMode }
                    openTrigger(trigger, row = false)
                    waitTag("conversation_queue")
                    node(trigger).assertIsNotFocused()
                    if (drain) {
                        desc("Skip this automation", substring = true).performClick()
                        waitExists(hasText("No queued items"))
                        waitGone(trigger)
                    }
                    val content =
                        if (drain) hasText("No queued items") else hasTestTag("conversation_queue")
                    node(timeline).assertIsNotFocused()
                    onIdle { mode = returnMode }
                    node(
                            hasContentDescription("Back") and
                                hasAnyAncestor(hasAnyDescendant(content)),
                        )
                        .performClick()
                    waitGone(content)
                    assertReturn(if (drain) timeline else trigger, returnMode)
                    if (!drain) node(timeline).assertIsNotFocused()
                }
            }
        }
    }
}
