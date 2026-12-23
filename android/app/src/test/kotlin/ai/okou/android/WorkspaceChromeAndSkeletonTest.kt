package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogBody
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactCatalogState
import ai.okou.android.artifacts.ArtifactDetailPane
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPage
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.ArtifactRowPlaceholder
import ai.okou.android.artifacts.ChatArtifactResources
import ai.okou.android.artifacts.ConfirmedArtifactCatalog
import ai.okou.android.artifacts.ImageViewerToolbar
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ComposerWorkflowCatalog
import ai.okou.android.chat.ComposerWorkflowPickerContent
import ai.okou.android.chat.ConversationFind
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationProjectSubtitle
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
import ai.okou.android.connectors.ConnectorDirectorySkeleton
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.settings.EffectiveFeatureSwitches
import ai.okou.android.settings.FeatureSwitchContent
import ai.okou.android.settings.FeatureSwitchRolloutStage
import ai.okou.android.settings.FeatureSwitchService
import ai.okou.android.settings.FeatureSwitchSettings
import ai.okou.android.settings.FeatureSwitchState
import ai.okou.android.settings.FeatureSwitchToolbar
import ai.okou.android.settings.LabFeatureSwitch
import ai.okou.android.settings.LabFeatureSwitchCatalog
import ai.okou.android.settings.SettingsRead
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.ChatSearchState
import ai.okou.android.state.rememberChatSearchHost
import ai.okou.android.workflows.ComposerWorkflow
import ai.okou.android.workflows.ComposerWorkflowService
import ai.okou.android.workflows.WorkflowDirectorySkeleton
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
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.ceil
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
                    subtitle = { ConversationProjectSubtitle(project = "Project Alpha") },
                    modifier = Modifier.testTag("detail_top_bar"),
                    onBack = {},
                    horizontalInset = if (wideInset) 28.dp else 12.dp,
                    showDivider = showDivider,
                    actions = {
                        IconButton(onClick = {}, modifier = Modifier.testTag("action_one")) {
                            Icon(painterResource(UiR.drawable.okou_ic_search), "Action one")
                        }
                        IconButton(onClick = {}, modifier = Modifier.testTag("action_two")) {
                            Icon(painterResource(UiR.drawable.okou_ic_more_vert), "Action two")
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
        // The iOS inline navigation title: Headline, 17 sp.
        assertEquals(17.sp, title.textLayoutResult().layoutInput.style.fontSize)

        val backTouch = back.fetchSemanticsNode().touchBoundsInRoot
        assertEquals(12.dp, with(compose.density) { backTouch.left.toDp() })
        val firstActionTouch = actionOne.fetchSemanticsNode().touchBoundsInRoot
        val secondActionTouch = actionTwo.fetchSemanticsNode().touchBoundsInRoot
        assertEquals(
            4.dp,
            with(compose.density) { (secondActionTouch.left - firstActionTouch.right).toDp() },
        )

        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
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
    fun detailTopBarBackIconUsesOnSurfaceInDarkThemeWithoutOuterSurface() {
        compose.setContent {
            OkouTheme(dark = true) {
                WorkspaceDetailTopBar(
                    title = "Cloud Browser",
                    onBack = {},
                    backIcon = UiR.drawable.okou_ic_close,
                    backLabel = "Close",
                )
            }
        }

        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
        val pixels = compose.onNodeWithContentDescription("Close").captureToImage().toPixelMap()
        var hasOnSurfaceIconPixel = false
        var hasPureBlackPixel = false
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                val pixel = pixels[x, y]
                if (pixel == Color.Black) hasPureBlackPixel = true
                if (
                    abs(pixel.red - colors.onSurface.red) <= 0.05f &&
                        abs(pixel.green - colors.onSurface.green) <= 0.05f &&
                        abs(pixel.blue - colors.onSurface.blue) <= 0.05f
                ) {
                    hasOnSurfaceIconPixel = true
                }
            }
        }
        assertTrue(hasOnSurfaceIconPixel)
        assertFalse(hasPureBlackPixel)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h800dp")
    fun settingsPageWithSharedDetailTopBarDrawsSingleDividerInWideMode() {
        compose.setContent {
            OkouTheme(false) {
                Column(Modifier.fillMaxSize()) {
                    // The bar draws no divider by default; a page that asks for one gets one.
                    WorkspaceDetailTopBar(
                        title = "Settings",
                        modifier = Modifier.testTag("settings_top_bar"),
                        onBack = {},
                        showDivider = true,
                    )
                    SettingsPage(rememberScrollState()) {
                        Text("Account", Modifier.testTag("settings_body"))
                    }
                }
            }
        }

        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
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

        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)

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
                        WorkspaceFormPaneLayout(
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
    fun connectorDirectorySkeletonUsesZeroTopOffsetUnderCatalogHeader() {
        compose.setContent {
            OkouTheme(false) {
                Column(Modifier.fillMaxWidth()) {
                    Box(Modifier.fillMaxWidth().testTag("skeleton_with_header")) {
                        ConnectorDirectorySkeleton(recommended = true, hasCatalogHeader = true)
                    }
                    Box(Modifier.fillMaxWidth().testTag("skeleton_plain")) {
                        ConnectorDirectorySkeleton(recommended = false, hasCatalogHeader = false)
                    }
                }
            }
        }

        val withHeaderContainer =
            compose.onNodeWithTag("skeleton_with_header").getUnclippedBoundsInRoot()
        val withHeaderFirstRow =
            compose
                .onAllNodes(
                    hasTestTag("connector-directory-skeleton-row") and
                        hasAnyAncestor(hasTestTag("skeleton_with_header")),
                )
                .onFirst()
                .getUnclippedBoundsInRoot()
        assertEquals(0f, (withHeaderFirstRow.top - withHeaderContainer.top).value, 0.5f)
        compose.onNodeWithText("Recommended").assertDoesNotExist()

        val plainContainer = compose.onNodeWithTag("skeleton_plain").getUnclippedBoundsInRoot()
        val plainFirstRow =
            compose
                .onAllNodes(
                    hasTestTag("connector-directory-skeleton-row") and
                        hasAnyAncestor(hasTestTag("skeleton_plain")),
                )
                .onFirst()
                .getUnclippedBoundsInRoot()
        assertEquals(8f, (plainFirstRow.top - plainContainer.top).value, 0.5f)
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
        val alpha = ComposerWorkflow("alpha", "deploy-alpha", "Alpha workflow", null)
        val beta = ComposerWorkflow("beta", "deploy-beta", "Beta workflow", null)
        val unrelated = ComposerWorkflow("other", "aaa-triage", "Other workflow", null)
        val currentRows = AtomicReference(listOf(unrelated, alpha))
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val ime = ChromeTestImeController()
        try {
            val catalog =
                ComposerWorkflowCatalog(
                    service =
                        object : ComposerWorkflowService {
                            override suspend fun composerWorkflows(): List<ComposerWorkflow> =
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
            val gamma = ComposerWorkflow("gamma", "deploy-gamma", "Gamma workflow", null)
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
    fun selectedArtifactThumbnailInheritsOnSecondaryContainerTint() {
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
                Box(Modifier.fillMaxSize()) {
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

        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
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
        compose.withForwardedChatArtifactResources(
            wide = true,
            configureApi = { api, artifacts ->
                artifacts.install()
                api.interceptCommandPath("/api/artifacts/catalog") {
                    jsonResponse("""{"items":[],"nextCursor":null}""")
                }
            },
            extraContent = {
                ArtifactRowPlaceholder(
                    SegmentedRowPosition(0, 1),
                    chatResources = true,
                    hasSubtitle = false,
                )
            },
        ) {
            compose.waitUntilExactlyOneExists(
                hasText("Origin chat") and hasClickAction(),
                8_000,
            )
            val backTouch =
                compose.onNodeWithContentDescription("Back").fetchSemanticsNode().touchBoundsInRoot
            assertEquals(28.dp, with(compose.density) { backTouch.left.toDp() })

            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            val row = compose.onNode(hasText("Origin chat") and hasClickAction())
            val rowPixels = row.captureToImage().toPixelMap()
            // The row's leading tile is the iOS logo tile: the `state-hover` fill
            // (surfaceVariant) inside a hairline edge.
            val leadingBounds =
                colorBoundingBox(
                    rowPixels,
                    0 until minOf(with(compose.density) { 64.dp.roundToPx() }, rowPixels.width),
                    0 until rowPixels.height,
                    colors.surfaceVariant.toArgb(),
                )
            val placeholder = compose.onNodeWithTag("artifact_row_skeleton")
            val placeholderPixels = placeholder.captureToImage().toPixelMap()
            // The skeleton block shimmers (never to the full page colour), so find it as the run
            // of pixels unlike the card's fill across its middle row and down its middle column,
            // clear of the card's rounded corners; its text bars start past this leading area.
            val placeholderLeading =
                crossBoundingBox(
                    placeholderPixels,
                    0 until
                        minOf(
                            with(compose.density) { 64.dp.roundToPx() },
                            placeholderPixels.width,
                        ),
                    0 until placeholderPixels.height,
                    colors.surfaceContainerLow.toArgb(),
                )
            val tile = with(compose.density) { OkouControl.logoTile.roundToPx() }
            val edge = with(compose.density) { ceil(OkouSpace.hairline.toPx()).toInt() }
            assertEquals(tile, placeholderLeading.width)
            assertEquals(tile, placeholderLeading.height)
            // The tile's fill sits inside its hairline edge; the placeholder block has none.
            assertTrue(leadingBounds.width in tile - 2 * edge..tile)
            assertTrue(leadingBounds.height in tile - 2 * edge..tile)
            assertTrue(abs(placeholderLeading.left - leadingBounds.left) <= edge)
        }
    }

    @Test
    fun workflowDirectorySkeletonStartsAtZeroTopOffset() {
        compose.setContent {
            OkouTheme(false) {
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    Box(Modifier.testTag("workflow_skeleton_host")) { WorkflowDirectorySkeleton() }
                }
            }
        }

        val workflowPixels =
            compose.onNodeWithTag("workflow_skeleton_host").captureToImage().toPixelMap()
        val cardCenterX = workflowPixels.width / 2
        // The card's own white fill, right under its hairline edge.
        assertEquals(Color.White.toArgb(), workflowPixels[cardCenterX, 1].toArgb())
    }

    @Test
    fun compactPanelBackAndConversationOverflowDrawKeyboardFocusOutline() {
        compose.setContent {
            CompositionLocalProvider(
                LocalInputModeManager provides WorkspaceKeyboardInputModeManager,
            ) {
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

        val onSurfaceArgb =
            resolvePalette(OkouColorPalette.DEFAULT, dark = false).onSurface.toArgb()
        assertDrawsKeyboardFocusOutline(
            hostTag = "compact_bar_host",
            target = compose.onNodeWithContentDescription("Back"),
            targetArgb = onSurfaceArgb,
            message = "CompactPanelTopAppBar back button should draw a keyboard focus outline",
        )
        assertDrawsKeyboardFocusOutline(
            hostTag = "conversation_overflow_host",
            target =
                compose.onNodeWithContentDescription(
                    compose.activity.getString(R.string.chat_actions),
                ),
            targetArgb = onSurfaceArgb,
            message =
                "ConversationToolbarActions overflow button should draw a keyboard focus outline",
        )
        assertDrawsKeyboardFocusOutline(
            hostTag = "image_viewer_toolbar_host",
            target =
                compose.onNodeWithContentDescription(
                    compose.activity.getString(R.string.artifact_return_list),
                ),
            targetArgb = onSurfaceArgb,
            message = "ImageViewerButton should draw a keyboard focus outline",
        )
    }

    @Test
    fun featureSwitchControlsDrawKeyboardFocusOutline() {
        val catalog =
            LabFeatureSwitchCatalog(
                listOf(
                    LabFeatureSwitch(
                        key = "futureFeature",
                        enabled = false,
                        maintainer = "owner@example.test",
                        description = "A test feature",
                        rolloutStage = FeatureSwitchRolloutStage.BETA,
                    ),
                ),
            )
        ChatListApiFixture().use { api ->
            val scope = CoroutineScope(Dispatchers.Main)
            try {
                val model = FeatureSwitchSettings(scope, api.service, { true }, {}, {}, {})
                compose.setContent {
                    CompositionLocalProvider(
                        LocalInputModeManager provides WorkspaceKeyboardInputModeManager,
                    ) {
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

                val onSurfaceArgb =
                    resolvePalette(OkouColorPalette.DEFAULT, dark = false).onSurface.toArgb()
                assertDrawsKeyboardFocusOutline(
                    hostTag = "feature_toolbar_host",
                    target =
                        compose.onNodeWithContentDescription(
                            compose.activity.getString(UiR.string.chat_more_actions),
                        ),
                    targetArgb = onSurfaceArgb,
                    message =
                        "FeatureSwitchToolbar overflow button should draw a keyboard focus outline",
                )
                assertDrawsKeyboardFocusOutline(
                    hostTag = "feature_content_host",
                    target = compose.onNodeWithText("Maintainer: All maintainers"),
                    targetArgb = onSurfaceArgb,
                    message =
                        "FeatureSwitchContent FilterChip should draw a keyboard focus outline",
                )
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun featureSwitchToolbarRestoresKeyboardFocusAfterMenuAndResetDialogDismiss() {
        val catalog =
            LabFeatureSwitchCatalog(
                listOf(
                    LabFeatureSwitch(
                        key = "futureFeature",
                        enabled = false,
                        maintainer = "owner@example.test",
                        description = "A test feature",
                        rolloutStage = FeatureSwitchRolloutStage.BETA,
                    ),
                ),
            )
        val service =
            object : FeatureSwitchService {
                override suspend fun labFeatureSwitches() = catalog

                override suspend fun updateFeatureSwitches(switches: Map<String, Boolean>) =
                    EffectiveFeatureSwitches(emptyMap())

                override suspend fun resetFeatureSwitches() = Unit
            }
        val scope = CoroutineScope(Dispatchers.Main)
        try {
            val model = FeatureSwitchSettings(scope, service, { true }, {}, {}, {})
            val nextModel = FeatureSwitchSettings(scope, service, { true }, {}, {}, {})
            var activeModel by mutableStateOf(model)
            lateinit var focusManager: FocusManager
            compose.setContent {
                focusManager = LocalFocusManager.current
                CompositionLocalProvider(
                    LocalInputModeManager provides WorkspaceKeyboardInputModeManager,
                ) {
                    OkouTheme(false) {
                        FeatureSwitchToolbar(activeModel, workspace = "Personal", enabled = true)
                    }
                }
            }
            compose.runOnIdle { model.show() }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.state.value.catalog.value != null
            }

            val more =
                compose.onNodeWithContentDescription(
                    compose.activity.getString(UiR.string.chat_more_actions),
                )
            more.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            more.performClick()
            compose.onNodeWithText("Reset all").assertIsDisplayed().performKeyInput {
                pressKey(Key.Escape)
            }
            compose.waitForIdle()
            more.assertIsFocused()

            more.performClick()
            compose.onNodeWithText("Reset all").assertIsDisplayed().performClick()
            compose.onNodeWithText("Reset all feature switches?").assertIsDisplayed()
            compose.runOnIdle { focusManager.clearFocus(force = true) }
            more.assertIsNotFocused()
            compose.onNodeWithText("Cancel").performClick()
            compose.waitForIdle()
            more.assertIsFocused()

            more.performClick()
            compose.onNodeWithText("Reset all").assertIsDisplayed()
            compose.runOnIdle { activeModel = nextModel }
            compose.waitForIdle()
            compose.onNodeWithText("Reset all").assertDoesNotExist()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun everyStartupFallbackPaintsItsOwnGround() {
        compose.setContent {
            OkouTheme(false) {
                Column(Modifier.background(StartupFallbackBackdrop)) {
                    StartupFallbackArtifactDetailHost(
                        "image_startup_host",
                        "img-1",
                        ArtifactPreviewMode.Image,
                    )
                    StartupFallbackArtifactDetailHost(
                        "video_startup_host",
                        "vid-1",
                        ArtifactPreviewMode.Video,
                    )
                    StartupFallbackArtifactDetailHost(
                        "doc_startup_host",
                        "doc-1",
                        ArtifactPreviewMode.Standard,
                    )
                }
            }
        }

        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        assertNotEquals(colors.surface.toArgb(), StartupFallbackBackdrop.toArgb())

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
            colors.surface.toArgb(),
            docPixels[docPixels.width / 2, docPixels.height - 4].toArgb(),
        )
    }

    // A backdrop no palette role uses, so it shows wherever a page leaves its ground unpainted.
    private val StartupFallbackBackdrop = Color.Magenta

    @Composable
    private fun StartupFallbackArtifactDetailHost(
        tag: String,
        selectedId: String,
        openingMode: ArtifactPreviewMode,
    ) {
        Box(Modifier.fillMaxWidth().height(120.dp).testTag(tag)) {
            ArtifactDetailPane(
                model = null,
                page = remember { ArtifactPageState() },
                selectedId = selectedId,
                fromAllSearch = false,
                openingMode = openingMode,
                wide = false,
                saveLauncher = null,
                threads = emptyList(),
                onBack = {},
                onSource = {},
                startupRecovery = {},
            )
        }
    }

    private fun assertDrawsKeyboardFocusOutline(
        hostTag: String,
        target: SemanticsNodeInteraction,
        targetArgb: Int,
        message: String,
    ) {
        val host = compose.onNodeWithTag(hostTag)
        val unfocused = host.captureToImage().toPixelMap()
        target.performSemanticsAction(SemanticsActions.RequestFocus)
        target.assertIsFocused()
        val focused = host.captureToImage().toPixelMap()
        assertTrue(message, hasAddedColorPixels(unfocused, focused, targetArgb))
    }

    private fun hasAddedColorPixels(
        before: PixelMap,
        after: PixelMap,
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

    private fun crossBoundingBox(
        pixels: PixelMap,
        xs: IntRange,
        ys: IntRange,
        groundArgb: Int,
    ): PixelBox {
        val midY = (ys.first + ys.last) / 2
        val across = xs.filter { pixels[it, midY].toArgb() != groundArgb }
        assertTrue("Expected pixels unlike the ground across the middle", across.isNotEmpty())
        val midX = (across.first() + across.last()) / 2
        val down = ys.filter { pixels[midX, it].toArgb() != groundArgb }
        return PixelBox(
            across.first(),
            down.first(),
            across.last() - across.first() + 1,
            down.last() - down.first() + 1,
        )
    }

    private fun colorBoundingBox(
        pixels: PixelMap,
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
}

internal fun AndroidComposeTestRule<*, ComponentActivity>.withForwardedChatArtifactResources(
    wide: Boolean,
    configureApi: (ChatListApiFixture, ArtifactApiFixture) -> Unit,
    extraContent: (@Composable () -> Unit)? = null,
    verify: (ArtifactApiFixture) -> Unit,
) {
    ChatListApiFixture().use { api ->
        val artifacts = ArtifactApiFixture(api)
        configureApi(api, artifacts)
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
            val model = runOnUiThread {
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
            setContent {
                OkouTheme(false) {
                    val resources: @Composable () -> Unit = {
                        ChatArtifactResources(
                            model = model,
                            threadId = CHAT_PERSONAL,
                            wide = wide,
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
                    if (extraContent == null) {
                        resources()
                    } else {
                        Column(Modifier.fillMaxSize()) {
                            Box(Modifier.weight(1f).fillMaxWidth()) { resources() }
                            extraContent()
                        }
                    }
                }
            }
            verify(artifacts)
        } finally {
            runOnUiThread { store.clear() }
        }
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
