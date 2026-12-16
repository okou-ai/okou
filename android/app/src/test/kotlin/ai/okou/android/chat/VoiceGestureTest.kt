package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceGestureTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun narrowWindowWithLargeTextKeepsBothTargetsAndStableTimer() {
        val capture = VoiceCapture(holding = true).apply { seconds = 8 }
        compose.setContent {
            OkouTheme(true) {
                val density = LocalDensity.current.density
                CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 2f)) {
                    Box(Modifier.fillMaxSize()) {
                        VoiceOverlay(capture, Offset(280f * density, 480f * density))
                    }
                }
            }
        }
        fun shown(id: Int) =
            compose.onNodeWithText(compose.activity.getString(id)).assertIsDisplayed()
        shown(R.string.voice_text)
        shown(R.string.composer_send)
        shown(R.string.voice_release_draft)
        compose.onNodeWithText("08 / 60 s").assertIsDisplayed()
        val targets = compose.runOnIdle { checkNotNull(capture.targets) }
        compose.runOnIdle {
            capture.seconds = 59
            capture.action = targets.hit(targets.send)
        }
        shown(R.string.voice_release_send)
        compose.onNodeWithText("59 / 60 s").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(targets, capture.targets)
            capture.action = targets.hit(targets.text)
        }
        shown(R.string.voice_release_text)
    }
}
