package ai.okou.android

import ai.okou.android.api.generated.ComposerWorkflows
import ai.okou.android.api.generated.ComposerWorkflowsItem
import ai.okou.android.api.generated.LabFeatureSwitches
import ai.okou.android.api.generated.LabFeatureSwitchesItemsItem
import ai.okou.android.api.generated.LabFeatureSwitchesItemsItemRolloutStage
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.artifacts.ArtifactCatalogBody
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactCatalogState
import ai.okou.android.artifacts.ArtifactDetailPane
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPage
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.ArtifactRowPlaceholder
import ai.okou.android.artifacts.ChatArtifactResources
import ai.okou.android.artifacts.ConfirmedArtifactCatalog
import ai.okou.android.artifacts.ImageViewerToolbar
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatModelSubtitle
import ai.okou.android.chat.ComposerWorkflowCatalog
import ai.okou.android.chat.ComposerWorkflowPickerContent
import ai.okou.android.chat.ComposerWorkflowService
import ai.okou.android.chat.ConversationFind
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationToolbarActions
import ai.okou.android.chat.ConversationUiState
import ai.okou.android.chat.HistoryCheckpoint
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.WorkspaceSearchScreen
import ai.okou.android.chat.projectHistory
import ai.okou.android.chat.rememberComposerSuggestionPickerState
import ai.okou.android.connectors.ConnectorDetails
import ai.okou.android.connectors.ConnectorSkeleton
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.settings.FeatureSwitchContent
import ai.okou.android.settings.FeatureSwitchSettings
import ai.okou.android.settings.FeatureSwitchState
import ai.okou.android.settings.FeatureSwitchToolbar
import ai.okou.android.settings.ProactiveSettingsPage
import ai.okou.android.settings.SettingsRead
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.ChatSearchState
import ai.okou.android.state.rememberChatSearchHost
import ai.okou.android.workflows.WorkflowDirectorySkeleton
import ai.okou.android.workflows.WorkflowPaneLayout
import android.os.Looper
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkspaceChromeAndSkeletonTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun detailTopBarAppliesStandardAndWideInsetsHeadingActionGapAndDivider() {
        var wideInset by mutableStateOf(false)
        var showDivider by mutableStateOf(true)
        compose.setContent {
            OkouTheme(false) {
                WorkspaceDetailTopBar(
                    title = "Release notes",
                    subtitle = { ChatModelSubtitle(model = null, project = "Project Alpha") },
                    modifier = Modifier.testTag("detail_top_bar"),
                    onBack = {},
                    horizontalInset = if (wideInset) 28.dp else 12.dp,
                    showDivider = showDivider,
                    actions = {
                        IconButton(onClick = {}, modifier = Modifier.testTag("action_one")) {
                            Icon(painterResource(R.drawable.ic_search), "Action one")
                        }
                        IconButton(onClick = {}, modifier = Modifier.testTag("action_two")) {
                            Icon(painterResource(R.drawable.ic_more_vert), "Action two")
                        }
                    },
                )
            }
        }

        val bar = compose.onNodeWithTag("detail_top_bar")
        val back = compose.onNodeWithContentDescription("Back")
        val title = compose.onNodeWithText("Release notes")
        val subtitle = compose.onNodeWithText("Project Alpha")
        val actionOne = compose.onNodeWithTag("action_one")
        val actionTwo = compose.onNodeWithTag("action_two")

        title.assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        subtitle.assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        assertEquals(22.sp, layouts.single().layoutInput.style.fontSize)

        val backTouch = back.fetchSemanticsNode().touchBoundsInRoot
        assertEquals(12.dp, with(compose.density) { backTouch.left.toDp() })
        val firstActionTouch = actionOne.fetchSemanticsNode().touchBoundsInRoot
        val secondActionTouch = actionTwo.fetchSemanticsNode().touchBoundsInRoot
        assertEquals(
            4.dp,
            with(compose.density) { (secondActionTouch.left - firstActionTouch.right).toDp() },
        )

        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        val dividerPixels = bar.captureToImage().toPixelMap()
        assertEquals(
            colors.outlineVariant.toArgb(),
            dividerPixels[dividerPixels.width / 2, dividerPixels.height - 1].toArgb(),
        )

        compose.runOnIdle {
            wideInset = true
            showDivider = false
        }
        val wideBackTouch = back.fetchSemanticsNode().touchBoundsInRoot
        assertEquals(28.dp, with(compose.density) { wideBackTouch.left.toDp() })
        val noDividerPixels = bar.captureToImage().toPixelMap()
        assertNotEquals(
            colors.outlineVariant.toArgb(),
            noDividerPixels[noDividerPixels.width / 2, noDividerPixels.height - 1].toArgb(),
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w840dp-h800dp")
    fun settingsPageWithSharedDetailTopBarDrawsSingleDividerInWideMode() {
        compose.setContent {
            OkouTheme(false) {
                Column(Modifier.fillMaxSize()) {
                    WorkspaceDetailTopBar(
                        title = "Settings",
                        modifier = Modifier.testTag("settings_top_bar"),
                        onBack = {},
                    )
                    SettingsPage(rememberScrollState()) {
                        Text("Account", Modifier.testTag("settings_body"))
                    }
                }
            }
        }

        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        val barBounds = compose.onNodeWithTag("settings_top_bar").getUnclippedBoundsInRoot()
        val pixels = compose.onRoot().captureToImage().toPixelMap()
        val sampleX = pixels.width / 2
        val barBottomY = with(compose.density) { barBounds.bottom.roundToPx() }
        val dividerRows =
            ((barBottomY - 3)..(barBottomY + 6)).count { y ->
                pixels[sampleX, y].toArgb() == colors.outlineVariant.toArgb()
            }
        assertEquals(1, dividerRows)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h800dp")
    fun twoPaneLayoutAllocatesExact320DpAnd344DpSplitWithOutlineVariantDivider() {
        var listWidth by mutableStateOf(320)
        compose.setContent {
            OkouTheme(false) {
                WorkspaceTwoPaneLayout(
                    listWidth = listWidth,
                    showList = true,
                    showDetail = true,
                    list = { Box(it.testTag("split_list")) },
                    detail = { Box(it.testTag("split_detail")) },
                )
            }
        }

        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)

        fun assertSplit(expectedWidth: Int) {
            val listBounds = compose.onNodeWithTag("split_list").getUnclippedBoundsInRoot()
            val detailBounds = compose.onNodeWithTag("split_detail").getUnclippedBoundsInRoot()
            assertEquals((expectedWidth - 1).dp, listBounds.right - listBounds.left)
            assertEquals(expectedWidth.dp, detailBounds.left)
            val pixels = compose.onRoot().captureToImage().toPixelMap()
            val dividerX = with(compose.density) { (expectedWidth - 1).dp.roundToPx() }
            assertEquals(
                colors.outlineVariant.toArgb(),
                pixels[dividerX, pixels.height / 2].toArgb(),
            )
        }

        assertSplit(320)
        compose.runOnIdle { listWidth = 344 }
        assertSplit(344)
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp")
    fun toolDetailsShareThe720DpContentCapAndArtifactCatalogFillsParent() {
        compose.setContent {
            OkouTheme(false) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        ConnectorDetails(
                            model = null,
                            state = ConnectorUiState(),
                            preview = null,
                            wide = false,
                            announcements = remember { PaneReadAnnouncements() },
                            startupRecovery = {
                                Box(Modifier.fillMaxWidth().height(40.dp).testTag("connector_cap"))
                            },
                        )
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        ArtifactCatalogBody(
                            model = null,
                            state = ArtifactCatalogState(),
                            refreshSnackbar = remember { SnackbarHostState() },
                            hasPendingInput = false,
                            fallbackFocus = remember { FocusRequester() },
                            filterFocus = remember { FocusRequester() },
                            query = ArtifactQuery(),
                            onFilter = {},
                            position = rememberLazyListState(),
                            selectedId = null,
                            returnFocus = remember { DirectoryReturnFocus() },
                            onSelect = { _, _ -> },
                            onClearQuery = {},
                            startupRecovery = {
                                Box(Modifier.fillMaxWidth().height(40.dp).testTag("artifact_cap"))
                            },
                        )
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        WorkflowPaneLayout(
                            feedback = {},
                            minimumBodyHeight = 48.dp,
                            body = { Box(Modifier.fillMaxWidth().testTag("workflow_cap")) },
                            controls = {
                                Box(
                                    Modifier.fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("workflow_actions"),
                                )
                            },
                        )
                    }
                }
            }
        }

        val columnLeft = (900.dp - 720.dp) / 2
        val connectorBounds = compose.onNodeWithTag("connector_cap").getUnclippedBoundsInRoot()
        assertEquals(720.dp - 40.dp, connectorBounds.right - connectorBounds.left)
        assertEquals(columnLeft + 20.dp, connectorBounds.left)

        val artifactBounds = compose.onNodeWithTag("artifact_cap").getUnclippedBoundsInRoot()
        assertEquals(900.dp - 32.dp, artifactBounds.right - artifactBounds.left)
        assertEquals(16.dp, artifactBounds.left)

        val workflowBounds = compose.onNodeWithTag("workflow_cap").getUnclippedBoundsInRoot()
        val actionBounds = compose.onNodeWithTag("workflow_actions").getUnclippedBoundsInRoot()
        assertEquals(720.dp, workflowBounds.right - workflowBounds.left)
        assertEquals(columnLeft, workflowBounds.left)
        assertEquals(workflowBounds.left, actionBounds.left)
        assertEquals(workflowBounds.right, actionBounds.right)
    }

    @Test
    fun workspaceSearchInputDisabledBlocksEditingAndCustomClearLabel() {
        val state = TextFieldState("Calendar")
        var cleared = false
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchInput(
                    state = state,
                    label = "Search connectors",
                    clearLabel = "Clear filter",
                    enabled = false,
                    onClear = { cleared = true },
                    modifier = Modifier.testTag("disabled_search"),
                )
            }
        }

        compose.onNodeWithTag("disabled_search").assertIsDisplayed().assertIsNotEnabled()
        val clear =
            compose
                .onNodeWithContentDescription("Clear filter")
                .assertIsDisplayed()
                .assertIsNotEnabled()
        clear.performClick()
        compose.runOnIdle {
            assertFalse(cleared)
            assertEquals("Calendar", state.text.toString())
        }
    }

    @Test
    fun composerWorkflowPickerRetainsQuerySnapshotThroughCompositionRangeChanges() {
        val alpha = ComposerWorkflowsItem("alpha", "deploy-alpha", "Alpha workflow", null)
        val beta = ComposerWorkflowsItem("beta", "deploy-beta", "Beta workflow", null)
        val unrelated = ComposerWorkflowsItem("other", "aaa-triage", "Other workflow", null)
        val currentRows = AtomicReference(listOf(unrelated, alpha))
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val ime = ChromeTestImeController()
        try {
            val catalog =
                ComposerWorkflowCatalog(
                    service =
                        object : ComposerWorkflowService {
                            override suspend fun composerWorkflows(): ComposerWorkflows =
                                currentRows.get()

                            override suspend fun recentComposerWorkflows(): List<String> =
                                emptyList()

                            override suspend fun recordComposerWorkflowUse(
                                ids: List<String>,
                            ): List<String> = ids
                        },
                    file = temporary.newFile(),
                    scope = scope,
                    authorized = { true },
                    report = { throw it },
                )
            var remountGeneration by mutableIntStateOf(0)
            compose.setContent {
                OkouTheme(false) {
                    InterceptPlatformTextInput(ime.interceptor) {
                        val pickerState = rememberComposerSuggestionPickerState()
                        key(remountGeneration) {
                            ComposerWorkflowPickerContent(
                                catalog = catalog,
                                pickerState = pickerState,
                                select = {},
                            )
                        }
                    }
                }
            }

            fun awaitCatalogIdle(condition: () -> Boolean = { true }) {
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    job.children.none { it.isActive } && condition()
                }
            }

            awaitCatalogIdle {
                compose.onAllNodes(hasText("/aaa-triage")).fetchSemanticsNodes().size == 1
            }
            compose
                .onNodeWithTag("composer-workflow-search")
                .performTouchInput { click() }
                .assertIsFocused()
            compose.waitUntil(5_000) { ime.connection != null }

            compose.runOnIdle { assertTrue(checkNotNull(ime.connection).commitText("deploy", 1)) }
            compose.waitUntilExactlyOneExists(hasText("/deploy-alpha"), 5_000)
            compose.onNodeWithText("/aaa-triage").assertDoesNotExist()

            compose.runOnIdle {
                assertTrue(checkNotNull(ime.connection).setComposingText("xyz", 1))
            }
            compose.waitForIdle()
            awaitCatalogIdle()
            compose.runOnIdle {
                currentRows.set(listOf(unrelated, beta))
                catalog.refresh()
            }
            awaitCatalogIdle { catalog.state.value.snapshot?.workflows == listOf(unrelated, beta) }
            compose.onNodeWithText("/deploy-alpha").assertIsDisplayed()
            compose.onNodeWithText("/deploy-beta").assertDoesNotExist()

            compose.runOnIdle { remountGeneration++ }
            awaitCatalogIdle {
                compose.onAllNodes(hasText("/deploy-beta")).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithText("/aaa-triage").assertDoesNotExist()

            compose
                .onNodeWithTag("composer-workflow-search")
                .performTouchInput { click() }
                .assertIsFocused()
            compose.waitUntil(5_000) { ime.connection != null }
            val remountedConnection = checkNotNull(ime.connection)
            val gamma = ComposerWorkflowsItem("gamma", "deploy-gamma", "Gamma workflow", null)
            compose.runOnIdle { assertTrue(remountedConnection.setComposingRegion(0, 6)) }
            awaitCatalogIdle()
            compose.runOnIdle {
                currentRows.set(listOf(unrelated, gamma))
                catalog.refresh()
            }
            awaitCatalogIdle {
                catalog.state.value.snapshot?.workflows == listOf(unrelated, gamma)
            }
            compose.onNodeWithText("/deploy-beta").assertIsDisplayed()
            compose.onNodeWithText("/deploy-gamma").assertDoesNotExist()
            compose.runOnIdle { assertTrue(remountedConnection.commitText("deploy-", 1)) }
            compose.waitUntilExactlyOneExists(hasText("/deploy-gamma"), 5_000)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun searchFocusLossCancelsUncommittedImeCompositionAcrossSearchSurfaces() {
        lateinit var search: ChatSearchState
        val findPrompt =
            HistoryEvent.decode(
                historyEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 36,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Hello"}]}}""",
                ),
            )
        val findReply = HistoryEvent.decode(historyEventWire())
        val findRows = listOf(findPrompt, findReply)
        val findVisit =
            ConversationFindVisit(
                projectHistory(
                    HistoryCheckpoint(
                        findReply.threadId,
                        findRows,
                        HistoryCursor(findReply.id, findReply.seqId),
                    ),
                ),
                findRows,
                artifactCards = false,
                restoreActionsFocus = false,
                initialFocusOnEntry = false,
            )
        val ime = ChromeTestImeController()
        var showFind by mutableStateOf(false)
        lateinit var focusManager: FocusManager
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            focusManager = LocalFocusManager.current
            OkouTheme(false) {
                InterceptPlatformTextInput(ime.interceptor) {
                    if (!showFind) {
                        search = rememberChatSearchHost().visit
                        WorkspaceSearchScreen(
                            state = ChatListUiState(confirmedAt = 1),
                            search = search,
                            focusOnEntry = false,
                            onFocused = {},
                            onClose = {},
                            onOpen = {},
                        )
                    } else if (findVisit.target == null) {
                        ConversationFind(findVisit) {}
                    }
                }
            }
        }

        val workspaceField = compose.onNodeWithTag("chat_search_query")
        workspaceField.performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).commitText("Release", 1)) }
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).setComposingText("bu", 1)) }
        compose.waitForIdle()
        compose.onNodeWithText("Chats").performClick()
        compose.runOnIdle {
            assertEquals("Release", search.keyword)
            assertEquals("Release", search.input.text.toString())
            assertEquals("Release", search.savedQuery().text)
        }

        compose.onNodeWithTag("search_type_Connectors").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Clear search").performClick()
        workspaceField.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).commitText("Calendar", 1)) }
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).setComposingText(" ri", 1)) }
        compose.waitForIdle()
        compose.runOnIdle { focusManager.clearFocus() }
        workspaceField.assertTextEquals("Calendar")

        compose.onNodeWithTag("search_type_Artifacts").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Clear search").performClick()
        workspaceField.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).commitText("Launch", 1)) }
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).setComposingText("bu", 1)) }
        compose.waitForIdle()
        restoration.emulateSavedInstanceStateRestore()
        workspaceField.assertTextEquals("Launch")

        workspaceField.performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).setComposingText("bu", 1)) }
        compose.waitForIdle()
        compose.runOnIdle { focusManager.clearFocus() }
        workspaceField.assertTextEquals("Launch")

        compose.runOnIdle { showFind = true }
        compose.waitUntilExactlyOneExists(hasText("Hello") and hasClickAction(), 5_000)
        val findField = compose.onNodeWithTag("conversation_find_query")
        findField.performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).setComposingText("Native", 1)) }
        compose.waitForIdle()
        compose.onNode(hasText("Hello") and hasClickAction()).performClick()
        compose.runOnIdle {
            assertEquals(findPrompt.id, findVisit.target?.id)
            assertEquals("", findVisit.keyword)
            assertEquals("", findVisit.input.text.toString())
            assertEquals("", findVisit.savedQuery().text)
        }
        compose.runOnIdle { findVisit.returnToResults(InputMode.Touch) }
        compose.waitUntilExactlyOneExists(hasText("Hello") and hasClickAction(), 5_000)
        compose.runOnIdle {
            assertEquals("", findVisit.keyword)
            assertEquals("", findVisit.input.text.toString())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w840dp-h800dp")
    fun connectorSkeletonsAlignWithLoadedRowAndDetailHeaderGeometry() {
        compose.setContent {
            OkouTheme(false) {
                Column(Modifier.fillMaxSize()) {
                    ConnectorSkeleton(
                        label = "Loading accounts",
                        rows = 2,
                        visible = true,
                    )
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        ConnectorDetails(
                            model = null,
                            state = ConnectorUiState(),
                            preview = null,
                            wide = true,
                            announcements = remember { PaneReadAnnouncements() },
                        )
                    }
                }
            }
        }

        compose.mainClock.advanceTimeBy(300)
        val listSkeleton = compose.onNodeWithContentDescription("Loading accounts")
        val listBounds = listSkeleton.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(listBounds.bottom - listBounds.top >= 144.dp)

        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        val skeletonArgb = colors.surfaceContainerHigh.toArgb()
        val listPixels = listSkeleton.captureToImage().toPixelMap()
        val leadingCenterX = with(compose.density) { (16.dp + 20.dp).roundToPx() }
        val leadingCenterY = with(compose.density) { 36.dp.roundToPx() }
        assertEquals(skeletonArgb, listPixels[leadingCenterX, leadingCenterY].toArgb())
        val barX = with(compose.density) { (16.dp + 40.dp + 12.dp + 20.dp).roundToPx() }
        val firstRowHeight = with(compose.density) { 72.dp.roundToPx() }
        val barRuns =
            contiguousColorRunHeights(listPixels, barX, 0 until firstRowHeight, skeletonArgb)
        assertEquals(
            listOf(14, 14),
            barRuns.map { with(compose.density) { it.toDp().value.toInt() } },
        )

        val detailSkeleton = compose.onNodeWithContentDescription("Loading connectors…")
        detailSkeleton.assertIsDisplayed()
        val detailPixels = detailSkeleton.captureToImage().toPixelMap()
        val iconCenterX = with(compose.density) { 24.dp.roundToPx() }
        val iconCenterY = with(compose.density) { 24.dp.roundToPx() }
        assertEquals(skeletonArgb, detailPixels[iconCenterX, iconCenterY].toArgb())
        val gapX = with(compose.density) { 54.dp.roundToPx() }
        assertNotEquals(skeletonArgb, detailPixels[gapX, iconCenterY].toArgb())
        val titleBarX = with(compose.density) { 76.dp.roundToPx() }
        val titleRuns =
            contiguousColorRunHeights(
                detailPixels,
                titleBarX,
                0 until detailPixels.height,
                skeletonArgb,
            )
        assertEquals(
            listOf(24, 14),
            titleRuns.map { with(compose.density) { it.toDp().value.toInt() } },
        )
    }

    @Test
    fun proactivePlaceholderAndSelectedArtifactThumbnailMatchSpecTokens() {
        val selectedItem =
            ArtifactItem(
                id = "artifact-1",
                title = "Architecture notes",
                kind = ArtifactKind.File,
                createdAt = System.currentTimeMillis(),
                thumbnail = null,
            )
        val catalogState =
            ArtifactCatalogState(
                catalog =
                    ConfirmedArtifactCatalog(
                        ArtifactPage(listOf(selectedItem), nextCursor = null),
                        confirmedAt = 1L,
                    ),
            )
        var isSelected by mutableStateOf(false)
        compose.setContent {
            OkouTheme(false) {
                Column(Modifier.fillMaxSize()) {
                    ProactiveSettingsPage(
                        workspace = "Workspace A",
                        model = null,
                        preferences = null,
                    )
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        ArtifactCatalogBody(
                            model = null,
                            state = catalogState,
                            refreshSnackbar = remember { SnackbarHostState() },
                            hasPendingInput = false,
                            fallbackFocus = remember { FocusRequester() },
                            filterFocus = remember { FocusRequester() },
                            query = ArtifactQuery(),
                            onFilter = {},
                            position = rememberLazyListState(),
                            selectedId = selectedItem.id.takeIf { isSelected },
                            returnFocus = remember { DirectoryReturnFocus() },
                            onSelect = { _, _ -> },
                            onClearQuery = {},
                        )
                    }
                }
            }
        }

        compose.mainClock.advanceTimeBy(300)
        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        val skeletonArgb = colors.surfaceContainerHigh.toArgb()

        val placeholders = compose.onAllNodes(hasContentDescription("Loading proactive services"))
        val placeholderBounds = placeholders[0].assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(placeholderBounds.bottom - placeholderBounds.top >= 72.dp)
        val placeholderPixels = placeholders[0].captureToImage().toPixelMap()
        val barX = with(compose.density) { (16.dp + 20.dp + 12.dp + 24.dp).roundToPx() }
        val placeholderRuns =
            contiguousColorRunHeights(
                placeholderPixels,
                barX,
                0 until placeholderPixels.height,
                skeletonArgb,
            )
        assertEquals(
            listOf(14, 14),
            placeholderRuns.map { with(compose.density) { it.toDp().value.toInt() } },
        )

        val row = compose.onNodeWithTag("artifact_row").assertIsDisplayed()
        val iconRegionEnd = with(compose.density) { 64.dp.roundToPx() }
        fun iconHasColor(targetArgb: Int): Boolean {
            val rowPixels = row.captureToImage().toPixelMap()
            for (x in 0 until minOf(iconRegionEnd, rowPixels.width)) {
                for (y in 0 until rowPixels.height) {
                    if (rowPixels[x, y].toArgb() == targetArgb) return true
                }
            }
            return false
        }
        assertTrue(
            "Unselected artifact icon should inherit default row content color",
            iconHasColor(colors.onSurfaceVariant.toArgb()) ||
                iconHasColor(colors.onSurface.toArgb()),
        )
        compose.runOnIdle { isSelected = true }
        assertTrue(
            "Selected artifact icon should inherit onSecondaryContainer",
            iconHasColor(colors.onSecondaryContainer.toArgb()),
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w840dp-h800dp")
    fun chatResourceRowLeadingContainerMatchesPlaceholderAndWideToolbarUses28DpInset() {
        ChatListApiFixture().use { api ->
            val artifacts = ArtifactApiFixture(api)
            artifacts.install()
            val respond = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifacts/catalog" -> jsonResponse("""{"items":[],"nextCursor":null}""")
                    else -> respond(request)
                }
            }
            val originRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
            val forwardedPart =
                """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Origin chat","runId":"$originRun"}"""
            val launch =
                HistoryEvent.decode(
                    historyEventWire(
                        id = HISTORY_RUN,
                        seq = 1,
                        type = "input.prompt",
                        payload = """{"userMessage":{"version":1,"parts":[$forwardedPart]}}""",
                    ),
                )
            val transcript =
                projectHistory(
                    HistoryCheckpoint(
                        CHAT_PERSONAL,
                        listOf(launch),
                        HistoryCursor(launch.id, launch.seqId),
                    ),
                )
            val store = ViewModelStore()
            try {
                val model = compose.runOnIdle {
                    ViewModelProvider.create(
                            store,
                            viewModelFactory {
                                initializer {
                                    ArtifactCatalogModel(api.service.artifacts) {
                                        throw AssertionError(it)
                                    }
                                }
                            },
                        )[ArtifactCatalogModel::class]
                }
                compose.setContent {
                    OkouTheme(false) {
                        Column(Modifier.fillMaxSize()) {
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                ChatArtifactResources(
                                    model = model,
                                    threadId = CHAT_PERSONAL,
                                    wide = true,
                                    onClose = {},
                                    history =
                                        ConversationUiState(
                                            transcript = transcript,
                                            phase = HistoryPhase.Ready,
                                        ),
                                    resourceFocusKey = null,
                                    availableRelatedChats = mapOf(CHAT_IN_PROJECT to "Origin chat"),
                                    threads = emptyList(),
                                    onSource = {},
                                    onResourceFocusTaken = {},
                                    onOpenLink = { _, _ -> },
                                    onOpenWorkflow = null,
                                )
                            }
                            ArtifactRowPlaceholder(
                                SegmentedRowPosition(0, 1),
                                chatResources = true,
                                hasSubtitle = false,
                            )
                        }
                    }
                }

                compose.waitUntilExactlyOneExists(
                    hasText("Origin chat") and hasClickAction(),
                    8_000,
                )
                val backTouch =
                    compose
                        .onNodeWithContentDescription("Back")
                        .fetchSemanticsNode()
                        .touchBoundsInRoot
                assertEquals(28.dp, with(compose.density) { backTouch.left.toDp() })

                val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
                val row = compose.onNode(hasText("Origin chat") and hasClickAction())
                val rowPixels = row.captureToImage().toPixelMap()
                val leadingBounds =
                    colorBoundingBox(
                        rowPixels,
                        0 until minOf(with(compose.density) { 64.dp.roundToPx() }, rowPixels.width),
                        0 until rowPixels.height,
                        colors.surfaceVariant.toArgb(),
                    )
                val placeholder = compose.onNodeWithTag("artifact_row_skeleton")
                val placeholderPixels = placeholder.captureToImage().toPixelMap()
                val placeholderLeading =
                    colorBoundingBox(
                        placeholderPixels,
                        0 until
                            minOf(
                                with(compose.density) { 64.dp.roundToPx() },
                                placeholderPixels.width,
                            ),
                        0 until placeholderPixels.height,
                        colors.surfaceContainerHigh.toArgb(),
                    )
                assertEquals(40, with(compose.density) { leadingBounds.width.toDp().value.toInt() })
                assertEquals(
                    40,
                    with(compose.density) { leadingBounds.height.toDp().value.toInt() },
                )
                assertEquals(placeholderLeading.left, leadingBounds.left)
                assertEquals(placeholderLeading.width, leadingBounds.width)
                assertEquals(placeholderLeading.height, leadingBounds.height)
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun workflowDirectorySkeletonStartsAtZeroTopOffsetAndUsesSharedSkeletonTokens() {
        compose.setContent {
            OkouTheme(false) {
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    Box(Modifier.testTag("workflow_skeleton_host")) { WorkflowDirectorySkeleton() }
                    WorkspaceToolDirectoryRowSkeleton(
                        Modifier.testTag("shared_row_skeleton"),
                        segmented = SegmentedRowPosition(0, 1),
                    ) {
                        Text("Row")
                    }
                    Box(Modifier.fillMaxWidth().height(120.dp)) {
                        WorkspaceDetailEmptyPlaceholder(R.string.artifact_select_prompt)
                    }
                }
            }
        }

        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        val workflowPixels =
            compose.onNodeWithTag("workflow_skeleton_host").captureToImage().toPixelMap()
        val cardCenterX = workflowPixels.width / 2
        assertEquals(
            colors.surfaceContainerLow.toArgb(),
            workflowPixels[cardCenterX, 1].toArgb(),
        )

        val sharedRow = compose.onNodeWithTag("shared_row_skeleton").assertIsDisplayed()
        val rowPixels = sharedRow.captureToImage().toPixelMap()
        val leadingBox =
            colorBoundingBox(
                rowPixels,
                0 until minOf(with(compose.density) { 64.dp.roundToPx() }, rowPixels.width),
                0 until rowPixels.height,
                colors.surfaceContainerHigh.toArgb(),
            )
        assertEquals(40, with(compose.density) { leadingBox.width.toDp().value.toInt() })
        assertEquals(40, with(compose.density) { leadingBox.height.toDp().value.toInt() })

        compose
            .onNodeWithText(compose.activity.getString(R.string.artifact_select_prompt))
            .assertIsDisplayed()
    }

    @Test
    fun compactPanelBackAndConversationOverflowDrawKeyboardFocusOutline() {
        val keyboard =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
            }
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboard) {
                OkouTheme(false) {
                    Column(Modifier.background(MaterialTheme.colorScheme.background)) {
                        Box(Modifier.testTag("compact_bar_host")) {
                            CompactPanelTopAppBar("Settings", back = {})
                        }
                        Box(Modifier.testTag("conversation_overflow_host")) {
                            ConversationToolbarActions(
                                listState = remember { mutableStateOf(ChatListUiState()) },
                                thread = null,
                                onRowAction = { _, _ -> },
                                onMove = {},
                                onRename = { _, _ -> },
                                renameFocus = null,
                                onRenameFocusFinished = {},
                                onFind = {},
                            )
                        }
                        Box(Modifier.testTag("image_viewer_toolbar_host")) {
                            ImageViewerToolbar(
                                backLabel = R.string.artifact_return_list,
                                onBack = {},
                                wide = false,
                                expanded = false,
                                onExpand = null,
                                saveEnabled = false,
                                onSave = null,
                                onShare = null,
                                onSource = null,
                                links = null,
                            )
                        }
                    }
                }
            }
        }

        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        val barHost = compose.onNodeWithTag("compact_bar_host")
        val barUnfocused = barHost.captureToImage().toPixelMap()
        val back = compose.onNodeWithContentDescription("Back")
        back.performSemanticsAction(SemanticsActions.RequestFocus)
        back.assertIsFocused()
        val barFocused = barHost.captureToImage().toPixelMap()
        assertTrue(
            "CompactPanelTopAppBar back button should draw a keyboard focus outline",
            hasAddedColorPixels(barUnfocused, barFocused, colors.onSurface.toArgb()),
        )

        val overflowHost = compose.onNodeWithTag("conversation_overflow_host")
        val overflowUnfocused = overflowHost.captureToImage().toPixelMap()
        val overflow =
            compose.onNodeWithContentDescription(compose.activity.getString(R.string.chat_actions))
        overflow.performSemanticsAction(SemanticsActions.RequestFocus)
        overflow.assertIsFocused()
        val overflowFocused = overflowHost.captureToImage().toPixelMap()
        assertTrue(
            "ConversationToolbarActions overflow button should draw a keyboard focus outline",
            hasAddedColorPixels(overflowUnfocused, overflowFocused, colors.onSurface.toArgb()),
        )

        val viewerHost = compose.onNodeWithTag("image_viewer_toolbar_host")
        val viewerUnfocused = viewerHost.captureToImage().toPixelMap()
        val viewerBack =
            compose.onNodeWithContentDescription(
                compose.activity.getString(R.string.artifact_return_list),
            )
        viewerBack.performSemanticsAction(SemanticsActions.RequestFocus)
        viewerBack.assertIsFocused()
        val viewerFocused = viewerHost.captureToImage().toPixelMap()
        assertTrue(
            "ImageViewerButton should draw a keyboard focus outline",
            hasAddedColorPixels(viewerUnfocused, viewerFocused, colors.onSurface.toArgb()),
        )
    }

    @Test
    fun featureSwitchControlsDrawKeyboardFocusOutline() {
        val keyboard =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
            }
        val catalog =
            LabFeatureSwitches(
                listOf(
                    LabFeatureSwitchesItemsItem(
                        key = "futureFeature",
                        enabled = false,
                        maintainer = "owner@example.test",
                        description = "A test feature",
                        rolloutStage = LabFeatureSwitchesItemsItemRolloutStage.BETA,
                    ),
                ),
            )
        ChatListApiFixture().use { api ->
            val scope = CoroutineScope(Dispatchers.Main)
            try {
                val model = FeatureSwitchSettings(scope, api.service, { true }, {}, {}, {})
                compose.setContent {
                    CompositionLocalProvider(LocalInputModeManager provides keyboard) {
                        OkouTheme(false) {
                            Column(Modifier.background(MaterialTheme.colorScheme.background)) {
                                Box(Modifier.testTag("feature_toolbar_host")) {
                                    FeatureSwitchToolbar(
                                        model,
                                        workspace = "Personal",
                                        enabled = true,
                                    )
                                }
                                Column(Modifier.testTag("feature_content_host")) {
                                    FeatureSwitchContent(
                                        state = FeatureSwitchState(SettingsRead(catalog)),
                                        actionsEnabled = true,
                                        viewportHeight = 400.dp,
                                        toggle = { _, _ -> },
                                    )
                                }
                            }
                        }
                    }
                }

                val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
                val toolbarHost = compose.onNodeWithTag("feature_toolbar_host")
                val toolbarUnfocused = toolbarHost.captureToImage().toPixelMap()
                val more =
                    compose.onNodeWithContentDescription(
                        compose.activity.getString(R.string.chat_more_actions),
                    )
                more.performSemanticsAction(SemanticsActions.RequestFocus)
                more.assertIsFocused()
                val toolbarFocused = toolbarHost.captureToImage().toPixelMap()
                assertTrue(
                    "FeatureSwitchToolbar overflow button should draw a keyboard focus outline",
                    hasAddedColorPixels(
                        toolbarUnfocused,
                        toolbarFocused,
                        colors.onSurface.toArgb(),
                    ),
                )

                val contentHost = compose.onNodeWithTag("feature_content_host")
                val chipUnfocused = contentHost.captureToImage().toPixelMap()
                val chip = compose.onNodeWithText("Maintainer: All maintainers")
                chip.performSemanticsAction(SemanticsActions.RequestFocus)
                chip.assertIsFocused()
                val chipFocused = contentHost.captureToImage().toPixelMap()
                assertTrue(
                    "FeatureSwitchContent FilterChip should draw a keyboard focus outline",
                    hasAddedColorPixels(chipUnfocused, chipFocused, colors.onSurface.toArgb()),
                )
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun fullScreenMediaStartupFallbackUsesSurfaceAndNonMediaStaysTransparent() {
        compose.setContent {
            OkouTheme(false) {
                Column(Modifier.background(MaterialTheme.colorScheme.surfaceContainerLow)) {
                    Box(Modifier.fillMaxWidth().height(120.dp).testTag("image_startup_host")) {
                        ArtifactDetailPane(
                            model = null,
                            state = ArtifactCatalogState(),
                            page = remember { ArtifactPageState() },
                            selectedId = "img-1",
                            fromAllSearch = false,
                            openingIsImage = true,
                            openingIsVideo = false,
                            wide = false,
                            saveLauncher = null,
                            threads = emptyList(),
                            onBack = {},
                            onSource = {},
                            startupRecovery = {},
                        )
                    }
                    Box(Modifier.fillMaxWidth().height(120.dp).testTag("video_startup_host")) {
                        ArtifactDetailPane(
                            model = null,
                            state = ArtifactCatalogState(),
                            page = remember { ArtifactPageState() },
                            selectedId = "vid-1",
                            fromAllSearch = false,
                            openingIsImage = false,
                            openingIsVideo = true,
                            wide = false,
                            saveLauncher = null,
                            threads = emptyList(),
                            onBack = {},
                            onSource = {},
                            startupRecovery = {},
                        )
                    }
                    Box(Modifier.fillMaxWidth().height(120.dp).testTag("doc_startup_host")) {
                        ArtifactDetailPane(
                            model = null,
                            state = ArtifactCatalogState(),
                            page = remember { ArtifactPageState() },
                            selectedId = "doc-1",
                            fromAllSearch = false,
                            openingIsImage = false,
                            openingIsVideo = false,
                            wide = false,
                            saveLauncher = null,
                            threads = emptyList(),
                            onBack = {},
                            onSource = {},
                            startupRecovery = {},
                        )
                    }
                }
            }
        }

        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        assertNotEquals(colors.surface.toArgb(), colors.surfaceContainerLow.toArgb())

        val imagePixels = compose.onNodeWithTag("image_startup_host").captureToImage().toPixelMap()
        assertEquals(
            colors.surface.toArgb(),
            imagePixels[imagePixels.width - 4, 4].toArgb(),
        )
        assertEquals(
            colors.surface.toArgb(),
            imagePixels[imagePixels.width / 2, imagePixels.height - 4].toArgb(),
        )

        val videoPixels = compose.onNodeWithTag("video_startup_host").captureToImage().toPixelMap()
        assertEquals(
            colors.surface.toArgb(),
            videoPixels[videoPixels.width / 2, videoPixels.height - 4].toArgb(),
        )

        val docPixels = compose.onNodeWithTag("doc_startup_host").captureToImage().toPixelMap()
        assertEquals(
            colors.surfaceContainerLow.toArgb(),
            docPixels[docPixels.width / 2, docPixels.height - 4].toArgb(),
        )
    }

    private fun hasAddedColorPixels(
        before: androidx.compose.ui.graphics.PixelMap,
        after: androidx.compose.ui.graphics.PixelMap,
        targetArgb: Int,
    ): Boolean {
        for (x in 0 until minOf(before.width, after.width)) {
            for (y in 0 until minOf(before.height, after.height)) {
                if (after[x, y].toArgb() == targetArgb && before[x, y].toArgb() != targetArgb) {
                    return true
                }
            }
        }
        return false
    }

    private data class PixelBox(val left: Int, val top: Int, val width: Int, val height: Int)

    private fun colorBoundingBox(
        pixels: androidx.compose.ui.graphics.PixelMap,
        xs: IntRange,
        ys: IntRange,
        targetArgb: Int,
    ): PixelBox {
        var minX = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var minY = Int.MAX_VALUE
        var maxY = Int.MIN_VALUE
        for (x in xs) {
            for (y in ys) {
                if (pixels[x, y].toArgb() == targetArgb) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        assertTrue("Expected pixels matching target color", maxX >= minX && maxY >= minY)
        return PixelBox(minX, minY, maxX - minX + 1, maxY - minY + 1)
    }

    private fun contiguousColorRunHeights(
        pixels: androidx.compose.ui.graphics.PixelMap,
        x: Int,
        ys: IntRange,
        targetArgb: Int,
    ): List<Int> {
        val runs = mutableListOf<Int>()
        var current = 0
        for (y in ys) {
            if (pixels[x, y].toArgb() == targetArgb) {
                current++
            } else if (current > 0) {
                runs += current
                current = 0
            }
        }
        if (current > 0) runs += current
        return runs
    }
}

private class ChromeTestImeController {
    @Volatile
    var connection: InputConnection? = null
        private set

    val interceptor = PlatformTextInputInterceptor { request, _ ->
        connection = request.createInputConnection(EditorInfo())
        try {
            awaitCancellation()
        } finally {
            connection = null
        }
    }
}
