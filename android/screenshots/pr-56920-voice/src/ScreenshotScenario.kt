package ai.okou.android.screenshots

import ai.okou.android.*
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatAttachmentService
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.DraftChatAttachment
import android.Manifest
import android.graphics.Point
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun recordAndDrag() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChats = app.chatService
        val oldComposer = app.composerService
        val oldJournal = app.journalStore
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val directory =
            Files.createTempDirectory(app.cacheDir.toPath(), "composer-drafts-").toFile()
        val journal = ComposerJournalStore(app, directory)
        val fixture = ComposerApiFixture()
        // The emulator is silent. Use deterministic service responses and a private storage
        // fixture.
        val originalResponse = fixture.chats.commandResponse
        fun json(text: String) =
            MockResponse().setHeader("Content-Type", "application/json").setBody(text)
        fixture.chats.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/voice-io/quota" -> json("""{"allowed":true,"count":0,"limit":null}""")
                "/api/voice-io/transcribe/segment" ->
                    json("""{"transcript":"summarize my notes","language":"en"}""")
                "/api/voice-io/polish/segments" -> json("""{"text":"Summarize my notes"}""")
                else -> originalResponse(request)
            }
        }
        app.chatService = fixture.service
        app.composerService =
            object : ChatComposerService by fixture.service {
                override val attachmentService: ChatAttachmentService =
                    object : ChatAttachmentService by fixture.service.attachmentService {
                        override suspend fun uploadChatAttachment(
                            file: File,
                            attachment: DraftChatAttachment,
                            progress: (Long) -> Unit,
                        ): ChatAttachmentReference {
                            check(attachment.voice && file.length() > 44)
                            progress(file.length())
                            return ChatAttachmentReference(
                                UUID.randomUUID().toString(),
                                attachment.filename,
                                attachment.contentType,
                                file.length(),
                                voice = true,
                            )
                        }
                    }
            }
        app.journalStore = journal
        auth.state.value = testAuthenticationState()
        val device = UiDevice.getInstance(instrumentation)
        val nav = ScreenshotNavigation(instrumentation)
        val automation = instrumentation.uiAutomation
        var scenario: ActivityScenario<MainActivity>? = null
        var composerJob: Job? = null
        var listJob: Job? = null
        val failures = mutableListOf<Throwable>()
        try {
            automation.grantRuntimePermission(app.packageName, Manifest.permission.RECORD_AUDIO)
            scenario = ActivityScenario.launch(MainActivity::class.java)
            fun label(id: Int) = By.text(app.getString(id))
            fun desc(id: Int) = By.desc(app.getString(id))
            fun mic() = nav.await(desc(R.string.voice_record)) { it.isEnabled }
            nav.await(chatListRegion(app))
            nav.await(label(R.string.composer_new)).click()
            val editText = By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true)
            nav.await(editText)
            mic()
            scenario.onActivity {
                val ready =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
                composerJob = ready.composer.viewModelScope.coroutineContext[Job]
                listJob = ready.chats.viewModelScope.coroutineContext[Job]
            }
            device.waitForIdle()
            ScreenshotCapture.capture("empty.png")
            val origin = mic().visibleCenter
            var started = SystemClock.uptimeMillis()
            fun inject(action: Int, point: Point) {
                val event =
                    MotionEvent.obtain(
                        started,
                        SystemClock.uptimeMillis(),
                        action,
                        point.x.toFloat(),
                        point.y.toFloat(),
                        0,
                    )
                try {
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    check(automation.injectInputEvent(event, true))
                } finally {
                    event.recycle()
                }
            }
            inject(MotionEvent.ACTION_DOWN, origin)
            try {
                nav.await(label(R.string.voice_release_draft))
                ScreenshotCapture.capture("hold.png")
                inject(MotionEvent.ACTION_MOVE, nav.await(label(R.string.voice_text)).visibleCenter)
                nav.await(label(R.string.voice_release_text))
                ScreenshotCapture.capture("text.png")
                inject(
                    MotionEvent.ACTION_MOVE,
                    nav.await(label(R.string.composer_send)).visibleCenter,
                )
                nav.await(label(R.string.voice_release_send))
                ScreenshotCapture.capture("send.png")
                inject(MotionEvent.ACTION_MOVE, origin)
                nav.await(label(R.string.voice_release_draft))
            } finally {
                inject(MotionEvent.ACTION_UP, origin)
            }
            nav.await(desc(R.string.voice_delete)) { it.isEnabled }
            nav.await(desc(R.string.composer_send)) { it.isEnabled }
            ScreenshotCapture.capture("draft.png")
            nav.await(desc(R.string.voice_delete)).click()
            mic().click()
            nav.await(desc(R.string.voice_stop))
            ScreenshotCapture.capture("tap.png")
            nav.await(desc(R.string.voice_stop)).click()
            nav.await(desc(R.string.voice_text)) { it.isEnabled }.click()
            nav.await(editText) { it.text == "Summarize my notes" }
            nav.await(desc(R.string.composer_send)) { it.isEnabled }
            check(!device.hasObject(desc(R.string.voice_record)))
            check(fixture.inputs.isEmpty())
            ScreenshotCapture.capture("typed.png")
            nav.await(editText).text = ""
            nav.await(editText).click()
            fun await(condition: () -> Boolean) {
                check(
                    device.wait(
                        object : Condition<UiDevice, Boolean> {
                            override fun apply(device: UiDevice) = condition()
                        },
                        10_000,
                    ),
                )
            }
            await {
                var visible = false
                checkNotNull(scenario).onActivity {
                    visible =
                        ViewCompat.getRootWindowInsets(it.window.decorView)
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                visible
            }
            device.waitForIdle()
            val elevated = mic().visibleCenter
            check(elevated.y < origin.y)
            started = SystemClock.uptimeMillis()
            inject(MotionEvent.ACTION_DOWN, elevated)
            var release = elevated
            try {
                nav.await(label(R.string.voice_release_draft))
                val bubble = nav.await(label(R.string.composer_send)).visibleCenter
                inject(MotionEvent.ACTION_MOVE, bubble)
                nav.await(label(R.string.voice_release_send))
                ScreenshotCapture.capture("keyboard.png")
                release = bubble
            } finally {
                inject(MotionEvent.ACTION_UP, release)
            }
            await { fixture.inputs.isNotEmpty() }
            val part =
                fixture.inputs.values
                    .single()
                    .getValue("userMessage")
                    .jsonObject
                    .getValue("parts")
                    .jsonArray
                    .single()
                    .jsonObject
            check(part.getValue("type").jsonPrimitive.content == "voice")
            check(part.getValue("clips").jsonArray.size == 1)
            nav.await(desc(R.string.voice_play))
            nav.await(desc(R.string.voice_record)) { it.isEnabled }
            check(!device.hasObject(desc(R.string.voice_delete)))
            ScreenshotCapture.capture("sent.png")
        } catch (error: Throwable) {
            failures += error
            try {
                androidx.test.services.storage
                    .TestStorage()
                    .openOutputFile("voice-layout.xml")
                    .use {
                        device.dumpWindowHierarchy(it)
                    }
                takeScreenshot().writeToTestStorage("native-voice-failure.png")
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    { scenario?.close() },
                    {
                        runBlocking {
                            withTimeout(10_000) {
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
