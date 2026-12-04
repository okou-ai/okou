package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ComposerApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.testAuthenticationState
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.nio.file.Files
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun captureComposerSpacing() {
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
            Files.createTempDirectory(app.cacheDir.toPath(), "composer-spacing-").toFile()
        val journal = ComposerJournalStore(app, directory)
        val fixture = ComposerApiFixture()
        fixture.drafts["/api/chat-threads/$CHAT_PERSONAL/draft"] =
            plainDraftDocument(
                "Summarize these files",
                listOf(
                    ChatAttachmentReference(
                        "11111111-2222-4333-8444-555555555555",
                        "Launch plan.pdf",
                        "application/pdf",
                        2048,
                        "https://example.com/launch.pdf",
                    ),
                    ChatAttachmentReference(
                        "22222222-2222-4333-8444-555555555555",
                        "Research notes.txt",
                        "text/plain",
                        512,
                        "https://example.com/notes.txt",
                    ),
                ),
            )
        app.chatService = fixture.service
        app.composerService = fixture.service
        app.journalStore = journal
        auth.state.value = testAuthenticationState()
        val device = UiDevice.getInstance(instrumentation)
        var scenario: ActivityScenario<MainActivity>? = null
        var composerJob: Job? = null
        var listJob: Job? = null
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
            text(app.getString(R.string.composer_new)).click()
            scenario.onActivity {
                val ready =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
                composerJob = ready.composer.viewModelScope.coroutineContext[Job]
                listJob = ready.chats.viewModelScope.coroutineContext[Job]
            }
            editor()
            ScreenshotCapture.capture("new-chat.png")
            editor().click()
            editor().text = "Review the launch plan\nand suggest the next steps."
            await("IME is visible with the multiline draft") {
                var visible = false
                checkNotNull(scenario).onActivity {
                    visible =
                        ViewCompat.getRootWindowInsets(it.window.decorView)
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                visible && editor().text.contains("next steps")
            }
            ScreenshotCapture.capture("multiline-ime.png")
            check(device.pressBack())
            await("IME is dismissed") {
                var visible = false
                checkNotNull(scenario).onActivity {
                    visible =
                        ViewCompat.getRootWindowInsets(it.window.decorView)
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                !visible
            }
            check(device.pressBack())
            device.awaitChatList(app)
            text("Personal chat").click()
            await("Both inline attachments have loaded") {
                device.hasObject(By.pkg(app.packageName).desc("Launch plan.pdf")) &&
                    editor().text == "Summarize these files"
            }
            ScreenshotCapture.capture("inline-attachments.png")
            checkNotNull(
                    device.wait(
                        Until.findObject(
                            By.pkg(app.packageName)
                                .desc(app.getString(R.string.chat_options_title)),
                        ),
                        10_000,
                    ),
                )
                .click()
            text(app.getString(R.string.chat_options_title))
            ScreenshotCapture.capture("chat-options.png")
        } catch (failure: Throwable) {
            failures += failure
            try {
                ScreenshotCapture.capture("failure.png")
            } catch (diagnostic: Throwable) {
                failure.addSuppressed(diagnostic)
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
            } catch (failure: Throwable) {
                failures += failure
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
