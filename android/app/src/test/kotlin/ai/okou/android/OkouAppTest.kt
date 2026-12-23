package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.SessionOutputDelta
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.httpError
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPage
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.RunOutputSignal
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.chat.openChatCache
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.feature.updates.R as UpdatesR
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
import ai.okou.android.updates.UpdateInfo
import ai.okou.android.updates.UpdateTransfer
import ai.okou.android.updates.UpdateUiState
import ai.okou.android.updates.updateRelease
import ai.okou.android.updates.updateToolbarAction
import android.content.res.Configuration
import androidx.annotation.StringRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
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
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
internal class OkouAppTest : ActivityComposeFixture() {
    private val owners = ViewModelStore()
    private var background: Color? = null
    private val deviceConfiguration = mutableStateOf<Configuration?>(null)
    private val windowSize = mutableStateOf<IntSize?>(null)
    private val contentHeight = mutableStateOf(Dp.Infinity)
    private val release = updateRelease("99.0.0")
    private val availableUpdate =
        UpdateUiState(
            installedVersion = "0.31.0",
            info = UpdateInfo(null, release),
            transfer = UpdateTransfer.Idle,
            sdk = 35,
        )

    private fun str(@StringRes id: Int, vararg args: Any) = compose.activity.getString(id, *args)

