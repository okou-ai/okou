package ai.okou.android

import ai.okou.android.state.rememberWorkspacePageState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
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
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspacePageMotionTest {
    private val scale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = scale.floatValue
        }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))
    private val page = mutableStateOf(false)
    private val hostEnabled = mutableStateOf(true)
    private val homeFocus = FocusRequester()
    private val backs = mutableListOf<Boolean>()
    private var homeClicks = 0
    @Volatile private var activeDetail = false

    @Test
    fun pushMovesSourceAndTargetInOrderAndOnlyTargetOwnsInput() {
        render()
        val settled = checkNotNull(marker(detail = false))
        assertTrue(compose.runOnIdle { homeFocus.requestFocus() })
        withPausedClock {
            navigate(toDetail = true)
            assertUnderlayShifted(settled.center, left = true, label = "source underlay")
            compose.onNodeWithTag("home").assertDoesNotExist()
            assertFalse(compose.runOnIdle { homeFocus.requestFocus() })
            compose.onNodeWithTag("motion viewport").performTouchInput {
                click(Offset(1f, height / 2f))
            }
            compose.runOnIdle {
                compose.activity.onBackPressedDispatcher.onBackPressed()
                assertEquals(listOf(true), backs)
                assertEquals(0, homeClicks)
            }
            assertOpaqueRightOf(detail = true, settled.center, label = "opaque target")
            compose.onNodeWithTag("detail").assertExists()
            compose.mainClock.advanceTimeBy(250)
            val open = checkNotNull(marker(detail = true))
            assertEquals(settled.center, open.center)
            assertEquals(1f, open.strength, 0.02f)
        }
    }

    @Test
    fun rtlMirrorsThePathAndReversalKeepsTheCurrentFrame() =
        withRenderedMotion(LayoutDirection.Rtl) { settled ->
            navigate(toDetail = true)
            assertUnderlayShifted(settled.center, left = false, label = "RTL underlay")
            navigate(toDetail = false)
            val reversing = checkNotNull(marker(detail = false))
            assertTrue(reversing.center > settled.center)
            assertTrue(reversing.strength < 1f)
            compose.mainClock.advanceTimeBy(128)
            val returning = checkNotNull(marker(detail = false))
            assertTrue(
                "Expected the underlay to return toward $settled from $reversing, saw $returning",
                returning.center < reversing.center && returning.strength > reversing.strength,
            )
            compose.mainClock.advanceTimeBy(250)
            assertSettled(detail = false, expected = settled)
        }

    @Test
    fun reversingDuringTargetEnterReversesOpaqueTargetAndReturnsSource() =
        withRenderedMotion { settled ->
            navigate(toDetail = true)
            assertOpaqueRightOf(detail = true, settled.center, label = "opaque target")
            navigate(toDetail = false)
            val departingTarget = checkNotNull(marker(detail = true))
            assertTrue(departingTarget.center > settled.center)
            compose.mainClock.advanceTimeBy(32)
            val retreating = marker(detail = true)
            assertTrue(
                "Expected departing target to slide further right from $departingTarget, saw $retreating",
                retreating == null || retreating.center > departingTarget.center,
            )
            assertUnderlayShifted(settled.center, left = true, label = "returning source underlay")
            compose.mainClock.advanceTimeBy(250)
            assertSettled(detail = false, expected = settled)
        }

    @Test
    fun reversingAfterATitleUpdateKeepsTheLatestDepartingTitle() {
        data class Page(val depth: Int, val title: String)

        val stack = mutableStateOf(listOf(Page(0, "Batch")))
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                OkouNavDisplay(
                    backStack = stack.value,
                    modifier = Modifier.size(320.dp, 240.dp),
                    contentKey = { it.depth },
                    transition = { from, to ->
                        WorkspacePageTransition(
                            if (from.depth < to.depth) WorkspacePageDirection.Push
                            else WorkspacePageDirection.Pop,
                        )
                    },
                ) { current ->
                    Box(Modifier.fillMaxSize()) { Text(current.title) }
                }
            }
        }
        withPausedClock {
            fun show(vararg pages: Page) {
                compose.runOnIdle { stack.value = pages.toList() }
                pumpFrames(2)
            }
            show(Page(0, "Batch"), Page(1, "Draft"))
            compose.mainClock.advanceTimeBy(128)
            show(Page(0, "Batch"), Page(1, "Sent email"))
            text("Sent email").assertExists()
            show(Page(0, "Batch"))
            compose.mainClock.advanceTimeBy(32)
            text("Sent email", useUnmergedTree = true).assertExists()
            text("Draft", useUnmergedTree = true).assertDoesNotExist()
            compose.mainClock.advanceTimeBy(250)
            text("Sent email", useUnmergedTree = true).assertDoesNotExist()
            text("Batch").assertExists()
        }
    }

    @Test
    fun zeroScaleSettlesWithoutRetainingThePreviousPageAndRestoresMotion() =
        withRenderedMotion { settled ->
            compose.runOnIdle { scale.floatValue = 0f }
            navigate(toDetail = true)
            compose.mainClock.advanceTimeByFrame()
            assertSettled(detail = true, expected = Marker(settled.center, 1f))
            navigate(toDetail = false)
            compose.mainClock.advanceTimeByFrame()
            assertSettled(detail = false, expected = Marker(settled.center, 1f))
            resumeMotionAndCheck(detail = false, settled.center) { scale.floatValue = 1f }
            navigate(toDetail = true)
            assertUnderlayShifted(settled.center, left = true, label = "resumed source underlay")
        }

    @Test
    fun nestedHostDoesNotAnimateWhileParentPaneIsRetiring() {
        val parentDetail = mutableStateOf(false)
        val childDetail = mutableStateOf(false)
        var innerTransitions = 0
        compose.setContent {
            BooleanNavDisplay(parentDetail.value, modifier = Modifier.fillMaxSize()) { entryOuter ->
                if (!entryOuter) {
                    BooleanNavDisplay(
                        childDetail.value,
                        modifier = Modifier.fillMaxSize(),
                        onTransition = { innerTransitions++ },
                    ) { entryInner ->
                        Text(if (entryInner) "Child B" else "Child A")
                    }
                } else {
                    Text("Outer Detail")
                }
            }
        }
        text("Child A").assertExists()
        withPausedClock {
            compose.runOnIdle {
                parentDetail.value = true
                childDetail.value = true
            }
            pumpFrames(1)
            compose.mainClock.advanceTimeBy(48)
            text("Outer Detail").assertExists()
            text("Child A").assertDoesNotExist()
            text("Child B").assertDoesNotExist()
            assertEquals(0, innerTransitions)
            compose.mainClock.advanceTimeBy(250)
            text("Outer Detail").assertExists()
            assertEquals(0, innerTransitions)
        }
    }

    @Test
    fun retainedPageKeepsStateAcrossTransitionsAndClosedPageDiscardsStateOnDetach() {
        page.value = true
        val keepSaved = mutableStateOf(true)
        compose.setContent {
            val showing = page.value
            val saved = rememberWorkspacePageState()
            Column {
                PageToggle("toggle") {
                    if (showing && !keepSaved.value) saved.removeState("detail")
                    page.value = !showing
                }
                BooleanNavDisplay(showing, modifier = Modifier.fillMaxSize()) { entryShowing ->
                    if (entryShowing) {
                        saved.Content("detail", retain = { keepSaved.value || page.value }) {
                            var value by rememberSaveable { mutableIntStateOf(0) }
                            Text("Count $value", Modifier.clickable { value++ })
                        }
                    }
                }
            }
        }
        val toggle = compose.onNodeWithTag("toggle")
        fun roundTrip() =
            repeat(2) {
                toggle.performClick()
                compose.mainClock.advanceTimeBy(300)
                compose.waitForIdle()
            }
        text("Count 0").performClick()
        withPausedClock {
            // Reversible navigation retains saved state across mid-flight and settled return.
            toggle.performClick()
            compose.mainClock.advanceTimeBy(48)
            text("Count 1").assertDoesNotExist()
            toggle.performClick()
            compose.mainClock.advanceTimeBy(250)
            text("Count 1").assertExists()
            roundTrip()
            text("Count 1").assertExists()
            // Closing a page evicts its saved state once the exiting layer detaches.
            compose.runOnIdle { keepSaved.value = false }
            roundTrip()
            text("Count 0").assertExists()
        }
    }

    @Test
    fun exitingPageDeactivatesInteractiveEffectsAndDialogsWhileAnimatingOut() {
        var disposed = false
        var lateEffectFired = false
        var observedLifecycle: Lifecycle.State? = null
        val dialogVisible = mutableStateOf(true)
        val armed = mutableStateOf(false)
        compose.setContent {
            val detail = page.value
            Column {
                BooleanNavDisplay(detail, modifier = viewportModifier) { entryDetail ->
                    if (!entryDetail) {
                        val lifecycle = LocalLifecycleOwner.current.lifecycle
                        DisposableEffect(Unit) { onDispose { disposed = true } }
                        SideEffect { observedLifecycle = lifecycle.currentState }
                        LaunchedWhileInteractive(armed.value) {
                            if (armed.value) {
                                delay(100)
                                lateEffectFired = true
                            }
                        }
                        LiveDestinationBackHandler { backs += false }
                        if (LocalDestinationInteractive.current && dialogVisible.value) {
                            Dialog(onDismissRequest = {}) { Text("Outgoing dialog") }
                        }
                        MarkerDot(Color.Red)
                    } else {
                        LiveDestinationBackHandler { backs += true }
                        MarkerDot(Color.Blue)
                    }
                }
                PageToggle("change page") { page.value = !detail }
            }
        }
        val settled = checkNotNull(marker(detail = false))
        text("Outgoing dialog").assertExists()
        withPausedClock {
            compose.runOnIdle { armed.value = true }
            pumpFrames(3)
            compose.onNodeWithTag("change page").performClick()
            pumpFrames(2)
            assertFalse(disposed)
            assertEquals(Lifecycle.State.CREATED, observedLifecycle)
            text("Outgoing dialog").assertDoesNotExist()
            compose.runOnIdle {
                compose.activity.onBackPressedDispatcher.onBackPressed()
                assertEquals(listOf(true), backs)
            }
            assertUnderlayShifted(settled.center, left = true, label = "exiting source underlay")
            compose.mainClock.advanceTimeBy(250)
            compose.waitForIdle()
            assertTrue(disposed)
            assertFalse(lateEffectFired)
        }
    }

    @Test
    fun disabledHostSettlesImmediatelyAndResumesAnimatingWhenEnabled() {
        hostEnabled.value = false
        withRenderedMotion { settled ->
            navigate(toDetail = true)
            compose.mainClock.advanceTimeByFrame()
            assertSettled(detail = true, expected = Marker(settled.center, 1f))
            resumeMotionAndCheck(detail = true, settled.center) { hostEnabled.value = true }
            navigate(toDetail = false)
            assertOpaqueRightOf(detail = true, settled.center, label = "pop opaque exiting detail")
            compose.mainClock.advanceTimeBy(250)
            assertSettled(detail = false, expected = Marker(settled.center, 1f))
        }
    }

    private val viewportModifier =
        Modifier.size(320.dp, 240.dp).background(Color.White).testTag("motion viewport")

    @Composable
    private fun BooleanNavDisplay(
        detail: Boolean,
        modifier: Modifier = Modifier,
        enabled: Boolean = true,
        onTransition: () -> Unit = {},
        content: @Composable (Boolean) -> Unit,
    ) =
        OkouNavDisplay(
            backStack = if (detail) listOf(false, true) else listOf(false),
            modifier = modifier,
            enabled = enabled,
            transition = { _, to ->
                onTransition()
                WorkspacePageTransition(
                    if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
                )
            },
            content = content,
        )

    @Composable
    private fun MarkerDot(color: Color, modifier: Modifier = Modifier) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(Modifier.size(12.dp).background(color))
        }
    }

    @Composable
    private fun PageToggle(tag: String, onClick: () -> Unit) =
        Box(Modifier.size(48.dp).testTag(tag).clickable(onClick = onClick))

    private fun render(direction: LayoutDirection = LayoutDirection.Ltr) = compose.setContent {
        val detail = page.value
        MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                Column {
                    BooleanNavDisplay(
                        detail,
                        modifier = viewportModifier,
                        enabled = hostEnabled.value,
                    ) {
                        Page(it)
                    }
                    PageToggle("change page") { page.value = !detail }
                }
            }
        }
    }

    @Composable
    private fun Page(detail: Boolean) {
        val interactive = LocalDestinationInteractive.current
        LiveDestinationBackHandler { backs += detail }
        SideEffect { if (interactive) activeDetail = detail }
        val input =
            if (detail) Modifier
            else Modifier.focusRequester(homeFocus).focusable().clickable { homeClicks++ }
        MarkerDot(
            color = if (detail) Color.Blue else Color.Red,
            modifier = Modifier.then(input).testTag(if (detail) "detail" else "home"),
        )
    }

    private fun withRenderedMotion(
        direction: LayoutDirection = LayoutDirection.Ltr,
        block: (Marker) -> Unit,
    ) {
        render(direction)
        val settled = checkNotNull(marker(detail = false))
        withPausedClock { block(settled) }
    }

    private fun withPausedClock(block: () -> Unit) {
        compose.mainClock.autoAdvance = false
        try {
            block()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun text(value: String, useUnmergedTree: Boolean = false) =
        compose.onNodeWithText(value, useUnmergedTree = useUnmergedTree)

    private fun pumpFrames(count: Int) =
        repeat(count) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }

    private fun assertSettled(detail: Boolean, expected: Marker) {
        assertEquals(expected, marker(detail = detail))
        assertNull(marker(detail = !detail))
    }

    private fun assertUnderlayShifted(settledCenter: Float, left: Boolean, label: String) {
        val sample = markerInMotion(detail = false, settledCenter, expectDimmed = true)
        assertTrue(
            "Expected $label to parallax ${if (left) "left" else "right"} of $settledCenter, saw $sample",
            if (left) sample.center < settledCenter else sample.center > settledCenter,
        )
    }

    private fun assertOpaqueRightOf(detail: Boolean, center: Float, label: String) {
        val sample = markerInMotion(detail, center, expectDimmed = false)
        assertTrue(
            "Expected $label right of $center, saw $sample",
            sample.center > center && sample.strength > 0.98f,
        )
    }

    private fun resumeMotionAndCheck(detail: Boolean, center: Float, update: () -> Unit) {
        compose.runOnIdle(update)
        compose.waitForIdle()
        pumpFrames(1)
        assertEquals(Marker(center, 1f), marker(detail))
    }

    private fun navigate(toDetail: Boolean) {
        compose.onNodeWithTag("change page").performClick()
        repeat(6) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            if (activeDetail == toDetail) return
        }
        error("Expected detail=$toDetail, requested=${page.value}, active=$activeDetail")
    }

    private data class Marker(val center: Float, val strength: Float)

    private fun markerInMotion(
        detail: Boolean,
        settledCenter: Float,
        expectDimmed: Boolean = true,
    ): Marker {
        var last: Marker? = null
        repeat(16) {
            val sample = marker(detail)
            val strengthMatches = !expectDimmed || (sample != null && sample.strength < 0.99f)
            if (sample != null && sample.center != settledCenter && strengthMatches) return sample
            last = sample
            compose.mainClock.advanceTimeByFrame()
        }
        error("No intermediate frame for detail=$detail, settled center=$settledCenter, last=$last")
    }

    private fun marker(detail: Boolean): Marker? {
        val frame = compose.onNodeWithTag("motion viewport").captureToImage().toPixelMap()
        val samples =
            (0 until frame.width).mapNotNull { x ->
                val pixel = frame[x, frame.height / 2]
                val strength = (if (detail) pixel.blue else pixel.red) - pixel.green
                (x to strength).takeIf { strength > 0.05f }
            }
        return if (samples.isEmpty()) null
        else Marker(samples.map { it.first }.average().toFloat(), samples.maxOf { it.second })
    }
}
