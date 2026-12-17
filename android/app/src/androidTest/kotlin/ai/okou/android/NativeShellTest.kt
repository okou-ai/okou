package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.feature.settings.R as SettingsR
import android.app.LocaleManager
import android.app.UiModeManager
import android.content.Intent
import android.content.res.Configuration
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

/** Actual navigation/configuration coverage on the API 35 managed phone. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class NativeShellTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as OkouApplication
    private var scenario: ActivityScenario<MainActivity>? = null

    @Test
    fun manualAppearanceRestoresWithANewActivityOwnerAndNativeBars() =
        onIsolatedDevice("appearance") {
            launch()
            var systemDark = false
            requireNotNull(scenario).onActivity { systemDark = isNight(it) }
            val manual =
                if (systemDark) SettingsR.string.appearance_light
                else SettingsR.string.appearance_dark
            device.openChatListSettings(app)
            openAppearance()
            awaitSelectable(SettingsR.string.appearance_system)
            selectAppearance(manual)
            awaitBars(light = systemDark)
            closeActivity()
            launch()
            awaitBars(light = systemDark)
            device.openChatListSettings(app)
            openAppearance()
            awaitSelected(manual)
            selectAppearance(SettingsR.string.appearance_system)
            awaitBars(light = !systemDark)
        }

    @Test
    fun followSystemRespondsToPlatformNightChangesAndKeepsTheDestination() =
        onIsolatedDevice("system-appearance") {
            val mode = requireNotNull(app.getSystemService(UiModeManager::class.java))
            mode.nightMode = UiModeManager.MODE_NIGHT_NO
            launch()
            awaitActivity("Android initial light configuration applies") { !isNight(it) }
            awaitBars(light = true)
            device.openChatListSettings(app)
            openAppearance()
            awaitSelected(SettingsR.string.appearance_system)
            dismissAppearance()
            mode.nightMode = UiModeManager.MODE_NIGHT_YES
            awaitActivity("Android night configuration applies") { isNight(it) }
            reveal(
                label(SettingsR.string.appearance_system),
                app.getString(SettingsR.string.appearance_system),
            )
            awaitBars(light = false)
            mode.nightMode = UiModeManager.MODE_NIGHT_NO
            awaitActivity("Android light configuration applies") { !isNight(it) }
            reveal(
                label(SettingsR.string.appearance_system),
                app.getString(SettingsR.string.appearance_system),
            )
            awaitBars(light = true)
            assertTrue("System Back key injected", device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            device.awaitChatList(app)
        }

    @Test
    fun paletteAndLanguageChangesRecreateTheListAndReloadMemberPreferences() =
        onIsolatedDevice("member-preferences") {
            val minChoiceHeight = (56 * app.resources.displayMetrics.density).roundToInt()
            fun button(id: Int) =
                reveal(
                    By.pkg(app.packageName)
                        .clickable(true)
                        .checkable(false)
                        .enabled(true)
                        .hasDescendant(label(id)),
                    app.getString(id),
                )
            fun option(id: Int, firstChoice: Int) =
                reveal(appearanceOption(id).enabled(true), app.getString(id), firstChoice)
            fun openPicker(row: Int, selected: Int) {
                button(row).click()
                await(
                    "Selected preference is fully visible on opening: ${app.getString(selected)}",
                ) {
                    val choice = findCurrent(appearanceOption(selected))
                    choice?.isChecked == true && choice.visibleBounds.height() >= minChoiceHeight
                }
            }
            fun dismissPicker(selected: Int) {
                assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                await("Preference picker is dismissed") {
                    findCurrent(appearanceOption(selected)) == null
                }
            }
            launch()
            device.openChatListSettings(app)
            button(R.string.updates_title).click()
            text(R.string.updates_check)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            await("Update details are dismissed") {
                findCurrent(label(R.string.updates_check)) == null
            }
            openPicker(SettingsR.string.preference_color_theme, SettingsR.string.palette_default)
            option(SettingsR.string.palette_blue_horizon, SettingsR.string.palette_default).click()
            openPicker(
                SettingsR.string.preference_color_theme,
                SettingsR.string.palette_blue_horizon,
            )
            dismissPicker(SettingsR.string.palette_blue_horizon)
            openPicker(SettingsR.string.language_en_us, SettingsR.string.language_en_us)
            option(SettingsR.string.language_zh_hant, SettingsR.string.language_en_us).click()
            awaitActivity("Traditional Chinese is applied by Android") {
                it.resources.configuration.locales[0].toLanguageTag() == "zh-Hant"
            }
            openPicker(SettingsR.string.language_zh_hant, SettingsR.string.language_zh_hant)
            dismissPicker(SettingsR.string.language_zh_hant)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            device.awaitChatList(app)
            closeActivity()
            launch()
            device.openChatListSettings(app)
            openPicker(SettingsR.string.palette_blue_horizon, SettingsR.string.palette_blue_horizon)
            dismissPicker(SettingsR.string.palette_blue_horizon)
            await("Restored palette label is Traditional Chinese") {
                findCurrent(By.pkg(app.packageName).text("藍色地平線")) != null
            }
            openPicker(SettingsR.string.language_zh_hant, SettingsR.string.language_zh_hant)
            dismissPicker(SettingsR.string.language_zh_hant)
        }

    @Test
    fun launcherRelaunchAfterNonLauncherStartReusesActivityAndBackExitsApp() =
        onIsolatedDevice("launcher-relaunch") {
            val initialStart =
                device.executeShellCommand(
                    "am start -W -f 0x10008000" +
                        " -n ${app.packageName}/${MainActivity::class.java.name}",
                )
            assertTrue(
                "Initial start succeeded: $initialStart",
                initialStart.contains("Status: ok"),
            )
            device.awaitChatList(app)
            var initialActivity: MainActivity? = null
            var initialSession: SessionModel? = null
            awaitActivity("Initial MainActivity resumed") { activity ->
                initialActivity = activity
                initialSession = ViewModelProvider(activity)[SessionModel::class.java]
                true
            }
            val expectedActivity = checkNotNull(initialActivity)
            val expectedSession = checkNotNull(initialSession)

            assertTrue("Home key injected", device.pressHome())
            await("MainActivity stopped after pressing Home") {
                !device.hasObject(By.pkg(app.packageName)) &&
                    activitiesInStage(Stage.STOPPED).contains(expectedActivity)
            }

            val output =
                device.executeShellCommand(
                    "am start -W -a android.intent.action.MAIN" +
                        " -c android.intent.category.LAUNCHER" +
                        " -f 0x10200000" +
                        " -n ${app.packageName}/${MainActivity::class.java.name}",
                )
            assertTrue("Launcher relaunch succeeded: $output", output.contains("Status: ok"))
            device.awaitChatList(app)
            awaitActivity("Launcher relaunch reused existing MainActivity and SessionModel") {
                activity ->
                activity === expectedActivity &&
                    activity.hasWindowFocus() &&
                    ViewModelProvider(activity)[SessionModel::class.java] === expectedSession &&
                    activity.intent.action == Intent.ACTION_MAIN &&
                    activity.intent.hasCategory(Intent.CATEGORY_LAUNCHER)
            }
            assertEquals(listOf(expectedActivity), activeMainActivities())

            assertTrue("System Back key injected", device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            assertTrue(
                "Back from root chat list leaves the app",
                device.wait(Until.gone(By.pkg(app.packageName)), WAIT),
            )
        }

    @Test
    fun launcherRelaunchOverChildActivityFinishesDuplicateAndPreservesChild() =
        onIsolatedDevice("launcher-relaunch-over-child") {
            val initialStart =
                device.executeShellCommand(
                    "am start -W -f 0x10008000" +
                        " -n ${app.packageName}/${MainActivity::class.java.name}",
                )
            assertTrue(
                "Initial start succeeded: $initialStart",
                initialStart.contains("Status: ok"),
            )
            device.awaitChatList(app)
            var initialActivity: MainActivity? = null
            var initialSession: SessionModel? = null
            awaitActivity("Initial MainActivity resumed") { activity ->
                initialActivity = activity
                initialSession = ViewModelProvider(activity)[SessionModel::class.java]
                true
            }
            val expectedActivity = checkNotNull(initialActivity)
            val expectedSession = checkNotNull(initialSession)
            var childActivity: ComponentActivity? = null
            instrumentation.runOnMainSync {
                expectedActivity.startActivity(
                    Intent(expectedActivity, ComponentActivity::class.java),
                )
            }
            await("Child activity resumed on top of MainActivity") {
                childActivity = resumedChildWithWindowFocus()
                childActivity != null && activitiesInStage(Stage.STOPPED).contains(expectedActivity)
            }
            val expectedChild = checkNotNull(childActivity)

            assertTrue("Home key injected", device.pressHome())
            await("Task activities stopped after pressing Home") {
                !device.hasObject(By.pkg(app.packageName)) &&
                    activitiesInStage(Stage.STOPPED)
                        .containsAll(
                            listOf(expectedActivity, expectedChild),
                        )
            }

            val output =
                device.executeShellCommand(
                    "am start -a android.intent.action.MAIN" +
                        " -c android.intent.category.LAUNCHER" +
                        " -f 0x10200000" +
                        " -n ${app.packageName}/${MainActivity::class.java.name}",
                )
            assertFalse("Launcher relaunch failed: $output", output.contains("Error:"))
            await("Duplicate MainActivity finished and child activity regained window focus") {
                device.hasObject(By.pkg(app.packageName)) &&
                    isResumedWithWindowFocus(expectedChild) &&
                    activeMainActivities() == listOf(expectedActivity)
            }

            assertTrue(
                "System Back closes child activity",
                device.pressKeyCode(KeyEvent.KEYCODE_BACK),
            )
            device.awaitChatList(app)
            awaitActivity("Closing child returned to original MainActivity and SessionModel") {
                activity ->
                activity === expectedActivity &&
                    activity.hasWindowFocus() &&
                    ViewModelProvider(activity)[SessionModel::class.java] === expectedSession
            }

            assertTrue(
                "System Back from root leaves app",
                device.pressKeyCode(KeyEvent.KEYCODE_BACK),
            )
            assertTrue(
                "Back from root chat list leaves the app",
                device.wait(Until.gone(By.pkg(app.packageName)), WAIT),
            )
        }

    private fun launch() {
        check(scenario == null)
        scenario = ActivityScenario.launch(MainActivity::class.java)
        device.awaitChatList(app)
    }

    private fun closeActivity() {
        val activeScenario = scenario
        if (activeScenario != null) {
            try {
                activeScenario.close()
            } finally {
                scenario = null
            }
            return
        }
        val active = activeActivities()
        if (active.isEmpty()) return
        instrumentation.runOnMainSync {
            active.forEach { if (!it.isFinishing && !it.isDestroyed) it.finish() }
        }
        await("Launched activities finished") { activeActivities().isEmpty() }
    }

    private fun text(id: Int): UiObject2 =
        requireNotNull(device.wait(Until.findObject(label(id)), WAIT)) {
            "Native control not found: ${app.getString(id)}"
        }

    private fun label(id: Int): BySelector = By.pkg(app.packageName).text(app.getString(id))

    private fun findCurrent(target: BySelector): UiObject2? {
        // API 35 can retain offscreen Compose descendants after a scroll without events.
        check(automation.clearCache()) { "Native accessibility cache could not be cleared" }
        return device.findObject(target)
    }

    private fun reveal(target: BySelector, value: String, firstChoice: Int? = null): UiObject2 {
        if (findCurrent(target) == null) {
            val selector = By.pkg(app.packageName).scrollable(true)
            if (firstChoice != null) selector.hasDescendant(appearanceOption(firstChoice))
            fun container() = requireNotNull(device.wait(Until.findObject(selector), WAIT))
            val visible =
                object : Condition<UiObject2, Boolean> {
                    override fun apply(container: UiObject2) = findCurrent(target) != null
                }
            // The sheet starts at the first choice. The overview can retain a scroll.
            if (firstChoice != null || !container().scrollUntil(Direction.UP, visible)) {
                container().scrollUntil(Direction.DOWN, visible)
            }
        }
        return requireNotNull(
            device.wait(
                object : Condition<UiDevice, UiObject2?> {
                    override fun apply(device: UiDevice) = findCurrent(target)
                },
                WAIT,
            ),
        ) {
            "Native preference control not reachable: $value"
        }
    }

    // Compose exposes the label as a child of the native checkable option.
    private fun appearanceOption(id: Int): BySelector =
        By.pkg(app.packageName).checkable(true).hasDescendant(label(id))

    private fun appearanceRow() =
        By.pkg(app.packageName)
            .clickable(true)
            .checkable(false)
            .enabled(true)
            .hasDescendant(label(SettingsR.string.appearance))

    private fun openAppearance() {
        text(R.string.settings)
        reveal(appearanceRow(), app.getString(SettingsR.string.appearance)).click()
    }

    private fun selectAppearance(id: Int) {
        requireNotNull(device.wait(Until.findObject(appearanceOption(id).enabled(true)), WAIT))
            .click()
        await("Appearance choice is applied") {
            !device.hasObject(appearanceOption(id)) &&
                device.hasObject(appearanceRow().hasDescendant(label(id)))
        }
    }

    private fun dismissAppearance() {
        assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
        await("Appearance sheet is dismissed") {
            !device.hasObject(appearanceOption(SettingsR.string.appearance_system))
        }
    }

    private fun awaitSelectable(id: Int) =
        await("Appearance controls finish loading") {
            device.hasObject(appearanceOption(id).enabled(true))
        }

    private fun awaitSelected(id: Int) =
        await("Confirmed appearance selection: ${app.getString(id)}") {
            device.hasObject(appearanceOption(id).checked(true).enabled(true))
        }

    private fun awaitBars(light: Boolean) =
        awaitActivity("Native system bars follow the resolved app appearance") { activity ->
            val controller =
                WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            controller.isAppearanceLightStatusBars == light &&
                controller.isAppearanceLightNavigationBars == light
        }

    private fun awaitActivity(description: String, check: (MainActivity) -> Boolean) =
        await(description) {
            var matches = false
            instrumentation.runOnMainSync {
                val activity =
                    ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MainActivity>()
                        .singleOrNull()
                matches = activity?.let(check) == true
            }
            matches
        }

    private fun activitiesInStage(stage: Stage): List<android.app.Activity> {
        var result: List<android.app.Activity> = emptyList()
        instrumentation.runOnMainSync {
            result =
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(stage).toList()
        }
        return result
    }

    private fun resumedChildWithWindowFocus(): ComponentActivity? {
        var result: ComponentActivity? = null
        instrumentation.runOnMainSync {
            result =
                ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<ComponentActivity>()
                    .firstOrNull { it !is MainActivity && it.hasWindowFocus() }
        }
        return result
    }

    private fun isResumedWithWindowFocus(activity: android.app.Activity): Boolean {
        var focused = false
        instrumentation.runOnMainSync {
            focused =
                ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .contains(activity) && activity.hasWindowFocus()
        }
        return focused
    }

    private fun activeActivities(): List<android.app.Activity> {
        var result: List<android.app.Activity> = emptyList()
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            result =
                listOf(Stage.CREATED, Stage.STARTED, Stage.RESUMED, Stage.PAUSED, Stage.STOPPED)
                    .flatMap { monitor.getActivitiesInStage(it) }
        }
        return result
    }

    private fun activeMainActivities(): List<MainActivity> =
        activeActivities().filterIsInstance<MainActivity>()

    private fun await(description: String, check: () -> Boolean) {
        assertTrue(
            description,
            device.wait(
                object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice) = check()
                },
                WAIT,
            ) == true,
        )
    }

    private fun isNight(activity: MainActivity): Boolean =
        activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES

    /** Capture before cleanup; preserve every primary/diagnostic/restoration failure. */
    private fun onIsolatedDevice(name: String, test: () -> Unit) {
        val apiFixture = app as TestOkouApplication
        val apiPreferences = apiFixture.snapshotApiPreferences()
        val cacheSnapshot =
            ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val locales = requireNotNull(app.getSystemService(LocaleManager::class.java))
        val applicationLocales = locales.applicationLocales
        val mode = requireNotNull(app.getSystemService(UiModeManager::class.java))
        val nightMode = mode.nightMode
        val failures = mutableListOf<Throwable>()
        try {
            automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            apiFixture.restoreApiPreferences(emptyMap())
            test()
        } catch (failure: Throwable) {
            failures += failure
            try {
                takeScreenshot().writeToTestStorage("$name-failure")
            } catch (diagnostic: Throwable) {
                failure.addSuppressed(diagnostic)
            }
            try {
                TestStorage().openOutputFile("$name-hierarchy.xml").use {
                    device.dumpWindowHierarchy(it)
                }
            } catch (diagnostic: Throwable) {
                failure.addSuppressed(diagnostic)
            }
        } finally {
            fun restore(action: () -> Unit) {
                try {
                    action()
                } catch (failure: Throwable) {
                    failures += failure
                }
            }
            restore { closeActivity() }
            restore { cacheSnapshot.restore() }
            restore { apiFixture.restoreApiPreferences(apiPreferences) }
            restore { locales.applicationLocales = applicationLocales }
            restore { mode.nightMode = nightMode }
            restore { automation.dropShellPermissionIdentity() }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private companion object {
        const val WAIT = 10_000L
    }
}
