package ai.okou.android

import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.ReadyWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.feature.settings.R as SettingsR
import android.app.Instrumentation
import android.app.LocaleManager
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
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
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern
import kotlin.math.roundToInt
import kotlin.reflect.KMutableProperty0
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
            val minChoiceHeight = (48 * app.resources.displayMetrics.density).roundToInt()
            fun button(id: Int) =
                reveal(
                    app.pkgSelector()
                        .clickable(true)
                        .checkable(false)
                        .enabled(true)
                        .hasDescendant(label(id)),
                    app.getString(id),
                )
            fun option(id: Int) =
                reveal(appearanceOption(id).enabled(true), app.getString(id), inPicker = true)
            fun openPicker(row: Int, selected: Int) {
                button(row).click()
                await(
                    "Selected preference is fully visible on opening: ${app.getString(selected)}",
                ) {
                    val choice = device.findCurrent(appearanceOption(selected))
                    choice?.isChecked == true && choice.visibleBounds.height() >= minChoiceHeight
                }
            }
            fun dismissPicker(selected: Int) {
                assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                await("Preference picker is dismissed") {
                    device.findCurrent(appearanceOption(selected)) == null
                }
            }
            launch()
            device.openChatListSettings(app)
            button(UiR.string.updates_title).click()
            text(UiR.string.updates_check)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            await("Update details are dismissed") {
                device.findCurrent(label(UiR.string.updates_check)) == null
            }
            openPicker(SettingsR.string.preference_color_theme, SettingsR.string.palette_default)
            option(SettingsR.string.palette_blue_horizon).click()
            openPicker(
                SettingsR.string.preference_color_theme,
                SettingsR.string.palette_blue_horizon,
            )
            dismissPicker(SettingsR.string.palette_blue_horizon)
            openPicker(SettingsR.string.language_en_us, SettingsR.string.language_en_us)
            option(SettingsR.string.language_zh_hant).click()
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
                device.findCurrent(app.pkgText("藍色地平線")) != null
            }
            openPicker(SettingsR.string.language_zh_hant, SettingsR.string.language_zh_hant)
            dismissPicker(SettingsR.string.language_zh_hant)
        }

    @Test
    fun launcherRelaunchAfterNonLauncherStartReusesActivityAndBackExitsApp() =
        onIsolatedDevice("launcher-relaunch") {
            val (expectedActivity, expectedSession) = startNonLauncherMain()

            assertTrue("Home key injected", device.pressHome())
            await("MainActivity stopped after pressing Home") {
                !device.hasObject(app.pkgSelector()) &&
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
                device.waitGone(app.pkgSelector()),
            )
        }

    @Test
    fun launcherRelaunchOverChildActivityFinishesDuplicateAndPreservesChild() =
        onIsolatedDevice("launcher-relaunch-over-child") {
            val (expectedActivity, expectedSession) = startNonLauncherMain()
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
                !device.hasObject(app.pkgSelector()) &&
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
                device.hasObject(app.pkgSelector()) &&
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
                device.waitGone(app.pkgSelector()),
            )
        }

    private fun startNonLauncherMain(): Pair<MainActivity, SessionModel> {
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
        return checkNotNull(initialActivity) to checkNotNull(initialSession)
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
        requireNotNull(device.waitObject(label(id))) {
            "Native control not found: ${app.getString(id)}"
        }

    private fun label(id: Int): BySelector = app.pkgText(id)

    private fun reveal(target: BySelector, value: String, inPicker: Boolean = false) =
        device.revealSetting(requireNotNull(scenario), target, value, inPicker)

    // Compose exposes the label as a child of the native checkable option.
    private fun appearanceOption(id: Int): BySelector =
        app.pkgSelector().checkable(true).hasDescendant(label(id))

    private fun appearanceRow() =
        app.pkgSelector()
            .clickable(true)
            .checkable(false)
            .enabled(true)
            .hasDescendant(label(SettingsR.string.appearance))

    private fun openAppearance() {
        text(R.string.settings)
        reveal(appearanceRow(), app.getString(SettingsR.string.appearance)).click()
    }

    private fun selectAppearance(id: Int) {
        requireNotNull(device.waitObject(appearanceOption(id).enabled(true))).click()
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
            instrumentation.onMain {
                ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>()
                    .singleOrNull()
                    ?.let(check) == true
            }
        }

    private fun activitiesInStage(stage: Stage): List<android.app.Activity> =
        instrumentation.onMain {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(stage).toList()
        }

    private fun resumedChildWithWindowFocus(): ComponentActivity? = instrumentation.onMain {
        ActivityLifecycleMonitorRegistry.getInstance()
            .getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<ComponentActivity>()
            .firstOrNull { it !is MainActivity && it.hasWindowFocus() }
    }

    private fun isResumedWithWindowFocus(activity: android.app.Activity): Boolean =
        instrumentation.onMain {
            ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .contains(activity) && activity.hasWindowFocus()
        }

    private fun activeActivities(): List<android.app.Activity> = instrumentation.onMain {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        listOf(Stage.CREATED, Stage.STARTED, Stage.RESUMED, Stage.PAUSED, Stage.STOPPED).flatMap {
            monitor.getActivitiesInStage(it)
        }
    }

    private fun activeMainActivities(): List<MainActivity> =
        activeActivities().filterIsInstance<MainActivity>()

    private fun await(description: String, check: () -> Boolean) {
        assertTrue(description, device.waitCondition { check() })
    }

    private fun isNight(activity: MainActivity): Boolean =
        activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES

    /** Capture before cleanup; preserve every primary/diagnostic/restoration failure. */
    private fun onIsolatedDevice(name: String, test: () -> Unit) =
        runNativeCase(
            screenshotName = "$name-failure",
            hierarchyName = "$name-hierarchy.xml",
            device = device,
        ) {
            val locales = requireNotNull(app.getSystemService(LocaleManager::class.java))
            val applicationLocales = locales.applicationLocales
            val mode = requireNotNull(app.getSystemService(UiModeManager::class.java))
            val nightMode = mode.nightMode
            onCleanup { automation.dropShellPermissionIdentity() }
            onCleanup { mode.nightMode = nightMode }
            onCleanup { locales.applicationLocales = applicationLocales }
            automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            preserveAppState(clearPreferences = true)
            onCleanup { closeActivity() }
            test()
        }
}

