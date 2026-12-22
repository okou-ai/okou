package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.ComposerApiFixture
import ai.okou.android.ScreenCapture
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.pkgDesc
import ai.okou.android.pkgSelector
import ai.okou.android.pkgText
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.waitForStableInActiveWindow
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun workflows() =
        runNativeCase("workflow-failure", "workflow-hierarchy") {
            preserveAppState()
            val auth = preserveAuth()
            val chats = app.chatService
            val composer = app.composerService
            val search = app.searchService
            val workflows = app.workflows
            val fixture =
                WorkflowApiFixture(chats = ComposerApiFixture(simulateHistory = false).chats)
            onCleanup {
                app.chatService = chats
                app.composerService = composer
                app.searchService = search
                app.workflows = workflows
                fixture.close()
            }
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.searchService = fixture.service
            app.workflows = fixture.service.workflowService
            fun weekly(hour: Int) =
                fixture.schedule("weekly", cron = "0 $hour * * 1", timezone = "UTC")
            fixture.additionalRules = listOf(weekly(9))
            fixture.gmailConnected.set(true)
            auth.state.value = testAuthenticationState()
            val scenario = launchMainAndTrackReadyJobs()
            val nav = CaptureNavigation(instrumentation)
            fun tap(selector: BySelector) {
                val control = nav.await(selector) { it.isEnabled && !it.visibleBounds.isEmpty }
                control.click()
            }
            fun select(label: String) = tap(app.pkgText(label))
            fun capture(file: String, selector: BySelector) {
                nav.await(selector)
                device.waitForStableInActiveWindow(stableTimeoutMs = 3000L).screenshot?.recycle()
                nav.await(selector)
                ScreenCapture.takeScreenshot(file)
            }
            tap(app.pkgDesc("Search workspace"))
            nav.await(app.pkgSelector().textContains("Workflows")) {
                    it.isEnabled &&
                        it.visibleBounds.width() >= 64 * app.resources.displayMetrics.density
                }
                .click()
            val row = app.pkgSelector().textContains("Release checklist")
            tap(row)
            select("Automations")
            nav.await(app.pkgSelector().textContains("Weekly on Mon at 09:00"))
            select("Edit")
            fun awaitSave(enabled: Boolean) {
                nav.await(app.pkgText("Save")) { label ->
                    val button =
                        generateSequence(label) { it.parent }.firstOrNull { it.isClickable }
                    button?.isEnabled == enabled
                }
            }
            fun refresh(rule: String) {
                scenario.moveToState(Lifecycle.State.CREATED)
                fixture.additionalRules = listOf(rule)
                scenario.moveToState(Lifecycle.State.RESUMED)
            }
            val utc = "Coordinated Universal Time (UTC+0)"
            val dakar = "Dakar (UTC+0)"
            val shanghai = "Shanghai (UTC+8)"
            nav.await(app.pkgText(utc))
            awaitSave(false)
            select(utc)
            select(dakar)
            awaitSave(true)
            capture("zone-changed.png", app.pkgText(dakar))
            select(dakar)
            val list =
                nav.await(app.pkgSelector().scrollable(true)) { item ->
                    item.findObject(app.pkgText(dakar)) != null
                }
            list.scroll(Direction.UP, 0.4f)
            select(utc)
            awaitSave(false)
            capture("zone-restored.png", app.pkgText(utc))
            refresh(fixture.schedule("weekly", cron = "0 9 * * 1", timezone = "Asia/Shanghai"))
            nav.await(app.pkgText(shanghai))
            awaitSave(false)
            capture("zone-refreshed.png", app.pkgText(shanghai))
        }
}
