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
            val initial = "*/9 * * * *"
            fun rule(cron: String, zone: String) =
                fixture.schedule("rejected-cron", cron = cron, timezone = zone)
            fixture.additionalRules = listOf(rule(initial, "UTC"))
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
            nav.await(app.pkgSelector().textContains(initial))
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
            val input = app.pkgSelector().clazz("android.widget.EditText")
            val error = app.pkgText("Couldn’t save. Your changes are kept.")
            val tokyo = app.pkgText("Tokyo (UTC+9)")
            nav.await(input) { it.text == initial }
            awaitSave(false)
            val invalid = "61 9 * * *"
            nav.await(input).setText(invalid)
            nav.await(input) { it.text == invalid }
            awaitSave(true)
            fixture.additionalRules = listOf(rule(initial, "Asia/Tokyo"))
            select("Save")
            nav.await(tokyo)
            awaitSave(true)
            nav.await(input) { it.text == invalid }
            capture("rejected-cron.png", error)

            val edited = "*/7 * * * *"
            nav.await(input).setText(edited)
            nav.await(input) { it.text == edited && !device.hasObject(error) }
            awaitSave(true)
            capture("corrected-cron.png", tokyo)
            refresh(rule(edited, "Asia/Tokyo"))
            awaitSave(false)
            nav.await(input) { it.text == edited && !device.hasObject(error) }
            capture("confirmed-cron.png", tokyo)

            select("Cancel")
            select("Instructions")
            select("Edit instructions")
            val title = "Release readiness"
            val displayName = app.pkgSelector().clazz("android.widget.EditText")
            nav.await(displayName) { it.text == fixture.releaseTitle }.setText(title)
            awaitSave(true)
            fixture.disconnectInstructionSave = true
            select("Save")
            nav.await(error)
            awaitSave(true)
            capture("lost-response.png", error)

            scenario.moveToState(Lifecycle.State.CREATED)
            fixture.releaseTitle = title
            scenario.moveToState(Lifecycle.State.RESUMED)
            awaitSave(false)
            nav.await(displayName) { it.text == title && !device.hasObject(error) }
            capture("confirmed-title.png", app.pkgText(title))
        }
}
