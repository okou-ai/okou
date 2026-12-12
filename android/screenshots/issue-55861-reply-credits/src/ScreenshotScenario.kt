package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConversationUsageApiFixture
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.HISTORY_RUN
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.USAGE_REPLY
import ai.okou.android.auth.SessionModel
import ai.okou.android.chatListRegion
import ai.okou.android.historyEventWire
import ai.okou.android.testAuthenticationState
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun replyUsage() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val nav = ScreenshotNavigation(instrumentation)
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previousService = app.chatService
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = ChatListApiFixture()
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        val usage = ConversationUsageApiFixture(fixture)
        // One batch resolves both rows. Only HISTORY_RUN has a total in the HTTP fixture.
        val emptyRun = "61385000-0000-4000-8000-000000000001"
        val emptyReply = "The summary is ready."
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    "51385000-0000-4000-8000-000000000011",
                    1,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Summarize the changes"}]}}""",
                    run = emptyRun,
                ),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000012",
                    2,
                    payload = """{"content":"$emptyReply"}""",
                    run = emptyRun,
                ),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000013",
                    3,
                    type = "run.completed",
                    payload = "null",
                    run = emptyRun,
                ),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000014",
                    4,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Review the release checklist"}]}}""",
                ),
                historyEventWire(
                    "51385000-0000-4000-8000-000000000015",
                    5,
                    payload = """{"content":"$USAGE_REPLY"}""",
                ),
                historyEventWire(HISTORY_LAST_EVENT, 6, type = "run.completed", payload = "null"),
            ),
        )
        usage.beforeUsage = {
            requested.countDown()
            check(release.await(25, TimeUnit.SECONDS))
        }
        val failures = mutableListOf<Throwable>()
        var scenario: ActivityScenario<MainActivity>? = null
        var chatJob: Job? = null
        try {
            app.chatService = fixture.service
            auth.state.value = testAuthenticationState()
            scenario = ActivityScenario.launch(MainActivity::class.java)
            val list = chatListRegion(app)
            nav.await(list)
            val label = By.pkg(app.packageName).text("Personal chat")
            val item = nav.reveal(list, label)
            val action =
                if (item.isClickable) label
                else By.pkg(app.packageName).clickable(true).hasDescendant(label)
            nav.reveal(list, action, requireFullAction = true).click()
            nav.await(By.pkg(app.packageName).textContains(USAGE_REPLY))
            nav.await(By.pkg(app.packageName).textContains(emptyReply))
            nav.await(
                By.pkg(app.packageName)
                    .descContains(app.getString(R.string.conversation_share_reply)),
            )
            check(requested.await(10, TimeUnit.SECONDS))
            check(usage.reads.first().chatEventIds?.toSet() == setOf(emptyRun, HISTORY_RUN))
            val credit =
                By.pkg(app.packageName)
                    .descContains(app.getString(R.string.conversation_credit_usage))
            check(!device.wait(Until.hasObject(credit), 500))
            ScreenshotCapture.capture("pending.png")
            release.countDown()
            nav.await(credit)
            device.waitForIdle(2000)
            ScreenshotCapture.capture("settled.png")
        } catch (error: Throwable) {
            failures.add(error)
            runCatching { ScreenshotCapture.capture("failure.png") }
            runCatching { device.dumpWindowHierarchy(System.out) }
        } finally {
            release.countDown()
            for (cleanup in
                listOf<() -> Unit>(
                    {
                        scenario?.onActivity { activity ->
                            chatJob =
                                ViewModelProvider(activity)[SessionModel::class.java]
                                    .uiState
                                    .value
                                    .ready
                                    ?.chats
                                    ?.viewModelScope
                                    ?.coroutineContext
                                    ?.get(Job)
                        }
                    },
                    { scenario?.close() },
                    { runBlocking { withTimeout(10_000) { chatJob?.join() } } },
                    { fixture.close() },
                    { cache.restore() },
                    { app.restoreApiPreferences(preferences) },
                    { app.chatService = previousService },
                    { auth.state.value = previousAuth },
                )) {
                try {
                    cleanup()
                } catch (error: Throwable) {
                    failures.add(error)
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
