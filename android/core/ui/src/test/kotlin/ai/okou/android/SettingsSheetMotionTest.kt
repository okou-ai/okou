package ai.okou.android

import android.app.Dialog
import androidx.activity.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.unit.height
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog

@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h820dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsSheetMotionTest : CoreUiActivityFixture() {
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

    @Composable
    private fun ColorBox(height: Dp, color: Color, tag: String? = null) =
        Box(
            Modifier.fillMaxWidth()
                .height(height)
                .background(color)
                .then(if (tag != null) Modifier.testTag(tag) else Modifier),
        )

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h320dp")
    fun rootHeaderBackHonorsDiscardGuardBeforeClosing() {
        renderPredictiveBack {
            confirmations++
            discardAllowed
        }
        val back = compose.onNodeWithContentDescription("Back")
        back.performClick()
        back.assertIsDisplayed()
        assertEquals(1, confirmations)
        assertEquals(0, dismisses)

        compose.runOnIdle { discardAllowed = true }
        back.performClick()
        assertDismissed()
        assertEquals(2, confirmations)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun writeLockImeAndDiscardGuardKeepTheirBackPrecedence() {
        renderPredictiveBack {
            confirmations++
            discardAllowed
        }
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
    fun rtlBackTitleAndBodyEnterTogetherAndSettleWhenMotionIsDisabled() {
        renderPredictiveBack(direction = LayoutDirection.Rtl)
        val restingLeft = body(0).bounds().left
        val back = compose.onNodeWithContentDescription("Back")
        val title = compose.onNodeWithText("Level 1")
        compose.withManualClock {
            compose.onNodeWithTag("action-0").performClick()
            awaitPage(1)
            compose.advanceAndSettle(64)
            val offset = body(1).bounds().left - restingLeft
            assertTrue(offset < 0.dp)
            val movingBack = back.bounds().left
            val movingTitle = title.bounds().left

            compose.runOnIdle { scale.floatValue = 0f }
            compose.drawFrames(2)
            assertEquals(restingLeft, body(1).bounds().left)
            assertEquals(offset.value, (movingBack - back.bounds().left).value, 0.5f)
            assertEquals(offset.value, (movingTitle - title.bounds().left).value, 0.5f)
            assertEquals(Lifecycle.State.DESTROYED, lifecycles[0]?.currentState)
        }
        back.performClick()
        body(0).assertIsDisplayed()
        back.assertDoesNotExist()
    }

    @Test
    fun backStaysInPlaceBetweenChildrenAndLeavesWithTheLastChild() {
        renderPredictiveBack(direction = LayoutDirection.Rtl)
        val back = compose.onNodeWithContentDescription("Back")
        back.assertDoesNotExist()
        openNextPage()
        val position = back.assertIsDisplayed().bounds()
        compose.withManualClock {
            compose.onNodeWithTag("action-1").performClick()
            awaitPage(2)
            compose.advanceAndSettle(96)
            assertEquals(position, back.assertIsEnabled().bounds())
            compose.onNodeWithText("Level 2").assertIsDisplayed()
            compose.onNodeWithText("Level 1").assertDoesNotExist()

            // Reverse before the title finishes entering. Only the live page may handle Back.
            back.performClick()
            awaitPage(1)
            compose.advanceAndSettle(240)
            assertEquals(position, back.bounds())
            compose.onNodeWithText("Level 1").assertIsDisplayed()
            back.performClick()
            awaitPage(0)
            back.assertDoesNotExist()
            compose.advanceAndSettle(64)
            val title = compose.onNodeWithText("Level 0")
            val movingTitle = title.bounds().left
            val movingBody = body(0).bounds().left
            compose.advanceAndSettle(240)
            val offset = movingBody - body(0).bounds().left
            assertTrue(offset > 0.dp)
            assertEquals(offset.value, (movingTitle - title.bounds().left).value, 0.5f)
        }
        compose.onNodeWithText("Level 0").assertIsDisplayed()
        assertEquals(2, backs)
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
            compose.advanceAndSettle(240)
            assertEquals(Lifecycle.State.DESTROYED, lifecycles[1]?.currentState)
            assertEquals(initialScroll, compose.runOnIdle { parentScroll.value })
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
        val snackbar = SnackbarHostState()
        val pageColors = listOf(Color.Red, Color.Blue, Color.Green)
        compose.setOkouContent {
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
                        if (entryPage == 0) LaunchedWhenInteractive(entryPage) { parentEffects++ }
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
                                    TextButton({ depth++ }, Modifier.testTag("action-$entryPage")) {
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

    private fun body(page: Int) = compose.onNodeWithTag("body-$page")

    private fun assertDismissed() {
        compose.onNodeWithTag("panel").assertDoesNotExist()
        assertEquals(1, dismisses)
    }

    private fun pressBackTo(page: Int) {
        pressBack()
        awaitPage(page)
    }

    private fun openNextPage() {
        val page = compose.runOnIdle { depth }
        compose.onNodeWithTag("action-$page").performClick()
        body(page + 1).assertIsDisplayed()
    }

    private fun currentDialog(): Dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }

    private fun pressBack() = compose.dispatchSystemBack()

    private fun awaitPage(page: Int) {
        val node = body(page)
        repeat(5) {
            compose.drawFrame()
            if (node.isDisplayed()) return
        }
        node.assertIsDisplayed()
    }
}
