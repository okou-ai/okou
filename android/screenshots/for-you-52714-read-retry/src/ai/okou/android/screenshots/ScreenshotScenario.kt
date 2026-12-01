package ai.okou.android.screenshots

import ai.okou.android.ForYouApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun retryRecoversTheFirstRead() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChat = app.chatService
        val oldComposer = app.composerService
        val oldFeed = app.forYouService
        val oldInitialPreferences = app.initialPreferences
        val oldPrefs = app.snapshotApiPreferences()
        val oldLocales = AppCompatDelegate.getApplicationLocales()

        fun text(label: String) = By.pkg(app.packageName).text(label)

        fun find(label: String) = checkNotNull(
            device.wait(Until.findObject(text(label)), 8_000),
        ) { "Missing $label" }

        ForYouApiFixture().use { fixture ->
            try {
                fixture.failCards = true
                fixture.firstSuggestionTitle = "把访谈反馈变成下周行动项"
                app.initialPreferences = testPreferences().copy(locale = UserPreferencesLocale.ZH_HANS)
                app.chatService = fixture.composer.service
                app.composerService = fixture.composer.service
                app.forYouService = fixture.service
                auth.state.value = testAuthenticationState(user = "for-you-retry-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use {
                    try {
                        find("为你推荐").click()
                        val heading = "暂时无法加载推荐内容"
                        find(heading)
                        val retry = find("重试")
                        check(retry.isEnabled)
                        ScreenshotCapture.capture("for-you-first-read-failure.png")

                        fixture.failCards = false
                        retry.click()
                        find(fixture.firstSuggestionTitle)
                        check(device.wait(Until.gone(text(heading)), 8_000))
                        check(!device.hasObject(text("重试")))
                        check(fixture.listVisits == 2)
                        ScreenshotCapture.capture("for-you-read-recovered.png")
                    } catch (error: Throwable) {
                        runCatching { ScreenshotCapture.capture("for-you-read-diagnostic.png") }
                        throw error
                    }
                }
            } finally {
                app.chatService = oldChat
                app.composerService = oldComposer
                app.forYouService = oldFeed
                app.initialPreferences = oldInitialPreferences
                app.restoreApiPreferences(oldPrefs)
                auth.state.value = oldAuth
                instrumentation.runOnMainSync { AppCompatDelegate.setApplicationLocales(oldLocales) }
            }
        }
    }
}
