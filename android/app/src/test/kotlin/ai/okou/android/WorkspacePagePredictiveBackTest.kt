package ai.okou.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import org.junit.Assert.assertEquals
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
internal class WorkspacePagePredictiveBackTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
    private val back = DirectNavigationEventInput()
    private var page by mutableIntStateOf(0)
    private var hostWidth by mutableStateOf(400.dp)
    private var primary by mutableStateOf(Color.Green)

    @Test
    fun imageViewerKeepsPageGestureCompletionTimingAfterAShortDrag() {
        render(pageMotion = WorkspacePageMotion.ImageViewer)
        navigate(1)
        compose.runWithManualClock {
            drag(progress = 0.05f)
            compose.runOnIdle { back.backCompleted() }
            awaitLivePage(0)
            val releaseCenter = pixel(0.5f)
            assertTrue(
                "Expected exiting blue page on release frame, saw $releaseCenter",
                releaseCenter.blue > 0.75f,
            )

            advance(160)
            assertRed(pixel(0.5f))
            assertEquals(Color.Blue, pixel(0.85f))

            advance(96)
            assertEquals(Color.Red, pixel(0.5f))
            assertEquals(Color.Red, pixel(0.85f))
        }
    }

    @Test
    fun noOpBackReboundsAndAnotherGestureCanTakeOver() {
        render(allowPop = false)
        navigate(1)
        compose.runWithManualClock {
            drag(progress = 0.55f)
            awaitPixel(0.02f, ::isRed)
            compose.runOnIdle { back.backCompleted() }
            advanceFrame()
            assertRed(pixel(0.02f))
            drag(edge = NavigationEvent.EDGE_RIGHT, progress = 0.55f)
            assertRed(pixel(0.94f))
            assertRed(pixel(0.5f))
            assertEquals(Color.Blue, pixel(0.06f))
            compose.runOnIdle { back.backCancelled() }
        }
        compose.waitForIdle()
        assertEquals(Color.Blue, pixel(0.02f))
        tag("page-1").assertIsDisplayed()
    }

    @Test
    fun viewportAndThemeChangesUpdateTheLiveUnderlay() {
        render(useThemeColor = true)
        navigate(1)
        compose.runOnIdle { hostWidth = 399.dp }
        drag()
        val green = pixel(0.02f)
        assertTrue(
            "Expected green live underlay, saw $green",
            green.green > 0.75f && green.red < 0.1f,
        )
        compose.runOnIdle { back.backCancelled() }

        compose.runOnIdle { primary = Color.Yellow }
        drag()
        val yellow = pixel(0.02f)
        assertTrue(
            "Expected yellow live underlay, saw $yellow",
            yellow.red > 0.75f && yellow.green > 0.75f && yellow.blue < 0.1f,
        )
        compose.runOnIdle { back.backCancelled() }
    }

    @Test
    fun zeroProgressEdgeStartCommitStillSlidesSmoothlyBeforeRemoval() {
        render()
        navigate(1)
        compose.runWithManualClock {
            compose.runOnIdle {
                back.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
                Snapshot.sendApplyNotifications()
            }
            repeat(3) {
                advanceFrame()
                compose.waitForIdle()
            }
            tag("page-0", useUnmergedTree = true).assertExists()

            compose.runOnIdle {
                back.backCompleted()
                Snapshot.sendApplyNotifications()
            }
            var sawSlideMidFlight = false
            repeat(25) {
                advanceFrame()
                compose.waitForIdle()
                if (isRed(pixel(0.02f)) && pixel(0.85f) == Color.Blue) {
                    sawSlideMidFlight = true
                }
            }
            assertTrue("Expected zero-progress edge commit to slide smoothly", sawSlideMidFlight)
            advance(200)
            compose.waitForIdle()
            assertEquals(Color.Red, pixel(0.5f))
            tag("page-1", useUnmergedTree = true).assertDoesNotExist()
        }
    }

    private fun render(
        allowPop: Boolean = true,
        useThemeColor: Boolean = false,
        pageMotion: WorkspacePageMotion = WorkspacePageMotion.Standard,
    ) {
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(back) }
        compose.setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(background = Color.White, primary = primary),
            ) {
                val parent = if (page > 0) page - 1 else null
                OkouNavDisplay(
                    backStack = if (parent != null) listOf(parent, page) else listOf(page),
                    modifier =
                        Modifier.size(hostWidth, 320.dp).background(Color.White).testTag("host"),
                    transition = { from, to, _ ->
                        WorkspacePageTransition(
                            if (to > from) WorkspacePageDirection.Push
                            else WorkspacePageDirection.Pop,
                            pageMotion,
                        )
                    },
                    onBack =
                        if (parent != null) {
                            { if (allowPop) page = parent }
                        } else null,
                ) { entryPage ->
                    val color =
                        when (entryPage) {
                            0 ->
                                if (useThemeColor) MaterialTheme.colorScheme.primary else Color.Red
                            1 -> Color.Blue
                            else -> Color.Green
                        }
                    Box(Modifier.fillMaxSize().background(color).testTag("page-$entryPage"))
                }
            }
        }
    }

    private fun navigate(to: Int) {
        compose.runOnIdle { page = to }
        tag("page-$to").assertIsDisplayed()
    }

    private fun drag(edge: Int = NavigationEvent.EDGE_LEFT, progress: Float = 0.9f) {
        compose.runOnIdle {
            back.backStarted(NavigationEvent(swipeEdge = edge, progress = 0f))
            back.backProgressed(NavigationEvent(swipeEdge = edge, progress = progress))
        }
        if (!compose.mainClock.autoAdvance) advance(64)
        compose.waitForIdle()
    }

    private fun awaitLivePage(index: Int) {
        repeat(5) {
            advanceFrame()
            compose.waitForIdle()
            if (hasAny(hasTestTag("page-$index"))) return
        }
        error("Page $index did not become live after Back")
    }

    private fun pixel(x: Float): Color {
        val frame = tag("host").captureToImage().toPixelMap()
        return frame[(frame.width * x).toInt(), frame.height / 2]
    }

    private fun assertRed(color: Color) {
        assertTrue("Expected the red preview, saw $color", isRed(color))
    }

    private fun isRed(color: Color): Boolean =
        color.red > 0.75f && color.green < 0.1f && color.blue < 0.1f

    private fun awaitPixel(x: Float, matches: (Color) -> Boolean): Color {
        repeat(5) {
            val color = pixel(x)
            if (matches(color)) return color
            advanceFrame()
            compose.waitForIdle()
        }
        val color = pixel(x)
        assertTrue("Expected the transition at $x, saw $color", matches(color))
        return color
    }
}
