package ai.okou.android

import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.preferences.*
import ai.okou.android.settings.*
import ai.okou.android.state.SettingsDestination
import ai.okou.android.updates.*
import android.content.res.Configuration
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class OkouAppTest : ActivityComposeFixture() {
    private val owners = ViewModelStore()
    private var background: Color? = null
    private val deviceConfiguration = mutableStateOf<Configuration?>(null)
    private val windowSize = mutableStateOf<IntSize?>(null)
    private val contentHeight = mutableStateOf(Dp.Infinity)

    private open class SingleChatTestService(
        private val initialEvents: List<String> = listOf(chatEventWire()),
        private val initialHistory: List<HistoryEvent> = emptyList(),
    ) : TestChatService() {
        override suspend fun chatEvents(since: Long?) =
            if (since == null) {
                val jsonText = """{"events":[${initialEvents.joinToString(",")}],"hasMore":false}"""
                Json.decodeFromString<ChatEvents>(jsonText)
            } else {
                ChatEvents(emptyList(), false)
            }

        override suspend fun historySnapshot(threadId: String): HistorySnapshot =
            throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
            if (cursor.seqId == 0L && initialHistory.isNotEmpty()) {
                HistoryPage(initialHistory, HistoryCursor(HISTORY_LAST_EVENT, 37), false)
            } else {
                HistoryPage(emptyList(), cursor, false)
            }
    }

    private data class RenderModels(
        val chats: ChatListModel,
        val history: ConversationHistoryModel,
        val composer: ChatComposerModel,
        val preferences: MemberPreferencesModel,
        val controls: RunControlsModel,
    )

    private fun render(
        fontScale: Float = 1f,
        updateState: () -> UpdateUiState? = { null },
        failPreferenceSave: () -> Boolean = { false },
        chatService: TestChatService = TestChatService(),
        inputModeManager: InputModeManager? = null,
        defaultModel: DefaultModelSettings? = null,
        namePresentation: WorkspaceNamePresentation? = null,
        onWorkspaceApplied: (() -> Unit)? = null,
        sessionStage: SessionStage = SessionStage.Ready,
    ): RenderModels {
        val shellIdentity =
            WorkspaceIdentity("https://api.okou.ai", "shell-user", "shell-session", "shell-org")
        // Before setContent there is no Compose root for runOnIdle to wait for.
        val models = compose.runOnUiThread {
            val app = compose.activity.application as TestOkouApplication
            val (chats, history) =
                owners.workspaceChats(
                    chatService,
                    chatService,
                    owners.openChatCache(app.chatCache, shellIdentity),
                    shellIdentity,
                    { true },
                    {},
                )
            val provider =
                ViewModelProvider(
                    owners,
                    viewModelFactory {
                        initializer {
                            ChatComposerModel(
                                TestChatComposerService(),
                                app.composerJournal,
                                shellIdentity,
                                { true },
                                {},
                                {},
                            )
                        }
                        initializer {
                            val service =
                                app.createMemberPreferences(
                                    WorkspaceIdentity(
                                        "https://api.okou.ai",
                                        "font-user",
                                        "font-session",
                                        "font-org",
                                    ),
                                )
                            MemberPreferencesModel(
                                testPreferences(),
                                object : MemberPreferencesService by service {
                                    override suspend fun updatePreferences(
                                        update: MemberPreferencesUpdate,
                                    ): MemberPreferences {
                                        if (failPreferenceSave())
                                            throw httpError(400, "BAD_REQUEST")
                                        return service.updatePreferences(update)
                                    }
                                },
                                { true },
                                {},
                            )
                        }
                        initializer {
                            RunControlsModel(
                                chatService,
                                app.runControlOwners,
                                shellIdentity,
                                history,
                                { true },
                                {},
                            )
                        }
                    },
                )
            chats.refresh()
            RenderModels(
                chats = chats,
                history = history,
                composer = provider[ChatComposerModel::class.java],
                preferences = provider[MemberPreferencesModel::class.java],
                controls = provider[RunControlsModel::class.java],
            )
        }
        compose.setContent {
            val state by models.preferences.uiState.collectAsStateWithLifecycle()
            val window = LocalWindowInfo.current
            CompositionLocalProvider(
                LocalConfiguration provides
                    (deviceConfiguration.value ?: LocalConfiguration.current),
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
                LocalInputModeManager provides (inputModeManager ?: LocalInputModeManager.current),
                LocalWindowInfo provides
                    object : WindowInfo by window {
                        override val containerSize: IntSize
                            get() = windowSize.value ?: window.containerSize
                    },
            ) {
                OkouTheme(state.theme.toUiThemeMode().resolveDark(isSystemInDarkTheme())) {
                    val color = MaterialTheme.colorScheme.background
                    val snackbar = remember { SnackbarHostState() }
                    var feedbackInOverlay by remember { mutableStateOf(false) }
                    SideEffect { background = color }
                    Box {
                        Box(Modifier.heightIn(max = contentHeight.value)) {
                            val appHost =
                                OkouAppHost(
                                    settingsContent = { destination, progress, _, _, _ ->
                                        SettingsPage(rememberScrollState(), progress) {
                                            val catalogError =
                                                defaultModel
                                                    ?.takeIf {
                                                        destination == SettingsDestination.Overview
                                                    }
                                                    ?.let { model ->
                                                        settingsRefreshError(
                                                            snackbar,
                                                            model.state
                                                                .collectAsStateWithLifecycle()
                                                                .value
                                                                .settingsCatalogRefreshFailure,
                                                            SettingsR.string
                                                                .settings_model_catalog_refresh_failed,
                                                            model::dismissCatalogFailure,
                                                        )
                                                    }
                                            PaneFeedback(
                                                listOf(
                                                    catalogError,
                                                    memberPreferenceSaveError(
                                                        models.preferences,
                                                        snackbar,
                                                    ),
                                                ),
                                            )
                                            if (defaultModel != null) {
                                                SettingsGroup {
                                                    DefaultModelSetting(
                                                        defaultModel,
                                                        snackbar,
                                                        onFeedbackInOverlay = {
                                                            feedbackInOverlay = it
                                                        },
                                                    )
                                                }
                                            }
                                            SettingsGroup {
                                                AppearanceSetting(
                                                    state.theme,
                                                    models.preferences::selectTheme,
                                                )
                                            }
                                        }
                                    },
                                    onWorkspaceApplied = onWorkspaceApplied,
                                )
                            OkouApp(
                                models =
                                    OkouAppModels(
                                        identity = shellIdentity,
                                        chats = models.chats,
                                        authorizedHistory = models.history,
                                        composer = models.composer,
                                        controls = models.controls,
                                        defaultModel = defaultModel,
                                        namePresentation = namePresentation,
                                    ),
                                host = appHost,
                                config =
                                    OkouAppConfig(
                                        sessionStage = sessionStage,
                                        feedbackInOverlay = feedbackInOverlay,
                                        updateAvailable = updateState()?.available == true,
                                    ),
                                snackbar = snackbar,
                            )
                        }
                    }
                }
            }
        }
        return models
    }

    @After fun clearOwners(): Unit = compose.runOnUiThread { owners.clear() }

    @Test
    @Config(qualifiers = "en-rUS-w240dp-h450dp")
    fun compactSettingsShowTheValueBelowTheTitle() {
        render()
        compose.openChatListSettings()
        text("Appearance").scrollAndAssertDisplayed()
        val title = unmergedText("Appearance")
        assertTrue(unmergedText("System").displayedBounds().top >= title.bounds().bottom)
    }

    @Test
    fun appearanceRejectKeepsLocalSelectionAndTheNextChoiceDismissesFeedback() {
        var fail = true
        render(failPreferenceSave = { fail })
        compose.openChatListSettings()
        selectAppearance("Dark")
        val notice =
            text(compose.activity.getString(SettingsR.string.settings_appearance_sync_failed))
        assertDisplayed(notice, text("Dark"))
        onIdle { fail = false }
        text("Appearance").performClick()
        compose.onNode(isSelectable() and hasText("Dark")).assertIsSelected()
        node(isSelectable() and hasText("Light")).performSemanticsAction(SemanticsActions.OnClick)
        assertDisplayedWithout(text("Light"), notice)
    }

    private fun selectAppearance(mode: String, row: String = "Appearance") {
        text(row).scrollAndClick()
        node(isSelectable() and hasText(mode))
            .scrollAndAssertDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
    }

    @Test
    @Config(qualifiers = "b+zh+Hans-w280dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowLocalizedHubKeepsAllCategoryChipsReachableAtLargeFontScale() {
        render(fontScale = 2f)
        tag("workspace_search_entry").assertDisplayedAndClick()
        assertSearchCategoriesDisplayed()
    }

    @Test
    @KeyboardInput
    fun switchingToTouchKeepsFindSelectionAndSkipsTheChatActionReturn() {
        var mode by mutableStateOf(InputMode.Keyboard)
        val chatService = SingleChatTestService()
        render(chatService = chatService, inputModeManager = testInputModeManager({ mode }))
        awaitLabel("Personal chat", 5_000).clickAndExpect { waitDesc("Chat actions", 5_000) }
        val actions = desc("Chat actions")
        actions.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        text("Find messages").performClick()
        val query = tag("conversation_find_query").assertIsFocused()
        query.performTextReplacement("meeting")
        query.performTextInputSelection(TextRange(1, 4))
        onIdle { mode = InputMode.Touch }
        assertEquals(TextRange(1, 4), query.assertIsFocused().selectionRange())
        clickBackAndExpect { actions.assertIsDisplayed().assertIsNotFocused() }
        onIdle { mode = InputMode.Keyboard }
        actions.assertIsNotFocused()
    }

    @Test
    fun unreadyWorkspaceConversationOmitsOpenBrowserMenuAction() {
        render(chatService = SingleChatTestService(), sessionStage = SessionStage.LoadingWorkspace)
        awaitLabel("Personal chat", 5_000).performClick()
        awaitDescription("Chat actions", 5_000).performClick()
        awaitLabel("Find messages", 5_000).assertIsDisplayed()
        assertMissing("Open browser")
    }
}
