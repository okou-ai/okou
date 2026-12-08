package ai.okou.android.screenshots

import ai.okou.android.BuildConfig
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.ComposerApiFixture
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.graphics.Rect
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

private const val demoAddress = "demo@example.com"
private const val base44Account = "10000000-0000-4000-8000-000000000029"

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun base44DarkPolicyAndFailedWrite() =
        onDevice("phone", 360, 780, theme = UserPreferencesTheme.DARK) { fixture ->
            openPicker("Base44")
            val policy = action(demoAddress)
            text("允许 · 剩余")
            check(policy.visibleBounds.width() >= 296) { "Expected a full-width policy row" }
            capture("base44-dark.png")

            action(demoAddress).click()
            action("始终允许")
            action("允许 1 小时")
            action("允许 24 小时")
            action("允许 7 天")
            check(action("拒绝").visibleBounds.width() == 244)
            capture("base44-policy-menu.png")

            fixture.rejectPolicyWrite = 400
            action("拒绝").click()
            await("failed policy write") {
                fixture.policyWriteChoices.lastOrNull() == (base44Account to "deny")
            }
            val snackbar = text("暂时无法保存访问策略。").visibleBounds
            text("允许 · 剩余")
            check(!Rect.intersects(snackbar, action(demoAddress).visibleBounds)) {
                "The status should remain visible while feedback is present"
            }
            capture("base44-rollback.png")
        }

    @Test
    fun narrowLargeTextDistinguishesExpiryAndPermissionRepair() =
        onDevice("large-text", 320, 860, fontScale = 2f) { _ ->
            openPicker("Google Calendar")
            val expired = action("工作日历")
            text("calendar@example.com")
            text("访问已到期")
            val repair = action("协作日历")
            text("需要更新权限")
            check(expired.visibleBounds.bottom <= repair.visibleBounds.top)
            capture("calendar-large-text.png")
        }

    @Test
    fun directoryUsesTheSamePolicyAndSeparatesDisconnect() =
        onDevice("wide", 960, 880) { _ ->
            openOverview()
            action("管理连接器").click()
            describedAction("筛选连接器")
            action("Base44").click()
            text("服务可申请的权限")
            action(demoAddress).click()
            text("访问策略适用于你在此工作区的所有对话。")
            val policy = action("访问策略").visibleBounds
            check(policy.width() == 428) {
                "Expected the policy row within the 460dp centered panel: $policy"
            }
            text("允许 · 剩余")
            action("重命名")
            action("断开账号")
            capture("base44-account-wide.png")

            action("断开账号").click()
            text("断开此账号？")
            text("使用此账号的聊天和自动化可能需要重新选择连接。")
            action("取消")
            capture("base44-disconnect.png")
        }

    @Test
    fun shortWindowUsesTheFullScreenPolicyPanel() =
        onDevice("short", 720, 460) { _ ->
            openPicker("Base44")
            val title = text("Base44")
            check(title.visibleBounds.top < 100) {
                "Expected the panel title at the top of the short window"
            }
            text("允许 · 剩余")
            capture("base44-short.png")

            action(demoAddress).click()
            action("始终允许")
            action("允许 1 小时")
            action("允许 24 小时")
            action("允许 7 天")
            check(action("拒绝").visibleBounds.width() == 244)
            capture("base44-short-menu.png")
            dismissPolicyMenu()
            text("允许 · 剩余")
        }

    private class Screen(
        private val device: UiDevice,
        private val navigation: ScreenshotNavigation,
        private val packageName: String,
    ) {
        fun text(value: String): UiObject2 =
            navigation.await(By.pkg(packageName).textContains(value))

        fun action(value: String): UiObject2 = action(By.pkg(packageName).textContains(value))

        fun describedAction(value: String): UiObject2 = action(By.pkg(packageName).desc(value))

        private fun action(selector: BySelector): UiObject2 {
            val match =
                navigation.await(selector) { node ->
                    generateSequence(node) { it.parent }
                        .any {
                            it.isClickable && it.isEnabled && it.visibleBounds.height() >= 48
                        }
                }
            return generateSequence(match) { it.parent }
                .first {
                    it.isClickable && it.isEnabled && it.visibleBounds.height() >= 48
                }
        }

        fun await(description: String, predicate: () -> Boolean) {
            check(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(device: UiDevice): Boolean = predicate()
                    },
                    10_000,
                ) == true,
            ) {
                "Timed out waiting for $description"
            }
        }

        fun openOverview() {
            action("Personal chat").click()
            describedAction("聊天选项").click()
            action("连接器").click()
            action("管理连接器")
        }

        fun openPicker(service: String) {
            openOverview()
            action(service).click()
            text("访问策略适用于你在此工作区的所有对话。")
        }

        fun capture(file: String) {
            device.waitForIdle()
            ScreenshotCapture.capture(file)
        }

        fun dismissPolicyMenu() {
            check(device.pressBack())
            await("policy menu dismissed") {
                !device.hasObject(By.pkg(packageName).text("允许 7 天"))
            }
        }
    }

    private fun onDevice(
        name: String,
        width: Int,
        height: Int,
        theme: UserPreferencesTheme = UserPreferencesTheme.LIGHT,
        fontScale: Float = 1f,
        exercise: Screen.(ConnectorApiFixture) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val previousConnectors = app.connectorService
        val previousChat = app.chatService
        val previousComposer = app.composerService
        val previousPreferences = app.snapshotApiPreferences()
        val previousLocales = AppCompatDelegate.getApplicationLocales()
        val authentication = app.authentication as TestAuthentication
        val previousAuthentication = authentication.state.value
        val previousSize = overrideValue("size", device.executeShellCommand("wm size"))
        val previousDensity = overrideValue("density", device.executeShellCommand("wm density"))
        val previousFontScale = device.executeShellCommand("settings get system font_scale").trim()
        val failures = mutableListOf<Throwable>()

        ComposerApiFixture(simulateHistory = false).use { composer ->
            ConnectorApiFixture(includeBase44 = true).use { fixture ->
                try {
                    fixture.addAccount("base44", base44Account, demoAddress, demoAddress)
                    runBlocking {
                        fixture.service.setAccountPolicy(
                            "base44",
                            base44Account,
                            ConnectorAccountPolicyRequestPolicy.ALLOW_7D,
                        )
                    }
                    fixture.expirePolicyForScreenshot(CONNECTOR_CALENDAR_PRIMARY)
                    device.executeShellCommand("wm size ${width}x$height")
                    device.executeShellCommand("wm density 160")
                    device.executeShellCommand("settings put system font_scale $fontScale")
                    app.connectorService = fixture.service
                    app.chatService = composer.service
                    app.composerService = composer.service
                    val user = "connector-rows-${UUID.randomUUID()}"
                    val preferences =
                        testPreferences()
                            .copy(
                                locale = UserPreferencesLocale.ZH_HANS,
                                theme = theme,
                                colorTheme = UserPreferencesColorTheme.DEEP_LAGOON,
                            )
                    app.restoreApiPreferences(
                        previousPreferences +
                            (Triple(BuildConfig.API_ORIGIN, user, "org-a") to preferences),
                    )
                    authentication.state.value = testAuthenticationState(user = user)
                    ActivityScenario.launch(MainActivity::class.java).use { activity ->
                        val screen =
                            Screen(device, ScreenshotNavigation(instrumentation), app.packageName)
                        try {
                            screen.await("fixture window and font scale") {
                                var configurationMatches = false
                                activity.onActivity {
                                    configurationMatches =
                                        it.resources.configuration.densityDpi == 160 &&
                                            it.resources.configuration.fontScale == fontScale
                                }
                                configurationMatches &&
                                    device.displayWidth == width &&
                                    device.displayHeight == height
                            }
                            screen.exercise(fixture)
                        } catch (failure: Throwable) {
                            runCatching { ScreenshotCapture.capture("failure-$name.png") }
                                .exceptionOrNull()
                                ?.let(failure::addSuppressed)
                            runCatching {
                                    TestStorage()
                                        .openOutputFile("failure-$name-window.xml")
                                        .use(device::dumpWindowHierarchy)
                                }
                                .exceptionOrNull()
                                ?.let(failure::addSuppressed)
                            throw failure
                        }
                    }
                } catch (failure: Throwable) {
                    failures += failure
                } finally {
                    for (cleanup in
                        listOf<() -> Unit>(
                            instrumentation::resetInTouchMode,
                            { app.connectorService = previousConnectors },
                            { app.chatService = previousChat },
                            { app.composerService = previousComposer },
                            { app.restoreApiPreferences(previousPreferences) },
                            { authentication.state.value = previousAuthentication },
                            {
                                instrumentation.runOnMainSync {
                                    AppCompatDelegate.setApplicationLocales(previousLocales)
                                }
                            },
                            { device.executeShellCommand("wm size ${previousSize ?: "reset"}") },
                            {
                                device.executeShellCommand(
                                    "wm density ${previousDensity ?: "reset"}",
                                )
                            },
                            {
                                if (previousFontScale == "null")
                                    device.executeShellCommand("settings delete system font_scale")
                                else
                                    device.executeShellCommand(
                                        "settings put system font_scale $previousFontScale",
                                    )
                            },
                        )) {
                        runCatching(cleanup).exceptionOrNull()?.let(failures::add)
                    }
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun overrideValue(kind: String, output: String): String? =
        Regex("Override $kind: ([0-9x]+)").find(output)?.groupValues?.get(1)
}
