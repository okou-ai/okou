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
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ComposerJournal
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.EditableComposerDraft
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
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
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun oversizedAttachmentsOpenNativeReplacementPickersAndCancelPreservesTheDraft() {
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
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "oversized-files-").toFile()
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
        fun capturePicker(name: String) {
            device.waitForIdle(5_000)
            val configuration = app.resources.configuration
            val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                val storage = TestStorage()
                storage.openOutputFile(name).use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                val metadata = JSONObject()
                    .put("runId", checkNotNull(InstrumentationRegistry.getArguments().getString("okouScreenshotRun")))
                    .put("api", Build.VERSION.SDK_INT)
                    .put("device", Build.MODEL)
                    .put("locale", configuration.locales.toLanguageTags())
                    .put("densityDpi", configuration.densityDpi)
                    .put("fontScale", configuration.fontScale)
                    .put("nightMode", configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
                    .put("width", bitmap.width)
                    .put("height", bitmap.height)
                storage.openOutputFile("$name.json").use {
                    it.write(metadata.toString().toByteArray(Charsets.UTF_8))
                }
            } finally {
                bitmap.recycle()
            }
        }

        val file = DraftChatAttachment(
            "42391eff-72d2-4c18-ac1a-acbb18e471c0",
            "launch-kit.zip",
            "application/zip",
            513L * 1024 * 1024,
            failure = AttachmentFailure.TooLarge,
        )
        val image = DraftChatAttachment(
            "62391eff-72d2-4c18-ac1a-acbb18e471c0",
            "cover.png",
            "image/png",
            513L * 1024 * 1024,
            failure = AttachmentFailure.TooLarge,
        )
        val ready = ChatAttachmentReference(
            "12391eff-72d2-4c18-ac1a-acbb18e471c0",
            "notes.txt",
            "text/plain",
            5,
            "/artifacts/b5e27f6a307e428f8144c897a5b4ef10.txt",
        )
        val sibling = DraftChatAttachment(
            "52391eff-72d2-4c18-ac1a-acbb18e471c0",
            ready.filename,
            ready.contentType,
            ready.size,
            reference = ready,
        )
        val draft = "Review the launch materials."
        ComposerApiFixture().use { fixture ->
            val identity = fixture.identity.copy(apiOrigin = BuildConfig.API_ORIGIN)
            try {
                runBlocking {
                    journal.persist(identity, ComposerJournal(format = 3, drafts = mapOf(
                        "thread:$CHAT_PERSONAL" to EditableComposerDraft(
                            text = draft,
                            dirty = true,
                            attachments = listOf(file, sibling, image),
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
                    val siblingAction = By.desc(sibling.filename)
                    val fileBounds = item(fileAction).visibleBounds
                    val siblingBounds = item(siblingAction).visibleBounds
                    check(fileBounds.width() == 136) { fileBounds.toString() }
                    check(fileBounds.height() >= 48)
                    item(By.text(draft))
                    ScreenshotCapture.capture("01-oversized.png")

                    item(fileAction).click()
                    await("Android DocumentsUI renders Recents") {
                        device.currentPackageName?.endsWith("documentsui") == true &&
                            device.hasObject(By.text("Recent"))
                    }
                    capturePicker("02-replacement-picker.png")
                    device.pressBack()
                    await("the same attachment returns after cancellation") {
                        device.currentPackageName == app.packageName &&
                            device.findObject(fileAction)?.visibleBounds == fileBounds &&
                            device.findObject(siblingAction)?.visibleBounds == siblingBounds
                    }
                    item(By.text(draft))
                    ScreenshotCapture.capture("03-returned-draft.png")

                    device.executeShellCommand("settings put system font_scale 2.0")
                    await("large-font attachment layout") {
                        app.resources.configuration.fontScale == 2f &&
                            (device.findObject(fileAction)?.visibleBounds?.width() ?: 0) > fileBounds.width()
                    }
                    ScreenshotCapture.capture("04-large-type.png")

                    device.executeShellCommand("settings put system font_scale 1.0")
                    await("default-font attachment layout returns") {
                        app.resources.configuration.fontScale == 1f &&
                            device.findObject(fileAction)?.visibleBounds == fileBounds
                    }
                    val rowCenter = fileBounds.centerY()
                    check(device.swipe(siblingBounds.right - 12, rowCenter, fileBounds.left + 12, rowCenter, 20))
                    val imageAction = By.desc(image.filename)
                    await("the complete image card is visible") {
                        device.findObject(imageAction)?.visibleBounds?.width() == 124
                    }
                    ScreenshotCapture.capture("05-oversized-image.png")
                    item(imageAction).click()
                    await("Android Photo Picker renders Photos and Albums") {
                        device.currentPackageName?.contains("providers.media") == true &&
                            device.hasObject(By.text("Photos")) && device.hasObject(By.text("Albums"))
                    }
                    capturePicker("06-photo-picker.png")
                    device.pressBack()
                    await("the image remains after dismissal") {
                        device.currentPackageName == app.packageName && device.hasObject(imageAction)
                    }

                    val cards = listOf(fileAction, siblingAction, imageAction)
                    fun visibleCardBounds() = cards.mapNotNull { device.findObject(it)?.visibleBounds }
                    device.executeShellCommand("settings put system font_scale 2.0")
                    await("large-font attachment row is visible") {
                        app.resources.configuration.fontScale == 2f &&
                            visibleCardBounds().any { it.width() > fileBounds.width() }
                    }
                    for (swipe in 0 until 3) {
                        if (device.findObject(imageAction)?.visibleBounds?.width() == 223) break
                        val bounds = visibleCardBounds()
                        val y = bounds.first().centerY()
                        check(device.swipe(bounds.maxOf { it.right } - 12, y, bounds.minOf { it.left } + 12, y, 20))
                        device.waitForIdle(5_000)
                    }
                    await("the complete scaled photo card is visible") {
                        val bounds = device.findObject(imageAction)?.visibleBounds
                        bounds?.width() == 223 && bounds.height() >= 88
                    }
                    ScreenshotCapture.capture("07-large-type-image.png")
                }
            } finally {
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
