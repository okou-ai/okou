package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.core.ui.R as UiR
import android.view.KeyEvent
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Job
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeTextSendTest {
    @Test
    fun newAndExistingTextKeepNativeImeBackRecreationAndCanonicalAcceptance() =
        runNativeCase("native-text-send-failure.png") {
            val authentication = preserveAuth()
            preserveAppState()
            val fixture = autoClose(ComposerApiFixture())
            val journal = createJournal("text-send-native-")
            val held = CountDownLatch(1)
            val create = CountDownLatch(1)
            val showCreatedChat = CountDownLatch(1)
            val followup = CountDownLatch(1)
            fixture.beforeContextReturn = { held.await() }
            fixture.beforeCreateReturn = { create.await() }
            // Hold the list response until the atomic first input has been recorded.
            fixture.beforeListReturn = { containsCreatedChat ->
                if (containsCreatedChat) showCreatedChat.await()
            }
            fixture.beforeSendReturn = showCreatedChat::countDown
            replace(app::chatService, fixture.service)
            replace(app::composerService, fixture.service)
            replace(app::journalStore, journal)
            authentication.state.value = testAuthenticationState()
            val scenario =
                launchMainAndTrackReadyJobs(
                    readyJobs = { ready ->
                        listOf(
                            ready.composer.viewModelScope.coroutineContext[Job],
                            ready.chats.viewModelScope.coroutineContext[Job],
                        )
                    },
                    releaseBeforeClose = {
                        held.countDown()
                        create.countDown()
                        showCreatedChat.countDown()
                        followup.countDown()
                    },
                )
            val send = app.pkgDesc(UiR.string.composer_send).clickable(true)
            fun activeEditor() = editor(enabled = true)
            fun readyToSend(target: ComposerTarget) {
                assertTrue(
                    device.waitCondition {
                        var ready = false
                        scenario.onActivity {
                            ready =
                                ViewModelProvider(it)[SessionModel::class.java]
                                    .uiState
                                    .value
                                    .ready
                                    ?.composer
                                    ?.uiState
                                    ?.value
                                    ?.canSend(target) == true
                        }
                        ready && findObject(send)?.isEnabled == true
                    },
                )
            }

            text(R.string.chat_new_message).click()
            activeEditor().click()
            activeEditor().text = "Native first message\n你好"
            awaitIme(scenario, true)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            awaitIme(scenario, false)
            assertTrue(activeEditor().text.contains("Native first message"))
            scenario.recreate()
            assertTrue(activeEditor().text.contains("Native first message"))
            held.countDown()
            readyToSend(ComposerTarget())
            checkNotNull(device.findObject(send)).click()
            text("Native first message\n你好")
            assertEquals(0, fixture.inputs.size)
            desc(UiR.string.okou_back).click()
            device.awaitChatList(app)
            // No row may stand in for the chat, untitled, before its creation completes.
            assertEquals(1, device.findObjects(app.pkgText(R.string.chat_new_message)).size)
            assertFalse(device.hasObject(app.pkgText(UiR.string.composer_new)))
            text(R.string.chat_new_message).click()
            text("Native first message\n你好")
            assertEquals(0, fixture.inputs.size)
            create.countDown()
            text("New conversation")
            assertEquals(1, fixture.inputs.size)
            activeEditor().click()
            activeEditor().text = "Native follow-up"
            awaitIme(scenario, true)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            awaitIme(scenario, false)
            val createdTarget =
                ComposerTarget(
                    checkNotNull(fixture.created.single()["clientThreadId"]).jsonPrimitive.content,
                )
            readyToSend(createdTarget)
            fixture.beforeSendReturn = { followup.await() }
            checkNotNull(device.findObject(send)).click()
            text("Native follow-up")
            assertEquals("", activeEditor().text)
            followup.countDown()
            assertTrue(device.waitCondition { fixture.inputs.size == 2 })
            val eventId =
                fixture.inputs.entries
                    .single {
                        it.value.getValue("prompt").jsonPrimitive.content == "Native follow-up"
                    }
                    .key
            assertTrue(
                device.waitCondition {
                    var accepted = false
                    scenario.onActivity {
                        val state =
                            ViewModelProvider(it)[SessionModel::class.java]
                                .uiState
                                .value
                                .ready
                                ?.composer
                                ?.uiState
                                ?.value
                        accepted = state?.entry(createdTarget)?.receipt?.eventId == eventId
                    }
                    accepted
                },
            )
            text(R.string.conversation_run_queued)
            text("Native first message\n你好")
            text("Native follow-up")
            assertEquals("", activeEditor().text)
            assertEquals(1, fixture.created.size)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            device.awaitChatList(app)
        }
}
