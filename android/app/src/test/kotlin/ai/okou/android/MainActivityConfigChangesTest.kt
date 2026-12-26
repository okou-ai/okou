package ai.okou.android

import ai.okou.android.preferences.resetApplicationLocale
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.Window
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.app.LocaleManagerCompat
import androidx.core.view.WindowCompat
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

internal const val EXPECTED_RUNTIME_CONFIG_CHANGES: Int =
    ActivityInfo.CONFIG_ORIENTATION or
        ActivityInfo.CONFIG_SCREEN_SIZE or
        ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or
        ActivityInfo.CONFIG_SCREEN_LAYOUT or
        ActivityInfo.CONFIG_KEYBOARD or
        ActivityInfo.CONFIG_KEYBOARD_HIDDEN or
        ActivityInfo.CONFIG_NAVIGATION or
        ActivityInfo.CONFIG_TOUCHSCREEN or
        ActivityInfo.CONFIG_COLOR_MODE or
        ActivityInfo.CONFIG_UI_MODE or
        ActivityInfo.CONFIG_FONT_SCALE or
        ActivityInfo.CONFIG_MCC or
        ActivityInfo.CONFIG_MNC

internal const val EXCLUDED_RUNTIME_CONFIG_CHANGES: Int =
    ActivityInfo.CONFIG_LOCALE or
        ActivityInfo.CONFIG_LAYOUT_DIRECTION or
        ActivityInfo.CONFIG_DENSITY or
        ActivityInfo.CONFIG_FONT_WEIGHT_ADJUSTMENT

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
internal class MainActivityConfigChangesTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    private fun buildMainActivity() =
        Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(app, MainActivity::class.java),
        )

    private fun hasBars(window: Window, light: Boolean): Boolean {
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        return bars.isAppearanceLightStatusBars == light &&
            bars.isAppearanceLightNavigationBars == light
    }

    @Test
    @Config(qualifiers = "en-rUS-w411dp-h731dp-notnight-mdpi-nokeys")
    fun handledRuntimeConfigChangesKeepMainActivityAndUpdateBarsAndModal() = withQualifiers {
        val previousFontScale = RuntimeEnvironment.getFontScale()
        val controller = buildMainActivity()
        try {
            controller.setup()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithContentDescription("Chats").fetchSemanticsNodes().isNotEmpty()
            }
            val initialActivity = controller.get()
            val initialSession = initialActivity.sessionModel()
            compose.waitUntil(5_000) { hasBars(initialActivity.window, light = true) }

            compose.openChatListSettings()
            compose.onNodeWithText("Color theme").performScrollTo().performClick()
            compose.onNode(isSelectable() and hasText("Default")).assertExists()
            compose.waitUntil(5_000) {
                val modal = ShadowDialog.getLatestDialog()?.window ?: return@waitUntil false
                hasBars(modal, light = true)
            }

            RuntimeEnvironment.setQualifiers("en-rUS-w731dp-h411dp-land-night-mdpi-qwerty")
            RuntimeEnvironment.setFontScale(1.5f)
            controller.configurationChange()

            val updated = controller.get()
            assertSame(initialActivity, updated)
            assertSame(initialSession, updated.sessionModel())
            assertEquals(
                Configuration.ORIENTATION_LANDSCAPE,
                updated.resources.configuration.orientation,
            )
            assertEquals(1.5f, updated.resources.configuration.fontScale, 0f)
            compose.onNode(isSelectable() and hasText("Default")).assertExists()
            compose.waitUntil(5_000) {
                val modal = ShadowDialog.getLatestDialog()?.window ?: return@waitUntil false
                hasBars(updated.window, light = false) && hasBars(modal, light = false)
            }
        } finally {
            RuntimeEnvironment.setFontScale(previousFontScale)
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w411dp-h731dp-notnight-mdpi")
    fun excludedDensityAndLocaleConfigChangesStillRecreateMainActivity() = withQualifiers {
        val controller = buildMainActivity()
        try {
            controller.setup()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithContentDescription("Chats").fetchSemanticsNodes().isNotEmpty()
            }
            val initialActivity = controller.get()

            RuntimeEnvironment.setQualifiers("+xxhdpi")
            controller.configurationChange()
            val afterDensity = controller.get()
            assertNotSame(initialActivity, afterDensity)

            RuntimeEnvironment.setQualifiers("+ja")
            controller.configurationChange()
            assertNotSame(afterDensity, controller.get())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [28], qualifiers = "en-rUS-w411dp-h731dp-notnight")
    fun api28UiModeChangePreservesInAppLocaleWithoutRecreatingMainActivity() = withQualifiers {
        val controller = buildMainActivity()
        try {
            controller.setup()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithContentDescription("Chats").fetchSemanticsNodes().isNotEmpty()
            }
            compose.openChatListSettings()
            compose.onNodeWithText("Language").performScrollTo().performClick()
            compose
                .onNodeWithText("日本語")
                .performScrollTo()
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(5_000) {
                LocaleManagerCompat.getApplicationLocales(controller.get())[0]?.language == "ja"
            }

            controller.recreate()
            compose.onNodeWithText("設定").assertExists()
            val japaneseActivity = controller.get()
            compose.waitUntil(5_000) { hasBars(japaneseActivity.window, light = true) }

            val nightConfig =
                Configuration(japaneseActivity.resources.configuration).apply {
                    uiMode =
                        (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                            Configuration.UI_MODE_NIGHT_YES
                }
            RuntimeEnvironment.setQualifiers("en-rUS-w411dp-h731dp-night")
            controller.configurationChange(nightConfig)

            val updated = controller.get()
            assertSame(japaneseActivity, updated)
            assertEquals("ja", LocaleManagerCompat.getApplicationLocales(updated)[0]?.language)
            assertEquals("ja", updated.resources.configuration.locales[0].language)
            compose.onNodeWithText("設定").assertExists()
            compose.waitUntil(5_000) { hasBars(updated.window, light = false) }
        } finally {
            try {
                controller.pause().stop().destroy()
            } finally {
                resetApplicationLocale()
            }
        }
    }
}
