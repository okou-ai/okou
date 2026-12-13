package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.testAuthenticationState
import android.app.UiModeManager
import android.content.res.Configuration
import android.view.View
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)
    private val report =
        "# Launch checklist\n\nReview the [release notes](https://example.org) with the team.\n\n" +
            "| Task | Owner | Status |\n| --- | --- | --- |\n| Check links | Mei | Ready |\n| Review copy | Lee | Open |\n\n" +
            "~~~kotlin\nval published = false\nval version = 42\n~~~"

    @Test fun light() = report("document-light", false)

    @Test fun dark() = report("document-dark", true)

    private fun report(name: String, dark: Boolean) =
        withDocument(name, report, dark) {
            text("Check links")
            navigation.await(By.pkg(app.packageName).desc("Copy code"))
            navigation.await(By.pkg(app.packageName).desc("Copy table"))
            ScreenshotCapture.capture("$name.png")
        }

    @Test
    fun chatReturn() {
        val markdown =
            "# Launch overview\n\n[Review the release checklist](/artifacts/checklist1.md)\n\n" +
                "[Discuss the launch](/chats/$CHAT_PERSONAL)"
        withDocument(
            "chat-return",
            markdown,
            dark = false,
            checklist = "# Tasks\n\n[Read the launch overview](/artifacts/artifacts2.md)",
        ) {
            fun follow(label: String) {
                val bounds =
                    navigation.await(By.pkg(app.packageName).textContains(label)).visibleBounds
                val inset = (24 * app.resources.displayMetrics.density).toInt()
                check(bounds.width() > inset)
                check(device.click(bounds.left + inset, bounds.centerY()))
            }
            fun back() =
                action(
                    By.pkg(app.packageName).desc(app.getString(R.string.artifact_return_preview)),
                )
            text("Launch overview")
            follow("Review the release checklist")
            text("Tasks")
            follow("Read the launch overview")
            text("Launch overview")
            back()
            ScreenshotCapture.capture("linked-before.png")
            follow("Discuss the launch")
            action(By.pkg(app.packageName).desc(app.getString(R.string.chat_actions)))
            back().click()
            text("Launch overview")
            back()
            ScreenshotCapture.capture("linked-return.png")
            back().click()
            text("Tasks")
            back()
            ScreenshotCapture.capture("linked-middle.png")
            back().click()
            text("Launch overview")
            action(By.pkg(app.packageName).desc("Back to artifacts"))
            ScreenshotCapture.capture("linked-start.png")
        }
    }

    @Test
    fun diagram() {
        withDocument(
            "diagram",
            "# Editorial process\n\n~~~mermaid\nflowchart LR\nA[Draft] --> B[Review]\nB --> C[Publish]\n~~~",
            dark = false,
        ) {
            text("Show source")
            ScreenshotCapture.capture("diagram.png")
            action(By.pkg(app.packageName).text("Show source")).click()
            action(By.pkg(app.packageName).text("Hide source"))
            action(By.pkg(app.packageName).desc("Mermaid diagram")).click()
            action(By.pkg(app.packageName).desc("Back"))
            action(By.pkg(app.packageName).desc("Image actions"))
            navigation.await(By.pkg(app.packageName).desc("Mermaid diagram")) {
                !it.visibleBounds.isEmpty
            }
            ScreenshotCapture.capture("diagram-viewer.png")
            action(By.pkg(app.packageName).desc("Back")).click()
            action(By.pkg(app.packageName).text("Hide source"))
            navigation.await(By.pkg(app.packageName).desc("Mermaid diagram")) {
                !it.visibleBounds.isEmpty
            }
            ScreenshotCapture.capture("diagram-return.png")
        }
    }

    @Test
    fun paging() {
        val code = (1..16).joinToString("\n") { "val task$it = Task(id = $it)" }
        val document =
            "# Release review\n\n" +
                "| Task | Owner |\n| --- | --- |\n| Draft | Mei |\n| Check | Sam |\n| Publish | Lee |\n\n" +
                "~~~kotlin\n$code\n~~~\n\nAll tasks are ready for review."
        withDocument("paging", document, dark = false) {
            val heading = text("Release review")
            val column = generateSequence(heading) { it.parent }.first { it.isScrollable }
            val bounds = column.visibleBounds
            column.scroll(Direction.DOWN, 1f)
            val last = By.pkg(app.packageName).text("All tasks are ready for review.")
            val before = navigation.await(last).visibleBounds
            text("View full code")
            ScreenshotCapture.capture("paging-before.png")
            val left = bounds.left + bounds.width() / 5
            val right = bounds.right - bounds.width() / 5
            check(device.swipe(left, before.centerY(), right, before.centerY(), 22))
            val checklist = text("Check the release notes").visibleCenter
            check(device.swipe(right, checklist.y, left, checklist.y, 22))
            text("View full code")
            navigation.await(last) { it.visibleBounds == before }
            ScreenshotCapture.capture("paging-return.png")
        }
    }

    @Test
    fun reload() {
        val time = "<time datetime=\"2026-02-02T18:30:00Z\">then</time>"
        val document =
            "# Release schedule\n\n" +
                "Review the timeline and confirm that every change has an owner before launch.\n\n" +
                "~~~mermaid\nflowchart LR\nA[Draft] --> B[Review]\nB --> C[Publish]\n~~~\n\n" +
                "Draft at $time and review at $time. Last update at $time.\n\n" +
                "Release ready."
        withDocument("reload", document, dark = false) {
            action(By.pkg(app.packageName).text("Show source")).click()
            text("Hide source")
            val title = text("Release schedule")
            val column = generateSequence(title) { it.parent }.firstOrNull { it.isScrollable }
            column?.scroll(Direction.DOWN, 1f)
            val last = By.pkg(app.packageName).text("Release ready.")
            val before = navigation.await(last).visibleBounds
            val times = By.pkg(app.packageName).textContains("2026")
            navigation.await(times) { it.text?.contains("Draft at") == true }
            text("Hide source")
            ScreenshotCapture.capture("reload-before.png")
            val left = device.displayWidth / 5
            val right = device.displayWidth - left
            check(device.swipe(right, before.centerY(), left, before.centerY(), 22))
            val site = text("Product launch site").visibleCenter
            check(device.swipe(right, site.y, left, site.y, 22))
            val slides = text("Launch presentation").visibleCenter
            check(device.swipe(left, slides.y, right, slides.y, 22))
            val returning = text("Product launch site").visibleCenter
            check(device.swipe(left, returning.y, right, returning.y, 22))
            text("Hide source")
            navigation.await(times) { it.text?.contains("Draft at") == true }
            navigation.await(last) { it.visibleBounds == before }
            ScreenshotCapture.capture("reload-return.png")
        }
    }

    @Test
    fun wide() {
        val code = (1..16).joinToString("\n") { "val task$it = Task(id = $it)" }
        withDocument("wide", "~~~kotlin\n$code\n~~~", dark = false, wide = true) {
            action(By.pkg(app.packageName).text("View full code")).click()
            text("Full code")
            val expand = By.pkg(app.packageName).desc("Expand code viewer")
            action(expand)
            ScreenshotCapture.capture("code-wide.png")
            action(expand).click()
            val collapse = By.pkg(app.packageName).desc("Collapse code viewer")
            action(collapse)
            ScreenshotCapture.capture("code-expanded.png")
            action(collapse).click()
            action(expand)
        }
    }

    @Test
    fun narrow() {
        withDocument(
            "narrow",
            "| ID | Task | Owner |\n|---|---|---|\n|1|Review|Sam|\n|2|Ship|Mei|",
            dark = true,
            narrow = true,
        ) {
            text("ID")
            navigation.await(By.pkg(app.packageName).desc("Copy table"))
            ScreenshotCapture.capture("document-320dp-200pct.png")
        }
    }

    @Test
    fun rtl() {
        withDocument(
            "rtl",
            "# خطة العمل\n\n| المهمة | الحالة |\n|---|---|\n|مراجعة|جاهز|\n|تسليم|اليوم|\n\n~~~kotlin\nval done = true\n~~~",
            dark = false,
            rtl = true,
        ) {
            val task = text("المهمة")
            val state = text("الحالة")
            check(task.visibleCenter.x > state.visibleCenter.x)
            navigation.await(By.pkg(app.packageName).desc("Copy code"))
            ScreenshotCapture.capture("document-rtl.png")
        }
    }

    // Compose may expose the label on a child of the actionable touch target.
    private fun action(selector: BySelector): UiObject2 {
        val minSize = (48 * app.resources.displayMetrics.density).toInt()
        fun control(label: UiObject2) =
            generateSequence(label) { it.parent }.firstOrNull { it.isClickable }

        val label =
            navigation.await(selector) {
                val item = control(it)
                item != null && item.isEnabled && item.visibleBounds.height() >= minSize
            }
        return checkNotNull(control(label))
    }

    private fun withDocument(
        name: String,
        markdown: String,
        dark: Boolean,
        narrow: Boolean = false,
        wide: Boolean = false,
        rtl: Boolean = false,
        checklist: String? = null,
        exercise: () -> Unit,
    ) {
        val authentication = app.authentication as TestAuthentication
        val originalAuth = authentication.state.value
        val originalChats = app.chatService
        val originalComposer = app.composerService
        val originalConnectors = app.connectorService
        val originalPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)

        val fixture = ChatListApiFixture()
        val artifacts = ArtifactApiFixture(fixture).apply { install() }
        val base = fixture.commandResponse
        fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/artifact-bytes/summary")
                MockResponse().setBody(markdown)
            else if (
                checklist != null && request.requestUrl?.encodedPath == "/artifact-bytes/checklist"
            )
                MockResponse().setBody(checklist)
            else base(request)
        }
        var jobs = emptyList<Job>()
        val uiMode = checkNotNull(app.getSystemService(UiModeManager::class.java))
        val nightMode = uiMode.nightMode
        val size = displayOverride("size")
        val density = displayOverride("density")
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        try {
            instrumentation.uiAutomation.adoptShellPermissionIdentity(
                "android.permission.MODIFY_DAY_NIGHT_MODE",
            )

            if (wide || narrow) {
                device.executeShellCommand(if (wide) "wm size 1060x1120" else "wm size 320x900")
                device.executeShellCommand("wm density 160")
            }
            val requestedFontScale = if (narrow) 2f else 1f
            device.executeShellCommand("settings put system font_scale $requestedFontScale")
            uiMode.nightMode =
                if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.connectorService = fixture.service.connectors
            authentication.state.value = testAuthenticationState()
            activity = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            activity.onActivity {
                val configuration = it.resources.configuration
                val expected =
                    if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                assertEquals(expected, configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
                assertEquals(requestedFontScale, configuration.fontScale, 0f)
                if (narrow) assertEquals(320, configuration.screenWidthDp)
                val ready =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
                jobs =
                    listOfNotNull(
                        ready.chats.viewModelScope.coroutineContext[Job],
                        ready.artifacts.viewModelScope.coroutineContext[Job],
                        ready.chatArtifacts.viewModelScope.coroutineContext[Job],
                    )
            }
            action(By.pkg(app.packageName).desc(app.getString(R.string.chat_search_workspace)))
                .click()
            action(By.pkg(app.packageName).text(app.getString(R.string.chat_search_artifacts)))
                .click()
            action(By.pkg(app.packageName).text(artifacts.summary.title)).click()
            if (rtl) {
                text("المهمة")
                activity.onActivity {
                    it.findViewById<View>(android.R.id.content).layoutDirection =
                        View.LAYOUT_DIRECTION_RTL
                }
                instrumentation.waitForIdleSync()
            }
            exercise()
        } catch (failure: Throwable) {
            failures += failure
            runCatching { takeScreenshot().writeToTestStorage("$name-failure") }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
            runCatching {
                    TestStorage().openOutputFile("$name-hierarchy.xml").use {
                        device.dumpWindowHierarchy(it)
                    }
                }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
        } finally {
            listOf<() -> Unit>(
                    { activity?.close() },
                    { runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } } },
                    { fixture.close() },
                    cache::restore,
                    { app.restoreApiPreferences(originalPreferences) },
                    { app.chatService = originalChats },
                    { app.composerService = originalComposer },
                    { app.connectorService = originalConnectors },
                    { authentication.state.value = originalAuth },
                    { uiMode.nightMode = nightMode },
                    { device.executeShellCommand("wm size " + (size ?: "reset")) },
                    { device.executeShellCommand("wm density " + (density ?: "reset")) },
                    {
                        val command =
                            if (font.toFloatOrNull() == null) "settings delete system font_scale"
                            else "settings put system font_scale $font"
                        device.executeShellCommand(command)
                    },
                    { instrumentation.uiAutomation.dropShellPermissionIdentity() },
                )
                .forEach { restore -> runCatching(restore).exceptionOrNull()?.let(failures::add) }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun text(value: String) = navigation.await(By.pkg(app.packageName).text(value))

    private fun displayOverride(key: String): String? =
        device
            .executeShellCommand("wm $key")
            .lineSequence()
            .firstOrNull { it.startsWith("Override $key:") }
            ?.substringAfter(':')
            ?.trim()
}
