package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.artifacts.ArtifactPreviewMode as PreviewMode
import ai.okou.android.chat.*
import ai.okou.android.chat.ComposerWorkflowCatalogSnapshot as CatalogSnapshot
import ai.okou.android.connectors.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.*
import ai.okou.android.settings.*
import ai.okou.android.state.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspaceChromeAndSkeletonTest : ActivityFileFixture() {
    @Composable
    private fun TestCatalog(
        state: ArtifactCatalogState = ArtifactCatalogState(),
        selectedId: String? = null,
        startupRecovery: (@Composable () -> Unit)? = null,
    ) =
        ArtifactCatalogBody(
            model = null,
            state = state,
            refreshSnackbar = remember { SnackbarHostState() },
            hasPendingInput = false,
            fallbackFocus = remember { FocusRequester() },
            filterFocus = remember { FocusRequester() },
            query = ArtifactQuery(),
            onFilter = {},
            position = rememberLazyListState(),
            selectedId = selectedId,
            returnFocus = remember { DirectoryReturnFocus() },
            onSelect = { _, _ -> },
            onClearQuery = {},
            startupRecovery = startupRecovery,
        )

    @Test
    fun detailTopBarBackIconUsesOnSurfaceInDarkThemeWithoutOuterSurface() {
        compose.setOkouContent(dark = true) {
            WorkspaceDetailTopBar(
                title = "Cloud Browser",
                onBack = {},
                backIcon = UiR.drawable.okou_ic_close,
                backLabel = "Close",
            )
        }
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
        val pixels = desc("Close").pixels()
        var hasOnSurfaceIconPixel = false
        var hasPureBlackPixel = false
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                val pixel = pixels[x, y]
                if (pixel == Color.Black) hasPureBlackPixel = true
                if (isColorClose(pixel, colors.onSurface, tolerance = 0.05f))
                    hasOnSurfaceIconPixel = true
            }
        }
        assertTrue(hasOnSurfaceIconPixel)
        assertFalse(hasPureBlackPixel)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h800dp")
    fun settingsPageWithSharedDetailTopBarDrawsSingleDividerInWideMode() {
        compose.setOkouContent {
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
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val barBounds = tag("settings_top_bar").bounds()
        val pixels = compose.onRoot().pixels()
        val sampleX = pixels.width / 2
        val barBottomY = with(compose.density) { barBounds.bottom.roundToPx() }
        val dividerRows =
            ((barBottomY - 3)..(barBottomY + 6)).count { y ->
                pixels[sampleX, y].toArgb() == colors.outlineVariant.toArgb()
            }
        assertEquals(1, dividerRows)
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp")
    fun toolDetailsShareThe720DpContentCapAndArtifactCatalogFillsParent() {
        compose.setOkouContent {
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
                    TestCatalog {
                        Box(Modifier.fillMaxWidth().height(40.dp).testTag("artifact_cap"))
                    }
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    WorkspaceFormPaneLayout(
                        feedback = {},
                        minimumBodyHeight = 48.dp,
                        body = { Box(Modifier.fillMaxWidth().testTag("workflow_cap")) },
                    ) {
                        Box(Modifier.fillMaxWidth().height(48.dp).testTag("workflow_actions"))
                    }
                }
            }
        }
        val columnLeft = (900.dp - 720.dp) / 2
        val connectorBounds = tag("connector_cap").bounds()
        assertEquals(720.dp - 40.dp, connectorBounds.right - connectorBounds.left)
        assertEquals(columnLeft + 20.dp, connectorBounds.left)
        val artifactBounds = tag("artifact_cap").bounds()
        assertEquals(900.dp - 32.dp, artifactBounds.right - artifactBounds.left)
        assertEquals(16.dp, artifactBounds.left)
        val workflowBounds = tag("workflow_cap").bounds()
        val actionBounds = tag("workflow_actions").bounds()
        assertEquals(720.dp, workflowBounds.right - workflowBounds.left)
        assertEquals(columnLeft, workflowBounds.left)
        assertEquals(workflowBounds.left, actionBounds.left)
        assertEquals(workflowBounds.right, actionBounds.right)
    }

    @Test
    fun connectorDirectorySkeletonUsesZeroTopOffsetUnderCatalogHeader() {
        compose.setOkouContent {
            Column(Modifier.fillMaxWidth()) {
                Box(Modifier.fillMaxWidth().testTag("skeleton_with_header")) {
                    ConnectorDirectorySkeleton(recommended = true, hasCatalogHeader = true)
                }
                Box(Modifier.fillMaxWidth().testTag("skeleton_plain")) {
                    ConnectorDirectorySkeleton(recommended = false)
                }
            }
        }
        fun firstOffset(host: String): Dp {
            val row = hasTestTag("connector-directory-skeleton-row") and inTag(host)
            return compose.onAllNodes(row).onFirst().bounds().top - tag(host).bounds().top
        }
        assertEquals(0f, firstOffset("skeleton_with_header").value, 0.5f)
        assertEquals(8f, firstOffset("skeleton_plain").value, 0.5f)
        assertMissing("Recommended")
    }

    @Test
    fun workspaceSearchInputDisabledBlocksEditingAndCustomClearLabel() {
        val state = TextFieldState("Calendar")
        var cleared = false
        compose.setOkouContent {
            WorkspaceSearchInput(
                state = state,
                label = "Search connectors",
                clearLabel = "Clear filter",
                enabled = false,
                onClear = { cleared = true },
                modifier = Modifier.testTag("disabled_search"),
            )
        }
        tag("disabled_search").assertIsDisplayed().assertIsNotEnabled()
        desc("Clear filter").assertIsDisplayed().assertIsNotEnabled().performClick()
        compose.runOnIdle {
            assertFalse(cleared)
            assertEquals("Calendar", state.text.toString())
        }
    }

    @Test
    fun composerWorkflowPickerRetainsQuerySnapshotThroughCompositionRangeChanges() {
        val alpha = ComposerWorkflowChoice("alpha", "deploy-alpha", "Alpha workflow")
        val updated = alpha.copy(displayName = "Updated workflow")
        val unrelated = ComposerWorkflowChoice("other", "aaa-triage", "Other workflow")
        val project = SkillProject(CHAT_PROJECT, "host", "/project")
        val workspaceSkill =
            ComposerMentionTarget.WorkspaceSkill(
                CHAT_PROJECT,
                "deploy-now",
                "deploy-now/SKILL.md",
                "workspace",
            )
        val skill = ComposerSkill(workspaceSkill)
        var skills by mutableStateOf<ComposerSkills>(ComposerSkills.Loading)
        val ime = TestImeController()
        val state =
            MutableStateFlow(
                ComposerWorkflowState(CatalogSnapshot(listOf(unrelated, alpha), emptyList())),
            )
        val catalog =
            object : ComposerWorkflowCatalog {
                override val updates = state

                override fun current() = state.value

                override suspend fun showSuggestions(threadId: String?) = awaitCancellation()
            }
        var remountGeneration by mutableIntStateOf(0)
        compose.setOkouContent {
            InterceptPlatformTextInput(ime.interceptor) {
                val pickerState = rememberComposerSuggestionPickerState()
                key(remountGeneration) {
                    ComposerWorkflowPickerContent(
                        catalog = catalog,
                        pickerState = pickerState,
                        skills = SkillSuggestions(project, skills),
                        select = {},
                    )
                }
            }
        }
        waitMainIdle(5_000) { nodeCount(hasText("/aaa-triage")) == 1 }
        tag("composer-workflow-search").performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
        ime.runConnection { commitText("deploy", 1) }
        waitGone(hasText("/aaa-triage"), 5_000)
        assertDisplayed("/deploy-alpha", "Alpha workflow")
        ime.runConnection { setComposingText("xyz", 1) }
        compose.waitForIdle()
        compose.runOnIdle {
            // Removing another command must not reset the committed result during composition.
            state.value = ComposerWorkflowState(CatalogSnapshot(listOf(updated), emptyList()))
            skills = ComposerSkills.Loaded(listOf(skill))
        }
        compose.expectAfterIdle { assertDisplayed("/deploy-alpha", "Alpha workflow") }
        assertMissing("Updated workflow")
        // Outside a sheet, only one row fits. Check the second row in the viewport.
        val results = node(hasScrollToIndexAction())
        results.performScrollToIndex(1)
        assertDisplayedWithout("Loading skills", "/deploy-now")
        results.performScrollToIndex(0)
        compose.runOnIdle { remountGeneration++ }
        waitMainIdle(5_000) { nodeCount(hasText("Updated workflow")) == 1 }
        assertMissing("Alpha workflow")
        tag("composer-workflow-search").assertTextContains("deploy")
        tag("composer-workflow-search").performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
        val remountedConnection = checkNotNull(ime.connection)
        val latest = alpha.copy(displayName = "Latest workflow")
        updateAndSettle { assertTrue(remountedConnection.setComposingRegion(0, 6)) }
        compose.runOnIdle {
            state.value =
                ComposerWorkflowState(CatalogSnapshot(listOf(unrelated, latest), emptyList()))
            skills = ComposerSkills.Loaded(listOf(skill.copy(description = "New detail")))
        }
        compose.expectAfterIdle { assertDisplayedWithout("Updated workflow", "Latest workflow") }
        results.performScrollToIndex(1)
        assertDisplayedWithout("/deploy-now", "New detail")
        compose.runOnIdle { assertTrue(remountedConnection.commitText("deploy-", 1)) }
        waitExists(hasText("Latest workflow"), 5_000)
        results.performScrollToIndex(1)
        assertDisplayed("New detail")
    }

    @Test
    fun searchFocusLossCancelsUncommittedImeCompositionAcrossSearchSurfaces() {
        lateinit var search: ChatSearchState
        val event = promptEventWire("77777777-7777-4777-8777-777777777777", 36, "Hello")
        val findPrompt = HistoryEvent.decode(event)
        val findReply = testHistoryEvent()
        val findRows = listOf(findPrompt, findReply)
        val findVisit =
            ConversationFindVisit(
                projectEvents(findRows, threadId = findReply.threadId),
                findRows,
                artifactCards = false,
                restoreActionsFocus = false,
                initialFocusOnEntry = false,
            )
        val ime = TestImeController()
        var showFind by mutableStateOf(false)
        lateinit var focusManager: FocusManager
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            focusManager = LocalFocusManager.current
            OkouTheme(false) {
                InterceptPlatformTextInput(ime.interceptor) {
                    if (!showFind) {
                        search = rememberChatSearchHost().visit
                        WorkspaceSearchScreen(ChatListUiState(confirmedAt = 1), search, onOpen = {})
                    } else if (findVisit.target == null) {
                        ConversationFind(findVisit) {}
                    }
                }
            }
        }
        fun editViaIme(committed: String? = null, composing: String? = null) {
            compose.waitUntil(5_000) { ime.connection != null }
            if (committed != null) {
                ime.runConnection { commitText(committed, 1) }
                compose.waitForIdle()
            }
            if (composing != null) {
                ime.runConnection { setComposingText(composing, 1) }
                compose.waitForIdle()
            }
        }
        val workspaceField = tag("chat_search_query")
        workspaceField.performTouchInput { click() }.assertIsFocused()
        editViaIme(committed = "Release", composing = "bu")
        text("Chats").performClick()
        compose.runOnIdle {
            assertEquals("Release", search.keyword)
            assertEquals("Release", search.input.text.toString())
            assertEquals("Release", search.savedQuery().text)
        }
        tag("search_type_Connectors").scrollAndClick()
        desc("Clear search").clickAndExpect { workspaceField.assertIsFocused() }
        editViaIme(committed = "Calendar", composing = " ri")
        compose.runOnIdle { focusManager.clearFocus() }
        workspaceField.assertTextEquals("Calendar")
        tag("search_type_Artifacts").scrollAndClick()
        desc("Clear search").clickAndExpect { workspaceField.assertIsFocused() }
        editViaIme(committed = "Launch", composing = "bu")
        restoration.emulateSavedInstanceStateRestore()
        workspaceField.assertTextEquals("Launch")
        workspaceField.performTouchInput { click() }.assertIsFocused()
        editViaIme(composing = "bu")
        compose.runOnIdle { focusManager.clearFocus() }
        workspaceField.assertTextEquals("Launch")
        compose.runOnIdle { showFind = true }
        val helloRow = hasText("Hello") and hasClickAction()
        waitExists(helloRow, 5_000)
        tag("conversation_find_query").performTouchInput { click() }.assertIsFocused()
        editViaIme(composing = "Native")
        node(helloRow).performClick()
        compose.runOnIdle {
            assertEquals(findPrompt.id, findVisit.target?.id)
            assertEquals("", findVisit.keyword)
            assertEquals("", findVisit.input.text.toString())
            assertEquals("", findVisit.savedQuery().text)
        }
        compose.runOnIdle { findVisit.returnToResults() }
        waitExists(helloRow, 5_000)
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
            )
        val page = ArtifactPage(listOf(selectedItem), nextCursor = null)
        val confirmedArtifactCatalog = ConfirmedArtifactCatalog(page, confirmedAt = 1L)
        val catalogState = ArtifactCatalogState(catalog = confirmedArtifactCatalog)
        var isSelected by mutableStateOf(false)
        compose.setOkouContent {
            Box(Modifier.fillMaxSize()) {
                TestCatalog(catalogState, selectedItem.id.takeIf { isSelected })
            }
        }
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val row = tag("artifact_row").assertIsDisplayed()
        val iconRegionEnd = with(compose.density) { 64.dp.roundToPx() }
        fun iconHasColor(targetArgb: Int): Boolean {
            val rowPixels = row.pixels()
            for (x in 0 until minOf(iconRegionEnd, rowPixels.width)) {
                for (y in 0 until rowPixels.height) {
                    if (rowPixels[x, y].toArgb() == targetArgb) return true
                }
            }
            return false
        }
        val hasTint =
            iconHasColor(colors.onSurfaceVariant.toArgb()) ||
                iconHasColor(colors.onSurface.toArgb())
        assertTrue("Unselected artifact icon should inherit default row content color", hasTint)
        compose.runOnIdle { isSelected = true }
        val diagnostic = "Selected artifact icon should inherit onSecondaryContainer"
        assertTrue(diagnostic, iconHasColor(colors.onSecondaryContainer.toArgb()))
    }

    @Test
    fun featureSwitchToolbarRestoresKeyboardFocusAfterMenuAndResetDialogDismiss() {
        val catalog = sampleFeatureCatalog()
        val service =
            object : FeatureSwitchService {
                override suspend fun labFeatureSwitches() = catalog

                override suspend fun updateFeatureSwitches(switches: Map<String, Boolean>) =
                    EffectiveFeatureSwitches(emptyMap())

                override suspend fun resetFeatureSwitches() = Unit
            }
        withFixtureScope(Dispatchers.Main) { scope ->
            val model = FeatureSwitchSettings(scope, service, { true }, {}, {}, {})
            val nextModel = FeatureSwitchSettings(scope, service, { true }, {}, {}, {})
            var activeModel by mutableStateOf(model)
            var hostFocused by mutableStateOf(true)
            lateinit var focusManager: FocusManager
            compose.setOkouContent {
                focusManager = LocalFocusManager.current
                val window = LocalWindowInfo.current
                CompositionLocalProvider(
                    LocalInputModeManager provides WorkspaceKeyboardInputModeManager,
                    LocalWindowInfo provides
                        object : WindowInfo by window {
                            override val isWindowFocused: Boolean
                                get() = hostFocused
                        },
                ) {
                    FeatureSwitchToolbar(activeModel, workspace = "Personal", enabled = true)
                }
            }
            compose.runOnIdle { model.show() }
            waitMainIdle(5_000) { model.state.value.catalog.value != null }
            val more = desc(compose.activity.getString(UiR.string.chat_more_actions))
            more.focus(assertSuccess = false).assertIsFocused()
            more.clickAndExpect { text("Reset all").assertIsDisplayed().press(Key.Escape) }
            compose.waitForIdle()
            more.assertIsFocused().performClick()
            text("Reset all").assertDisplayedAndClick()
            assertDisplayed("Reset all feature switches?")
            compose.runOnIdle {
                focusManager.clearFocus(force = true)
                hostFocused = false
            }
            more.assertIsNotFocused()
            text("Cancel").clickAndSettle()
            assertMissing("Reset all feature switches?")
            more.assertIsNotFocused()
            compose.runOnIdle { hostFocused = true }
            more.assertIsFocused().clickAndExpect { assertDisplayed("Reset all") }
            updateAndSettle { activeModel = nextModel }
            assertMissing("Reset all")
        }
    }

    @Test
    fun everyStartupFallbackPaintsItsOwnGround() {
        compose.setOkouContent {
            Column(Modifier.background(StartupFallbackBackdrop)) {
                StartupFallbackArtifactDetailHost("image_startup_host", "img-1", PreviewMode.Image)
                StartupFallbackArtifactDetailHost("video_startup_host", "vid-1", PreviewMode.Video)
                StartupFallbackArtifactDetailHost("doc_startup_host", "doc-1", PreviewMode.Standard)
            }
        }
        val expected = resolvePalette(OkouColorPalette.DEFAULT, dark = false).surface.toArgb()
        assertNotEquals(expected, StartupFallbackBackdrop.toArgb())
        for (kind in listOf("image", "video", "doc")) {
            val frame = tag("${kind}_startup_host").pixels()
            if (kind == "image") assertEquals(expected, frame[frame.width - 4, 4].toArgb())
            assertEquals(kind, expected, frame[frame.width / 2, frame.height - 4].toArgb())
        }
    }

    // A backdrop no palette role uses, so it shows wherever a page leaves its ground unpainted.
    private val StartupFallbackBackdrop = Color.Magenta

    @Composable
    private fun StartupFallbackArtifactDetailHost(
        tag: String,
        selectedId: String,
        openingMode: PreviewMode,
    ) =
        Box(Modifier.fillMaxWidth().height(120.dp).testTag(tag)) {
            ArtifactDetailPane(
                model = null,
                page = remember { ArtifactPageState() },
                selectedId = selectedId,
                fromAllSearch = false,
                openingMode = openingMode,
                wide = false,
                saveLauncher = null,
                onBack = {},
                startupRecovery = {},
                actions = rememberArtifactPreviewActions(onSource = {}),
            )
        }

    private fun sampleFeatureCatalog() =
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
}
