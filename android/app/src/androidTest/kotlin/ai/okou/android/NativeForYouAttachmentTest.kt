package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.core.media.R as MediaR
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.StaleObjectException
import java.nio.file.Files
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeForYouAttachmentTest {
    @Test
    fun uploadedDirectionImageLoadsItsThumbnailAndPreviewWithoutAStagedFile() =
        runNativeCase("native-for-you-attachment-failure.png") {
            val directory =
                Files.createTempDirectory(app.cacheDir.toPath(), "for-you-image-").toFile()
            onCleanup { check(directory.deleteRecursively()) }
            val auth = preserveAuth()
            val oldChats = app.chatService
            val oldComposer = app.composerService
            val oldForYou = app.forYouService
            val oldJournal = app.journalStore
            onCleanup {
                app.chatService = oldChats
                app.composerService = oldComposer
                app.forYouService = oldForYou
                app.journalStore = oldJournal
            }
            preserveAppState()
            val fixture = ForYouApiFixture()
            onCleanup { fixture.close() }
            val journal = ComposerJournalStore(app, directory)
            onCleanup { runBlocking { journal.close() } }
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
            var scenario: ActivityScenario<MainActivity>? = null
            var jobs: List<Job> = emptyList()
            onCleanup { runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } } }
            onCleanup { scenario?.close() }

            scenario = ActivityScenario.launch(MainActivity::class.java)
            var lastIme: ImeSnapshot? = null
            var tappedBounds: Rect? = null
            fun readIme(): ImeSnapshot {
                var insetsVisible = false
                var top: Int? = null
                checkNotNull(scenario).onActivity { activity ->
                    val decor = activity.window.decorView
                    val insets = ViewCompat.getRootWindowInsets(decor)
                    insetsVisible = insets?.isVisible(WindowInsetsCompat.Type.ime()) == true
                    if (insetsVisible) {
                        val bottom =
                            checkNotNull(insets).getInsets(WindowInsetsCompat.Type.ime()).bottom
                        if (bottom > 0) {
                            val location = IntArray(2)
                            decor.getLocationOnScreen(location)
                            top = location[1] + decor.height - bottom
                        }
                    }
                }
                return ImeSnapshot(
                        insetsVisible = insetsVisible,
                        top = top,
                        windowVisible =
                            instrumentation.uiAutomation.windows.any {
                                it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                            },
                    )
                    .also { lastIme = it }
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
                    device.waitCondition {
                        try {
                            condition()
                        } catch (_: StaleObjectException) {
                            false
                        }
                    },
                ) {
                    "$description; grants=${gallery.resolves}; " +
                        "thumbnails=${gallery.thumbnailReads}; originals=${gallery.originalReads}; " +
                        "ime=$lastIme; tappedBounds=$tappedBounds"
                }
            }
            fun editor() = device.findObject(app.pkgSelector().clazz("android.widget.EditText"))
            fun tapAttachmentAboveIme(filename: String) {
                val selector = app.pkgDesc(filename)
                var lastEditorBounds: Rect? = null
                var lastAttachmentBounds: Rect? = null
                check(
                    device.waitCondition {
                        val ime = readIme()
                        val top = ime.top
                        if (top == null || !ime.windowVisible) return@waitCondition false
                        clearAccessibilityCache()
                        try {
                            val editBounds = editor()?.visibleBounds
                            lastEditorBounds = editBounds
                            val attachment = findObject(selector)
                            val attachmentBounds = attachment?.visibleBounds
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
                                assertTrue(gallery.originalReads.isEmpty())
                                attachment.click()
                                tappedBounds = Rect(attachmentBounds)
                                true
                            } else false
                        } catch (_: StaleObjectException) {
                            false
                        }
                    },
                ) {
                    "The uploaded attachment settled above the IME; ime=$lastIme; " +
                        "editorBounds=$lastEditorBounds; attachmentBounds=$lastAttachmentBounds; " +
                        "grants=${gallery.resolves}; thumbnails=${gallery.thumbnailReads}; " +
                        "originals=${gallery.originalReads}"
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
            checkNotNull(device.waitObject(app.pkgText(R.string.for_you))).click()
            checkNotNull(device.waitObject(app.pkgText(R.string.for_you_write))).click()
            await("The uploaded draft and remote thumbnail are visible") {
                editor()?.text == gallery.draftText && gallery.first in gallery.thumbnailReads
            }
            tapAttachmentAboveIme(gallery.first)
            await("The uploaded image preview is displayed") {
                val ime = readIme()
                gallery.first in gallery.originalReads &&
                    !ime.insetsVisible &&
                    !ime.windowVisible &&
                    device.hasObject(app.pkgDesc(MediaR.string.artifact_image_actions))
            }
            assertTrue(device.pressBack())
            await("Returning from the preview preserves the direction draft and attachment") {
                editor()?.text == gallery.draftText && device.hasObject(app.pkgDesc(gallery.first))
            }
            assertTrue(fixture.composer.inputs.isEmpty())
        }
}

private data class ImeSnapshot(
    val insetsVisible: Boolean,
    val top: Int?,
    val windowVisible: Boolean,
)
