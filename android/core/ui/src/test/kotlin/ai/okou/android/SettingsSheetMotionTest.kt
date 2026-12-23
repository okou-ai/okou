package ai.okou.android

import android.app.Dialog
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedDispatcher
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h820dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsSheetMotionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val parentScroll = ScrollState(0)
    private val childScroll = ScrollState(0)
    private var open by mutableStateOf(true)
    private var depth by mutableIntStateOf(0)
    private var dismissible by mutableStateOf(true)
    private var discardAllowed = false
    private var backs = 0
    private var dismisses = 0
    private var keyboardHides = 0
    private var confirmations = 0
    private var parentEffects = 0
    private val lifecycles = mutableMapOf<Int, Lifecycle>()
    private val interactiveStates = mutableMapOf<Int, Boolean>()
    private val mountCounts = mutableMapOf<Int, Int>()

    @Test
    fun phoneBottomSheetShrinkAndGrowKeepHeadingAnchoredToSheetTop() =
        assertShrinkAndGrow(
            tag = "animated-sheet",
            anchorLabel = "Phone sheet bottom must remain anchored",
            headingLabel = "Heading must stay anchored to sheet top",
            anchorFor = { _, bounds -> bounds.bottom },
            verifySettled = { tallHeight, restingAnchor, shortBounds, regrownBounds ->
                assertDpClose(
                    "Settled sheet bottom must stay anchored",
                    restingAnchor,
                    shortBounds.bottom,
                    1.dp,
                )
                assertDpClose(
                    "Regrown height must match original",
                    tallHeight,
                    regrownBounds.height,
                    1.dp,
                )
            },
        )

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideCenteredDialogShrinkAndGrowKeepHeadingTopAlignedWhileCardStaysCentered() {
        val density = compose.density
        assertShrinkAndGrow(
            tag = "centered-sheet",
            anchorLabel = "Dialog card must stay vertically centered",
            headingLabel = "Dialog heading must stay top-aligned",
            anchorFor = { sheet, _ ->
                with(density) {
                    val rect = sheet.fetchSemanticsNode().boundsInWindow
                    ((rect.top + rect.bottom) / 2f).toDp()
                }
            },
        )
    }

    @Test
    fun footerlessAnimatedShrinkDrawsDepartingLowerBodyDuringExitFade() {
        val detail = mutableStateOf(false)
        setTwoPageSheet(detail = detail, tag = "shrink-body-sheet") { entryDetail ->
            if (entryDetail) {
                ColorBox(80.dp, Color.Green)
            } else {
                Column(Modifier.fillMaxWidth()) {
                    ColorBox(80.dp, Color.Blue)
                    ColorBox(180.dp, Color.Red, tag = "departing-lower")
                }
            }
        }
        val sheet = compose.onNodeWithTag("shrink-body-sheet")
        val probe = probePoint(sheet, "departing-lower", topOffset = 40.dp)
        compose.withManualClock {
            trigger { detail.value = true }
            // Frame 1 launches animateTo, Frame 2 enters Workflow at t=0ms, Frame 3 is ~16ms into
            // the 72ms exit fade while the outer sheet is actively shrinking.
            compose.drawFrames(3)
            compose.onNodeWithText("Workflow").assertExists()
            compose.onNodeWithText("Options").assertDoesNotExist()
            val sample = sheet.probePixel(probe)
            assertTrue(
                "Expected departing lower red body to remain visible during 72ms exit fade, saw $sample",
                sample.red > sample.green + 0.15f && sample.red > sample.blue + 0.15f,
            )
        }
    }

    @Test
    fun pinnedFooterStillClipsDepartingLowerBodyDuringAnimatedShrink() {
        val detail = mutableStateOf(false)
        setTwoPageSheet(
            detail = detail,
            tag = "footer-body-sheet",
            detailTitle = "Connectors",
            actions = { ColorBox(48.dp, Color.Blue, tag = "pinned-footer") },
            pinActions = true,
        ) { entryDetail ->
            if (entryDetail) {
                ColorBox(80.dp, Color.Green)
            } else {
                Column(Modifier.fillMaxWidth()) {
                    ColorBox(80.dp, Color.Green)
                    ColorBox(180.dp, Color.Red)
                }
            }
        }
        val sheet = compose.onNodeWithTag("footer-body-sheet")
        compose.withManualClock {
            trigger { detail.value = true }
            compose.drawFrames(3)
            compose.onNodeWithText("Connectors").assertExists()
            compose.onNodeWithText("Options").assertDoesNotExist()
            val sample = sheet.probePixel(probePoint(sheet, "pinned-footer"))
            assertTrue(
                "Expected pinned blue footer to stay unoccluded by departing red body, saw $sample",
                sample.blue > 0.8f && sample.red < 0.1f,
            )
        }
    }

    @Test
    fun pagedHeaderSlidesRootHeadingPastItsRestingEdgeAndClipsStationaryBackTitle() {
        val page = mutableIntStateOf(0)
        setPagedSheet(
            page = { page.intValue },
            pageDepth = { it },
            title = {
                when (it) {
                    0 -> "MMMMMMMMMM"
                    1 -> "WWWWWWWWWW"
                    else -> "Accounts"
                }
            },
            tag = "header-clip-sheet",
            onBack = { depth -> if (depth > 0) ({ page.intValue = depth - 1 }) else null },
        ) {
            Box(Modifier.fillMaxWidth().height(120.dp))
        }
        val sheet = compose.onNodeWithTag("header-clip-sheet")
        val density = compose.density
        // Just before the title's 32 dp resting edge, where a slide of up to 20 dp takes it.
        val startInsetX = with(density) { 18.dp.roundToPx()..31.dp.roundToPx() }
        val backGapX = with(density) { 54.dp.roundToPx()..62.dp.roundToPx() }
        val headerY = with(density) { 6.dp.roundToPx()..42.dp.roundToPx() }
        val restingPixels = sheet.captureToImage().toPixelMap()
        val background = restingPixels[startInsetX.first, headerY.first]
        fun assertInk(
            message: String,
            xRange: IntRange,
            expected: Boolean,
            pixels: PixelMap = sheet.captureToImage().toPixelMap(),
        ) {
            val visible = headerY.any { y ->
                xRange.any { x ->
                    val c = pixels[x, y]
                    abs(c.red - background.red) +
                        abs(c.green - background.green) +
                        abs(c.blue - background.blue) > 0.08f
                }
            }
            assertEquals(message, expected, visible)
        }
        assertInk(
            "The space before a resting title should match sheet background",
            startInsetX,
            false,
            restingPixels,
        )
        compose.withManualClock {
            trigger { page.intValue = 1 }
            // Frame 1 launches animateTo, Frame 2 is t=0ms, Frame 3 is ~16ms, Frame 4 is ~32ms
            // (~8dp leftward slide past the resting edge while alpha is still ~0.65).
            compose.drawFrames(4)
            compose.onNodeWithText("WWWWWWWWWW").assertExists()
            compose.onNodeWithText("MMMMMMMMMM").assertDoesNotExist()
            assertInk(
                "Departing root heading should slide past its resting edge without inner clipping",
                startInsetX,
                true,
            )
            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
            assertInk(
                "Gap between Back arrow and title should match background at rest",
                backGapX,
                false,
            )
            trigger { page.intValue = 2 }
            compose.drawFrames(4)
            compose.onNodeWithText("Accounts").assertExists()
            compose.onNodeWithText("WWWWWWWWWW").assertDoesNotExist()
            assertInk(
                "Title transitioning beside stationary Back must stay clipped out of the Back button slot",
                backGapX,
                false,
            )
        }
    }

    private fun assertShrinkAndGrow(
        tag: String,
        anchorLabel: String,
        headingLabel: String,
        anchorFor: (SemanticsNodeInteraction, DpRect) -> Dp,
        verifySettled: (Dp, Dp, DpRect, DpRect) -> Unit = { _, _, _, _ -> },
    ) {
        val detail = mutableStateOf(false)
        setTwoPageSheet(detail = detail, tag = tag) { entryDetail ->
            Box(Modifier.fillMaxWidth().height(if (entryDetail) 80.dp else 260.dp))
        }
        val sheet = compose.onNodeWithTag(tag)
        val optionsHeading = compose.onNodeWithText("Options")
        val workflowHeading = compose.onNodeWithText("Workflow")
        val tallBounds = sheet.getUnclippedBoundsInRoot()
        val tallHeight = tallBounds.height
        val restingAnchor = anchorFor(sheet, tallBounds)
        val headingOffset = optionsHeading.getUnclippedBoundsInRoot().top - tallBounds.top
        compose.withManualClock {
            fun sample(
                phase: String,
                entering: SemanticsNodeInteraction,
                departing: SemanticsNodeInteraction,
                update: () -> Unit,
            ): Pair<List<Dp>, DpRect> {
                trigger(update)
                compose.drawFrame()
                val heights =
                    List(6) {
                        compose.drawFrame()
                        departing.assertDoesNotExist()
                        val bounds = sheet.getUnclippedBoundsInRoot()
                        assertDpClose(
                            "$anchorLabel while $phase",
                            restingAnchor,
                            anchorFor(sheet, bounds),
                            1.dp,
                        )
                        assertDpClose(
                            "$headingLabel while $phase",
                            headingOffset,
                            entering.getUnclippedBoundsInRoot().top - bounds.top,
                            1.dp,
                        )
                        bounds.height
                    }
                // The height follows the disclosure spring, which has no fixed end; this is well
                // past it.
                compose.mainClock.advanceTimeBy(1_000)
                compose.waitForIdle()
                return heights to sheet.getUnclippedBoundsInRoot()
            }
            // Frame 1 recomposes SettingsSheet and launches SeekableTransitionState.animateTo;
            // Frame 2 is the first rendered frame where Workflow enters and size animation starts.
            val (shrinkHeights, shortBounds) =
                sample("shrinking", workflowHeading, optionsHeading) { detail.value = true }
            val shortHeight = shortBounds.height
            assertTrue(
                "Expected sheet to shrink: $tallHeight -> $shortHeight",
                shortHeight < tallHeight,
            )
            assertTrue(
                "Expected intermediate shrinking height between $shortHeight and $tallHeight, saw $shrinkHeights",
                shrinkHeights.any { it < tallHeight - 2.dp && it > shortHeight + 2.dp },
            )
            val (growHeights, regrownBounds) =
                sample("growing", optionsHeading, workflowHeading) { detail.value = false }
            assertTrue(
                "Expected intermediate growing height between $shortHeight and $tallHeight, saw $growHeights",
                growHeights.any { it > shortHeight + 2.dp && it < tallHeight - 2.dp },
            )
            verifySettled(tallHeight, restingAnchor, shortBounds, regrownBounds)
        }
    }

    @Composable
    private fun ColorBox(height: Dp, color: Color, tag: String? = null) {
        Box(
            Modifier.fillMaxWidth()
                .height(height)
                .background(color)
                .then(if (tag != null) Modifier.testTag(tag) else Modifier),
        )
    }

    private fun probePoint(
        container: SemanticsNodeInteraction,
        targetTag: String,
        topOffset: Dp? = null,
    ): IntOffset {
        val containerBounds = container.fetchSemanticsNode().boundsInRoot
        val targetBounds = compose.onNodeWithTag(targetTag).fetchSemanticsNode().boundsInRoot
        val y =
            if (topOffset != null) targetBounds.top + with(compose.density) { topOffset.toPx() }
            else (targetBounds.top + targetBounds.bottom) / 2f
        return IntOffset(
            ((targetBounds.left + targetBounds.right) / 2f - containerBounds.left).toInt(),
            (y - containerBounds.top).toInt(),
        )
    }

    private fun SemanticsNodeInteraction.probePixel(point: IntOffset): Color =
        captureToImage().toPixelMap()[point.x, point.y]

    private fun setTwoPageSheet(
        detail: MutableState<Boolean>,
        tag: String,
        detailTitle: String = "Workflow",
        actions: (@Composable () -> Unit)? = null,
        pinActions: Boolean = false,
        content: @Composable ColumnScope.(Boolean) -> Unit,
    ) =
        setPagedSheet(
            page = { detail.value },
            pageDepth = { if (it) 1 else 0 },
            title = { if (it) detailTitle else "Options" },
            tag = tag,
            actions = actions,
            pinActions = pinActions,
            onBack = { if (it) ({ detail.value = false }) else null },
            content = content,
        )

    private fun <P : Any> setPagedSheet(
        page: () -> P,
        pageDepth: (P) -> Int?,
        title: (P) -> String,
        tag: String,
        actions: (@Composable () -> Unit)? = null,
        pinActions: Boolean = false,
        onBack: (P) -> (() -> Unit)?,
        content: @Composable ColumnScope.(P) -> Unit,
    ) {
        val scale = mutableFloatStateOf(1f)
        compose.setContent {
            val current = page()
            OkouTheme(false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    SettingsSheet(
                        page = current,
                        pageDepth = pageDepth,
                        title = title(current),
                        onDismiss = {},
                        modifier = Modifier.testTag(tag),
                        actions = actions,
                        pinActions = pinActions,
                        onBack = onBack(current),
                        animateSize = true,
                        content = content,
                    )
                }
            }
        }
    }

    private fun trigger(update: () -> Unit) {
        compose.runOnIdle(update)
        compose.waitForIdle()
    }

    private fun assertDpClose(message: String, expected: Dp, actual: Dp, tolerance: Dp = 1.dp) =
        assertTrue(
            "$message: expected $expected ± $tolerance, saw $actual",
            abs(expected.value - actual.value) <= tolerance.value,
        )

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideModalRestoresDimBehindWhenLeavingFullScreen() {
        val fullScreen = mutableStateOf(true)
        var dialogWindow: Window? = null
        compose.setContent {
            OkouTheme(false) {
                SettingsModal(onDismiss = {}, fullScreen = fullScreen.value) {
                    CaptureDialogWindow { dialogWindow = it }
                    Text(if (fullScreen.value) "Full-screen modal" else "Centered modal")
                }
            }
        }
        var initialWindow: Window? = null
        fun assertModalState(label: String, dimBehind: Boolean) {
            compose.onNodeWithText(label).assertIsDisplayed()
            compose.runOnIdle {
                val window = checkNotNull(dialogWindow)
                if (initialWindow == null) initialWindow = window
                else assertSame(initialWindow, window)
                assertEquals(0, window.attributes.windowAnimations)
                if (dimBehind) {
                    assertNotEquals(0, window.attributes.flags and FLAG_DIM_BEHIND)
                } else {
                    assertEquals(0, window.attributes.flags and FLAG_DIM_BEHIND)
                }
            }
        }
        assertModalState("Full-screen modal", dimBehind = false)
        compose.runOnIdle { fullScreen.value = false }
        assertModalState("Centered modal", dimBehind = true)
        compose.runOnIdle { fullScreen.value = true }
        assertModalState("Full-screen modal", dimBehind = false)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun phoneRootHandsBackToNativeSheetDismissal() {
        renderPredictiveBack()
        openNextPage()
        val dialog = currentDialog()
        pressBackTo(0)
        assertChildBackKeptDialog(dialog, expectedBacks = 1)
        val panel = compose.onNodeWithTag("panel")
        val bounds = panel.fetchSemanticsNode().boundsInRoot
        val rootBack = dialogBackDispatcher()
        compose.runOnIdle {
            rootBack.dispatchOnBackStarted(backEvent(0f))
            rootBack.dispatchOnBackProgressed(backEvent(0.85f))
        }
        val dragged = panel.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected native sheet scaling from $bounds, saw $dragged",
            dragged.width < bounds.width,
        )
        compose.runOnIdle { rootBack.onBackPressed() }
        assertDismissed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun centeredDialogPopsChildLevelsAndHandsRootBackToTheDialog() {
        renderPredictiveBack(direction = LayoutDirection.Rtl, childFeedback = true)
        openNextPage()
        openNextPage()
        val dialog = currentDialog()
        val center = bodyProbe(2, 0.5f)
        compose.withManualClock {
            pressBack()
            assertEquals(1, backs)
            awaitPage(1)
            compose.mainClock.advanceTimeBy(240)
            assertEquals(Color.Blue, pixel(center))
        }
        pressBackTo(0)
        assertChildBackKeptDialog(dialog, expectedBacks = 2)
        pressBack()
        assertDismissed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h320dp")
    fun shortFullScreenChildBackKeepsToolbarAndPopsToParent() {
        renderPredictiveBack()
        openNextPage()
        val dialog = currentDialog()
        val toolbar = compose.onNodeWithTag("compact-panel-top-app-bar")
        val toolbarBounds = toolbar.getUnclippedBoundsInRoot()
        pressBackTo(0)
        assertEquals(toolbarBounds, toolbar.getUnclippedBoundsInRoot())
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        assertChildBackKeptDialog(dialog, expectedBacks = 1)
        pressBack()
        assertDismissed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun writeLockImeAndDiscardGuardKeepTheirBackPrecedence() {
        renderPredictiveBack(
            confirmDismiss = {
                confirmations++
                discardAllowed
            },
        )
        openNextPage()
        compose.runOnIdle { dismissible = false }
        pressBackTo(1)
        assertEquals(0, backs)
        assertEquals(0, confirmations)
        val dialog = currentDialog()
        compose.runOnIdle { dismissible = true }
        compose.dispatchIme(visible = true, dialog = dialog)
        pressBackTo(1)
        assertEquals(1, keyboardHides)
        assertEquals(0, confirmations)
        compose.dispatchIme(visible = false, dialog = dialog)
        pressBackTo(1)
        assertEquals(0, backs)
        assertEquals(1, confirmations)
        compose.runOnIdle { discardAllowed = true }
        pressBackTo(0)
        compose.runOnIdle { discardAllowed = false }
        pressBackTo(0)
        assertEquals(0, dismisses)
        compose.runOnIdle { discardAllowed = true }
        pressBack()
        assertDismissed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun childBackEnforcesExitLifecycleAndPreservesParentRetainedScroll() {
        renderPredictiveBack(longParent = true)
        compose.onNodeWithTag("action-0").performScrollTo().assertIsDisplayed()
        val initialScroll = compose.runOnIdle { parentScroll.value }
        assertTrue(initialScroll > 0)
        openNextPage()
        assertEquals(initialScroll, compose.runOnIdle { parentScroll.value })
        compose.withManualClock {
            pressBack()
            awaitPage(0)
            assertEquals(Lifecycle.State.RESUMED, lifecycles[0]?.currentState)
            assertEquals(true, interactiveStates[0])
            assertEquals(2, parentEffects)
            assertEquals(Lifecycle.State.CREATED, lifecycles[1]?.currentState)
            assertEquals(false, interactiveStates[1])
            compose.mainClock.advanceTimeBy(240)
            compose.waitForIdle()
            assertEquals(Lifecycle.State.DESTROYED, lifecycles[1]?.currentState)
            assertEquals(initialScroll, compose.runOnIdle { parentScroll.value })
        }
    }

    @Test
    // Short enough that two title lines and two action rows (160 dp) do not fit, so actions scroll.
    @Config(qualifiers = "en-rUS-w600dp-h160dp")
    fun shortWindowWithScrolledActionsKeepsLivePageMountedAcrossBackTransition() {
        depth = 1
        renderPredictiveBack(longChild = true, pinnedActions = true)
        assertEquals(null, mountCounts[0])
        assertEquals(1, mountCounts[1])
        val footer = compose.onNodeWithText("Footer")
        footer.assertIsNotDisplayed()
        footer.performScrollTo().assertIsDisplayed()
        assertTrue(compose.runOnIdle { childScroll.value > 0 })
        compose.withManualClock {
            pressBack()
            awaitPage(0)
            assertEquals(1, mountCounts[0])
            assertEquals(1, mountCounts[1])
            compose.mainClock.advanceTimeBy(240)
            compose.waitForIdle()
            assertEquals(1, mountCounts[0])
            assertEquals(1, mountCounts[1])
        }
    }

    private fun renderPredictiveBack(
        direction: LayoutDirection = LayoutDirection.Ltr,
        longParent: Boolean = false,
        longChild: Boolean = false,
        pinnedActions: Boolean = false,
        childFeedback: Boolean = false,
        confirmDismiss: (() -> Boolean)? = null,
    ) {
        val keyboard =
            object : SoftwareKeyboardController {
                override fun show() {}

                override fun hide() {
                    keyboardHides++
                }
            }
        val scale = mutableFloatStateOf(1f)
        val snackbar = SnackbarHostState()
        val pageColors = listOf(Color.Red, Color.Blue, Color.Green)
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides direction,
                    LocalPlatformAnimationScale provides scale,
                    LocalSoftwareKeyboardController provides keyboard,
                ) {
                    if (open) {
                        val page = depth
                        SettingsSheet(
                            page = page,
                            pageDepth = { it },
                            title = "Level $page",
                            onDismiss = {
                                dismisses++
                                open = false
                            },
                            onBack =
                                if (page == 0) null
                                else
                                    ({
                                        backs++
                                        depth = page - 1
                                    }),
                            modifier = Modifier.testTag("panel"),
                            dismissible = dismissible,
                            confirmDismiss = confirmDismiss,
                            pinActions = pinnedActions,
                            actions =
                                if (pinnedActions) ({ Text("Footer", Modifier.height(48.dp)) })
                                else null,
                            animateSize = true,
                            pageRetainedScroll = { p ->
                                when {
                                    longParent && p == 0 -> parentScroll
                                    longChild && p > 0 -> childScroll
                                    else -> null
                                }
                            },
                            feedback =
                                if (childFeedback && page == 1) {
                                    SettingsSheetFeedback(
                                        snackbar,
                                        SettingsSheetFeedbackPlacement.OutsidePanel,
                                    )
                                } else null,
                        ) { entryPage ->
                            val interactive = LocalDestinationInteractive.current
                            val lifecycle = LocalLifecycleOwner.current.lifecycle
                            DisposableEffect(entryPage) {
                                mountCounts[entryPage] = (mountCounts[entryPage] ?: 0) + 1
                                onDispose {}
                            }
                            SideEffect {
                                interactiveStates[entryPage] = interactive
                                lifecycles[entryPage] = lifecycle
                            }
                            if (entryPage == 0)
                                LaunchedWhenInteractive(entryPage) { parentEffects++ }
                            Column(
                                Modifier.fillMaxWidth()
                                    .background(pageColors.getOrElse(entryPage) { Color.Green })
                                    .testTag("body-$entryPage"),
                            ) {
                                when {
                                    longParent && entryPage == 0 -> {
                                        ColorBox(500.dp, Color.Red)
                                        Column(Modifier.fillMaxWidth().background(Color.Yellow)) {
                                            Spacer(Modifier.height(760.dp))
                                            TextButton({ depth++ }, Modifier.testTag("action-0")) {
                                                Text("Open next")
                                            }
                                        }
                                    }
                                    longChild && entryPage > 0 -> Spacer(Modifier.height(984.dp))
                                    else -> {
                                        TextButton(
                                            { depth++ },
                                            Modifier.testTag("action-$entryPage"),
                                        ) {
                                            Text("Open next")
                                        }
                                        Spacer(Modifier.height(64.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun body(page: Int) = compose.onNodeWithTag("body-$page")

    private fun assertChildBackKeptDialog(dialog: Dialog, expectedBacks: Int) {
        assertSame(dialog, currentDialog())
        assertEquals(expectedBacks, backs)
        assertEquals(0, dismisses)
    }

    private fun assertDismissed() {
        compose.onNodeWithTag("panel").assertDoesNotExist()
        assertEquals(1, dismisses)
    }

    private fun pressBackTo(page: Int) {
        pressBack()
        body(page).assertIsDisplayed()
    }

    private fun openNextPage() {
        val page = compose.runOnIdle { depth }
        compose.onNodeWithTag("action-$page").performClick()
        body(page + 1).assertIsDisplayed()
    }

    private fun currentDialog(): Dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }

    private fun dialogBackDispatcher(): OnBackPressedDispatcher = compose.runOnIdle {
        (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher
    }

    private fun pressBack() = compose.dispatchSystemBack()

    private fun backEvent(progress: Float) =
        BackEventCompat(0f, 0f, progress, BackEventCompat.EDGE_LEFT)

    private fun awaitPage(page: Int) {
        val node = body(page)
        repeat(5) {
            compose.drawFrame()
            if (node.isDisplayed()) return
        }
        node.assertIsDisplayed()
    }

    private fun bodyProbe(page: Int, fraction: Float): IntOffset {
        val bounds = body(page).fetchSemanticsNode().boundsInRoot
        val window = compose.onNodeWithTag("panel").fetchSemanticsNode().boundsInRoot
        return IntOffset(
            (bounds.left + fraction * bounds.width - window.left).toInt(),
            (bounds.top + minOf(bounds.height / 2f, with(compose.density) { 56.dp.toPx() }) -
                    window.top)
                .toInt(),
        )
    }

    private fun pixel(point: IntOffset): Color = compose.onNodeWithTag("panel").probePixel(point)
}
