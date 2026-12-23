package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.content.ChatCardButton
import ai.okou.android.designsystem.components.content.ChatCardButtonEmphasis
import ai.okou.android.designsystem.components.listsandrows.OkouCheckRow
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.components.listsandrows.OkouRowIcon
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.designsystem.components.listsandrows.OkouSectionNote
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouColors
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The edges and sizes every sheet and grouped row takes from the shared components. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h820dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedSheetAndRowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun left(label: String): Dp =
        compose.onNodeWithText(label, useUnmergedTree = true).getUnclippedBoundsInRoot().left

    private fun assertDp(expected: Dp, actual: Dp) = assertEquals(expected.value, actual.value, 1f)

    @Test
    fun sheetTitleSectionLabelRowAndNoteStartOnOneEdge() {
        compose.setContent {
            OkouTheme(dark = false) {
                SettingsSheet(title = "Chat options", onDismiss = {}) {
                    OkouSectionHeader("Model")
                    SettingsGroup {
                        OkouCheckRow("Balanced", selected = true, onClick = {})
                    }
                    OkouSectionNote("Applies to new messages.")
                }
            }
        }

        for (label in listOf("Chat options", "Model", "Balanced", "Applies to new messages.")) {
            assertDp(32.dp, left(label))
        }
    }

    @Test
    fun choiceSheetDrawsItsOptionsOnOneCardOverTheGroupedGround() {
        lateinit var okou: OkouColors
        compose.setContent {
            OkouTheme(dark = false) {
                okou = LocalOkouColors.current
                SettingsChoiceSheet(
                    title = "Repeat",
                    dismiss = {},
                    options = listOf("Never", "Daily", "Weekly"),
                    selectedIndex = 1,
                    optionKey = { it },
                ) { option, position ->
                    OkouCheckRow(
                        option,
                        selected = option == "Daily",
                        onClick = {},
                        modifier = position.testTag(option),
                    )
                }
            }
        }

        assertDp(32.dp, left("Repeat"))
        assertDp(32.dp, left("Never"))
        for (option in listOf("Never", "Daily", "Weekly")) {
            val row = compose.onNodeWithTag(option)
            val bounds = row.getUnclippedBoundsInRoot()
            assertDp(16.dp, bounds.left)
            assertDp(396.dp, bounds.right)
            val pixels = row.captureToImage().toPixelMap()
            assertEquals(option, okou.groupedRow, pixels[pixels.width / 2, pixels.height / 2])
        }
    }

    @Test
    fun leadingIconsFollowTheTextUpToTheCapAndTheChevronKeepsItsSize() {
        val fontScale = mutableFloatStateOf(1f)
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale.floatValue)) {
                OkouTheme(dark = false) {
                    Column {
                        OkouRowIcon(R.drawable.okou_ic_check, Modifier.testTag("slot"))
                        OkouRowChevron(Modifier.testTag("chevron"))
                    }
                }
            }
        }
        fun width(tag: String) = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot().width

        assertDp(28.dp, width("slot"))
        assertDp(16.dp, width("chevron"))
        compose.runOnIdle { fontScale.floatValue = 0.85f }
        assertDp(28.dp, width("slot"))
        compose.runOnIdle { fontScale.floatValue = 2f }
        assertDp(28.dp * 1.6f, width("slot"))
        assertDp(16.dp, width("chevron"))
    }

    @Test
    fun menusStandOutByTheirFillAloneInBothAppearances() {
        val dark = mutableStateOf(false)
        lateinit var okou: OkouColors
        compose.setContent {
            OkouTheme(dark = dark.value) {
                okou = LocalOkouColors.current
                Box(Modifier.size(48.dp)) {
                    WorkspaceMenu(
                        expanded = true,
                        items = listOf(WorkspaceMenuItem("Rename") {}, WorkspaceMenuItem("Pin") {}),
                        close = {},
                    )
                }
            }
        }

        for (appearance in listOf(false, true)) {
            compose.runOnIdle { dark.value = appearance }
            val pixels = compose.onNodeWithTag("workspace_popup").captureToImage().toPixelMap()
            val edge = pixels[0, pixels.height / 2]
            assertEquals("dark $appearance", pixels[4, pixels.height / 2].toArgb(), edge.toArgb())
            if (appearance) {
                assertNotEquals(okou.tokens.sidebar.toArgb(), edge.toArgb())
                assertNotEquals(okou.tokens.background.toArgb(), edge.toArgb())
            }
        }
    }

    @Test
    fun cardButtonsDeepenUnderAFingerAndRecover() {
        lateinit var okou: OkouColors
        compose.setContent {
            OkouTheme(dark = false) {
                okou = LocalOkouColors.current
                Column(Modifier.background(okou.tokens.background)) {
                    ChatCardButton(
                        "Send",
                        onClick = {},
                        modifier = Modifier.testTag("Send"),
                        emphasis = ChatCardButtonEmphasis.Primary,
                    )
                    ChatCardButton("Edit", onClick = {}, modifier = Modifier.testTag("Edit"))
                }
            }
        }
        // Between the button's edge and its label.
        fun fill(tag: String): Color {
            val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
            return pixels[with(compose.density) { 5.dp.roundToPx() }, pixels.height / 2]
        }

        for ((tag, rest, pressed) in
            listOf(
                Triple("Send", okou.primaryAction, okou.primaryActionPressed),
                Triple(
                    "Edit",
                    okou.tonalFill.compositeOver(okou.tokens.background),
                    okou.tokens.statePressed.compositeOver(okou.fillPressed),
                ),
            )) {
            assertEquals(tag, rest.toArgb(), fill(tag).toArgb())
            val button = compose.onNodeWithTag(tag)
            button.performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(600)
            // Material's ripple lies over the fill, so the held color is at least the pressed one.
            assertTrue("$tag reaches its pressed fill", fill(tag).sum() <= pressed.sum() + 0.01f)
            button.performTouchInput { up() }
            compose.mainClock.advanceTimeBy(1_000)
            compose.waitForIdle()
            assertEquals(tag, rest.toArgb(), fill(tag).toArgb())
        }
    }

    private fun Color.sum(): Float = red + green + blue
}
