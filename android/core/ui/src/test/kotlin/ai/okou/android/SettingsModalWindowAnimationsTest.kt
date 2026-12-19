package ai.okou.android

import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1180dp-h820dp")
class SettingsModalWindowAnimationsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun wideCenteredModalClearsPlatformWindowAnimations() {
        val useSettingsModal = mutableStateOf(false)
        var dialogWindow: Window? = null
        compose.setContent {
            OkouTheme(false) {
                if (useSettingsModal.value) {
                    SettingsModal(onDismiss = {}) { centered ->
                        check(centered)
                        val window = (LocalView.current.parent as DialogWindowProvider).window
                        SideEffect { dialogWindow = window }
                        Text("Modal content")
                    }
                } else {
                    Dialog(
                        onDismissRequest = {},
                        properties =
                            DialogProperties(
                                usePlatformDefaultWidth = false,
                                decorFitsSystemWindows = true,
                            ),
                    ) {
                        val window = (LocalView.current.parent as DialogWindowProvider).window
                        SideEffect { dialogWindow = window }
                        Text("Plain dialog")
                    }
                }
            }
        }

        compose.onNodeWithText("Plain dialog").assertIsDisplayed()
        compose.runOnIdle {
            assertNotEquals(0, checkNotNull(dialogWindow).attributes.windowAnimations)
        }

        compose.runOnIdle { useSettingsModal.value = true }
        compose.onNodeWithText("Modal content").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(0, checkNotNull(dialogWindow).attributes.windowAnimations)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h320dp")
    fun compactFullScreenModalClearsPlatformWindowAnimations() {
        val useSettingsModal = mutableStateOf(false)
        var dialogWindow: Window? = null
        compose.setContent {
            OkouTheme(false) {
                if (useSettingsModal.value) {
                    SettingsModal(onDismiss = {}, fullScreen = true) {
                        val window = (LocalView.current.parent as DialogWindowProvider).window
                        SideEffect { dialogWindow = window }
                        Text("Full-screen modal")
                    }
                } else {
                    Dialog(
                        onDismissRequest = {},
                        properties =
                            DialogProperties(
                                usePlatformDefaultWidth = false,
                                decorFitsSystemWindows = false,
                            ),
                    ) {
                        val window = (LocalView.current.parent as DialogWindowProvider).window
                        SideEffect { dialogWindow = window }
                        Text("Plain dialog")
                    }
                }
            }
        }

        compose.onNodeWithText("Plain dialog").assertIsDisplayed()
        compose.runOnIdle {
            assertNotEquals(0, checkNotNull(dialogWindow).attributes.windowAnimations)
        }

        compose.runOnIdle { useSettingsModal.value = true }
        compose.onNodeWithText("Full-screen modal").assertIsDisplayed()
        compose.runOnIdle {
            val window = checkNotNull(dialogWindow)
            assertEquals(0, window.attributes.windowAnimations)
            assertEquals(0, window.attributes.flags and FLAG_DIM_BEHIND)
        }
    }

    @Test
    fun wideModalRestoresDimBehindWhenLeavingFullScreen() {
        val fullScreen = mutableStateOf(true)
        var dialogWindow: Window? = null
        compose.setContent {
            OkouTheme(false) {
                SettingsModal(onDismiss = {}, fullScreen = fullScreen.value) {
                    val window = (LocalView.current.parent as DialogWindowProvider).window
                    SideEffect { dialogWindow = window }
                    Text(if (fullScreen.value) "Full-screen modal" else "Centered modal")
                }
            }
        }

        compose.onNodeWithText("Full-screen modal").assertIsDisplayed()
        val initialWindow = compose.runOnIdle {
            checkNotNull(dialogWindow).also { window ->
                assertEquals(0, window.attributes.flags and FLAG_DIM_BEHIND)
            }
        }

        compose.runOnIdle { fullScreen.value = false }
        compose.onNodeWithText("Centered modal").assertIsDisplayed()
        compose.runOnIdle {
            val window = checkNotNull(dialogWindow)
            assertSame(initialWindow, window)
            assertNotEquals(0, window.attributes.flags and FLAG_DIM_BEHIND)
        }

        compose.runOnIdle { fullScreen.value = true }
        compose.onNodeWithText("Full-screen modal").assertIsDisplayed()
        compose.runOnIdle {
            val window = checkNotNull(dialogWindow)
            assertSame(initialWindow, window)
            assertEquals(0, window.attributes.flags and FLAG_DIM_BEHIND)
        }
    }
}
