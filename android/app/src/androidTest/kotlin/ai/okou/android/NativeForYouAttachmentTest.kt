package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityWindowInfo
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
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.nio.file.Files
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class NativeForYouAttachmentTest {
    @Test
    fun uploadedDirectionImageLoadsItsThumbnailAndPreviewWithoutAStagedFile() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChats = app.chatService
        val oldComposer = app.composerService
        val oldForYou = app.forYouService
        val oldJournal = app.journalStore
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "for-you-image-").toFile()
        val journal = ComposerJournalStore(app, directory)
        val fixture = ForYouApiFixture()
        val gallery = ChatImageGalleryFixture(fixture.composer.chats)
        gallery.install(includeHistory = false)
        val identity = WorkspaceIdentity(BuildConfig.API_ORIGIN, "user-a", "session-a", "org-a")
        val keys = runBlocking {
            gallery.seedDraft(
                journal,
                identity,
                ComposerTarget(suggestionId = FIRST_SUGGESTION).key,
                uploaded = true,
            )
        }
        keys.forEach { check(journal.attachmentDirectory(identity).resolve(it).delete()) }
        app.chatService = fixture.composer.service
        app.composerService = fixture.composer.service
        app.forYouService = fixture.service
        app.journalStore = journal
        auth.state.value = testAuthenticationState()
        val device = UiDevice.getInstance(instrumentation)
        var scenario: ActivityScenario<MainActivity>? = null
        var jobs: List<Job> = emptyList()
        val failures = mutableListOf<Throwable>()
        try {
            scenario = ActivityScenario.launch(MainActivity::class.java)
            var tappedBounds: Rect? = null
            var tappedImeTop: Int? = null
            fun imeWindowVisible() =
                instrumentation.uiAutomation.windows.any {
                    it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                }
            fun imeInsetsVisible(): Boolean {
                var visible = false
                checkNotNull(scenario).onActivity { activity ->
                    visible =
                        ViewCompat.getRootWindowInsets(activity.window.decorView)
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                return visible
            }
            fun imeTop(): Int? {
                var top: Int? = null
                checkNotNull(scenario).onActivity { activity ->
                    val decor = activity.window.decorView
                    val insets = ViewCompat.getRootWindowInsets(decor)
                    if (insets?.isVisible(WindowInsetsCompat.Type.ime()) == true) {
                        val bottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                        if (bottom > 0) {
                            val location = IntArray(2)
                            decor.getLocationOnScreen(location)
                            top = location[1] + decor.height - bottom
                        }
                    }
                }
                return top
            }
            fun clearAccessibilityCache() {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    check(instrumentation.uiAutomation.clearCache()) {
                        "Native accessibility cache could not be cleared"
                    }
                }
            }
            fun await(description: String, condition: () -> Boolean) {
                check(
                    device.wait(
                        object : Condition<UiDevice, Boolean> {
                            override fun apply(device: UiDevice) =
                                try {
                                    condition()
                                } catch (_: StaleObjectException) {
                                    false
                                }
                        },
                        10_000,
                    ) == true,
                ) {
                    "$description; grants=${gallery.resolves}; " +
                        "thumbnails=${gallery.thumbnailReads}; originals=${gallery.originalReads}; " +
                        "imeInsets=${imeInsetsVisible()}; imeWindow=${imeWindowVisible()}; " +
                        "tappedBounds=$tappedBounds; tappedImeTop=$tappedImeTop"
                }
            }
            fun text(value: String) =
                checkNotNull(
                    device.wait(Until.findObject(By.pkg(app.packageName).text(value)), 10_000),
                )
            fun editor() =
                device.findObject(By.pkg(app.packageName).clazz("android.widget.EditText"))
            fun awaitAttachmentAboveIme(filename: String): UiObject2 {
                val selector = By.pkg(app.packageName).desc(filename)
                var lastImeTop: Int? = null
                var lastImeWindow = false
                var lastEditorBounds: Rect? = null
                var lastAttachmentBounds: Rect? = null
                return checkNotNull(
                    device.wait(
                        object : Condition<UiDevice, UiObject2?> {
                            override fun apply(device: UiDevice): UiObject2? {
                                val top = imeTop()
                                val imeWindow = imeWindowVisible()
                                lastImeTop = top
                                lastImeWindow = imeWindow
                                if (top == null || !imeWindow) return null
                                clearAccessibilityCache()
                                return try {
                                    val editBounds = editor()?.visibleBounds
                                    val attachment = device.findObject(selector)
                                    val attachmentBounds = attachment?.visibleBounds
                                    lastEditorBounds = editBounds
                                    lastAttachmentBounds = attachmentBounds
                                    if (
                                        editBounds != null &&
                                            !editBounds.isEmpty &&
                                            editBounds.bottom <= top &&
                                            attachment != null &&
                                            attachmentBounds != null &&
                                            !attachmentBounds.isEmpty &&
                                            attachmentBounds.bottom <= top
                                    ) {
                                        tappedBounds = Rect(attachmentBounds)
                                        tappedImeTop = top
                                        attachment
                                    } else null
                                } catch (_: StaleObjectException) {
                                    null
                                }
                            }
                        },
                        10_000,
                    ),
                ) {
                    "The uploaded attachment settled above the IME; imeTop=$lastImeTop; " +
                        "imeWindow=$lastImeWindow; editorBounds=$lastEditorBounds; " +
                        "attachmentBounds=$lastAttachmentBounds; grants=${gallery.resolves}; " +
                        "thumbnails=${gallery.thumbnailReads}; originals=${gallery.originalReads}"
                }
            }
            device.awaitChatList(app)
            scenario.onActivity {
                val ready =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
                jobs =
                    listOfNotNull(
                        ready.composer.viewModelScope.coroutineContext[Job],
                        ready.chats.viewModelScope.coroutineContext[Job],
                        ready.forYou?.viewModelScope?.coroutineContext?.get(Job),
                    )
            }
            text(app.getString(R.string.for_you)).click()
            text(app.getString(R.string.for_you_write)).click()
            await("The uploaded draft and remote thumbnail are visible") {
                editor()?.text == gallery.draftText && gallery.first in gallery.thumbnailReads
            }
            val attachment = awaitAttachmentAboveIme(gallery.first)
            assertTrue(gallery.originalReads.isEmpty())
            attachment.click()
            await("The uploaded image preview is displayed") {
                gallery.first in gallery.originalReads &&
                    !imeInsetsVisible() &&
                    !imeWindowVisible() &&
                    device.hasObject(
                        By.pkg(app.packageName)
                            .desc(app.getString(R.string.artifact_image_actions)),
                    )
            }
            assertTrue(device.pressBack())
            await("Returning from the preview preserves the direction draft and attachment") {
                editor()?.text == gallery.draftText &&
                    device.hasObject(By.pkg(app.packageName).desc(gallery.first))
            }
            assertTrue(fixture.composer.inputs.isEmpty())
        } catch (failure: Throwable) {
            failures += failure
            try {
                takeScreenshot().writeToTestStorage("native-for-you-attachment-failure.png")
            } catch (diagnostic: Throwable) {
                failure.addSuppressed(diagnostic)
            }
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    { scenario?.close() },
                    { runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } } },
                    { runBlocking { journal.close() } },
                    { fixture.close() },
                    { cache.restore() },
                    { app.restoreApiPreferences(preferences) },
                    {
                        app.chatService = oldChats
                        app.composerService = oldComposer
                        app.forYouService = oldForYou
                        app.journalStore = oldJournal
                        auth.state.value = oldAuth
                    },
                    { check(directory.deleteRecursively()) },
                )) try {
                cleanup()
            } catch (failure: Throwable) {
                failures += failure
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
