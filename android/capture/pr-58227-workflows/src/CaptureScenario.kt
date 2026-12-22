package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.ComposerApiFixture
import ai.okou.android.ScreenCapture
import ai.okou.android.WORKFLOW_RELEASE
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.jsonResponse
import ai.okou.android.pkgDesc
import ai.okou.android.pkgSelector
import ai.okou.android.pkgText
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.waitForStableInActiveWindow
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
            val sessionId = "a1234567-1111-4111-8111-111111111111"
            val release = CountDownLatch(1)
            fixture.chats.interceptCommandPath("/api/skill-import/sessions", "POST") {
                val until = Instant.now().plusSeconds(4).toString()
                jsonResponse(
                    """{"sessionId":"$sessionId","uploadUrl":"https://example.org/upload","token":"sample","expiresAt":"$until","limits":{"maxSkillsPerSession":5,"maxInstructionBytes":100,"maxFilesPerSkill":6,"maxFileBytes":100,"maxTotalFileBytes":500,"maxRequestBytes":1000}}""",
                )
            }
            fixture.chats.interceptCommandPath(
                "/api/skill-import/sessions/$sessionId/skills",
                "GET",
            ) {
                check(release.await(15, TimeUnit.SECONDS))
                jsonResponse(
                    """[{"id":"b3333333-3333-4333-8333-333333333333","name":"release-notes","displayName":"Release notes","description":null,"visibility":"private","ownerUserId":"user-a","createdAt":"2026-10-01T09:00:00Z","canManage":true,"canPublish":true,"official":null,"shadowedBy":null,"importSource":null}]""",
                )
            }
            fixture.useRepeatedHourRules()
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
            fun awaitSave(enabled: Boolean) {
                nav.await(app.pkgText("Save")) { label ->
                    val button =
                        generateSequence(label) { it.parent }.firstOrNull { it.isClickable }
                    button?.isEnabled == enabled
                }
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
            select("Codex")
            select("Copy instructions")
            try {
                nav.await(app.pkgSelector().textContains("Session expired"))
            } finally {
                release.countDown()
            }
            capture("import-expired.png", app.pkgText("Release notes"))
            select("Close")
            tap(row)
            capture("files.png", app.pkgText("Add file"))
            select("Edit instructions")
            val purpose = "Prepare the release notes."
            val steps = "Confirm the deployment window."
            nav.await(app.pkgText(fixture.releasePurpose)).setText(purpose)
            nav.await(app.pkgText(purpose))
            scenario.moveToState(Lifecycle.State.CREATED)
            fixture.instruction = steps
            scenario.moveToState(Lifecycle.State.RESUMED)
            nav.await(app.pkgText(steps))
            capture("instructions-refreshed.png", app.pkgText(purpose))
            select("Save")
            nav.await(app.pkgText("Add file"))
            check(fixture.releasePurpose == purpose && fixture.instruction == steps)
            tap(app.pkgDesc("Actions for docs/checks.md"))
            select("Delete")
            capture("delete-file.png", app.pkgText("Delete file"))
            select("Cancel")
            select("docs/checks.md")
            capture("attachment.png", app.pkgDesc("File content"))
            val notesPath = "docs/checks.md"
            val localText = "Check the release notes."
            nav.await(app.pkgText("Check the launch notes.")).setText(localText)
            nav.await(app.pkgText(localText))
            awaitSave(true)
            scenario.moveToState(Lifecycle.State.CREATED)
            fixture.releaseFiles = fixture.releaseFiles - notesPath
            scenario.moveToState(Lifecycle.State.RESUMED)
            nav.await(app.pkgDesc("Relative path"))
            awaitSave(true)
            scenario.moveToState(Lifecycle.State.CREATED)
            fixture.releaseFiles = fixture.releaseFiles + (notesPath to localText)
            scenario.moveToState(Lifecycle.State.RESUMED)
            awaitSave(false)
            capture("file-matched.png", app.pkgText(localText))
            nav.await(app.pkgText(notesPath)).setText("docs/copy.md")
            nav.await(app.pkgText("docs/copy.md"))
            awaitSave(true)
            capture("file-copy.png", app.pkgText("docs/copy.md"))
            nav.await(app.pkgText("docs/copy.md")).setText(notesPath)
            nav.await(app.pkgText(notesPath))
            awaitSave(false)
            select("Cancel")
            nav.await(app.pkgDesc("Actions for docs/checks.md"))
            // The detail is still private, but the newer directory already shows sharing.
            scenario.moveToState(Lifecycle.State.CREATED)
            val original = fixture.chats.commandResponse
            val roleRead = CountDownLatch(1)
            fixture.chats.interceptCommandPath("/api/workflows", "GET") {
                jsonResponse(
                    """[{"id":"$WORKFLOW_RELEASE","name":"release-review","displayName":"Release checklist","description":"$purpose","visibility":"public","ownerUserId":"user-a","createdAt":"2026-10-01T09:00:00Z","canManage":true,"canPublish":true,"official":null,"shadowedBy":null,"importSource":null}]""",
                )
            }
            fixture.chats.interceptCommandPath("/api/workflows/$WORKFLOW_RELEASE/access", "GET") {
                roleRead.countDown()
                jsonResponse(
                    """{"visibility":"organization","organizationRole":"editor","canEdit":true,"canManage":true}""",
                )
            }
            scenario.moveToState(Lifecycle.State.RESUMED)
            check(roleRead.await(15, TimeUnit.SECONDS))
            tap(app.pkgDesc("Actions for Release checklist"))
            select("Sharing")
            capture("sharing.png", app.pkgText("Workspace members can edit"))
            fixture.chats.commandResponse = original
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
            fun refreshInterval(seconds: Long) {
                scenario.moveToState(Lifecycle.State.CREATED)
                fixture.additionalRules =
                    listOf(
                        """{"id":"interval","ownerUserId":"user-a","enabled":false,"chatThreadId":null,"nextRunAt":null,"lastRunAt":null,"official":null,"kind":"schedule","schedule":{"type":"loop","intervalSeconds":$seconds},"scheduleSummary":"Interval"}""",
                    )
                scenario.moveToState(Lifecycle.State.RESUMED)
            }
            refreshInterval(3600)
            nav.await(app.pkgSelector().textContains("Interval · 3600 s"))
            select("Edit")
            val input = app.pkgSelector().clazz("android.widget.EditText")
            nav.await(input) { it.text == "1" }
            awaitSave(false)
            capture("interval-initial.png", app.pkgText("Hours"))
            nav.await(input).setText("60")
            select("Hours")
            select("Minutes")
            nav.await(input) { it.text == "60" }
            awaitSave(false)
            capture("interval-equal.png", app.pkgText("Minutes"))
            refreshInterval(7200)
            awaitSave(true)
            nav.await(input) { it.text == "60" }
            capture("interval-refreshed.png", app.pkgText("Minutes"))
            refreshInterval(3600)
            awaitSave(false)
            nav.await(input) { it.text == "60" }
            select("Cancel")
            fun refreshRule(rule: String) {
                scenario.moveToState(Lifecycle.State.CREATED)
                fixture.additionalRules = listOf(rule)
                scenario.moveToState(Lifecycle.State.RESUMED)
            }
            fun cron(expression: String) =
                """{"id":"daily","ownerUserId":"user-a","enabled":false,"chatThreadId":null,"nextRunAt":null,"lastRunAt":null,"official":null,"kind":"schedule","schedule":{"type":"cron","cronExpression":"$expression","timezone":"UTC"},"scheduleSummary":"Daily"}"""
            refreshRule(cron("0 9 * * *"))
            nav.await(app.pkgSelector().textContains("Daily at 09:00"))
            select("Edit")
            nav.await(app.pkgText("09:00"))
            select("Daily")
            select("Interval")
            nav.await(input) { it.text == "15" }.setText("37")
            nav.await(input) { it.text == "37" }
            select("Interval")
            select("Daily")
            awaitSave(false)
            refreshRule(cron("0 10 * * *"))
            nav.await(app.pkgText("10:00"))
            awaitSave(false)
            capture("daily-refreshed.png", app.pkgText("Daily"))
            select("Daily")
            select("Interval")
            nav.await(input) { it.text == "37" }
            awaitSave(true)
            capture("interval-restored.png", app.pkgText("Minutes"))
            select("Interval")
            select("Daily")
            nav.await(app.pkgText("10:00"))
            awaitSave(false)
            select("Daily")
            select("Custom cron")
            nav.await(input).setText("*/13 * * * *")
            nav.await(input) { it.text == "*/13 * * * *" }
            awaitSave(true)
            refreshRule(cron("*/13 * * * *"))
            awaitSave(false)
            refreshRule(cron("*/17 * * * *"))
            nav.await(input) { it.text == "*/17 * * * *" }
            awaitSave(false)
            capture("cron-refreshed.png", app.pkgText("*/17 * * * *"))
            select("Cancel")
            refreshRule(cron("00 09 * * *"))
            nav.await(app.pkgSelector().textContains("Daily at 09:00"))
            select("Edit")
            select("Daily")
            select("Interval")
            nav.await(input) { it.text == "15" }
            select("Interval")
            select("Custom cron")
            nav.await(input).setText("00 09 * * *")
            nav.await(input) { it.text == "00 09 * * *" }
            awaitSave(false)
            capture("cron-equivalent.png", app.pkgText("00 09 * * *"))
            refreshRule(
                """{"id":"daily","ownerUserId":"user-a","enabled":false,"chatThreadId":null,"nextRunAt":null,"lastRunAt":null,"official":null,"kind":"schedule","schedule":{"type":"loop","intervalSeconds":2460},"scheduleSummary":"Interval"}""",
            )
            awaitSave(true)
            nav.await(input) { it.text == "00 09 * * *" }
            select("Custom cron")
            select("Interval")
            nav.await(input) { it.text == "41" }
            awaitSave(false)
            capture("interval-confirmed.png", app.pkgText("Minutes"))
            select("Cancel")
            fun mail(match: String) =
                """{"id":"mail-refreshed","ownerUserId":"user-a","enabled":false,"chatThreadId":null,"nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"gmail-new-message","eventConfig":{"provider":"gmail","event":"new_message","match":$match},"schedule":null,"scheduleSummary":null}"""
            refreshRule(mail("""{"from":{"contains":"alpha"}}"""))
            nav.await(app.pkgSelector().textContains("Sender contains alpha"))
            select("Edit")
            nav.await(input) { it.text == "alpha" }.setText("beta")
            nav.await(input) { it.text == "beta" }
            awaitSave(true)
            refreshRule(
                mail("""{"from":{"contains":"alpha"},"body":{"doesNotContain":"internal"}}"""),
            )
            nav.await(input) { it.text == "internal" }
            nav.await(input) { it.text == "beta" }
            awaitSave(true)
            capture("gmail-refreshed.png", app.pkgText("internal"))
            nav.await(input) { it.text == "beta" }.setText("alpha")
            awaitSave(false)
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
