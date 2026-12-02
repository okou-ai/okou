package ai.okou.android.screenshots

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.chatEventWire
import ai.okou.android.chatListRegion
import ai.okou.android.jsonResponse
import ai.okou.android.rowEvent
import ai.okou.android.rowEventTail
import ai.okou.android.testAuthenticationState
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

private const val RenamedChat = "Interview notes"
private const val RenamedProject = "Product research"
private const val ProjectChild = "Project chat"

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun showsConfirmedListChangesAndKeepsFailuresAndConfirmedUndo() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChat = app.chatService
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = ChatListApiFixture()
        val chatEvents = fixture.rowEventTail()
        val projectEvents = CopyOnWriteArrayList<Pair<Long, String>>()
        val deleteAttempts = CopyOnWriteArrayList<String>()
        val deleteStarted = CountDownLatch(1)
        val allowDelete = CountDownLatch(1)
        val deleteReadbackStarted = CountDownLatch(1)
        val allowDeleteReadback = CountDownLatch(1)
        val archiveStarted = CountDownLatch(1)
        val allowArchive = CountDownLatch(1)

        fun eventId(request: RecordedRequest) =
            Json.parseToJsonElement(request.body.clone().readUtf8())
                .jsonObject.getValue("eventId").jsonPrimitive.content

        fixture.projectEvents = { request ->
            val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0
            val remaining = projectEvents.filter { it.first > since }
            if (remaining.any { it.first == 2L }) {
                deleteReadbackStarted.countDown()
                check(allowDeleteReadback.await(20, TimeUnit.SECONDS))
            }
            jsonResponse("""{"events":[${remaining.joinToString(",") { it.second }}],"hasMore":false}""")
        }
        fixture.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath
            when {
                path == "/api/chat-threads/$CHAT_PERSONAL/rename" -> {
                    chatEvents += 24L to chatEventWire(
                        eventId(request), 24, CHAT_PERSONAL, kind = "renamed", title = RenamedChat,
                    )
                    MockResponse().setResponseCode(204)
                }
                request.method == "PATCH" && path == "/api/projects/$CHAT_PROJECT" -> {
                    val id = eventId(request)
                    projectEvents += 1L to
                        """{"id":"$id","seqId":1,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"$RenamedProject","createdAt":"$CHAT_DATE"}"""
                    jsonResponse(
                        """{"id":"$CHAT_PROJECT","name":"$RenamedProject","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}""",
                    )
                }
                request.method == "DELETE" && path == "/api/projects/$CHAT_PROJECT" -> {
                    val id = eventId(request)
                    deleteAttempts += id
                    if (deleteAttempts.size == 1) {
                        MockResponse().setResponseCode(409)
                    } else {
                        deleteStarted.countDown()
                        check(allowDelete.await(15, TimeUnit.SECONDS))
                        chatEvents += 25L to chatEventWire(
                            "00000025-0000-4000-8000-000000000000", 25, CHAT_IN_PROJECT,
                            kind = "project_updated", extra = ",\"projectId\":null",
                        )
                        projectEvents += 2L to
                            """{"id":"$id","seqId":2,"projectId":"$CHAT_PROJECT","kind":"deleted","name":null,"createdAt":"$CHAT_DATE"}"""
                        MockResponse().setResponseCode(204)
                    }
                }
                path == "/api/chat-threads/$CHAT_PERSONAL/archive" -> {
                    archiveStarted.countDown()
                    check(allowArchive.await(15, TimeUnit.SECONDS))
                    chatEvents += 26L to request.rowEvent(26, CHAT_PERSONAL, "archived")
                    MockResponse().setResponseCode(204)
                }
                path == "/api/chat-threads/$CHAT_PERSONAL/unarchive" -> {
                    chatEvents += 27L to request.rowEvent(27, CHAT_PERSONAL, "unarchived")
                    MockResponse().setResponseCode(204)
                }
                else -> null
            }
        }

        fun text(value: String) = By.pkg(app.packageName).text(value)
        fun find(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }
        fun find(value: String) = find(text(value))
        fun label(resource: Int) = app.getString(resource)
        fun gone(value: String) {
            check(device.wait(Until.gone(text(value)), 10_000)) { "$value is still visible" }
        }
        fun waitFor(description: String, predicate: () -> Boolean) {
            check(device.wait(object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice) = predicate()
            }, 10_000)) { description }
        }
        fun rename(previous: String, menu: String, title: String, name: String) {
            find(previous).longClick()
            find(menu).click()
            find(title)
            find(By.pkg(app.packageName).clazz("android.widget.EditText")).text = name
            find(label(R.string.chat_project_rename_save)).click()
            gone(title)
            find(text(name).hasAncestor(chatListRegion(app)))
            instrumentation.waitForIdleSync()
        }
        val delete = label(R.string.chat_project_delete)
        val deleteTitle = label(R.string.chat_project_delete_title)
        val pendingDelete = label(R.string.chat_project_delete_pending)
        val cancel = label(R.string.settings_cancel)
        fun openDelete() {
            find(RenamedProject).longClick()
            find(delete).click()
            find(deleteTitle)
        }
        fun displayOverride(setting: String) =
            device.executeShellCommand("wm $setting").lineSequence()
                .firstOrNull { it.startsWith("Override ") }
                ?.substringAfter(": ")?.trim()

        val savedSize = displayOverride("size")
        val savedDensity = displayOverride("density")
        val previousNight = device.executeShellCommand("cmd uimode night").substringAfter(':').trim()
        var scenario: ActivityScenario<MainActivity>? = null
        var chatJob: Job? = null
        val failures = mutableListOf<Throwable>()
        try {
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("wm size 412x892")
            device.executeShellCommand("cmd uimode night no")
            waitFor("Expected a 412 dp by 892 dp device") {
                device.displayWidth == 412 && device.displayHeight == 892 &&
                    app.resources.displayMetrics.densityDpi == 160
            }
            app.chatService = fixture.service
            auth.state.value = testAuthenticationState(user = "chat-list-feedback-${UUID.randomUUID()}")
            val launched = ActivityScenario.launch(MainActivity::class.java)
            scenario = launched
            device.awaitChatList(app)
            find("Research")
            lateinit var session: SessionModel
            launched.onActivity { session = ViewModelProvider(it)[SessionModel::class.java] }
            val chats = runBlocking {
                withTimeout(10_000) { checkNotNull(session.uiState.first { it.ready != null }.ready).chats }
            }
            chatJob = chats.viewModelScope.coroutineContext[Job]

            rename("Personal chat", label(R.string.chat_rename), label(R.string.chat_rename), RenamedChat)
            check(!device.hasObject(text("Chat title saved")))
            rename("Research", "Rename", label(R.string.chat_rename_project), RenamedProject)
            check(!device.hasObject(text("Project name saved")))
            if (!device.hasObject(text(ProjectChild))) find(RenamedProject).click()
            val inside = find(ProjectChild).visibleBounds
            ScreenshotCapture.capture("renamed-rows.png")

            openDelete()
            val initialConfirm = find(delete).visibleBounds
            find(delete).click()
            val error = find(label(R.string.chat_project_delete_rejected)).visibleBounds
            val restored = find(delete)
            assertEquals(initialConfirm, restored.visibleBounds)
            check(restored.isEnabled && error.bottom < initialConfirm.top)
            ScreenshotCapture.capture("delete-rejected.png")
            find(cancel).click()
            gone(deleteTitle)
            find(RenamedProject)
            find(ProjectChild)

            openDelete()
            find(delete).click()
            check(deleteStarted.await(10, TimeUnit.SECONDS))
            find(label(R.string.chat_delete_pending))
            find(cancel).click()
            gone(deleteTitle)
            find(pendingDelete)
            allowDelete.countDown()
            check(deleteReadbackStarted.await(10, TimeUnit.SECONDS))
            find(RenamedProject)
            find(pendingDelete)
            allowDeleteReadback.countDown()
            gone(RenamedProject)
            gone(pendingDelete)
            waitFor("The retained child moves to the outside row position") {
                val child = device.findObject(text(ProjectChild)) ?: return@waitFor false
                child.visibleBounds.left < inside.left
            }
            check(!device.hasObject(text("Project deleted and its chats moved outside Projects.")))
            check(chats.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }.projectId == null)
            assertEquals(2, deleteAttempts.distinct().size)
            ScreenshotCapture.capture("project-regrouped.png")

            val undoNotice = label(R.string.chat_undo_archived)
            find(RenamedChat).longClick()
            find(label(R.string.chat_archive)).click()
            check(archiveStarted.await(10, TimeUnit.SECONDS))
            gone(RenamedChat)
            check(!device.hasObject(text(undoNotice)))
            allowArchive.countDown()
            val notice = find(undoNotice)
            val undo = find(label(R.string.chat_undo))
            find(By.pkg(app.packageName).desc(label(R.string.chat_feedback_dismiss)))
            check(notice.visibleBounds.bottom < find(label(R.string.composer_new)).visibleBounds.top)
            ScreenshotCapture.capture("archive-undo.png")
            undo.click()
            find(RenamedChat)
            gone(undoNotice)
        } catch (error: Throwable) {
            failures += error
            try {
                ScreenshotCapture.capture("failure.png")
                TestStorage().openOutputFile("failure-ui.xml").use(device::dumpWindowHierarchy)
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            listOf(allowDelete, allowDeleteReadback, allowArchive).forEach { it.countDown() }
            for (cleanup in listOf<() -> Unit>(
                { scenario?.close() },
                { runBlocking { withTimeout(10_000) { chatJob?.join() } } },
                { fixture.close() },
                { cache.restore() },
                { app.restoreApiPreferences(preferences) },
                { app.chatService = oldChat },
                { auth.state.value = oldAuth },
                { device.executeShellCommand("cmd uimode night $previousNight") },
                { device.executeShellCommand("wm density ${savedDensity ?: "reset"}") },
                { device.executeShellCommand("wm size ${savedSize ?: "reset"}") },
            )) {
                try {
                    cleanup()
                } catch (error: Throwable) {
                    failures += error
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
