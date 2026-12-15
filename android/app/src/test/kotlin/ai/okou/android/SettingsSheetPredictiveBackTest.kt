package ai.okou.android

import android.app.Dialog
import android.graphics.Insets
import android.view.WindowInsets
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedDispatcher
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.junit.Assert.assertEquals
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
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsSheetPredictiveBackTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scale = mutableFloatStateOf(1f)
    private val parentScroll = ScrollState(0)
    private val childScroll = ScrollState(0)
    private var open by mutableStateOf(true)
    private var depth by mutableIntStateOf(0)
    private var parentColor by mutableStateOf(Color.Red)
    private var dismissible by mutableStateOf(true)
    private var discardAllowed = false
    private var backs = 0
    private var dismisses = 0
    private var keyboardHides = 0
    private var confirmations = 0
    private var parentClicks = 0
    private var parentEffects = 0
    private val lifecycles = mutableMapOf<Int, Lifecycle>()
    private val interactiveStates = mutableMapOf<Int, Boolean>()
    private val mountCounts = mutableMapOf<Int, Int>()

    @Test
    fun phoneGestureMovesOnlyTheBodyAndCancelsWithoutLosingScrollOrFocus() {
        render(longChild = true)
        openNextPage()
        val editor = compose.onNodeWithTag("detail-editor")
        val selection = TextRange(2, 7)
        editor.performScrollTo().performSemanticsAction(SemanticsActions.RequestFocus)
        editor.performTextInputSelection(selection)
        editor.assertIsFocused()
        val initialScroll = compose.runOnIdle { childScroll.value }
        assertTrue(initialScroll > 0)
        val bounds = panel().getUnclippedBoundsInRoot()
        val titleBounds = compose.onNodeWithText("Level 1").getUnclippedBoundsInRoot()
        val dialog = currentDialog()
        val center = bodyProbe(1, 0.5f)
        val start = bodyProbe(1, 0.02f)
        assertEquals(Color.Blue, pixel(center))

        compose.mainClock.autoAdvance = false
        try {
            val back = startBack()
            progress(back, 0.2f)
            val early = pixel(center)
            progress(back, 0.85f)
            assertTrue(pixel(center).red > early.red + 0.1f)
            assertEquals(Color.Red, pixel(start))
            assertEquals(bounds, panel().getUnclippedBoundsInRoot())
            assertEquals(titleBounds, compose.onNodeWithText("Level 1").getUnclippedBoundsInRoot())
            compose.onNodeWithTag("body-0").assertDoesNotExist()

            compose.runOnIdle { back.dispatchOnBackCancelled() }
            drawFrame()
            assertTrue(pixel(center).red > 0.1f)
            compose.mainClock.advanceTimeBy(240)
            assertEquals(Color.Blue, pixel(center))
            editor.assertIsFocused()
            assertEquals(
                selection,
                editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
            )
            assertEquals(initialScroll, compose.runOnIdle { childScroll.value })
            assertSame(dialog, currentDialog())
            assertEquals(0, backs)
            assertEquals(0, dismisses)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun phoneRootHandsBackToNativeSheetDismissal() {
        render()
        openNextPage()
        val dialog = currentDialog()
        val childBack = startBack()
        progress(childBack, 0.75f)
        compose.runOnIdle { childBack.onBackPressed() }
        compose.onNodeWithTag("body-0").assertIsDisplayed()
        assertSame(dialog, currentDialog())
        assertEquals(1, backs)
        assertEquals(0, dismisses)

        val bounds = panel().fetchSemanticsNode().boundsInRoot
        val rootBack = startBack()
        progress(rootBack, 0.85f)
        val dragged = panel().fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected native sheet scaling from $bounds, saw $dragged",
            dragged.width < bounds.width,
        )
        compose.runOnIdle { rootBack.onBackPressed() }
        panel().assertDoesNotExist()
        assertEquals(1, dismisses)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun centeredDialogCommitsFromTheDragAndHandsRootBackToTheDialog() {
        render(direction = LayoutDirection.Rtl, childFeedback = true)
        openNextPage()
        openNextPage()
        val dialog = currentDialog()
        val center = bodyProbe(2, 0.5f)
        val end = bodyProbe(2, 0.98f)
        val start = bodyProbe(2, 0.02f)
        compose.mainClock.autoAdvance = false
        try {
            val back = startBack()
            progress(back, 0.7f)
            assertEquals(Color.Blue, pixel(end))
            assertTrue(pixel(start).green > 0.5f)
            val dragged = pixel(center)
            compose.runOnIdle { back.onBackPressed() }
            assertEquals(1, backs)
            awaitPage(1)
            val finishing = pixel(center)
            assertTrue(
                "Expected a continuous pop from $dragged, saw $finishing",
                finishing.green > 0.1f && finishing.green <= dragged.green + 0.03f,
            )
            compose.mainClock.advanceTimeBy(240)
            assertEquals(Color.Blue, pixel(center))
        } finally {
            compose.mainClock.autoAdvance = true
        }

        val back = startBack()
        progress(back, 0.8f)
        assertEquals(Color.Red, pixel(end))
        compose.runOnIdle { back.onBackPressed() }
        compose.onNodeWithTag("body-0").assertIsDisplayed()
        assertSame(dialog, currentDialog())
        assertEquals(2, backs)
        assertEquals(0, dismisses)

        pressBack()
        panel().assertDoesNotExist()
        assertEquals(1, dismisses)
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h320dp")
    fun shortFullScreenGestureKeepsTheToolbarAndCommitsToTheParent() {
        render()
        openNextPage()
        val dialog = currentDialog()
        val toolbar = compose.onNodeWithTag("compact-panel-top-app-bar")
        val toolbarBounds = toolbar.getUnclippedBoundsInRoot()
        val bounds = panel().getUnclippedBoundsInRoot()
        val start = bodyProbe(1, 0.02f)

        val back = startBack()
        progress(back, 0.85f)
        assertEquals(Color.Red, pixel(start))
        assertEquals(toolbarBounds, toolbar.getUnclippedBoundsInRoot())
        assertEquals(bounds, panel().getUnclippedBoundsInRoot())
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()

        compose.runOnIdle { back.onBackPressed() }
        compose.onNodeWithTag("body-0").assertIsDisplayed()
        assertSame(dialog, currentDialog())
        assertEquals(1, backs)
        assertEquals(0, dismisses)
    }

    @Test
    fun backGestureDoesNotPopThePageThatReplacedItsSource() {
        var discardAllowed = true
        render(confirmDismiss = { discardAllowed })
        openNextPage()
        openNextPage()
        val back = startBack()
        progress(back, 0.7f)

        // A directory refresh can retire the connector accounts page during a drag.
        compose.runOnIdle { depth = 1 }
        compose.onNodeWithTag("body-1").assertIsDisplayed()
        compose.runOnIdle { back.onBackPressed() }
        compose.onNodeWithTag("body-1").assertIsDisplayed()
        assertEquals(0, backs)

        discardAllowed = false
        val center = bodyProbe(1, 0.5f)
        compose.mainClock.autoAdvance = false
        try {
            pressBack()
            drawFrame()
            assertEquals(Color.Blue, pixel(center))
            assertEquals(0, backs)
        } finally {
            compose.mainClock.autoAdvance = true
        }

        discardAllowed = true
        pressBack()
        compose.onNodeWithTag("body-0").assertIsDisplayed()
        assertEquals(1, backs)
        assertEquals(0, dismisses)
    }

    @Test
    fun zeroAnimationScalePopsWithoutMovingTheSheetBody() {
        scale.floatValue = 0f
        render()
        openNextPage()
        val start = bodyProbe(1, 0.02f)
        val back = startBack()
        progress(back, 0.85f)
        assertEquals(Color.Blue, pixel(start))

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { back.onBackPressed() }
            assertEquals(1, backs)
            awaitPage(0)
            assertEquals(Color.Red, pixel(start))
        } finally {
            compose.mainClock.autoAdvance = true
        }
        assertEquals(1, backs)
        assertEquals(0, dismisses)
    }

    @Test
    fun writeLockImeAndDiscardGuardKeepTheirBackPrecedence() {
        render(
            confirmDismiss = {
                confirmations++
                discardAllowed
            },
        )
        openNextPage()
        compose.runOnIdle { dismissible = false }
        pressBack()
        compose.onNodeWithTag("body-1").assertIsDisplayed()
        assertEquals(0, backs)
        assertEquals(0, confirmations)

        val dialog = currentDialog()
        compose.runOnIdle { dismissible = true }
        setImeVisible(dialog, true)
        pressBack()
        compose.onNodeWithTag("body-1").assertIsDisplayed()
        assertEquals(1, keyboardHides)
        assertEquals(0, confirmations)

        setImeVisible(dialog, false)
        val back = startBack()
        progress(back, 0.85f)
        compose.runOnIdle { back.onBackPressed() }
        compose.onNodeWithTag("body-1").assertIsDisplayed()
        assertEquals(0, backs)
        assertEquals(1, confirmations)

        compose.runOnIdle { discardAllowed = true }
        pressBack()
        compose.onNodeWithTag("body-0").assertIsDisplayed()
        compose.runOnIdle { discardAllowed = false }
        pressBack()
        compose.onNodeWithTag("body-0").assertIsDisplayed()
        assertEquals(0, dismisses)
        compose.runOnIdle { discardAllowed = true }
        pressBack()
        panel().assertDoesNotExist()
        assertEquals(1, dismisses)
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h112dp")
    fun scrollingHeaderReplacesTheBodyOnCommitWithoutPreview() {
        render(pinnedActions = true)
        openNextPage()
        val child = compose.onNodeWithTag("body-1").performScrollTo().assertIsDisplayed()
        val bounds = child.getUnclippedBoundsInRoot()
        val start = bodyProbe(1, 0.02f)
        val back = startBack()
        progress(back, 0.85f)
        assertEquals(bounds, child.getUnclippedBoundsInRoot())
        assertEquals(Color.Blue, pixel(start))
        compose.runOnIdle { back.onBackPressed() }
        compose.onNodeWithTag("body-1").assertDoesNotExist()
        compose.onNodeWithTag("body-0").assertExists()
        assertEquals(1, backs)
    }

    @Test
    fun coldEntryRevealsLiveParentUpdatesAndEnforcesUnderlayAndExitLifecycles() {
        depth = 1
        render()
        val start = bodyProbe(1, 0.02f)
        assertEquals(Color.Blue, pixel(start))

        compose.mainClock.autoAdvance = false
        try {
            val back = startBack()
            progress(back, 0.85f)
            assertEquals(Color.Red, pixel(start))
            assertEquals(Lifecycle.State.STARTED, lifecycles[0]?.currentState)
            assertEquals(false, interactiveStates[0])
            assertEquals(0, parentEffects)
            compose.onNodeWithTag("body-0").assertDoesNotExist()

            compose.runOnIdle { parentColor = Color.Yellow }
            compose.waitForIdle()
            drawFrame()
            assertEquals(Color.Yellow, pixel(start))

            panel().performTouchInput { click(Offset(start.x.toFloat(), start.y.toFloat())) }
            compose.waitForIdle()
            assertEquals(0, parentClicks)

            compose.runOnIdle { back.onBackPressed() }
            awaitPage(0)
            assertEquals(Lifecycle.State.RESUMED, lifecycles[0]?.currentState)
            assertEquals(true, interactiveStates[0])
            assertEquals(1, parentEffects)
            assertEquals(Lifecycle.State.CREATED, lifecycles[1]?.currentState)
            assertEquals(false, interactiveStates[1])

            compose.mainClock.advanceTimeBy(240)
            compose.waitForIdle()
            assertEquals(Lifecycle.State.DESTROYED, lifecycles[1]?.currentState)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun parentRetainedScrollRendersAtOffsetDuringDragWithoutClamping() {
        render(longParent = true)
        compose.onNodeWithTag("action-0").performScrollTo().assertIsDisplayed()
        val initialParentScroll = compose.runOnIdle { parentScroll.value }
        assertTrue(initialParentScroll > 0)
        assertEquals(Color.Yellow, pixel(bodyProbe(0, 0.5f)))

        openNextPage()
        assertEquals(initialParentScroll, compose.runOnIdle { parentScroll.value })
        val start = bodyProbe(1, 0.02f)

        compose.mainClock.autoAdvance = false
        try {
            val back = startBack()
            progress(back, 0.85f)
            assertEquals(Color.Yellow, pixel(start))
            assertEquals(initialParentScroll, compose.runOnIdle { parentScroll.value })

            compose.runOnIdle { back.onBackPressed() }
            awaitPage(0)
            compose.mainClock.advanceTimeBy(240)
            compose.waitForIdle()
            assertEquals(initialParentScroll, compose.runOnIdle { parentScroll.value })
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun returningParentBlocksExitingLayerControlsAndHandlesTapOnceSettled() {
        render()
        openNextPage()
        val probe = bodyProbe(1, 0.5f)
        val clicksBefore = parentClicks
        compose.mainClock.autoAdvance = false
        try {
            val back = startBack()
            progress(back, 0.7f)
            compose.runOnIdle { back.onBackPressed() }
            awaitPage(0)
            assertTrue(pixel(probe).blue > 0.1f)
            assertEquals(clicksBefore, parentClicks)

            val button = compose.onNodeWithTag("action-0")
            button.performTouchInput { click() }
            compose.waitForIdle()
            assertEquals(0, compose.runOnIdle { depth })

            compose.mainClock.advanceTimeBy(240)
            compose.waitForIdle()
            button.performClick()
            compose.waitForIdle()
            assertEquals(clicksBefore + 1, parentClicks)
            assertEquals(1, compose.runOnIdle { depth })
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h170dp")
    fun shortWindowWithScrolledActionsKeepsLivePageMountedAcrossTransitions() {
        depth = 1
        render(longChild = true, pinnedActions = true)
        assertEquals(1, mountCounts[1])
        assertEquals(null, mountCounts[0])
        compose.onNodeWithText("Footer").assertIsNotDisplayed()
        compose.onNodeWithText("Footer").performScrollTo()
        compose.onNodeWithText("Footer").assertIsDisplayed()
        assertTrue(compose.runOnIdle { childScroll.value > 0 })

        compose.mainClock.autoAdvance = false
        try {
            val back = startBack()
            progress(back, 0.85f)
            assertEquals(1, mountCounts[0])
            assertEquals(1, mountCounts[1])

            compose.runOnIdle { back.onBackPressed() }
            awaitPage(0)
            assertEquals(1, mountCounts[0])
            assertEquals(1, mountCounts[1])

            compose.mainClock.advanceTimeBy(240)
            compose.waitForIdle()
            assertEquals(1, mountCounts[0])
            assertEquals(1, mountCounts[1])
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun render(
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
        val snackbar = SnackbarHostState()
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
                            backParent = (page - 1).takeIf { page > 0 },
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
                            pageRetainedScroll = { entryPage ->
                                when {
                                    longParent && entryPage == 0 -> parentScroll
                                    longChild && entryPage > 0 -> childScroll
                                    else -> null
                                }
                            },
                            feedback =
                                snackbar
                                    .takeIf { childFeedback && page == 1 }
                                    ?.let {
                                        SettingsSheetFeedback(
                                            it,
                                            SettingsSheetFeedbackPlacement.OutsidePanel,
                                        )
                                    },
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
                            if (entryPage == 0) {
                                LaunchedWhenInteractive(entryPage) { parentEffects++ }
                            }
                            val color =
                                when (entryPage) {
                                    0 -> parentColor
                                    1 -> Color.Blue
                                    else -> Color.Green
                                }
                            Column(
                                Modifier.fillMaxWidth()
                                    .background(color)
                                    .testTag("body-$entryPage"),
                            ) {
                                if (longParent && entryPage == 0) {
                                    Spacer(
                                        Modifier.fillMaxWidth()
                                            .height(500.dp)
                                            .background(Color.Red),
                                    )
                                    Column(Modifier.fillMaxWidth().background(Color.Yellow)) {
                                        Spacer(Modifier.height(760.dp))
                                        TextButton(
                                            onClick = {
                                                parentClicks++
                                                depth++
                                            },
                                            Modifier.testTag("action-0"),
                                        ) {
                                            Text("Open next")
                                        }
                                    }
                                } else if (longChild && entryPage > 0) {
                                    Spacer(Modifier.height(920.dp))
                                    BasicTextField(
                                        rememberTextFieldState("Selected draft"),
                                        Modifier.testTag("detail-editor"),
                                        readOnly = true,
                                    )
                                    Spacer(Modifier.height(64.dp))
                                } else {
                                    TextButton(
                                        onClick = {
                                            if (entryPage == 0) parentClicks++
                                            depth++
                                        },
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

    private fun panel() = compose.onNodeWithTag("panel")

    private fun openNextPage() {
        val page = compose.runOnIdle { depth }
        compose.onNodeWithTag("action-$page").performClick()
        compose.onNodeWithTag("body-${page + 1}").assertIsDisplayed()
    }

    private fun currentDialog(): Dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }

    private fun dialogBackDispatcher() = compose.runOnIdle {
        (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher
    }

    private fun startBack() =
        dialogBackDispatcher().also { dispatcher ->
            compose.runOnIdle { dispatcher.dispatchOnBackStarted(backEvent(0f)) }
        }

    private fun progress(dispatcher: OnBackPressedDispatcher, value: Float) {
        compose.runOnIdle { dispatcher.dispatchOnBackProgressed(backEvent(value)) }
        if (!compose.mainClock.autoAdvance) drawFrame()
    }

    private fun pressBack() {
        val dispatcher = dialogBackDispatcher()
        compose.runOnIdle { dispatcher.onBackPressed() }
    }

    private fun backEvent(progress: Float) =
        BackEventCompat(0f, 0f, progress, BackEventCompat.EDGE_LEFT)

    private fun drawFrame() {
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }

    private fun awaitPage(page: Int) {
        val body = compose.onNodeWithTag("body-$page")
        repeat(5) {
            drawFrame()
            if (body.isDisplayed()) return
        }
        body.assertIsDisplayed()
    }

    private fun bodyProbe(page: Int, fraction: Float): IntOffset {
        val body = compose.onNodeWithTag("body-$page").fetchSemanticsNode().boundsInRoot
        val window = panel().fetchSemanticsNode().boundsInRoot
        return IntOffset(
            (body.left + fraction * body.width - window.left).toInt(),
            (body.top + minOf(body.height / 2f, with(compose.density) { 56.dp.toPx() }) -
                    window.top)
                .toInt(),
        )
    }

    private fun pixel(point: IntOffset): Color =
        panel().captureToImage().toPixelMap()[point.x, point.y]

    private fun setImeVisible(dialog: Dialog, visible: Boolean) {
        compose.runOnIdle {
            val ime = WindowInsets.Type.ime()
            checkNotNull(dialog.window)
                .decorView
                .dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setInsets(ime, if (visible) Insets.of(0, 0, 0, 240) else Insets.NONE)
                        .setVisible(ime, visible)
                        .build(),
                )
        }
    }
}
