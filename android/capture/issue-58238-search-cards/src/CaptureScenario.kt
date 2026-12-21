package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.ChatListApiFixture
import ai.okou.android.R
import ai.okou.android.ScreenCapture
import ai.okou.android.awaitChatList
import ai.okou.android.pkgDesc
import ai.okou.android.pkgSelector
import ai.okou.android.preferences.MemberColorTheme
import ai.okou.android.preferences.MemberLocale
import ai.okou.android.preferences.MemberTheme
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import ai.okou.android.waitCondition
import android.app.LocaleManager
import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.waitForStableInActiveWindow
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun blankWorkspaceSearch() {
        capture("search-zh", MemberLocale.ZH_HANS, MemberTheme.DARK)
        capture("search-en", MemberLocale.EN_US, MemberTheme.LIGHT)
        capture("search-zh-large", MemberLocale.ZH_HANS, MemberTheme.DARK, large = true)
    }

    private fun capture(
        name: String,
        locale: MemberLocale,
        theme: MemberTheme,
        large: Boolean = false,
    ) =
        runNativeCase("$name-failure", "$name-hierarchy.xml") {
            val originalSize =
                Regex("Override size: (\\d+x\\d+)")
                    .find(device.executeShellCommand("wm size"))
                    ?.groupValues
                    ?.get(1)
            val originalDensity =
                Regex("Override density: (\\d+)")
                    .find(device.executeShellCommand("wm density"))
                    ?.groupValues
                    ?.get(1)
            val originalScale = device.executeShellCommand("settings get system font_scale").trim()
            onCleanup { device.executeShellCommand("wm size ${originalSize ?: "reset"}") }
            onCleanup { device.executeShellCommand("wm density ${originalDensity ?: "reset"}") }
            onCleanup {
                if (originalScale.toFloatOrNull() == null)
                    device.executeShellCommand("settings delete system font_scale")
                else device.executeShellCommand("settings put system font_scale $originalScale")
            }
            val requestedScale = if (large) 2f else 1f
            val width = if (large) 320 else 360
            device.executeShellCommand("wm size ${width * 3}x2400")
            device.executeShellCommand("wm density 480")
            device.executeShellCommand("settings put system font_scale $requestedScale")
            check(
                device.waitCondition {
                    val config = app.resources.configuration
                    config.screenWidthDp == width && config.fontScale == requestedScale
                },
            )

            val locales = checkNotNull(app.getSystemService(LocaleManager::class.java))
            val initialLocales = locales.applicationLocales
            onCleanup { locales.applicationLocales = initialLocales }
            preserveAppState(clearPreferences = true)
            val previousPreferences = app.initialPreferences
            val previousChats = app.chatService
            val previousWorkflows = app.workflows
            val previousConnectors = app.connectorService
            val previousSearch = app.searchService
            val fixture = ChatListApiFixture()
            onCleanup { fixture.close() }
            onCleanup {
                app.initialPreferences = previousPreferences
                app.chatService = previousChats
                app.workflows = previousWorkflows
                app.connectorService = previousConnectors
                app.searchService = previousSearch
            }
            app.initialPreferences =
                testPreferences()
                    .copy(locale = locale, theme = theme, colorTheme = MemberColorTheme.DEEP_LAGOON)
            app.chatService = fixture.service
            app.workflows = fixture.service.workflowService
            app.connectorService = fixture.service.connectors
            app.searchService = fixture.service
            preserveAuth().state.value = testAuthenticationState(user = name)
            val scenario = launchMainAndTrackReadyJobs()
            val expectedLanguage = if (locale == MemberLocale.EN_US) "en" else "zh"
            check(
                device.waitCondition {
                    app.resources.configuration.locales[0].language == expectedLanguage
                },
            )
            device.awaitChatList(app)
            val nav = CaptureNavigation(instrumentation)
            nav.await(app.pkgDesc(R.string.chat_search_workspace)).click()
            awaitIme(scenario, visible = true)
            if (large) {
                check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                awaitIme(scenario, visible = false)
            }
            val entries =
                listOf(
                        R.string.chat_search_directory_workflows,
                        R.string.chat_search_directory_connectors,
                        R.string.chat_search_directory_artifacts,
                        R.string.chat_search_directory_computers,
                    )
                    .map {
                        nav.await(app.pkgSelector().textContains(app.getString(it))).visibleBounds
                    }
            if (large) {
                check(entries.zipWithNext().all { (a, b) -> a.bottom < b.top })
            } else {
                check(entries[0].centerX() < entries[1].centerX())
                check(entries[2].centerX() < entries[3].centerX())
                check(entries[0].bottom < entries[2].top)
            }
            device.waitForStableInActiveWindow(stableTimeoutMs = 1000L).screenshot?.recycle()
            ScreenCapture.takeScreenshot("$name.png")
        }
}
