package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.listsandrows.*
import ai.okou.android.designsystem.foundations.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import org.junit.*
import org.junit.Assert.*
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
}
