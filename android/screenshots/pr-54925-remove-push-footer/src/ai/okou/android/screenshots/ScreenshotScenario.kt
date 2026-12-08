package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitChatList
import ai.okou.android.openChatListSettings
import ai.okou.android.push.NotificationPostResult
import ai.okou.android.push.PushRegistrationState
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.LocaleManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication

    @Test fun lightDiagnostics() = capture(dark = false, large = false)

    @Test fun darkDiagnostics() = capture(dark = true, large = false)

    @Test fun largeDiagnostics() = capture(dark = true, large = true)

    private fun capture(dark: Boolean, large: Boolean) {
        val auth = app.authentication as TestAuthentication
        val savedAuth = auth.state.value
        val savedService = app.chatService
        val savedPreferences = app.initialPreferences
        val savedApiPreferences = app.snapshotApiPreferences()
        val localeManager = requireNotNull(app.getSystemService(LocaleManager::class.java))
        val savedLocales = localeManager.applicationLocales
        val savedSize = overrideValue("wm size")
        val savedDensity = overrideValue("wm density")
        val savedFont = device.executeShellCommand("settings get system font_scale").trim()
        val failures = mutableListOf<Throwable>()
        try {
            device.executeShellCommand("wm size ${if (large) "960x2400" else "1080x2400"}")
            device.executeShellCommand("wm density 480")
            device.executeShellCommand(
                "settings put system font_scale ${if (large) "2.0" else "1.0"}",
            )
            app.initialPreferences =
                testPreferences()
                    .copy(
                        locale = UserPreferencesLocale.ZH_HANS,
                        colorTheme = UserPreferencesColorTheme.DEEP_LAGOON,
                        theme = if (dark) UserPreferencesTheme.DARK else UserPreferencesTheme.LIGHT,
                    )
            app.restoreApiPreferences(emptyMap())
            ChatListApiFixture().use { fixture ->
                SettingsApiFixture(fixture).enabledFeatureSwitches = listOf("_debug")
                app.chatService = fixture.service
                auth.state.value = testAuthenticationState(user = "footer-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    try {
                        check(
                            device.wait(
                                object : Condition<UiDevice, Boolean> {
                                    override fun apply(value: UiDevice) =
                                        app.resources.configuration.locales[0].let {
                                            it.language == "zh" && it.script == "Hans"
                                        }
                                },
                                10_000,
                            ),
                        )
                        device.awaitChatList(app)
                        scenario.onActivity {
                            check(
                                it.resources.configuration.screenWidthDp <= if (large) 320 else 360,
                            )
                            check(it.resources.configuration.fontScale == if (large) 2f else 1f)
                        }
                        device.openChatListSettings(app)
                        reveal(
                                By.pkg(app.packageName)
                                    .clickable(true)
                                    .enabled(true)
                                    .hasDescendant(label(R.string.settings_developer_options)),
                            )
                            .click()
                        await(label(R.string.settings_push_diagnostics))
                        val session = requireNotNull(auth.state.value.session)
                        app.pushDiagnostics.recordRegistration(
                            session,
                            PushRegistrationState.Registered("screenshot-installation", 1),
                        )
                        app.pushDiagnostics.beginReceipt()(
                            session,
                            NotificationPostResult.ForegroundSuppressed,
                        )
                        check(
                            device.wait(
                                object : Condition<UiDevice, Boolean> {
                                    override fun apply(value: UiDevice) =
                                        current(
                                            detail(R.string.settings_push_diagnostics_checking),
                                        ) == null
                                },
                                10_000,
                            ),
                        )
                        if (large) {
                            ScreenshotCapture.capture("developer-large-top.png")
                            reveal(detail(R.string.settings_push_diagnostics_foreground))
                            await(detail(R.string.settings_push_diagnostics_registered))
                            ScreenshotCapture.capture("developer-large-records.png")
                        } else {
                            await(detail(R.string.settings_push_diagnostics_registered))
                            await(detail(R.string.settings_push_diagnostics_foreground))
                            ScreenshotCapture.capture(
                                "developer-${if (dark) "dark" else "light"}.png",
                            )
                        }
                    } catch (failure: Throwable) {
                        try {
                            ScreenshotCapture.capture(
                                "diagnostics-failure-${UUID.randomUUID()}.png",
                            )
                        } catch (diagnostic: Throwable) {
                            failure.addSuppressed(diagnostic)
                        }
                        throw failure
                    }
                }
            }
        } catch (failure: Throwable) {
            failures += failure
        } finally {
            fun restore(action: () -> Unit) {
                try {
                    action()
                } catch (failure: Throwable) {
                    failures += failure
                }
            }
            restore { auth.state.value = savedAuth }
            restore { app.chatService = savedService }
            restore { app.initialPreferences = savedPreferences }
            restore { app.restoreApiPreferences(savedApiPreferences) }
            restore { localeManager.applicationLocales = savedLocales }
            restore {
                device.executeShellCommand(
                    if (savedFont.toFloatOrNull() == null) "settings delete system font_scale"
                    else "settings put system font_scale $savedFont",
                )
            }
            restore { device.executeShellCommand("wm size ${savedSize ?: "reset"}") }
            restore { device.executeShellCommand("wm density ${savedDensity ?: "reset"}") }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun current(selector: BySelector): UiObject2? {
        check(instrumentation.uiAutomation.clearCache())
        return device.findObject(selector)
    }

    private fun await(selector: BySelector) =
        checkNotNull(
            device.wait(
                object : Condition<UiDevice, UiObject2?> {
                    override fun apply(value: UiDevice) = current(selector)
                },
                10_000,
            ),
        ) {
            "Expected native control: $selector"
        }

    private fun reveal(selector: BySelector): UiObject2 {
        repeat(10) {
            device.waitForIdle()
            val item = current(selector)
            val minimumHeight = (48 * app.resources.displayMetrics.density).toInt()
            if (item != null) {
                val bounds = item.visibleBounds
                if (
                    bounds.height() >= minimumHeight &&
                        bounds.bottom < device.displayHeight - minimumHeight
                ) {
                    return item
                }
            }
            device.swipe(
                device.displayWidth / 2,
                device.displayHeight * 4 / 5,
                device.displayWidth / 2,
                device.displayHeight / 3,
                24,
            )
        }
        error("The native diagnostics control is not fully visible: $selector")
    }

    private fun label(id: Int) = By.pkg(app.packageName).text(app.getString(id))

    private fun detail(id: Int) = By.pkg(app.packageName).textContains(app.getString(id))

    private fun overrideValue(command: String) =
        device
            .executeShellCommand(command)
            .lineSequence()
            .firstOrNull { it.startsWith("Override") }
            ?.substringAfter(": ")
            ?.trim()
}
