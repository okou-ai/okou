package ai.okou.android.remotedevices

import ai.okou.android.OkouTheme
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-mdpi")
internal class DesktopSurfaceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun twoFingersLiftingBeforeZoomDoNotClickTheRemoteScreen() {
        val display = DisplaySpec(200, 200, Avc)
        val input = DesktopInput(display, pixelScroll = true)
        val session = DesktopSession()
        val zoom = DesktopZoom()
        compose.setContent {
            OkouTheme(false) {
                Box(Modifier.size(200.dp)) { DesktopSurface(session, display, input, zoom) }
            }
        }
        val surface = compose.onNodeWithContentDescription("Remote desktop")
        surface.performTouchInput {
            down(0, center.copy(x = width * 0.25f))
            down(1, center.copy(x = width * 0.75f))
            up(1)
            up(0)
        }
        surface.performTouchInput { click(center) }

        runTest {
            // An acknowledgement behind the gestures makes a missing click observable, too.
            val wire = WireFixture()
            input.acknowledge()
            input.writeNext(wire)
            assertArrayEquals(byteArrayOf(3, 1, 0, 100, 0, 100, 3, 0, 0, 100, 0, 100), wire.sent)
        }
    }
}
