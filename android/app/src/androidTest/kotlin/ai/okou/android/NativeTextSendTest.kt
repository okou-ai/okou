package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.core.ui.R as UiR
import android.view.KeyEvent
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeTextSendTest {
    @Test
    fun newAndExistingTextKeepNativeImeBackRecreationAndCanonicalAcceptance() =
        runNativeCase("native-text-send-failure.png") {
            val directory = tempCacheDir("text-send-native-")
            val authentication = preserveAuth()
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
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.journalStore = journal
            authentication.state.value = testAuthenticationState()
            var composerJob: Job? = null
            var listJob: Job? = null
            onCleanup {
                runBlocking {
                    withTimeout(NATIVE_WAIT_MS) {
                        composerJob?.join()
                        listJob?.join()
                    }
                }
            }
            onCleanup {
                held.countDown()
                create.countDown()
                showCreatedChat.countDown()
                followup.countDown()
            }

            val scenario = launchMain()
            fun text(value: String) = checkNotNull(device.waitObject(app.pkgText(value)))
            fun click(id: Int) {
                checkNotNull(device.waitObject(app.pkgText(id))).click()
            }
            val send = app.pkgDesc(UiR.string.composer_send).clickable(true)
            fun editor() =
                checkNotNull(
                    device.waitObject(
                        app.pkgSelector().clazz("android.widget.EditText").enabled(true),
                    ),
                )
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

            click(UiR.string.composer_new)
            scenario.onActivity {
                val ready =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
                composerJob = ready.composer.viewModelScope.coroutineContext[Job]
                listJob = ready.chats.viewModelScope.coroutineContext[Job]
            }
            editor().click()
            editor().text = "Native first message\n你好"
            awaitIme(scenario, true)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            awaitIme(scenario, false)
            assertTrue(editor().text.contains("Native first message"))
            scenario.recreate()
            assertTrue(editor().text.contains("Native first message"))
            held.countDown()
            readyToSend(ComposerTarget())
            checkNotNull(device.findObject(send)).click()
            text("Native first message\n你好")
            assertEquals(0, fixture.inputs.size)
            checkNotNull(device.waitObject(app.pkgDesc(UiR.string.okou_back))).click()
            device.awaitChatList(app)
            // Only the New chat action should carry that label before creation completes.
            assertEquals(1, device.findObjects(app.pkgText(UiR.string.composer_new)).size)
            click(UiR.string.composer_new)
            text("Native first message\n你好")
            assertEquals(0, fixture.inputs.size)
            create.countDown()
            text("New conversation")
            assertEquals(1, fixture.inputs.size)
            editor().click()
            editor().text = "Native follow-up"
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
            assertEquals("", editor().text)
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
            text(app.getString(R.string.conversation_run_queued))
            text("Native first message\n你好")
            text("Native follow-up")
            assertEquals("", editor().text)
            assertEquals(1, fixture.created.size)
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            device.awaitChatList(app)
        }
}
