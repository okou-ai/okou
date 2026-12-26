package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.*
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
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

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun disabledActionButtonStaysOnTheTonalFill() {
        var expectedContainer = Color.Unspecified
        var surfaceVariant = Color.Unspecified
        compose.setOkouContent {
            val colors = MaterialTheme.colorScheme
            val okou = LocalOkouColors.current
            expectedContainer = okou.tonalFill.compositeOver(okou.composerFill)
            surfaceVariant = colors.surfaceVariant
            Box(Modifier.background(colors.surface)) {
                ComposerPrimaryButton(ComposerPrimaryRole.Send, enabled = false, onClick = {})
            }
        }
        val pixels = descRes(UiR.string.composer_send).pixels()
        val actual = pixels[pixels.width / 2, with(compose.density) { 8.dp.roundToPx() }]
        val diagnostic = "Expected the disabled container $expectedContainer, saw $actual"
        assertTrue(diagnostic, isColorClose(actual, expectedContainer, tolerance = 2f / 255f))
        val message = "Disabled action button must not use surfaceVariant ($surfaceVariant)"
        assertFalse(message, isColorClose(actual, surfaceVariant, tolerance = 2f / 255f))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun enabledSendDrawsOnPrimaryActionKeyboardFocusOutline() {
        val keyboardMode = testInputModeManager({ InputMode.Keyboard }) { true }
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        // Send is the amber primary action, so its focus edge is the ink drawn on amber.
        val edge = okouColors(dark = false).onPrimaryAction
        compose.setOkouContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboardMode) {
                Box(Modifier.background(colors.surface).padding(8.dp)) {
                    ComposerPrimaryButton(ComposerPrimaryRole.Send, enabled = true, onClick = {})
                }
            }
        }
        val button = descRes(UiR.string.composer_send)
        val before = button.assertIsDisplayed().pixels()
        button.focus(assertSuccess = false).assertIsFocused()
        val after = button.pixels()
        var added = false
        for (x in 0 until minOf(before.width, after.width)) {
            for (y in 0 until minOf(before.height, after.height)) {
                if (
                    after[x, y].toArgb() == edge.toArgb() && before[x, y].toArgb() != edge.toArgb()
                ) {
                    added = true
                    break
                }
            }
            if (added) break
        }
        assertTrue("Enabled Send should draw an onPrimaryAction keyboard focus outline", added)
    }
}
