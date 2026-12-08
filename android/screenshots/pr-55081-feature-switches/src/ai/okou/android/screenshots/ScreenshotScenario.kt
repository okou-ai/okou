package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.SettingsApiFixture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitChatList
import ai.okou.android.openChatListSettings
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.LocaleManager
import android.view.WindowInsets
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val nav = ScreenshotNavigation(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication

    @Test fun lightAndActions() = capture(dark = false, large = false)

    @Test fun dark() = capture(dark = true, large = false)

    @Test fun largeText() = capture(dark = true, large = true)

    private fun capture(dark: Boolean, large: Boolean) {
        val auth = app.authentication as TestAuthentication
        val savedAuth = auth.state.value
        val savedService = app.chatService
        val savedPreferences = app.initialPreferences
        val savedApiPreferences = app.snapshotApiPreferences()
        val locales = requireNotNull(app.getSystemService(LocaleManager::class.java))
        val savedLocales = locales.applicationLocales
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
                SettingsApiFixture(fixture).enabledFeatureSwitches =
                    listOf("_debug", "remoteDevices")
                app.chatService = fixture.service
                auth.state.value =
                    testAuthenticationState(user = "feature-capture-${UUID.randomUUID()}")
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
                        val scroll =
                            By.pkg(app.packageName)
                                .clazz("android.widget.ScrollView")
                                .scrollable(true)
                        fun label(id: Int) = By.pkg(app.packageName).text(app.getString(id))
                        fun action(id: Int) =
                            By.pkg(app.packageName)
                                .clickable(true)
                                .enabled(true)
                                .hasDescendant(label(id))
                        fun awaitIme(visible: Boolean) {
                            check(
                                device.wait(
                                    object : Condition<UiDevice, Boolean> {
                                        override fun apply(value: UiDevice): Boolean {
                                            var actual = false
                                            scenario.onActivity {
                                                actual =
                                                    it.window.decorView.rootWindowInsets.isVisible(
                                                        WindowInsets.Type.ime(),
                                                    )
                                            }
                                            return actual == visible
                                        }
                                    },
                                    10_000,
                                ),
                            )
                        }
                        nav.reveal(
                                scroll,
                                action(R.string.settings_developer_options),
                                requireFullAction = true,
                            )
                            .click()
                        nav.await(label(R.string.settings_developer_build_commit))
                        if (!dark && !large) ScreenshotCapture.capture("developer-entry.png")
                        nav.reveal(
                                scroll,
                                action(R.string.settings_feature_switches),
                                requireFullAction = true,
                            )
                            .click()
                        nav.await(
                            By.pkg(app.packageName)
                                .desc(app.getString(R.string.settings_feature_switches_search)),
                        )
                        if (large) {
                            ScreenshotCapture.capture("switches-large-top.png")
                            nav.reveal(scroll, By.pkg(app.packageName).text("futureFeature"))
                            nav.scrollToEnd(scroll)
                            ScreenshotCapture.capture("switches-large-rows.png")
                        } else if (dark) {
                            ScreenshotCapture.capture("switches-dark.png")
                        } else {
                            ScreenshotCapture.capture("switches-light.png")
                            val search =
                                nav.await(
                                    By.pkg(app.packageName)
                                        .clazz("android.widget.EditText")
                                        .hasDescendant(
                                            By.desc(
                                                app.getString(
                                                    R.string.settings_feature_switches_search,
                                                ),
                                            ),
                                        ),
                                )
                            search.click()
                            search.text = "mcp"
                            nav.await(
                                By.pkg(app.packageName)
                                    .clazz("android.widget.EditText")
                                    .text("mcp"),
                            )
                            nav.await(By.pkg(app.packageName).text("mcpFormElicitation"))
                            check(
                                device.wait(
                                    Until.gone(By.pkg(app.packageName).text("remoteDevices")),
                                    10_000,
                                ),
                            )
                            awaitIme(true)
                            ScreenshotCapture.capture("switches-search.png")
                            check(device.pressBack())
                            awaitIme(false)
                            nav.await(
                                    By.pkg(app.packageName)
                                        .desc(app.getString(R.string.chat_search_clear)),
                                )
                                .click()
                            nav.await(By.pkg(app.packageName).text("remoteDevices"))
                            val filter =
                                app.getString(
                                    R.string.settings_feature_switches_maintainer_value,
                                    app.getString(
                                        R.string.settings_feature_switches_all_maintainers,
                                    ),
                                )
                            nav.reveal(
                                    scroll,
                                    By.pkg(app.packageName)
                                        .clickable(true)
                                        .hasDescendant(By.text(filter)),
                                    requireFullAction = true,
                                )
                                .click()
                            nav.await(
                                    By.pkg(app.packageName)
                                        .clickable(true)
                                        .hasDescendant(By.text("liangyou@okou.ai")),
                                )
                                .click()
                            nav.await(
                                By.pkg(app.packageName)
                                    .text(
                                        app.getString(
                                            R.string.settings_feature_switches_maintainer_value,
                                            "liangyou@okou.ai",
                                        ),
                                    ),
                            )
                            check(
                                device.wait(
                                    Until.gone(By.pkg(app.packageName).text("_debug")),
                                    10_000,
                                ),
                            )
                            nav.await(By.pkg(app.packageName).text("mcpFormElicitation"))
                            ScreenshotCapture.capture("switches-filter.png")
                            nav.await(
                                    By.pkg(app.packageName)
                                        .desc(app.getString(R.string.chat_more_actions)),
                                )
                                .click()
                            nav.await(label(R.string.settings_feature_switches_reset)).click()
                            nav.await(label(R.string.settings_feature_switches_reset_title))
                            ScreenshotCapture.capture("switches-reset.png")
                        }
                    } catch (failure: Throwable) {
                        val diagnosticId = UUID.randomUUID()
                        try {
                            ScreenshotCapture.capture("failure-$diagnosticId.png")
                        } catch (diagnostic: Throwable) {
                            failure.addSuppressed(diagnostic)
                        }
                        try {
                            TestStorage().openOutputFile("failure-$diagnosticId.xml").use {
                                device.dumpWindowHierarchy(it)
                            }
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
            restore { locales.applicationLocales = savedLocales }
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

    private fun overrideValue(command: String) =
        device
            .executeShellCommand(command)
            .lineSequence()
            .firstOrNull { it.startsWith("Override") }
            ?.substringAfter(": ")
            ?.trim()
}
