package ai.okou.android.capture

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CaptureNavigation
import ai.okou.android.ChatListApiFixture
import ai.okou.android.R
import ai.okou.android.ScreenCapture
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitKeyboardFocus
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chatEventWire
import ai.okou.android.chatListRegion
import ai.okou.android.jsonBody
import ai.okou.android.pkgSelector
import ai.okou.android.pkgText
import ai.okou.android.rowEventTail
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import ai.okou.android.waitCondition
import ai.okou.android.waitGone
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun status() =
        runNativeCase("status-failure", "status-failure.xml") {
            val auth = preserveAuth()
            preserveAppState(clearPreferences = true)
            val previousService = app.chatService
            onCleanup { app.chatService = previousService }
            val fixture = ChatListApiFixture()
            onCleanup { fixture.close() }
            val tail = fixture.rowEventTail()
            val attempts = AtomicInteger()
            val clearing = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.interceptCommandPath("/api/chat-threads/$CHAT_PERSONAL/rename") { request ->
                val attempt = attempts.incrementAndGet()
                if (attempt == 1 || attempt == 4 || attempt == 6)
                    MockResponse().setResponseCode(400)
                else {
                    if (attempt == 3) {
                        clearing.countDown()
                        check(release.await(20, TimeUnit.SECONDS))
                    }
                    val body = request.jsonBody()
                    val seq = 24L + tail.size
                    tail +=
                        seq to
                            chatEventWire(
                                id = body.getValue("eventId").jsonPrimitive.content,
                                seq = seq,
                                kind = "renamed",
                                title = body.getValue("title").jsonPrimitive.content,
                            )
                    MockResponse().setResponseCode(204)
                }
            }
            app.chatService = fixture.service
            auth.state.value = testAuthenticationState(user = "status-capture")
            val scenario = launchMainAndTrackReadyJobs(releaseBeforeClose = release::countDown)
            val nav = CaptureNavigation(instrumentation)
            fun shot(file: String) {
                device.waitForIdle()
                ScreenCapture.takeScreenshot(file)
            }
            fun syncTitle(seq: Long, title: String) {
                tail +=
                    seq to
                        chatEventWire(
                            id = "000000$seq-0000-4000-8000-000000000000",
                            seq = seq,
                            kind = "renamed",
                            title = title,
                        )
                lateinit var chats: ChatListModel
                scenario.onActivity {
                    val session = ViewModelProvider(it)[SessionModel::class.java]
                    chats = checkNotNull(session.uiState.value.ready).chats
                    chats.refresh()
                }
                runBlocking {
                    withTimeout(5_000) {
                        chats.uiState.first { state ->
                            state.confirmedThreads.any {
                                it.id == CHAT_PERSONAL && it.title == title
                            }
                        }
                    }
                }
            }
            val status = app.pkgText(R.string.chat_status)
            val urgent = app.pkgText(R.string.chat_status_urgent)
            val row = app.pkgText("Personal 🇯🇵 chat")
            val saved = app.pkgText("🔥 Personal 🇯🇵 chat")
            val combined = "👩🏽‍💻 Personal 🇯🇵 chat"
            nav.reveal(chatListRegion(app).scrollable(true), app.pkgText("Personal chat"))
            syncTitle(24, combined)
            nav.await(app.pkgText(combined)).longClick()
            nav.await(status)
            shot("inbox-menu.png")
            nav.await(status).click()
            nav.await(urgent)
            shot("status.png")
            nav.await(urgent).click()
            nav.await(app.pkgText(R.string.chat_status_failed))
            shot("retry.png")
            nav.await(urgent).click()
            nav.await(saved)
            shot("saved.png")
            nav.await(saved).click()
            text("Hello history")
            desc(R.string.chat_actions).click()
            nav.await(status)
            shot("conversation-menu.png")
            nav.await(status).click()
            val clear =
                app.pkgSelector()
                    .clickable(true)
                    .hasDescendant(app.pkgText(R.string.chat_status_clear))
            nav.reveal(app.pkgSelector().scrollable(true), clear, requireFullAction = true)
            shot("selected.png")
            nav.await(clear).click()
            check(clearing.await(5, TimeUnit.SECONDS))
            syncTitle(26, "Synced chat")
            nav.await(app.pkgText(R.string.chat_status_clear))
            shot("clearing.png")
            release.countDown()
            nav.await(row)
            check(attempts.get() == 3)
            shot("cleared.png")

            val size = device.executeShellCommand("wm size")
            val density = device.executeShellCommand("wm density")
            check(size.contains("Physical size:") && density.contains("Physical density:"))
            val originalSize = Regex("Override size: (\\d+x\\d+)").find(size)?.groupValues?.get(1)
            val originalDensity =
                Regex("Override density: (\\d+)").find(density)?.groupValues?.get(1)
            onCleanup { device.executeShellCommand("wm density ${originalDensity ?: "reset"}") }
            onCleanup { device.executeShellCommand("wm size ${originalSize ?: "reset"}") }
            device.executeShellCommand("wm size 1000x1000")
            device.executeShellCommand("wm density 160")
            check(
                device.waitCondition {
                    displayWidth == 1000 &&
                        displayHeight == 1000 &&
                        app.resources.configuration.screenWidthDp >= 840
                },
            ) {
                "Expected a two-pane window"
            }
            val listRow = app.pkgText("Personal 🇯🇵 chat").hasAncestor(chatListRegion(app))
            nav.await(listRow)
            text("Hello history")
            shot("wide-inbox.png")
            nav.await(listRow).longClick()
            nav.await(status).click()
            nav.await(urgent).click()
            val errorLabel = app.pkgText(R.string.chat_status_failed)
            nav.await(errorLabel)
            shot("wide-error.png")
            device.executeShellCommand("wm size 400x800")
            check(
                device.waitCondition {
                    displayWidth == 400 &&
                        displayHeight == 800 &&
                        app.resources.configuration.screenWidthDp <= 400
                },
            ) {
                "Expected a single-pane window"
            }
            nav.await(errorLabel) { it.visibleBounds.bottom > 600 && it.visibleBounds.right <= 400 }
            shot("narrow-error.png")
            nav.await(urgent).click()
            nav.await(saved)
            check(device.waitGone(chatListRegion(app)))
            check(device.waitGone(errorLabel))
            check(attempts.get() == 5)
            shot("narrow-saved.png")

            val fontScale = device.executeShellCommand("settings get system font_scale").trim()
            onCleanup {
                if (fontScale.toFloatOrNull() == null)
                    device.executeShellCommand("settings delete system font_scale")
                else device.executeShellCommand("settings put system font_scale $fontScale")
            }
            val pasted = "\uFEFF🚀\uFEFF"
            syncTitle(29, pasted)
            nav.await(app.pkgText(pasted))
            val shipped = app.pkgText(R.string.chat_status_shipped)
            device.executeShellCommand("wm size 320x640")
            device.executeShellCommand("settings put system font_scale 2.0")
            check(
                device.waitCondition {
                    displayWidth == 320 &&
                        displayHeight == 640 &&
                        app.resources.configuration.fontScale >= 2f
                },
            )
            device.waitForIdle()
            desc(R.string.chat_actions).click()
            nav.reveal(app.pkgSelector().scrollable(true), status).click()
            // No key or scroll input in the picker before checking the selected last option.
            nav.await(shipped)
            shot("large-open.png")
            onCleanup { instrumentation.resetInTouchMode() }
            instrumentation.setInTouchMode(false)
            // Traverse the nine shortcuts from the first keyboard target.
            repeat(9) { check(device.pressDPadDown()) }
            device.waitForIdle()
            device.awaitKeyboardFocus(shipped)
            check(device.pressDPadDown())
            device.awaitKeyboardFocus(shipped)
            check(attempts.get() == 5)
            shot("large-last.png")
            check(device.pressDPadUp())
            device.awaitKeyboardFocus(app.pkgText(R.string.chat_status_watching))
            check(device.pressDPadCenter())
            nav.await(errorLabel)
            check(attempts.get() == 6)
            ScreenCapture.takeScreenshot("large-error.png")
            device.awaitKeyboardFocus(app.pkgText(R.string.chat_status_watching))
            check(device.pressDPadDown())
            device.awaitKeyboardFocus(shipped)
            shot("large-focused.png")
            check(device.waitGone(errorLabel))
            device.awaitKeyboardFocus(shipped)
            nav.await(status)
            check(attempts.get() == 6)
            shot("large-timeout.png")
        }
}
