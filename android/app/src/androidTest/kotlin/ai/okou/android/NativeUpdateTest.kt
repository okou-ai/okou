package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.generated.AndroidUpdates
import ai.okou.android.api.generated.AndroidUpdatesRelease
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.updates.AppUpdates
import ai.okou.android.updates.UpdateCheck
import ai.okou.android.updates.UpdateRecord
import ai.okou.android.updates.UpdateService
import ai.okou.android.updates.UpdateStore
import ai.okou.android.updates.UpdateTransfer
import android.app.UiModeManager
import android.content.res.Configuration
import android.graphics.Rect
import android.text.format.Formatter
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.Lifecycle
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
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Searchable
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.UiWindow
import androidx.test.uiautomator.Until
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class NativeUpdateTest {
    @Test
    fun aReadyUpdateShowsTheWaitingActionAcrossUpdateSurfaces() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val download = CompletableDeferred<Unit>()
        val release = nativeUpdateRelease()
        val owner =
            AppUpdates(
                object : UpdateService {
                    override suspend fun initialize(retainedRelease: AndroidUpdatesRelease?) = Unit

                    override suspend fun check() = AndroidUpdates(null, release)

                    override suspend fun recover(release: AndroidUpdatesRelease): File? =
                        error("A paused Activity cannot start the install handoff")

                    override suspend fun download(
                        release: AndroidUpdatesRelease,
                        progress: (Long) -> Unit,
                    ): File {
                        download.await()
                        return File(app.cacheDir, "updates/native-update-fixture.apk")
                    }

                    override fun close() = Unit
                },
                EmptyUpdateStore,
                app.installedVersion.name,
                35,
            )
        val previous = app.updateOwner
        var scenario: ActivityScenario<MainActivity>? = null
        val failures = mutableListOf<Throwable>()
        try {
            app.updateOwner = owner
            val activity = ActivityScenario.launch(MainActivity::class.java)
            scenario = activity
            fun find(selector: BySelector): UiObject2 =
                checkNotNull(device.wait(Until.findObject(selector), 10_000)) {
                    "Expected update state $selector"
                }
            fun text(id: Int) = By.pkg(app.packageName).text(app.getString(id))

            device.awaitChatList(app)
            val update =
                device.enabledUpdateControl(
                    By.pkg(app.packageName).desc(app.getString(R.string.updates_download)),
                )
            val toolbarBounds = update.visibleBounds
            update.click()
            device
                .enabledUpdateControl(
                    By.pkg(app.packageName).desc(app.getString(R.string.updates_downloading, "0%")),
                )
                .click()
            find(text(R.string.updates_preparing))
            instrumentation.setInTouchMode(false)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_TAB))
            device.awaitKeyboardFocus(text(UiR.string.updates_close))

            // Exercise the paused, still visible window without another Activity covering it.
            activity.onActivity {
                instrumentation.callActivityOnPause(it)
                assertEquals(Lifecycle.State.STARTED, it.lifecycle.currentState)
            }
            download.complete(Unit)
            val waiting = text(R.string.updates_waiting_to_install)
            fun assertNoWaitAction(control: UiObject2) {
                assertFalse(
                    generateSequence(control) { it.parent }.any { it.isClickable && it.isEnabled },
                )
            }
            assertNoWaitAction(find(waiting))
            device.awaitKeyboardFocus(text(UiR.string.updates_close))
            captureUpdate(device, "details-waiting-to-install")
            assertTrue(device.pressDPadCenter())
            val toolbar =
                find(
                    By.pkg(app.packageName)
                        .desc(app.getString(R.string.updates_waiting_to_install)),
                )
            assertNoWaitAction(toolbar)
            assertEquals(toolbarBounds, toolbar.visibleBounds)
            captureUpdate(device, "toolbar-waiting-to-install")

            owner.requireUpdate(RequiredUpdate(release.version))
            find(text(R.string.updates_required))
            assertNoWaitAction(find(waiting))
            captureUpdate(device, "required-waiting-to-install")
        } catch (error: Throwable) {
            failures += error
            try {
                takeScreenshot().writeToTestStorage("android-update-install-wait-failure")
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            download.cancel()
            for (cleanup in
                listOf<() -> Unit>(
                    { scenario?.close() },
                    { instrumentation.resetInTouchMode() },
                    { app.updateOwner = previous },
                    { owner.close() },
                )) try {
                cleanup()
            } catch (error: Throwable) {
                failures += error
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    @Test
    fun updateSharesProgressInstallsFromSearchAndKeepsTheRequiredGateAcrossRecreation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val initialization = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val heldCheck = AtomicReference<CompletableDeferred<Unit>?>(null)
        val firstProgress = CompletableDeferred<Unit>()
        val download = AtomicReference(CompletableDeferred<File>())
        val release = nativeUpdateRelease()
        val failNextCheck = AtomicBoolean(true)
        val candidate = AtomicReference(release.copy(version = app.installedVersion.name))
        val file = File(app.cacheDir, "updates/native-update-fixture.apk")
        val owner =
            AppUpdates(
                object : UpdateService {
                    override suspend fun initialize(retainedRelease: AndroidUpdatesRelease?) {
                        initialization.await()
                    }

                    override suspend fun check(): AndroidUpdates {
                        gate.await()
                        heldCheck.get()?.await()
                        if (failNextCheck.getAndSet(false))
                            throw IOException("fixture check failed")
                        return AndroidUpdates(null, candidate.get())
                    }

                    override suspend fun recover(release: AndroidUpdatesRelease): File? =
                        file.takeIf(File::isFile)

                    override suspend fun download(
                        release: AndroidUpdatesRelease,
                        progress: (Long) -> Unit,
                    ): File {
                        firstProgress.await()
                        progress(release.size * 53 / 100)
                        return download.get().await()
                    }

                    override fun close() = Unit
                },
                EmptyUpdateStore,
                app.installedVersion.name,
                35,
            )
        val previous = app.updateOwner
        app.updateOwner = owner
        var scenario: ActivityScenario<MainActivity>? = null
        val mode = requireNotNull(app.getSystemService(UiModeManager::class.java))
        val nightMode = mode.nightMode
        val automation = instrumentation.uiAutomation
        var adoptedNightModePermission = false
        val failures = mutableListOf<Throwable>()
        try {
            scenario = ActivityScenario.launch(MainActivity::class.java)
            fun find(label: BySelector) = device.wait(Until.findObject(label), 10_000)
            fun text(value: String) = find(By.pkg(app.packageName).text(value))
            fun button(label: BySelector): UiObject2 = device.enabledUpdateControl(label)
            fun click(label: Int) =
                button(By.pkg(app.packageName).text(app.getString(label))).click()
            fun exists(label: Int) = assertNotNull(text(app.getString(label)))
            val settingsSelector = By.pkg(app.packageName).scrollable(true)
            val updateTitle = By.pkg(app.packageName).text(app.getString(R.string.updates_title))
            fun canScroll(container: UiObject2, direction: Direction): Boolean {
                val actionId =
                    if (direction == Direction.DOWN) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                return container.accessibilityNodeInfo.actionList.any { it.id == actionId }
            }
            fun readSettingsUpdateRow(label: BySelector? = null): SettingsRowSnapshot? =
                try {
                    check(automation.clearCache())
                    val settings = device.findObject(settingsSelector) ?: return null
                    val viewport = settings.visibleBounds
                    if (viewport.isEmpty) return null
                    val row =
                        generateSequence(settings.findObject(updateTitle)) { it.parent }
                            .firstOrNull { it.isClickable } ?: return null
                    val bounds = row.visibleBounds
                    if (bounds.isEmpty) return null
                    val labelVisible =
                        label == null ||
                            row.findObject(label)?.visibleBounds?.let {
                                viewport.strictlyContains(it)
                            } == true
                    SettingsRowSnapshot(bounds, viewport, row.isEnabled, labelVisible)
                } catch (_: StaleObjectException) {
                    null
                }
            fun revealSettingsUpdate(label: String): SettingsRowMeasurement {
                val target = By.pkg(app.packageName).text(label)
                var lastSnapshot: SettingsRowSnapshot? = null
                val ready =
                    Condition<UiDevice, SettingsRowMeasurement?> {
                        val snapshot = readSettingsUpdateRow(target)
                        lastSnapshot = snapshot
                        snapshot
                            ?.takeIf {
                                it.enabled &&
                                    it.labelVisible &&
                                    it.viewport.strictlyContains(it.bounds)
                            }
                            ?.let { SettingsRowMeasurement(it.bounds, it.viewport) }
                    }
                fun settleMeasurement(): SettingsRowMeasurement {
                    device.waitForIdle()
                    return checkNotNull(device.wait(ready, 10_000)) {
                        "Expected settled unclipped Settings update control $label " +
                            "(lastSnapshot=$lastSnapshot)"
                    }
                }
                assertTrue(
                    "Expected chat list to close before revealing $label",
                    device.wait(Until.gone(chatListRegion(app)), 10_000),
                )
                checkNotNull(find(settingsSelector)) {
                    "Expected scrollable Settings container before revealing $label"
                }
                if (ready.apply(device) != null) return settleMeasurement()
                var searchDirection = Direction.DOWN
                var lastBounds: Rect? = null
                var lastViewport: Rect? = null
                var lastCanScrollForward = false
                var lastCanScrollBackward = false
                repeat(12) {
                    val current = readSettingsUpdateRow()
                    val nudge =
                        if (current != null) {
                            lastBounds = current.bounds
                            lastViewport = current.viewport
                            if (current.viewport.strictlyContains(current.bounds)) {
                                // Row is already unclipped; wait for status/enabled state without
                                // scrolling away.
                                return settleMeasurement()
                            }
                            when {
                                current.bounds.top <= current.viewport.top -> Direction.UP
                                current.bounds.bottom >= current.viewport.bottom -> Direction.DOWN
                                else -> {
                                    // Horizontally clipped while Settings finishes its entrance
                                    // motion.
                                    if (device.wait(ready, 600) != null) return settleMeasurement()
                                    return@repeat
                                }
                            }
                        } else {
                            null
                        }
                    var scrolled = false
                    try {
                        check(automation.clearCache())
                        val settings = device.findObject(settingsSelector)
                        if (settings != null) {
                            if (current == null) lastViewport = settings.visibleBounds
                            lastCanScrollForward = canScroll(settings, Direction.DOWN)
                            lastCanScrollBackward = canScroll(settings, Direction.UP)
                            val direction =
                                if (nudge != null) {
                                    nudge.takeIf {
                                        if (it == Direction.DOWN) lastCanScrollForward
                                        else lastCanScrollBackward
                                    }
                                } else {
                                    when {
                                        searchDirection == Direction.DOWN && lastCanScrollForward ->
                                            Direction.DOWN
                                        searchDirection == Direction.DOWN &&
                                            lastCanScrollBackward -> {
                                            searchDirection = Direction.UP
                                            Direction.UP
                                        }
                                        searchDirection == Direction.UP && lastCanScrollBackward ->
                                            Direction.UP
                                        else -> null
                                    }
                                }
                            if (direction != null) {
                                settings.scroll(direction, if (nudge != null) 0.4f else 0.75f)
                                scrolled = true
                            }
                        }
                    } catch (_: StaleObjectException) {
                        // Retry with a fresh Settings container snapshot.
                    }
                    val found = if (scrolled) ready.apply(device) else device.wait(ready, 600)
                    if (found != null) return settleMeasurement()
                }
                error(
                    "Expected fully visible Settings update control $label " +
                        "(lastBounds=$lastBounds, lastViewport=$lastViewport, " +
                        "canScrollForward=$lastCanScrollForward, " +
                        "canScrollBackward=$lastCanScrollBackward)",
                )
            }
            fun captureState(name: String) = captureUpdate(device, name)
            val focusedAppWindow = By.Window.pkg(app.packageName).focused(true)
            val back = By.pkg(app.packageName).desc(app.getString(UiR.string.back))
            fun awaitFocusedWindowShowing(
                label: BySelector,
                without: BySelector? = null,
            ): UiWindow {
                var lastObservation = "no focused app window"
                val windowShowingLabel =
                    Condition<UiDevice, UiWindow?> {
                        try {
                            check(automation.clearCache())
                            val window = it.findWindow(focusedAppWindow)
                            lastObservation =
                                when {
                                    window == null -> "no focused app window"
                                    !window.hasObject(label) -> "window ${window.id} missing label"
                                    without != null && window.hasObject(without) ->
                                        "window ${window.id} still showing $without"
                                    else -> return@Condition window
                                }
                            null
                        } catch (_: StaleObjectException) {
                            lastObservation = "stale window"
                            null
                        }
                    }
                return checkNotNull(device.wait(windowShowingLabel, 10_000)) {
                    "Expected the focused app window to show $label. Last observed $lastObservation"
                }
            }
            fun focusReadingRegion(
                windowContent: BySelector,
                reader: BySelector = By.pkg(app.packageName).scrollable(true),
            ) {
                awaitFocusedWindowShowing(windowContent)
                val focused = By.copy(reader).focused(true)
                repeat(3) {
                    if (device.hasObject(focused)) return
                    assertTrue(
                        "Could not send Tab to the update window",
                        device.pressKeyCode(KeyEvent.KEYCODE_TAB),
                    )
                    if (device.wait(Until.hasObject(focused), 1_000)) return
                }
                assertNotNull("Expected keyboard focus on $reader", find(focused))
            }
            fun withShortWindowAndLargeText(
                width: Int,
                height: Int = 850,
                detailsOpen: Boolean = false,
                block: () -> Unit,
            ) {
                val originalWidth = device.displayWidth
                val originalHeight = device.displayHeight
                val originalScale = app.resources.configuration.fontScale
                val originalSize =
                    device
                        .executeShellCommand("wm size")
                        .substringAfter("Override size: ", "")
                        .trim()
                val fontScale = device.executeShellCommand("settings get system font_scale").trim()
                val restoreFontScale =
                    if (fontScale.toFloatOrNull() == null) "settings delete system font_scale"
                    else "settings put system font_scale $fontScale"
                fun awaitWindowConfiguration(change: String, size: String, scale: Float) {
                    var display = "unknown"
                    var activityScale: Float? = null
                    val configured =
                        Condition<UiDevice, Boolean> {
                            display = "${it.displayWidth}x${it.displayHeight}"
                            instrumentation.runOnMainSync {
                                activityScale =
                                    ActivityLifecycleMonitorRegistry.getInstance()
                                        .getActivitiesInStage(Stage.RESUMED)
                                        .filterIsInstance<MainActivity>()
                                        .singleOrNull()
                                        ?.let { activity ->
                                            activity.resources.configuration.fontScale
                                        }
                            }
                            display == size && activityScale == scale
                        }
                    check(device.wait(configured, 10_000)) {
                        "Expected $change to leave a resumed app at $size with font scale $scale. " +
                            "Last observed display $display and Activity font scale " +
                            "${activityScale ?: "unavailable"}"
                    }
                }
                val size = "${width}x$height"
                val windowFailures = mutableListOf<Throwable>()
                try {
                    device.executeShellCommand("wm size $size")
                    awaitWindowConfiguration("display resize", size, originalScale)
                    // The Activity can resume before the dialog gets focus. Only the compact
                    // details panel shows Back, so the previous sheet cannot satisfy this wait.
                    if (detailsOpen) awaitFocusedWindowShowing(back)
                    device.executeShellCommand("settings put system font_scale 2.0")
                    awaitWindowConfiguration("font scale change", size, 2f)
                    block()
                } catch (failure: Throwable) {
                    windowFailures += failure
                    for (capture in
                        listOf<() -> Unit>(
                            {
                                takeScreenshot()
                                    .writeToTestStorage("android-update-compact-failure")
                            },
                            {
                                TestStorage()
                                    .openOutputFile("android-update-compact-failure-hierarchy.xml")
                                    .use { device.dumpWindowHierarchy(it) }
                            },
                        )) try {
                        capture()
                    } catch (diagnostic: Throwable) {
                        failure.addSuppressed(diagnostic)
                    }
                } finally {
                    try {
                        device.executeShellCommand(restoreFontScale)
                        if (detailsOpen && windowFailures.isEmpty()) {
                            awaitWindowConfiguration("font scale restoration", size, originalScale)
                            awaitFocusedWindowShowing(back)
                        }
                    } catch (cleanup: Throwable) {
                        windowFailures += cleanup
                    }
                    try {
                        device.executeShellCommand("wm size ${originalSize.ifBlank { "reset" }}")
                    } catch (cleanup: Throwable) {
                        windowFailures += cleanup
                    }
                }
                MultipleFailureException.assertEmpty(windowFailures)
                awaitWindowConfiguration(
                    "restoration",
                    "${originalWidth}x$originalHeight",
                    originalScale,
                )
                if (detailsOpen) awaitFocusedWindowShowing(updateTitle, without = back)
            }
            device.awaitChatList(app)
            val searchLabel = app.getString(R.string.chat_search_workspace)
            val search = By.pkg(app.packageName).desc(searchLabel)
            val searchBounds = button(search).visibleBounds
            val density = app.resources.displayMetrics.density
            fun assertGap(expectedDp: Int, actualPx: Int) {
                // Compose rounds layout spacing first. UI Automator rounds each edge separately.
                val expectedPx = (expectedDp * density).roundToInt()
                assertEquals(expectedPx.toFloat(), actualPx.toFloat(), 1f)
            }
            val avatar =
                By.pkg(app.packageName)
                    .descStartsWith(app.getString(R.string.auth_switch_workspace))
            val filterAction = By.pkg(app.packageName).desc(app.getString(R.string.chat_filter))
            val settingsAction = By.pkg(app.packageName).desc(app.getString(R.string.settings))
            val moreAction =
                By.pkg(app.packageName).desc(app.getString(UiR.string.chat_more_actions))
            assertGap(8, searchBounds.left - button(avatar).visibleBounds.right)
            assertGap(8, button(filterAction).visibleBounds.left - searchBounds.right)
            assertGap(
                4,
                button(settingsAction).visibleBounds.left -
                    button(filterAction).visibleBounds.right,
            )
            assertFalse(device.hasObject(moreAction))
            captureState("toolbar-current")
            val updateTarget = app.getString(R.string.updates_version, "99.0.0")
            val installedVersion =
                app.getString(R.string.updates_installed, app.installedVersion.name)
            val close = By.pkg(app.packageName).text(app.getString(UiR.string.updates_close))
            fun detailsBounds() =
                checkNotNull(text(installedVersion)).visibleBounds to button(close).visibleBounds
            fun closeDetails() {
                assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                assertTrue(
                    "Back did not dismiss the update details",
                    device.wait(Until.gone(close), 10_000),
                )
                button(By.pkg(app.packageName).text(app.getString(R.string.updates_title)))
            }
            fun backToChatList() {
                assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                device.awaitChatList(app)
            }
            device.openChatListSettings(app)
            val noUpdateNeeded = app.getString(R.string.updates_not_needed)
            val updateNeeded = app.getString(R.string.updates_needed)
            val checking = app.getString(R.string.updates_check_in_progress)
            val checkFailed = app.getString(R.string.updates_status_check_failed)
            val initialSettingsUpdate = revealSettingsUpdate(app.getString(R.string.updates_title))
            val settingsUpdateBounds = initialSettingsUpdate.bounds
            fun assertSettingsRowSize() {
                device.waitForIdle()
                val current =
                    checkNotNull(
                        device.wait(
                            Condition<UiDevice, SettingsRowMeasurement?> {
                                readSettingsUpdateRow()
                                    ?.takeIf { it.enabled }
                                    ?.let { SettingsRowMeasurement(it.bounds, it.viewport) }
                            },
                            10_000,
                        ),
                    ) {
                        "Expected enabled Settings update control while checking row size"
                    }
                val bounds = current.bounds
                val details =
                    "initial=$settingsUpdateBounds (viewport=${initialSettingsUpdate.viewport}), " +
                        "current=$bounds (viewport=${current.viewport})"
                assertTrue(
                    "Expected App updates row to stay fully inside viewport: $details",
                    current.viewport.strictlyContains(bounds),
                )
                assertEquals(
                    "App updates row width changed: $details",
                    settingsUpdateBounds.width(),
                    bounds.width(),
                )
                assertEquals(
                    "App updates row height changed: $details",
                    settingsUpdateBounds.height(),
                    bounds.height(),
                )
            }
            assertFalse(device.hasObject(By.pkg(app.packageName).text(noUpdateNeeded)))
            captureState("settings-unchecked")
            click(R.string.updates_title)
            button(By.pkg(app.packageName).text(app.getString(R.string.updates_check)))
            assertFalse(
                device.hasObject(
                    By.pkg(app.packageName).text(app.getString(R.string.updates_current)),
                ),
            )
            captureState("details-unchecked")
            val initialDetailsBounds = detailsBounds()
            closeDetails()
            withShortWindowAndLargeText(width = 1000, height = 1600) {
                val rowBounds = revealSettingsUpdate(app.getString(R.string.updates_title)).bounds
                val titleBounds = checkNotNull(find(updateTitle)).visibleBounds
                assertFalse(device.hasObject(By.pkg(app.packageName).text(checking)))
                captureState("settings-unchecked-large-text")

                initialization.complete(Unit)
                val statusBounds = checkNotNull(text(checking)).visibleBounds
                assertTrue(statusBounds.top >= titleBounds.bottom)
                device.enabledUpdateControl(updateTitle, expectedBounds = rowBounds)
                assertEquals(titleBounds, checkNotNull(find(updateTitle)).visibleBounds)
                captureState("settings-checking-large-text")
            }
            revealSettingsUpdate(checking)
            click(R.string.updates_title)
            exists(R.string.updates_check_in_progress)
            captureState("details-checking")
            assertEquals(initialDetailsBounds, detailsBounds())
            closeDetails()
            revealSettingsUpdate(checking)
            assertSettingsRowSize()
            captureState("settings-checking")
            click(R.string.updates_title)
            exists(R.string.updates_check_in_progress)
            gate.complete(Unit)
            exists(R.string.updates_error_check)
            button(By.pkg(app.packageName).text(app.getString(R.string.updates_retry_check)))
            captureState("details-check-failed")
            assertEquals(initialDetailsBounds, detailsBounds())
            closeDetails()
            assertNotNull(text(checkFailed))
            assertSettingsRowSize()
            captureState("settings-check-failed")
            click(R.string.updates_title)
            exists(R.string.updates_error_check)
            assertEquals(initialDetailsBounds, detailsBounds())
            captureState("details-reopened-check-failed")
            click(R.string.updates_retry_check)
            exists(R.string.updates_current)
            captureState("details-up-to-date")
            assertEquals(initialDetailsBounds, detailsBounds())
            closeDetails()
            assertNotNull(text(noUpdateNeeded))
            assertSettingsRowSize()
            captureState("settings-current")
            candidate.set(release.copy(minimumSdk = 36))
            val recheck = CompletableDeferred<Unit>()
            heldCheck.set(recheck)
            click(R.string.updates_title)
            exists(R.string.updates_current)
            assertEquals(initialDetailsBounds, detailsBounds())
            click(R.string.updates_check)
            exists(R.string.updates_check_in_progress)
            assertEquals(initialDetailsBounds, detailsBounds())
            captureState("details-manual-checking")
            recheck.complete(Unit)
            exists(R.string.updates_android_unsupported)
            assertNotNull(text(updateTarget))
            assertNotNull(
                text(
                    app.getString(
                        R.string.updates_package_size,
                        Formatter.formatShortFileSize(app, release.size),
                    ),
                ),
            )
            captureState("details-incompatible")
            closeDetails()
            backToChatList()
            val incompatibleToolbar =
                By.pkg(app.packageName).desc(app.getString(R.string.updates_android_unsupported))
            button(incompatibleToolbar)
            captureState("toolbar-incompatible")
            button(incompatibleToolbar).click()
            exists(R.string.updates_check_compatible)
            captureState("toolbar-incompatible-details")

            candidate.set(release)
            click(R.string.updates_check_compatible)
            exists(R.string.updates_download)
            assertNotNull(text(updateTarget))
            device.waitForIdle()
            assertEquals(initialDetailsBounds, detailsBounds())

            val downloadLabel =
                By.pkg(app.packageName).text(app.getString(R.string.updates_download))
            val downloadBounds = button(downloadLabel).visibleBounds
            val checkError =
                By.pkg(app.packageName).text(app.getString(R.string.updates_error_check))
            failNextCheck.set(true)
            instrumentation.runOnMainSync { owner.check() }
            val latestError = checkNotNull(device.wait(Until.findObject(checkError), 10_000))
            val availableVersion = checkNotNull(text(updateTarget))
            assertTrue(latestError.visibleBounds.top >= availableVersion.visibleBounds.bottom)
            assertEquals(downloadBounds, button(downloadLabel).visibleBounds)
            assertEquals(initialDetailsBounds, detailsBounds())
            captureState("details-compatible-check-failed")
            instrumentation.runOnMainSync { owner.check() }
            assertTrue(device.wait(Until.gone(checkError), 10_000))
            click(UiR.string.updates_close)
            assertTrue(device.wait(Until.gone(close), 10_000))

            val updateAction = app.getString(R.string.updates_download)
            val updateSelector = By.pkg(app.packageName).desc(updateAction)
            val updateBounds = button(updateSelector).visibleBounds
            fun captureAlignedUpdate(name: String, bounds: Rect, searchField: Rect) {
                assertGap(48, bounds.width())
                assertEquals(searchField.top, bounds.top)
                assertEquals(searchField.bottom, bounds.bottom)
                val primary =
                    resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false).primary.toArgb()
                device.waitForIdle()
                val screenshot = takeScreenshot()
                try {
                    // Sample inside the painted container, above the icon or progress label.
                    assertEquals(primary, screenshot.getPixel(bounds.centerX(), bounds.top + 2))
                    screenshot.writeToTestStorage("android-update-$name")
                } finally {
                    screenshot.recycle()
                }
            }
            assertEquals(searchBounds, button(search).visibleBounds)
            assertGap(48, updateBounds.height())
            assertGap(8, updateBounds.left - searchBounds.right)
            captureAlignedUpdate("toolbar-available", updateBounds, searchBounds)
            withShortWindowAndLargeText(width = 1000, height = 1600) {
                val scaledSearch = button(search).visibleBounds
                assertTrue(scaledSearch.height() > searchBounds.height())
                captureAlignedUpdate(
                    "toolbar-available-large-text",
                    button(updateSelector).visibleBounds,
                    scaledSearch,
                )
            }
            device.enabledUpdateControl(updateSelector, expectedBounds = updateBounds)
            assertTrue(
                device.wait(Until.gone(By.desc(app.getString(R.string.chat_filter))), 10_000),
            )
            val more = button(moreAction)
            assertGap(4, more.visibleBounds.left - updateBounds.right)
            assertEquals(1, device.findObjects(By.pkg(app.packageName).desc(updateAction)).size)
            assertFalse(device.hasObject(settingsAction))
            more.click()
            val filter = app.getString(R.string.chat_filter)
            val newProject = app.getString(R.string.chat_project_create)
            val inbox = app.getString(R.string.chat_inbox)
            fun awaitMenuFocus(label: String) =
                device.awaitKeyboardFocus(By.pkg(app.packageName).text(label))
            assertNotNull(text(filter))
            assertFalse(device.hasObject(By.pkg(app.packageName).text(newProject)))
            assertNotNull(text(app.getString(R.string.settings)))
            instrumentation.setInTouchMode(false)
            awaitMenuFocus(filter)
            assertTrue(device.pressDPadCenter())
            awaitMenuFocus(inbox)
            captureState("toolbar-project-filter")
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_MOVE_END))
            awaitMenuFocus(newProject)
            assertTrue(device.pressDPadDown())
            awaitMenuFocus(inbox)
            assertTrue(device.pressDPadUp())
            awaitMenuFocus(newProject)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_MOVE_HOME))
            awaitMenuFocus(inbox)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_ESCAPE))
            awaitMenuFocus(filter)
            assertTrue(device.pressDPadCenter())
            awaitMenuFocus(inbox)
            // A popup can close without emitting the accessibility event that pressBack awaits.
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            awaitMenuFocus(filter)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            val moreLabel = app.getString(UiR.string.chat_more_actions)
            device.awaitKeyboardFocus(By.pkg(app.packageName).desc(moreLabel))
            assertTrue(device.wait(Until.gone(By.pkg(app.packageName).text(filter)), 10_000))
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_DPAD_LEFT))
            device.awaitKeyboardFocus(By.pkg(app.packageName).desc(updateAction))
            captureState("toolbar-focused")
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_DPAD_RIGHT))
            device.awaitKeyboardFocus(By.pkg(app.packageName).desc(moreLabel))
            assertTrue(device.pressDPadCenter())
            awaitMenuFocus(filter)
            assertTrue(device.pressDPadCenter())
            awaitMenuFocus(inbox)
            // Dismissing a popup can leave no accessibility acknowledgement for UiDevice.click.
            device.click(updateBounds.centerX(), updateBounds.centerY())
            assertTrue(device.wait(Until.gone(By.pkg(app.packageName).text(inbox)), 10_000))
            assertTrue(device.wait(Until.gone(By.pkg(app.packageName).text(filter)), 10_000))
            assertFalse(device.hasObject(By.pkg(app.packageName).text(updateTarget)))
            fun openOverflow() =
                requireNotNull(device.wait(Until.findObject(By.desc(moreLabel)), 10_000)).click()
            openOverflow()
            click(R.string.settings)
            revealSettingsUpdate(updateNeeded)
            assertSettingsRowSize()
            captureState("settings-available")
            click(R.string.updates_title)
            assertNotNull(text(updateTarget))
            captureState("details-available")
            closeDetails()
            backToChatList()
            button(By.pkg(app.packageName).desc(updateAction)).click()
            val preparing = app.getString(R.string.updates_preparing)
            val zeroPercent = "0%"
            val initialProgress = app.getString(R.string.updates_downloading, zeroPercent)
            val progressAtStart = button(By.pkg(app.packageName).desc(initialProgress))
            assertEquals(updateBounds, progressAtStart.visibleBounds)
            assertNotNull(text(zeroPercent))
            captureState("toolbar-starting")
            progressAtStart.click()
            assertNotNull(text(updateTarget))
            assertNotNull(text(preparing))
            captureState("details-preparing")
            firstProgress.complete(Unit)
            val percent = "53%"
            val progressLabel = app.getString(R.string.updates_downloading, percent)
            assertNotNull(text(progressLabel))
            captureState("details-progress")
            click(UiR.string.updates_close)
            assertTrue(owner.state.value.transfer is UpdateTransfer.Downloading)

            val progress = button(By.pkg(app.packageName).desc(progressLabel))
            assertEquals(updateBounds, progress.visibleBounds)
            assertNotNull(text(percent))
            assertFalse(device.hasObject(By.pkg(app.packageName).text(updateTarget)))
            captureState("toolbar-progress")
            progress.click()
            assertNotNull(text(updateTarget))
            click(UiR.string.updates_close)

            openOverflow()
            click(R.string.settings)
            revealSettingsUpdate(updateNeeded)
            assertSettingsRowSize()
            captureState("settings-progress")
            backToChatList()

            download.get().completeExceptionally(IOException("fixture download failed"))
            val failed =
                button(
                    By.pkg(app.packageName).desc(app.getString(R.string.updates_download_failed)),
                )
            assertEquals(updateBounds, failed.visibleBounds)
            captureState("toolbar-failed")
            failed.click()
            val targetBounds = checkNotNull(text(updateTarget)).visibleBounds
            val errorBounds =
                checkNotNull(text(app.getString(R.string.updates_error_download))).visibleBounds
            assertTrue(errorBounds.top >= targetBounds.bottom)
            captureState("details-download-failed")
            failNextCheck.set(true)
            instrumentation.runOnMainSync {
                owner.check()
                assertEquals(UpdateCheck.Failed, owner.state.value.check)
            }
            exists(R.string.updates_error_download)
            assertFalse(device.hasObject(checkError))
            assertEquals(initialDetailsBounds, detailsBounds())
            candidate.set(release.copy(version = "99.1.0", minimumSdk = 36))
            instrumentation.runOnMainSync { owner.check() }
            exists(R.string.updates_android_unsupported)
            assertNotNull(text(app.getString(R.string.updates_version, "99.1.0")))
            val downloadError =
                By.pkg(app.packageName).text(app.getString(R.string.updates_error_download))
            assertFalse(device.hasObject(downloadError))
            assertEquals(initialDetailsBounds, detailsBounds())
            captureState("details-replacement-incompatible")
            candidate.set(release)
            click(R.string.updates_check_compatible)
            exists(R.string.updates_download)
            assertNotNull(text(updateTarget))
            assertFalse(device.hasObject(downloadError))
            captureState("details-replacement-download")

            download.set(CompletableDeferred())
            click(R.string.updates_download)
            assertNotNull(text(progressLabel))
            val rateLimited = download.getAndSet(CompletableDeferred())
            rateLimited.completeExceptionally(ApiFailure.Http(429, null, null, 60))
            val waiting = checkNotNull(text(app.getString(R.string.updates_retry_download)))
            assertTrue(
                generateSequence(waiting) { it.parent }.any { it.isClickable && it.isEnabled },
            )
            captureState("details-retry-waiting")
            assertEquals(initialDetailsBounds, detailsBounds())
            val retry = By.pkg(app.packageName).text(app.getString(R.string.updates_retry_download))
            withShortWindowAndLargeText(width = 780, detailsOpen = true) {
                awaitFocusedWindowShowing(retry)
                captureState("details-short-retry-waiting")
            }
            withShortWindowAndLargeText(width = 1000, height = 620, detailsOpen = true) {
                val installed = By.pkg(app.packageName).text(installedVersion)
                val dialog = awaitFocusedWindowShowing(installed)
                checkNotNull(dialog.findObject(back))
                val headerBounds = checkNotNull(dialog.findObject(updateTitle)).visibleBounds
                val minimumHeight = (48 * density).roundToInt() - 1

                fun pageDownTo(description: String, visible: () -> Boolean) {
                    val target =
                        Condition<UiDevice, Boolean> {
                            try {
                                check(automation.clearCache())
                                visible()
                            } catch (_: StaleObjectException) {
                                false
                            }
                        }
                    repeat(6) {
                        if (target.apply(device)) return
                        assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_PAGE_DOWN))
                        if (device.wait(target, 1_000)) return
                    }
                    assertTrue("Page Down did not reveal $description", target.apply(device))
                }

                focusReadingRegion(installed)
                assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_PAGE_UP))
                assertNotNull(text(installedVersion))
                captureState("details-extreme-short")
                pageDownTo("the download error") { device.hasObject(downloadError) }
                // Insets and large text leave too little space for a body line and a pinned footer.
                pageDownTo("both actions with a usable touch target") {
                    listOf(close, retry).all { label ->
                        generateSequence(device.findObject(label)) { it.parent }
                            .any {
                                it.isClickable &&
                                    it.isEnabled &&
                                    it.visibleBounds.height() >= minimumHeight
                            }
                    }
                }
                assertEquals(
                    headerBounds,
                    checkNotNull(awaitFocusedWindowShowing(retry).findObject(updateTitle))
                        .visibleBounds,
                )
                captureState("details-extreme-short-recovery")
            }
            click(R.string.updates_retry_download)
            assertNotNull(text(progressLabel))
            click(UiR.string.updates_close)

            button(search).click()
            val searchQuery = "fixture query"
            val searchEditor = By.pkg(app.packageName).clazz("android.widget.EditText")
            val searchField = requireNotNull(find(searchEditor))
            searchField.setText(searchQuery)
            val searchWithQuery = By.copy(searchEditor).text(searchQuery)
            val permissionHeading =
                By.pkg(app.packageName).text(app.getString(R.string.updates_allow_install))
            val later = By.pkg(app.packageName).text(app.getString(R.string.updates_later))
            val installSettings =
                By.pkg(app.packageName).text(app.getString(R.string.updates_open_settings))
            withShortWindowAndLargeText(width = 1000, height = 900) {
                // Complete the download after search has returned at the compact size.
                awaitFocusedWindowShowing(searchWithQuery)
                check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
                file.writeText("verified package from the service fixture")
                check(download.get().complete(file)) { "Expected a pending fixture download" }
                val dialog = awaitFocusedWindowShowing(permissionHeading)
                val minTouchHeight = (48 * density).roundToInt() - 1
                for (label in listOf(later, installSettings)) {
                    val action = device.enabledUpdateControl(label, within = dialog)
                    assertTrue(
                        "Expected a visible 48dp target for $label",
                        action.visibleBounds.height() >= minTouchHeight,
                    )
                }
                // Read keyboard focus from the active accessibility tree. The heading scopes
                // the search to the permission dialog even if other window roots are retained.
                val reader =
                    By.pkg(app.packageName)
                        .scrollable(true)
                        .hasAncestor(By.hasDescendant(By.copy(permissionHeading)))
                instrumentation.setInTouchMode(false)
                assertNotNull(
                    "Expected a keyboard-focusable permission reading region",
                    find(By.copy(reader).focusable(true)),
                )
                focusReadingRegion(permissionHeading, reader)
                captureState("install-permission-short")
                val focusedDialog = awaitFocusedWindowShowing(permissionHeading)
                device.enabledUpdateControl(later, within = focusedDialog).click()
                awaitFocusedWindowShowing(searchWithQuery)
            }
            awaitFocusedWindowShowing(searchWithQuery)
            button(By.pkg(app.packageName).desc(app.getString(UiR.string.back))).click()
            device.awaitChatList(app)
            val ready = button(By.pkg(app.packageName).desc(app.getString(R.string.updates_ready)))
            captureState("toolbar-ready")
            ready.click()
            val normalDialog = awaitFocusedWindowShowing(permissionHeading)
            device.enabledUpdateControl(installSettings, within = normalDialog)
            captureState("install-permission")
            device.enabledUpdateControl(later, within = normalDialog).click()
            awaitFocusedWindowShowing(chatListRegion(app))
            openOverflow()
            click(R.string.settings)
            revealSettingsUpdate(updateNeeded)
            assertSettingsRowSize()
            captureState("settings-ready")
            click(R.string.updates_title)
            assertNotNull(text(updateTarget))
            captureState("details-ready")
            closeDetails()

            val activeLocale = app.resources.configuration.locales.toLanguageTags()
            download.set(CompletableDeferred())
            val belowMinimum = release.copy(minimumSdk = 36)
            candidate.set(belowMinimum)
            owner.requireUpdate(RequiredUpdate("99.1.0"))
            val checkVersions =
                By.pkg(app.packageName).text(app.getString(R.string.updates_check_compatible))
            assertTrue(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(device: UiDevice): Boolean =
                            owner.state.value.let {
                                it.required &&
                                    it.check == UpdateCheck.Checked &&
                                    it.candidate == belowMinimum
                            }
                    },
                    10_000,
                ) == true,
            )
            exists(R.string.updates_unavailable)
            assertFalse(device.hasObject(By.pkg(app.packageName).text(updateTarget)))
            assertFalse(
                device.hasObject(
                    By.pkg(app.packageName)
                        .text(app.getString(R.string.updates_required_incompatible)),
                ),
            )
            val checkVersionsBounds = button(checkVersions).visibleBounds
            captureState("required-no-eligible-version")
            candidate.set(release.copy(version = "99.1.0", minimumSdk = 36))
            button(checkVersions).click()
            exists(R.string.updates_required_incompatible)
            exists(R.string.updates_newer_android_required)
            exists(R.string.updates_required_incompatible_description)
            assertNotNull(text(app.getString(R.string.updates_version, "99.1.0")))
            assertEquals(checkVersionsBounds, button(checkVersions).visibleBounds)
            captureState("required-incompatible")
            withShortWindowAndLargeText(width = 1000) {
                exists(R.string.updates_required_incompatible_short)
                val action = button(checkVersions)
                assertTrue(action.visibleBounds.height() >= (48 * density).roundToInt() - 1)
                focusReadingRegion(checkVersions)
                captureState("required-incompatible-short")
                candidate.set(release.copy(version = "99.1.0"))
                action.click()
                exists(R.string.updates_download)
            }
            exists(R.string.updates_required)
            exists(R.string.updates_download)
            captureState("update-required")
            scenario.recreate()
            exists(R.string.updates_required)
            assertEquals(activeLocale, app.resources.configuration.locales.toLanguageTags())
            assertTrue(owner.state.value.required)
            takeScreenshot().writeToTestStorage("android-update-required-restored")
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            assertTrue(device.wait(Until.gone(By.pkg(app.packageName)), 10_000))
            scenario.close()
            scenario = ActivityScenario.launch(MainActivity::class.java)
            exists(R.string.updates_required)
            click(R.string.updates_download)
            assertNotNull(text(progressLabel))
            captureState("required-progress")

            automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            adoptedNightModePermission = true
            mode.nightMode = UiModeManager.MODE_NIGHT_YES
            val nightConfiguration =
                object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice): Boolean =
                        (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                            Configuration.UI_MODE_NIGHT_YES
                }
            assertTrue(device.wait(nightConfiguration, 10_000) == true)
            exists(R.string.updates_required)
            assertNotNull(text(progressLabel))
            captureState("required-progress-dark")
        } catch (error: Throwable) {
            failures += error
            for (capture in
                listOf<() -> Unit>(
                    { takeScreenshot().writeToTestStorage("android-update-failure") },
                    {
                        TestStorage().openOutputFile("android-update-failure-hierarchy.xml").use {
                            device.dumpWindowHierarchy(it)
                        }
                    },
                )) try {
                capture()
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            initialization.complete(Unit)
            gate.complete(Unit)
            heldCheck.get()?.complete(Unit)
            firstProgress.complete(Unit)
            for (cleanup in
                listOf<() -> Unit>(
                    { scenario?.close() },
                    { owner.close() },
                    { file.delete() },
                    { app.updateOwner = previous },
                    { instrumentation.resetInTouchMode() },
                    { if (adoptedNightModePermission) mode.nightMode = nightMode },
                    { if (adoptedNightModePermission) automation.dropShellPermissionIdentity() },
                )) try {
                cleanup()
            } catch (error: Throwable) {
                failures += error
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}

private data class SettingsRowMeasurement(val bounds: Rect, val viewport: Rect)

private data class SettingsRowSnapshot(
    val bounds: Rect,
    val viewport: Rect,
    val enabled: Boolean,
    val labelVisible: Boolean,
)

private fun Rect.strictlyContains(inner: Rect): Boolean =
    !isEmpty &&
        !inner.isEmpty &&
        inner.left > left &&
        inner.top > top &&
        inner.right < right &&
        inner.bottom < bottom

private fun nativeUpdateRelease() =
    AndroidUpdatesRelease(
        "99.0.0",
        24,
        10_200_000,
        "a".repeat(64),
        "https://static.okou.io/android-updates/releases/99.0.0/${"a".repeat(64)}.apk",
        "",
    )

private object EmptyUpdateStore : UpdateStore {
    override suspend fun load(): UpdateRecord? = null

    override suspend fun save(record: UpdateRecord) = Unit
}

private fun UiDevice.enabledUpdateControl(
    label: BySelector,
    expectedBounds: Rect? = null,
    within: Searchable = this,
): UiObject2 =
    checkNotNull(
        wait(
            object : Condition<UiDevice, UiObject2?> {
                override fun apply(device: UiDevice): UiObject2? =
                    try {
                        generateSequence(within.findObject(label)) { it.parent }
                            .firstOrNull { it.isClickable }
                            ?.takeIf {
                                it.isEnabled &&
                                    (expectedBounds == null || it.visibleBounds == expectedBounds)
                            }
                    } catch (_: StaleObjectException) {
                        null
                    }
            },
            10_000,
        ),
    ) {
        val bounds = expectedBounds?.let { " with visible bounds $it" }.orEmpty()
        "Expected enabled update control $label$bounds"
    }

private fun captureUpdate(device: UiDevice, name: String) {
    device.waitForIdle()
    takeScreenshot().writeToTestStorage("android-update-$name")
}
