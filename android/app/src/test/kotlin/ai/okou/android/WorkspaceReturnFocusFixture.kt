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
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.launch
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal abstract class WorkspaceReturnFocusFixture : ActivityComposeFixture() {
    protected val modeCombinations =
        listOf(
            InputMode.Keyboard to InputMode.Keyboard,
            InputMode.Keyboard to InputMode.Touch,
            InputMode.Touch to InputMode.Keyboard,
            InputMode.Touch to InputMode.Touch,
        )

    protected fun dismissMenu(returnMode: InputMode, existingWindows: Set<View> = emptySet()) {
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

    protected fun withWorkspaceApp(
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
                        api.service.chatList,
                        api.service.conversation,
                        owners.openChatCache(app.chatCache, api.identity),
                        api.identity,
                        { true },
                        {},
                    )
                val controls = owners.testModel {
                    RunControlsModel(
                        api.service.conversation,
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
                            AssistantRecoveryModel(
                                api.service.settings,
                                history,
                                controls,
                                { true },
                                {},
                            )
                        }
                    } else null
                val composer = owners.testModel {
                    ChatComposerModel(
                        api.service.composer,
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
                    identity = api.identity,
                    chats = chats,
                    authorizedHistory = history,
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

    protected fun openPersonalChat() {
        awaitTagNode("chat_$CHAT_PERSONAL", 5_000).performClick()
        waitDesc("Chat actions", 5_000)
    }
}
