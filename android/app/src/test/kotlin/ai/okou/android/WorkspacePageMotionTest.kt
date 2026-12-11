package ai.okou.android

import ai.okou.android.state.rememberWorkspacePageState
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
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
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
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
    private val viewport = mutableStateOf(IntSize(400, 800))
    private val homeFocus = FocusRequester()
    private val backs = mutableListOf<Boolean>()
    private var homeClicks = 0
    @Volatile private var activeDetail = false

    @Test
    fun pushMovesSourceAndTargetInOrderAndOnlyTargetOwnsInput() {
        render()
        val settled = checkNotNull(marker(detail = false))
        assertTrue(compose.runOnIdle { homeFocus.requestFocus() })
        compose.mainClock.autoAdvance = false
        try {
            navigate(toDetail = true)
            val exiting = markerInMotion(detail = false, settled.center)
            assertTrue(
                "Expected the source to exit left of $settled, saw $exiting",
                exiting.center < settled.center,
            )
            assertNull(marker(detail = true))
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

            val entering = markerInMotion(detail = true, settled.center)
            assertNull(marker(detail = false))
            assertTrue(
                "Expected the target to enter right of $settled, saw $entering",
                entering.center > settled.center,
            )
            compose.onNodeWithTag("detail").assertExists()
            compose.mainClock.advanceTimeBy(250)
            val open = checkNotNull(marker(detail = true))
            assertEquals(settled.center, open.center)
            assertEquals(1f, open.strength, 0.02f)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun phoneContextualHubAndConnectorDetailPushThenPopInOrder() {
        val pane = mutableStateOf(WorkspacePhonePane.Detail)
        renderContextualConnectorPanes(pane)
        val center = checkNotNull(marker(detail = false)).center
        compose.mainClock.autoAdvance = false
        try {
            val path =
                listOf(
                    WorkspacePhonePane.ContextualHub to WorkspacePageDirection.Push,
                    WorkspacePhonePane.HubDetail to WorkspacePageDirection.Push,
                    WorkspacePhonePane.ContextualHub to WorkspacePageDirection.Pop,
                    WorkspacePhonePane.Detail to WorkspacePageDirection.Pop,
                )
            for ((destination, direction) in path) {
                compose.runOnIdle { pane.value = destination }
                val directory = destination == WorkspacePhonePane.ContextualHub
                val entering = markerInMotion(detail = directory, center)
                assertTrue(
                    "Expected $destination to enter in $direction from $entering toward $center",
                    (entering.center - center) * direction.sign > 0f,
                )
                compose.mainClock.advanceTimeBy(250)
                assertEquals(Marker(center, 1f), marker(detail = directory))
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun phoneContextualPushReversesInRtlAndSettlesDirectlyAtZeroScale() {
        val pane = mutableStateOf(WorkspacePhonePane.Detail)
        renderContextualConnectorPanes(pane, LayoutDirection.Rtl)
        val settled = checkNotNull(marker(detail = false))
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { pane.value = WorkspacePhonePane.ContextualHub }
            val entering = markerInMotion(detail = true, settled.center)
            assertTrue(entering.center < settled.center)
            compose.mainClock.advanceTimeBy(48)

            compose.runOnIdle { pane.value = WorkspacePhonePane.Detail }
            compose.mainClock.advanceTimeByFrame()
            val reversing = checkNotNull(marker(detail = true))
            assertTrue(reversing.center < settled.center)
            compose.mainClock.advanceTimeBy(32)
            val fading = checkNotNull(marker(detail = true))
            assertTrue(fading.center <= reversing.center)
            assertTrue(fading.strength < reversing.strength)
            compose.mainClock.advanceTimeBy(250)
            assertEquals(settled, marker(detail = false))

            compose.runOnIdle { scale.floatValue = 0f }
            compose.runOnIdle { pane.value = WorkspacePhonePane.ContextualHub }
            compose.mainClock.advanceTimeUntil(100) { activeDetail }
            assertNull(
                "The retiring detail should be gone on the first directory frame",
                marker(false),
            )
            assertEquals(settled, marker(detail = true))
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun rtlMirrorsThePathAndReversalKeepsTheCurrentFrame() {
        render(LayoutDirection.Rtl)
        val settled = checkNotNull(marker(detail = false))
        compose.mainClock.autoAdvance = false
        try {
            navigate(toDetail = true)
            val exiting = markerInMotion(detail = false, settled.center)
            assertTrue(
                "Expected the RTL source to exit right of $settled, saw $exiting",
                exiting.center > settled.center,
            )

            navigate(toDetail = false)
            val reversing = checkNotNull(marker(detail = false))
            assertTrue(reversing.center > settled.center)
            assertTrue(reversing.strength < 1f)
            compose.mainClock.advanceTimeBy(48)
            val returning = checkNotNull(marker(detail = false))
            assertTrue(
                "Expected the source to return toward $settled from $reversing, saw $returning",
                returning.center < reversing.center && returning.strength > reversing.strength,
            )
            compose.mainClock.advanceTimeBy(250)
            assertEquals(settled, marker(detail = false))
            assertNull(marker(detail = true))
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun reversingDuringTargetEnterFadesOutTargetSnapshotAndReturnsSource() {
        render()
        val settled = checkNotNull(marker(detail = false))
        compose.mainClock.autoAdvance = false
        try {
            navigate(toDetail = true)
            markerInMotion(detail = true, settled.center)
            compose.mainClock.advanceTimeBy(64)
            val entering = checkNotNull(marker(detail = true))
            assertNull(marker(detail = false))
            assertTrue(
                "Expected target to enter right of $settled, saw $entering",
                entering.center > settled.center && entering.strength < 0.99f,
            )

            navigate(toDetail = false)
            val departingTarget = checkNotNull(marker(detail = true))
            assertTrue(departingTarget.center > settled.center)
            compose.mainClock.advanceTimeBy(32)
            val fadingTarget = checkNotNull(marker(detail = true))
            assertTrue(
                "Expected departing target to fade from $departingTarget, saw $fadingTarget",
                fadingTarget.strength < departingTarget.strength,
            )
            val returningSource = markerInMotion(detail = false, settled.center)
            assertTrue(
                "Expected source to return from left of $settled, saw $returningSource",
                returningSource.center < settled.center,
            )
            compose.mainClock.advanceTimeBy(250)
            assertEquals(settled, marker(detail = false))
            assertNull(marker(detail = true))
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun reversingAfterATitleUpdateKeepsTheLatestDepartingTitle() {
        data class Page(val depth: Int, val title: String)

        val active = mutableStateOf(Page(0, "Batch"))
        var observed: WorkspacePageFrame<Page>? = null
        compose.setContent {
            val frame =
                rememberWorkspacePageFrame(
                    active.value,
                    viewport.value,
                    pageKey = { it.depth },
                    transition = { from, to ->
                        val direction =
                            if (from.depth < to.depth) WorkspacePageDirection.Push
                            else WorkspacePageDirection.Pop
                        WorkspacePageTransition(direction, WorkspacePageMotion.Compact)
                    },
                )
            SideEffect { observed = frame }
            Column {
                Text(frame.target.title)
                frame.outgoing?.let { Text("Departing: ${it.title}") }
            }
        }
        compose.mainClock.autoAdvance = false
        try {
            fun show(page: Page) {
                compose.runOnIdle { active.value = page }
                repeat(2) {
                    compose.mainClock.advanceTimeByFrame()
                    compose.waitForIdle()
                }
            }

            show(Page(1, "Draft"))
            val push = compose.runOnIdle { checkNotNull(observed?.segment) }
            compose.mainClock.advanceTimeUntil(400) { push.progress.value >= 0.5f }
            show(Page(1, "Sent email"))
            assertTrue(compose.runOnIdle { observed?.segment === push })
            compose.onNodeWithText("Sent email").assertExists()
            compose.onNodeWithText("Departing: Batch").assertExists()

            show(Page(0, "Batch"))
            assertTrue(
                "Back should reverse the existing transition",
                compose.runOnIdle { observed?.segment === push },
            )
            compose.onNodeWithText("Departing: Sent email").assertExists()
            compose.mainClock.advanceTimeBy(200)
            compose.onNodeWithText("Departing: Sent email").assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun resizeAndZeroScaleSettleWithoutRetainingThePreviousPage() {
        render()
        val center = checkNotNull(marker(detail = false)).center
        compose.mainClock.autoAdvance = false
        try {
            navigate(toDetail = true)
            compose.mainClock.advanceTimeBy(32)
            checkNotNull(marker(detail = false))
            compose.runOnIdle { viewport.value = IntSize(800, 400) }
            compose.mainClock.advanceTimeByFrame()
            assertNull(marker(detail = false))
            assertEquals(Marker(center, 1f), marker(detail = true))

            compose.runOnIdle { scale.floatValue = 0f }
            navigate(toDetail = false)
            compose.mainClock.advanceTimeByFrame()
            assertNull(marker(detail = true))
            assertEquals(Marker(center, 1f), marker(detail = false))

            compose.runOnIdle { scale.floatValue = 1f }
            compose.waitForIdle()
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertEquals(Marker(center, 1f), marker(detail = false))
            navigate(toDetail = true)
            val exitingAfterResume = markerInMotion(detail = false, center)
            assertTrue(exitingAfterResume.center < center)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun fadeThroughKeepsBothPagesAtTheSameHorizontalPosition() {
        render(pageMotion = WorkspacePageMotion.FadeThrough)
        val center = checkNotNull(marker(detail = false)).center
        compose.mainClock.autoAdvance = false
        try {
            navigate(toDetail = true)
            val exiting = markerInMotion(detail = false, center, translates = false)
            assertEquals(center, exiting.center)
            assertNull(marker(detail = true))
            compose.onNodeWithTag("home").assertDoesNotExist()

            val entering = markerInMotion(detail = true, center, translates = false)
            assertEquals(center, entering.center)
            assertNull(marker(detail = false))

            navigate(toDetail = false)
            compose.mainClock.advanceTimeBy(250)
            assertEquals(Marker(center, 1f), marker(detail = false))
            assertNull(marker(detail = true))
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun fadeThroughReversesSmoothlyMidFlightWithoutHorizontalShift() {
        render(pageMotion = WorkspacePageMotion.FadeThrough)
        val center = checkNotNull(marker(detail = false)).center
        compose.mainClock.autoAdvance = false
        try {
            navigate(toDetail = true)
            val exiting = markerInMotion(detail = false, center, translates = false)
            assertEquals(center, exiting.center)
            assertTrue(exiting.strength < 0.99f)

            navigate(toDetail = false)
            val reversing = checkNotNull(marker(detail = false))
            assertEquals(center, reversing.center)
            assertTrue(reversing.strength < 1f)
            compose.mainClock.advanceTimeBy(48)
            val returning = checkNotNull(marker(detail = false))
            assertEquals(center, returning.center)
            assertTrue(
                "Expected fade-through reversal to restore strength from $reversing, saw $returning",
                returning.strength > reversing.strength,
            )
            compose.mainClock.advanceTimeBy(250)
            assertEquals(Marker(center, 1f), marker(detail = false))
            assertNull(marker(detail = true))
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun nestedHostDoesNotAnimateWhileParentPaneIsRetiring() {
        val parentDetail = mutableStateOf(false)
        val childDetail = mutableStateOf(false)
        var innerTransitions = 0
        compose.setContent {
            val outer = parentDetail.value
            WorkspacePageHost(
                outer,
                viewport.value,
                Modifier.fillMaxSize(),
                direction = { _, to ->
                    if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop
                },
            ) {
                if (!outer) {
                    val inner = childDetail.value
                    WorkspacePageHost(
                        inner,
                        viewport.value,
                        Modifier.fillMaxSize(),
                        direction = { _, to ->
                            innerTransitions++
                            if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop
                        },
                    ) {
                        Text(if (inner) "Child B" else "Child A")
                    }
                } else {
                    Text("Outer Detail")
                }
            }
        }
        compose.onNodeWithText("Child A").assertExists()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                parentDetail.value = true
                childDetail.value = true
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(48)
            compose.onNodeWithText("Outer Detail").assertExists()
            compose.onNodeWithText("Child A").assertDoesNotExist()
            compose.onNodeWithText("Child B").assertDoesNotExist()
            assertEquals(0, innerTransitions)
            compose.mainClock.advanceTimeBy(250)
            compose.onNodeWithText("Outer Detail").assertExists()
            assertEquals(0, innerTransitions)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun retainedPageKeepsStateAcrossTransitionsAndClosedPageDiscardsStateImmediately() {
        page.value = true
        val keepSaved = mutableStateOf(true)
        compose.setContent {
            val showing = page.value
            val saved = rememberWorkspacePageState()
            Column {
                Box(
                    Modifier.size(48.dp).testTag("toggle").clickable {
                        if (showing && !keepSaved.value) saved.removeState("detail")
                        page.value = !showing
                    },
                )
                WorkspacePageHost(
                    showing,
                    viewport.value,
                    Modifier.fillMaxSize(),
                    direction = { _, to ->
                        if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop
                    },
                ) {
                    if (showing) {
                        saved.Content("detail", retain = { keepSaved.value || page.value }) {
                            var value by rememberSaveable { mutableIntStateOf(0) }
                            Text("Count $value", Modifier.clickable { value++ })
                        }
                    }
                }
            }
        }
        val toggle = compose.onNodeWithTag("toggle")
        compose.onNodeWithText("Count 0").performClick()
        compose.mainClock.autoAdvance = false
        try {
            // Reversible navigation retains saved state across mid-flight return.
            toggle.performClick()
            compose.mainClock.advanceTimeBy(48)
            compose.onNodeWithText("Count 1").assertDoesNotExist()
            toggle.performClick()
            compose.mainClock.advanceTimeBy(250)
            compose.onNodeWithText("Count 1").assertExists()

            // Closing a page discards its saved state immediately on exit.
            compose.runOnIdle { keepSaved.value = false }
            toggle.performClick()
            compose.mainClock.advanceTimeBy(48)
            toggle.performClick()
            compose.mainClock.advanceTimeBy(250)
            compose.onNodeWithText("Count 0").assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun exitingPageDisposesEffectsAndDialogsImmediatelyWhileSnapshotAnimatesOut() {
        var disposed = false
        var lateEffectFired = false
        var sideEffectCount = 0
        val dialogVisible = mutableStateOf(true)
        val armed = mutableStateOf(false)
        val sharedState = mutableStateOf("Source")
        compose.setContent {
            val detail = page.value
            Column {
                WorkspacePageHost(
                    target = detail,
                    viewport = viewport.value,
                    modifier =
                        Modifier.size(320.dp, 240.dp)
                            .background(Color.White)
                            .testTag("motion viewport"),
                    direction = { _, to ->
                        if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop
                    },
                ) {
                    if (!detail) {
                        DisposableEffect(Unit) { onDispose { disposed = true } }
                        SideEffect { sideEffectCount++ }
                        LaunchedEffect(armed.value) {
                            if (armed.value) {
                                delay(100)
                                lateEffectFired = true
                            }
                        }
                        BackHandler { backs += false }
                        if (dialogVisible.value) {
                            Dialog(onDismissRequest = {}) { Text("Outgoing dialog") }
                        }
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Box(Modifier.size(12.dp).background(Color.Red))
                            Text(sharedState.value)
                        }
                    } else {
                        BackHandler { backs += true }
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Box(Modifier.size(12.dp).background(Color.Blue))
                        }
                    }
                }
                Box(
                    Modifier.size(48.dp).testTag("change page").clickable {
                        sharedState.value = "Mutated"
                        page.value = !detail
                    },
                )
            }
        }
        val settled = checkNotNull(marker(detail = false))
        compose.onNodeWithText("Outgoing dialog").assertExists()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { armed.value = true }
            repeat(3) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            val countBeforeExit = sideEffectCount
            compose.onNodeWithTag("change page").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertTrue(disposed)
            assertEquals(countBeforeExit, sideEffectCount)
            compose.onNodeWithText("Outgoing dialog").assertDoesNotExist()
            compose.runOnIdle {
                sharedState.value = "Mutated mid-flight"
                compose.activity.onBackPressedDispatcher.onBackPressed()
                assertEquals(listOf(true), backs)
            }
            val exiting = markerInMotion(detail = false, settled.center)
            assertTrue(exiting.center < settled.center)
            compose.mainClock.advanceTimeBy(250)
            assertFalse(lateEffectFired)
            assertEquals(countBeforeExit, sideEffectCount)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun disabledHostSkipsSnapshotsAndResumesAnimatingWhenEnabled() {
        hostEnabled.value = false
        render()
        val center = checkNotNull(marker(detail = false)).center
        compose.mainClock.autoAdvance = false
        try {
            navigate(toDetail = true)
            compose.mainClock.advanceTimeByFrame()
            assertNull(marker(detail = false))
            assertEquals(Marker(center, 1f), marker(detail = true))

            compose.runOnIdle { hostEnabled.value = true }
            compose.waitForIdle()
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertEquals(Marker(center, 1f), marker(detail = true))

            navigate(toDetail = false)
            val exiting = markerInMotion(detail = true, center)
            assertTrue(
                "Expected pop to slide exiting detail right of $center, saw $exiting",
                exiting.center > center,
            )
            compose.mainClock.advanceTimeBy(250)
            assertEquals(Marker(center, 1f), marker(detail = false))
            assertNull(marker(detail = true))
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun renderContextualConnectorPanes(
        pane: MutableState<WorkspacePhonePane>,
        direction: LayoutDirection = LayoutDirection.Ltr,
    ) {
        compose.setContent {
            val directory = pane.value == WorkspacePhonePane.ContextualHub
            SideEffect { activeDetail = directory }
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                WorkspaceTwoPaneLayout(
                    listWidth = null,
                    showList = directory,
                    showDetail = !directory,
                    contextualHub = directory,
                    hubDetail = pane.value == WorkspacePhonePane.HubDetail,
                    composerKey = "draft",
                    modifier =
                        Modifier.size(320.dp, 240.dp)
                            .background(Color.White)
                            .testTag("motion viewport"),
                    list = { modifier ->
                        Box(modifier, contentAlignment = Alignment.Center) {
                            Box(Modifier.size(12.dp).background(Color.Blue))
                        }
                    },
                    detail = { modifier ->
                        Box(modifier, contentAlignment = Alignment.Center) {
                            Box(Modifier.size(12.dp).background(Color.Red))
                        }
                    },
                )
            }
        }
    }

    private fun render(
        direction: LayoutDirection = LayoutDirection.Ltr,
        pageMotion: WorkspacePageMotion = WorkspacePageMotion.Standard,
    ) {
        compose.setContent {
            val detail = page.value
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                Column {
                    WorkspacePageHost(
                        target = detail,
                        viewport = viewport.value,
                        modifier =
                            Modifier.size(320.dp, 240.dp)
                                .background(Color.White)
                                .testTag("motion viewport"),
                        enabled = hostEnabled.value,
                        transition = { _, to ->
                            WorkspacePageTransition(
                                if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
                                pageMotion,
                            )
                        },
                    ) {
                        Page(detail)
                    }
                    Box(
                        Modifier.size(48.dp).testTag("change page").clickable {
                            page.value = !detail
                        },
                    )
                }
            }
        }
    }

    @Composable
    private fun Page(detail: Boolean) {
        BackHandler { backs += detail }
        SideEffect { activeDetail = detail }
        val input =
            if (detail) Modifier
            else Modifier.focusRequester(homeFocus).focusable().clickable { homeClicks++ }
        Box(
            Modifier.fillMaxSize().then(input).testTag(if (detail) "detail" else "home"),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(12.dp).background(if (detail) Color.Blue else Color.Red))
        }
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
        translates: Boolean = true,
    ): Marker {
        var last: Marker? = null
        repeat(16) {
            val sample = marker(detail)
            if (
                sample != null &&
                    (sample.center != settledCenter) == translates &&
                    sample.strength < 0.99f
            ) {
                return sample
            }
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
