package ai.okou.android.screenshots

import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.WORKFLOW_SHARED
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.api.generated.CreateWorkflowAutomationRequestVariant1
import ai.okou.android.api.generated.CreateWorkflowAutomationRequestVariant1ScheduleVariant1
import ai.okou.android.api.generated.CreateWorkflowAutomationRequestVariant1ScheduleVariant1Type
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.graphics.Rect
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val save = By.text("Save")
    private val frequency = By.desc("Frequency")
    private val monthDay = By.desc("Day of month")
    private val monday = By.desc("Monday")
    private val wednesday = By.desc("Wednesday")

    @Test
    fun phoneWeeklyCreate() = withDeviceSettings {
        captureWindow("phone", 412, 892, UserPreferencesTheme.LIGHT) { _, fixture ->
            openAutomations(fixture)
            action(By.text("Add automation")).click()
            chooseFrequency("Weekly")
            assertSaveDisabled()
            val before = action(wednesday).visibleBounds
            action(monday).click()
            checked(monday)
            assertEquals("Check slot keeps adjacent chips in place", before, action(wednesday).visibleBounds)
            action(wednesday).click()
            checked(wednesday)
            assertTrue(action(save).isEnabled)
            chooseFrequency("Monthly")
            node(By.text("Select day"))
            assertSaveDisabled()
            chooseFrequency("Weekly")
            checked(monday)
            checked(wednesday)
            action(save)
            device.waitForIdle()
            ScreenshotCapture.capture("phone-weekly.png")
            action(save).click()
            node(By.text("Weekly on Mon and Wed at 09:00"))
            node(By.text("Paused"))
            assertFalse(device.hasObject(scoped(By.textStartsWith("Next run"))))
            val path = "/api/workflows/$WORKFLOW_SHARED/automations"
            val request = fixture.requests.single { it.method == "POST" && it.path == path }
            val payload = request.body.clone().readUtf8()
            assertTrue(payload.contains("0 9 * * 1,3") && payload.contains("\"enabled\":false"))
            ScreenshotCapture.capture("phone-saved.png")
        }
    }

    @Test
    fun wideMonthlyReadback() = withDeviceSettings {
        captureWindow(
            "wide", 1180, 820, UserPreferencesTheme.DARK,
            prepare = { fixture -> seedSchedule(fixture, "15 9 31 * *", "Asia/Kathmandu") },
        ) { _, fixture ->
            val directory = action(By.text(fixture.sharedTitle))
            val directoryBounds = directory.visibleBounds
            directory.click()
            action(By.text("Automations")).click()
            node(By.text("Monthly on day 31 at 09:15"))
            node(By.textContains("Kathmandu (UTC+5:45)"))
            action(By.text("Edit")).click()
            node(By.text("Monthly"))
            node(By.text("Day 31"))
            node(By.text("Runs only in months with this date."))
            val dateField = action(monthDay)
            assertTrue(dateField.visibleBounds.height() >= 56)
            assertTrue(directoryBounds.right < dateField.visibleBounds.left)
            assertSaveDisabled()
            ScreenshotCapture.capture("wide-monthly.png")
            action(monthDay).click()
            assertTrue(action(By.text("Day 29")).visibleBounds.height() >= 48)
            checked(By.text("Day 31"))
            ScreenshotCapture.capture("wide-month-menu.png")
            device.pressBack()
            node(By.text("Day 31"))
            assertSaveDisabled()
            action(monthDay).click()
            action(By.text("Day 29")).click()
            node(By.text("Day 29"))
            action(save).click()
            node(By.text("Monthly on day 29 at 09:15"))
            val patch = fixture.requests.single {
                it.method == "PATCH" && it.path == "/api/workflow-automations/shared-weekday"
            }
            val payload = patch.body.clone().readUtf8()
            assertTrue(payload.contains("15 9 29 * *") && payload.contains("Asia/Kathmandu"))
        }
    }

    @Test
    fun shortWeeklyAtLargeTextWithReducedMotion() = withDeviceSettings {
        device.executeShellCommand("settings put global animator_duration_scale 0")
        captureWindow(
            "short", 412, 892, UserPreferencesTheme.DARK,
            prepare = { fixture -> seedSchedule(fixture, "0 9 * * 1", "UTC") },
        ) { scenario, fixture ->
            openAutomations(fixture)
            action(By.text("Edit")).click()
            checked(monday)
            device.executeShellCommand("wm size 360x460")
            device.executeShellCommand("settings put system font_scale 2.0")
            awaitWindow(scenario, 360, 460, 2f)
            val first = reveal(monday, inBody = true)
            assertTrue(first.visibleBounds.width() >= 48)
            val friday = By.desc("Friday")
            reveal(friday, inBody = true)
            val fifth = stableAction(friday)
            val firstAgain = checkNotNull(findAction(monday))
            assertEquals("Weekday hit regions keep a 4 dp row gap",
                4, fifth.visibleBounds.top - firstAgain.visibleBounds.bottom)
            val touch = fifth.visibleCenter
            assertTrue(device.click(touch.x, touch.y))
            checked(friday)
            device.waitForIdle()
            ScreenshotCapture.capture("short-weekly.png")
            val saveAction = reveal(save, inBody = false)
            assertTrue(saveAction.isEnabled && saveAction.visibleBounds.height() >= 48)
            saveAction.click()
            node(By.text("Weekly on Mon and Fri at 09:00"))
        }
    }

    private fun openAutomations(fixture: WorkflowApiFixture) {
        action(By.text(fixture.sharedTitle)).click()
        action(By.text("Automations")).click()
    }

    private fun chooseFrequency(value: String) {
        action(frequency).click()
        action(By.text(value)).click()
        node(By.text(value))
    }

    private fun seedSchedule(fixture: WorkflowApiFixture, cron: String, timezone: String) {
        runBlocking {
            val added = fixture.service.createAutomation(
                WORKFLOW_SHARED,
                CreateWorkflowAutomationRequestVariant1(
                    schedule = CreateWorkflowAutomationRequestVariant1ScheduleVariant1(
                        CreateWorkflowAutomationRequestVariant1ScheduleVariant1Type.CRON,
                        cron,
                        timezone,
                    ),
                    enabled = false,
                ),
            )
            assertEquals("shared-weekday", added.id)
        }
    }

    private fun captureWindow(
        name: String,
        width: Int,
        height: Int,
        theme: UserPreferencesTheme,
        prepare: (WorkflowApiFixture) -> Unit = {},
        capture: (ActivityScenario<MainActivity>, WorkflowApiFixture) -> Unit,
    ) {
        WorkflowApiFixture().use { fixture ->
            val preferences = app.initialPreferences
            val previousPreferences = app.snapshotApiPreferences()
            val auth = app.authentication as TestAuthentication
            val previousAuth = auth.state.value
            val chats = app.chatService
            val composer = app.composerService
            val workflows = app.workflows
            try {
                device.executeShellCommand("wm size ${width}x$height")
                device.executeShellCommand("settings put system font_scale 1.0")
                prepare(fixture)
                app.chatService = fixture.service
                app.composerService = fixture.service
                app.workflows = fixture.service
                app.restoreApiPreferences(emptyMap())
                app.initialPreferences =
                    testPreferences().copy(locale = UserPreferencesLocale.EN_US, theme = theme)
                auth.state.value =
                    testAuthenticationState(user = "user-a", session = UUID.randomUUID().toString())
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    try {
                        awaitWindow(scenario, width, height, 1f)
                        action(By.desc("Workflows")).click()
                        capture(scenario, fixture)
                    } catch (error: Throwable) {
                        runCatching {
                            TestStorage().openOutputFile("$name-failure.xml")
                                .use(device::dumpWindowHierarchy)
                        }
                        runCatching { ScreenshotCapture.capture("$name-failure.png") }
                        throw error
                    }
                }
            } finally {
                app.chatService = chats
                app.composerService = composer
                app.workflows = workflows
                auth.state.value = previousAuth
                app.initialPreferences = preferences
                app.restoreApiPreferences(previousPreferences)
            }
        }
    }

    private fun withDeviceSettings(run: () -> Unit) {
        val size = displayOverride("size", "\\d+x\\d+")
        val density = displayOverride("density", "\\d+")
        val settings = listOf("system font_scale", "global animator_duration_scale")
            .associateWith { device.executeShellCommand("settings get $it").trim() }
        val failures = mutableListOf<Throwable>()
        try {
            device.executeShellCommand("wm density 160")
            run()
        } catch (error: Throwable) {
            failures += error
        } finally {
            val commands = listOf("wm size ${size ?: "reset"}", "wm density ${density ?: "reset"}") +
                settings.map { (key, value) ->
                    if (value == "null") "settings delete $key" else "settings put $key $value"
                }
            for (command in commands) {
                try {
                    device.executeShellCommand(command)
                } catch (error: Throwable) {
                    failures += error
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun awaitWindow(scenario: ActivityScenario<MainActivity>, width: Int, height: Int, scale: Float) {
        val matches = object : Condition<UiDevice, Boolean> {
            override fun apply(device: UiDevice): Boolean {
                var matches = false
                scenario.onActivity {
                    val config = it.resources.configuration
                    val bounds = it.windowManager.currentWindowMetrics.bounds
                    matches = config.densityDpi == 160 && config.fontScale == scale &&
                        bounds.width() == width && bounds.height() == height
                }
                return matches
            }
        }
        assertTrue("Window ${width}x$height at $scale text", device.wait(matches, 10_000))
    }

    private fun scoped(selector: BySelector) = By.copy(selector).pkg(app.packageName)

    private fun node(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(scoped(selector)), 10_000)) { "Missing $selector" }

    private fun clickable(item: UiObject2): UiObject2? =
        generateSequence(item) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }

    private fun assertSaveDisabled() {
        val disabled = object : Condition<UiDevice, Boolean> {
            override fun apply(device: UiDevice): Boolean = try {
                device.findObjects(scoped(save)).any { item ->
                    generateSequence(item) { it.parent }
                        .any { !it.isEnabled && it.visibleBounds.height() >= 48 }
                }
            } catch (_: StaleObjectException) {
                false
            }
        }
        assertTrue("Save remains disabled", device.wait(disabled, 5_000))
    }

    private fun checked(selector: BySelector) {
        val enabled = object : Condition<UiDevice, Boolean> {
            override fun apply(device: UiDevice): Boolean = try {
                device.findObjects(scoped(selector)).any { item ->
                    generateSequence(item) { it.parent }
                        .any { it.isSelected || (it.isCheckable && it.isChecked) }
                }
            } catch (_: StaleObjectException) {
                false
            }
        }
        assertTrue("Checked option $selector", device.wait(enabled, 5_000))
    }

    private fun findAction(selector: BySelector): UiObject2? =
        try {
            device.findObject(scoped(selector))?.let(::clickable)
        } catch (_: StaleObjectException) {
            null
        }

    private fun action(selector: BySelector): UiObject2 {
        val ready = object : Condition<UiDevice, UiObject2?> {
            override fun apply(device: UiDevice) = findAction(selector)
        }
        return checkNotNull(device.wait(ready, 10_000)) { "Missing action $selector" }
    }

    private fun stableAction(selector: BySelector): UiObject2 {
        var lastBounds: Rect? = null
        val positioned = object : Condition<UiDevice, UiObject2?> {
            override fun apply(device: UiDevice): UiObject2? {
                val item = findAction(selector) ?: return null
                val bounds = item.visibleBounds
                val stable = bounds == lastBounds && bounds.height() >= 48
                lastBounds = bounds
                return item.takeIf { stable }
            }
        }
        return checkNotNull(device.wait(positioned, 5_000)) { "Unstable action $selector" }
    }

    private fun reveal(selector: BySelector, inBody: Boolean): UiObject2 {
        repeat(10) {
            val item = findAction(selector)
            if (item != null && item.visibleBounds.height() >= 48) return item
            val regions = device.findObjects(scoped(By.scrollable(true)))
                .map { it.visibleBounds }.filter { it.height() >= 48 }
            val viewport =
                (if (inBody) regions.minByOrNull { it.height() } else regions.maxByOrNull { it.height() })
                    ?: error("No scrollable pane while seeking $selector")
            val x = viewport.left + 24
            val from = viewport.bottom - 16
            val to = maxOf(viewport.top + 12, from - 76)
            assertTrue(device.swipe(x, from, x, to, 50))
            device.waitForIdle()
        }
        error("Could not expose $selector")
    }

    private fun displayOverride(setting: String, pattern: String): String? =
        Regex("Override $setting: ($pattern)").find(device.executeShellCommand("wm $setting"))
            ?.groupValues?.get(1)
}
