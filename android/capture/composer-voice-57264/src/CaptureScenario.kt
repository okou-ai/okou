package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatAttachmentService
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.VoiceService
import android.Manifest
import android.graphics.Point
import android.os.SystemClock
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
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun recordInEditableComposers() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChats = app.chatService
        val oldComposer = app.composerService
        val oldJournal = app.journalStore
        val oldForYou = app.forYouService
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val directory =
            Files.createTempDirectory(app.cacheDir.toPath(), "composer-drafts-").toFile()
        val journal = ComposerJournalStore(app, directory)
        val feed = ForYouApiFixture()
        val fixture = feed.composer
        app.forYouService = feed.service
        fixture.chats.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    "input",
                    17,
                    CHAT_PERSONAL,
                    "input.prompt",
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Plan my next interview"}]}}""",
                ),
                historyEventWire(
                    "output",
                    23,
                    CHAT_PERSONAL,
                    payload = """{"content":"Ask about their first week with the product."}""",
                ),
                historyEventWire(HISTORY_LAST_EVENT, 37, CHAT_PERSONAL, "run.completed", "null"),
            ),
        )
        val sendResponse = java.util.concurrent.CountDownLatch(1)
        val firstResponse = java.util.concurrent.CountDownLatch(1)
        val forkListResponse = java.util.concurrent.CountDownLatch(1)
        lateinit var composer: ChatComposerModel
        lateinit var chats: ChatListModel
        val uploads = java.util.concurrent.atomic.AtomicInteger()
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
                            uploads.incrementAndGet()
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
        var feedJob: Job? = null
        val failures = mutableListOf<Throwable>()
        try {
            automation.grantRuntimePermission(app.packageName, Manifest.permission.RECORD_AUDIO)
            scenario = ActivityScenario.launch(MainActivity::class.java)
            fun label(id: Int) = By.text(app.getString(id))
            fun desc(id: Int) = By.desc(app.getString(id))
            fun mic() = nav.await(desc(R.string.voice_record).clickable(true)) { it.isEnabled }
            nav.await(chatListRegion(app))
            nav.await(label(R.string.for_you)).click()
            nav.await(label(R.string.for_you_write)).click()
            val editText = By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true)
            nav.await(editText)
            mic()
            scenario.onActivity {
                val ready =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
                composer = ready.composer
                chats = ready.chats
                composerJob = ready.composer.viewModelScope.coroutineContext[Job]
                listJob = ready.chats.viewModelScope.coroutineContext[Job]
                feedJob = ready.forYou?.viewModelScope?.coroutineContext?.get(Job)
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
            fun capture(file: String) {
                device.waitForIdle()
                ScreenCapture.takeScreenshot(file)
            }
            openKeyboard()
            capture("direction.png")
            val point = mic().visibleCenter
            started = SystemClock.uptimeMillis()
            inject(MotionEvent.ACTION_DOWN, point)
            try {
                nav.await(label(R.string.voice_release_text))
                await { !imeVisible() }
                check(!device.hasObject(label(R.string.composer_send)))
                check(!device.hasObject(label(R.string.voice_text)))
                capture("dictating.png")
            } finally {
                inject(MotionEvent.ACTION_UP, point)
            }
            nav.await(editText) { it.text == "Summarize my notes" }
            send()
            check(uploads.get() == 0 && fixture.inputs.isEmpty() && feed.feedback.isEmpty())
            capture("transcribed.png")
            nav.await(desc(R.string.for_you_hide_editor)).click()
            nav.await(label(R.string.for_you_write))
            await { !imeVisible() }
            device.pressKeyCode(KeyEvent.KEYCODE_BACK)
            nav.await(By.text("Personal chat")).click()
            nav.await(desc(R.string.conversation_fork_here)) { it.isEnabled }
            nav.await(editText).text = "Interview follow-up"
            send()
            nav.await(desc(R.string.conversation_fork_here)).click()
            nav.await(label(R.string.conversation_fork_title))
            device.waitForIdle()
            mic().click()
            nav.await(desc(R.string.voice_stop))
            capture("fork-recording.png")
            nav.await(desc(R.string.voice_stop)).click()
            nav.await(desc(R.string.voice_delete)) { it.isEnabled }
            send()
            check(uploads.get() == 1 && fixture.inputs.isEmpty())
            val play = By.clickable(true).hasChild(desc(R.string.voice_play))
            val pause = By.clickable(true).hasChild(desc(R.string.voice_pause))
            nav.await(play) { it.isEnabled }
            capture("fork-draft.png")
            nav.await(play) { it.isEnabled }.click()
            nav.await(pause) { it.isEnabled }.click()
            nav.await(play) { it.isEnabled }
            check(!device.hasObject(label(R.string.voice_play_failed)))
            if (device.findObject(By.pkg("com.android.inputmethod.latin")) != null) {
                device.pressKeyCode(KeyEvent.KEYCODE_BACK)
                device.waitForIdle()
            }
            if (device.hasObject(label(R.string.conversation_fork_title))) {
                device.pressKeyCode(KeyEvent.KEYCODE_BACK)
                device.waitForIdle()
            }
            if (device.hasObject(label(R.string.conversation_fork_title))) {
                device.pressKeyCode(KeyEvent.KEYCODE_BACK)
                device.waitForIdle()
            }
            nav.await(editText) { it.text == "Interview follow-up" }
            fixture.beforeSendReturn = {
                sendResponse.await(25, java.util.concurrent.TimeUnit.SECONDS)
            }
            send().click()
            await { fixture.inputs.size == 1 }
            val pending = mic().visibleCenter
            started = SystemClock.uptimeMillis()
            inject(MotionEvent.ACTION_DOWN, pending)
            try {
                nav.await(label(R.string.voice_release_draft))
                nav.await(label(R.string.voice_text))
                check(!device.hasObject(label(R.string.composer_send)))
                capture("pending.png")
            } finally {
                inject(MotionEvent.ACTION_UP, pending)
            }
            nav.await(desc(R.string.voice_delete)) { it.isEnabled }
            check(fixture.inputs.size == 1)
            sendResponse.countDown()
            send()
            check(fixture.inputs.size == 1 && uploads.get() == 2)
            device.pressKeyCode(KeyEvent.KEYCODE_BACK)
            nav.await(chatListRegion(app))
            nav.await(label(R.string.composer_new)).click()
            nav.await(editText).text = "Prepare a short summary"
            val target = ComposerTarget()
            fixture.beforeListReturn = { hasCreated ->
                if (hasCreated) firstResponse.await(25, java.util.concurrent.TimeUnit.SECONDS)
            }
            fixture.beforeSendReturn = {
                firstResponse.await(25, java.util.concurrent.TimeUnit.SECONDS)
            }
            send().click()
            await {
                fixture.inputs.size == 2 && composer.uiState.value.entry(target).pending != null
            }
            val id = checkNotNull(composer.uiState.value.entry(target).pending).threadId
            val confirmed = ComposerTarget(threadId = id)
            device.waitForIdle()
            val next = mic().visibleCenter
            started = SystemClock.uptimeMillis()
            inject(MotionEvent.ACTION_DOWN, next)
            var up = next
            try {
                nav.await(label(R.string.voice_release_draft))
                nav.await(label(R.string.voice_text))
                firstResponse.countDown()
                await {
                    composer.uiState.value.entry(confirmed).receipt != null &&
                        composer.uiState.value.entry(target).createdThreadId == null
                }
                device.waitForIdle()
                check(!device.hasObject(label(R.string.composer_send)))
                nav.await(label(R.string.voice_release_draft))
                val text = nav.await(label(R.string.voice_text)).visibleCenter
                inject(MotionEvent.ACTION_MOVE, text)
                up = text
                nav.await(label(R.string.voice_release_text))
                capture("confirmed.png")
            } finally {
                inject(MotionEvent.ACTION_UP, up)
            }
            nav.await(editText) { it.text == "Summarize my notes" }
            send()
            await { composer.uiState.value.entry(confirmed).text == "Summarize my notes" }
            check(composer.uiState.value.entry(target).text.isEmpty())
            check(fixture.inputs.size == 2 && uploads.get() == 2)

            // Open an accepted fork while the list response containing it is still in flight.
            device.waitForIdle()
            nav.await(By.desc("Back")).click()
            nav.await(chatListRegion(app))
            nav.await(By.text("Personal chat")).click()
            nav.await(desc(R.string.conversation_fork_here)) { it.isEnabled }.click()
            nav.await(label(R.string.conversation_fork_title))
            device.waitForIdle()
            val forkPrompt = "Focus on onboarding"
            nav.await(editText).text = forkPrompt
            fixture.beforeListReturn = { hasCreated ->
                if (hasCreated && fixture.created.size == 2)
                    check(forkListResponse.await(30, java.util.concurrent.TimeUnit.SECONDS))
            }
            send().click()
            nav.await(label(R.string.conversation_fork_open)).click()
            val forkId = fixture.created.last().getValue("clientThreadId").jsonPrimitive.content
            val fork = ComposerTarget(threadId = forkId)
            nav.await(By.text(forkPrompt))
            mic()
            check(chats.uiState.value.acceptedNewChats.any { it.threadId == forkId })
            capture("fork-open.png")
            val followup = mic().visibleCenter
            started = SystemClock.uptimeMillis()
            inject(MotionEvent.ACTION_DOWN, followup)
            try {
                nav.await(label(R.string.voice_release_draft))
                nav.await(label(R.string.voice_text))
                check(!device.hasObject(label(R.string.composer_send)))
                forkListResponse.countDown()
                await { chats.uiState.value.confirmedThreads.any { it.id == forkId } }
                device.waitForIdle()
                nav.await(label(R.string.voice_release_draft))
                check(!device.hasObject(label(R.string.composer_send)))
                capture("fork-hold.png")
            } finally {
                inject(MotionEvent.ACTION_UP, followup)
            }
            nav.await(desc(R.string.voice_delete)) { it.isEnabled }
            send()
            check(composer.uiState.value.attachments(fork).single().voice)
            check(fixture.inputs.size == 3 && uploads.get() == 3)
            capture("fork-followup.png")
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
                    { forkListResponse.countDown() },
                    { firstResponse.countDown() },
                    { sendResponse.countDown() },
                    { scenario?.close() },
                    {
                        runBlocking {
                            withTimeout(10_000) {
                                composerJob?.join()
                                listJob?.join()
                                feedJob?.join()
                            }
                        }
                    },
                    { runBlocking { journal.close() } },
                    { feed.close() },
                    { cache.restore() },
                    { app.restoreApiPreferences(preferences) },
                    {
                        app.chatService = oldChats
                        app.composerService = oldComposer
                        app.journalStore = oldJournal
                        app.forYouService = oldForYou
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
