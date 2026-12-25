package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.workspaceChats
import ai.okou.android.chat.*
import ai.okou.android.state.SettingsDestination
import ai.okou.android.workflows.WorkflowModel
import android.view.KeyEvent as AndroidKeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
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
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ConversationMenuAndRecoveryReturnFocusTest : ActivityComposeFixture() {
    private val modeCombinations =
        listOf(
            InputMode.Keyboard to InputMode.Keyboard,
            InputMode.Keyboard to InputMode.Touch,
            InputMode.Touch to InputMode.Keyboard,
            InputMode.Touch to InputMode.Touch,
        )

    private fun dismissMenu(returnMode: InputMode, existingWindows: Set<View> = emptySet()) {
        onIdle {
            val window = (testPopupWindows() - existingWindows).single()
            if (returnMode == InputMode.Keyboard) {
                for (action in listOf(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.ACTION_UP)) {
                    val event = AndroidKeyEvent(action, AndroidKeyEvent.KEYCODE_BACK)
                    assertTrue(window.dispatchKeyEvent(event))
                }
            } else {
                val outside = MotionEvent.obtain(0, 0, MotionEvent.ACTION_OUTSIDE, 0f, 0f, 0)
                try {
                    assertTrue(window.dispatchTouchEvent(outside))
                } finally {
                    outside.recycle()
                }
            }
        }
        waitGone(hasTestTag("workspace_popup"), 5_000)
    }

    private fun withWorkspaceApp(
        api: ChatListApiFixture,
        mode: () -> InputMode,
        sharingAuthorized: () -> Boolean = { true },
        includeRecovery: Boolean = false,
        includeArtifacts: Boolean = false,
        includeWorkflows: Boolean = false,
        includeSharing: Boolean = false,
        includeManage: Boolean = false,
        secondChatButtonInSettings: Boolean = false,
        block: (FocusManager) -> Unit,
    ) {
        val owners = ViewModelStore()
        try {
            val app = compose.activity.application as TestOkouApplication
            val models = compose.runOnUiThread {
                val (chats, history) =
                    owners.workspaceChats(
                        api.service,
                        api.service,
                        owners.openChatCache(app.chatCache, api.identity),
                        api.identity,
                        { true },
                        {},
                    )
                val controls = owners.testModel {
                    RunControlsModel(
                        api.service,
                        app.runControlOwners,
                        api.identity,
                        history,
                        { true },
                        {},
                    )
                }
                val recovery =
                    if (includeRecovery) {
                        owners.testModel {
                            AssistantRecoveryModel(api.service, history, controls, { true }, {})
                        }
                    } else null
                val composer = owners.testModel {
                    ChatComposerModel(
                        api.service,
                        app.composerJournal,
                        api.identity,
                        { true },
                        {},
                        {},
                        recovery?.composerRecovery(),
                        history.composerHistory(),
                    )
                }
                val sharing =
                    if (includeSharing) {
                        owners.testModel {
                            ConversationSharingModel(
                                api.service.conversationSharing,
                                history.uiState,
                                sharingAuthorized,
                                { throw it },
                                {},
                            )
                        }
                    } else null
                val chatArtifacts =
                    if (includeArtifacts) {
                        owners.testModel {
                            ArtifactCatalogModel(api.service.artifacts) { throw it }
                        }
                    } else null
                val workflows =
                    if (includeWorkflows) {
                        owners.testModel {
                            WorkflowModel(api.service.workflowService, { true }, { throw it })
                        }
                    } else null
                val namePresentation =
                    if (includeManage) owners.testModel { WorkspaceNamePresentation() } else null
                chats.refresh()
                OkouAppModels(
                    chats = chats,
                    history = history,
                    composer = composer,
                    controls = controls,
                    recovery = recovery,
                    sharing = sharing,
                    chatArtifacts = chatArtifacts,
                    workflows = workflows,
                    namePresentation = namePresentation,
                )
            }
            lateinit var focus: FocusManager
            val input = testInputModeManager(mode)
            compose.setContent {
                focus = LocalFocusManager.current
                CompositionLocalProvider(LocalInputModeManager provides input) {
                    OkouTheme(dark = false) {
                        OkouApp(
                            models = models,
                            host =
                                OkouAppHost(
                                    settingsContent = { destination, _, _, _, _, openChat ->
                                        val openChatScope = rememberCoroutineScope()
                                        Column {
                                            Text(
                                                destination.name,
                                                Modifier.testTag("settings_${destination.name}"),
                                            )
                                            if (
                                                secondChatButtonInSettings &&
                                                    destination == SettingsDestination.ModelAccounts
                                            ) {
                                                Button(
                                                    onClick = {
                                                        openChatScope.launch {
                                                            assertNull(openChat(CHAT_IN_PROJECT))
                                                        }
                                                    },
                                                    modifier =
                                                        Modifier.testTag("settings_open_second"),
                                                ) {
                                                    Text("Open second chat")
                                                }
                                            }
                                        }
                                    },
                                ),
                            config = OkouAppConfig(sessionStage = SessionStage.Ready),
                        )
                    }
                }
            }
            block(focus)
        } finally {
            compose.runOnUiThread { owners.clear() }
        }
    }

    private fun openPersonalChat() {
        awaitTagNode("chat_$CHAT_PERSONAL", 5_000).performClick()
        waitDesc("Chat actions", 5_000)
    }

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

    private fun assertMenuReturn(returnMode: InputMode, setMode: (InputMode) -> Unit) {
        val actions = desc("Chat actions")
        if (returnMode == InputMode.Keyboard) {
            waitExists(hasContentDescription("Chat actions") and isFocused(), 5_000)
        } else {
            compose.waitForIdle()
            actions.assertIsDisplayed().assertIsNotFocused()
            onIdle { setMode(InputMode.Keyboard) }
            actions.assertIsNotFocused()
        }
    }

    @Test
    fun conversationMenuDismissUsesCurrentInputModeAndPreservesExternalEditorFocus() =
        compose.withKeyboardInput {
            var mode by mutableStateOf(InputMode.Keyboard)
            var dismissToken by mutableIntStateOf(0)
            val actionState =
                mutableStateOf(ConversationToolbarActionState(canManage = true, busy = false))
            lateinit var focus: FocusManager
            val input = testInputModeManager({ mode })
            compose.setOkouContent {
                focus = LocalFocusManager.current
                val draftState = rememberTextFieldState("Draft note")
                CompositionLocalProvider(LocalInputModeManager provides input) {
                    Column(Modifier.fillMaxSize()) {
                        Button(onClick = {}) { Text("Anchor") }
                        ConversationToolbarActions(
                            threadId = CHAT_PERSONAL,
                            actionState = actionState,
                            onFind = {},
                            onManage = {},
                            dismissToken = dismissToken,
                        )
                        OkouOutlinedTextField(
                            state = draftState,
                            label = "Draft",
                            modifier = Modifier.fillMaxWidth().testTag("external_editor"),
                        )
                    }
                }
            }

            val actions = desc("Chat actions")
            for ((openMode, returnMode) in modeCombinations) {
                onIdle {
                    focus.clearFocus(force = true)
                    mode = openMode
                }
                if (openMode == InputMode.Keyboard) {
                    actions.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
                } else {
                    actions.assertIsNotFocused().performClick()
                }
                waitTag("workspace_popup", 5_000)
                onIdle { mode = returnMode }
                dismissMenu(returnMode)
                assertMenuReturn(returnMode) { mode = it }
            }

            // Touch menu open/dismiss preserves unrelated editor focus and text selection.
            onIdle { mode = InputMode.Touch }
            val editor = tag("external_editor")
            editor.performClick().assertIsFocused()
            editor.performTextInputSelection(TextRange(2, 7))
            assertEquals(TextRange(2, 7), editor.selectionRange())
            val selectionPopups = onIdle { testPopupWindows().toSet() }
            actions.performClick()
            waitTag("workspace_popup", 5_000)
            dismissMenu(InputMode.Touch, selectionPopups)
            actions.assertIsNotFocused()
            editor.assertIsFocused()
            assertEquals(TextRange(2, 7), editor.selectionRange())

            // External dismissal token clears pending return without focusing overflow.
            onIdle {
                focus.clearFocus(force = true)
                mode = InputMode.Keyboard
            }
            actions.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
            waitTag("workspace_popup", 5_000)
            onIdle { dismissToken++ }
            waitGone(hasTestTag("workspace_popup"), 5_000)
            actions.assertIsNotFocused()
        }

    @Test
    fun subscriptionsRecoveryReturnUsesCurrentInputModeAndPreservesReadingPosition() =
        compose.withKeyboardInput {
            ChatListApiFixture().use { api ->
                api.setHistoryEvents(
                    CHAT_PERSONAL,
                    (1L..15L).map { RecoveryApiFixture.input(it) } +
                        listOf(RecoveryApiFixture.failure("reconnect_required", seq = 16)),
                )
                var mode by mutableStateOf(InputMode.Keyboard)
                withWorkspaceApp(api, { mode }, includeRecovery = true) { focus ->
                    openPersonalChat()
                    waitExists(hasText("Open Subscriptions") and isEnabled(), 5_000)
                    val trigger = text("Open Subscriptions")
                    val triggerBounds = trigger.bounds()

                    for ((openMode, returnMode) in modeCombinations) {
                        onIdle {
                            focus.clearFocus(force = true)
                            mode = openMode
                        }
                        if (openMode == InputMode.Keyboard) {
                            trigger.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
                        } else {
                            trigger.assertIsNotFocused().performClick()
                        }
                        waitTag("settings_ModelAccounts", 5_000)
                        onIdle { mode = returnMode }
                        clickBack()
                        waitGone(hasTestTag("settings_ModelAccounts"), 5_000)
                        waitExists(hasText("Open Subscriptions") and isEnabled(), 5_000)
                        assertEquals(triggerBounds, trigger.assertIsDisplayed().bounds())
                        if (returnMode == InputMode.Keyboard) {
                            waitExists(hasText("Open Subscriptions") and isFocused(), 5_000)
                        } else {
                            compose.waitForIdle()
                            trigger.assertIsNotFocused()
                            onIdle { mode = InputMode.Keyboard }
                            trigger.assertIsNotFocused()
                        }
                    }
                }
            }
        }

    @Test
    fun conversationMenuResourcesAndAutomationsReturnUseCurrentInputMode() =
        compose.withKeyboardInput {
            ChatListApiFixture().use { api ->
                WorkflowApiFixture(api)
                var mode by mutableStateOf(InputMode.Keyboard)
                withWorkspaceApp(
                    api,
                    { mode },
                    includeArtifacts = true,
                    includeWorkflows = true,
                ) { focus ->
                    openPersonalChat()
                    for ((menuLabel, destinationTag) in
                        listOf(
                            "Chat resources" to "chat_artifact_resources",
                            "Automations" to "chat_automations",
                        )) {
                        for ((openMode, returnMode) in modeCombinations) {
                            openMenuItem(focus, openMode, { mode = it }, menuLabel)
                            waitTag(destinationTag, 5_000)
                            onIdle { mode = returnMode }
                            clickBack()
                            waitGone(hasTestTag(destinationTag), 5_000)
                            assertMenuReturn(returnMode) { mode = it }
                        }
                    }
                }
            }
        }

    @Test
    fun conversationMenuFindReturnUsesCurrentInputMode() = compose.withKeyboardInput {
        ChatListApiFixture().use { api ->
            var mode by mutableStateOf(InputMode.Keyboard)
            withWorkspaceApp(api, { mode }) { focus ->
                openPersonalChat()
                for ((openMode, returnMode) in modeCombinations) {
                    openMenuItem(focus, openMode, { mode = it }, "Find messages")
                    waitTag("conversation_find_query", 5_000)
                    onIdle { mode = returnMode }
                    clickBack()
                    waitGone(hasTestTag("conversation_find_query"), 5_000)
                    assertMenuReturn(returnMode) { mode = it }
                }
            }
        }
    }

    @Test
    fun conversationMenuShareReturnUsesCurrentInputModeAndIgnoresFailedOpen() =
        compose.withKeyboardInput {
            ChatListApiFixture().use { api ->
                ConversationShareApiFixture(api)
                var mode by mutableStateOf(InputMode.Keyboard)
                var sharingAuthorized = true
                withWorkspaceApp(
                    api,
                    { mode },
                    sharingAuthorized = { sharingAuthorized },
                    includeSharing = true,
                ) { focus ->
                    openPersonalChat()
                    awaitLabel(SHARE_ANSWER, 5_000)
                    for ((openMode, returnMode) in modeCombinations) {
                        openMenuItem(focus, openMode, { mode = it }, "Share chat")
                        awaitLabel("0 selected", 5_000)
                        onIdle { mode = returnMode }
                        desc("Close").performClick()
                        waitGone(hasText("0 selected"), 5_000)
                        assertMenuReturn(returnMode) { mode = it }
                    }

                    // Failed open leaves no stale share return and keeps editor focus/selection.
                    onIdle { mode = InputMode.Touch }
                    awaitLabel("Keep this draft", 5_000)
                    val editor = node(hasTestTag("message_input") and hasSetTextAction())
                    editor.performClick().assertIsFocused()
                    editor.performTextInputSelection(TextRange(2, 7))
                    assertEquals(TextRange(2, 7), editor.selectionRange())
                    desc("Chat actions").performClick()
                    awaitLabel("Share chat", 5_000)
                    sharingAuthorized = false
                    text("Share chat").performClick()
                    compose.waitForIdle()
                    text("0 selected").assertDoesNotExist()
                    desc("Chat actions").assertIsNotFocused()
                    editor.assertIsFocused()
                    assertEquals(TextRange(2, 7), editor.selectionRange())
                    onIdle { mode = InputMode.Keyboard }
                    desc("Chat actions").assertIsNotFocused()
                }
            }
        }

    @Test
    fun conversationMenuManageReturnUsesCurrentInputModeAndPreservesExternalEditor() =
        compose.withKeyboardInput {
            ChatListApiFixture().use { api ->
                var mode by mutableStateOf(InputMode.Keyboard)
                withWorkspaceApp(api, { mode }, includeManage = true) { focus ->
                    openPersonalChat()
                    for ((openMode, returnMode) in modeCombinations) {
                        openMenuItem(focus, openMode, { mode = it }, "Manage chat")
                        awaitLabel("Rename", 5_000)
                        onIdle { mode = returnMode }
                        dismissByDragHandle()
                        waitGone(hasText("Rename"), 5_000)
                        assertMenuReturn(returnMode) { mode = it }
                    }

                    // Touch open/dismiss of Manage chat preserves composer focus and selection.
                    onIdle { mode = InputMode.Touch }
                    val editor = node(hasTestTag("message_input") and hasSetTextAction())
                    editor.performClick().assertIsFocused().performTextInput("Draft note")
                    editor.performTextInputSelection(TextRange(2, 7))
                    assertEquals(TextRange(2, 7), editor.selectionRange())
                    desc("Chat actions").performClick()
                    awaitLabel("Manage chat", 5_000).performClick()
                    awaitLabel("Rename", 5_000)
                    dismissByDragHandle()
                    waitGone(hasText("Rename"), 5_000)
                    compose.waitForIdle()
                    desc("Chat actions").assertIsNotFocused()
                    editor.assertIsFocused()
                    assertEquals(TextRange(2, 7), editor.selectionRange())
                }
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun switchingConversationClearsPendingMenuAndRecoveryReturns() = compose.withKeyboardInput {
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
