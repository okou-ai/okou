package ai.okou.android

import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.chat.plainText
import ai.okou.android.core.ui.R as UiR
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeComposerDraftTest {
    @Test
    fun heldWebDraftKeepsNativeEditingAndForegroundRefreshSaveClearAndRecreation() =
        runNativeCase("native-composer-draft-failure.png") {
            val auth = preserveAuth()
            preserveAppState()
            val fixture = autoClose(ComposerApiFixture())
            val journal = createJournal("composer-drafts-")
            val held = CountDownLatch(1)
            val requested = CountDownLatch(1)
            val path = "/api/chat-drafts/composer"
            fixture.drafts[path] = plainDraftDocument("Saved on Web")
            fixture.beforeDraftRead = {
                requested.countDown()
                held.await()
            }
            replace(app::chatService, fixture.service)
            replace(app::composerService, fixture.service)
            replace(app::journalStore, journal)
            auth.state.value = testAuthenticationState()
            val scenario =
                launchMainAndTrackReadyJobs(
                    readyJobs = { ready ->
                        listOf(
                            ready.composer.viewModelScope.coroutineContext[Job],
                            ready.chats.viewModelScope.coroutineContext[Job],
                        )
                    },
                    releaseBeforeClose = held::countDown,
                )
            fun await(condition: () -> Boolean) = assertTrue(device.waitCondition { condition() })
            val enabledEditText = editText(enabled = true)
            fun activeEditor() = editor(enabled = true)
            text(UiR.string.composer_new).click()
            await { requested.count == 0L }
            val draft = "Native edit\nWhile loading"
            val emptyEditor = activeEditor()
            val emptyHeight = emptyEditor.visibleBounds.height()
            emptyEditor.text = draft
            await {
                val edited = device.findObject(enabledEditText)
                edited?.text == draft && edited.visibleBounds.height() > emptyHeight
            }
            val heldEditor = activeEditor().visibleBounds
            held.countDown()
            await { fixture.drafts[path]?.plainText() == draft }
            assertEquals(draft, activeEditor().text)
            assertEquals(heldEditor, activeEditor().visibleBounds)
            scenario.recreate()
            assertEquals(draft, activeEditor().text)
            fixture.drafts[path] = plainDraftDocument("Updated on Web")
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            await { device.findObject(editText())?.text == "Updated on Web" }
            activeEditor().text = ""
            await { fixture.drafts[path]?.plainText() == "" }
            assertTrue(
                fixture.requests.any { it.method == "PATCH" && it.requestUrl?.encodedPath == path },
            )
        }
}
