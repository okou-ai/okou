package ai.okou.android

import android.graphics.Insets
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Transition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspaceSearchPredictiveBackTest {
    private var reduced by mutableStateOf(false)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor
                get() = if (reduced) 0f else 1f
        }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))
    private val input = DirectNavigationEventInput()
    private var searching by mutableStateOf(false)
    private var covered by mutableStateOf(false)
    private var viewport by mutableStateOf(IntSize(400, 320))
    private var closes = 0
    private var homePresses = 0
    private var otherBacks = 0
    private var latestTransition: Transition<Boolean>? = null
    private val query
        get() = compose.onNodeWithTag("query")

    @Test
    fun cancelKeepsSelectionFocusAndScrollWhileHomeFadesInAsPixels() {
        render(open = false)
        // Home draws no field; its empty slot is where the search field grows from.
        val collapsed = fieldSlotBounds()
        open()
        query.performTextReplacement("launch agenda")
        query.performTextInputSelection(TextRange(2, 6))
        compose.onNodeWithTag("results").performScrollToIndex(18)
        val row = compose.onNodeWithTag("item-18")
        val rowTop = row.getUnclippedBoundsInRoot().top
        val expanded = queryBounds()
        assertEquals(Color.Blue, bodyPixel())

        compose.runWithManualClock {
            drag(0.26f)
            val mid = queryBounds()
            assertTrue(
                "Expected width between $collapsed and $expanded, saw $mid",
                mid.width < expanded.width && mid.width > collapsed.width,
            )
            drag(0.55f, start = false)
            assertLiveHome()
            compose.onNodeWithTag("home").assertDoesNotExist()
            assertQueryState("launch agenda", TextRange(2, 6))

            back { backCancelled() }
            step(320)
            assertEquals(expanded, queryBounds())
            assertEquals(rowTop, row.getUnclippedBoundsInRoot().top)
            assertQueryState("launch agenda", TextRange(2, 6))
            assertEquals(0, closes)
        }
    }

    @Test
    fun cancellingBackKeepsTheSearchFieldTouchableDuringRewind() {
        render()
        query.assertIsNotFocused()
        compose.runWithManualClock {
            drag(0.26f)
            back { backCancelled() }
            step()
            compose.onNodeWithTag("avatar", useUnmergedTree = true).assertExists()
            query.performTouchInput { click() }
        }
        query.assertIsFocused()
    }

    @Test
    fun releaseCompletesTheInFlightSearchTransitionWithoutResettingItsWidth() {
        render()
        compose.runWithManualClock {
            drag(0.55f)
            val release = queryBounds()
            back { backCompleted() }
            val home = awaitHomeAfterRelease()
            assertTrue("Release $release moved to $home", home.width <= release.width + 1.dp)
            assertEquals(1, closes)
            compose.onNodeWithTag("avatar").performTouchInput { click() }
            compose.runOnIdle { assertEquals(1, homePresses) }
            step(280)
            assertEquals(Color.Red, bodyPixel())
            query.assertDoesNotExist()
        }
    }

    @Test
    fun initiallyRestoredSearchRevealsHomeDuringBack() {
        searching = true
        render(open = false)
        query.performTextReplacement("restored query")
        val expanded = queryBounds()
        drag(0.70f)
        assertLiveHome()
        assertTrue(queryBounds().width < expanded.width)
        compose.onNodeWithTag("home").assertDoesNotExist()
        assertQueryState("restored query")
        back { backCompleted() }
        assertEquals(Color.Red, bodyPixel())
        assertEquals(1, closes)
    }

    @Test
    fun resizedSearchRevealsHomeAndKeepsSelectionOnCancel() {
        render()
        query.performTextReplacement("launch agenda")
        query.performTextInputSelection(TextRange(2, 6))
        compose.runOnIdle { viewport = IntSize(399, 320) }
        val expanded = queryBounds()
        drag(0.70f)
        assertLiveHome()
        assertTrue(queryBounds().width < expanded.width)
        back { backCancelled() }
        assertEquals(expanded, queryBounds())
        assertEquals(0, closes)
        assertQueryState("launch agenda", TextRange(2, 6))
    }

    @Test
    fun programmaticOpenAndCloseKeepThePriorFrameUntilTheFadeBegins() {
        render(open = false)
        assertEquals(Color.Red, bodyPixel())
        compose.runWithManualClock {
            compose.runOnIdle { searching = true }
            step()
            assertEquals(Color.Red, bodyPixel())
            step(300)
            assertEquals(Color.Blue, bodyPixel())
            compose.runOnIdle { searching = false }
            step()
            assertEquals(Color.Blue, bodyPixel())
            step(300)
            assertEquals(Color.Red, bodyPixel())
        }
    }

    @Test
    fun rtlContractionKeepsTheLogicalStartEdgeInPlace() {
        render(direction = LayoutDirection.Rtl)
        val expanded = queryBounds()
        drag(0.45f)
        val dragged = queryBounds()
        assertEquals(expanded.right, dragged.right)
        assertTrue(dragged.left > expanded.left)
        back { backCancelled() }
        assertEquals(expanded, queryBounds())
    }

    @Test
    fun anExcludedHubLetsTheExistingBackOwnerHandleTheGesture() {
        render(searchOwnsBack = false)
        val expanded = queryBounds()
        drag(0.65f)
        assertEquals(expanded, queryBounds())
        back { backCompleted() }
        assertEquals(0, closes)
        assertEquals(1, otherBacks)
    }

    @Test
    fun aCoveredSearchPageCannotCompleteItsOldBackGesture() {
        render()
        val expanded = queryBounds()
        drag(0.55f)
        assertTrue(queryBounds().width < expanded.width)

        compose.runOnIdle { covered = true }
        compose.waitForIdle()
        back { backCompleted() }
        compose.runOnIdle { covered = false }
        query.assertIsDisplayed()
        assertEquals(expanded, queryBounds())
        assertEquals(0, otherBacks)

        drag(0.55f)
        completeAndAssertClosed()
    }

    @Test
    fun coveringSearchDiscardsItsInProgressRewind() {
        render()
        val expanded = queryBounds()
        compose.runWithManualClock {
            drag(0.82f)
            assertTrue(queryBounds().width < expanded.width)
            back { backCancelled() }
            step(32)
            assertTrue(queryBounds().width < expanded.width)

            compose.runOnIdle { covered = true }
            step(32)
            compose.runOnIdle { covered = false }
            step(32)
            assertEquals(expanded, queryBounds())
        }
    }

    @Test
    fun zeroScaleClosesSearchOnlyWhenTheGestureCompletes() {
        reduced = true
        render()
        drag(0.75f)
        assertEquals(Color.Blue, bodyPixel())
        completeAndAssertClosed()
        assertEquals(Color.Red, bodyPixel())
    }

    @Test
    fun staleImeInsetsSuppressSeekingAndDeliveredBackClosesSearch() {
        render()
        dispatchImeVisibility(true)
        val expanded = queryBounds()
        drag(0.65f)
        assertEquals(expanded, queryBounds())
        completeAndAssertClosed()
    }

    @Test
    fun imeVisibilityChangeDuringSearchEntryCompletesOnScheduleAndRewindsActiveBackDrag() {
        render(open = false)
        compose.runWithManualClock {
            compose.runOnIdle { searching = true }
            step()
            step(80)
            assertFalse(checkNotNull(latestTransition).currentState)

            dispatchImeVisibility(true)
            step()
            step(WorkspaceSearchMotionMillis - 80L + 32L)
            assertTrue(
                "IME visibility change restarted search entry",
                checkNotNull(latestTransition).currentState,
            )
            assertEquals(Color.Blue, bodyPixel())

            dispatchImeVisibility(false)
            step()
            val expanded = queryBounds()
            drag(0.55f)
            assertTrue(queryBounds().width < expanded.width)

            dispatchImeVisibility(true)
            step()
            step(320)
            assertEquals(expanded, queryBounds())
            assertEquals(0, closes)
            back { backCancelled() }
            step()
        }
    }

    private fun step(millis: Long? = null) {
        if (millis == null) compose.mainClock.advanceTimeByFrame()
        else compose.mainClock.advanceTimeBy(millis)
        compose.waitForIdle()
    }

    private fun queryBounds() = query.getUnclippedBoundsInRoot()

    private fun fieldSlotBounds() =
        compose.onNodeWithTag("workspace_search_field").getUnclippedBoundsInRoot()

    private fun back(action: DirectNavigationEventInput.() -> Unit) = compose.runOnIdle {
        input.action()
    }

    private fun completeAndAssertClosed() {
        back { backCompleted() }
        compose.onNodeWithTag("avatar").assertIsDisplayed()
        query.assertDoesNotExist()
        assertEquals(1, closes)
    }

    private fun assertLiveHome() {
        val px = bodyPixel()
        assertTrue(
            "Expected live Home content during drag, saw $px",
            px.red > 0.95f && px.green < 0.9f,
        )
    }

    private fun assertQueryState(text: String, selection: TextRange? = null) {
        query.assertIsFocused().assertTextContains(text)
        if (selection != null) {
            query.assert(
                SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, selection),
            )
        }
    }

    private fun dispatchImeVisibility(visible: Boolean) = compose.runOnIdle {
        val ime = WindowInsets.Type.ime()
        val insets = if (visible) Insets.of(0, 0, 0, 240) else Insets.NONE
        compose.activity.window.decorView.dispatchApplyWindowInsets(
            WindowInsets.Builder().setVisible(ime, visible).setInsets(ime, insets).build(),
        )
    }

    private fun render(
        direction: LayoutDirection = LayoutDirection.Ltr,
        searchOwnsBack: Boolean = true,
        open: Boolean = true,
    ) {
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides direction,
                LocalDestinationInteractive provides !covered,
            ) {
                MaterialTheme {
                    BackHandler { otherBacks++ }
                    val transition =
                        rememberWorkspaceSearchTransition(
                            searching,
                            ownsBack = searching && searchOwnsBack,
                        ) {
                            closes++
                            searching = false
                        }
                    latestTransition = transition
                    val paneMod =
                        Modifier.size(viewport.width.dp, viewport.height.dp)
                            .background(Color.White)
                            .testTag("pane")
                    WorkspaceSearchPane(
                        transition,
                        paneMod,
                        toolbar = {
                            WorkspaceListSearchToolbar(
                                widthDp = viewport.width,
                                listWidth = null,
                                transition = it,
                                avatar = {
                                    Box(
                                        Modifier.size(24.dp)
                                            .clickable { homePresses++ }
                                            .testTag("avatar"),
                                    )
                                },
                                searchBack = {},
                                // The toolbar composes the field only for the search state.
                                field = { mod, _ ->
                                    BasicTextField(
                                        remember { TextFieldState() },
                                        mod.testTag("query"),
                                    )
                                },
                                actions = {},
                                liveSearch = searching,
                            )
                        },
                        liveSearch = searching,
                    ) { live ->
                        if (live) {
                            LazyColumn(
                                Modifier.fillMaxSize().background(Color.Blue).testTag("results"),
                            ) {
                                items(40) { Box(Modifier.height(24.dp).testTag("item-$it")) }
                            }
                        } else Box(Modifier.fillMaxSize().background(Color.Red).testTag("home"))
                    }
                }
            }
        }
        if (open) open()
    }

    private fun open() {
        assertEquals(Color.Red, bodyPixel())
        compose.runOnIdle { searching = true }
        query.assertIsDisplayed()
    }

    private fun drag(progress: Float, start: Boolean = true) {
        if (start) {
            compose.runOnIdle {
                input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
            }
        }
        compose.runOnIdle {
            input.backProgressed(
                NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = progress),
            )
        }
        if (!compose.mainClock.autoAdvance) compose.mainClock.advanceTimeBy(48)
        compose.waitForIdle()
    }

    private fun bodyPixel(): Color {
        val frame = compose.onNodeWithTag("pane").captureToImage().toPixelMap()
        return frame[frame.width / 2, frame.height * 3 / 4]
    }

    private fun awaitHomeAfterRelease(): DpRect {
        repeat(5) {
            step()
            if (compose.onAllNodesWithTag("avatar").fetchSemanticsNodes().isNotEmpty()) {
                return fieldSlotBounds()
            }
        }
        error("Home did not become live after Back")
    }
}
