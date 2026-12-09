package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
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
    private val scroll = By.pkg(app.packageName).clazz("android.widget.ScrollView").scrollable(true)

    @Test fun light() = capture("light")

    @Test fun dark() = capture("dark")

    @Test fun compactLargeText() = capture("large")

    private fun capture(mode: String) {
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
        val large = mode == "large"
        try {
            device.executeShellCommand("wm size ${if (large) "960x2400" else "1080x2400"}")
            device.executeShellCommand("wm density 480")
            device.executeShellCommand(
                "settings put system font_scale ${if (large) "2.0" else "1.0"}",
            )
            app.initialPreferences =
                testPreferences()
                    .copy(
                        locale = UserPreferencesLocale.EN_US,
                        theme =
                            if (mode == "light") UserPreferencesTheme.LIGHT
                            else UserPreferencesTheme.DARK,
                    )
            app.restoreApiPreferences(emptyMap())
            ChatListApiFixture().use { fixture ->
                app.chatService = fixture.service
                auth.state.value =
                    testAuthenticationState(user = "license-capture-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    try {
                        device.awaitChatList(app)
                        scenario.onActivity {
                            check(
                                it.resources.configuration.screenWidthDp == if (large) 320 else 360,
                            )
                            check(it.resources.configuration.fontScale == if (large) 2f else 1f)
                        }
                        device.openChatListSettings(app)
                        val entryText = app.getString(R.string.settings_open_source_licenses)
                        val entry = nav.reveal(scroll, action(entryText), requireFullAction = true)
                        nav.await(label(app.getString(R.string.settings_about)))
                        if (mode == "light" || large)
                            ScreenshotCapture.capture("licenses-about-$mode.png")
                        entry.click()
                        val query = By.pkg(app.packageName).clazz("android.widget.EditText")
                        val searchBounds = nav.await(query).visibleBounds
                        val inset = (16 * app.resources.displayMetrics.density).toInt()
                        check(searchBounds.left == inset)
                        check(searchBounds.right in device.displayWidth - inset - 1..device.displayWidth - inset)
                        nav.await(label("Ably Pub/Sub"))
                        ScreenshotCapture.capture("licenses-list-$mode.png")
                        val (library, term) = when (mode) {
                            "dark" -> "Sentry Java" to "io.sentry:sentry:8.67.0"
                            "large" -> "Accompanist Drawable Painter library" to "com.google.accompanist:accompanist-drawablepainter"
                            else -> "CommonMark" to "org.commonmark:commonmark"
                        }
                        nav.await(query).click()
                        nav.await(query) { it.isFocused }
                        device.executeShellCommand("input text $term")
                        nav.await(query) { it.text == term }
                        nav.await(action(library))
                        fun imeVisible() = run {
                            var visible = false
                            scenario.onActivity {
                                visible =
                                    it.window.decorView.rootWindowInsets.isVisible(
                                        WindowInsets.Type.ime(),
                                    )
                            }
                            visible
                        }
                        if (imeVisible()) {
                            check(device.pressBack())
                            check(
                                device.wait(
                                    object : Condition<UiDevice, Boolean> {
                                        override fun apply(value: UiDevice) = !imeVisible()
                                    },
                                    5_000,
                                ),
                            )
                        }
                        nav.await(action(library)).click()
                        nav.await(label(app.getString(R.string.settings_license_artifacts)))
                        val detailName =
                            if (mode == "dark") "licenses-notices-dark.png"
                            else "licenses-detail-$mode.png"
                        if (mode == "dark")
                            nav.reveal(
                                scroll,
                                By.pkg(app.packageName).textStartsWith("# Third-Party Software Notices"),
                            )
                        ScreenshotCapture.capture(detailName)
                        if (large) {
                            nav.reveal(scroll, By.pkg(app.packageName).textStartsWith("Apache License"))
                            ScreenshotCapture.capture("licenses-text-large.png")
                        }
                        nav.await(By.pkg(app.packageName).desc(app.getString(R.string.back)))
                            .click()
                        nav.await(query)
                        nav.await(action(library))
                        nav.await(By.pkg(app.packageName).desc(app.getString(R.string.back)))
                            .click()
                        nav.await(action(entryText))
                    } catch (failure: Throwable) {
                        runCatching { ScreenshotCapture.capture("$mode-failure.png") }.onFailure(failure::addSuppressed)
                        runCatching {
                            TestStorage().openOutputFile("$mode-failure.xml").use {
                                device.dumpWindowHierarchy(it)
                            }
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

    private fun label(text: String) = By.pkg(app.packageName).text(text)

    private fun action(text: String) =
        By.pkg(app.packageName).clickable(true).enabled(true).hasDescendant(label(text))

    private fun overrideValue(command: String) =
        device
            .executeShellCommand(command)
            .lineSequence()
            .firstOrNull { it.startsWith("Override") }
            ?.substringAfter(": ")
            ?.trim()
}
