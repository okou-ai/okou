package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatImageGalleryFixture
import ai.okou.android.ComposerWorkflowApiFixture
import ai.okou.android.FIRST_SUGGESTION
import ai.okou.android.ForYouApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.awaitChatList
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.testAuthenticationState
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun captureForYouComposerInteractions() {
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
        val directory =
            Files.createTempDirectory(app.cacheDir.toPath(), "composer-consistency-").toFile()
        val journal = ComposerJournalStore(app, directory)
        val fixture = ForYouApiFixture()
        ComposerWorkflowApiFixture(fixture.composer)
        val gallery = ChatImageGalleryFixture(fixture.composer.chats)
        gallery.install(includeHistory = false)
        val identity =
            WorkspaceIdentity(
                ai.okou.android.BuildConfig.API_ORIGIN,
                "user-a",
                "session-a",
                "org-a",
            )
        val keys = runBlocking {
            gallery.seedDraft(
                journal,
                identity,
                ComposerTarget(suggestionId = FIRST_SUGGESTION).key,
                uploaded = true,
            )
        }
        keys.forEach { check(journal.attachmentDirectory(identity).resolve(it).delete()) }
        val submitted = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.composer.rejectSend = true
        fixture.composer.beforeSendReturn = {
            submitted.countDown()
            release.await()
        }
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
            fun await(description: String, condition: () -> Boolean) {
                check(
                    device.wait(
                        object : Condition<UiDevice, Boolean> {
                            override fun apply(device: UiDevice) = condition()
                        },
                        10_000,
                    ) == true,
                ) {
                    description
                }
            }
            fun text(value: String) =
                checkNotNull(
                    device.wait(Until.findObject(By.pkg(app.packageName).text(value)), 10_000),
                )
            fun description(value: String) =
                checkNotNull(
                    device.wait(Until.findObject(By.pkg(app.packageName).desc(value)), 10_000),
                )
            fun editor() =
                checkNotNull(
                    device.wait(
                        Until.findObject(
                            By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true),
                        ),
                        10_000,
                    ),
                )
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
            await("Remote draft thumbnails loaded") { gallery.first in gallery.thumbnailReads }
            description(gallery.first).click()
            await("The remote original is displayed") {
                gallery.first in gallery.originalReads &&
                    device.hasObject(
                        By.pkg(app.packageName)
                            .desc(app.getString(R.string.artifact_image_actions)),
                    )
            }
            ScreenshotCapture.capture("uploaded-image.png")
            check(device.pressBack())
            await("Draft survives preview return") { editor().text == gallery.draftText }
            editor().text = "/rel"
            text("/release-check")
            ScreenshotCapture.capture("workflow-suggestions.png")
            check(device.pressBack())
            description(app.getString(R.string.composer_send)).click()
            await("The send request has reached the held endpoint") { submitted.count == 0L }
            await("The frozen direction is displayed in a disabled native editor") {
                var frozen = false
                checkNotNull(scenario).onActivity {
                    val ready =
                        checkNotNull(
                            ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                        )
                    frozen =
                        ready.forYou?.state?.value?.busy == true &&
                            ready.composer.uiState.value
                                .entry(ComposerTarget(suggestionId = FIRST_SUGGESTION))
                                .pending != null
                }
                val field =
                    device.findObject(By.pkg(app.packageName).clazz("android.widget.EditText"))
                frozen && field != null && !field.isEnabled
            }
            ScreenshotCapture.capture("locked-direction.png")
            release.countDown()
            text(app.getString(R.string.composer_first_send_rejected))
            await("Editing and Chat Options recover after rejection") {
                editor().text == "/rel" &&
                    description(app.getString(R.string.chat_options_title)).isEnabled
            }
            ScreenshotCapture.capture("recovered-direction.png")
        } catch (failure: Throwable) {
            failures += failure
            try {
                ScreenshotCapture.capture("failure.png")
                TestStorage().openOutputFile("window-hierarchy.xml").use {
                    device.dumpWindowHierarchy(it)
                }
                TestStorage().openOutputFile("capture-state.txt").use {
                    it.write(
                        "submitted=${submitted.count}; sendRequests=${fixture.composer.requests.count { request -> request.requestUrl?.encodedPath == "/api/chat/events" }}"
                            .toByteArray(),
                    )
                }
            } catch (diagnostic: Throwable) {
                failure.addSuppressed(diagnostic)
            }
        } finally {
            release.countDown()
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
