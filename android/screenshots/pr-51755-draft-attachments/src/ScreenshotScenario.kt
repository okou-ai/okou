package ai.okou.android.screenshots

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ComposerApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitChatList
import ai.okou.android.chat.AttachmentFailure
import ai.okou.android.chat.ComposerJournal
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.EditableComposerDraft
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun draftAttachmentCardsKeepTheirBoundsThroughRetryAndRespectFontSize() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val authentication = app.authentication as TestAuthentication
        val initialAuth = authentication.state.value
        val initialChat = app.chatService
        val initialComposer = app.composerService
        val initialJournal = app.journalStore
        val initialPreferences = app.initialPreferences
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "draft-cards-").toFile()
        val journal = ComposerJournalStore(app, directory)
        fun override(name: String) = device.executeShellCommand("wm $name").lineSequence()
            .firstOrNull { it.startsWith("Override") }?.substringAfter(": ")?.trim() ?: "reset"
        val initialSize = override("size")
        val initialDensity = override("density")
        val initialFont = device.executeShellCommand("settings get system font_scale").trim()
        fun item(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { selector.toString() }
        fun await(description: String, predicate: () -> Boolean) {
            check(device.wait(object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice) = predicate()
            }, 10_000)) { description }
        }

        val file = DraftChatAttachment(
            "42391eff-72d2-4c18-ac1a-acbb18e471c0", "launch-schedule.txt",
            "text/plain", 5, staged = true, failure = AttachmentFailure.UploadFailed,
        )
        val image = DraftChatAttachment(
            "52391eff-72d2-4c18-ac1a-acbb18e471c0", "launch-preview.png",
            "image/png", failure = AttachmentFailure.SourceUnavailable,
        )
        val release = CountDownLatch(1)
        val uploads = AtomicInteger()
        val completed = AtomicInteger()
        ComposerApiFixture().use { fixture ->
            val identity = fixture.identity.copy(apiOrigin = BuildConfig.API_ORIGIN)
            val blob = journal.attachmentDirectory(identity).apply { mkdirs() }
            blob.resolve(file.key).writeText("notes")
            val previous = fixture.chats.commandResponse
            val base = fixture.chats.server.url("/").toString().trimEnd('/')
            val metadata = """"id":"12391eff-72d2-4c18-ac1a-acbb18e471c0","filename":"launch-schedule.txt","contentType":"text/plain","size":5,"url":"/artifacts/b5e27f6a307e428f8144c897a5b4ef10.txt""""
            fixture.chats.commandResponse = { request ->
                fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                when (request.requestUrl?.encodedPath) {
                    "/api/uploads/prepare" -> {
                        uploads.incrementAndGet()
                        check(release.await(30, TimeUnit.SECONDS))
                        json("""{$metadata,"uploadUrl":"$base/put/direct","uploadHeaders":{}}""")
                    }
                    "/put/direct" -> {
                        check(request.method == "PUT" && request.body.clone().readUtf8() == "notes")
                        MockResponse()
                    }
                    "/api/uploads/complete" -> {
                        completed.incrementAndGet()
                        json("{$metadata}")
                    }
                    else -> previous(request)
                }
            }
            try {
                runBlocking {
                    journal.persist(identity, ComposerJournal(format = 3, drafts = mapOf(
                        "thread:$CHAT_PERSONAL" to EditableComposerDraft(
                            text = "Review the launch materials.",
                            dirty = true,
                            attachments = listOf(file, image),
                        ),
                    ))).await()
                }
                device.executeShellCommand("wm size 412x892")
                device.executeShellCommand("wm density 160")
                device.executeShellCommand("settings put system font_scale 1.0")
                app.chatService = fixture.service
                app.composerService = fixture.service
                app.journalStore = journal
                app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.LIGHT)
                authentication.state.value = testAuthenticationState()
                ActivityScenario.launch(MainActivity::class.java).use {
                    device.awaitChatList(app)
                    item(By.text("Personal chat")).click()
                    val fileAction = By.desc(file.filename)
                    val imageAction = By.desc(image.filename)
                    val fileBounds = item(fileAction).visibleBounds
                    val imageBounds = item(imageAction).visibleBounds
                    check(fileBounds.width() == 136) { "File action: $fileBounds" }
                    check(imageBounds.width() == 124 && imageBounds.height() == 72) { "Image action: $imageBounds" }
                    ScreenshotCapture.capture("01-recovery.png")

                    device.executeShellCommand("settings put system font_scale 2.0")
                    await("large-font attachment layout") {
                        app.resources.configuration.fontScale == 2f &&
                            (device.findObject(fileAction)?.visibleBounds?.width() ?: 0) > fileBounds.width()
                    }
                    ScreenshotCapture.capture("02-large-type.png")
                    device.executeShellCommand("settings put system font_scale 1.0")
                    await("default attachment geometry restored") {
                        app.resources.configuration.fontScale == 1f &&
                            device.findObject(fileAction)?.visibleBounds == fileBounds
                    }
                    val sendLabel = app.getString(ai.okou.android.R.string.composer_send)
                    item(fileAction).click()
                    await("one retry with sending disabled") {
                        uploads.get() == 1 && device.hasObject(By.desc(sendLabel).enabled(false))
                    }
                    check(item(fileAction).visibleBounds == fileBounds)
                    check(item(imageAction).visibleBounds == imageBounds)
                    release.countDown()
                    await("completed upload and send re-enabled") {
                        completed.get() == 1 && device.hasObject(By.desc(sendLabel).enabled(true))
                    }
                    check(item(fileAction).visibleBounds == fileBounds)
                    check(item(imageAction).visibleBounds == imageBounds)
                    check(uploads.get() == 1)
                    ScreenshotCapture.capture("03-retried.png")
                }
            } finally {
                release.countDown()
                authentication.state.value = initialAuth
                app.chatService = initialChat
                app.composerService = initialComposer
                app.journalStore = initialJournal
                app.initialPreferences = initialPreferences
                runBlocking { journal.close() }
                cache.restore()
                app.restoreApiPreferences(preferences)
                directory.deleteRecursively()
                device.executeShellCommand("wm size $initialSize")
                device.executeShellCommand("wm density $initialDensity")
                if (initialFont == "null") device.executeShellCommand("settings delete system font_scale")
                else device.executeShellCommand("settings put system font_scale $initialFont")
            }
        }
    }
}
