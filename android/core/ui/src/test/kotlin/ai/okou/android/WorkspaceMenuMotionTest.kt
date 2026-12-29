package ai.okou.android

import ai.okou.android.WorkspaceMenuItem as MenuItem
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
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
                compose.drawFrame()
                compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
                val diagnostic = "Menu popup should still be exiting during focus restoration"
                assertEquals(diagnostic, 1, popupWindows().size)
                compose.onNodeWithTag("menu_trigger").assertIsFocused()

                compose.advanceAndSettle(400)
                assertTrue(popupWindows().isEmpty())
                compose.onNodeWithTag("menu_trigger").assertIsFocused()
            }
        }

    private val keyboardMode = keyboardInputModeManager()

    private fun setMenuContent(keyboard: Boolean = false, content: @Composable () -> Unit) =
        compose.setOkouContent {
            val input = if (keyboard) keyboardMode else LocalInputModeManager.current
            CompositionLocalProvider(
                LocalPlatformAnimationScale provides scale,
                LocalInputModeManager provides input,
            ) {
                Box(Modifier.padding(24.dp)) { content() }
            }
        }

    private fun popupWindows() =
        WindowInspector.getGlobalWindowViews().filter {
            (it.layoutParams as? WindowManager.LayoutParams)?.type ==
                WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL
        }
}
