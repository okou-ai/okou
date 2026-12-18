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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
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
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsSheetPredictiveBackTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scale = mutableFloatStateOf(1f)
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
    fun phoneRootHandsBackToNativeSheetDismissal() {
        render()
        openNextPage()
        val dialog = currentDialog()
        pressBackTo(0)
        assertSame(dialog, currentDialog())
        assertEquals(1, backs)
        assertEquals(0, dismisses)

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
        render(direction = LayoutDirection.Rtl, childFeedback = true)
        openNextPage()
        openNextPage()
        val dialog = currentDialog()
        val center = bodyProbe(2, 0.5f)
        withManualClock {
            pressBack()
            assertEquals(1, backs)
            awaitPage(1)
            compose.mainClock.advanceTimeBy(240)
            assertEquals(Color.Blue, pixel(center))
        }
        pressBackTo(0)
        assertSame(dialog, currentDialog())
        assertEquals(2, backs)
        assertEquals(0, dismisses)
        pressBack()
        assertDismissed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h320dp")
    fun shortFullScreenChildBackKeepsToolbarAndPopsToParent() {
        render()
        openNextPage()
        val dialog = currentDialog()
        val toolbar = compose.onNodeWithTag("compact-panel-top-app-bar")
        val toolbarBounds = toolbar.getUnclippedBoundsInRoot()

        pressBackTo(0)
        assertEquals(toolbarBounds, toolbar.getUnclippedBoundsInRoot())
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        assertSame(dialog, currentDialog())
        assertEquals(1, backs)
        assertEquals(0, dismisses)
        pressBack()
        assertDismissed()
    }

    @Test
    fun zeroAnimationScalePopsImmediatelyWithoutMovingTheSheetBody() {
        scale.floatValue = 0f
        render()
        openNextPage()
        val start = bodyProbe(1, 0.02f)
        withManualClock {
            pressBack()
            assertEquals(1, backs)
            awaitPage(0)
            assertEquals(Color.Red, pixel(start))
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
        pressBackTo(1)
        assertEquals(0, backs)
        assertEquals(0, confirmations)

        val dialog = currentDialog()
        compose.runOnIdle { dismissible = true }
        setImeVisible(dialog, true)
        pressBackTo(1)
        assertEquals(1, keyboardHides)
        assertEquals(0, confirmations)

        setImeVisible(dialog, false)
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
    @Config(qualifiers = "en-rUS-w600dp-h112dp")
    fun scrollingHeaderReplacesTheBodyInPlaceOnBack() {
        render(pinnedActions = true)
        openNextPage()
        body(1).performScrollTo().assertIsDisplayed()

        pressBack()
        body(1).assertDoesNotExist()
        body(0).assertExists()
        assertEquals(1, backs)
    }

    @Test
    fun childBackEnforcesExitLifecycleAndPreservesParentRetainedScroll() {
        render(longParent = true)
        compose.onNodeWithTag("action-0").performScrollTo().assertIsDisplayed()
        val initialScroll = compose.runOnIdle { parentScroll.value }
        assertTrue(initialScroll > 0)

        openNextPage()
        assertEquals(initialScroll, compose.runOnIdle { parentScroll.value })

        withManualClock {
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
    @Config(qualifiers = "en-rUS-w600dp-h170dp")
    fun shortWindowWithScrolledActionsKeepsLivePageMountedAcrossBackTransition() {
        depth = 1
        render(longChild = true, pinnedActions = true)
        assertEquals(null, mountCounts[0])
        assertEquals(1, mountCounts[1])
        val footer = compose.onNodeWithText("Footer")
        footer.assertIsNotDisplayed()
        footer.performScrollTo().assertIsDisplayed()
        assertTrue(compose.runOnIdle { childScroll.value > 0 })

        withManualClock {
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
                            val color = pageColors.getOrElse(entryPage) { Color.Green }
                            Column(
                                Modifier.fillMaxWidth()
                                    .background(color)
                                    .testTag("body-$entryPage"),
                            ) {
                                when {
                                    longParent && entryPage == 0 -> {
                                        Spacer(
                                            Modifier.fillMaxWidth()
                                                .height(500.dp)
                                                .background(Color.Red),
                                        )
                                        Column(Modifier.fillMaxWidth().background(Color.Yellow)) {
                                            Spacer(Modifier.height(760.dp))
                                            TextButton({ depth++ }, Modifier.testTag("action-0")) {
                                                Text("Open next")
                                            }
                                        }
                                    }
                                    longChild && entryPage > 0 -> {
                                        Spacer(Modifier.height(920.dp))
                                        BasicTextField(
                                            rememberTextFieldState("Selected draft"),
                                            Modifier.testTag("detail-editor"),
                                            readOnly = true,
                                        )
                                        Spacer(Modifier.height(64.dp))
                                    }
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

    private fun withManualClock(block: () -> Unit) {
        compose.mainClock.autoAdvance = false
        try {
            block()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun body(page: Int) = compose.onNodeWithTag("body-$page")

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

    private fun pressBack() {
        val dispatcher = dialogBackDispatcher()
        compose.runOnIdle { dispatcher.onBackPressed() }
    }

    private fun backEvent(progress: Float) =
        BackEventCompat(0f, 0f, progress, BackEventCompat.EDGE_LEFT)

    private fun awaitPage(page: Int) {
        val node = body(page)
        repeat(5) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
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

    private fun pixel(point: IntOffset): Color =
        compose.onNodeWithTag("panel").captureToImage().toPixelMap()[point.x, point.y]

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