internal const val NATIVE_WAIT_MS = 10_000L

internal class NativeCaseScope(
    val instrumentation: Instrumentation,
    val device: UiDevice,
    private val failures: MutableList<Throwable>,
) {
    private val cleanups = mutableListOf<() -> Unit>()
    private var failureDiagnostic: ((Throwable) -> Unit)? = null

    val app: TestOkouApplication
        get() = instrumentation.targetContext.applicationContext as TestOkouApplication

    val failed: Boolean
        get() = failures.isNotEmpty()

    fun onCleanup(action: () -> Unit) {
        cleanups += action
    }

    fun <T> replace(property: KMutableProperty0<T>, value: T) {
        val previous = property.get()
        onCleanup { property.set(previous) }
        property.set(value)
    }

    fun <T : AutoCloseable> autoClose(resource: T): T {
        onCleanup { resource.close() }
        return resource
    }

    fun createJournal(prefix: String): ComposerJournalStore {
        val directory = tempCacheDir(prefix)
        val journal = ComposerJournalStore(app, directory)
        onCleanup { runBlocking { journal.close() } }
        return journal
    }

    fun onFailure(action: (Throwable) -> Unit) {
        failureDiagnostic = action
    }

    fun preserveAppState(clearPreferences: Boolean = false) {
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        onCleanup { app.restoreApiPreferences(preferences) }
        onCleanup { cache.restore() }
        if (clearPreferences) app.restoreApiPreferences(emptyMap())
    }

    fun preserveAuth(): TestAuthentication {
        val auth = app.authentication as TestAuthentication
        val original = auth.state.value
        onCleanup { auth.state.value = original }
        return auth
    }

    fun tempCacheDir(prefix: String): File {
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), prefix).toFile()
        onCleanup { check(directory.deleteRecursively()) }
        return directory
    }

    fun launchMain(): ActivityScenario<MainActivity> {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        onCleanup { scenario.close() }
        device.awaitChatList(app)
        return scenario
    }

    private fun chatJobs(ready: ReadyWorkspace) =
        listOf(ready.chats.viewModelScope.coroutineContext[Job])

    fun composerJobs(ready: ReadyWorkspace) =
        listOf(ready.composer.viewModelScope.coroutineContext[Job]) + chatJobs(ready)

    fun launchWithArtifactJobs() =
        launchMainAndTrackReadyJobs(
            readyJobs = { ready ->
                chatJobs(ready) +
                    listOf(
                        ready.artifacts.viewModelScope.coroutineContext[Job],
                        ready.chatArtifacts.viewModelScope.coroutineContext[Job],
                    )
            },
        )

    fun launchMainAndTrackReadyJobs(
        readyJobs: (ReadyWorkspace) -> List<Job?> = ::chatJobs,
        releaseBeforeClose: () -> Unit = {},
    ): ActivityScenario<MainActivity> = startTrackedMain(readyJobs, releaseBeforeClose).first

    fun withTrackedMain(block: (ActivityScenario<MainActivity>) -> Unit) {
        val (scenario, closeAndDrain) = startTrackedMain()
        block(scenario)
        closeAndDrain()
    }

    private fun startTrackedMain(
        readyJobs: (ReadyWorkspace) -> List<Job?> = ::chatJobs,
        releaseBeforeClose: () -> Unit = {},
    ): Pair<ActivityScenario<MainActivity>, () -> Unit> {
        val tracked = LinkedHashSet<Job>()
        fun captureJobs(scenario: ActivityScenario<MainActivity>) {
            scenario.onActivity { activity ->
                val state = ViewModelProvider(activity)[SessionModel::class.java].uiState.value
                state.ready?.let { ready ->
                    readyJobs(ready).filterNotNullTo(tracked)
                    ready.history.viewModelScope.coroutineContext[Job]?.let(tracked::add)
                }
                when (val opening = state.opening) {
                    is OpeningWorkspace.Authorized ->
                        listOfNotNull(
                                opening.chats.viewModelScope.coroutineContext[Job],
                                opening.history.viewModelScope.coroutineContext[Job],
                                opening.composer.viewModelScope.coroutineContext[Job],
                                opening.forYou?.viewModelScope?.coroutineContext?.get(Job),
                            )
                            .forEach { tracked += it }
                    is OpeningWorkspace.Cached ->
                        listOfNotNull(
                                opening.chats.viewModelScope.coroutineContext[Job],
                                opening.history.viewModelScope.coroutineContext[Job],
                                opening.draftComposer.viewModelScope.coroutineContext[Job],
                                opening.forYou?.viewModelScope?.coroutineContext?.get(Job),
                            )
                            .forEach { tracked += it }
                    else -> Unit
                }
            }
        }
        var scenario: ActivityScenario<MainActivity>? = null
        var closed = false
        fun closeAndDrain() {
            if (closed) return
            closed = true
            val stepFailures = mutableListOf<Throwable>()
            fun runStep(step: () -> Unit) {
                try {
                    step()
                } catch (error: Throwable) {
                    stepFailures += error
                }
            }
            // LIFO teardown: releaseBeforeClose() -> captureJobs() -> scenario.close() -> join.
            runStep(releaseBeforeClose)
            scenario?.let { launched ->
                try {
                    captureJobs(launched)
                } catch (_: Throwable) {}
                runStep { launched.close() }
            }
            runStep {
                runBlocking { withTimeout(NATIVE_WAIT_MS) { tracked.forEach { it.join() } } }
            }
            MultipleFailureException.assertEmpty(stepFailures)
        }
        onCleanup(::closeAndDrain)
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        device.awaitChatList(app)
        captureJobs(launched)
        return launched to ::closeAndDrain
    }

    fun editText(enabled: Boolean = false): BySelector =
        app.pkgSelector().clazz("android.widget.EditText").apply { if (enabled) enabled(true) }

    fun editor(
        enabled: Boolean = false,
        requireFocus: Boolean = false,
        expectedText: String? = null,
    ): UiObject2 =
        checkNotNull(
            device.waitObject(
                editText(enabled).apply {
                    if (requireFocus) focused(true)
                    if (expectedText != null) text(expectedText)
                },
            ),
        ) {
            "Editor did not match enabled=$enabled focus=$requireFocus text=$expectedText"
        }

    /** The types stand on one scrolling line, so a later one can start past the window's edge. */
    fun chooseSearchType(id: Int) {
        val type = app.pkgText(id)
        val first = app.pkgText(UiR.string.chat_search_all)
        val choice =
            checkNotNull(
                device.waitFor {
                    try {
                        val current = findObject(type)
                        if (current != null && current.visibleBounds.right < displayWidth) {
                            return@waitFor current
                        }
                        val row =
                            generateSequence(findObject(first)) { it.parent }
                                .firstOrNull { it.isScrollable }
                        val _ = row?.scroll(Direction.RIGHT, 0.5f)
                    } catch (_: StaleObjectException) {
                        // Read the row again in its new position.
                    }
                    null
                },
            ) {
                "Search type not reachable: ${app.getString(id)}"
            }
        choice.click()
    }

    fun openArtifactFile(title: String) {
        desc(R.string.chat_search_short).click()
        chooseSearchType(R.string.chat_search_artifacts)
        desc(ArtifactsR.string.artifact_type_filter).click()
        val filesFilter = app.pkgText(ArtifactsR.string.artifact_filter_files)
        text(ArtifactsR.string.artifact_filter_files).click()
        check(device.waitGone(filesFilter)) { "Artifact filter menu did not close" }
        clickArtifactRow(title)
    }

    fun returnToArtifactList() {
        val returnButton = app.pkgDesc(ArtifactsR.string.artifact_return_list)
        desc(ArtifactsR.string.artifact_return_list).click()
        check(device.waitGone(returnButton)) { "Back did not return to the Artifacts list" }
    }

    fun clickArtifactRow(title: String) {
        val target =
            app.pkgSelector().clickable(true).enabled(true).hasDescendant(app.pkgText(title))
        check(
            device.waitCondition {
                try {
                    val row = findCurrent(target) ?: return@waitCondition false
                    row.click()
                    true
                } catch (_: StaleObjectException) {
                    // Re-query the row if a filter update or return scroll replaces its node.
                    false
                }
            },
        ) {
            "Missing artifact row: $title"
        }
    }

    fun withDisplayOverrides(
        size: String? = null,
        density: Int? = null,
        fontScale: String? = null,
        block: () -> Unit,
    ) {
        val originalSize = size?.let {
            val current = device.executeShellCommand("wm size")
            check(current.contains("Physical size:"))
            Regex("Override size: (\\d+x\\d+)").find(current)?.groupValues?.get(1)
        }
        val originalDensity = density?.let {
            val current = device.executeShellCommand("wm density")
            check(current.contains("Physical density:"))
            Regex("Override density: (\\d+)").find(current)?.groupValues?.get(1)
        }
        val originalFontScale = fontScale?.let {
            device.executeShellCommand("settings get system font_scale").trim()
        }
        var primaryError: Throwable? = null
        try {
            if (size != null) device.executeShellCommand("wm size $size")
            if (density != null) device.executeShellCommand("wm density $density")
            if (fontScale != null) {
                device.executeShellCommand("settings put system font_scale $fontScale")
            }
            block()
        } catch (error: Throwable) {
            primaryError = error
            throw error
        } finally {
            val restoreFailures = mutableListOf<Throwable>()
            fun restore(command: String) {
                try {
                    device.executeShellCommand(command)
                } catch (error: Throwable) {
                    restoreFailures += error
                }
            }
            if (originalFontScale != null) {
                restore(
                    if (originalFontScale.toFloatOrNull() == null) {
                        "settings delete system font_scale"
                    } else {
                        "settings put system font_scale $originalFontScale"
                    },
                )
            }
            if (size != null) restore("wm size ${originalSize ?: "reset"}")
            if (density != null) restore("wm density ${originalDensity ?: "reset"}")
            if (primaryError != null) {
                restoreFailures.forEach(primaryError::addSuppressed)
            } else {
                MultipleFailureException.assertEmpty(restoreFailures)
            }
        }
    }

    fun text(value: String): UiObject2 =
        checkNotNull(device.waitObject(app.pkgText(value))) { "Missing $value" }

    fun text(id: Int): UiObject2 = text(app.getString(id))

    fun desc(value: String): UiObject2 =
        checkNotNull(device.waitObject(app.pkgDesc(value))) { "Missing $value" }

    fun desc(id: Int): UiObject2 = desc(app.getString(id))

    fun awaitIme(
        scenario: ActivityScenario<MainActivity>,
        visible: Boolean,
        failureMessage: () -> String = { "Expected IME visible=$visible" },
    ) {
        if (!device.waitCondition { scenario.isImeVisible() == visible }) {
            throw AssertionError(failureMessage())
        }
    }

    internal fun captureFailure(error: Throwable, screenshotName: String, hierarchyName: String?) {
        fun runDiagnostic(capture: () -> Unit) {
            try {
                capture()
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        }
        failureDiagnostic?.let { action -> runDiagnostic { action(error) } }
        runDiagnostic { takeScreenshot().writeToTestStorage(screenshotName) }
        if (hierarchyName != null) {
            runDiagnostic {
                TestStorage().openOutputFile(hierarchyName).use {
                    device.dumpWindowHierarchy(it)
                }
            }
        }
    }

    internal fun runCleanups() {
        for (cleanup in cleanups.asReversed()) {
            try {
                cleanup()
            } catch (error: Throwable) {
                failures += error
            }
        }
    }
}

