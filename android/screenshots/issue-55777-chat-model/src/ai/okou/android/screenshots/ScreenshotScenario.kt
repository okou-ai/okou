package ai.okou.android.screenshots

import ai.okou.android.*
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerJournalStore
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun chatModel() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChats = app.chatService
        val oldComposer = app.composerService
        val oldJournal = app.journalStore
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "model-").toFile()
        val journal = ComposerJournalStore(app, directory)
        val fixture = ComposerApiFixture()
        val models = DefaultModelApiFixture(fixture.chats)
        val releaseModels = CountDownLatch(1)
        val preferenceStarted = CountDownLatch(1)
        models.beforeCatalogReturn = {
            preferenceStarted.countDown()
            releaseModels.await()
        }
        val projectEvent =
            chatEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 23,
                    thread = CHAT_IN_PROJECT,
                    extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                    title = "Project chat",
                )
                .replace("\"selectedModel\":null", "\"selectedModel\":\"gpt-test\"")
                .replace("\"serviceTier\":null", "\"serviceTier\":\"priority\"")
        val listStarted = CountDownLatch(1)
        val releaseList = CountDownLatch(1)
        fixture.chats.events = { request ->
            val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0
            val rows = mutableListOf(17L to chatEventWire(), 23L to projectEvent)
            val created = fixture.created.singleOrNull()
            if (created != null && since < 30) {
                listStarted.countDown()
                releaseList.await()
                val event =
                    chatEventWire(
                            id = created.getValue("eventId").jsonPrimitive.content,
                            seq = 30,
                            thread = created.getValue("clientThreadId").jsonPrimitive.content,
                            title = "New conversation",
                        )
                        .replace("\"selectedModel\":null", "\"selectedModel\":\"claude-test\"")
                rows += 30L to event
            }
            rows.removeAll { it.first <= since }
            jsonResponse("""{"events":[${rows.joinToString(",") { it.second }}],"hasMore":false}""")
        }
        val device = UiDevice.getInstance(instrumentation)
        val nav = ScreenshotNavigation(instrumentation)
        val previousScale = device.executeShellCommand("settings get system font_scale").trim()
        val failures = mutableListOf<Throwable>()
        var scenario: ActivityScenario<MainActivity>? = null
        var composerJob: Job? = null
        var listJob: Job? = null
        fun text(label: String) = nav.await(By.pkg(app.packageName).text(label))
        fun editor() = nav.await(By.pkg(app.packageName).clazz("android.widget.EditText"))
        fun model() = nav.await(By.descContains("Model, GPT 5.6 Sol"))
        fun capture(name: String) {
            device.waitForIdle()
            ScreenshotCapture.capture(name)
        }
        try {
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.journalStore = journal
            auth.state.value = testAuthenticationState()
            scenario = ActivityScenario.launch(MainActivity::class.java)
            text("Personal chat")
            scenario.onActivity {
                val ready =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
                composerJob = ready.composer.viewModelScope.coroutineContext[Job]
                listJob = ready.chats.viewModelScope.coroutineContext[Job]
            }
            check(preferenceStarted.await(10, TimeUnit.SECONDS))
            val respond = fixture.chats.commandResponse
            fixture.chats.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/v2/models") {
                    releaseModels.await()
                    jsonResponse("""{"code":"BAD_REQUEST","message":"Unavailable"}""")
                        .setResponseCode(400)
                } else respond(request)
            }
            text("New chat").click()
            editor()
            val options = By.clickable(true).hasDescendant(By.desc("Chat options"))
            nav.await(options) { it.isEnabled }.click()
            text("Chat options")
            nav.await(By.textContains("Model")) { !it.text.orEmpty().contains("Okou") }
            check(!device.hasObject(By.text("Okou")))
            check(!device.hasObject(By.descContains("Model, Okou")))
            capture("pending.png")
            releaseModels.countDown()
            nav.await(By.textContains("gpt-test · Couldn’t load"))
            capture("failed.png")
            fixture.chats.commandResponse = respond
            device.pressBack()
            check(device.wait(Until.gone(By.text("Chat options")), 10000))
            nav.await(By.descContains("Model, gpt-test"))
            nav.await(options) { it.isEnabled }.click()
            text("Chat options")
            nav.await(By.textContains("GPT 5.6 Sol"))
            check(!device.hasObject(By.textContains("Couldn’t load")))
            device.pressBack()
            check(device.wait(Until.gone(By.text("Chat options")), 10000))
            model()
            capture("new.png")
            model().click()
            text("Claude Sonnet 5")
            capture("model.png")
            text("Claude Sonnet 5").click()
            nav.await(By.desc("Back")).click()
            check(device.wait(Until.gone(By.text("Claude Sonnet 5")), 10000))
            val claude = By.descContains("Model, Claude Sonnet 5")
            nav.await(claude)
            val prompt = "Summarize this project"
            editor().text = prompt
            nav.await(By.desc("Send")) { it.isEnabled }.click()
            check(listStarted.await(10, TimeUnit.SECONDS))
            check(fixture.created.single().getValue("model").jsonPrimitive.content == "claude-test")
            check(device.wait(Until.gone(claude), 10000))
            check(!device.hasObject(By.descContains("Model, ")))
            text(prompt)
            editor().text = "Next message"
            nav.await(By.clazz("android.widget.EditText")) { it.text == "Next message" }
            capture("accepted.png")
            releaseList.countDown()
            text("New conversation")
            nav.await(claude) { it.isEnabled }
            check(editor().text == "Next message")
            capture("confirmed.png")
            nav.await(By.desc("Back")).click()
            text("Personal chat")
            if (!device.hasObject(By.text("Project chat"))) text("Research").click()
            text("Project chat").click()
            editor()
            model()
            capture("project.png")
            device.executeShellCommand("wm size 320x800")
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("settings put system font_scale 2.0")
            check(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(device: UiDevice): Boolean {
                            val c = app.resources.configuration
                            return c.screenWidthDp <= 320 && c.fontScale >= 2f
                        }
                    },
                    10000,
                ),
            )
            editor()
            model()
            capture("narrow.png")
        } catch (error: Throwable) {
            failures += error
            try {
                takeScreenshot().writeToTestStorage("model-failure.png")
                val tree = ByteArrayOutputStream()
                device.dumpWindowHierarchy(tree)
                println(tree.toString().chunked(3000).joinToString("\n"))
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            releaseModels.countDown()
            releaseList.countDown()
            for (cleanup in
                listOf<() -> Unit>(
                    { scenario?.close() },
                    { device.executeShellCommand("wm size reset") },
                    { device.executeShellCommand("wm density reset") },
                    {
                        device.executeShellCommand(
                            if (previousScale == "null") "settings delete system font_scale"
                            else "settings put system font_scale $previousScale",
                        )
                    },
                    {
                        runBlocking {
                            withTimeout(10000) {
                                composerJob?.join()
                                listJob?.join()
                            }
                        }
                    },
                    { runBlocking { journal.close() } },
                    { fixture.close() },
                    { cache.restore() },
                    { app.restoreApiPreferences(preferences) },
                    {
                        app.chatService = oldChats
                        app.composerService = oldComposer
                        app.journalStore = oldJournal
                        auth.state.value = oldAuth
                    },
                    { check(directory.deleteRecursively()) },
                )) try {
                cleanup()
            } catch (error: Throwable) {
                failures += error
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
