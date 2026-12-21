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
            fixture.releaseFiles =
                mapOf(
                    "docs/checks.md" to "Check the launch notes.",
                    "templates/summary.txt" to "Summary",
                )
            fixture.useRepeatedHourRules()
            fixture.gmailConnected.set(true)
            auth.state.value = testAuthenticationState()
            launchMainAndTrackReadyJobs()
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
            capture("directory.png", row)
            select("Import skills")
            capture("import.png", app.pkgText("Copy instructions"))
            select("Close")
            tap(row)
            capture("files.png", app.pkgText("Add file"))
            tap(app.pkgDesc("Actions for docs/checks.md"))
            select("Delete")
            capture("delete-file.png", app.pkgText("Delete file"))
            select("Cancel")
            select("docs/checks.md")
            capture("attachment.png", app.pkgDesc("File content"))
            select("Cancel")
            tap(app.pkgDesc("Actions for Release checklist"))
            select("Sharing")
            capture("sharing.png", app.pkgText("Workspace members can edit"))
            select("Cancel")
            tap(app.pkgDesc("Actions for Release checklist"))
            select("Delete workflow")
            capture("delete-workflow.png", app.pkgText("Delete"))
            select("Cancel")
            select("Automations")
            capture("rules.png", app.pkgSelector().textContains("London (UTC+0)"))
            tap(app.pkgSelector().descContains("London (UTC+1)"))
            select("Delete automation")
            capture("delete-automation.png", app.pkgText("Delete"))
            select("Cancel")
            select("Add automation")
            select("Weekdays")
            capture("frequency.png", app.pkgText("Interval"))
            select("Interval")
            capture("interval.png", app.pkgText("Minutes"))
            select("Interval")
            select("Once")
            capture("once.png", app.pkgDesc("Date"))
            select("Event")
            select("Google Calendar · Event created")
            select("Gmail · Message received")
            capture("gmail.png", app.pkgText("Choose a filter"))
            select("Choose a filter")
            capture("filters.png", app.pkgText("Sender contains …"))
        }
}