internal fun runNativeCase(
    screenshotName: String,
    hierarchyName: String? = null,
    device: UiDevice? = null,
    block: NativeCaseScope.() -> Unit,
) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val resolvedDevice = device ?: UiDevice.getInstance(instrumentation)
    val failures = mutableListOf<Throwable>()
    val scope = NativeCaseScope(instrumentation, resolvedDevice, failures)
    try {
        if (InstrumentationRegistry.getArguments().containsKey("okouCaptureRunId")) {
            resolvedDevice.dismissSystemUiAnrForCapture()
        }
        scope.block()
    } catch (error: Throwable) {
        failures += error
        scope.captureFailure(error, screenshotName, hierarchyName)
    } finally {
        scope.runCleanups()
    }
    MultipleFailureException.assertEmpty(failures)
}

private fun UiDevice.dismissSystemUiAnrForCapture() {
    // Android also owns app ANR dialogs. Match the title and action in one focused window.
    val window = findWindow(By.Window.pkg("android").focused(true)) ?: return
    val title = By.res("android", "alertTitle").text("System UI isn't responding")
    if (!window.hasObject(title)) return

    val wait = By.res("android", "aerr_wait").enabled(true).clickable(true)
    val button =
        checkNotNull(window.findObjects(wait).singleOrNull()) {
            "Expected one enabled Wait button in the System UI ANR dialog"
        }
    button.click()
    check(waitGone(title)) { "System UI ANR dialog remained after tapping Wait" }
    Log.i("OkouCapture", "Dismissed the System UI ANR dialog with Wait")
}

