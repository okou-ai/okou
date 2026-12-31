package ai.okou.android

import android.util.TypedValue
import android.view.Window
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.core.view.WindowCompat
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class OkouSystemBarsTest : CoreUiActivityFixture() {

    private fun assertSelectionTheme(window: Window, light: Boolean) {
        val value = TypedValue()
        assertTrue(window.context.theme.resolveAttribute(android.R.attr.isLightTheme, value, true))
        assertEquals(light, value.data != 0)
    }

    @Test
    fun confirmationDialogRetainsTheDraftAndSelectionWhenTheToolbarThemeChanges() {
        val dark = mutableStateOf(false)
        lateinit var dialogWindow: Window
        compose.setContent {
            OkouTheme(dark.value) {
                OkouConfirmationDialog(
                    title = "Rename project",
                    confirm = "Save",
                    onDismiss = {},
                    onConfirm = {},
                ) {
                    CaptureDialogWindow { dialogWindow = it }
                    OkouOutlinedTextField(rememberTextFieldState(), "Project name")
                }
            }
        }

        val field = compose.onNode(hasSetTextAction())
        val selection = TextRange(0, 3)
        field.performTextReplacement("New project")
        field.performTextInputSelection(selection)
        compose.runOnIdle {
            assertSelectionTheme(dialogWindow, light = true)
            dark.value = true
        }
        field.assertTextContains("New project")
        assertEquals(
            selection,
            field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
        compose.runOnIdle { assertSelectionTheme(dialogWindow, light = false) }
    }

    @Test
    fun activityEnableOkouEdgeToEdgeFollowsDarkModeWithoutNavBarContrastScrim(): Unit =
        compose.runOnUiThread {
            val window = compose.activity.window
            val bars = WindowCompat.getInsetsController(window, window.decorView)

            compose.activity.enableOkouEdgeToEdge(dark = true)
            assertFalse(bars.isAppearanceLightStatusBars)
            assertFalse(bars.isAppearanceLightNavigationBars)
            assertFalse(window.isNavigationBarContrastEnforced)

            compose.activity.enableOkouEdgeToEdge(dark = false)
            assertTrue(bars.isAppearanceLightStatusBars)
            assertTrue(bars.isAppearanceLightNavigationBars)
            assertFalse(window.isNavigationBarContrastEnforced)
        }
}
