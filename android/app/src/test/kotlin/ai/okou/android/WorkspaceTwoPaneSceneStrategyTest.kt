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
        val compactStart = listEntry(WorkspacePane.Start)
        val compactDetail = detailEntry(WorkspacePane.Detail)
        val compactHub = listEntry(WorkspacePane.ContextualHub)
        val wideStart = listEntry(WorkspacePane.Start, wide = true)
        val wideDetail = detailEntry(WorkspacePane.Start, wide = true)

        assertEquals(
            listOf(compactStart, compactDetail),
            backStack(WorkspacePane.Detail, previous = WorkspacePane.Start),
        )
        assertEquals(
            listOf(compactStart, compactDetail, compactHub),
            backStack(
                WorkspacePane.ContextualHub,
                showDetail = false,
                previous = WorkspacePane.Detail,
            ),
        )
        val nonContextualHubDetail =
            backStack(WorkspacePane.HubDetail, previous = WorkspacePane.Start)
        assertEquals(
            listOf(compactStart, detailEntry(WorkspacePane.HubDetail)),
            nonContextualHubDetail,
        )
        assertEquals(listOf("list", "detail"), nonContextualHubDetail.map { it.contentKey })

        val contextualHubDetail =
            backStack(
                WorkspacePane.HubDetail,
                previous = WorkspacePane.ContextualHub,
                contextualHub = true,
            )
        assertEquals(
            listOf(
                compactStart,
                compactDetail,
                compactHub,
                detailEntry(WorkspacePane.HubDetail, contextualHub = true),
            ),
            contextualHubDetail,
        )
        val contextualKeys = listOf("list", "detail", "contextual_hub", "contextual_hub_detail")
        assertEquals(contextualKeys, contextualHubDetail.map { it.contentKey })
        assertEquals(
            contextualKeys,
            backStack(WorkspacePane.HubDetail, previous = null, contextualHub = true).map {
                it.contentKey
            },
        )
        assertEquals(
            listOf(
                compactStart,
                compactDetail,
                compactHub,
                detailEntry(WorkspacePane.ImagePreview, contextualHub = true),
            ),
            backStack(
                WorkspacePane.ImagePreview,
                previous = WorkspacePane.ContextualHub,
                contextualHub = true,
            ),
        )
        assertEquals(
            listOf(wideStart, wideDetail),
            backStack(WorkspacePane.Start, listWidth = 320, previous = null),
        )
        assertEquals(
            listOf(wideStart),
            backStack(WorkspacePane.Start, listWidth = 320, showDetail = false, previous = null),
        )
        assertEquals(
            listOf(wideStart, wideDetail, WorkspacePaneEntry.ExpandedCode("chat-1")),
            backStack(WorkspacePane.ExpandedCode, listWidth = 320, previous = WorkspacePane.Start),
        )
        assertEquals(
            listOf(WorkspacePaneEntry.ExpandedCode("chat-1")),
            backStack(WorkspacePane.ExpandedCode, listWidth = 320, previous = null),
        )
    }

    @Test
    fun workspacePhoneTransitionDirectionAndSuppressionRules() {
        val compactStart = listEntry(WorkspacePane.Start, key = "c1")
        val compactHub = listEntry(WorkspacePane.ContextualHub, key = "c1")
        val compactDetail = detailEntry(WorkspacePane.Detail, key = "c1")
        val compactDetailOther = detailEntry(WorkspacePane.Detail, key = "c2")
        val compactHubDetail = detailEntry(WorkspacePane.HubDetail, key = "c1")
        val compactImage = detailEntry(WorkspacePane.ImagePreview, key = "c1")
        val wideStart = listEntry(WorkspacePane.Start, wide = true, key = "c1")

        listOf(
                Triple(
                    compactStart,
                    compactDetail,
                    WorkspacePageTransition(WorkspacePageDirection.Push),
                ),
                Triple(
                    compactDetail,
                    compactStart,
                    WorkspacePageTransition(WorkspacePageDirection.Pop),
                ),
                Triple(
                    compactDetail,
                    compactHub,
                    WorkspacePageTransition(WorkspacePageDirection.Push),
                ),
                Triple(
                    compactHub,
                    compactDetail,
                    WorkspacePageTransition(WorkspacePageDirection.Pop),
                ),
                Triple(
                    compactStart,
                    compactImage,
                    WorkspacePageTransition(
                        WorkspacePageDirection.Push,
                        WorkspacePageMotion.ImageViewer,
                    ),
                ),
                Triple(
                    compactImage,
                    compactStart,
                    WorkspacePageTransition(
                        WorkspacePageDirection.Pop,
                        WorkspacePageMotion.ImageViewer,
                    ),
                ),
            )
            .forEach { (from, to, expected) ->
                assertEquals("$from -> $to", expected, workspacePhoneTransition(from, to))
            }

        listOf(
                compactHub to compactDetailOther,
                listEntry(WorkspacePane.ContextualHub, key = null) to
                    detailEntry(WorkspacePane.Detail, key = null),
                compactHubDetail to compactImage,
                compactStart to compactHub,
                wideStart to compactDetail,
                compactStart to wideStart,
            )
            .forEach { (from, to) ->
                assertNull("$from -> $to", workspacePhoneTransition(from, to))
            }
    }

    @Test
    fun sceneStrategyPairsWideListAndDetailAndDeclinesCompactAndExpandedCode() {
        val expandHost = WideDetailExpandHost()
        val wideStrategy = WorkspaceTwoPaneSceneStrategy(listWidth = 320, expandHost = expandHost)
        val compactStrategy =
            WorkspaceTwoPaneSceneStrategy(listWidth = null, expandHost = expandHost)
        val singlePane = SinglePaneSceneStrategy<WorkspacePaneEntry>()
        val scope = SceneStrategyScope<WorkspacePaneEntry>()

        val wideList = navEntry(listEntry(WorkspacePane.Start, wide = true, key = "c1"))
        val wideDetail = navEntry(detailEntry(WorkspacePane.Start, wide = true, key = "c1"))
        val expanded = navEntry(WorkspacePaneEntry.ExpandedCode("c1"))
        val compactList = navEntry(listEntry(WorkspacePane.Start, key = "c1"))
        val compactDetail = navEntry(detailEntry(WorkspacePane.Detail, key = "c1"))

        val twoPane =
            checkNotNull(
                with(wideStrategy) { scope.calculateScene(listOf(wideList, wideDetail)) }
                    as? WorkspaceTwoPaneScene,
            )
        assertEquals(WorkspacePane.Start, twoPane.key)
        assertEquals(320, twoPane.listWidth)
        assertEquals(listOf(wideList, wideDetail), twoPane.entries)
        assertTrue(twoPane.previousEntries.isEmpty())

        val listOnlyScene =
            checkNotNull(
                with(wideStrategy) { scope.calculateScene(listOf(wideList)) }
                    as? WorkspaceTwoPaneScene,
            )
        assertEquals(listOf(wideList), listOnlyScene.entries)

        assertNull(
            with(wideStrategy) { scope.calculateScene(listOf(wideList, wideDetail, expanded)) },
        )
        val expandedScene =
            with(singlePane) { scope.calculateScene(listOf(wideList, wideDetail, expanded)) }
        assertEquals(listOf(wideList, wideDetail), expandedScene.previousEntries)
        assertTrue(
            with(wideStrategy) { scope.calculateScene(expandedScene.previousEntries) }
                is WorkspaceTwoPaneScene,
        )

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

    private fun listEntry(pane: WorkspacePane, wide: Boolean = false, key: String? = "chat-1") =
        WorkspacePaneEntry.List(pane, key, wide = wide)

    private fun detailEntry(
        pane: WorkspacePane,
        wide: Boolean = false,
        contextualHub: Boolean = false,
        key: String? = "chat-1",
    ) = WorkspacePaneEntry.Detail(pane, key, wide = wide, contextualHub = contextualHub)

    private fun backStack(
        pane: WorkspacePane,
        listWidth: Int? = null,
        showDetail: Boolean = true,
        previous: WorkspacePane? = null,
        contextualHub: Boolean = false,
    ) =
        buildWorkspacePaneBackStack(
            listWidth = listWidth,
            pane = pane,
            showDetail = showDetail,
            composerKey = "chat-1",
            previousPane = previous,
            contextualHub = contextualHub,
        )

    private fun navEntry(route: WorkspacePaneEntry): NavEntry<WorkspacePaneEntry> =
        NavEntry(
            key = route,
            contentKey = route.contentKey,
            metadata = mapOf(OkouNavRouteMetadataKey to route),
        ) {}
}
