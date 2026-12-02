package ai.okou.android.screenshots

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
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.testAuthenticationState
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.FileProvider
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
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    @Test
    fun savesAShortDraftFileWithoutCoveringItsTitleOrActions() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val authentication = app.authentication as TestAuthentication
        val oldAuth = authentication.state.value
        val oldChats = app.chatService
        val oldComposer = app.composerService
        val oldJournal = app.journalStore
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val journalDirectory = Files.createTempDirectory(app.cacheDir.toPath(), "save-preview-").toFile()
        val journal = ComposerJournalStore(app, journalDirectory)
        val files = app.cacheDir.resolve("chat-attachments").apply { mkdirs() }
        val fixture = ComposerApiFixture()
        val uploadStarted = CountDownLatch(1)
        val finishUpload = CountDownLatch(1)
        val respond = fixture.chats.commandResponse
        fixture.chats.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/uploads/prepare") {
                uploadStarted.countDown()
                check(finishUpload.await(20, TimeUnit.SECONDS))
                MockResponse().setResponseCode(400)
            } else respond(request)
        }

        fun text(value: String) = By.pkg(app.packageName).text(value)
        fun label(resource: Int) = text(app.getString(resource))
        fun find(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }
        fun waitFor(description: String, predicate: () -> Boolean) {
            check(device.wait(object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice) = predicate()
            }, 10_000)) { description }
        }
        fun displayOverride(setting: String) =
            device.executeShellCommand("wm $setting").lineSequence()
                .firstOrNull { it.startsWith("Override ") }
                ?.substringAfter(": ")?.trim()

        val savedSize = displayOverride("size")
        val savedDensity = displayOverride("density")
        val previousNight = device.executeShellCommand("cmd uimode night").substringAfter(':').trim()
        val name = "research-notes.pdf"
        val inputBytes = "%PDF-1.7\nDraft file used for save feedback.\n%%EOF\n"
        val input = File.createTempFile("draft-source", ".pdf", files).apply { writeText(inputBytes) }
        val destination = File.createTempFile("draft-saved", ".pdf", files)
        val authority = "${app.packageName}.chat-attachments"
        val inputUri = FileProvider.getUriForFile(app, authority, input, name)
        val destinationUri = FileProvider.getUriForFile(app, authority, destination)
        val filter = IntentFilter(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            addDataType("*/*")
        }
        val result = Instrumentation.ActivityResult(
            Activity.RESULT_OK,
            Intent().setData(destinationUri).addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
        )
        val picker = instrumentation.addMonitor(filter, result, true)
        var scenario: ActivityScenario<MainActivity>? = null
        var composerJob: Job? = null
        var chatJob: Job? = null
        val failures = mutableListOf<Throwable>()
        try {
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("wm size 412x892")
            device.executeShellCommand("cmd uimode night no")
            waitFor("Expected a 412 dp by 892 dp device") {
                device.displayWidth == 412 && device.displayHeight == 892 &&
                    app.resources.displayMetrics.densityDpi == 160
            }
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.journalStore = journal
            authentication.state.value = testAuthenticationState(user = "draft-save-${UUID.randomUUID()}")
            val launched = ActivityScenario.launch(MainActivity::class.java)
            scenario = launched
            device.awaitChatList(app)
            find(label(R.string.composer_new)).click()
            lateinit var session: SessionModel
            launched.onActivity { session = ViewModelProvider(it)[SessionModel::class.java] }
            val target = ComposerTarget()
            waitFor("Expected the composer journal to load") {
                session.uiState.value.ready?.composer?.uiState?.value?.journal != null
            }
            launched.onActivity {
                val ready = checkNotNull(session.uiState.value.ready)
                composerJob = ready.composer.viewModelScope.coroutineContext[Job]
                chatJob = ready.chats.viewModelScope.coroutineContext[Job]
                ready.composer.addAttachments(target.key, target.key, listOf(inputUri))
            }
            check(uploadStarted.await(10, TimeUnit.SECONDS))
            find(By.pkg(app.packageName).desc(name)).click()
            val title = find(text(name)).visibleBounds
            val close = find(label(R.string.updates_close)).visibleBounds
            val save = find(label(R.string.chat_attachment_save))
            val saveBounds = save.visibleBounds
            ScreenshotCapture.capture("draft-file-preview.png")

            save.click()
            val feedback = find(label(R.string.artifact_saved)).visibleBounds
            assertEquals(1, picker.hits)
            assertEquals(inputBytes, destination.readText())
            assertEquals(title, find(text(name)).visibleBounds)
            assertEquals(close, find(label(R.string.updates_close)).visibleBounds)
            assertEquals(saveBounds, find(label(R.string.chat_attachment_save)).visibleBounds)
            check(feedback.top >= close.bottom)
            ScreenshotCapture.capture("draft-file-saved.png")
        } catch (error: Throwable) {
            failures += error
            try {
                ScreenshotCapture.capture("failure.png")
                TestStorage().openOutputFile("failure-ui.xml").use(device::dumpWindowHierarchy)
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            finishUpload.countDown()
            for (cleanup in listOf<() -> Unit>(
                { instrumentation.removeMonitor(picker) },
                { scenario?.close() },
                { runBlocking { withTimeout(10_000) { composerJob?.join(); chatJob?.join() } } },
                { runBlocking { journal.close() } },
                { fixture.close() },
                { cache.restore() },
                { app.restoreApiPreferences(preferences) },
                { app.chatService = oldChats; app.composerService = oldComposer },
                { app.journalStore = oldJournal; authentication.state.value = oldAuth },
                { input.delete(); destination.delete(); journalDirectory.deleteRecursively() },
                { device.executeShellCommand("cmd uimode night $previousNight") },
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
