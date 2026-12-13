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
        render()
        val collapsed = compose.onNodeWithTag("entry").getUnclippedBoundsInRoot()
        open()
        query.performTextReplacement("launch agenda")
        query.performTextInputSelection(TextRange(2, 6))
        val results = compose.onNodeWithTag("results")
        results.performScrollToIndex(18)
        val row = compose.onNodeWithTag("item-18")
        val rowTop = row.getUnclippedBoundsInRoot().top
        val expanded = query.getUnclippedBoundsInRoot()
        assertEquals(Color.Blue, bodyPixel())
        compose.mainClock.autoAdvance = false

        drag(0.26f)
        val midpoint = query.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected width between $collapsed and $expanded, saw $midpoint",
            midpoint.width < expanded.width && midpoint.width > collapsed.width,
        )
        progress(0.55f)
        assertTrue(
            "Expected live Home content during drag, saw ${bodyPixel()}",
            bodyPixel().green < 0.9f && bodyPixel().red > 0.95f,
        )
        compose.onNodeWithTag("home").assertDoesNotExist()
        query.assertIsFocused().assertTextContains("launch agenda")
        query.assert(
            SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(2, 6)),
        )

        compose.runOnIdle { input.backCancelled() }
        compose.mainClock.advanceTimeBy(320)
        assertEquals(expanded, query.getUnclippedBoundsInRoot())
        assertEquals(rowTop, row.getUnclippedBoundsInRoot().top)
        query.assertIsFocused().assertTextContains("launch agenda")
        query.assert(
            SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(2, 6)),
        )
        assertEquals(0, closes)
    }

    @Test
    fun cancellingBackKeepsTheSearchFieldTouchableDuringRewind() {
        render()
        open()
        query.assertIsNotFocused()
        compose.mainClock.autoAdvance = false
        try {
            drag(0.26f)
            compose.runOnIdle { input.backCancelled() }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.onNodeWithTag("entry", useUnmergedTree = true).assertExists()
            query.performTouchInput { click() }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        query.assertIsFocused()
    }

    @Test
    fun releaseCompletesTheInFlightSearchTransitionWithoutResettingItsWidth() {
        render()
        open()
        compose.mainClock.autoAdvance = false
        drag(0.55f)
        val release = query.getUnclippedBoundsInRoot()
        compose.runOnIdle { input.backCompleted() }
        val home = awaitHomeAfterRelease()
        assertTrue("Release $release moved to $home", home.width <= release.width + 1.dp)
        assertEquals(1, closes)
        compose.onNodeWithTag("entry").performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, homePresses) }
        compose.mainClock.advanceTimeBy(280)
        assertEquals(Color.Red, bodyPixel())
        query.assertDoesNotExist()
    }

    @Test
    fun initiallyRestoredSearchRevealsHomeDuringBack() {
        searching = true
        render()
        query.performTextReplacement("restored query")
        val expanded = query.getUnclippedBoundsInRoot()
        drag(0.70f)
        val revealed = bodyPixel()
        assertTrue(revealed.red > 0.95f && revealed.green < 0.9f)
        assertTrue(query.getUnclippedBoundsInRoot().width < expanded.width)
        compose.onNodeWithTag("home").assertDoesNotExist()
        query.assertIsFocused().assertTextContains("restored query")
        compose.runOnIdle { input.backCompleted() }
        assertEquals(Color.Red, bodyPixel())
        assertEquals(1, closes)
    }

    @Test
    fun resizedSearchRevealsHomeAndKeepsSelectionOnCancel() {
        render()
        open()
        query.performTextReplacement("launch agenda")
        query.performTextInputSelection(TextRange(2, 6))
        compose.runOnIdle { viewport = IntSize(399, 320) }
        val expanded = query.getUnclippedBoundsInRoot()
        drag(0.70f)
        val revealed = bodyPixel()
        assertTrue(revealed.red > 0.95f && revealed.green < 0.9f)
        assertTrue(query.getUnclippedBoundsInRoot().width < expanded.width)
        compose.runOnIdle { input.backCancelled() }
        assertEquals(expanded, query.getUnclippedBoundsInRoot())
        query.assertIsFocused().assertTextContains("launch agenda")
        query.assert(
            SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(2, 6)),
        )
        assertEquals(0, closes)
    }

    @Test
    fun programmaticOpenAndCloseKeepThePriorFrameUntilTheFadeBegins() {
        render()
        assertEquals(Color.Red, bodyPixel())
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { searching = true }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(Color.Red, bodyPixel())
        compose.mainClock.advanceTimeBy(300)
        assertEquals(Color.Blue, bodyPixel())
        compose.runOnIdle { searching = false }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(Color.Blue, bodyPixel())
        compose.mainClock.advanceTimeBy(300)
        assertEquals(Color.Red, bodyPixel())
    }

    @Test
    fun rtlContractionKeepsTheLogicalStartEdgeInPlace() {
        render(direction = LayoutDirection.Rtl)
        open()
        val expanded = query.getUnclippedBoundsInRoot()
        drag(0.45f)
        val dragged = query.getUnclippedBoundsInRoot()
        assertEquals(expanded.right, dragged.right)
        assertTrue(dragged.left > expanded.left)
        compose.runOnIdle { input.backCancelled() }
        assertEquals(expanded, query.getUnclippedBoundsInRoot())
    }

    @Test
    fun anExcludedHubLetsTheExistingBackOwnerHandleTheGesture() {
        render(searchOwnsBack = false)
        open()
        val expanded = query.getUnclippedBoundsInRoot()
        drag(0.65f)
        assertEquals(expanded, query.getUnclippedBoundsInRoot())
        compose.runOnIdle { input.backCompleted() }
        assertEquals(0, closes)
        assertEquals(1, otherBacks)
    }

    @Test
    fun aCoveredSearchPageCannotCompleteItsOldBackGesture() {
        render()
        open()
        val expanded = query.getUnclippedBoundsInRoot()
        drag(0.55f)
        assertTrue(query.getUnclippedBoundsInRoot().width < expanded.width)

        compose.runOnIdle { covered = true }
        compose.waitForIdle()
        compose.runOnIdle { input.backCompleted() }
        compose.runOnIdle { covered = false }
        query.assertIsDisplayed()
        assertEquals(expanded, query.getUnclippedBoundsInRoot())
        assertEquals(0, otherBacks)

        drag(0.55f)
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("entry").assertIsDisplayed()
        assertEquals(1, closes)
    }

    @Test
    fun coveringSearchDiscardsItsInProgressRewind() {
        render()
        open()
        val expanded = query.getUnclippedBoundsInRoot()
        compose.mainClock.autoAdvance = false
        try {
            drag(0.82f)
            assertTrue(query.getUnclippedBoundsInRoot().width < expanded.width)
            compose.runOnIdle { input.backCancelled() }
            compose.mainClock.advanceTimeBy(32)
            compose.waitForIdle()
            assertTrue(query.getUnclippedBoundsInRoot().width < expanded.width)

            compose.runOnIdle { covered = true }
            compose.mainClock.advanceTimeBy(32)
            compose.waitForIdle()
            compose.runOnIdle { covered = false }
            compose.mainClock.advanceTimeBy(32)
            compose.waitForIdle()
            assertEquals(expanded, query.getUnclippedBoundsInRoot())
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun zeroScaleClosesSearchOnlyWhenTheGestureCompletes() {
        reduced = true
        render()
        open()
        drag(0.75f)
        assertEquals(Color.Blue, bodyPixel())
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("entry").assertIsDisplayed()
        assertEquals(Color.Red, bodyPixel())
        assertEquals(1, closes)
    }

    @Test
    fun staleImeInsetsSuppressSeekingAndDeliveredBackClosesSearch() {
        render()
        open()
        compose.runOnIdle {
            val ime = WindowInsets.Type.ime()
            compose.activity.window.decorView.dispatchApplyWindowInsets(
                WindowInsets.Builder()
                    .setVisible(ime, true)
                    .setInsets(ime, Insets.of(0, 0, 0, 240))
                    .build(),
            )
        }
        val expanded = query.getUnclippedBoundsInRoot()
        drag(0.65f)
        assertEquals(expanded, query.getUnclippedBoundsInRoot())
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("entry").assertIsDisplayed()
        assertEquals(1, closes)
    }

    @Test
    fun imeVisibilityChangeDuringSearchEntryCompletesOnScheduleAndRewindsActiveBackDrag() {
        render()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { searching = true }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(80)
            compose.waitForIdle()
            assertFalse(checkNotNull(latestTransition).currentState)

            dispatchImeVisibility(visible = true)
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(WorkspaceSearchMotionMillis - 80L + 32L)
            compose.waitForIdle()
            assertTrue(
                "IME visibility change restarted the in-flight search entry transition",
                checkNotNull(latestTransition).currentState,
            )
            assertEquals(Color.Blue, bodyPixel())

            dispatchImeVisibility(visible = false)
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val expanded = query.getUnclippedBoundsInRoot()
            drag(0.55f)
            assertTrue(query.getUnclippedBoundsInRoot().width < expanded.width)

            dispatchImeVisibility(visible = true)
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(320)
            compose.waitForIdle()
            assertEquals(expanded, query.getUnclippedBoundsInRoot())
            assertEquals(0, closes)
            compose.runOnIdle { input.backCancelled() }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun dispatchImeVisibility(visible: Boolean) {
        compose.runOnIdle {
            val ime = WindowInsets.Type.ime()
            compose.activity.window.decorView.dispatchApplyWindowInsets(
                WindowInsets.Builder()
                    .setVisible(ime, visible)
                    .setInsets(ime, if (visible) Insets.of(0, 0, 0, 240) else Insets.NONE)
                    .build(),
            )
        }
    }

    private fun render(
        direction: LayoutDirection = LayoutDirection.Ltr,
        searchOwnsBack: Boolean = true,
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
                    WorkspaceSearchPane(
                        transition,
                        Modifier.size(viewport.width.dp, viewport.height.dp)
                            .background(Color.White)
                            .testTag("pane"),
                        toolbar = {
                            WorkspaceListSearchToolbar(
                                widthDp = viewport.width,
                                listWidth = null,
                                transition = it,
                                avatar = null,
                                searchBack = {},
                                field = { modifier, live ->
                                    if (live) {
                                        val text = remember { TextFieldState() }
                                        BasicTextField(text, modifier.testTag("query"))
                                    } else {
                                        Box(
                                            modifier
                                                .height(24.dp)
                                                .clickable { homePresses++ }
                                                .testTag("entry"),
                                        )
                                    }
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
    }

    private fun open() {
        assertEquals(Color.Red, bodyPixel())
        compose.runOnIdle { searching = true }
        query.assertIsDisplayed()
    }

    private fun drag(progress: Float) {
        compose.runOnIdle {
            input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
        }
        progress(progress)
    }

    private fun progress(progress: Float) {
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
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            if (compose.onAllNodesWithTag("entry").fetchSemanticsNodes().isNotEmpty()) {
                return compose.onNodeWithTag("entry").getUnclippedBoundsInRoot()
            }
        }
        error("Home did not become live after Back")
    }
}
