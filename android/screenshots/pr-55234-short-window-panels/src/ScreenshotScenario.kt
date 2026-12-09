package ai.okou.android.screenshots

import ai.okou.android.BuildConfig
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.AndroidUpdates
import ai.okou.android.api.generated.AndroidUpdatesRelease
import ai.okou.android.awaitChatList
import ai.okou.android.testPreferences
import ai.okou.android.updates.AppUpdates
import ai.okou.android.updates.UpdateRecord
import ai.okou.android.updates.UpdateService
import ai.okou.android.updates.UpdateStore
import android.app.UiModeManager
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiWindow
import androidx.test.uiautomator.Until
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val navigation = ScreenshotNavigation(instrumentation)
    private val appWindow = By.Window.pkg(app.packageName).focused(true)

    @Test fun lightPanels() = capturePanels("light", UiModeManager.MODE_NIGHT_NO)

    @Test fun darkPanels() = capturePanels("dark", UiModeManager.MODE_NIGHT_YES)

    private fun capturePanels(suffix: String, nightMode: Int) {
        val modes = checkNotNull(app.getSystemService(UiModeManager::class.java))
        val originalNightMode = modes.nightMode
        val originalScale = device.executeShellCommand("settings get system font_scale").trim()
        val originalPreferences = app.snapshotApiPreferences()
        val originalInitialPreferences = app.initialPreferences
        val originalOwner = app.updateOwner
        val owner = updateFixture()
        var scenario: ActivityScenario<MainActivity>? = null
        var adopted = false
        val failures = mutableListOf<Throwable>()
        try {
            automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            adopted = true
            modes.nightMode = nightMode
            device.executeShellCommand("settings put system font_scale 2.0")
            app.initialPreferences = testPreferences().copy(timezone = "Asia/Shanghai")
            app.restoreApiPreferences(emptyMap())
            app.updateOwner = owner

            val activity = ActivityScenario.launch(MainActivity::class.java)
            scenario = activity
            activity.onActivity {
                it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            awaitConfiguration(suffix == "dark")
            device.awaitChatList(app)
            navigation.await(By.pkg(app.packageName).desc(app.getString(R.string.updates_download)))
            navigation
                .await(By.pkg(app.packageName).desc(app.getString(R.string.chat_more_actions)))
                .click()
            navigation.await(label(R.string.settings)) { it.isEnabled }.click()

            val shanghai = "Shanghai (UTC+8)"
            openSettingsRow(R.string.settings_timezone, value = shanghai)
            val selectedZone =
                By.pkg(app.packageName).checked(true).hasDescendant(By.text(shanghai))
            val zone = awaitPanel(selectedZone, title = R.string.settings_timezone)
            val selected = checkNotNull(zone.findObject(selectedZone))
            check(
                selected.visibleBounds.height() >=
                    (48 * app.resources.displayMetrics.density).toInt(),
            )
            check(zone.findObjects(By.pkg(app.packageName).checkable(true)).size > 1)
            ScreenshotCapture.capture("time-zone-$suffix.png")
            check(device.pressBack())
            check(device.wait(Until.gone(selectedZone), 10_000)) { "Time zone panel stayed open" }

            openSettingsRow(R.string.updates_title)
            val action = label(R.string.updates_download)
            val update = awaitPanel(action, title = R.string.updates_title)
            val installed =
                By.pkg(app.packageName)
                    .text(app.getString(R.string.updates_installed, BuildConfig.VERSION_NAME))
            val version =
                By.pkg(app.packageName).text(app.getString(R.string.updates_version, "99.0.0"))
            check(update.hasObject(installed) && update.hasObject(version))
            check(update.hasObject(label(R.string.updates_close)))
            ScreenshotCapture.capture("app-updates-$suffix.png")
        } catch (failure: Throwable) {
            failures += failure
            for (diagnostic in
                listOf<() -> Unit>(
                    { takeScreenshot().writeToTestStorage("short-panels-$suffix-failure") },
                    {
                        TestStorage().openOutputFile("short-panels-$suffix-hierarchy.xml").use {
                            device.dumpWindowHierarchy(it)
                        }
                    },
                )) try {
                diagnostic()
            } catch (error: Throwable) {
                failure.addSuppressed(error)
            }
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    { scenario?.close() },
                    { owner.close() },
                    { app.updateOwner = originalOwner },
                    { app.initialPreferences = originalInitialPreferences },
                    { app.restoreApiPreferences(originalPreferences) },
                    {
                        val command =
                            if (originalScale.toFloatOrNull() == null)
                                "settings delete system font_scale"
                            else "settings put system font_scale $originalScale"
                        device.executeShellCommand(command)
                    },
                    { if (adopted) modes.nightMode = originalNightMode },
                    { if (adopted) automation.dropShellPermissionIdentity() },
                )) try {
                cleanup()
            } catch (error: Throwable) {
                failures += error
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun label(id: Int): BySelector = By.pkg(app.packageName).text(app.getString(id))

    private fun openSettingsRow(id: Int, value: String? = null) {
        val row = By.pkg(app.packageName).clickable(true).enabled(true).hasDescendant(label(id))
        if (value != null) row.hasDescendant(By.text(value))
        navigation
            .reveal(By.pkg(app.packageName).scrollable(true), row, requireFullAction = true)
            .click()
    }

    private fun awaitPanel(visible: BySelector, title: Int): UiWindow {
        val back = By.pkg(app.packageName).desc(app.getString(R.string.back))
        val ready =
            Condition<UiDevice, UiWindow?> { current ->
                try {
                    check(automation.clearCache())
                    current.findWindow(appWindow)?.takeIf {
                        it.hasObject(back) &&
                            it.hasObject(label(title)) &&
                            it.findObject(visible)?.visibleBounds?.isEmpty == false
                    }
                } catch (_: StaleObjectException) {
                    null
                }
            }
        return checkNotNull(device.wait(ready, 10_000)) {
            "Expected the full-screen native panel for ${app.getString(title)}"
        }
    }

    private fun awaitConfiguration(dark: Boolean) {
        var actual = "no resumed Activity"
        val ready =
            Condition<UiDevice, Boolean> {
                var matches = false
                instrumentation.runOnMainSync {
                    val activity =
                        ActivityLifecycleMonitorRegistry.getInstance()
                            .getActivitiesInStage(Stage.RESUMED)
                            .filterIsInstance<MainActivity>()
                            .singleOrNull()
                    if (activity != null) {
                        val config = activity.resources.configuration
                        val bounds = activity.windowManager.currentWindowMetrics.bounds
                        val height = bounds.height() / activity.resources.displayMetrics.density
                        val night =
                            config.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                                Configuration.UI_MODE_NIGHT_YES
                        actual =
                            "${bounds.width()} × ${bounds.height()}px, ${height}dp high, " +
                                "fontScale=${config.fontScale}, dark=$night"
                        matches =
                            bounds.width() > bounds.height() &&
                                height < 480f &&
                                config.fontScale == 2f &&
                                night == dark
                    }
                }
                matches
            }
        check(device.wait(ready, 10_000)) {
            "Expected short landscape, fontScale=2, dark=$dark; $actual"
        }
    }

    private fun updateFixture(): AppUpdates {
        val release =
            AndroidUpdatesRelease(
                "99.0.0",
                24,
                10_200_000,
                "a".repeat(64),
                "https://static.okou.io/unused",
                "",
            )
        return AppUpdates(
            object : UpdateService {
                override suspend fun initialize(retainedRelease: AndroidUpdatesRelease?) = Unit

                override suspend fun check() = AndroidUpdates(null, release)

                override suspend fun recover(release: AndroidUpdatesRelease): File? = null

                override suspend fun download(
                    release: AndroidUpdatesRelease,
                    progress: (Long) -> Unit,
                ): File = error("This scenario only opens update details")

                override fun close() = Unit
            },
            object : UpdateStore {
                override suspend fun load(): UpdateRecord? = null

                override suspend fun save(record: UpdateRecord) = Unit
            },
            BuildConfig.VERSION_NAME,
            android.os.Build.VERSION.SDK_INT,
        )
    }
}
