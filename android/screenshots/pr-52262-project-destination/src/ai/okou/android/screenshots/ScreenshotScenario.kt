package ai.okou.android.screenshots

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ComposerApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import android.content.res.Configuration
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

private const val NewProject = "Product research"
private const val Prompt = "Summarize this week’s interviews and list three open questions."
private const val LongName =
    "Research notes for the winter customer interviews and the international launch next spring"

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun projectDestinationUsesTheNativeComposerAndAtomicSend() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChat = app.chatService
        val oldComposer = app.composerService
        val oldJournal = app.journalStore
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val directory =
            Files.createTempDirectory(app.cacheDir.toPath(), "project-destination").toFile()
        val journal = ComposerJournalStore(app, directory)
        val api = ComposerApiFixture()
        val send = CountDownLatch(1)
        val second = UUID.randomUUID().toString()
        api.beforeSendReturn = { send.await() }
        api.beforeInputStatusReturn = { send.await() }
        api.beforeHistoryReturn = { threadId ->
            if (api.created.any { it.getValue("clientThreadId").jsonPrimitive.content == threadId })
                send.await()
        }
        val historyCatchUp = api.chats.historyCatchUp
        api.chats.historyCatchUp = {
            if (send.count != 0L) jsonResponse("""{"events":{},"notFoundThreads":[]}""")
            else historyCatchUp(it)
        }
        val reply = api.chats.commandResponse
        val deliveredId = UUID.randomUUID().toString()
        api.chats.commandResponse = response@{ request ->
            val (eventId, input) =
                api.inputs.entries.singleOrNull() ?: return@response reply(request)
            val threadId = input.getValue("threadId").jsonPrimitive.content
            val url = request.requestUrl
            if (send.count != 0L || url?.encodedPath != "/api/chat-threads/$threadId/event-rows")
                return@response reply(request)
            val since = url.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0
            val payload = """{"userMessage":${input.getValue("userMessage")}}"""
            val rows = buildList {
                if (since < 40)
                    add(
                        historyEventWire(
                            eventId,
                            40,
                            threadId,
                            "input.prompt",
                            payload,
                            run = null,
                        ),
                    )
                if (since < 41)
                    add(
                        historyEventWire(
                            deliveredId,
                            41,
                            threadId,
                            "input.prompt",
                            payload,
                            revoke = eventId,
                        ),
                    )
            }
            jsonResponse(
                """{"rows":[${rows.joinToString(",")}],"cursor":{"lastEventId":"$deliveredId","lastSeqId":41},"hasMore":false}""",
            )
        }
        api.chats.projects = {
            jsonResponse(
                """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"},{"id":"$second","name":"$LongName","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":null,"latestSeqId":0}""",
            )
        }
        api.chats.projectEvents = { request ->
            val named =
                api.created.mapNotNull { row ->
                    val target = row["destination"]?.jsonObject
                    target?.takeIf { it["kind"]?.jsonPrimitive?.content == "new_project" }
                }
            val cursor = request.requestUrl?.queryParameter("sinceSeqId")?.toIntOrNull() ?: 0
            val events = named.mapIndexedNotNull { index, target ->
                val seq = index + 1
                if (seq <= cursor) return@mapIndexedNotNull null
                JsonObject(
                    mapOf(
                        "id" to target.getValue("projectId"),
                        "seqId" to JsonPrimitive(seq),
                        "projectId" to target.getValue("projectId"),
                        "kind" to JsonPrimitive("created"),
                        "name" to target.getValue("name"),
                        "createdAt" to JsonPrimitive(CHAT_DATE),
                    ),
                )
            }
            jsonResponse("""{"events":${events},"hasMore":false}""")
        }
        app.chatService = api.service
        app.composerService = api.service
        app.journalStore = journal
        auth.state.value =
            testAuthenticationState(user = "project-destination-${UUID.randomUUID()}")
        var scenario: ActivityScenario<MainActivity>? = null
        val jobs = mutableListOf<Job>()
        val failures = mutableListOf<Throwable>()
        fun displayOverride(setting: String): String? =
            device
                .executeShellCommand("wm $setting")
                .lineSequence()
                .firstOrNull { it.startsWith("Override ") }
                ?.substringAfter(": ")
                ?.trim()

        val savedSize = displayOverride("size")
        val savedDensity = displayOverride("density")
        val night = device.executeShellCommand("cmd uimode night").substringAfter(':').trim()

        fun find(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }
        fun text(value: String) = find(By.pkg(app.packageName).text(value))
        val outside = app.getString(R.string.chat_project_outside)
        val sendTo = app.getString(R.string.composer_send_to)
        fun destinationButton(name: String, enabled: Boolean = true) =
            find(By.pkg(app.packageName).hasChild(By.desc("$sendTo $name")).enabled(enabled))
        fun editor() = find(By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true))
        fun choose(name: String) {
            destinationButton(name).click()
            text(app.getString(R.string.chat_project_create))
        }
        fun waitFor(description: String, predicate: () -> Boolean) {
            assertTrue(
                description,
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(device: UiDevice) = predicate()
                    },
                    10_000,
                ),
            )
        }
        fun mode(dark: Boolean) {
            device.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}")
            waitFor("Expected dark theme $dark") {
                var actual = false
                checkNotNull(scenario).onActivity {
                    actual =
                        it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                            Configuration.UI_MODE_NIGHT_YES
                }
                actual == dark
            }
        }
        fun focusedIme(visible: Boolean) {
            waitFor("Expected IME visibility $visible") {
                var current = false
                checkNotNull(scenario).onActivity {
                    current =
                        ViewCompat.getRootWindowInsets(it.window.decorView)
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                current == visible
            }
        }
        fun findInput(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.packageName == app.packageName && node.className == "android.widget.EditText")
                return node
            for (index in 0 until node.childCount) {
                val match = node.getChild(index)?.let(::findInput)
                if (match != null) return match
            }
            return null
        }
        fun inputLabels(node: AccessibilityNodeInfo): List<String> = buildList {
            node.contentDescription?.toString()?.let(::add)
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let { addAll(inputLabels(it)) }
            }
        }
        fun destination(name: String?) {
            val label = app.getString(R.string.composer_message)
            val expected =
                name?.let {
                    app.getString(R.string.composer_project_destination, label, it)
                } ?: label
            var observed = emptyList<String>()
            try {
                waitFor("Expected editor description $expected") {
                    val input = instrumentation.uiAutomation.rootInActiveWindow?.let(::findInput)
                    observed = input?.let(::inputLabels).orEmpty()
                    expected in observed
                }
            } catch (error: AssertionError) {
                throw AssertionError(
                    "Expected editor description $expected, observed $observed",
                    error,
                )
            }
        }
        fun openProject(name: String) {
            text(name).longClick()
            text(app.getString(R.string.composer_new_project)).click()
            destination(name)
        }
        fun goBackToList() {
            find(By.pkg(app.packageName).desc(app.getString(R.string.back))).click()
            device.awaitChatList(app)
        }
        fun workspaceDraft() {
            text(app.getString(R.string.composer_new)).click()
            destination(app.getString(R.string.chat_project_outside))
        }
        fun send() {
            find(By.pkg(app.packageName).desc(app.getString(R.string.composer_send)).enabled(true))
                .click()
        }
        fun screen(width: Int, height: Int) {
            device.executeShellCommand("wm size ${width}x$height")
            waitFor("Emulator matches ${width}x$height at 160 dpi") {
                device.displayWidth == width &&
                    device.displayHeight == height &&
                    app.resources.displayMetrics.densityDpi == 160
            }
        }

        try {
            device.executeShellCommand("wm density 160")
            screen(412, 892)
            scenario = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            scenario.onActivity {
                val session =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
                jobs += checkNotNull(session.composer.viewModelScope.coroutineContext[Job])
                jobs += checkNotNull(session.chats.viewModelScope.coroutineContext[Job])
            }
            mode(dark = false)
            workspaceDraft()
            val targetLabel = destinationButton(outside)
            assertTrue(
                "The destination is an actionable 48 dp row at 160 dpi",
                targetLabel.isClickable && targetLabel.visibleBounds.height() >= 48,
            )
            ScreenshotCapture.capture("workspace-outside-light.png")

            goBackToList()
            mode(dark = true)
            screen(340, 820)
            openProject(LongName)
            ScreenshotCapture.capture("project-preselected-narrow-dark.png")
            goBackToList()
            openProject("Research")
            choose("Research")
            assertTrue(device.pressBack())
            destination("Research")
            choose("Research")
            ScreenshotCapture.capture("destination-chooser.png")
            text(app.getString(R.string.chat_project_outside)).click()
            destination(app.getString(R.string.chat_project_outside))

            editor().click()
            editor().text = Prompt
            focusedIme(true)
            choose(outside)
            text("Research").click()
            destination("Research")
            focusedIme(true)
            assertTrue(editor().isFocused)
            assertEquals(Prompt, editor().text)
            ScreenshotCapture.capture("switched-draft.png")

            choose("Research")
            text(app.getString(R.string.chat_project_create)).click()
            editor().text = NewProject
            text(app.getString(R.string.composer_use_project_name))
            focusedIme(true)
            ScreenshotCapture.capture("project-name-keyboard.png")
            text(app.getString(R.string.composer_use_project_name)).click()
            destination(NewProject)
            focusedIme(true)
            assertEquals(Prompt, editor().text)
            val welcomeDetail = text(app.getString(R.string.conversation_welcome_detail))
            assertTrue(
                "The destination leaves room for the welcome content with the IME open",
                welcomeDetail.visibleBounds.bottom <=
                    destinationButton(NewProject).visibleBounds.top,
            )
            ScreenshotCapture.capture("named-draft-keyboard.png")
            assertTrue(api.created.isEmpty())

            api.rejectSend = true
            api.beforeSendReturn = {}
            send()
            text(app.getString(R.string.composer_first_send_rejected))
            assertEquals(Prompt, editor().text)
            destination(NewProject)
            assertTrue(api.created.isEmpty())
            ScreenshotCapture.capture("first-send-rejected.png")

            api.rejectSend = false
            api.beforeSendReturn = { send.await() }
            send()
            waitFor("The atomic first input reached the fixture") { api.inputs.size == 1 }
            destination(NewProject)
            val pendingLabel = destinationButton(NewProject, enabled = false)
            assertTrue(!pendingLabel.isEnabled)
            text(Prompt)
            ScreenshotCapture.capture("first-send-pending.png")

            api.inputDisposition = "consumed"
            send.countDown()
            text("New conversation")
            destination(null)
            text(NewProject)
            screen(1024, 700)
            waitFor("Project appears with its chat in the list and toolbar") {
                device.findObjects(By.pkg(app.packageName).text(NewProject)).size >= 2 &&
                    device.findObjects(By.pkg(app.packageName).text("New conversation")).size >= 2
            }
            text(Prompt)
            assertTrue(
                api.requests.none {
                    it.method == "POST" &&
                        it.requestUrl?.encodedPath in setOf("/api/projects", "/api/chat-threads")
                },
            )
            assertEquals(1, api.created.size)
            ScreenshotCapture.capture("first-send-confirmed.png")
        } catch (error: Throwable) {
            failures += error
            try {
                ScreenshotCapture.capture("failure.png")
                TestStorage().openOutputFile("failure-ui.xml").use {
                    device.dumpWindowHierarchy(it)
                }
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            send.countDown()
            for (cleanup in
                listOf<() -> Unit>(
                    { scenario?.close() },
                    { runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } } },
                    { runBlocking { journal.close() } },
                    { api.close() },
                    { cache.restore() },
                    { app.restoreApiPreferences(preferences) },
                    {
                        app.chatService = oldChat
                        app.composerService = oldComposer
                        app.journalStore = oldJournal
                        auth.state.value = oldAuth
                    },
                    { check(directory.deleteRecursively()) },
                    { device.executeShellCommand("cmd uimode night $night") },
                    { device.executeShellCommand("wm density ${savedDensity ?: "reset"}") },
                    { device.executeShellCommand("wm size ${savedSize ?: "reset"}") },
                )) {
                try {
                    cleanup()
                } catch (error: Throwable) {
                    failures += error
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