    private open class SingleChatTestService(
        private val initialEvents: List<String> = listOf(chatEventWire()),
        private val initialHistory: List<HistoryEvent> = emptyList(),
    ) : TestChatService() {
        override suspend fun chatEvents(since: Long?) =
            if (since == null) {
                Json.decodeFromString<ChatEvents>(
                    """{"events":[${initialEvents.joinToString(",")}],"hasMore":false}""",
                )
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
        val composer: ChatComposerModel,
        val preferences: MemberPreferencesModel,
        val controls: RunControlsModel,
    )

    private fun setWindowSize(widthDp: Int, heightDp: Int, beforeContent: Boolean = false) {
        val update = {
            val density = compose.activity.resources.displayMetrics.density
            windowSize.value = IntSize((widthDp * density).toInt(), (heightDp * density).toInt())
        }
        if (beforeContent) compose.runOnUiThread(update) else compose.runOnIdle(update)
    }

    private fun SemanticsNodeInteraction.assertMinTouchTarget(checkWidth: Boolean = true) {
        val touchBounds = fetchSemanticsNode().touchBoundsInRoot
        val minimumTouchSize = with(compose.density) { 48.dp.roundToPx() }
        if (checkWidth) assertTrue(touchBounds.width >= minimumTouchSize - 1)
        assertTrue(touchBounds.height >= minimumTouchSize - 1)
    }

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
    ): MemberPreferencesModel {
        // Before setContent there is no Compose root for runOnIdle to wait for.
        val models = compose.runOnUiThread {
            val app = compose.activity.application as TestOkouApplication
            val shellIdentity =
                WorkspaceIdentity(
                    "https://api.okou.ai",
                    "shell-user",
                    "shell-session",
                    "shell-org",
                )
            lateinit var chats: ChatListModel
            val provider =
                ViewModelProvider(
                    owners,
                    viewModelFactory {
                        initializer {
                            val lease = owners.openChatCache(app.chatCache, shellIdentity)
                            ChatListModel(
                                chatService,
                                historyService = chatService,
                                cache = lease,
                                projectCache = lease,
                                historyCache = lease,
                                shellIdentity,
                                { true },
                                {},
                            )
                        }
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
                                app.createWorkspaceSession(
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
                                app.createWorkspaceSession(
                                    shellIdentity,
                                    WorkspaceTokenProvider { "test-token" },
                                ),
                                app.runControlOwners,
                                shellIdentity,
                                chats.history,
                                { true },
                                {},
                            )
                        }
                    },
                )
            chats = provider[ChatListModel::class.java].apply { refresh() }
            RenderModels(
                chats = chats,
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
                                    settingsContent = { destination, _, _, _, _, _ ->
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
                                                MemberPreferencesSettings(models.preferences)
                                            },
                                        )
                                    },
                                    onWorkspaceApplied = onWorkspaceApplied,
                                )
                            OkouApp(
                                models =
                                    OkouAppModels(
                                        chats = models.chats,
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
                                        updateToolbarAction =
                                            updateState()?.let {
                                                updateToolbarAction(
                                                        it,
                                                        download = {},
                                                        install = {},
                                                        installProgress = null,
                                                        openDetails = {},
                                                    )
                                                    ?.toolbarContent()
                                            },
                                    ),
                                snackbar = snackbar,
                            )
                        }
                    }
                }
            }
        }
        return models.preferences
    }

    @After fun clearOwners(): Unit = compose.runOnUiThread { owners.clear() }

    @Test
    fun idleRunControlsDoNotQueueDetailReadsOnOpenOrResume() {
        val detailReads = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val service =
            object : SingleChatTestService() {
                override suspend fun threadDetail(threadId: String): ThreadDetail {
                    detailReads.incrementAndGet()
                    release.await()
                    return ThreadDetail(null)
                }
            }
        render(chatService = service)
        waitExists(hasText("Personal chat"), 5_000)
        text("Personal chat").performClick()
        val history = compose.runOnIdle {
            ViewModelProvider(owners, viewModelFactory {})[ChatListModel::class.java].history
        }
        waitIdle("the conversation to share the opening detail read", 5_000) {
            history.readSessionFor(CHAT_PERSONAL) != null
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
        val prompt = promptEventWire(HISTORY_LAST_EVENT, 37, "Stream the reply")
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
            object :
                SingleChatTestService(
                    initialEvents = listOf(chatEventWire(), otherChat),
                    initialHistory = listOf(HistoryEvent.decode(prompt)),
                ) {
                override suspend fun chatEvents(since: Long?) =
                    if (since == 18L && renamed.get()) {
                        Json.decodeFromString<ChatEvents>(
                            """{"events":[$rename],"hasMore":false}""",
                        )
                    } else {
                        super.chatEvents(since)
                    }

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
        waitExists(hasText("Personal chat"), 5_000)
        text("Personal chat").performClick()
        val chats = compose.runOnIdle {
            ViewModelProvider(owners, viewModelFactory {})[ChatListModel::class.java]
        }
        val output = chats.history.output
        waitExists(hasText("Stream the reply"), 5_000)
        waitIdle("the visible conversation to subscribe to the run", 5_000) {
            output.target.value?.runId == HISTORY_RUN
        }
        fun emit(index: Long, text: String): Unit = compose.runOnIdle {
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
        emit(0, "A live")
        waitExists(hasText("A live"), 5_000)
        val baseline = compose.runOnIdle { workspaceCompositions }
        assertTrue(baseline > 0)
        emit(1, " reply")
        waitExists(hasText("A live reply"), 5_000)
        unread.set(true)
        compose.runOnIdle { chats.refreshIndicators() }
        waitIdle("the other chat indicator to update", 5_000) {
            chats.uiState.value.indicators?.threads?.get(CHAT_IN_PROJECT) ==
                IndicatorsThreadsValue.UNREAD
        }
        compose.runOnIdle { assertEquals(baseline, workspaceCompositions) }
        renamed.set(true)
        compose.runOnIdle { chats.refreshList() }
        waitExists(hasText("Renamed second chat"), 5_000)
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
        val action =
            desc(str(UpdatesR.string.updates_downloading, percent)).assertWidthIsEqualTo(48.dp)
        val bounds = action.bounds()
        assertTrue(bounds.bottom - bounds.top > 48.dp)
        action.assertMinTouchTarget()
        val layout = text(percent, useUnmergedTree = true).textLayoutResult()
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
        val actionBounds =
            desc(str(UpdatesR.string.updates_download_failed)).assertIsDisplayed().bounds()
        val searchBounds = tag("workspace_search_entry").bounds()
        val logoBounds = tag("workspace_search_leading").bounds()
        assertEquals(8f, (searchBounds.left - logoBounds.right).value, 0.5f)
        assertEquals(8f, (actionBounds.left - searchBounds.right).value, 0.5f)
        assertEquals(searchBounds.top, actionBounds.top)
        assertEquals(searchBounds.bottom, actionBounds.bottom)
        val listBounds = tag("chat_list").bounds()
        val percentFormat = NumberFormat.getPercentInstance(Locale.GERMANY)
        val largeRelease = release.copy(size = 2_000_000_000L)
        fun progressCase(bytes: Long?, expectedFraction: Double) =
            UpdateTransfer.Downloading(largeRelease, bytes) to
                str(UpdatesR.string.updates_downloading, percentFormat.format(expectedFraction))

        listOf(
                UpdateTransfer.Idle to str(UpdatesR.string.updates_download),
                UpdateTransfer.Interrupted to str(UpdatesR.string.updates_error_interrupted),
                progressCase(null, 0.0),
                progressCase(1_060_000_000L, 0.53),
                progressCase(1_180_000_000L, 0.59),
                progressCase(largeRelease.size - 1, 0.99),
                progressCase(largeRelease.size, 1.0),
                UpdateTransfer.Ready(release) to str(UpdatesR.string.updates_ready),
            )
            .forEach { (transfer, label) ->
                compose.runOnIdle { update.value = availableUpdate.copy(transfer = transfer) }
                val action = desc(label).assertIsDisplayed()
                assertEquals(actionBounds, action.bounds())
                assertEquals(listBounds, tag("chat_list").bounds())
            }
    }

    @Test
    @Config(qualifiers = "en-rUS-w240dp-h450dp")
    fun compactSettingsShowTheValueBelowTheTitle() {
        render()
        compose.openChatListSettings()
        text("Display mode").performScrollTo().assertIsDisplayed()
        val title = text("Display mode", useUnmergedTree = true)
        val value = text("Follow system", useUnmergedTree = true)
        assertTrue(value.assertIsDisplayed().bounds().top >= title.bounds().bottom)
    }

    @Test
    fun settingsReturnUsesTheCurrentModeEvenWhenOverflowReplacesTheButton() =
        compose.withKeyboardInput {
            var mode by mutableStateOf(InputMode.Keyboard)
            var update by mutableStateOf<UpdateUiState?>(null)
            render(updateState = { update }, inputModeManager = testInputModeManager({ mode }))

            val settings = desc("Settings")
            settings.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
            text("Display mode").assertExists()
            clickBack()
            settings.assertIsFocused().press(Key.Enter)
            text("Display mode").assertExists()

            compose.runOnIdle {
                mode = InputMode.Touch
                update = availableUpdate
            }
            clickBack()
            val overflow = desc("More actions").assertIsDisplayed().assertIsNotFocused()
            compose.runOnIdle { mode = InputMode.Keyboard }
            overflow.assertIsNotFocused()
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun chatFilterSurvivesSettingsAndBack() {
        render()
        desc("Chats").assertExists()
        desc("More actions").assertDoesNotExist()
        desc("Settings").assertIsDisplayed()
        desc("Filter").performClick()
        text("Inbox").assertIsSelected().assertHeightIsEqualTo(48.dp)
        assertProjectFilterMenu()
        text("Archived").performClick()
        compose.openChatListSettings()
        text("Display mode").assertExists()
        desc("Back").performClick()
        tag("chat_filter_heading_row").assertIsDisplayed().assertHeightIsEqualTo(56.dp)
        tag("chat_filter_heading_icon")
            .assertIsDisplayed()
            .assertWidthIsEqualTo(18.dp)
            .assertHeightIsEqualTo(18.dp)
        val heading =
            tag("chat_filter_heading")
                .assertIsDisplayed()
                .assert(hasText("Archived"))
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        val headingStyle = heading.textLayoutResult().layoutInput.style
        assertEquals(16.sp, headingStyle.fontSize)
        assertEquals(24.sp, headingStyle.lineHeight)
        assertEquals(FontWeight.Normal, headingStyle.fontWeight)
        val backToInbox = text("Back to Inbox")
        backToInbox.assertIsDisplayed().assertHasClickAction()
        val backToInboxBounds = backToInbox.bounds()
        assertTrue(backToInboxBounds.bottom - backToInboxBounds.top >= 48.dp)
        val backToInboxStyle =
            text("Back to Inbox", useUnmergedTree = true).textLayoutResult().layoutInput.style
        assertEquals(16.sp, backToInboxStyle.fontSize)
        assertEquals(24.sp, backToInboxStyle.lineHeight)
        assertEquals(FontWeight.Normal, backToInboxStyle.fontWeight)
        text("New chat").assertIsDisplayed()
        desc("Filter")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Archived"))
        desc("Filter").performClick()
        node(hasText("Archived").and(isSelected())).assertIsDisplayed()
        text("Inbox").performClick()
        assertMissing(
            tag("chat_filter_heading_row"),
            tag("chat_filter_heading_icon"),
            tag("chat_filter_heading"),
            text("Back to Inbox"),
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun updateOverflowOpensTheSameFilterMenu() = compose.withKeyboardInput {
        render(
            updateState = { availableUpdate },
            namePresentation = WorkspaceNamePresentation(),
        )
        assertUpdateOverflowFilterMenu()
    }

    private fun assertUpdateOverflowFilterMenu() {
        val more = desc("More actions")
        more.focus(assertSuccess = false).assertIsFocused()
        more.performClick()
        tag("workspace_popup").assertWidthIsEqualTo(244.dp).assertHeightIsEqualTo(112.dp)
        assertTrue(text("Filter").bounds().top < text("Settings").bounds().top)
        text("New Project").assertDoesNotExist()
        text("Filter").performClick()
        assertProjectFilterMenu()
        text("New Project").performClick()
        desc("Project name").assertIsDisplayed()
        text("Cancel").performClick()
        more.assertIsFocused()
        more.performClick()
        text("Filter").performClick()
        text("Inbox").assertIsSelected()
        text("Mark all as read").assertIsNotEnabled()
        text("Muted").performClick()
        tag("chat_filter_heading").assertIsDisplayed().assert(hasText("Muted"))
        more.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Muted"))
        more.performClick()
        text("Filter").performClick()
        node(hasText("Muted").and(isSelected())).assertIsDisplayed()
        text("Inbox").performClick()
        tag("chat_filter_heading").assertDoesNotExist()
    }

    private fun assertProjectFilterMenu() {
        tag("workspace_popup").assertWidthIsEqualTo(244.dp).assertHeightIsEqualTo(326.dp)
        val project = text("New Project").bounds()
        val bulk = text("Mark all as read").assertIsNotEnabled().bounds()
        val inbox = text("Inbox").bounds()
        assertEquals(11.dp, inbox.top - bulk.bottom)
        val muted = text("Muted").bounds()
        assertEquals(11.dp, project.top - muted.bottom)
        val projectIcon =
            compose
                .onAllNodesWithTag("workspace_menu_leading_icon", useUnmergedTree = true)[5]
                .assertWidthIsEqualTo(24.dp)
                .assertHeightIsEqualTo(24.dp)
        val labelStart = text("New Project", useUnmergedTree = true).bounds().left
        for (label in listOf("Mark all as read", "Inbox", "Unread", "Archived", "Muted")) {
            assertEquals(labelStart, text(label, useUnmergedTree = true).bounds().left)
        }
        assertEquals(12.dp, labelStart - projectIcon.bounds().right)
    }

    @Test
    fun appearanceRejectKeepsLocalSelectionAndTheNextChoiceDismissesFeedback() {
        var fail = true
        render(failPreferenceSave = { fail })
        compose.openChatListSettings()
        selectAppearance("Dark")
        val notice = text(str(SettingsR.string.settings_appearance_sync_failed))
        assertDisplayed(notice, text("Dark"))
        compose.runOnIdle { fail = false }
        text("Display mode").performClick()
        node(isSelectable() and hasText("Dark")).assertIsSelected()
        node(isSelectable() and hasText("Light")).performSemanticsAction(SemanticsActions.OnClick)
        text("Light").assertIsDisplayed()
        notice.assertDoesNotExist()
    }

    @Test
    fun separatePreferenceRejectionsAreShownInOrder() {
        val preferences = render(failPreferenceSave = { true })
        compose.openChatListSettings()
        selectAppearance("Dark")
        val appearanceFailure = text(str(SettingsR.string.settings_appearance_sync_failed))
        val timezoneFailure = text(str(SettingsR.string.settings_timezone_save_failed))
        appearanceFailure.assertIsDisplayed()

        compose.runOnIdle { preferences.selectTimezone("Asia/Kathmandu") }

        appearanceFailure.assertIsDisplayed()
        timezoneFailure.assertDoesNotExist()
        advance(5_000)
        appearanceFailure.assertDoesNotExist()
        timezoneFailure.assertIsDisplayed()
        advance(5_000)
        timezoneFailure.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h900dp")
    fun openingTheModelPickerDoesNotRestartCatalogFeedbackTimeout() =
        withFixtureScope(SupervisorJob() + Dispatchers.Main.immediate) { scope ->
            ChatListApiFixture().use { api ->
                DefaultModelApiFixture(api)
                val failCatalog = AtomicBoolean(false)
                api.interceptCommandPath("/api/v2/models") {
                    if (failCatalog.get()) httpStatusResponse(400) else null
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
                waitExists(entry)
                compose.runOnIdle {
                    model.foreground(false)
                    failCatalog.set(true)
                    model.foreground(true)
                }
                val message = str(SettingsR.string.settings_model_catalog_refresh_failed)
                waitExists(hasText(message))
                val notice = text(message).assertIsDisplayed()
                compose.runWithManualClock {
                    advance(3_000)
                    node(entry).performClick()
                    advanceFrame()
                    compose.waitForIdle()
                    advance(450)
                    assertDisplayed(node(hasText("Okou") and isSelectable()), notice)

                    advance(2_100)
                    notice.assertDoesNotExist()
                }
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-notnight")
    fun manualAppearanceAndLiveSystemChangesRetainTheActiveDestination() {
        render()
        val light = compose.runOnIdle { background }
        compose.openChatListSettings()
        selectAppearance("Dark")
        text("Dark").assertIsDisplayed()
        compose.runOnIdle { assertNotEquals(light, background) }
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
        text("Follow system").assertIsDisplayed()
        compose.runOnIdle { assertNotEquals(light, background) }
        selectAppearance("Light")
        compose.runOnIdle { assertEquals(light, background) }
        selectAppearance("Follow system")
        compose.runOnIdle { assertNotEquals(light, background) }
    }

    private fun selectAppearance(mode: String, row: String = "Display mode") {
        text(row).performScrollTo().performClick()
        node(isSelectable() and hasText(mode))
            .performScrollTo()
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h900dp")
    fun expandedWindowShowsOneListAndAnUnselectedPaneUntilTheWindowShrinks() {
        render()
        assertExists(tag("chat_list"), tag("workspace_new_chat"))
        tag("conversation").assertDoesNotExist()
        compose.openChatListSettings()
        text("Follow system").assertExists()
        desc("Back").performClick()
        tag("workspace_new_chat").assertExists()
        compose.runOnIdle {
            deviceConfiguration.value =
                Configuration(compose.activity.resources.configuration).apply {
                    screenHeightDp = 479
                }
        }
        tag("workspace_new_chat").assertExists()
        setWindowSize(900, 479)
        tag("chat_list").assertExists()
        tag("workspace_new_chat").assertDoesNotExist()
        compose.runOnIdle { windowSize.value = null }
        tag("workspace_new_chat").assertExists()
    }

    private fun waitForSendBeforeResize() {
        // The editor accepts input while the draft journal is still loading.
        waitExists(hasContentDescription("Send") and isEnabled(), 5_000)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortNewChatEditorKeepsTheDraftAndSelectionWhenResized() {
        render()
        text("New chat").performClick()
        val input = tag("message_input").assertIsDisplayed().assertIsEnabled()
        val send = desc("Send")
        send.assertIsDisplayed().assertIsNotEnabled()
        val draft = (1..20).joinToString("\n") { "Draft line $it" }
        val selection = TextRange(12, 24)
        fun assertDraftAndSelection() {
            assertEquals(
                draft,
                input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
            )
            assertEquals(selection, input.selectionRange())
        }

        input.performTextReplacement(draft)
        input.focus(assertSuccess = false).assertIsFocused()
        input.performTextInputSelection(selection)
        // Six complete 24dp lines plus 6dp above and below fit under the 160dp cap.
        input.assertHeightIsEqualTo(156.dp)
        waitForSendBeforeResize()

        setWindowSize(400, 479)
        input.assertHeightIsEqualTo(48.dp).assertIsFocused()
        val compactLayout = input.textLayoutResult()
        assertEquals(1, compactLayout.lineCount)
        assertEquals(draft.length, compactLayout.getLineEnd(0))
        send
            .assertIsDisplayed()
            .assertIsEnabled()
            .assertHasClickAction()
            .assertWidthIsEqualTo(40.dp)
            .assertHeightIsEqualTo(40.dp)
        send.assertMinTouchTarget()
        assertEquals(draft, input.fetchSemanticsNode().config[SemanticsProperties.InputText].text)
        assertEquals(selection, input.selectionRange())

        setWindowSize(400, 480)
        // At the 144dp cap only five complete lines fit with the same padding.
        input.assertHeightIsEqualTo(132.dp).assertIsFocused()
        assertDraftAndSelection()

        setWindowSize(400, 520)
        input.assertHeightIsEqualTo(156.dp).assertIsFocused()
        assertDraftAndSelection()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortNewChatEditorFitsOneLineAtLargeFontScale() {
        val density = compose.activity.resources.displayMetrics.density
        setWindowSize(540, 320, beforeContent = true)
        render(fontScale = 2f)
        text("New chat").performClick()
        val input = tag("message_input").assertIsDisplayed()
        input.performTextReplacement("First line\nSecond line")

        val scaledLineHeight = with(Density(density, fontScale = 2f)) { 24.sp.toDp() }
        input.assertHeightIsEqualTo(scaledLineHeight + 16.dp)
        val layout = input.textLayoutResult()
        assertEquals(1, layout.lineCount)
        assertEquals("First line Second line".length, layout.getLineEnd(0))
        desc("Send").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h520dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun newChatKeepsSendReachableWhenTheAvailableHeightShrinks() {
        val density = compose.activity.resources.displayMetrics.density
        setWindowSize(400, 520, beforeContent = true)
        render(inputModeManager = WorkspaceKeyboardInputModeManager)
        text("New chat").performClick()
        val input = tag("message_input").assertIsEnabled()
        val draft = (1..20).joinToString("\n") { "Draft line $it" }
        input.performTextReplacement(draft)
        input.performClick().assertIsFocused()
        input.assertHeightIsEqualTo(156.dp)
        waitForSendBeforeResize()

        // Model the space lost to the IME while the editor stays focused.
        for (height in listOf(300.dp, 270.dp, 240.dp, 210.dp)) {
            compose.runOnIdle { contentHeight.value = height }
        }

        val bounds = input.bounds()
        val editorHeight = bounds.bottom - bounds.top
        assertTrue(editorHeight > 48.dp && editorHeight < 156.dp)
        val send = desc("Send").assertIsDisplayed().assertIsEnabled()
        send.assertHeightIsEqualTo(40.dp)
        val visible = send.fetchSemanticsNode().boundsInRoot
        assertEquals(40 * density, visible.height, 0.5f)
        send.assertMinTouchTarget(checkWidth = false)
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
    @Config(qualifiers = "b+zh+Hans-w280dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowLocalizedHubKeepsAllCategoryChipsReachableAtLargeFontScale() {
        render(fontScale = 2f)
        tag("workspace_search_entry").assertIsDisplayed().performClick()
        for (chipTag in
            listOf(
                "search_type_All",
                "search_type_Chats",
                "search_type_Messages",
                "search_type_Artifacts",
                "search_type_Workflows",
                "search_type_Connectors",
            )) {
            tag(chipTag).performScrollTo().assertIsDisplayed()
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
        text("Dunkel").assertIsDisplayed()
        text("Region").performScrollTo().assertIsDisplayed()
        text("Zeitzone").performScrollTo().assertIsDisplayed().assertIsEnabled()
        desc("Zurück").assertIsDisplayed().performClick()
        desc("Chats").assertIsDisplayed()
        advance(304)
        desc("Chats werden geladen…").assertIsDisplayed()
        initialListResponse.complete(Unit)

        waitGone(hasContentDescription("Chats werden geladen…"))
        desc("Filter").assertIsDisplayed().performClick()
        text("Archiviert").assertIsDisplayed().performClick()
        tag("chat_filter_heading").assertIsDisplayed().assert(hasText("Archiviert"))
        val backToInbox = "Zurück zum Posteingang"
        val labelLayout = text(backToInbox, useUnmergedTree = true).textLayoutResult()
        assertTrue(labelLayout.lineCount > 1)
        assertFalse(labelLayout.hasVisualOverflow)
        val action = text(backToInbox).assertIsDisplayed()
        val bounds = action.bounds()
        assertTrue(bounds.bottom - bounds.top >= 48.dp)
        action.performClick()
        tag("chat_filter_heading").assertDoesNotExist()
    }

    @Test
    fun switchingToTouchKeepsFindSelectionAndSkipsTheChatActionReturn() =
        compose.withKeyboardInput {
            var mode by mutableStateOf(InputMode.Keyboard)
            render(
                chatService = SingleChatTestService(),
                inputModeManager = testInputModeManager({ mode }),
            )
            waitExists(hasText("Personal chat"), 5_000)
            text("Personal chat").performClick()
            waitDesc("Chat actions", 5_000)
            val actions = desc("Chat actions")
            actions.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
            text("Find messages").performClick()
            val query = tag("conversation_find_query").assertIsFocused()
            query.performTextReplacement("meeting")
            query.performTextInputSelection(TextRange(1, 4))

            compose.runOnIdle { mode = InputMode.Touch }
            assertEquals(TextRange(1, 4), query.assertIsFocused().selectionRange())
            clickBack()
            actions.assertIsDisplayed().assertIsNotFocused()
            compose.runOnIdle { mode = InputMode.Keyboard }
            actions.assertIsNotFocused()
        }

    @Test
    fun unreadyWorkspaceConversationOmitsOpenBrowserMenuAction() {
        render(chatService = SingleChatTestService(), sessionStage = SessionStage.LoadingWorkspace)
        waitExists(hasText("Personal chat"), 5_000)
        text("Personal chat").performClick()
        waitDesc("Chat actions", 5_000)
        desc("Chat actions").performClick()
        waitExists(hasText("Find messages"), 5_000)
        text("Find messages").assertIsDisplayed()
        text("Open browser").assertDoesNotExist()
    }
}
