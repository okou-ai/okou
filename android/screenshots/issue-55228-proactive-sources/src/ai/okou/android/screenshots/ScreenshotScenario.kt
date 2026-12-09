package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ProactiveSettingsApiFixture
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.openChatListSettings
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication

    @Test fun light() = capture("light", dark = false)

    @Test fun dark() = capture("dark", dark = true)

    @Test fun narrowLight() = capture("large-light", dark = false, narrow = true)

    @Test fun narrowDark() = capture("large-dark", dark = true, narrow = true)

    private fun capture(name: String, dark: Boolean, narrow: Boolean = false) {
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previousChat = app.chatService
        val previousProactive = app.proactivePreferencesService
        val previousInitialPreferences = app.initialPreferences
        val preferences = app.snapshotApiPreferences()
        val size = device.executeShellCommand("wm size").substringAfter("Override size:", "").trim()
        val density =
            device.executeShellCommand("wm density").substringAfter("Override density:", "").trim()
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val night = device.executeShellCommand("cmd uimode night").substringAfter(':').trim()
        val api = ChatListApiFixture()
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        try {
            if (narrow) {
                device.executeShellCommand("wm size 320x800")
                device.executeShellCommand("wm density 160")
                device.executeShellCommand("settings put system font_scale 2.0")
            }
            device.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}")
            DefaultModelApiFixture(api).selectAutoElsewhere()
            ProactiveSettingsApiFixture(api).apply {
                morningEnabled = true
                offers = false
            }
            app.chatService = api.service
            app.proactivePreferencesService = api.service.proactivePreferences
            app.initialPreferences = testPreferences()
            auth.state.value = testAuthenticationState(user = "proactive-$name")
            activity = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            activity.onActivity {
                val configuration = it.resources.configuration
                assertEquals(
                    if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO,
                    configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK,
                )
                if (narrow) {
                    assertEquals(320, configuration.screenWidthDp)
                    assertEquals(2f, configuration.fontScale, 0.01f)
                }
            }
            device.openChatListSettings(app)
            val scroll = By.pkg(app.packageName).scrollable(true)
            val entry =
                By.pkg(app.packageName)
                    .enabled(true)
                    .clickable(true)
                    .hasDescendant(By.text(app.getString(R.string.settings_proactive_services)))
            navigation.reveal(scroll, entry, requireFullAction = true).click()
            navigation.await(
                By.pkg(app.packageName)
                    .text(app.getString(R.string.settings_proactive_scope, "Workspace A")),
            )
            fun switch(id: Int, checked: Boolean) =
                By.pkg(app.packageName)
                    .checkable(true)
                    .checked(checked)
                    .enabled(true)
                    .hasDescendant(By.text(app.getString(id)))

            val whatsNew = switch(R.string.settings_whats_new, true)
            val offers = switch(R.string.settings_offers, false)
            val system = switch(R.string.settings_system_updates, true)
            val hint =
                By.pkg(app.packageName).text(app.getString(R.string.settings_for_you_sources_hint))
            if (narrow) {
                navigation.await(whatsNew)
                ScreenshotCapture.capture("proactive-$name.png")
                navigation.scrollToEnd(scroll)
                navigation.await(offers)
                navigation.await(system)
                navigation.await(hint)
                ScreenshotCapture.capture("proactive-$name-sources.png")
            } else {
                val top = navigation.await(whatsNew).visibleBounds.top
                val middle = navigation.await(offers).visibleBounds.top
                val bottom = navigation.await(system).visibleBounds.top
                assertTrue(top < middle && middle < bottom)
                navigation.await(hint)
                ScreenshotCapture.capture("proactive-$name.png")
            }
            assertTrue(device.pressBack())
            navigation.await(entry)
        } catch (failure: Throwable) {
            failures += failure
            runCatching { takeScreenshot().writeToTestStorage("proactive-$name-failure.png") }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
            runCatching {
                    TestStorage()
                        .openOutputFile("proactive-$name-hierarchy.xml")
                        .use(device::dumpWindowHierarchy)
                }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
        } finally {
            val restoreFont =
                if (font.toFloatOrNull() == null) "settings delete system font_scale"
                else "settings put system font_scale $font"
            for (cleanup in
                listOf<() -> Unit>(
                    { activity?.close() },
                    api::close,
                    { app.chatService = previousChat },
                    { app.proactivePreferencesService = previousProactive },
                    { app.initialPreferences = previousInitialPreferences },
                    { app.restoreApiPreferences(preferences) },
                    { auth.state.value = previousAuth },
                    { device.executeShellCommand(restoreFont) },
                    { device.executeShellCommand("wm density ${density.ifBlank { "reset" }}") },
                    { device.executeShellCommand("wm size ${size.ifBlank { "reset" }}") },
                    { device.executeShellCommand("cmd uimode night ${night.ifBlank { "auto" }}") },
                )) {
                runCatching(cleanup).exceptionOrNull()?.let(failures::add)
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
