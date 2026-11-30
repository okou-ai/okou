package ai.okou.android

import android.os.SystemClock
import android.view.MotionEvent
import android.view.Window
import android.view.WindowManager.LayoutParams.MATCH_PARENT
import androidx.activity.ComponentActivity
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w1180dp-h820dp")
class SettingsModalLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun centeredModalKeepsItsWindowHeightWhileAnimatedContentGrows() {
        val open = mutableStateOf(true)
        val loaded = mutableStateOf(false)
        lateinit var window: Window
        compose.setContent {
            OkouTheme(false) {
                if (open.value) {
                    SettingsModal(onDismiss = { open.value = false }) { centered ->
                        check(centered)
                        val dialogWindow = (LocalView.current.parent as DialogWindowProvider).window
                        SideEffect { window = dialogWindow }
                        Column(
                            Modifier.fillMaxWidth()
                                .animateContentSize(alignment = Alignment.Center)
                                .testTag("settings-modal-panel"),
                        ) {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                if (loaded.value) {
                                    repeat(30) { index ->
                                        Text("Item ${index + 1}", Modifier.height(48.dp))
                                    }
                                } else {
                                    Text("Loading", Modifier.height(120.dp))
                                }
                            }
                        }
                    }
                }
            }
        }

        val panel = compose.onNodeWithTag("settings-modal-panel")
        fun panelHeight() = panel.getUnclippedBoundsInRoot().let { it.bottom - it.top }
        val loadingHeight = panelHeight()
        assertEquals(120.dp, loadingHeight)
        val windowHeight = compose.runOnIdle {
            assertEquals(MATCH_PARENT, window.attributes.height)
            window.decorView.height.also { assertTrue(it > 0) }
        }

        compose.mainClock.autoAdvance = false
        compose.runOnIdle { loaded.value = true }
        repeat(6) {
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle {
                assertEquals(MATCH_PARENT, window.attributes.height)
                assertEquals(windowHeight, window.decorView.height)
            }
        }
        compose.mainClock.autoAdvance = true
        assertTrue(panelHeight() > loadingHeight)
        compose.onNodeWithText("Item 30").performScrollTo().assertIsDisplayed()

        compose.runOnIdle {
            val decor = window.decorView
            val downTime = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(downTime, downTime, action, 1f, decor.height / 2f, 0)
                try {
                    decor.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
            }
        }
        panel.assertDoesNotExist()
    }
}
