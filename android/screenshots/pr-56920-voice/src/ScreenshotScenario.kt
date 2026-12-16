package ai.okou.android.screenshots

import ai.okou.android.*
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatAttachmentService
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.VoiceService
import ai.okou.android.chat.encodeVoiceWav
import android.Manifest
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
import java.util.concurrent.atomic.AtomicBoolean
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
class ScreenshotScenario {
    @Test fun upload() = capture("voice")

    @Test fun compactUpload() = capture("compact")

    private fun capture(mode: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChats = app.chatService
        val oldComposer = app.composerService
        val oldJournal = app.journalStore
        val preferences = app.snapshotApiPreferences()
        val initialPreferences = app.initialPreferences
        app.initialPreferences =
            testPreferences()
                .copy(
                    locale = UserPreferencesLocale.ZH_HANS,
                    theme =
                        if (mode == "compact") UserPreferencesTheme.DARK
                        else UserPreferencesTheme.LIGHT,
                )
        app.restoreApiPreferences(emptyMap())
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val directory =
            Files.createTempDirectory(app.cacheDir.toPath(), "composer-drafts-").toFile()
        val journal = ComposerJournalStore(app, directory)
        val fixture = ComposerApiFixture()
        val failUpload = AtomicBoolean()
        val transcript = "请整理这段录音，列出讨论过的问题和每个人接下来的任务。"
        val resumeSpeech = kotlinx.coroutines.CompletableDeferred<Unit>()
        val resumeUpload = kotlinx.coroutines.CompletableDeferred<Unit>()
        val retrying = AtomicBoolean()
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
                            resumeSpeech.await()
                            return transcript
                        }
                    }
                override val attachmentService: ChatAttachmentService =
                    object : ChatAttachmentService by fixture.service.attachmentService {
                        override suspend fun uploadChatAttachment(
                            file: File,
                            attachment: DraftChatAttachment,
                            progress: (Long) -> Unit,
                        ): ChatAttachmentReference {
                            check(file.length() > 44)
                            check(!failUpload.get()) { "Simulated upload rejection" }
                            retrying.set(true)
                            resumeUpload.await()
                            progress(file.length())
                            return ChatAttachmentReference(
                                UUID.randomUUID().toString(),
                                attachment.filename,
                                attachment.contentType,
                                file.length(),
                                voice = attachment.voice,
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

        val compact = mode == "compact"
        val originalScale =
            device.executeShellCommand("settings get global animator_duration_scale").trim()
        val animationScale = if (compact) 0f else 1f
        val fontScale =
            device.executeShellCommand("settings get system font_scale").trim().toFloatOrNull()
                ?: 1f
        val previousDensity =
            device
                .executeShellCommand("wm density")
                .substringAfter("Override density:", "")
                .trim()
                .toIntOrNull()
        try {
            device.executeShellCommand(
                "settings put global animator_duration_scale $animationScale",
            )
            await {
                android.provider.Settings.Global.getFloat(
                    app.contentResolver,
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                    -1f,
                ) == animationScale
            }
            if (compact) {
                device.executeShellCommand("wm density 540")
                device.executeShellCommand("settings put system font_scale 1.6")
                await {
                    app.resources.configuration.densityDpi == 540 &&
                        app.resources.configuration.fontScale == 1.6f
                }
            }
            automation.grantRuntimePermission(app.packageName, Manifest.permission.RECORD_AUDIO)
            scenario = ActivityScenario.launch(MainActivity::class.java)
            fun label(id: Int) = By.text(app.getString(id))
            fun desc(id: Int) = By.desc(app.getString(id))
            fun mic() = nav.await(desc(R.string.voice_record)) { it.isEnabled }
            await { app.resources.configuration.locales[0].language == "zh" }
            nav.await(chatListRegion(app))
            nav.await(label(R.string.composer_new)).click()
            val editText = By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true)
            nav.await(editText)
            scenario.onActivity {
                val ready =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
                composerJob = ready.composer.viewModelScope.coroutineContext[Job]
                listJob = ready.chats.viewModelScope.coroutineContext[Job]
            }
            device.waitForIdle()

            val target = ComposerTarget()
            val composer =
                checkNotNull(scenario).let { screen ->
                    lateinit var model: ai.okou.android.chat.ChatComposerModel
                    screen.onActivity {
                        model =
                            checkNotNull(
                                    ViewModelProvider(it)[SessionModel::class.java]
                                        .uiState
                                        .value
                                        .ready,
                                )
                                .composer
                    }
                    model
                }
            fun snap(name: String) = ScreenshotCapture.capture("$name.png")
            fun keyboard(visible: Boolean) {
                fun shown(): Boolean {
                    var result = false
                    checkNotNull(scenario).onActivity {
                        result =
                            ViewCompat.getRootWindowInsets(it.window.decorView)
                                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                    }
                    return result
                }
                if (visible && !shown()) nav.await(editText).click()
                if (!visible && shown()) device.pressBack()
                await { shown() == visible }
                device.waitForIdle()
            }
            fun sendButton() = nav.await(desc(R.string.composer_send)) { it.isEnabled }
            fun addClip(seconds: Int) {
                val samples =
                    ShortArray(16000 * seconds) {
                        (kotlin.math.sin(it * .085) * (1200 + (it / 6400 % 11) * 200))
                            .toInt()
                            .toShort()
                    }
                val data = encodeVoiceWav(samples, samples.size)
                checkNotNull(scenario).onActivity {
                    checkNotNull(
                        composer.addVoice(
                            composer.uiState.value.draftKey(target),
                            target.key,
                            data,
                        ),
                    )
                }
                await {
                    composer.uiState.value.attachments(target).all {
                        it.reference != null || it.failure != null
                    }
                }
            }
            mic()
            keyboard(false)
            val retry = By.textContains(app.getString(R.string.retry))
            failUpload.set(true)
            addClip(21)
            nav.await(retry) { it.isEnabled }
            nav.await(desc(R.string.composer_send)) { !it.isEnabled }
            nav.await(desc(R.string.voice_text)) { it.isEnabled }
            nav.await(desc(R.string.voice_play)) { it.isEnabled }
            device.waitForIdle()
            snap("$mode-failed")
            if (!compact) {
                nav.await(desc(R.string.voice_play)).click()
                nav.await(desc(R.string.voice_pause))
                snap("voice-play")
                nav.await(desc(R.string.voice_pause)).click()
                nav.await(desc(R.string.voice_play))
            }
            failUpload.set(false)
            nav.await(retry) { it.isEnabled }.click()
            await { retrying.get() }
            nav.await(desc(R.string.composer_send)) { !it.isEnabled }
            await { !device.hasObject(retry) }
            snap("$mode-retry")
            resumeUpload.complete(Unit)
            sendButton()
            check(fixture.inputs.isEmpty())
            device.waitForIdle()
            snap("$mode-ready")
            nav.await(desc(R.string.voice_text)) { it.isEnabled }.click()
            nav.await(label(R.string.voice_converting))
            device.waitForIdle()
            snap("$mode-converting")
            resumeSpeech.complete(Unit)
            await { composer.uiState.value.attachments(target).isEmpty() }
            nav.await(editText) { it.text == transcript }
            sendButton()
            device.waitForIdle()
            check(fixture.inputs.isEmpty())
            snap("$mode-transcript")
            nav.await(editText).text = ""
            mic()
            keyboard(false)
            addClip(21)
            sendButton()
            nav.await(desc(R.string.voice_delete)) { it.isEnabled }.click()
            mic()
            device.waitForIdle()
            snap("$mode-deleted")
            addClip(21)
            sendButton()
            failUpload.set(true)
            addClip(15)
            val text = "请整理这几段录音。"
            nav.await(editText).text = text
            nav.await(editText) { it.text == text }
            keyboard(false)
            sendButton()
            snap("$mode-mixed")
            failUpload.set(false)
            addClip(8)
            val clips = composer.uiState.value.attachments(target)
            check(clips.size == 3 && clips[1].failure != null)
            val ids = clips.mapNotNull { it.reference?.id }
            check(ids.size == 2)
            val overview = By.descContains(app.getString(R.string.voice_message))
            nav.await(overview).click()
            nav.await(retry) { it.isEnabled }
            nav.await(label(R.string.chat_attachment_done))
            device.waitForIdle()
            snap("$mode-sheet")
            nav.await(label(R.string.chat_attachment_done)).click()
            nav.await(overview)
            sendButton().click()
            nav.await(label(R.string.composer_skip_attachments_title))
            nav.await(By.textContains(app.getString(R.string.voice_clip, 2, 3)))
            device.waitForIdle()
            snap("$mode-skip")
            nav.await(label(R.string.composer_skip_attachments_edit)).click()
            nav.await(overview)
            check(composer.uiState.value.attachments(target) == clips)
            check(fixture.inputs.isEmpty())
            sendButton().click()
            nav.await(label(R.string.composer_skip_attachments_send)).click()
            await { fixture.inputs.isNotEmpty() }
            val parts =
                fixture.inputs.values
                    .single()
                    .getValue("userMessage")
                    .jsonObject
                    .getValue("parts")
                    .jsonArray
                    .map { it.jsonObject }
            check(parts.size == 2)
            check(
                parts
                    .single { it["type"]?.jsonPrimitive?.content == "voice" }
                    .getValue("clips")
                    .jsonArray
                    .map { it.jsonObject.getValue("fileId").jsonPrimitive.content } == ids,
            )
            check(parts.any { it["text"]?.jsonPrimitive?.content == text })
            nav.await(desc(R.string.voice_play))
            mic()
            device.waitForIdle()
            snap("$mode-sent")
        } catch (error: Throwable) {
            failures += error
            try {
                androidx.test.services.storage
                    .TestStorage()
                    .openOutputFile("$mode-layout.xml")
                    .use {
                        device.dumpWindowHierarchy(it)
                    }
                takeScreenshot().writeToTestStorage("$mode-failure")
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            resumeSpeech.complete(Unit)
            resumeUpload.complete(Unit)
            for (cleanup in
                listOf<() -> Unit>(
                    { scenario?.close() },
                    {
                        device.executeShellCommand(
                            "settings put global animator_duration_scale $originalScale",
                        )
                    },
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
                    {
                        app.initialPreferences = initialPreferences
                        app.restoreApiPreferences(preferences)
                    },
                    {
                        if (compact) {
                            device.executeShellCommand(
                                "wm density " + (previousDensity?.toString() ?: "reset"),
                            )
                            device.executeShellCommand("settings put system font_scale $fontScale")
                            await {
                                app.resources.configuration.densityDpi != 540 &&
                                    app.resources.configuration.fontScale == fontScale
                            }
                        }
                    },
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
