package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.content.LocalChatCardActions
import ai.okou.android.designsystem.components.listsandrows.*
import ai.okou.android.designsystem.foundations.*
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.util.concurrent.TimeUnit
import org.junit.*
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

/** The edges and sizes every sheet and grouped row takes from the shared components. */
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h820dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedSheetAndRowTest : CoreUiActivityFixture() {

    private fun left(label: String): Dp =
        compose.onNodeWithText(label, useUnmergedTree = true).bounds().left

    private fun assertDp(expected: Dp, actual: Dp) = assertEquals(expected.value, actual.value, 1f)

    @Test
    fun sheetTitleSectionLabelRowAndNoteStartOnOneEdge() {
        compose.setOkouContent {
            SettingsSheet(title = "Chat options", onDismiss = {}) {
                OkouSectionHeader("Model")
                SettingsGroup {
                    OkouCheckRow("Balanced", selected = true, onClick = {})
                }
                OkouSectionNote("Applies to new messages.")
            }
        }

        for (label in listOf("Chat options", "Model", "Balanced", "Applies to new messages.")) {
            assertDp(32.dp, left(label))
        }
    }

    @Test
    fun choiceSheetDrawsItsOptionsOnOneCardOverTheGroupedGround() {
        lateinit var okou: OkouColors
        compose.setOkouContent {
            okou = LocalOkouColors.current
            SettingsChoiceSheet(
                title = "Repeat",
                dismiss = {},
                options = listOf("Never", "Daily", "Weekly"),
                selectedIndex = 1,
                optionKey = { it },
            ) { option, position ->
                val selected = option == "Daily"
                OkouCheckRow(option, selected, onClick = {}, modifier = position.testTag(option))
            }
        }

        assertDp(32.dp, left("Repeat"))
        assertDp(32.dp, left("Never"))
        for (option in listOf("Never", "Daily", "Weekly")) {
            val row = compose.onNodeWithTag(option)
            val bounds = row.bounds()
            assertDp(16.dp, bounds.left)
            assertDp(396.dp, bounds.right)
            val pixels = row.captureToImage().toPixelMap()
            assertEquals(option, okou.groupedRow, pixels[pixels.width / 2, pixels.height / 2])
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h800dp-390dpi")
    fun pendingSectionTitleKeepsTheFirstRowInPlaceAtFractionalDensity() {
        val title = mutableStateOf<String?>(null)
        compose.setOkouContent {
            SettingsSection(title.value) {
                SettingsGroup { SettingsRowPlaceholder(Modifier.testTag("first-row")) }
            }
        }
        compose.onAllNodes(isHeading()).assertCountEquals(0)
        val row = compose.onNodeWithTag("first-row", useUnmergedTree = true)
        val before = row.assertIsDisplayed().getUnclippedBoundsInRoot().top
        compose.runOnIdle { title.value = "Preview" }
        compose.onNode(isHeading() and hasText("Preview")).assertIsDisplayed()
        assertEquals(before, row.getUnclippedBoundsInRoot().top)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h892dp-mdpi", fontScale = 2f)
    fun switchRowsKeepTheirBoundsWhenShortLabelsArriveWithAndWithoutIcons() {
        val loading = mutableStateOf(true)
        compose.setOkouContent {
            Column {
                for (leading in listOf(false, true)) {
                    SettingsGroup {
                        repeat(3) { index ->
                            if (index > 0) {
                                SettingsDivider(
                                    startInset =
                                        if (leading) OkouListDefaults.DividerInsetWithLeading
                                        else OkouListDefaults.DividerInset,
                                )
                            }
                            val row = Modifier.testTag("switch-row")
                            if (loading.value) {
                                SettingsSwitchRowPlaceholder(row, leading)
                            } else {
                                SettingsSwitchRow(
                                    title = "Web",
                                    leading =
                                        if (leading) ({ SettingsIcon(R.drawable.okou_ic_check) })
                                        else null,
                                    supportingText = "Search",
                                    checked = true,
                                    onCheckedChange = {},
                                    modifier = row,
                                )
                            }
                        }
                    }
                }
            }
        }
        fun bounds() =
            compose.onAllNodesWithTag("switch-row", useUnmergedTree = true).let { rows ->
                rows.assertCountEquals(6)
                List(6) { rows[it].assertIsDisplayed().bounds() }
            }
        compose.onAllNodes(isToggleable() or hasClickAction()).assertCountEquals(0)
        val before = bounds()
        compose.runOnIdle { loading.value = false }
        compose.onAllNodes(isToggleable() and isEnabled()).assertCountEquals(6)
        assertEquals(before, bounds())
    }

    @Test
    fun placeholderValueFollowsTheLoadedRowsEdgeAtSmallWidthsAndLargeText() {
        val width = mutableStateOf(380.dp)
        val scale = mutableFloatStateOf(1f)
        compose.setOkouContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, scale.floatValue)) {
                Box(Modifier.width(width.value)) {
                    SettingsGroup {
                        SettingsRowPlaceholder(
                            leading = true,
                            value = {
                                OkouSkeletonLine(22.dp, Modifier.width(64.dp).testTag("value"))
                            },
                        ) {
                            OkouSkeletonBlock(Modifier.size(OkouIconSize.inline))
                        }
                        SettingsRow(
                            "Folder",
                            leading = { SettingsIcon(R.drawable.okou_ic_check) },
                            value = "Read",
                            supportingText = "Phone",
                            onClick = {},
                        )
                    }
                }
            }
        }
        val placeholder = compose.onNodeWithTag("value", useUnmergedTree = true)
        val value = compose.onNodeWithText("Read", useUnmergedTree = true)
        assertDp(value.bounds().right, placeholder.bounds().right)
        compose.runOnIdle { width.value = 300.dp }
        assertDp(value.bounds().left, placeholder.bounds().left)
        compose.runOnIdle {
            width.value = 380.dp
            scale.floatValue = 2f
        }
        assertDp(value.bounds().left, placeholder.bounds().left)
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
        fun width(tag: String) = compose.onNodeWithTag(tag).bounds().width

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
                    val items = listOf(WorkspaceMenuItem("Rename") {}, WorkspaceMenuItem("Pin") {})
                    WorkspaceMenu(expanded = true, items = items, close = {})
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
        compose.setOkouContent {
            okou = LocalOkouColors.current
            CompositionLocalProvider(LocalChatCardActions provides true) {
                Column(Modifier.background(okou.tokens.background)) {
                    OkouActionButton("Send", onClick = {}, modifier = Modifier.testTag("Send"))
                    OkouActionButton(
                        "Edit",
                        onClick = {},
                        modifier = Modifier.testTag("Edit"),
                        treatment = OkouActionTreatment.Outline,
                    )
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
            // Material's Android RippleDrawable fades out on the main Looper/SystemClock rather
            // than Compose's virtual mainClock, so advance both clocks before sampling pixels.
            compose.updateAndSettle {
                shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            }
            assertEquals(tag, rest.toArgb(), fill(tag).toArgb())
        }
    }

    private fun Color.sum(): Float = red + green + blue
}
