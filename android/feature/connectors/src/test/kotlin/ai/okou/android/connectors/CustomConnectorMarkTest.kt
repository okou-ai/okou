package ai.okou.android.connectors

import ai.okou.android.OkouTheme
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CustomConnectorMarkTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun warmRemountDrawsImmediatelyAndReplacingTheLogoUpdatesTheSameTile() {
        val red = png(Color.RED)
        val blue = png(Color.BLUE)
        var logo by mutableStateOf<String?>(red)
        compose.setContent { OkouTheme { CustomConnectorMark("acme", "Acme", logo, 24.dp) } }

        fun show(url: String?) {
            compose.runOnIdle { Snapshot.withMutableSnapshot { logo = url } }
            compose.mainClock.advanceTimeByFrame()
        }

        awaitImage()
        assertImage(Color.RED)
        compose.mainClock.autoAdvance = false
        try {
            show(null)
            compose
                .onNodeWithTag("custom-connector-icon-monogram")
                .assertWidthIsEqualTo(24.dp)
                .assertHeightIsEqualTo(24.dp)

            show(red)
            assertImage(Color.RED)

            show(blue)
            compose.onNodeWithTag("custom-connector-icon-monogram").assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        awaitImage()
        assertImage(Color.BLUE)
    }

    private fun awaitImage() {
        compose.waitUntil(5_000) {
            compose
                .onAllNodesWithTag("custom-connector-icon-image")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }

    private fun assertImage(color: Int) {
        val bitmap =
            compose
                .onNodeWithTag("custom-connector-icon-image")
                .assertWidthIsEqualTo(24.dp)
                .assertHeightIsEqualTo(24.dp)
                .captureToImage()
                .asAndroidBitmap()
        assertEquals(color, bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
    }

    private fun png(color: Int): String {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        val bytes = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)
        bitmap.recycle()
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes.toByteArray())
    }
}
