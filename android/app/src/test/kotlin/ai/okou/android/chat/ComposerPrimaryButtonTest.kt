package ai.okou.android.chat

import ai.okou.android.ComposeRuleFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.desc
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.isColorClose
import ai.okou.android.resolvePalette
import ai.okou.android.testInputModeManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp", application = TestOkouApplication::class)
internal class ComposerPrimaryButtonTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

    private fun descRes(id: Int) = desc(compose.activity.getString(id))

    private fun setThemedContent(content: @Composable () -> Unit) = compose.setContent {
        OkouTheme(dark = false, content = content)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun disabledActionButtonUsesMaterialDefaultDisabledColors() {
        var expectedContainer = Color.Unspecified
        var surfaceVariant = Color.Unspecified
        setThemedContent {
            val colors = MaterialTheme.colorScheme
            expectedContainer =
                IconButtonDefaults.filledIconButtonColors()
                    .disabledContainerColor
                    .compositeOver(colors.surface)
            surfaceVariant = colors.surfaceVariant
            Box(Modifier.background(colors.surface)) {
                ComposerPrimaryButton(
                    ComposerPrimaryRole.Send,
                    enabled = false,
                    onClick = {},
                )
            }
        }
        val pixels = descRes(UiR.string.composer_send).captureToImage().toPixelMap()
        val actual = pixels[pixels.width / 2, with(compose.density) { 8.dp.roundToPx() }]
        assertTrue(
            "Expected M3 default disabled container $expectedContainer, saw $actual",
            isColorClose(actual, expectedContainer, tolerance = 2f / 255f),
        )
        assertFalse(
            "Disabled action button must not use surfaceVariant ($surfaceVariant)",
            isColorClose(actual, surfaceVariant, tolerance = 2f / 255f),
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun enabledSendDrawsOnPrimaryActionKeyboardFocusOutline() {
        val keyboardMode = testInputModeManager({ InputMode.Keyboard }) { true }
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        // Send is the amber primary action, so its focus edge is the ink drawn on amber.
        val edge = okouColors(dark = false).onPrimaryAction
        setThemedContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboardMode) {
                Box(Modifier.background(colors.surface).padding(8.dp)) {
                    ComposerPrimaryButton(
                        ComposerPrimaryRole.Send,
                        enabled = true,
                        onClick = {},
                    )
                }
            }
        }
        val button = descRes(UiR.string.composer_send)
        val before = button.assertIsDisplayed().captureToImage().toPixelMap()
        button.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val after = button.captureToImage().toPixelMap()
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
        assertTrue(
            "Enabled Send should draw an onPrimaryAction keyboard focus outline",
            added,
        )
    }
}
