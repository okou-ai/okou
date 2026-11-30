package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.ConfirmedArtifactCatalog
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.HistoryCheckpoint
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.historyEventWire
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.graphics.Rect
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun cachedConversationAndResourcesKeepTheirBoundsDuringRefresh() {
        val releaseHistory = CountDownLatch(1)
        val releaseResources = CountDownLatch(1)
        val historyRequested = CountDownLatch(1)
        val resourcesRequested = CountDownLatch(1)
        val reply = "The launch checklist is ready for review."
        withChat(running = false, reply = reply) { ui, fixture, artifacts ->
            val history = fixture.historyRows
            fixture.historyRows = { request ->
                if (request.requestUrl?.pathSegments?.getOrNull(2) == CHAT_PERSONAL) {
                    historyRequested.countDown()
                    check(releaseHistory.await(12, TimeUnit.SECONDS))
                }
                history(request)
            }
            artifacts.beforeCatalog = {
                resourcesRequested.countDown()
                check(releaseResources.await(12, TimeUnit.SECONDS))
            }
            try {
                ui.open(artifacts.sourceTitle)
                val historyProgress = ui.description(R.string.history_syncing)
                val replyText = ui.text(reply)
                val composer = By.pkg(ui.app.packageName).clazz("android.widget.EditText")
                val replyBounds = ui.bounds(replyText)
                val composerBounds = ui.bounds(composer)
                check(historyRequested.await(5, TimeUnit.SECONDS))
                ui.requireOverlay(historyProgress, replyText)
                ScreenshotCapture.capture("01-history-refreshing.png")

                releaseHistory.countDown()
                ui.awaitGone(historyProgress)
                check(ui.bounds(replyText) == replyBounds)
                check(ui.bounds(composer) == composerBounds)
                ScreenshotCapture.capture("02-history-settled.png")

                ui.item(ui.description(R.string.chat_actions)).click()
                ui.item(ui.text(ui.app.getString(R.string.chat_resources))).click()
                val resourcesProgress = ui.description(R.string.chat_resources_syncing)
                val checklist = ui.text(artifacts.checklist.title)
                val checklistBounds = ui.bounds(checklist)
                check(resourcesRequested.await(5, TimeUnit.SECONDS))
                ui.requireOverlay(resourcesProgress, checklist)
                ScreenshotCapture.capture("03-resources-refreshing.png")

                releaseResources.countDown()
                ui.awaitGone(resourcesProgress)
                check(ui.bounds(checklist) == checklistBounds)
                ScreenshotCapture.capture("04-resources-settled.png")
            } finally {
                releaseHistory.countDown()
                releaseResources.countDown()
            }
        }
    }

    @Test
    fun runningFeedbackMakesRoomOnlyForTheThirdFailureOverride() {
        val releaseFailures = CountDownLatch(1)
        val releaseSuccess = CountDownLatch(1)
        val historyRequested = CountDownLatch(1)
        val attempts = AtomicInteger()
        withChat(running = true, reply = null) { ui, fixture, artifacts ->
            val history = fixture.historyRows
            fixture.historyRows = { request ->
                if (request.requestUrl?.pathSegments?.getOrNull(2) == CHAT_PERSONAL) {
                    historyRequested.countDown()
                    check(releaseFailures.await(12, TimeUnit.SECONDS))
                    if (attempts.incrementAndGet() <= 3) {
                        MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
                    } else {
                        check(releaseSuccess.await(12, TimeUnit.SECONDS))
                        history(request)
                    }
                } else history(request)
            }
            try {
                ui.open(artifacts.sourceTitle)
                val status = ui.text(ui.app.getString(R.string.conversation_processing))
                val statusBounds = ui.bounds(status)
                val progress = ui.description(R.string.history_syncing)
                check(historyRequested.await(5, TimeUnit.SECONDS))
                check(!ui.device.hasObject(progress))
                ScreenshotCapture.capture("05-running-stale.png")

                releaseFailures.countDown()
                ui.requireOverlay(progress, status)
                check(attempts.get() >= 3)
                check(ui.bounds(status) == statusBounds)
                ScreenshotCapture.capture("06-running-third-retry.png")
                releaseSuccess.countDown()
                ui.awaitGone(progress)
                check(ui.bounds(status) == statusBounds)
            } finally {
                releaseFailures.countDown()
                releaseSuccess.countDown()
            }
        }
    }

    private fun withChat(
        running: Boolean,
        reply: String?,
        test: (NativeView, ChatListApiFixture, ArtifactApiFixture) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val ui = NativeView(app, device)
        val authentication = app.authentication as TestAuthentication
        val oldAuth = authentication.state.value
        val oldChats = app.chatService
        val oldTheme = app.initialPreferences
        val oldPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        fun override(name: String) =
            device
                .executeShellCommand("wm $name")
                .lineSequence()
                .firstOrNull { it.startsWith("Override") }
                ?.substringAfter(": ")
                ?.trim() ?: "reset"
        val oldSize = override("size")
        val oldDensity = override("density")
        val oldFont = device.executeShellCommand("settings get system font_scale").trim()
        ChatListApiFixture().use { fixture ->
            val artifacts = ArtifactApiFixture(fixture)
            artifacts.install()
            val prompt =
                if (running) "Review the remaining launch tasks."
                else "Prepare the launch checklist."
            val input =
                historyEventWire(
                    if (running) HISTORY_LAST_EVENT else "input",
                    if (running) 37 else 17,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$prompt"}]}}""",
                )
            val rows =
                if (running) listOf(input)
                else
                    listOf(
                        input,
                        historyEventWire(
                            "output",
                            23,
                            payload = """{"content":"${checkNotNull(reply)}"}""",
                        ),
                        historyEventWire(
                            HISTORY_LAST_EVENT,
                            37,
                            type = "run.completed",
                            payload = "null",
                        ),
                    )
            fixture.setHistoryEvents(CHAT_PERSONAL, rows)
            var scenario: ActivityScenario<MainActivity>? = null
            try {
                device.executeShellCommand("wm size 412x892")
                device.executeShellCommand("wm density 160")
                device.executeShellCommand("settings put system font_scale 1.0")
                app.chatService = fixture.service
                app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.LIGHT)
                authentication.state.value = testAuthenticationState()
                scenario = ActivityScenario.launch(MainActivity::class.java)
                device.awaitChatList(app)
                ui.item(ui.text(artifacts.sourceTitle))
                lateinit var lease: ChatCacheStore.Lease
                scenario.onActivity { activity ->
                    lease =
                        checkNotNull(
                                ViewModelProvider(activity)[SessionModel::class.java]
                                    .uiState
                                    .value
                                    .ready,
                            )
                            .chats
                            .cache
                }
                runBlocking {
                    val confirmedAt = System.currentTimeMillis() - 660_000
                    val checkpoint =
                        HistoryCheckpoint(
                            CHAT_PERSONAL,
                            rows.map(HistoryEvent::decode),
                            HistoryCursor(HISTORY_LAST_EVENT, 37),
                            replaced = true,
                        )
                    lease.saveHistory(checkpoint, confirmedAt)
                    if (!running) {
                        val page =
                            fixture.service.artifacts.page(
                                ArtifactQuery(chatThreadId = CHAT_PERSONAL),
                                null,
                            )
                        lease.saveArtifactCatalog(
                            CHAT_PERSONAL,
                            ConfirmedArtifactCatalog(page, confirmedAt),
                            appendedTo = null,
                        )
                    }
                }
                test(ui, fixture, artifacts)
            } finally {
                scenario?.close()
                authentication.state.value = oldAuth
                app.chatService = oldChats
                app.initialPreferences = oldTheme
                cache.restore()
                app.restoreApiPreferences(oldPreferences)
                device.executeShellCommand("wm size $oldSize")
                device.executeShellCommand("wm density $oldDensity")
                if (oldFont == "null")
                    device.executeShellCommand("settings delete system font_scale")
                else device.executeShellCommand("settings put system font_scale $oldFont")
            }
        }
    }

    private class NativeView(val app: TestOkouApplication, val device: UiDevice) {
        fun text(value: String): BySelector = By.pkg(app.packageName).text(value)

        fun description(id: Int): BySelector = By.pkg(app.packageName).desc(app.getString(id))

        fun item(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }

        fun open(title: String) = item(text(title)).click()

        fun bounds(selector: BySelector): Rect = item(selector).visibleBounds

        fun awaitGone(selector: BySelector) {
            check(device.wait(Until.gone(selector), 10_000)) { "Still visible $selector" }
        }

        fun requireOverlay(progress: BySelector, content: BySelector) {
            val bar = bounds(progress)
            val back = bounds(description(R.string.back))
            check(
                bar.height() == 4 &&
                    bar.left == 0 &&
                    bar.right == device.displayWidth &&
                    bar.top >= back.bottom &&
                    bar.bottom <= bounds(content).top,
            ) {
                "Unexpected read overlay bounds $bar below toolbar Back $back"
            }
        }
    }
}
