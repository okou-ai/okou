package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.AndroidUpdates
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.SessionOutputDelta
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListService
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPage
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.RunOutputSignal
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.preferences.MemberPreferences
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.preferences.MemberPreferencesSettings
import ai.okou.android.preferences.MemberPreferencesUpdate
import ai.okou.android.preferences.memberPreferenceSaveError
import ai.okou.android.preferences.toUiThemeMode
import ai.okou.android.settings.DefaultModelSetting
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.settings.settingsRefreshError
import ai.okou.android.state.SettingsDestination
import ai.okou.android.updates.UpdateTransfer
import ai.okou.android.updates.UpdateUiState
import ai.okou.android.updates.updateRelease
import ai.okou.android.updates.updateToolbarAction
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.platform.app.InstrumentationRegistry
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class OkouAppTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val owners = ViewModelStore()
    private var background: Color? = null
    private val deviceConfiguration = mutableStateOf<Configuration?>(null)
    private val windowSize = mutableStateOf<IntSize?>(null)
    private val contentHeight = mutableStateOf(Dp.Infinity)
    private val release = updateRelease("99.0.0")
    private val availableUpdate =
        UpdateUiState(
            installedVersion = "0.31.0",
            info = AndroidUpdates(null, release),
            transfer = UpdateTransfer.Idle,
            sdk = 35,
        )

    private fun render(
        fontScale: Float = 1f,
        updateState: () -> UpdateUiState? = { null },
        failPreferenceSave: () -> Boolean = { false },
        chatService: ChatListService = TestChatService(),
        inputModeManager: InputModeManager? = null,
        defaultModel: DefaultModelSettings? = null,
        namePresentation: WorkspaceNamePresentation? = null,
        onWorkspaceApplied: (() -> Unit)? = null,
    ): MemberPreferencesModel {
        // Before setContent there is no Compose root for runOnIdle to wait for.
        val models = compose.runOnUiThread {
            val provider =
                ViewModelProvider(
                    owners,
                    viewModelFactory {
                        initializer {
                            ChatListModel(
                                chatService,
                                (compose.activity.application as TestOkouApplication).chatCache,
                                WorkspaceIdentity(
                                    "https://api.okou.ai",
                                    "shell-user",
                                    "shell-session",
                                    "shell-org",
                                ),
                                { true },
                                {},
                            )
                        }
                        initializer {
                            val app = compose.activity.application as TestOkouApplication
                            ChatComposerModel(
                                TestChatComposerService(),
                                app.composerJournal,
                                WorkspaceIdentity(
                                    "https://api.okou.ai",
                                    "shell-user",
                                    "shell-session",
                                    "shell-org",
                                ),
                                { true },
                                {},
                                {},
                            )
                        }
                        initializer {
                            val service =
                                (compose.activity.application as TestOkouApplication)
                                    .createWorkspaceSession(
                                        WorkspaceIdentity(
                                            "https://api.okou.ai",
                                            "font-user",
                                            "font-session",
                                            "font-org",
                                        ),
                                        WorkspaceTokenProvider { "test-token" },
                                    )
                            MemberPreferencesModel(
                                testPreferences(),
                                object : WorkspaceSession by service {
                                    override suspend fun updatePreferences(
                                        update: MemberPreferencesUpdate,
                                    ): MemberPreferences {
                                        if (failPreferenceSave())
                                            throw ai.okou.android.api.ApiFailure.Http(
                                                400,
                                                "BAD_REQUEST",
                                                null,
                                                null,
                                            )
                                        return service.updatePreferences(update)
                                    }
                                },
                                { true },
                                {},
                            )
                        }
                    },
                )
            Pair(
                provider[ChatListModel::class.java].apply { refresh() } to
                    provider[ChatComposerModel::class.java],
                provider[MemberPreferencesModel::class.java],
            )
        }
        val controls = compose.runOnUiThread {
            ViewModelProvider(
                owners,
                viewModelFactory {
                    initializer {
                        val app = compose.activity.application as TestOkouApplication
                        val identity =
                            WorkspaceIdentity(
                                "https://api.okou.ai",
                                "shell-user",
                                "shell-session",
                                "shell-org",
                            )
                        RunControlsModel(
                            app.createWorkspaceSession(
                                identity,
                                WorkspaceTokenProvider { "test-token" },
                            ),
                            app.runControlOwners,
                            identity,
                            models.first.first.history,
                            { true },
                            {},
                        )
                    }
                },
            )[RunControlsModel::class.java]
        }
        compose.setContent {
            val state by models.second.uiState.collectAsStateWithLifecycle()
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
                val dark = state.theme.toUiThemeMode().resolveDark(isSystemInDarkTheme())
                OkouTheme(dark) {
                    val color = MaterialTheme.colorScheme.background
                    val snackbar = remember { SnackbarHostState() }
                    var feedbackInOverlay by remember { mutableStateOf(false) }
                    SideEffect { background = color }
                    Box {
                        Box(Modifier.heightIn(max = contentHeight.value)) {
                            val appHost =
                                OkouAppHost(
                                    settingsContent = { destination, _, _, _ ->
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
                                                memberPreferenceSaveError(models.second, snackbar),
                                            ),
                                        )
                                        SettingsScreen(
                                            models = {
                                                if (defaultModel != null)
                                                    DefaultModelSetting(
                                                        defaultModel,
                                                        snackbar,
                                                        onFeedbackInOverlay = {
                                                            feedbackInOverlay = it
                                                        },
                                                    )
                                            },
                                            myOkou = {},
                                            workspacePreferences = {
                                                MemberPreferencesSettings(models.second)
                                            },
                                        )
                                    },
                                    onWorkspaceApplied = onWorkspaceApplied,
                                )
                            OkouApp(
                                models =
                                    OkouAppModels(
                                        chats = models.first.first,
                                        composer = models.first.second,
                                        controls = controls,
                                        defaultModel = defaultModel,
                                        namePresentation = namePresentation,
                                    ),
                                host = appHost,
                                config =
                                    OkouAppConfig(
                                        workspaceReady = true,
                                        feedbackInOverlay = feedbackInOverlay,
                                        updateToolbarAction =
                                            updateState()?.let {
                                                updateToolbarAction(
                                                    it,
                                                    download = {},
                                                    install = {},
                                                    installProgress = null,
                                                    openDetails = {},
                                                )
                                            },
                                    ),
                                snackbar = snackbar,
                            )
                        }
                    }
                }
            }
        }
        return models.second
    }

    @After
    fun clearOwners() {
        compose.runOnUiThread { owners.clear() }
    }

    @Test
    fun idleRunControlsDoNotQueueDetailReadsOnOpenOrResume() {
        val detailReads = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val service =
            object : TestChatService() {
                override suspend fun chatEvents(since: Long?) =
                    if (since == null)
                        Json.decodeFromString<ChatEvents>(
                            """{"events":[${chatEventWire()}],"hasMore":false}""",
                        )
                    else ChatEvents(emptyList(), false)

                override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                    throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                    HistoryPage(emptyList(), cursor, false)

                override suspend fun threadDetail(threadId: String): ThreadDetail {
                    detailReads.incrementAndGet()
                    release.await()
                    return ThreadDetail(null)
                }
            }
        render(chatService = service)
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 5_000)
        compose.onNodeWithText("Personal chat").performClick()
        val history = compose.runOnIdle {
            ViewModelProvider(owners, viewModelFactory {})[ChatListModel::class.java].history
        }
        compose.waitUntil("the conversation to share the opening detail read", 5_000) {
            compose.runOnIdle { history.readSessionFor(CHAT_PERSONAL) != null }
        }
        compose.runOnIdle { release.complete(Unit) }
        compose.runOnIdle {
            assertEquals(ChatReadPhase.Ready, history.uiState.value.detailPhase)
            assertEquals(1, detailReads.get())
        }
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.runOnUiThread { assertNull(history.readSessionFor(CHAT_PERSONAL)) }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.runOnIdle {
            assertNotNull(history.readSessionFor(CHAT_PERSONAL))
            assertEquals(2, detailReads.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun streamingReplyAndUnrelatedChatUpdatesKeepWorkspaceCompositionStable() {
        val otherChat =
            chatEventWire(
                id = "b00527ef-ba82-4248-86c7-73611f6d73d8",
                seq = 18,
                thread = CHAT_IN_PROJECT,
                title = "Second chat",
            )
        val prompt =
            historyEventWire(
                HISTORY_LAST_EVENT,
                37,
                type = "input.prompt",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Stream the reply"}]}}""",
            )
        val rename =
            chatEventWire(
                id = "a4e64c1c-f533-49c6-81d1-d5c06ba94376",
                seq = 19,
                thread = CHAT_IN_PROJECT,
                kind = "renamed",
                title = "Renamed second chat",
            )
        val unread = AtomicBoolean()
        val renamed = AtomicBoolean()
        val service =
            object : TestChatService() {
                override suspend fun chatEvents(since: Long?) =
                    when {
                        since == null ->
                            Json.decodeFromString<ChatEvents>(
                                """{"events":[${chatEventWire()},$otherChat],"hasMore":false}""",
                            )
                        since == 18L && renamed.get() ->
                            Json.decodeFromString<ChatEvents>(
                                """{"events":[$rename],"hasMore":false}""",
                            )
                        else -> ChatEvents(emptyList(), false)
                    }

                override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                    throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                    if (cursor.seqId == 0L)
                        HistoryPage(
                            listOf(HistoryEvent.decode(prompt)),
                            HistoryCursor(HISTORY_LAST_EVENT, 37),
                            false,
                        )
                    else HistoryPage(emptyList(), cursor, false)

                override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

                override suspend fun markRead(threadId: String, throughEventId: String?) =
                    ReadState(CHAT_DATE)

                override suspend fun indicators() =
                    if (unread.get())
                        Indicators(
                            mapOf(CHAT_IN_PROJECT to IndicatorsThreadsValue.UNREAD),
                            mapOf(CHAT_IN_PROJECT to CHAT_DATE),
                        )
                    else Indicators(emptyMap(), emptyMap())
            }
        var workspaceCompositions = 0
        render(chatService = service, onWorkspaceApplied = { workspaceCompositions++ })
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 5_000)
        compose.onNodeWithText("Personal chat").performClick()
        val chats = compose.runOnIdle {
            ViewModelProvider(owners, viewModelFactory {})[ChatListModel::class.java]
        }
        val output = chats.history.output
        compose.waitUntilExactlyOneExists(hasText("Stream the reply"), 5_000)
        compose.waitUntil("the visible conversation to subscribe to the run", 5_000) {
            compose.runOnIdle { output.target.value?.runId == HISTORY_RUN }
        }
        fun emit(index: Long, text: String) {
            compose.runOnIdle {
                output.receive(
                    checkNotNull(output.target.value),
                    RunOutputSignal.Delta(
                        SessionOutputDelta(
                            CHAT_PERSONAL,
                            HISTORY_RUN,
                            "dbaf3444-98f4-495d-b626-72e31c5f9518",
                            "recomposition-test",
                            CHAT_DATE,
                            index,
                            text,
                        ),
                    ),
                )
            }
        }
        emit(0, "A live")
        compose.waitUntilExactlyOneExists(hasText("A live"), 5_000)
        val baseline = compose.runOnIdle { workspaceCompositions }
        assertTrue(baseline > 0)
        emit(1, " reply")
        compose.waitUntilExactlyOneExists(hasText("A live reply"), 5_000)
        unread.set(true)
        compose.runOnIdle { chats.refreshIndicators() }
        compose.waitUntil("the other chat indicator to update", 5_000) {
            compose.runOnIdle {
                chats.uiState.value.indicators?.threads?.get(CHAT_IN_PROJECT) ==
                    IndicatorsThreadsValue.UNREAD
            }
        }
        compose.runOnIdle { assertEquals(baseline, workspaceCompositions) }
        renamed.set(true)
        compose.runOnIdle { chats.refreshList() }
        compose.waitUntilExactlyOneExists(hasText("Renamed second chat"), 5_000)
        compose.runOnIdle { assertEquals(baseline, workspaceCompositions) }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun updateToolbarKeepsThePercentageReadableWithLargerText() {
        val percent = "50%"
        render(
            fontScale = 2f,
            updateState = {
                availableUpdate.copy(
                    transfer = UpdateTransfer.Downloading(release, release.size / 2),
                )
            },
        )
        val layouts = mutableListOf<TextLayoutResult>()
        val action =
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(R.string.updates_downloading, percent),
                )
                .assertWidthIsEqualTo(48.dp)
        val bounds = action.getUnclippedBoundsInRoot()
        assertTrue(bounds.bottom - bounds.top > 48.dp)
        val touchBounds = action.fetchSemanticsNode().touchBoundsInRoot
        val minimumTouchSize = with(compose.density) { 48.dp.roundToPx() }
        assertTrue(touchBounds.width >= minimumTouchSize - 1)
        assertTrue(touchBounds.height >= minimumTouchSize - 1)
        compose.onNodeWithText(percent, useUnmergedTree = true).performSemanticsAction(
            SemanticsActions.GetTextLayoutResult,
        ) {
            assertTrue(it(layouts))
        }
        val layout = layouts.single()
        assertEquals(1, layout.lineCount)
        assertEquals(percent.length, layout.getLineEnd(0, visibleEnd = true))
        assertFalse(layout.didOverflowHeight || layout.isLineEllipsized(0))
        assertTrue(
            "Progress glyphs at ${layout.getLineLeft(0)}..${layout.getLineRight(0)} exceed ${layout.size.width}px",
            layout.getLineLeft(0) >= -1f && layout.getLineRight(0) <= layout.size.width + 1f,
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "de-rDE-w320dp-h640dp-420dpi")
    fun updateToolbarKeepsItsBoundsAcrossLocalizedActionsWithLargeText() {
        val update = mutableStateOf(availableUpdate.copy(transfer = UpdateTransfer.Failed))
        render(fontScale = 2f, updateState = { update.value })
        val retry =
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(R.string.updates_download_failed),
                )
                .assertIsDisplayed()
        val actionBounds = retry.getUnclippedBoundsInRoot()
        val searchBounds =
            compose.onNodeWithTag("workspace_search_entry").getUnclippedBoundsInRoot()
        val logoBounds =
            compose.onNodeWithTag("workspace_search_leading").getUnclippedBoundsInRoot()
        assertEquals(8f, (searchBounds.left - logoBounds.right).value, 0.5f)
        assertEquals(8f, (actionBounds.left - searchBounds.right).value, 0.5f)
        assertEquals(searchBounds.top, actionBounds.top)
        assertEquals(searchBounds.bottom, actionBounds.bottom)
        val listBounds = compose.onNodeWithTag("chat_list").getUnclippedBoundsInRoot()
        val percentFormat = NumberFormat.getPercentInstance(Locale.GERMANY)
        val largeRelease = release.copy(size = 2_000_000_000L)
        fun progressCase(bytes: Long?, expectedFraction: Double) =
            UpdateTransfer.Downloading(largeRelease, bytes) to
                compose.activity.getString(
                    R.string.updates_downloading,
                    percentFormat.format(expectedFraction),
                )

        listOf(
                UpdateTransfer.Idle to compose.activity.getString(R.string.updates_download),
                UpdateTransfer.Interrupted to
                    compose.activity.getString(R.string.updates_error_interrupted),
                progressCase(null, 0.0),
                progressCase(1_060_000_000L, 0.53),
                progressCase(1_180_000_000L, 0.59),
                progressCase(largeRelease.size - 1, 0.99),
                progressCase(largeRelease.size, 1.0),
                UpdateTransfer.Ready(release) to compose.activity.getString(R.string.updates_ready),
            )
            .forEach { (transfer, label) ->
                compose.runOnIdle { update.value = availableUpdate.copy(transfer = transfer) }
                val action = compose.onNodeWithContentDescription(label).assertIsDisplayed()
                assertEquals(actionBounds, action.getUnclippedBoundsInRoot())
                assertEquals(
                    listBounds,
                    compose.onNodeWithTag("chat_list").getUnclippedBoundsInRoot(),
                )
            }
    }

    @Test
    fun workspaceLanguageChoicesRemainReachableWithLargeText() {
        render(fontScale = 2f)
        compose.openChatListSettings()
        compose.onNodeWithText("Language").performScrollTo().performClick()
        compose.onNodeWithText("繁體中文").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w240dp-h450dp")
    fun compactSettingsShowTheValueBelowTheTitle() {
        render()
        compose.openChatListSettings()
        compose.onNodeWithText("Display mode").performScrollTo().assertIsDisplayed()
        val title = compose.onNodeWithText("Display mode", useUnmergedTree = true)
        val value = compose.onNodeWithText("Follow system", useUnmergedTree = true)
        assertTrue(
            value.assertIsDisplayed().getUnclippedBoundsInRoot().top >=
                title.getUnclippedBoundsInRoot().bottom,
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun chatFilterSurvivesSettingsAndBack() {
        render()
        compose.onNodeWithContentDescription("Chats").assertExists()
        compose.onNodeWithContentDescription("More actions").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").assertIsDisplayed()
        compose.onNodeWithContentDescription("Filter").performClick()
        compose.onNodeWithText("Inbox").assertIsSelected().assertHeightIsEqualTo(48.dp)
        assertProjectFilterMenu()
        compose.onNodeWithText("Archived").performClick()
        compose.openChatListSettings()
        compose.onNodeWithText("Display mode").assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        compose
            .onNodeWithTag("chat_filter_heading_row")
            .assertIsDisplayed()
            .assertHeightIsEqualTo(56.dp)
        compose
            .onNodeWithTag("chat_filter_heading_icon")
            .assertIsDisplayed()
            .assertWidthIsEqualTo(18.dp)
            .assertHeightIsEqualTo(18.dp)
        val heading =
            compose
                .onNodeWithTag("chat_filter_heading")
                .assertIsDisplayed()
                .assert(hasText("Archived"))
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        val headingLayouts = mutableListOf<TextLayoutResult>()
        heading.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(headingLayouts))
        }
        val headingStyle = headingLayouts.single().layoutInput.style
        assertEquals(16.sp, headingStyle.fontSize)
        assertEquals(24.sp, headingStyle.lineHeight)
        assertEquals(FontWeight.Normal, headingStyle.fontWeight)
        val backToInbox = compose.onNodeWithText("Back to Inbox")
        backToInbox.assertIsDisplayed().assertHasClickAction()
        val backToInboxBounds = backToInbox.getUnclippedBoundsInRoot()
        assertTrue(backToInboxBounds.bottom - backToInboxBounds.top >= 48.dp)
        val backToInboxLayouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Back to Inbox", useUnmergedTree = true).performSemanticsAction(
            SemanticsActions.GetTextLayoutResult,
        ) {
            assertTrue(it(backToInboxLayouts))
        }
        val backToInboxStyle = backToInboxLayouts.single().layoutInput.style
        assertEquals(16.sp, backToInboxStyle.fontSize)
        assertEquals(24.sp, backToInboxStyle.lineHeight)
        assertEquals(FontWeight.Normal, backToInboxStyle.fontWeight)
        compose.onNodeWithText("New chat").assertIsDisplayed()
        compose
            .onNodeWithContentDescription("Filter")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Archived"))
        compose.onNodeWithContentDescription("Filter").performClick()
        compose.onNode(hasText("Archived").and(isSelected())).assertIsDisplayed()
        compose.onNodeWithText("Inbox").performClick()
        compose.onNodeWithTag("chat_filter_heading_row").assertDoesNotExist()
        compose.onNodeWithTag("chat_filter_heading_icon").assertDoesNotExist()
        compose.onNodeWithTag("chat_filter_heading").assertDoesNotExist()
        compose.onNodeWithText("Back to Inbox").assertDoesNotExist()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun updateOverflowOpensTheSameFilterMenu() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            render(
                updateState = { availableUpdate },
                namePresentation = WorkspaceNamePresentation(),
            )
            assertUpdateOverflowFilterMenu()
        } finally {
            instrumentation.setInTouchMode(true)
        }
    }

    private fun assertUpdateOverflowFilterMenu() {
        val more = compose.onNodeWithContentDescription("More actions")
        more.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        more.performClick()
        compose
            .onNodeWithTag("workspace_popup")
            .assertWidthIsEqualTo(244.dp)
            .assertHeightIsEqualTo(112.dp)
        val filter = compose.onNodeWithText("Filter").getUnclippedBoundsInRoot()
        val settings = compose.onNodeWithText("Settings").getUnclippedBoundsInRoot()
        assertTrue(filter.top < settings.top)
        compose.onNodeWithText("New Project").assertDoesNotExist()
        compose.onNodeWithText("Filter").performClick()
        assertProjectFilterMenu()
        compose.onNodeWithText("New Project").performClick()
        compose.onNodeWithContentDescription("Project name").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        more.assertIsFocused()
        more.performClick()
        compose.onNodeWithText("Filter").performClick()
        compose.onNodeWithText("Inbox").assertIsSelected()
        compose.onNodeWithText("Mark all as read").assertIsNotEnabled()
        compose.onNodeWithText("Muted").performClick()
        compose.onNodeWithTag("chat_filter_heading").assertIsDisplayed().assert(hasText("Muted"))
        compose
            .onNodeWithContentDescription("More actions")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Muted"))
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.onNodeWithText("Filter").performClick()
        compose.onNode(hasText("Muted").and(isSelected())).assertIsDisplayed()
        compose.onNodeWithText("Inbox").performClick()
        compose.onNodeWithTag("chat_filter_heading").assertDoesNotExist()
    }

    private fun assertProjectFilterMenu() {
        compose
            .onNodeWithTag("workspace_popup")
            .assertWidthIsEqualTo(244.dp)
            .assertHeightIsEqualTo(326.dp)
        val project = compose.onNodeWithText("New Project").getUnclippedBoundsInRoot()
        val bulk =
            compose
                .onNodeWithText("Mark all as read")
                .assertIsNotEnabled()
                .getUnclippedBoundsInRoot()
        val inbox = compose.onNodeWithText("Inbox").getUnclippedBoundsInRoot()
        assertEquals(11.dp, inbox.top - bulk.bottom)
        val muted = compose.onNodeWithText("Muted").getUnclippedBoundsInRoot()
        assertEquals(11.dp, project.top - muted.bottom)
        val projectIcon =
            compose
                .onAllNodesWithTag("workspace_menu_leading_icon", useUnmergedTree = true)[5]
                .assertWidthIsEqualTo(24.dp)
                .assertHeightIsEqualTo(24.dp)
        val projectText = compose.onNodeWithText("New Project", useUnmergedTree = true)
        val labelStart = projectText.getUnclippedBoundsInRoot().left
        for (label in listOf("Mark all as read", "Inbox", "Unread", "Archived", "Muted")) {
            val option = compose.onNodeWithText(label, useUnmergedTree = true)
            assertEquals(labelStart, option.getUnclippedBoundsInRoot().left)
        }
        assertEquals(12.dp, labelStart - projectIcon.getUnclippedBoundsInRoot().right)
    }

    @Test
    fun appearanceRejectKeepsLocalSelectionAndTheNextChoiceDismissesFeedback() {
        var fail = true
        render(failPreferenceSave = { fail })
        compose.openChatListSettings()
        selectAppearance("Dark")
        val notice =
            compose.onNodeWithText(
                compose.activity.getString(SettingsR.string.settings_appearance_sync_failed),
            )
        notice.assertIsDisplayed()
        compose.onNodeWithText("Dark").assertIsDisplayed()
        compose.runOnIdle { fail = false }
        compose.onNodeWithText("Display mode").performClick()
        compose.onNode(isSelectable() and hasText("Dark")).assertIsSelected()
        compose
            .onNode(isSelectable() and hasText("Light"))
            .performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Light").assertIsDisplayed()
        notice.assertDoesNotExist()
    }

    @Test
    fun separatePreferenceRejectionsAreShownInOrder() {
        val preferences = render(failPreferenceSave = { true })
        compose.openChatListSettings()
        selectAppearance("Dark")
        val appearanceFailure =
            compose.onNodeWithText(
                compose.activity.getString(SettingsR.string.settings_appearance_sync_failed),
            )
        val timezoneFailure =
            compose.onNodeWithText(
                compose.activity.getString(SettingsR.string.settings_timezone_save_failed),
            )
        appearanceFailure.assertIsDisplayed()

        compose.runOnIdle { preferences.selectTimezone("Asia/Kathmandu") }

        appearanceFailure.assertIsDisplayed()
        timezoneFailure.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(5_000)
        appearanceFailure.assertDoesNotExist()
        timezoneFailure.assertIsDisplayed()
        compose.mainClock.advanceTimeBy(5_000)
        timezoneFailure.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h900dp")
    fun openingTheModelPickerDoesNotRestartCatalogFeedbackTimeout() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            ChatListApiFixture().use { api ->
                DefaultModelApiFixture(api)
                val defaultResponse = api.commandResponse
                val failCatalog = AtomicBoolean(false)
                api.commandResponse = { request ->
                    if (failCatalog.get() && request.requestUrl?.encodedPath == "/api/v2/models")
                        MockResponse().setResponseCode(400)
                    else defaultResponse(request)
                }
                val app = compose.activity.application as TestOkouApplication
                val model =
                    DefaultModelSettings(
                        scope,
                        api.service,
                        api.identity,
                        app.defaultModelStore,
                        { true },
                    ) {
                        if (it !is ApiFailure.Http || it.status != 400) throw it
                    }
                render(defaultModel = model)
                compose.runOnIdle { model.foreground(true) }
                compose.openChatListSettings()
                val entry = hasText("Default model") and hasClickAction()
                compose.waitUntilExactlyOneExists(entry, 10_000)
                compose.runOnIdle {
                    model.foreground(false)
                    failCatalog.set(true)
                    model.foreground(true)
                }
                val message = app.getString(SettingsR.string.settings_model_catalog_refresh_failed)
                compose.waitUntilExactlyOneExists(hasText(message), 10_000)
                val notice = compose.onNodeWithText(message).assertIsDisplayed()
                compose.mainClock.autoAdvance = false
                try {
                    compose.mainClock.advanceTimeBy(3_000)
                    compose.onNode(entry).performClick()
                    compose.mainClock.advanceTimeByFrame()
                    compose.waitForIdle()
                    compose.mainClock.advanceTimeBy(450)
                    compose.onNode(hasText("Okou") and isSelectable()).assertIsDisplayed()
                    notice.assertIsDisplayed()

                    compose.mainClock.advanceTimeBy(2_100)
                    notice.assertDoesNotExist()
                } finally {
                    compose.mainClock.autoAdvance = true
                }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-notnight")
    fun manualAppearanceAndLiveSystemChangesRetainTheActiveDestination() {
        render()
        val light = compose.runOnIdle { background }
        compose.openChatListSettings()
        selectAppearance("Dark")
        compose.onNodeWithText("Dark").assertIsDisplayed()
        compose.runOnIdle { org.junit.Assert.assertNotEquals(light, background) }
        selectAppearance("Follow system")
        compose.runOnIdle { assertEquals(light, background) }
        compose.runOnIdle {
            deviceConfiguration.value =
                Configuration(compose.activity.resources.configuration).apply {
                    uiMode =
                        (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                            Configuration.UI_MODE_NIGHT_YES
                }
        }
        compose.onNodeWithText("Follow system").assertIsDisplayed()
        compose.runOnIdle { org.junit.Assert.assertNotEquals(light, background) }
        selectAppearance("Light")
        compose.runOnIdle { assertEquals(light, background) }
        selectAppearance("Follow system")
        compose.runOnIdle { org.junit.Assert.assertNotEquals(light, background) }
    }

    private fun selectAppearance(mode: String, row: String = "Display mode") {
        compose.onNodeWithText(row).performScrollTo().performClick()
        compose
            .onNode(isSelectable() and hasText(mode))
            .performScrollTo()
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h900dp")
    fun expandedWindowShowsOneListAndAnUnselectedPaneUntilTheWindowShrinks() {
        render()
        compose.onNodeWithTag("chat_list").assertExists()
        compose.onNodeWithTag("workspace_new_chat").assertExists()
        compose.onNodeWithTag("conversation").assertDoesNotExist()
        compose.openChatListSettings()
        compose.onNodeWithText("Follow system").assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag("workspace_new_chat").assertExists()
        compose.runOnIdle {
            deviceConfiguration.value =
                Configuration(compose.activity.resources.configuration).apply {
                    screenHeightDp = 479
                }
        }
        compose.onNodeWithTag("workspace_new_chat").assertExists()
        compose.runOnIdle {
            val density = compose.activity.resources.displayMetrics.density
            windowSize.value = IntSize((900 * density).toInt(), (479 * density).toInt())
        }
        compose.onNodeWithTag("chat_list").assertExists()
        compose.onNodeWithTag("workspace_new_chat").assertDoesNotExist()
        compose.runOnIdle { windowSize.value = null }
        compose.onNodeWithTag("workspace_new_chat").assertExists()
    }

    private fun waitForSendBeforeResize() {
        // The editor accepts input while the draft journal is still loading.
        compose.waitUntilExactlyOneExists(hasContentDescription("Send") and isEnabled(), 5_000)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortNewChatEditorKeepsTheDraftAndSelectionWhenResized() {
        render()
        compose.onNodeWithText("New chat").performClick()
        val input = compose.onNodeWithTag("message_input").assertIsDisplayed().assertIsEnabled()
        val send = compose.onNodeWithContentDescription("Send")
        send.assertIsDisplayed().assertIsNotEnabled()
        fun resize(heightDp: Int) = compose.runOnIdle {
            val density = compose.activity.resources.displayMetrics.density
            windowSize.value = IntSize((400 * density).toInt(), (heightDp * density).toInt())
        }
        val draft = (1..20).joinToString("\n") { "Draft line $it" }
        val selection = TextRange(12, 24)
        fun assertDraftAndSelection() {
            val semantics = input.fetchSemanticsNode().config
            assertEquals(draft, semantics[SemanticsProperties.EditableText].text)
            assertEquals(selection, semantics[SemanticsProperties.TextSelectionRange])
        }

        input.performTextReplacement(draft)
        input.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        input.performTextInputSelection(selection)
        // Six complete 24dp lines plus 6dp above and below fit under the 160dp cap.
        input.assertHeightIsEqualTo(156.dp)
        waitForSendBeforeResize()

        resize(479)
        input.assertHeightIsEqualTo(48.dp).assertIsFocused()
        val compactLayouts = mutableListOf<TextLayoutResult>()
        input.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(compactLayouts))
        }
        val compactLayout = compactLayouts.single()
        assertEquals(1, compactLayout.lineCount)
        assertEquals(draft.length, compactLayout.getLineEnd(0))
        send
            .assertIsDisplayed()
            .assertIsEnabled()
            .assertHasClickAction()
            .assertWidthIsEqualTo(40.dp)
            .assertHeightIsEqualTo(40.dp)
        val touchBounds = send.fetchSemanticsNode().touchBoundsInRoot
        val minimumTouchSize = with(compose.density) { 48.dp.roundToPx() }
        assertTrue(touchBounds.width >= minimumTouchSize - 1)
        assertTrue(touchBounds.height >= minimumTouchSize - 1)
        val compactSemantics = input.fetchSemanticsNode().config
        assertEquals(draft, compactSemantics[SemanticsProperties.InputText].text)
        assertEquals(selection, compactSemantics[SemanticsProperties.TextSelectionRange])

        resize(480)
        // At the 144dp cap only five complete lines fit with the same padding.
        input.assertHeightIsEqualTo(132.dp).assertIsFocused()
        assertDraftAndSelection()

        resize(520)
        input.assertHeightIsEqualTo(156.dp).assertIsFocused()
        assertDraftAndSelection()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortNewChatEditorFitsOneLineAtLargeFontScale() {
        val density = compose.activity.resources.displayMetrics.density
        compose.runOnUiThread {
            windowSize.value = IntSize((540 * density).toInt(), (320 * density).toInt())
        }
        render(fontScale = 2f)
        compose.onNodeWithText("New chat").performClick()
        val input = compose.onNodeWithTag("message_input").assertIsDisplayed()
        input.performTextReplacement("First line\nSecond line")

        val scaledLineHeight = with(Density(density, fontScale = 2f)) { 24.sp.toDp() }
        input.assertHeightIsEqualTo(scaledLineHeight + 16.dp)
        val layouts = mutableListOf<TextLayoutResult>()
        input.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val layout = layouts.single()
        assertEquals(1, layout.lineCount)
        assertEquals("First line Second line".length, layout.getLineEnd(0))
        compose.onNodeWithContentDescription("Send").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h520dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun newChatKeepsSendReachableWhenTheAvailableHeightShrinks() {
        val density = compose.activity.resources.displayMetrics.density
        compose.runOnUiThread {
            windowSize.value = IntSize((400 * density).toInt(), (520 * density).toInt())
        }
        render(
            inputModeManager =
                object : InputModeManager {
                    override val inputMode = InputMode.Keyboard

                    override fun requestInputMode(inputMode: InputMode) =
                        this.inputMode == inputMode
                },
        )
        compose.onNodeWithText("New chat").performClick()
        val input = compose.onNodeWithTag("message_input").assertIsEnabled()
        val draft = (1..20).joinToString("\n") { "Draft line $it" }
        input.performTextReplacement(draft)
        input.performClick().assertIsFocused()
        input.assertHeightIsEqualTo(156.dp)
        waitForSendBeforeResize()

        // Model the space lost to the IME while the editor stays focused.
        for (height in listOf(300.dp, 270.dp, 240.dp, 210.dp)) {
            compose.runOnIdle { contentHeight.value = height }
        }

        val bounds = input.getUnclippedBoundsInRoot()
        val editorHeight = bounds.bottom - bounds.top
        assertTrue(editorHeight > 48.dp && editorHeight < 156.dp)
        val send =
            compose.onNodeWithContentDescription("Send").assertIsDisplayed().assertIsEnabled()
        send.assertHeightIsEqualTo(40.dp)
        val visible = send.fetchSemanticsNode().boundsInRoot
        assertEquals(40 * density, visible.height, 0.5f)
        val touchBounds = send.fetchSemanticsNode().touchBoundsInRoot
        assertTrue(touchBounds.height >= 48 * density - 1)
        assertEquals(
            draft,
            input
                .assertIsFocused()
                .fetchSemanticsNode()
                .config[SemanticsProperties.EditableText]
                .text,
        )
    }

    @Test
    fun wideLayoutUsesTheWindowWidthAndMinimumHeight() {
        assertEquals(null, workspaceListPaneWidth(839, 900))
        assertEquals(null, workspaceListPaneWidth(1100, 479))
        assertEquals(320, workspaceListPaneWidth(840, 480))
        assertEquals(320, workspaceListPaneWidth(1099, 900))
        assertEquals(344, workspaceListPaneWidth(1100, 480))
    }

    @Test
    @Config(qualifiers = "b+zh+Hans-w280dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowLocalizedHubKeepsAllCategoryChipsReachableAtLargeFontScale() {
        render(fontScale = 2f)
        compose.onNodeWithTag("workspace_search_entry").assertIsDisplayed().performClick()
        for (tag in
            listOf(
                "search_type_All",
                "search_type_Chats",
                "search_type_Messages",
                "search_type_Artifacts",
                "search_type_Workflows",
                "search_type_Connectors",
            )) {
            compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "de-rDE-w400dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun longLocalizedLabelsRemainOperableAtLargeFontScale() {
        val initialListResponse = CompletableDeferred<Unit>()
        val chatService =
            object : TestChatService() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    initialListResponse.await()
                    return super.chatEvents(since)
                }
            }
        render(fontScale = 2f, chatService = chatService)
        compose.openChatListSettings(settings = "Einstellungen")
        selectAppearance("Dunkel", row = "Anzeigemodus")
        compose.onNodeWithText("Dunkel").assertIsDisplayed()
        compose.onNodeWithText("Region").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Zeitzone").performScrollTo().assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithContentDescription("Zurück").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Chats").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(304)
        compose.onNodeWithContentDescription("Chats werden geladen…").assertIsDisplayed()
        initialListResponse.complete(Unit)

        compose.waitUntil(10_000) {
            compose
                .onAllNodes(hasContentDescription("Chats werden geladen…"))
                .fetchSemanticsNodes()
                .isEmpty()
        }
        compose.onNodeWithContentDescription("Filter").assertIsDisplayed().performClick()
        compose.onNodeWithText("Archiviert").assertIsDisplayed().performClick()
        compose
            .onNodeWithTag("chat_filter_heading")
            .assertIsDisplayed()
            .assert(hasText("Archiviert"))
        val backToInbox = "Zurück zum Posteingang"
        val labelLayouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(backToInbox, useUnmergedTree = true).performSemanticsAction(
            SemanticsActions.GetTextLayoutResult,
        ) {
            assertTrue(it(labelLayouts))
        }
        val labelLayout = labelLayouts.single()
        assertTrue(labelLayout.lineCount > 1)
        assertFalse(labelLayout.hasVisualOverflow)
        val action = compose.onNodeWithText(backToInbox).assertIsDisplayed()
        val bounds = action.getUnclippedBoundsInRoot()
        assertTrue(bounds.bottom - bounds.top >= 48.dp)
        action.performClick()
        compose.onNodeWithTag("chat_filter_heading").assertDoesNotExist()
    }
}
