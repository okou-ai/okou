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
import ai.okou.android.chat.encodeVoiceWav
import ai.okou.android.chat.plainDraftDocument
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
import java.util.concurrent.atomic.AtomicBoolean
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
    @Test fun baseInput() = capture("base")

    @Test fun longInput() = capture("long")

    @Test fun mixedInput() = capture("mixed")

    @Test fun recoverInput() = capture("recover")

    @Test fun timeoutInput() = capture("timeout")

    @Test fun compactInput() = capture("compact")

    @Test fun photoInput() = capture("photo")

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
                        if (mode == "compact" || mode == "photo") UserPreferencesTheme.DARK
                        else UserPreferencesTheme.LIGHT,
                )
        app.restoreApiPreferences(emptyMap())
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val directory =
            Files.createTempDirectory(app.cacheDir.toPath(), "composer-drafts-").toFile()
        val journal = ComposerJournalStore(app, directory)
        val fixture = ComposerApiFixture()
        val failUpload = AtomicBoolean()
        val denied = AtomicBoolean()
        if (mode == "mixed" || mode == "compact") {
            fun file(name: String, type: String, size: Long): ChatAttachmentReference {
                val id = UUID.randomUUID().toString()
                return ChatAttachmentReference(id, name, type, size, "/artifacts/$id")
            }
            fixture.drafts["/api/chat-drafts/composer"] =
                plainDraftDocument(
                    "",
                    listOf(
                        file("用户访谈纪要.pdf", "application/pdf", 248993),
                        file(
                            "12 月产品体验调研反馈汇总及跟进记录.xlsx",
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                            95664,
                        ),
                        file("补充说明.txt", "text/plain", 3382),
                    ),
                )
        }
        // The emulator is silent. Use deterministic service responses and a private storage
        // fixture.
        val originalResponse = fixture.chats.commandResponse
        fun json(text: String) =
            MockResponse().setHeader("Content-Type", "application/json").setBody(text)
        fixture.chats.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/voice-io/quota" ->
                    if (denied.get()) json("""{"allowed":false,"count":10,"limit":10}""")
                    else json("""{"allowed":true,"count":0,"limit":null}""")
                "/api/voice-io/transcribe/segment" ->
                    if (mode == "recover") MockResponse().setResponseCode(204)
                    else json("""{"transcript":"summarize my notes","language":"en"}""")
                "/api/voice-io/polish/segments" ->
                    if (mode == "long") json("""{"text":"补充本周的用户反馈。"}""")
                    else json("""{"text":"Summarize my notes"}""")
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
                            check(file.length() > 44)
                            check(!failUpload.get()) { "Simulated upload rejection" }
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
            fun plus() {
                nav.await(desc(R.string.chat_options_title)) { it.isEnabled }.click()
                nav.await(label(R.string.voice_record))
                device.waitForIdle()
            }
            fun checkSend() {
                check(!device.hasObject(desc(R.string.voice_record)))
                sendButton()
                check(fixture.inputs.isEmpty())
            }
            val longText =
                """请根据这次访谈，整理一份下周产品评审用的会议纪要，重点关注这几个问题。

1. 新用户第一次使用语音输入时，能不能找到入口，是否知道录音可以先试听？
2. 对于同时上传图片和文件的用户，保留原来的附件顺序，在对应段落引用具体的页码。
3. 对比上周的反馈，按影响范围排序，列出建议改动、负责人和预计完成时间。
4. 最后附上需要继续跟进的问题，区分已确认的结论和待验证的假设。"""
            when (mode) {
                "long" -> {
                    mic()
                    nav.await(editText).text = longText
                    nav.await(editText) { it.text == longText }
                    keyboard(false)
                    checkSend()
                    snap("long")
                    keyboard(true)
                    snap("long-ime")
                    plus()
                    snap("long-menu")
                    nav.await(label(R.string.voice_record)).click()
                    nav.await(desc(R.string.voice_stop))
                    snap("long-record")
                    nav.await(desc(R.string.voice_stop)).click()
                    nav.await(desc(R.string.voice_delete)) { it.isEnabled }
                    sendButton()
                    keyboard(true)
                    snap("long-draft")
                    nav.await(desc(R.string.voice_text)) { it.isEnabled }.click()
                    nav.await(editText) { it.text.orEmpty().contains("补充本周的用户反馈") }
                    await { composer.uiState.value.attachments(target).isEmpty() }
                    keyboard(false)
                    checkSend()
                    snap("long-insert")
                }
                "mixed",
                "compact" -> {
                    nav.await(desc(R.string.composer_send)) { it.isEnabled }
                    await { composer.uiState.value.attachments(target).size == 3 }
                    keyboard(false)
                    checkSend()
                    snap("$mode-files")
                    nav.await(editText).text = longText
                    nav.await(editText) { it.text == longText }
                    keyboard(false)
                    snap("$mode-long")
                    keyboard(true)
                    snap("$mode-ime")
                    plus()
                    snap("$mode-menu")
                    nav.await(label(R.string.voice_record)).click()
                    nav.await(desc(R.string.voice_stop))
                    device.waitForIdle()
                    snap("$mode-record")
                    nav.await(desc(R.string.voice_stop)).click()
                    sendButton()
                    keyboard(true)
                    snap("$mode-recorded")
                    keyboard(false)
                    sendButton()
                    snap("$mode-one")
                    addClip(9)
                    addClip(23)
                    addClip(48)
                    sendButton()
                    device.waitForIdle()
                    snap("$mode-many")
                    keyboard(true)
                    snap("$mode-many-ime")
                    val overview = By.descContains(app.getString(R.string.voice_message))
                    if (device.hasObject(overview)) nav.await(overview).click()
                    else
                        nav.await(By.desc(app.getString(R.string.chat_attachment_count, 7))).click()
                    nav.await(desc(R.string.voice_delete))
                    nav.await(label(R.string.chat_attachment_done))
                    device.waitForIdle()
                    snap("$mode-panel")
                    nav.await(label(R.string.chat_attachment_done)).click()
                    nav.await(editText)
                    keyboard(false)
                    checkSend()
                    if (mode == "compact") {
                        denied.set(true)
                        nav.await(overview).click()
                        nav.await(desc(R.string.voice_text)) { it.isEnabled }.click()
                        nav.await(label(R.string.voice_quota))
                        keyboard(true)
                        nav.await(desc(R.string.voice_dismiss))
                        check(composer.uiState.value.attachments(target).size == 7)
                        checkSend()
                        snap("compact-quota")
                    }
                    if (mode == "mixed") {
                        sendButton().click()
                        await { fixture.inputs.isNotEmpty() }
                        val parts =
                            fixture.inputs.values
                                .single()
                                .getValue("userMessage")
                                .jsonObject
                                .getValue("parts")
                                .jsonArray
                                .map { it.jsonObject }
                        check(
                            parts.count { it.getValue("type").jsonPrimitive.content == "file" } ==
                                3,
                        )
                        check(
                            parts
                                .single { it.getValue("type").jsonPrimitive.content == "voice" }
                                .getValue("clips")
                                .jsonArray
                                .size == 4,
                        )
                        check(parts.any { it["text"]?.jsonPrimitive?.content == longText })
                        mic()
                        device.waitForIdle()
                        snap("mixed-sent-files")
                        val width = device.displayWidth
                        val height = device.displayHeight
                        if (!device.hasObject(desc(R.string.voice_play))) {
                            check(
                                device.swipe(width / 2, height / 5, width / 2, height * 4 / 5, 28),
                            )
                        }
                        nav.await(desc(R.string.voice_play))
                        device.waitForIdle()
                        snap("mixed-sent")
                        nav.await(editText).text = longText
                        nav.await(editText) { it.text == longText }
                        keyboard(true)
                        snap("reply-long")
                        plus()
                        nav.await(label(R.string.voice_record)).click()
                        nav.await(desc(R.string.voice_stop))
                        snap("reply-record")
                        nav.await(desc(R.string.voice_stop)).click()
                        sendButton()
                        nav.await(desc(R.string.voice_delete))
                        snap("reply-draft")
                        check(fixture.inputs.size == 1)
                    }
                }
                "recover" -> {
                    mic()
                    failUpload.set(true)
                    addClip(21)
                    nav.await(label(R.string.voice_upload_failed))
                    snap("failed-upload")
                    failUpload.set(false)
                    nav.await(desc(R.string.retry)) { it.isEnabled }.click()
                    sendButton()
                    nav.await(desc(R.string.voice_play)).click()
                    nav.await(desc(R.string.voice_pause))
                    snap("local-preview")
                    nav.await(desc(R.string.voice_pause)).click()
                    nav.await(desc(R.string.voice_text)) { it.isEnabled }.click()
                    nav.await(label(R.string.voice_no_speech))
                    snap("no-speech")
                    nav.await(desc(R.string.voice_dismiss)).click()
                    denied.set(true)
                    nav.await(desc(R.string.voice_text)) { it.isEnabled }.click()
                    nav.await(label(R.string.voice_quota))
                    snap("quota")
                    checkSend()
                }
                "timeout" -> {
                    mic().click()
                    nav.await(desc(R.string.voice_stop))
                    fun at(second: Int, wait: Long) {
                        check(
                            device.wait(
                                androidx.test.uiautomator.Until.hasObject(
                                    By.text(app.getString(R.string.voice_time, second, 60)),
                                ),
                                wait,
                            ),
                        )
                        snap("seconds-$second")
                    }
                    at(9, 16000)
                    at(11, 5500)
                    at(55, 52000)
                    nav.await(desc(R.string.voice_delete)) { it.isEnabled }
                    checkSend()
                    check(!device.hasObject(desc(R.string.voice_stop)))
                    snap("timeout")
                }
                "photo" -> {
                    mic()
                    val image = takeScreenshot()
                    val file = File.createTempFile("capture-", ".jpg", app.cacheDir)
                    try {
                        file.outputStream().use {
                            check(
                                image.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it),
                            )
                        }
                    } finally {
                        image.recycle()
                    }
                    checkNotNull(scenario).onActivity {
                        check(
                            composer.addCapturedPhoto(
                                composer.uiState.value.draftKey(target),
                                target.key,
                                file,
                                "界面截图.jpg",
                            ),
                        )
                    }
                    sendButton()
                    await {
                        composer.uiState.value.attachments(target).singleOrNull()?.reference != null
                    }
                    addClip(12)
                    nav.await(desc(R.string.voice_delete))
                    keyboard(false)
                    snap("photo-voice")
                    nav.await(editText).text = "请把我刚才说的修改意见，按截图里的顺序整理好。"
                    nav.await(editText) { it.text.orEmpty().startsWith("请把") }
                    keyboard(true)
                    checkSend()
                    snap("photo-text")
                }
                else -> {
                    mic()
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
                        inject(
                            MotionEvent.ACTION_MOVE,
                            nav.await(label(R.string.voice_text)).visibleCenter,
                        )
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
                }
            }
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
