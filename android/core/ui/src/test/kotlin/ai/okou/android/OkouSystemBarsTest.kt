package ai.okou.android

import android.graphics.Color as AndroidColor
import android.view.Window
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.core.view.WindowCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class OkouSystemBarsTest : CoreUiActivityFixture() {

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
    fun phoneSheetWithoutWrappingSurfaceSyncsSystemBarsAndContentColor() {
        val dark = mutableStateOf(true)
        lateinit var modalWindow: Window
        var observedContent = Color.Unspecified
        var expectedOnSurface = Color.Unspecified
        compose.setContent {
            OkouTheme(dark.value) {
                // Verify SettingsModal never inherits outer LocalContentColor into sheet or bars.
                CompositionLocalProvider(LocalContentColor provides Color.Black) {
                    SettingsSheet(title = "App updates", onDismiss = {}) {
                        CaptureDialogWindow { modalWindow = it }
                        observedContent = LocalContentColor.current
                        expectedOnSurface = MaterialTheme.colorScheme.onSurface
                        Text("Up to date")
                    }
                }
            }
        }

        fun assertSheetTheme(lightBars: Boolean) = compose.runOnIdle {
            val bars = WindowCompat.getInsetsController(modalWindow, modalWindow.decorView)
            assertEquals(lightBars, bars.isAppearanceLightStatusBars)
            assertEquals(lightBars, bars.isAppearanceLightNavigationBars)
            assertFalse(modalWindow.isNavigationBarContrastEnforced)
            assertEquals(expectedOnSurface, observedContent)
        }

        assertSheetTheme(lightBars = false)
        assertNotEquals(Color.Black, observedContent)
        compose.runOnIdle { dark.value = false }
        assertSheetTheme(lightBars = true)
    }

    @Test
    fun forceDarkFullScreenModalFromLightThemeKeepsHostBarsAndAppliesDarkDialogBars() {
        compose.runOnUiThread { compose.activity.enableOkouEdgeToEdge(dark = false) }
        lateinit var modalWindow: Window
        var observedContent = Color.Unspecified
        var expectedDarkOnSurface = Color.Unspecified
        compose.setContent {
            OkouTheme(dark = false) {
                SettingsModal(onDismiss = {}, fullScreen = true, forceDark = true) {
                    CaptureDialogWindow { modalWindow = it }
                    observedContent = LocalContentColor.current
                    expectedDarkOnSurface = MaterialTheme.colorScheme.onSurface
                    Text("Remote session")
                }
            }
        }

        compose.runOnIdle {
            val dialogBars = WindowCompat.getInsetsController(modalWindow, modalWindow.decorView)
            assertFalse(dialogBars.isAppearanceLightStatusBars)
            assertFalse(dialogBars.isAppearanceLightNavigationBars)
            assertFalse(modalWindow.isNavigationBarContrastEnforced)
            assertEquals(expectedDarkOnSurface, observedContent)

            val hostWindow = compose.activity.window
            val hostBars = WindowCompat.getInsetsController(hostWindow, hostWindow.decorView)
            assertTrue(hostBars.isAppearanceLightStatusBars)
            assertTrue(hostBars.isAppearanceLightNavigationBars)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideCenteredModalSyncsSystemBarAppearanceAndContentColor() {
        val dark = mutableStateOf(true)
        lateinit var modalWindow: Window
        var observedContent = Color.Unspecified
        var expectedOnSurface = Color.Unspecified
        compose.setContent {
            OkouTheme(dark.value) {
                SettingsSheet(title = "App updates", onDismiss = {}) {
                    CaptureDialogWindow { modalWindow = it }
                    observedContent = LocalContentColor.current
                    expectedOnSurface = MaterialTheme.colorScheme.onSurface
                    Text("Up to date")
                }
            }
        }

        fun assertWideTheme(lightBars: Boolean) = compose.runOnIdle {
            val bars = WindowCompat.getInsetsController(modalWindow, modalWindow.decorView)
            assertEquals(lightBars, bars.isAppearanceLightStatusBars)
            assertEquals(lightBars, bars.isAppearanceLightNavigationBars)
            assertEquals(expectedOnSurface, observedContent)
        }

        assertWideTheme(lightBars = false)
        compose.runOnIdle { dark.value = false }
        assertWideTheme(lightBars = true)
    }

    @Test
    fun activityEnableOkouEdgeToEdgeFollowsDarkModeWithoutNavBarContrastScrim() {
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

    @Test
    @Config(sdk = [28])
    fun applyOkouSystemBarsClearsLegacyBarColorsOnApi28() {
        compose.runOnUiThread {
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
    }

    @Suppress("DEPRECATION")
    private fun assertLegacyTransparentBars(window: Window) {
        assertEquals(AndroidColor.TRANSPARENT, window.statusBarColor)
        assertEquals(AndroidColor.TRANSPARENT, window.navigationBarColor)
    }
}