internal fun Context.pkgSelector(): BySelector = By.pkg(packageName)

internal fun Context.pkgText(text: String): BySelector = By.pkg(packageName).text(text)

internal fun Context.pkgText(id: Int): BySelector = pkgText(getString(id))

internal fun Context.pkgDesc(desc: String): BySelector = By.pkg(packageName).desc(desc)

internal fun Context.pkgDesc(id: Int): BySelector = pkgDesc(getString(id))

private fun UiDevice.findCurrent(target: BySelector): UiObject2? {
    // API 35 can retain offscreen Compose descendants after a scroll without events.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        check(InstrumentationRegistry.getInstrumentation().uiAutomation.clearCache()) {
            "Native accessibility cache could not be cleared"
        }
    }
    return findObject(target)
}

internal fun UiDevice.revealSetting(
    scenario: ActivityScenario<MainActivity>,
    target: BySelector,
    value: String,
    inPicker: Boolean = false,
): UiObject2 {
    val app = InstrumentationRegistry.getInstrumentation().targetContext
    val selector = app.pkgSelector().scrollable(true)
    // The first choice can leave the lazy list after a swipe.
    if (inPicker) selector.hasDescendant(app.pkgSelector().checkable(true))
    val scroll = SettingsScroll(this)
    val barTop = navigationBarTop(scenario)
    var direction = if (inPicker) Direction.DOWN else Direction.UP
    return requireNotNull(
        waitFor {
            try {
                val item = findCurrent(target)
                val container = findObject(selector)
                if (item != null && !item.visibleBounds.isEmpty) {
                    // The page draws under the navigation bar, which takes the taps there.
                    val clear = item.visibleBounds.centerY() < barTop
                    if (clear || container?.canScroll(Direction.DOWN) != true) {
                        return@waitFor item
                    }
                    direction = Direction.DOWN
                }
                if (container == null) return@waitFor null
                // The overview can retain a scroll. Search back to the top first.
                if (direction == Direction.UP && !container.canScroll(Direction.UP)) {
                    direction = Direction.DOWN
                }
                if (container.canScroll(direction)) scroll.swipe(container, direction, 0.8f)
            } catch (_: StaleObjectException) {
                // Re-read the current window within the same deadline.
            }
            null
        },
    ) {
        "Native preference control not reachable: $value (direction=$direction)"
    }
}

