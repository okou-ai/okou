package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.OrganizationRole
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
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication

    @Test fun lightSettings() = capture(dark = false, large = false)

    @Test fun darkSettings() = capture(dark = true, large = false)

    @Test fun largeTextSettings() = capture(dark = true, large = true)

    private fun capture(dark: Boolean, large: Boolean) {
        val auth = app.authentication as TestAuthentication
        val savedAuth = auth.state.value
        val savedMemberships = auth.available
        val savedService = app.chatService
        val savedRecovery = app.recoveryService
        val savedPreferences = app.initialPreferences
        val savedApiPreferences = app.snapshotApiPreferences()
        val savedRole = app.workspaceRole
        val localeManager = requireNotNull(app.getSystemService(LocaleManager::class.java))
        val savedLocales = localeManager.applicationLocales
        val originalSize = overrideValue("wm size")
        val originalDensity = overrideValue("wm density")
        val originalFont = device.executeShellCommand("settings get system font_scale").trim()
        val failures = mutableListOf<Throwable>()
        val identity = UUID.randomUUID().toString()
        val fixtureState =
            testAuthenticationState(user = "settings-$identity", session = "session-$identity")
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
            app.workspaceRole = OrganizationRole.ADMIN
            ChatListApiFixture().use { fixture ->
                val settings = SettingsApiFixture(fixture)
                settings.enabledFeatureSwitches = listOf("_debug")
                settings.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 3
                settings.resetCreditsByAccount[SettingsApiFixture.alternateAccount] = 1
                settings.resetExpiryByAccount[SettingsApiFixture.primaryAccount] =
                    (Clock.System.now() + 4.days).toString()
                app.chatService = fixture.service
                // Account/billing reads use recoveryService, independently of chatService.
                app.recoveryService = fixture.service
                auth.available = savedMemberships.map {
                    if (it.id == fixtureState.session?.workspaceId) it.copy(role = "org:admin")
                    else it
                }
                auth.state.value = fixtureState
                val suffix = if (large) "large" else if (dark) "dark" else "light"
                openPage(R.string.settings_developer_options, large, suffix) {
                    await(label(R.string.settings_push_diagnostics))
                    app.pushDiagnostics.recordRegistration(
                        requireNotNull(fixtureState.session),
                        PushRegistrationState.Registered("screenshot-installation", 1),
                    )
                    app.pushDiagnostics.beginReceipt()(
                        requireNotNull(fixtureState.session),
                        NotificationPostResult.ForegroundSuppressed,
                    )
                    if (large) {
                        await(label(R.string.settings_developer_build_commit))
                        ScreenshotCapture.capture("developer-large-top.png")
                        reveal(detail(R.string.settings_push_diagnostics_foreground))
                        ScreenshotCapture.capture("developer-large-records.png")
                    } else {
                        await(detail(R.string.settings_push_diagnostics_registered))
                        await(detail(R.string.settings_push_diagnostics_foreground))
                        ScreenshotCapture.capture("developer-$suffix.png")
                    }
                }
                openPage(R.string.settings_model_accounts, large, suffix) {
                    await(By.pkg(app.packageName).textContains("personal@example.com"))
                    if (large) {
                        ScreenshotCapture.capture("accounts-large-top.png")
                        reveal(
                            row(R.string.settings_account_reset_action),
                            requireFullAction = true,
                        )
                        ScreenshotCapture.capture("accounts-large-action.png")
                    } else {
                        await(
                            By.pkg(app.packageName)
                                .text(
                                    app.getString(R.string.settings_account_reset_available, "3"),
                                ),
                        )
                        ScreenshotCapture.capture("accounts-$suffix.png")
                    }
                }
                openPage(R.string.settings_credit_balance, large, suffix) {
                    await(detail(R.string.settings_credit_purchased))
                    if (!large) reveal(detail(R.string.settings_credit_top_up))
                    ScreenshotCapture.capture(
                        if (large) "credits-large.png" else "credits-$suffix.png",
                    )
                    if (large) {
                        scrollToEnd()
                        await(detail(R.string.settings_credit_top_up))
                        await(row(R.string.settings_credit_web))
                        ScreenshotCapture.capture("credits-large-workspace.png")
                    }
                }
                openPage(R.string.settings_account_security, large, suffix) {
                    reveal(row(R.string.settings_account_web), requireFullAction = true)
                    ScreenshotCapture.capture("account-$suffix.png")
                }
                openPage(null, large, suffix) {
                    reveal(row(R.string.settings_developer_options), requireFullAction = true)
                    ScreenshotCapture.capture("settings-$suffix.png")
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
            restore { auth.available = savedMemberships }
            restore { app.chatService = savedService }
            restore { app.recoveryService = savedRecovery }
            restore { app.initialPreferences = savedPreferences }
            restore { app.restoreApiPreferences(savedApiPreferences) }
            restore { app.workspaceRole = savedRole }
            restore { localeManager.applicationLocales = savedLocales }
            restore {
                device.executeShellCommand(
                    if (originalFont.toFloatOrNull() == null) "settings delete system font_scale"
                    else "settings put system font_scale $originalFont",
                )
            }
            restore { device.executeShellCommand("wm size ${originalSize ?: "reset"}") }
            restore { device.executeShellCommand("wm density ${originalDensity ?: "reset"}") }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun openPage(title: Int?, large: Boolean, variant: String, body: () -> Unit) {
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
                ) {
                    "Simplified Chinese preferences have not applied"
                }
                device.awaitChatList(app)
                scenario.onActivity {
                    check(it.resources.configuration.screenWidthDp <= 360)
                    check(it.resources.configuration.fontScale >= if (large) 2f else 1f)
                }
                device.openChatListSettings(app)
                awaitPage(R.string.settings)
                if (title != null) {
                    // Inject exactly once, after scrolling has finished. Prove navigation before
                    // waiting for data: an overview row with the same title is not a destination.
                    reveal(row(title), requireFullAction = true).click()
                    awaitPage(title)
                }
                body()
            } catch (failure: Throwable) {
                val name = "failure-$variant-${title ?: R.string.settings}"
                try {
                    ScreenshotCapture.capture("$name.png")
                } catch (diagnostic: Throwable) {
                    failure.addSuppressed(diagnostic)
                }
                try {
                    val hierarchy = ByteArrayOutputStream()
                    device.dumpWindowHierarchy(hierarchy)
                    TestStorage().openOutputFile("$name.xml").use {
                        it.write(hierarchy.toByteArray())
                    }
                } catch (diagnostic: Throwable) {
                    failure.addSuppressed(diagnostic)
                }
                throw failure
            }
        }
    }

    private fun reveal(selector: BySelector, requireFullAction: Boolean = false): UiObject2 {
        val ready = nativeObject(selector, requireFullAction)
        device.wait(ready, 600)?.let {
            return it
        }
        repeat(10) {
            // UiObject2.scroll owns the container gesture and waits for scroll events. A raw
            // display swipe can leave a fling whose next tap only stops the scroll.
            val more = scrollForward(0.5f)
            device.wait(ready, 600)?.let {
                return it
            }
            // At the boundary, data may still be arriving. Wait without injecting more input,
            // retaining the same visibility/actionability predicate and readiness budget.
            if (!more) return await(selector, requireFullAction)
        }
        error("Native Settings control is not visible within 10 scrolls: $selector")
    }

    private fun label(id: Int) = By.pkg(app.packageName).text(app.getString(id))

    private fun scrollToEnd() {
        repeat(10) {
            if (!scrollForward(1f)) return
        }
        error("The native Settings scroll did not reach its end")
    }

    private fun scrollForward(amount: Float): Boolean {
        val scroll = await(By.pkg(app.packageName).scrollable(true))
        val canScroll =
            scroll.accessibilityNodeInfo.actionList.any {
                it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            }
        if (!canScroll) return false
        // Compose on API 35 can scroll without sending the event UiObject2 expects. Its false
        // result then means "no event", not "at end". Use the fresh native action list for that.
        val eventAllowsMore = scroll.scroll(Direction.DOWN, amount)
        Log.i(
            "ScreenshotScenario",
            "Settings scroll: forward=$canScroll, eventAllowsMore=$eventAllowsMore",
        )
        return true
    }

    private fun row(id: Int) =
        By.pkg(app.packageName).clickable(true).enabled(true).hasDescendant(label(id))

    private fun detail(id: Int) = By.pkg(app.packageName).textContains(app.getString(id))

    private fun await(selector: BySelector, requireFullAction: Boolean = false) =
        checkNotNull(device.wait(nativeObject(selector, requireFullAction), 10_000)) {
            "Expected visible native control (fullAction=$requireFullAction): $selector"
        }

    private fun awaitPage(title: Int) =
        checkNotNull(device.wait(nativeObject(label(title), toolbarOnly = true), 10_000)) {
            "Expected native Settings destination toolbar: ${app.getString(title)}"
        }

    private fun nativeObject(
        selector: BySelector,
        requireFullAction: Boolean = false,
        toolbarOnly: Boolean = false,
    ) =
        object : Condition<UiDevice, UiObject2?> {
            override fun apply(value: UiDevice): UiObject2? =
                try {
                    // API 35 may retain stale Compose bounds after scrolling. Re-query every time,
                    // including after a node is replaced by navigation or configuration changes.
                    check(instrumentation.uiAutomation.clearCache())
                    val minimumActionHeight = (48 * app.resources.displayMetrics.density).toInt()
                    value.findObjects(selector).firstOrNull { item ->
                        val bounds = item.visibleBounds
                        !bounds.isEmpty &&
                            (!requireFullAction ||
                                (item.isClickable &&
                                    item.isEnabled &&
                                    bounds.height() >= minimumActionHeight)) &&
                            (!toolbarOnly ||
                                generateSequence(item.parent) { it.parent }
                                    .none { it.isScrollable || it.isClickable })
                    }
                } catch (_: StaleObjectException) {
                    null
                }
        }

    private fun overrideValue(command: String) =
        device
            .executeShellCommand(command)
            .lineSequence()
            .firstOrNull { it.startsWith("Override") }
            ?.substringAfter(": ")
            ?.trim()
}
