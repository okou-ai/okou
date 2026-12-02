package ai.okou.android.screenshots

import ai.okou.android.CHAT_DATE
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ComposerApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import android.content.res.Configuration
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

private const val ProjectName = "Product research"
private const val OriginalMessage = "Summarize this week’s customer interviews."
private const val NewerDraft = "Which interview should we follow up on first?"

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun keepsTheOriginalSubmissionAndOpensItsCanonicalChatWithTheNewerDraft() {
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
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "first-send-receipt").toFile()
        val journal = ComposerJournalStore(app, directory)
        val api = ComposerApiFixture()
        val allowCanonicalList = CountDownLatch(1)
        val allowCheck = CountDownLatch(1)
        val originalResponse = api.chats.commandResponse
        val attemptedWrites = CopyOnWriteArrayList<JsonObject>()
        val statusPaths = CopyOnWriteArrayList<String>()
        val deliveredId = UUID.randomUUID().toString()
        api.beforeListReturn = { containsNewChat ->
            if (containsNewChat) check(allowCanonicalList.await(35, TimeUnit.SECONDS))
        }
        api.chats.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            when {
                request.method == "POST" && path == "/api/chat/events" && !api.rejectSend -> {
                    val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                    attemptedWrites += body
                    if (attemptedWrites.size == 1)
                        checkNotNull(originalResponse(request))
                            .setResponseCode(503)
                            .setHeader("Retry-After", "0")
                    else
                        jsonResponse(
                                """{"error":{"code":"CONFLICT","message":"First input identity is invalid or expired"}}""",
                            )
                            .setResponseCode(409)
                }
                request.method == "GET" && path.contains("/inputs/") && path.endsWith("/status") -> {
                    statusPaths += path
                    if (statusPaths.size == 2) check(allowCheck.await(15, TimeUnit.SECONDS))
                    jsonResponse("""{"error":{"code":"NOT_FOUND","message":"Chat not found"}}""")
                        .setResponseCode(404)
                }
                path.endsWith("/event-rows") && allowCanonicalList.count == 0L && api.inputs.size == 1 -> {
                    val entry = api.inputs.entries.single()
                    val url = checkNotNull(request.requestUrl)
                    val threadId = entry.value.getValue("threadId").jsonPrimitive.content
                    if (path != "/api/chat-threads/$threadId/event-rows") {
                        originalResponse(request)
                    } else {
                        val since = url.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0
                        val payload = """{"userMessage":${entry.value.getValue("userMessage")}}"""
                        val rows = buildList {
                            if (since < 40)
                                add(historyEventWire(entry.key, 40, threadId, "input.prompt", payload, run = null))
                            if (since < 41)
                                add(historyEventWire(deliveredId, 41, threadId, "input.prompt", payload, revoke = entry.key))
                        }
                        jsonResponse(
                            """{"rows":[${rows.joinToString(",")}],"cursor":{"lastEventId":"$deliveredId","lastSeqId":41},"hasMore":false}""",
                        )
                    }
                }
                else -> originalResponse(request)
            }
        }
        app.chatService = api.service
        app.composerService = api.service
        app.journalStore = journal
        auth.state.value = testAuthenticationState(user = "first-send-receipt-${UUID.randomUUID()}")
        var scenario: ActivityScenario<MainActivity>? = null
        val jobs = mutableListOf<Job>()
        val failures = mutableListOf<Throwable>()

        fun displayOverride(setting: String) =
            device.executeShellCommand("wm $setting").lineSequence()
                .firstOrNull { it.startsWith("Override ") }
                ?.substringAfter(": ")?.trim()

        val savedSize = displayOverride("size")
        val savedDensity = displayOverride("density")
        val night = device.executeShellCommand("cmd uimode night").substringAfter(':').trim()

        fun waitFor(description: String, predicate: () -> Boolean) {
            assertTrue(description, device.wait(object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice) = predicate()
            }, 10_000))
        }
        fun screen(width: Int, height: Int) {
            device.executeShellCommand("wm size ${width}x$height")
            waitFor("Expected ${width}x$height at 160 dpi") {
                device.displayWidth == width && device.displayHeight == height &&
                    app.resources.displayMetrics.densityDpi == 160
            }
        }
        fun find(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }
        fun label(resource: Int) = By.pkg(app.packageName).text(app.getString(resource))
        fun text(value: String) = By.pkg(app.packageName).text(value)
        val send = By.pkg(app.packageName).desc(app.getString(R.string.composer_send))
        val sendTo = app.getString(R.string.composer_send_to)
        val notice = label(R.string.composer_unconfirmed)
        val checkDelivery = label(R.string.composer_check)
        fun destination(name: String, enabled: Boolean) =
            find(By.pkg(app.packageName).hasChild(By.desc("$sendTo $name")).enabled(enabled))
        fun editor() = find(By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true))
        fun imeVisible(): Boolean {
            var visible = false
            checkNotNull(scenario).onActivity {
                visible = ViewCompat.getRootWindowInsets(it.window.decorView)
                    ?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
            return visible
        }

        try {
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("cmd uimode night no")
            screen(412, 892)
            scenario = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            waitFor("Expected authorized workspace in light theme") {
                var ready = false
                checkNotNull(scenario).onActivity {
                    val session = ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready
                    val light = it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                        Configuration.UI_MODE_NIGHT_NO
                    if (session != null && light) {
                        jobs += checkNotNull(session.composer.viewModelScope.coroutineContext[Job])
                        jobs += checkNotNull(session.chats.viewModelScope.coroutineContext[Job])
                        ready = true
                    }
                }
                ready
            }

            find(label(R.string.composer_new)).click()
            val outside = destination(app.getString(R.string.chat_project_outside), enabled = true)
            assertEquals(48, outside.visibleBounds.height())
            outside.click()
            find(label(R.string.chat_project_create)).click()
            editor().text = ProjectName
            find(label(R.string.composer_use_project_name)).click()
            destination(ProjectName, enabled = true)
            editor().text = OriginalMessage

            api.rejectSend = true
            find(By.copy(send).enabled(true)).click()
            find(label(R.string.composer_first_send_rejected))
            assertEquals(OriginalMessage, editor().text)
            assertEquals(48, destination(ProjectName, enabled = true).visibleBounds.height())
            assertTrue(api.created.isEmpty())
            ScreenshotCapture.capture("first-send-rejected.png")

            api.rejectSend = false
            find(By.copy(send).enabled(true)).click()
            find(notice)
            assertEquals(2, attemptedWrites.size)
            assertEquals(attemptedWrites.first(), attemptedWrites.last())
            val created = api.created.single()
            val threadId = created.getValue("clientThreadId").jsonPrimitive.content
            val eventId = created.getValue("clientEventId").jsonPrimitive.content
            val projectId = created.getValue("projectId").jsonPrimitive.content
            val status = "/api/chat-threads/$threadId/inputs/$eventId/status"
            assertEquals(listOf(status), statusPaths.toList())
            assertEquals(48, destination(ProjectName, enabled = false).visibleBounds.height())
            find(By.copy(send).enabled(false))
            editor().click()
            editor().text = NewerDraft
            waitFor("The newer draft is editable with the IME open") {
                imeVisible() && editor().isFocused && editor().text == NewerDraft
            }
            assertTrue(!device.hasObject(label(R.string.composer_retry)))
            ScreenshotCapture.capture("receipt-unconfirmed.png")

            find(checkDelivery).click()
            find(label(R.string.composer_checking_delivery))
            waitFor("Check delivery reads the original input status") { statusPaths.size == 2 }
            assertEquals(listOf(status, status), statusPaths.toList())
            assertEquals(2, attemptedWrites.size)
            destination(ProjectName, enabled = false)
            assertEquals(NewerDraft, editor().text)
            ScreenshotCapture.capture("receipt-checking.png")
            allowCheck.countDown()
            find(notice)

            api.chats.projectEvents = { request ->
                val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0
                val event = if (since == 0L)
                    """{"id":"$projectId","seqId":1,"projectId":"$projectId","kind":"created","name":"$ProjectName","createdAt":"$CHAT_DATE"}"""
                else ""
                jsonResponse("""{"events":[$event],"hasMore":false}""")
            }
            allowCanonicalList.countDown()
            scenario.onActivity {
                val state = ViewModelProvider(it)[SessionModel::class.java].uiState.value
                val chats = checkNotNull(state.ready?.chats ?: (state.opening as? OpeningWorkspace.Authorized)?.chats)
                chats.refreshList()
                chats.refreshMetadata()
            }
            find(text("New conversation"))
            find(text(OriginalMessage))
            assertEquals(NewerDraft, editor().text)
            find(By.copy(send).enabled(true))
            assertTrue(device.wait(Until.gone(notice), 10_000))
            if (imeVisible()) {
                assertTrue(device.pressBack())
                waitFor("Keyboard dismissed for the paired list and chat view") { !imeVisible() }
            }
            screen(1024, 700)
            waitFor("The same Project and child appear in both panes") {
                device.findObjects(text(ProjectName)).size == 2 &&
                    device.findObjects(text("New conversation")).size == 2
            }
            assertEquals(1, device.findObjects(text(OriginalMessage)).size)
            assertEquals(NewerDraft, editor().text)
            assertEquals(setOf(eventId), api.inputs.keys)
            assertEquals(1, api.created.size)
            assertEquals(2, attemptedWrites.size)
            assertTrue(api.requests.none {
                it.method == "POST" && it.requestUrl?.encodedPath in setOf("/api/projects", "/api/chat-threads")
            })
            ScreenshotCapture.capture("late-receipt-confirmed.png")
        } catch (error: Throwable) {
            failures += error
            try {
                ScreenshotCapture.capture("failure.png")
                TestStorage().openOutputFile("failure-ui.xml").use { device.dumpWindowHierarchy(it) }
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            allowCheck.countDown()
            allowCanonicalList.countDown()
            for (cleanup in listOf<() -> Unit>(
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
