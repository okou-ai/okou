package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.*
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp")
internal class ComposerPrimaryButtonTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

    private fun descRes(id: Int) = desc(compose.activity.getString(id))

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun sendAndPageSwitchTogetherBetweenWebPalettesAndAppearances() {
        val palette = mutableStateOf(OkouColorPalette.DEFAULT)
        val dark = mutableStateOf(false)
        compose.setContent {
            OkouTheme(dark.value, palette.value) {
                Box(Modifier.background(MaterialTheme.colorScheme.background).padding(8.dp)) {
                    ComposerPrimaryButton(ComposerPrimaryRole.Send, enabled = true, onClick = {})
                }
            }
        }
        fun checkColors(page: Color, send: Color, lightArrow: Boolean) {
            val pixels = compose.onRoot().pixels()
            assertEquals(page, pixels[1, 1])
            val button = descRes(UiR.string.composer_send).pixels()
            assertEquals(send, button[button.width / 2, with(compose.density) { 8.dp.roundToPx() }])
            // The arrow stem crosses the center. Allow for antialiasing at low densities.
            val arrow = button[button.width / 2, button.height / 2]
            assertEquals(lightArrow, arrow.luminance() > send.luminance())
        }
        checkColors(Color.White, Color(0xFFFFA500), lightArrow = false)
        onIdle { palette.value = OkouColorPalette.BLUE_HORIZON }
        checkColors(Color(0xFFFBFCFD), Color(0xFF3758A1), lightArrow = true)
        onIdle { dark.value = true }
        checkColors(Color(0xFF222325), Color(0xFF6A8EDC), lightArrow = true)
        onIdle { palette.value = OkouColorPalette.DEFAULT }
        checkColors(Color(0xFF242321), Color(0xFFFFA500), lightArrow = false)
    }
}
