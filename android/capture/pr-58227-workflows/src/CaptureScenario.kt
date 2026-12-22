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
            val input = app.pkgSelector().clazz("android.widget.EditText")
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
            nav.await(app.pkgText("09:00"))
            val wednesday = app.pkgSelector().descContains("Wednesday")
            tap(wednesday)
            awaitSave(true)
            capture("weekly-edited.png", app.pkgText("09:00"))
            refresh(weekly(10))
            nav.await(app.pkgText("10:00"))
            awaitSave(true)
            capture("weekly-refreshed.png", app.pkgText("10:00"))
            tap(wednesday)
            awaitSave(false)
            capture("weekly-reverted.png", app.pkgText("10:00"))
            select("Weekly")
            select("Interval")
            nav.await(input) { it.text == "15" }
            awaitSave(true)
            capture("interval-default.png", app.pkgText("Minutes"))
            refresh(
                """{"id":"weekly","ownerUserId":"user-a","enabled":false,"chatThreadId":null,"nextRunAt":null,"lastRunAt":null,"official":null,"kind":"schedule","schedule":{"type":"loop","intervalSeconds":2460},"scheduleSummary":"Interval"}""",
            )
            nav.await(input) { it.text == "41" }
            awaitSave(false)
            capture("interval-confirmed.png", app.pkgText("Minutes"))
        }
}
