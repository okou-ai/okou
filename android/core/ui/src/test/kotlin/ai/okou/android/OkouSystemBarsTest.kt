package ai.okou.android

import ai.okou.android.designsystem.foundations.okouColors
import android.graphics.Color as AndroidColor
import android.util.TypedValue
import android.view.Window
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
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
    fun okouThemeProvidesOnSurfaceContentColorWithoutSurfaceAndResetsWhenNested() {
        var rootDarkContent = Color.Unspecified
        var expectedDarkOnSurface = Color.Unspecified
        var outerLightContent = Color.Unspecified
        var nestedDarkContent = Color.Unspecified
        compose.setContent {
            OkouTheme(dark = true) {
                rootDarkContent = LocalContentColor.current
                expectedDarkOnSurface = MaterialTheme.colorScheme.onSurface
            }
            OkouTheme(dark = false) {
                outerLightContent = LocalContentColor.current
                OkouTheme(dark = true) { nestedDarkContent = LocalContentColor.current }
            }
        }

        compose.runOnIdle {
            assertEquals(expectedDarkOnSurface, rootDarkContent)
            assertNotEquals(Color.Black, rootDarkContent)
            assertEquals(expectedDarkOnSurface, nestedDarkContent)
            assertNotEquals(outerLightContent, nestedDarkContent)
        }
    }

    @Test
    fun phoneSheetWithoutWrappingSurfaceSyncsSystemBarsAndContentColor() =
        checkSheetTheme(phone = true)

    private fun checkSheetTheme(phone: Boolean) {
        val dark = mutableStateOf(true)
        lateinit var modalWindow: Window
        var observedContent = Color.Unspecified
        var expectedOnSurface = Color.Unspecified
        compose.setContent {
            OkouTheme(dark.value) {
                // Verify SettingsModal never inherits outer LocalContentColor into sheet or bars.
                val sheet: @Composable () -> Unit = {
                    SettingsSheet(title = "App updates", onDismiss = {}) {
                        CaptureDialogWindow { modalWindow = it }
                        observedContent = LocalContentColor.current
                        expectedOnSurface = MaterialTheme.colorScheme.onSurface
                        Text("Up to date")
                    }
                }
                if (phone)
                    CompositionLocalProvider(
                        LocalContentColor provides Color.Black,
                        content = sheet,
                    )
                else sheet()
            }
        }

        fun assertSheetTheme(lightBars: Boolean) = compose.runOnIdle {
            assertSelectionTheme(modalWindow, lightBars)
            val bars = WindowCompat.getInsetsController(modalWindow, modalWindow.decorView)
            assertEquals(lightBars, bars.isAppearanceLightStatusBars)
            assertEquals(lightBars, bars.isAppearanceLightNavigationBars)
            if (phone) assertFalse(modalWindow.isNavigationBarContrastEnforced)
            assertEquals(expectedOnSurface, observedContent)
        }

        assertSheetTheme(lightBars = false)
        if (phone) assertNotEquals(Color.Black, observedContent)
        compose.runOnIdle { dark.value = false }
        assertSheetTheme(lightBars = true)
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
    fun forcedDarkModalFollowsWorkspacePaletteAndKeepsHostBarsLight() {
        compose.runOnUiThread { compose.activity.enableOkouEdgeToEdge(dark = false) }
        val palette = mutableStateOf(OkouColorPalette.BLUE_HORIZON)
        lateinit var modalWindow: Window
        var observedContent = Color.Unspecified
        var observedPrimary = Color.Unspecified
        var observedAction = Color.Unspecified
        compose.setContent {
            OkouTheme(dark = false, palette = palette.value) {
                SettingsModal(onDismiss = {}, fullScreen = true, forceDark = true) {
                    CaptureDialogWindow { modalWindow = it }
                    observedContent = LocalContentColor.current
                    observedPrimary = MaterialTheme.colorScheme.primary
                    OkouActionSurface(onClick = {}, treatment = OkouActionTreatment.Text) {
                        observedAction = LocalContentColor.current
                        Text("Reconnect at 1080p")
                    }
                }
            }
        }

        fun assertModalTheme() = compose.runOnIdle {
            val expected = okouColors(dark = true, palette = palette.value)
            assertEquals(expected.scheme.onSurface, observedContent)
            assertEquals(expected.scheme.primary, observedPrimary)
            assertEquals(expected.textAction, observedAction)

            assertSelectionTheme(modalWindow, light = false)
            val dialogBars = WindowCompat.getInsetsController(modalWindow, modalWindow.decorView)
            assertFalse(dialogBars.isAppearanceLightStatusBars)
            assertFalse(dialogBars.isAppearanceLightNavigationBars)
            assertFalse(modalWindow.isNavigationBarContrastEnforced)

            val hostWindow = compose.activity.window
            val hostBars = WindowCompat.getInsetsController(hostWindow, hostWindow.decorView)
            assertTrue(hostBars.isAppearanceLightStatusBars)
            assertTrue(hostBars.isAppearanceLightNavigationBars)
        }

        assertModalTheme()
        compose.runOnIdle { palette.value = OkouColorPalette.DAYDREAM }
        assertModalTheme()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideCenteredModalSyncsSystemBarAppearanceAndContentColor() = checkSheetTheme(phone = false)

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

    @Test
    @Config(sdk = [28])
    fun applyOkouSystemBarsClearsLegacyBarColorsOnApi28(): Unit = compose.runOnUiThread {
        val window = compose.activity.window
        val bars = WindowCompat.getInsetsController(window, window.decorView)

        window.applyOkouSystemBars(dark = true, edgeToEdge = true)
        assertLegacyTransparentBars(window)
        assertFalse(bars.isAppearanceLightStatusBars)
        assertFalse(bars.isAppearanceLightNavigationBars)

        window.applyOkouSystemBars(dark = false, edgeToEdge = true)
        assertLegacyTransparentBars(window)
        assertTrue(bars.isAppearanceLightStatusBars)
        assertTrue(bars.isAppearanceLightNavigationBars)
    }

    @Suppress("DEPRECATION")
    private fun assertLegacyTransparentBars(window: Window) {
        assertEquals(AndroidColor.TRANSPARENT, window.statusBarColor)
        assertEquals(AndroidColor.TRANSPARENT, window.navigationBarColor)
    }
}
