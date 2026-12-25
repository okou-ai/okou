package ai.okou.android

import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.chat.plainText
import ai.okou.android.feature.chatlist.R as ChatListR
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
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
            val requestGate = LatchGate()
            val path = "/api/chat-drafts/composer"
            fixture.drafts[path] = plainDraftDocument("Saved on Web")
            fixture.beforeDraftRead = {
                requestGate.hold()
            }
            replace(app::chatService, fixture.service)
            replace(app::composerService, fixture.service)
            replace(app::journalStore, journal)
            auth.state.value = testAuthenticationState()
            val scenario =
                launchMainAndTrackReadyJobs(
                    readyJobs = ::composerJobs,
                    releaseBeforeClose = requestGate.release::countDown,
                )
            fun await(condition: () -> Boolean) = device.assertEventually { condition() }
            val enabledEditText = editText(enabled = true)
            fun activeEditor() = editor(enabled = true)
            text(ChatListR.string.chat_new_message).click()
            await { requestGate.started.count == 0L }
            val draft = "Native edit\nWhile loading"
            val emptyEditor = activeEditor()
            val emptyHeight = emptyEditor.visibleBounds.height()
            emptyEditor.text = draft
            await {
                val edited = device.findObject(enabledEditText)
                edited?.text == draft && edited.visibleBounds.height() > emptyHeight
            }
            val heldEditor = activeEditor().visibleBounds
            requestGate.release.countDown()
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
