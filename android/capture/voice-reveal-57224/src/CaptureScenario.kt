package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatAttachmentService
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.VoiceService
import android.Manifest
import android.graphics.Point
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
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
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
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
        app.chatService = fixture.service
        app.composerService =
            object : ChatComposerService by fixture.service {
                override val voiceService: VoiceService =
                    object : VoiceService by fixture.service.voiceService {
                        override suspend fun dictate(
                            wav: ByteArray,
                            text: String,
                            start: Int,
                            end: Int,
                        ): String {
                            check(wav.size > 44)
                            return "Summarize my notes"
                        }
                    }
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
        val nav = CaptureNavigation(instrumentation)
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
            fun mic() = nav.await(desc(R.string.voice_record).clickable(true)) { it.isEnabled }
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
            fun imeVisible(): Boolean {
                var visible = false
                checkNotNull(scenario).onActivity {
                    visible =
                        ViewCompat.getRootWindowInsets(it.window.decorView)
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                return visible
            }
            fun openKeyboard() {
                if (!imeVisible()) nav.await(editText).click()
                await { imeVisible() }
                device.waitForIdle()
            }
            fun send() = nav.await(desc(R.string.composer_send).clickable(true)) { it.isEnabled }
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
            val animator = Settings.Global.ANIMATOR_DURATION_SCALE
            val originalScale = Settings.Global.getFloat(app.contentResolver, animator, 1f)
            fun setScale(scale: Float) {
                device.executeShellCommand("settings put global $animator $scale")
                await { Settings.Global.getFloat(app.contentResolver, animator, -1f) == scale }
            }
            fun hold(action: Int?, keyboard: Boolean = true) {
                val origin = mic().visibleCenter
                check(imeVisible() == keyboard)
                started = SystemClock.uptimeMillis()
                var release = origin
                inject(MotionEvent.ACTION_DOWN, origin)
                try {
                    nav.await(label(R.string.voice_release_draft))
                    await { !imeVisible() }
                    val text = nav.await(label(R.string.voice_text)).visibleCenter
                    val send = nav.await(label(R.string.composer_send)).visibleCenter
                    nav.await(label(R.string.voice_recording))
                    val left = origin.x < device.displayWidth / 2
                    check((text.x > origin.x) == left && (send.x > origin.x) == left)
                    check(kotlin.math.abs(text.x - origin.x) < device.displayWidth / 2) {
                        "Targets moved away from the pressed mic. Mic $origin, Text $text, Send $send"
                    }
                    check(send.y < origin.y)
                    check((text.y > origin.y) == keyboard)
                    // Leave room for the 400 ms reveal at the emulator's slow animator scale.
                    val holdMillis = if (action == null) 6500L else 1800L
                    await { SystemClock.uptimeMillis() - started >= holdMillis }
                    check(text == nav.await(label(R.string.voice_text)).visibleCenter)
                    check(send == nav.await(label(R.string.composer_send)).visibleCenter)
                    if (action != null) {
                        val target = if (action == R.string.voice_release_text) text else send
                        inject(MotionEvent.ACTION_MOVE, target)
                        nav.await(label(action))
                        release = target
                    }
                } finally {
                    inject(MotionEvent.ACTION_UP, release)
                }
            }
            openKeyboard()
            device.pressKeyCode(KeyEvent.KEYCODE_BACK)
            await { !imeVisible() }
            device.waitForIdle()
            try {
                // The software renderer can skip the entire transition at normal speed.
                setScale(10f)
                ScreenCapture.recordVideo("closed.mp4") {
                    hold(null, keyboard = false)
                    nav.await(desc(R.string.voice_delete)) { it.isEnabled }
                    send()
                    check(!imeVisible())
                    check(fixture.inputs.isEmpty())
                }
                nav.await(desc(R.string.voice_delete)).click()
                mic()
                openKeyboard()
                ScreenCapture.recordVideo("draft.mp4") {
                    hold(null)
                    nav.await(desc(R.string.voice_delete)) { it.isEnabled }
                    send()
                    check(!imeVisible())
                    check(fixture.inputs.isEmpty())
                }
                nav.await(desc(R.string.voice_delete)).click()
                mic()
                openKeyboard()
                ScreenCapture.recordVideo("early.mp4") {
                    val point = mic().visibleCenter
                    check(imeVisible())
                    started = SystemClock.uptimeMillis()
                    inject(MotionEvent.ACTION_DOWN, point)
                    try {
                        // Release during the four-second expansion, before the usual IME handoff.
                        await { SystemClock.uptimeMillis() - started >= 1800L }
                    } finally {
                        inject(MotionEvent.ACTION_UP, point)
                    }
                    nav.await(desc(R.string.voice_delete)) { it.isEnabled }
                    send()
                    await { !imeVisible() }
                    check(fixture.inputs.isEmpty())
                }
            } finally {
                setScale(originalScale)
            }
            nav.await(desc(R.string.voice_delete)).click()
            mic()
            openKeyboard()
            ScreenCapture.recordVideo("text.mp4") {
                hold(R.string.voice_release_text)
                nav.await(editText) { it.isFocused && it.text == "Summarize my notes" }
                send()
                await { imeVisible() }
                check(fixture.inputs.isEmpty())
            }
            nav.await(editText).text = ""
            mic().click()
            nav.await(desc(R.string.voice_stop))
            check(imeVisible())
            nav.await(By.text(app.getString(R.string.voice_time, 1, 60)))
            nav.await(desc(R.string.voice_stop)).click()
            nav.await(desc(R.string.voice_delete)) { it.isEnabled }.click()
            // Mirror this activity only, keeping the capture device's locale unchanged.
            checkNotNull(scenario).onActivity {
                it.requireViewById<android.view.View>(android.R.id.content).layoutDirection =
                    android.view.View.LAYOUT_DIRECTION_RTL
            }
            device.waitForIdle()
            check(mic().visibleCenter.x < device.displayWidth / 2)
            openKeyboard()
            ScreenCapture.recordVideo("send.mp4") {
                hold(R.string.voice_release_send)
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
                check(!imeVisible())
            }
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
