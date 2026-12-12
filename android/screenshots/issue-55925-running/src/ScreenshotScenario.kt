package ai.okou.android.screenshots

import ai.okou.android.*
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.SessionModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun runningAndUnreadChats() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val navigation = ScreenshotNavigation(instrumentation)
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldService = app.chatService
        val oldPrefs = app.initialPreferences
        val stored = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        fun shell(command: String) = device.executeShellCommand(command).trim()
        val scale = shell("settings get global animator_duration_scale")
        val size = shell("wm size").substringAfter("Override size: ", "reset")
        val density = shell("wm density").substringAfter("Override density: ", "reset")
        val failures = mutableListOf<Throwable>()
        val fixture = ChatListApiFixture()
        val titles =
            listOf(
                "Project notes",
                "Travel planning",
                "Team meeting",
                "Vendor research",
                "Product brief",
                "Weekly review",
                "Launch checklist",
                "Design notes",
                "Roadmap",
                "Customer feedback",
                "Market research",
                "Interview summary",
            )
        val selected = "Weekly review"
        val rows =
            titles
                .mapIndexed { i, title ->
                    val prefix = (0x16 - i).toString(16).padStart(2, '0')
                    title to
                        when (title) {
                            selected -> CHAT_PERSONAL
                            "Project notes" -> CHAT_IN_PROJECT
                            else -> "${prefix}000000-0000-4000-8000-000000000000"
                        }
                }
                .toMap()
        rows.values.forEach { check(UUID.fromString(it).toString() == it) }
        val events =
            rows.entries
                .mapIndexed { index, (title, id) ->
                    chatEventWire(
                        id = UUID.randomUUID().toString(),
                        seq = index + 1L,
                        thread = id,
                        title = title,
                        extra =
                            if (id == CHAT_IN_PROJECT) ""","projectId":"$CHAT_PROJECT"""" else "",
                    )
                }
                .joinToString(",")
        val unread =
            listOf("Travel planning", "Launch checklist", "Market research").map {
                rows.getValue(it)
            }
        val statuses =
            rows.values.joinToString(",") { id ->
                val status = if (id in unread) "unread" else "active"
                """"$id":"$status""""
            }
        val stamps = unread.joinToString(",") { """"$it":"$CHAT_DATE"""" }
        fixture.indicators = { jsonResponse("""{"threads":{$statuses},"unreadAt":{$stamps}}""") }
        fixture.events = { request ->
            val tail = if (request.requestUrl?.queryParameter("sinceSeqId") == null) events else ""
            jsonResponse("""{"events":[$tail],"hasMore":false}""")
        }
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Summarize this week's customer feedback."}]}}""",
                ),
            ),
        )
        fun attempt(cleanup: () -> Unit) {
            try {
                cleanup()
            } catch (error: Throwable) {
                failures.add(error)
            }
        }
        try {
            app.chatService = fixture.service
            shell("wm size 1920x1800")
            shell("wm density 320")
            for (motion in listOf(1, 0)) {
                shell("settings put global animator_duration_scale $motion")
                check(
                    shell("settings get global animator_duration_scale").toFloat() ==
                        motion.toFloat(),
                )
                for (theme in listOf(UserPreferencesTheme.LIGHT, UserPreferencesTheme.DARK)) {
                    app.initialPreferences = testPreferences().copy(theme = theme)
                    auth.state.value = testAuthenticationState(user = "pulse-${UUID.randomUUID()}")
                    val name = theme.name.lowercase() + if (motion == 0) "-static" else ""
                    val scenario = ActivityScenario.launch(MainActivity::class.java)
                    var job: Job? = null
                    try {
                        val row =
                            By.pkg(app.packageName).clickable(true).hasChild(By.text(selected))
                        navigation
                            .reveal(chatListRegion(app), row, requireFullAction = true)
                            .click()
                        val activity =
                            navigation.await(
                                By.pkg(app.packageName)
                                    .text(app.getString(R.string.conversation_processing)),
                            )
                        check(
                            navigation.await(row).visibleBounds.right < activity.visibleBounds.left,
                        )
                        navigation.await(By.pkg(app.packageName).text("Research"))
                        navigation.await(By.pkg(app.packageName).text("Launch checklist"))
                        scenario.onActivity { activity ->
                            job =
                                ViewModelProvider(activity)[SessionModel::class.java]
                                    .uiState
                                    .value
                                    .ready
                                    ?.chats
                                    ?.viewModelScope
                                    ?.coroutineContext
                                    ?.get(Job)
                        }
                        ScreenshotCapture.capture("$name.png")
                    } catch (error: Throwable) {
                        attempt { takeScreenshot().writeToTestStorage("failure-$name") }
                        attempt {
                            TestStorage().openOutputFile("$name.xml").use {
                                device.dumpWindowHierarchy(it)
                            }
                        }
                        throw error
                    } finally {
                        attempt { scenario.close() }
                        attempt { runBlocking { withTimeout(10_000) { job?.join() } } }
                    }
                }
            }
        } catch (error: Throwable) {
            failures.add(0, error)
        } finally {
            attempt { fixture.close() }
            attempt { cache.restore() }
            attempt { app.restoreApiPreferences(stored) }
            attempt { app.initialPreferences = oldPrefs }
            attempt { app.chatService = oldService }
            attempt { auth.state.value = oldAuth }
            attempt { shell("wm size $size") }
            attempt { shell("wm density $density") }
            attempt {
                shell(
                    if (scale == "null") "settings delete global animator_duration_scale"
                    else "settings put global animator_duration_scale $scale",
                )
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
