package ai.okou.android

import ai.okou.android.api.generated.UserPreferencesColorTheme
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsRowColorsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
    private val surface = colors.surfaceContainerLow
    private val disabled = colors.onSurface.copy(alpha = 0.38f)

    @Test
    fun disabledSettingsRowCompositesEverySlotOnceInBothLayouts() {
        val stacked = mutableStateOf(false)
        var clicks = 0
        render {
            SettingsRow(
                "Image model",
                leading = { ColorSlot("leading") },
                modifier = Modifier.testTag("row"),
                value = "Confirmed model",
                onClick = { clicks++ },
                enabled = false,
                valueLeading = { ColorSlot("value icon") },
                supportingText = "Image generation is off",
                valueBelowTitle = stacked.value,
            )
        }
        val row = compose.onNodeWithTag("row").assertIsNotEnabled()
        row.performTouchInput { click() }
        assertEquals(0, clicks)
        for (valueBelowTitle in listOf(false, true)) {
            compose.runOnIdle { stacked.value = valueBelowTitle }
            assertTextColor(disabled, "Image model", "Confirmed model", "Image generation is off")
            assertSlotColor("leading", disabled.compositeOver(surface))
            assertSlotColor("value icon", disabled.compositeOver(surface))
            assertTrailingColor(row, disabled.compositeOver(surface))
        }
    }

    @Test
    fun disabledSwitchRowUsesTheSameContentColorAndKeepsItsConfirmedState() {
        val checked = mutableStateOf<Boolean?>(true)
        render {
            SettingsSwitchRow(
                "Image generation",
                leading = { ColorSlot("switch icon") },
                checked = checked.value,
                onCheckedChange = null,
                supportingText = "Tool availability",
            )
        }
        val row = compose.onNodeWithText("Image generation")
        row.assertIsNotEnabled().assertIsOn()
        assertTextColor(disabled, "Image generation", "Tool availability")
        assertSlotColor("switch icon", disabled.compositeOver(surface))
        compose.runOnIdle { checked.value = null }
        row.assertIsNotEnabled().assertHasNoClickAction()
        assertTextColor(disabled, "Image generation", "Tool availability")
        assertSlotColor("switch icon", disabled.compositeOver(surface))
    }

    @Test
    fun disabledRadioRetainsSelectionAndUsesOneColorOnBothSurfaces() {
        val selected = mutableStateOf(true)
        var clicks = 0
        render {
            SettingsRadioRow(
                "Model option",
                selected = selected.value,
                enabled = false,
                supportingText = "Restricted for this plan",
                modifier = Modifier.testTag("radio"),
                onClick = { clicks++ },
            )
        }
        val row = compose.onNodeWithTag("radio").assertIsNotEnabled().assertIsSelected()
        row.performTouchInput { click() }
        assertEquals(0, clicks)
        assertTextColor(disabled, "Model option", "Restricted for this plan")
        assertTrailingColor(row, disabled.compositeOver(colors.secondaryContainer))
        assertRowSurface(row, colors.secondaryContainer)
        compose.runOnIdle { selected.value = false }
        row.assertIsNotEnabled().assertIsNotSelected()
        assertTextColor(disabled, "Model option", "Restricted for this plan")
        assertTrailingColor(row, disabled.compositeOver(surface))
        assertRowSurface(row, surface)
    }

    @Test
    fun choiceUsesTheSelectedColorsWhenEnabledAndDimsEverySlotWhenDisabled() {
        val enabled = mutableStateOf(true)
        render {
            Column {
                SettingsChoiceRow(
                    "Current setting",
                    selected = true,
                    enabled = enabled.value,
                    onClick = {},
                    modifier = Modifier.testTag("check"),
                    leading = { ColorSlot("check icon") },
                    trailing = { Text("Details", color = it) },
                )
                SettingsChoiceRow(
                    "Custom indicator",
                    selected = true,
                    enabled = enabled.value,
                    onClick = {},
                    selectionIndicator = { ColorSlot("custom mark", it) },
                )
            }
        }
        val row = compose.onNodeWithTag("check").assertIsSelected().assertIsEnabled()
        assertTextColor(colors.onSecondaryContainer, "Current setting", "Details")
        assertTrailingColor(row, colors.onSecondaryContainer)
        assertRowSurface(row, colors.secondaryContainer)
        compose.runOnIdle { enabled.value = false }
        row.assertIsSelected().assertIsNotEnabled()
        assertTextColor(disabled, "Current setting", "Details", "Custom indicator")
        val expected = disabled.compositeOver(colors.secondaryContainer)
        assertTrailingColor(row, expected)
        assertSlotColor("check icon", expected)
        assertSlotColor("custom mark", expected)
        assertRowSurface(row, colors.secondaryContainer)
    }

    @Test
    fun radioLeadingSlotTracksSelectionAndDimsWhenDisabled() {
        val selected = mutableStateOf(false)
        val enabled = mutableStateOf(true)
        render {
            SettingsRadioRow(
                "Model option",
                selected = selected.value,
                enabled = enabled.value,
                supportingText = "Supporting detail",
                modifier = Modifier.testTag("radio-leading"),
                leading = { ColorSlot("radio icon") },
                onClick = {},
            )
        }
        assertSlotColor("radio icon", colors.onSurfaceVariant)

        compose.runOnIdle { selected.value = true }
        assertSlotColor("radio icon", colors.onSecondaryContainer)

        compose.runOnIdle { enabled.value = false }
        assertSlotColor("radio icon", disabled.compositeOver(colors.secondaryContainer))

        compose.runOnIdle { selected.value = false }
        assertSlotColor("radio icon", disabled.compositeOver(surface))
    }

    @Test
    fun settingsSectionLeadingSlotUsesOnSurfaceVariantAndMergesIntoOneHeading() {
        render {
            SettingsSection("ChatGPT", leading = { ColorSlot("section icon") }) {
                Text("Account row")
            }
        }
        assertSlotColor("section icon", colors.onSurfaceVariant)
        compose
            .onNode(isHeading() and hasText("ChatGPT"))
            .assertIsDisplayed()
            .assertTextEquals("ChatGPT")
        compose.onAllNodes(isHeading()).assertCountEquals(1)
    }

    private fun render(content: @Composable () -> Unit) {
        compose.setContent {
            OkouTheme(dark = false) { Surface(color = surface, content = content) }
        }
    }

    @Composable
    private fun ColorSlot(tag: String, color: Color = LocalContentColor.current) {
        Box(Modifier.size(20.dp).background(color).testTag(tag))
    }

    private fun assertTextColor(expected: Color, vararg texts: String) {
        for (text in texts) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(
                SemanticsActions.GetTextLayoutResult,
            ) {
                assertTrue(it(layouts))
            }
            assertEquals(text, expected, layouts.single().layoutInput.style.color)
        }
    }

    private fun assertSlotColor(tag: String, expected: Color) {
        val pixels =
            compose.onNodeWithTag(tag, useUnmergedTree = true).captureToImage().toPixelMap()
        assertTrue(tag, matches(pixels[pixels.width / 2, pixels.height / 2], expected))
    }

    private fun assertTrailingColor(row: SemanticsNodeInteraction, expected: Color) {
        val pixels = row.captureToImage().toPixelMap()
        val slotWidth = with(compose.density) { 40.dp.roundToPx() }
        val markerPresent =
            (pixels.width - slotWidth until pixels.width).any { x ->
                (0 until pixels.height).any { y -> matches(pixels[x, y], expected) }
            }
        assertTrue("Expected trailing marker with $expected", markerPresent)
    }

    private fun assertRowSurface(row: SemanticsNodeInteraction, expected: Color) {
        val pixels = row.captureToImage().toPixelMap()
        assertEquals(expected, pixels[pixels.width / 2, 2])
    }

    private fun matches(actual: Color, expected: Color): Boolean =
        abs(expected.red - actual.red) <= 1.5f / 255 &&
            abs(expected.green - actual.green) <= 1.5f / 255 &&
            abs(expected.blue - actual.blue) <= 1.5f / 255
}
