package ai.okou.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.scene.SceneStrategyScope
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1100dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspaceTwoPaneSceneStrategyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun workspaceListPaneWidthRespects840x480ThresholdAndBreakpoints() {
        assertNull(workspaceListPaneWidth(widthDp = 839, heightDp = 480))
        assertNull(workspaceListPaneWidth(widthDp = 840, heightDp = 479))
        assertEquals(320, workspaceListPaneWidth(widthDp = 840, heightDp = 480))
        assertEquals(320, workspaceListPaneWidth(widthDp = 1099, heightDp = 800))
        assertEquals(344, workspaceListPaneWidth(widthDp = 1100, heightDp = 480))
    }

    @Test
    fun buildWorkspacePaneBackStackBuildsCompactWideAndExpandedCodeStacks() {
        assertEquals(
            listOf(
                WorkspacePaneEntry.List(WorkspacePane.Start, "chat-1", wide = false),
                WorkspacePaneEntry.Detail(WorkspacePane.Detail, "chat-1", wide = false),
            ),
            buildWorkspacePaneBackStack(
                listWidth = null,
                pane = WorkspacePane.Detail,
                showDetail = true,
                composerKey = "chat-1",
                previousPane = WorkspacePane.Start,
            ),
        )
        assertEquals(
            listOf(
                WorkspacePaneEntry.List(WorkspacePane.Start, "chat-1", wide = false),
                WorkspacePaneEntry.Detail(WorkspacePane.Detail, "chat-1", wide = false),
                WorkspacePaneEntry.List(WorkspacePane.ContextualHub, "chat-1", wide = false),
            ),
            buildWorkspacePaneBackStack(
                listWidth = null,
                pane = WorkspacePane.ContextualHub,
                showDetail = false,
                composerKey = "chat-1",
                previousPane = WorkspacePane.Detail,
            ),
        )
        val nonContextualHubDetail =
            buildWorkspacePaneBackStack(
                listWidth = null,
                pane = WorkspacePane.HubDetail,
                showDetail = true,
                composerKey = "chat-1",
                previousPane = WorkspacePane.Start,
            )
        assertEquals(
            listOf(
                WorkspacePaneEntry.List(WorkspacePane.Start, "chat-1", wide = false),
                WorkspacePaneEntry.Detail(WorkspacePane.HubDetail, "chat-1", wide = false),
            ),
            nonContextualHubDetail,
        )
        assertEquals(listOf("list", "detail"), nonContextualHubDetail.map { it.contentKey })
        val contextualHubDetail =
            buildWorkspacePaneBackStack(
                listWidth = null,
                pane = WorkspacePane.HubDetail,
                showDetail = true,
                composerKey = "chat-1",
                previousPane = WorkspacePane.ContextualHub,
                contextualHub = true,
            )
        assertEquals(
            listOf(
                WorkspacePaneEntry.List(WorkspacePane.Start, "chat-1", wide = false),
                WorkspacePaneEntry.Detail(WorkspacePane.Detail, "chat-1", wide = false),
                WorkspacePaneEntry.List(WorkspacePane.ContextualHub, "chat-1", wide = false),
                WorkspacePaneEntry.Detail(
                    WorkspacePane.HubDetail,
                    "chat-1",
                    wide = false,
                    contextualHub = true,
                ),
            ),
            contextualHubDetail,
        )
        assertEquals(
            listOf("list", "detail", "contextual_hub", "contextual_hub_detail"),
            contextualHubDetail.map { it.contentKey },
        )
        val contextualHubDetailWithoutBack =
            buildWorkspacePaneBackStack(
                listWidth = null,
                pane = WorkspacePane.HubDetail,
                showDetail = true,
                composerKey = "chat-1",
                previousPane = null,
                contextualHub = true,
            )
        assertEquals(
            listOf("list", "detail", "contextual_hub", "contextual_hub_detail"),
            contextualHubDetailWithoutBack.map { it.contentKey },
        )
        assertEquals(
            listOf(
                WorkspacePaneEntry.List(WorkspacePane.Start, "chat-1", wide = false),
                WorkspacePaneEntry.Detail(WorkspacePane.Detail, "chat-1", wide = false),
                WorkspacePaneEntry.List(WorkspacePane.ContextualHub, "chat-1", wide = false),
                WorkspacePaneEntry.Detail(
                    WorkspacePane.ImagePreview,
                    "chat-1",
                    wide = false,
                    contextualHub = true,
                ),
            ),
            buildWorkspacePaneBackStack(
                listWidth = null,
                pane = WorkspacePane.ImagePreview,
                showDetail = true,
                composerKey = "chat-1",
                previousPane = WorkspacePane.ContextualHub,
                contextualHub = true,
            ),
        )
        assertEquals(
            listOf(
                WorkspacePaneEntry.List(WorkspacePane.Start, "chat-1", wide = true),
                WorkspacePaneEntry.Detail(WorkspacePane.Start, "chat-1", wide = true),
            ),
            buildWorkspacePaneBackStack(
                listWidth = 320,
                pane = WorkspacePane.Start,
                showDetail = true,
                composerKey = "chat-1",
                previousPane = null,
            ),
        )
        assertEquals(
            listOf(WorkspacePaneEntry.List(WorkspacePane.Start, "chat-1", wide = true)),
            buildWorkspacePaneBackStack(
                listWidth = 320,
                pane = WorkspacePane.Start,
                showDetail = false,
                composerKey = "chat-1",
                previousPane = null,
            ),
        )
        assertEquals(
            listOf(
                WorkspacePaneEntry.List(WorkspacePane.Start, "chat-1", wide = true),
                WorkspacePaneEntry.Detail(WorkspacePane.Start, "chat-1", wide = true),
                WorkspacePaneEntry.ExpandedCode("chat-1"),
            ),
            buildWorkspacePaneBackStack(
                listWidth = 320,
                pane = WorkspacePane.ExpandedCode,
                showDetail = true,
                composerKey = "chat-1",
                previousPane = WorkspacePane.Start,
            ),
        )
        assertEquals(
            listOf(WorkspacePaneEntry.ExpandedCode("chat-1")),
            buildWorkspacePaneBackStack(
                listWidth = 320,
                pane = WorkspacePane.ExpandedCode,
                showDetail = true,
                composerKey = "chat-1",
                previousPane = null,
            ),
        )
    }

    @Test
    fun workspacePhoneTransitionDirectionAndSuppressionRules() {
        val compactStart = WorkspacePaneEntry.List(WorkspacePane.Start, "c1", wide = false)
        val compactHub = WorkspacePaneEntry.List(WorkspacePane.ContextualHub, "c1", wide = false)
        val compactDetail = WorkspacePaneEntry.Detail(WorkspacePane.Detail, "c1", wide = false)
        val compactDetailOther = WorkspacePaneEntry.Detail(WorkspacePane.Detail, "c2", wide = false)
        val compactHubDetail =
            WorkspacePaneEntry.Detail(WorkspacePane.HubDetail, "c1", wide = false)
        val compactImage = WorkspacePaneEntry.Detail(WorkspacePane.ImagePreview, "c1", wide = false)
        val wideStart = WorkspacePaneEntry.List(WorkspacePane.Start, "c1", wide = true)

        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push),
            workspacePhoneTransition(compactStart, compactDetail),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop),
            workspacePhoneTransition(compactDetail, compactStart),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push),
            workspacePhoneTransition(compactDetail, compactHub),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop),
            workspacePhoneTransition(compactHub, compactDetail),
        )
        assertNull(workspacePhoneTransition(compactHub, compactDetailOther))
        assertNull(
            workspacePhoneTransition(
                WorkspacePaneEntry.List(WorkspacePane.ContextualHub, null, wide = false),
                WorkspacePaneEntry.Detail(WorkspacePane.Detail, null, wide = false),
            ),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push, WorkspacePageMotion.ImageViewer),
            workspacePhoneTransition(compactStart, compactImage),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop, WorkspacePageMotion.ImageViewer),
            workspacePhoneTransition(compactImage, compactStart),
        )
        assertNull(workspacePhoneTransition(compactHubDetail, compactImage))
        assertNull(workspacePhoneTransition(compactStart, compactHub))
        assertNull(workspacePhoneTransition(wideStart, compactDetail))
        assertNull(workspacePhoneTransition(compactStart, wideStart))
    }

    @Test
    fun sceneStrategyPairsWideListAndDetailAndDeclinesCompactAndExpandedCode() {
        val expandHost = WideDetailExpandHost()
        val wideStrategy = WorkspaceTwoPaneSceneStrategy(listWidth = 320, expandHost = expandHost)
        val compactStrategy =
            WorkspaceTwoPaneSceneStrategy(listWidth = null, expandHost = expandHost)
        val singlePane = SinglePaneSceneStrategy<WorkspacePaneEntry>()
        val scope = SceneStrategyScope<WorkspacePaneEntry>()

        val wideList = navEntry(WorkspacePaneEntry.List(WorkspacePane.Start, "c1", wide = true))
        val wideDetail = navEntry(WorkspacePaneEntry.Detail(WorkspacePane.Start, "c1", wide = true))
        val expanded = navEntry(WorkspacePaneEntry.ExpandedCode("c1"))
        val compactList = navEntry(WorkspacePaneEntry.List(WorkspacePane.Start, "c1", wide = false))
        val compactDetail =
            navEntry(WorkspacePaneEntry.Detail(WorkspacePane.Detail, "c1", wide = false))

        val paired = with(wideStrategy) { scope.calculateScene(listOf(wideList, wideDetail)) }
        val twoPane = checkNotNull(paired as? WorkspaceTwoPaneScene)
        assertEquals(WorkspacePane.Start, twoPane.key)
        assertEquals(320, twoPane.listWidth)
        assertEquals(listOf(wideList, wideDetail), twoPane.entries)
        assertTrue(twoPane.previousEntries.isEmpty())

        val listOnly = with(wideStrategy) { scope.calculateScene(listOf(wideList)) }
        val listOnlyScene = checkNotNull(listOnly as? WorkspaceTwoPaneScene)
        assertEquals(listOf(wideList), listOnlyScene.entries)

        assertNull(
            with(wideStrategy) { scope.calculateScene(listOf(wideList, wideDetail, expanded)) },
        )
        val expandedScene =
            with(singlePane) { scope.calculateScene(listOf(wideList, wideDetail, expanded)) }
        assertEquals(listOf(wideList, wideDetail), expandedScene.previousEntries)
        val underlayScene =
            with(wideStrategy) { scope.calculateScene(expandedScene.previousEntries) }
        assertTrue(underlayScene is WorkspaceTwoPaneScene)

        assertNull(with(compactStrategy) { scope.calculateScene(listOf(wideList, wideDetail)) })
        assertNull(with(wideStrategy) { scope.calculateScene(listOf(compactList, compactDetail)) })
    }

    @Test
    fun wideDetailExpandHostCoversListPaneAndRestoresSplitOnRelease() {
        var expandHost: WideDetailExpandHost? = null
        val listFocus = FocusRequester()
        var listHasFocus = false
        var listClicks = 0
        var detailClicks = 0

        compose.setContent {
            OkouTheme(false) {
                WorkspaceTwoPaneLayout(
                    listWidth = 320,
                    showList = true,
                    showDetail = true,
                    list = { modifier ->
                        Box(
                            modifier
                                .testTag("list_pane")
                                .focusRequester(listFocus)
                                .onFocusChanged { listHasFocus = it.hasFocus }
                                .focusable()
                                .clickable { listClicks++ },
                        ) {
                            Text("List content")
                        }
                    },
                    detail = { modifier ->
                        expandHost = LocalWideDetailExpandHost.current
                        Box(modifier.testTag("detail_pane").clickable { detailClicks++ }) {
                            Text("Detail content")
                        }
                    },
                )
            }
        }

        val host = checkNotNull(expandHost)
        val initialList = compose.onNodeWithTag("list_pane").getUnclippedBoundsInRoot()
        val initialDetail = compose.onNodeWithTag("detail_pane").getUnclippedBoundsInRoot()
        assertEquals(319.dp, initialList.right - initialList.left)
        assertEquals(320.dp, initialDetail.left)
        compose.onNodeWithText("List content").assertIsDisplayed()

        compose.runOnIdle { assertTrue(listFocus.requestFocus()) }
        compose.runOnIdle { assertTrue(listHasFocus) }

        val token = compose.runOnIdle { host.acquire() }
        compose.waitForIdle()
        assertTrue(host.expanded)
        assertFalse(listHasFocus)
        assertEquals(0.dp, compose.onNodeWithTag("detail_pane").getUnclippedBoundsInRoot().left)
        compose.onNodeWithText("List content").assertDoesNotExist()

        compose.onNodeWithTag("detail_pane").performTouchInput { click(Offset(40f, 40f)) }
        compose.runOnIdle {
            assertEquals(0, listClicks)
            assertEquals(1, detailClicks)
        }

        compose.runOnIdle { host.release(token) }
        compose.waitForIdle()
        assertFalse(host.expanded)
        assertEquals(320.dp, compose.onNodeWithTag("detail_pane").getUnclippedBoundsInRoot().left)
        compose.onNodeWithText("List content").assertIsDisplayed()
    }

    @Test
    fun compactToWideResizePreservesListAndDetailStateAcrossSingleAndTwoPaneScenes() {
        var listWidth by mutableStateOf<Int?>(null)
        var showList by mutableStateOf(true)
        var showDetail by mutableStateOf(false)

        compose.setContent {
            OkouTheme(false) {
                WorkspaceTwoPaneLayout(
                    listWidth = listWidth,
                    showList = showList,
                    showDetail = showDetail,
                    list = { modifier ->
                        var count by remember { mutableIntStateOf(0) }
                        Box(modifier.testTag("list_counter").clickable { count++ }) {
                            Text("List $count")
                        }
                    },
                    detail = { modifier ->
                        var count by remember { mutableIntStateOf(0) }
                        Box(modifier.testTag("detail_counter").clickable { count++ }) {
                            Text("Detail $count")
                        }
                    },
                )
            }
        }

        compose.onNodeWithText("List 0").assertIsDisplayed()
        compose.onNodeWithTag("list_counter").performClick()
        compose.onNodeWithText("List 1").assertIsDisplayed()

        compose.runOnIdle {
            listWidth = 320
            showList = true
            showDetail = true
        }
        compose.onNodeWithText("List 1").assertIsDisplayed()
        compose.onNodeWithText("Detail 0").assertIsDisplayed()
        compose.onNodeWithTag("detail_counter").performClick()
        compose.onNodeWithText("Detail 1").assertIsDisplayed()

        compose.runOnIdle {
            listWidth = null
            showList = false
            showDetail = true
        }
        compose.onNodeWithText("Detail 1").assertIsDisplayed()

        compose.runOnIdle {
            listWidth = 320
            showList = true
            showDetail = true
        }
        compose.onNodeWithText("Detail 1").assertIsDisplayed()
    }

    @Test
    fun wideExpandedCodePredictiveBackRevealsLiveTwoPaneUnderlayAndPopsToSplit() {
        val back = DirectNavigationEventInput()
        var expanded by mutableStateOf(true)
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(back) }

        compose.setContent {
            OkouTheme(false) {
                WorkspaceTwoPaneLayout(
                    listWidth = 320,
                    showList = !expanded,
                    showDetail = true,
                    showingFullCode = expanded,
                    predictiveBack =
                        if (expanded) {
                            WorkspacePaneBack(WorkspacePane.Start) { expanded = false }
                        } else null,
                    expandedCodeContent = { modifier ->
                        Box(modifier.background(Color.Blue).testTag("expanded_code"))
                    },
                    list = { modifier -> Box(modifier.background(Color.Red).testTag("list_pane")) },
                    detail = { modifier ->
                        Box(modifier.background(Color.Green).testTag("detail_pane"))
                    },
                )
            }
        }

        compose.onNodeWithTag("expanded_code").assertIsDisplayed()
        compose.runOnIdle {
            back.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0f))
            back.backProgressed(
                NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.60f),
            )
        }
        compose.waitForIdle()

        val frame = compose.onRoot().captureToImage().toPixelMap()
        val revealed = frame[(frame.width * 0.02f).toInt(), frame.height / 2]
        assertTrue(
            "Expected live two-pane list underlay (red) to appear during drag, saw $revealed",
            revealed.red > 0.75f && revealed.blue < 0.1f,
        )

        compose.runOnIdle { back.backCompleted() }
        compose.waitForIdle()
        compose.onNodeWithTag("expanded_code").assertDoesNotExist()
        compose.onNodeWithTag("list_pane").assertIsDisplayed()
        compose.onNodeWithTag("detail_pane").assertIsDisplayed()
        assertEquals(
            319.dp,
            compose.onNodeWithTag("list_pane").getUnclippedBoundsInRoot().run { right - left },
        )
        assertEquals(320.dp, compose.onNodeWithTag("detail_pane").getUnclippedBoundsInRoot().left)
    }

    private fun navEntry(route: WorkspacePaneEntry): NavEntry<WorkspacePaneEntry> =
        NavEntry(
            key = route,
            contentKey = route.contentKey,
            metadata = mapOf(OkouNavRouteMetadataKey to route),
        ) {}
}
