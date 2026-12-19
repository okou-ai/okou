package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.chat.plainText
import ai.okou.android.core.ui.R as UiR
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeComposerDraftTest {
    @Test
    fun heldWebDraftKeepsNativeEditingAndForegroundRefreshSaveClearAndRecreation() =
        runNativeCase("native-composer-draft-failure.png") {
            val directory =
                Files.createTempDirectory(app.cacheDir.toPath(), "composer-drafts-").toFile()
            onCleanup { check(directory.deleteRecursively()) }
            val auth = preserveAuth()
            val oldChats = app.chatService
            val oldComposer = app.composerService
            val oldJournal = app.journalStore
            onCleanup {
                app.chatService = oldChats
                app.composerService = oldComposer
                app.journalStore = oldJournal
            }
            preserveAppState()
            val fixture = ComposerApiFixture()
            onCleanup { fixture.close() }
            val journal = ComposerJournalStore(app, directory)
            onCleanup { runBlocking { journal.close() } }
            val held = CountDownLatch(1)
            val requested = CountDownLatch(1)
            val path = "/api/chat-drafts/composer"
            fixture.drafts[path] = plainDraftDocument("Saved on Web")
            fixture.beforeDraftRead = {
                requested.countDown()
                held.await()
            }
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.journalStore = journal
            auth.state.value = testAuthenticationState()
            var scenario: ActivityScenario<MainActivity>? = null
            var composerJob: Job? = null
            var listJob: Job? = null
            onCleanup {
                runBlocking {
                    withTimeout(10_000) {
                        composerJob?.join()
                        listJob?.join()
                    }
                }
            }
            onCleanup { scenario?.close() }
            onCleanup { held.countDown() }

            scenario = ActivityScenario.launch(MainActivity::class.java)
            fun await(condition: () -> Boolean) = assertTrue(device.waitCondition { condition() })
            val editText = app.pkgSelector().clazz("android.widget.EditText").enabled(true)
            fun editor() = checkNotNull(device.waitObject(editText))
            checkNotNull(device.waitObject(chatListRegion(app)))
            checkNotNull(device.waitObject(app.pkgText(UiR.string.composer_new))).click()
            await { requested.count == 0L }
            scenario.onActivity {
                val ready =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
                composerJob = ready.composer.viewModelScope.coroutineContext[Job]
                listJob = ready.chats.viewModelScope.coroutineContext[Job]
            }
            val draft = "Native edit\nWhile loading"
            val emptyEditor = editor()
            val emptyHeight = emptyEditor.visibleBounds.height()
            emptyEditor.text = draft
            await {
                val edited = device.findObject(editText)
                edited?.text == draft && edited.visibleBounds.height() > emptyHeight
            }
            val heldEditor = editor().visibleBounds
            held.countDown()
            await { fixture.drafts[path]?.plainText() == draft }
            assertEquals(draft, editor().text)
            assertEquals(heldEditor, editor().visibleBounds)
            scenario.recreate()
            assertEquals(draft, editor().text)
            fixture.drafts[path] = plainDraftDocument("Updated on Web")
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            await {
                device.findObject(app.pkgSelector().clazz("android.widget.EditText"))?.text ==
                    "Updated on Web"
            }
            editor().text = ""
            await { fixture.drafts[path]?.plainText() == "" }
            assertTrue(
                fixture.requests.any { it.method == "PATCH" && it.requestUrl?.encodedPath == path },
            )
        }
}