private fun UiDevice.navigationBarTop(scenario: ActivityScenario<MainActivity>): Int {
    var bar = 0
    scenario.onActivity { activity ->
        val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
        bar = insets?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
    }
    return displayHeight - bar
}

internal fun UiObject2.canScroll(direction: Direction): Boolean {
    val actionId =
        if (direction == Direction.DOWN) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
    return accessibilityNodeInfo.actionList.any { it.id == actionId }
}

/** One search in the Settings overview or a choice sheet. Callers refresh the tree each pass. */
internal class SettingsScroll(private val device: UiDevice) {
    private val label = By.text(Pattern.compile(".+"))
    private var previousPosition: Pair<String?, Rect>? = null

    fun swipe(container: UiObject2, direction: Direction, fraction: Float): Boolean {
        // Compose can move without the event UiObject2.scroll waits for. Only send another
        // gesture once the first visible label or its bounds have changed.
        val first = container.findObject(label) ?: return false
        val position = first.text to first.visibleBounds
        if (position == previousPosition) return false
        val bounds = container.visibleBounds
        if (bounds.isEmpty) return false
        // Center the drag within the same 10% top and bottom margins as UiObject2.scroll.
        val offset = (bounds.height() * 0.4f * fraction).roundToInt()
        val top = Point(bounds.centerX(), bounds.centerY() - offset)
        val bottom = Point(bounds.centerX(), bounds.centerY() + offset)
        val (start, end) = if (direction == Direction.DOWN) bottom to top else top to bottom
        // Finish the same touch in place to avoid flinging past the row.
        check(device.swipe(arrayOf(start, end, end), 10)) {
            "Settings swipe failed: $start to $end in $bounds"
        }
        previousPosition = position
        return true
    }
}

