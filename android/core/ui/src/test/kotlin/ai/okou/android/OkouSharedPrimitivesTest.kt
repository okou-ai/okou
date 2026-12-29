package ai.okou.android

import ai.okou.android.core.ui.R as UiR
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class OkouSharedPrimitivesTest : CoreUiActivityFixture() {

    @Test
    fun okouConfirmationDialogOmitsCancelButtonWhenDismissLabelIsNull() {
        var confirmed = 0
        renderThemed(surfaceColor = null) {
            OkouConfirmationDialog(
                title = "Update Mac Studio",
                confirm = "Close",
                dismissLabel = null,
                onDismiss = {},
                onConfirm = { confirmed++ },
            ) {
                Text("This computer must be online to update remotely.")
            }
        }
        compose.waitForIdle()
        text("Update Mac Studio").assertIsDisplayed()
        text("Cancel").assertDoesNotExist()
        text("Close").assertIsDisplayed().performClick()
        assertEquals(1, confirmed)
    }

    private fun text(value: String, unmerged: Boolean = false) =
        compose.onNodeWithText(value, useUnmergedTree = unmerged)

    private fun renderThemed(
        keyboard: Boolean = false,
        acceptAllRequests: Boolean = true,
        surfaceColor: Color? = Color.Unspecified,
        content: @Composable () -> Unit,
    ) {
        val mode = if (keyboard) keyboardInputModeManager(acceptAllRequests) else null
        compose.setContent {
            CompositionLocalProvider(
                LocalInputModeManager provides (mode ?: LocalInputModeManager.current),
            ) {
                OkouTheme(dark = false) {
                    when (surfaceColor) {
                        null -> content()
                        Color.Unspecified -> Surface(content = content)
                        else -> Surface(color = surfaceColor, content = content)
                    }
                }
            }
        }
    }

    private val defaultColors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
    private val rowSurface = defaultColors.surfaceContainerLow

    @Test
    fun disabledSwitchShowsTheConfirmedChoiceAndCannotToggleWhileLoading() {
        val checked = mutableStateOf<Boolean?>(true)
        renderThemed(surfaceColor = rowSurface) {
            SettingsSwitchRow(
                "Image generation",
                leading = null,
                checked = checked.value,
                onCheckedChange = null,
                supportingText = "Tool availability",
            )
        }
        val row = text("Image generation")
        row.assertIsNotEnabled().assertIsOn()
        compose.runOnIdle { checked.value = null }
        row.assertIsNotEnabled().assertHasNoClickAction()
    }

    @Test
    fun settingsSectionMergesIntoOneHeading() {
        renderThemed(surfaceColor = rowSurface) {
            SettingsSection(
                "ChatGPT",
                leading = {
                    Icon(painterResource(UiR.drawable.okou_ic_add), contentDescription = null)
                },
            ) {
                Text("Account row")
            }
        }
        compose
            .onNode(isHeading() and hasText("ChatGPT"))
            .assertIsDisplayed()
            .assertTextEquals("ChatGPT")
        compose.onAllNodes(isHeading()).assertCountEquals(1)
    }
}
