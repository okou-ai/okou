package ai.okou.android

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Transition
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import androidx.compose.ui.unit.width
import androidx.navigationevent.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspaceSearchPredictiveBackTest : ComposeRuleFixture {
    private val motion = TestMotionDurationScale()
    @get:Rule
    override val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    private val input = DirectNavigationEventInput()

    private var searching by mutableStateOf(false)

    private var covered by mutableStateOf(false)

    private var viewport by mutableStateOf(IntSize(400, 320))

    private var closes = 0

    private var homePresses = 0

    private var otherBacks = 0

    private var latestTransition: Transition<Boolean>? = null

    private val query
        get() = tag("query")

    @Test
    fun cancellingBackKeepsTheSearchFieldTouchableDuringRewind() {
        render()
        query.assertIsNotFocused()
        compose.runWithManualClock {
            drag(0.26f)
            back { backCancelled() }
            step()
            unmergedTag("avatar").assertExists()
            query.performTouchInput { click() }
        }
        query.assertIsFocused()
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

        updateAndSettle { covered = true }
        back { backCompleted() }
        compose.runOnIdle { covered = false }
        query.assertIsDisplayed()
        assertEquals(expanded, queryBounds())
        assertEquals(0, otherBacks)

        drag(0.55f)
        completeAndAssertClosed()
    }

    @Test
    fun zeroScaleClosesSearchOnlyWhenTheGestureCompletes() {
        motion.scaleFactor = 0f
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

    private fun step(millis: Long? = null) {
        if (millis == null) advanceFrame() else advance(millis)
        compose.waitForIdle()
    }

    private fun queryBounds() = query.bounds()

    private fun back(action: DirectNavigationEventInput.() -> Unit) = onIdle { input.action() }

    private fun completeAndAssertClosed() {
        back { backCompleted() }
        assertDisplayedWithout(tag("avatar"), query)
        assertEquals(1, closes)
    }

    private fun dispatchImeVisibility(visible: Boolean) = compose.runOnIdle {
        dispatchImeInsets(compose.activity.window.decorView, if (visible) 240 else 0, visible)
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
                    val ownsBack = searching && searchOwnsBack
                    val transition =
                        rememberWorkspaceSearchTransition(searching, ownsBack) {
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
        if (start)
            onIdle { input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT)) }
        compose.runOnIdle {
            val event = NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = progress)
            input.backProgressed(event)
        }
        if (!compose.mainClock.autoAdvance) advance(48)
        compose.waitForIdle()
    }

    private fun bodyPixel(): Color {
        val frame = tag("pane").pixels()
        return frame[frame.width / 2, frame.height * 3 / 4]
    }
}