internal fun UiDevice.waitCondition(
    timeoutMs: Long = NATIVE_WAIT_MS,
    predicate: UiDevice.() -> Boolean,
): Boolean = wait(Condition<UiDevice, Boolean> { it.predicate() }, timeoutMs) == true

internal fun <T : Any> UiDevice.waitFor(
    timeoutMs: Long = NATIVE_WAIT_MS,
    produce: UiDevice.() -> T?,
): T? = wait(Condition<UiDevice, T?> { it.produce() }, timeoutMs)

internal fun UiDevice.waitObject(
    selector: BySelector,
    timeoutMs: Long = NATIVE_WAIT_MS,
): UiObject2? = wait(Until.findObject(selector), timeoutMs)

internal fun UiDevice.waitGone(
    selector: BySelector,
    timeoutMs: Long = NATIVE_WAIT_MS,
): Boolean = wait(Until.gone(selector), timeoutMs) == true

internal fun <T> Instrumentation.onMain(block: () -> T): T {
    val result = AtomicReference<T>()
    runOnMainSync { result.set(block()) }
    return result.get()
}

internal fun ActivityScenario<MainActivity>.isImeVisible(): Boolean {
    var visible = false
    onActivity { activity ->
        visible =
            ViewCompat.getRootWindowInsets(activity.window.decorView)
                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
    }
    return visible
}
