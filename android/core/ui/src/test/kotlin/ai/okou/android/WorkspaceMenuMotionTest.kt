package ai.okou.android

import ai.okou.android.WorkspaceMenuItem as MenuItem
import ai.okou.android.core.ui.R
import android.view.KeyEvent as AndroidKeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

class WorkspaceMenuTransformOriginTest {
    @Test
    fun transformOriginMatchesAnchorPlacementAcrossBelowAboveOverlapAndZeroSize() {
        fun assertOrigin(anchor: IntRect, menu: IntRect, x: Float, y: Float) {
            val actual = calculateMenuTransformOrigin(anchorBounds = anchor, menuBounds = menu)
            assertEquals(x, actual.pivotFractionX, 0.001f)
            assertEquals(y, actual.pivotFractionY, 0.001f)
        }
        assertOrigin(IntRect(300, 10, 348, 58), IntRect(104, 62, 348, 262), 220f / 244f, 0f)
        assertOrigin(IntRect(12, 10, 60, 58), IntRect(12, 62, 256, 262), 24f / 244f, 0f)
        assertOrigin(IntRect(300, 700, 348, 748), IntRect(104, 496, 348, 696), 220f / 244f, 1f)
        assertOrigin(IntRect(10, 100, 58, 148), IntRect(58, 152, 302, 352), 0f, 0f)
        assertOrigin(IntRect(300, 100, 348, 148), IntRect(56, 152, 300, 352), 1f, 0f)
        assertOrigin(IntRect(100, 100, 200, 200), IntRect(100, 150, 200, 350), 0.5f, 0.125f)
        assertEquals(
            TransformOrigin(0f, 0f),
            calculateMenuTransformOrigin(IntRect(10, 20, 50, 60), IntRect(20, 30, 20, 30)),
        )
        assertEquals(
            TransformOrigin(1f, 1f),
            calculateMenuTransformOrigin(IntRect(10, 20, 50, 60), IntRect(10, 20, 10, 20)),
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h820dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspaceMenuMotionTest {
    private val motion = TestMotionDurationScale()
    private val scale = motion.state
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    @Test
    fun closingMenuKeepsWindowAliveWhileDroppingSemanticsTouchAndFocusUntilSettled() {
        var open by mutableStateOf(false)
        setMenuContent {
            WorkspaceMenu(
                expanded = open,
                items = if (open) listOf(MenuItem("Rename") {}) else emptyList(),
                close = { open = false },
            )
        }

        assertTrue(popupWindows().isEmpty())
        compose.runOnIdle { open = true }
        compose.onNodeWithTag("workspace_popup").assertIsDisplayed()
        compose.onNodeWithText("Rename").assertIsDisplayed()
        assertPopupFlags(focusable = true, touchable = true)

        compose.withManualClock {
            trigger { open = false }
            drawFrame()
            compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
            compose.onNodeWithText("Rename").assertDoesNotExist()
            assertPopupFlags(focusable = false, touchable = false)

            advanceAndSettle()
            assertTrue("Exiting menu window must tear down after settle", popupWindows().isEmpty())
        }
    }

    @Test
    fun reopeningMidExitReversesCleanlyAndRestoresInteractionAndEscape() =
        compose.withKeyboardInput {
            var open by mutableStateOf(true)
            var label by mutableStateOf("First visit")
            var clicks = 0
            var closes = 0
            var backs = 0
            setMenuContent(keyboard = true) {
                WorkspaceMenu(
                    expanded = open,
                    items = if (open) listOf(MenuItem(label) { clicks++ }) else emptyList(),
                    close = {
                        closes++
                        open = false
                    },
                ) {
                    backs++
                    open = false
                }
            }

            compose.onNodeWithText("First visit").assertIsDisplayed()

            compose.withManualClock {
                trigger { open = false }
                drawFrame()
                compose.onNodeWithText("First visit").assertDoesNotExist()
                assertEquals(1, popupWindows().size)
                assertTrue(
                    (popupFlags(popupWindows().single()) and
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0,
                )

                trigger {
                    label = "Second visit"
                    open = true
                }
                repeat(2) { drawFrame() }
                assertEquals(1, popupWindows().size)
                assertPopupFlags(focusable = true, touchable = true)
                compose.onNodeWithTag("workspace_popup").assertIsDisplayed()
                compose.onNodeWithText("Second visit").assertIsDisplayed()

                advanceAndSettle()
            }

            compose.onNodeWithText("Second visit").performClick()
            assertEquals(1, clicks)
            compose.runOnIdle {
                val window = popupWindows().single()
                for (action in
                    listOf(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.ACTION_UP)) assertTrue(
                    window.dispatchKeyEvent(
                        AndroidKeyEvent(action, AndroidKeyEvent.KEYCODE_BACK),
                    ),
                )
            }
            assertEquals(1, backs)
            assertEquals(0, closes)
            compose.onNodeWithTag("workspace_popup").assertDoesNotExist()

            compose.runOnIdle {
                label = "Third visit"
                open = true
            }
            compose.onNodeWithText("Third visit").assertIsDisplayed()
            compose.onNodeWithText("Third visit").performKeyInput { pressKey(Key.Escape) }
            assertEquals(2, backs)
            assertEquals(0, closes)
            compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
        }

    @Test
    fun settingsMenuTriggerRestoresKeyboardFocusImmediatelyWhileMenuExits() =
        compose.withKeyboardInput {
            val triggerFocus = FocusRequester()
            setMenuContent(keyboard = true) {
                SettingsMenuTrigger(
                    menu = { expanded, dismiss ->
                        WorkspaceMenu(
                            expanded = expanded,
                            items = if (expanded) listOf(MenuItem("Option A") {}) else emptyList(),
                            close = dismiss,
                        )
                    },
                ) { modifier, open ->
                    TextButton(
                        onClick = open,
                        modifier = modifier.focusRequester(triggerFocus).testTag("menu_trigger"),
                    ) {
                        Text("Choose")
                    }
                }
            }

            compose.runOnIdle { assertTrue(triggerFocus.requestFocus()) }
            compose.onNodeWithTag("menu_trigger").assertIsFocused().performClick()
            compose.onNodeWithText("Option A").assertIsDisplayed().assertIsFocused()

            compose.withManualClock {
                compose.onNodeWithText("Option A").performKeyInput { pressKey(Key.Escape) }
                compose.waitForIdle()
                drawFrame()
                compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
                val diagnostic = "Menu popup should still be exiting during focus restoration"
                assertEquals(diagnostic, 1, popupWindows().size)
                compose.onNodeWithTag("menu_trigger").assertIsFocused()

                advanceAndSettle()
                assertTrue(popupWindows().isEmpty())
                compose.onNodeWithTag("menu_trigger").assertIsFocused()
            }
        }

    @Test
    fun reducedMotionClosesImmediatelyWithoutLingeringExitWindow() {
        var open by mutableStateOf(true)
        setMenuContent {
            WorkspaceMenu(
                expanded = open,
                items = if (open) listOf(MenuItem("Instant") {}) else emptyList(),
                close = { open = false },
            )
        }

        compose.onNodeWithText("Instant").assertIsDisplayed()
        assertEquals(1, popupWindows().size)

        compose.withManualClock {
            trigger {
                scale.floatValue = 0f
                open = false
            }
            drawFrame()
            compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
            val diagnostic = "Zero animation scale must drop the popup window immediately"
            assertTrue(diagnostic, popupWindows().isEmpty())

            trigger { open = true }
            repeat(2) { drawFrame() }
            compose.onNodeWithTag("workspace_popup").assertIsDisplayed()
            compose.onNodeWithText("Instant").assertIsDisplayed()
        }
    }

    @Test
    fun pausingDestinationDropsPopupImmediatelyWithoutExitAnimation() {
        var maxState by mutableStateOf(Lifecycle.State.RESUMED)
        setMenuContent {
            ScopedEntryLifecycleOwner(maxState) {
                WorkspaceMenu(expanded = true, items = listOf(MenuItem("Paused") {}), close = {})
            }
        }

        compose.onNodeWithText("Paused").assertIsDisplayed()
        assertEquals(1, popupWindows().size)

        compose.withManualClock {
            trigger { maxState = Lifecycle.State.STARTED }
            drawFrame()
            compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
            val message = "Leaving RESUMED must drop the menu popup immediately without animating"
            assertTrue(message, popupWindows().isEmpty())
        }
    }

    @Test
    fun filterReturnsFocusOnlyForKeyboardAtClose() = compose.withKeyboardInput {
        var mode by mutableStateOf(InputMode.Touch)
        val input = testInputModeManager({ mode })
        setMenuContent {
            CompositionLocalProvider(LocalInputModeManager provides input) {
                WorkspaceToolFilterButton(
                    active = false,
                    stateDescription = "All",
                    contentDescription = R.string.chat_search_all,
                    testTag = "filter",
                    onMenuOpened = {},
                ) { close ->
                    listOf(MenuItem("Only me", onClick = close))
                }
            }
        }
        val filter = compose.onNodeWithTag("filter")
        for ((opening, returning) in focusReturnModes) {
            compose.runOnIdle { mode = opening }
            if (opening == InputMode.Keyboard) {
                filter.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            } else filter.assertIsNotFocused()
            filter.performClick()
            compose.onNodeWithTag("workspace_popup").assertIsDisplayed()
            filter.assertIsNotFocused()
            compose.runOnIdle { mode = returning }
            compose.onNodeWithText("Only me").performClick()
            compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
            if (returning == InputMode.Keyboard) filter.assertIsFocused()
            else {
                filter.assertIsNotFocused()
                compose.runOnIdle { mode = InputMode.Keyboard }
                filter.assertIsNotFocused()
            }
        }
    }

    private val keyboardMode = keyboardInputModeManager()

    private fun setMenuContent(keyboard: Boolean = false, content: @Composable () -> Unit) =
        compose.setOkouContent {
            val wrapped: @Composable () -> Unit = { Box(Modifier.padding(24.dp)) { content() } }
            if (keyboard)
                CompositionLocalProvider(
                    LocalPlatformAnimationScale provides scale,
                    LocalInputModeManager provides keyboardMode,
                    content = wrapped,
                )
            else
                CompositionLocalProvider(
                    LocalPlatformAnimationScale provides scale,
                    content = wrapped,
                )
        }

    private fun advanceAndSettle() {
        compose.advanceAndSettle(400)
    }

    private fun assertPopupFlags(focusable: Boolean, touchable: Boolean) {
        val flags = popupFlags(popupWindows().single())
        val isFocusable = (flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0
        val isTouchable = (flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0
        val diagnostic = "Popup focusable mismatch (flags=0x${flags.toString(16)})"
        assertEquals(diagnostic, focusable, isFocusable)
        val message = "Popup touchable mismatch (flags=0x${flags.toString(16)})"
        assertEquals(message, touchable, isTouchable)
    }

    private fun popupWindows() =
        WindowInspector.getGlobalWindowViews().filter {
            (it.layoutParams as? WindowManager.LayoutParams)?.type ==
                WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL
        }

    private fun popupFlags(view: View): Int =
        (view.layoutParams as WindowManager.LayoutParams).flags

    private fun trigger(update: () -> Unit) {
        compose.runOnIdle(update)
        compose.waitForIdle()
    }

    private fun drawFrame() {
        compose.drawFrame()
    }
}
