package ai.okou.android.screenshots

import android.view.ViewConfiguration
import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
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
import ai.okou.android.TestRealtimeService
import ai.okou.android.awaitChatList
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chatEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun projectOrganization() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previousService = app.chatService
        val previousRealtime = app.realtimeService
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val realtime = TestRealtimeService()
        val cutoff = "2026-11-14T00:00:00.000Z"
        val resultAt = "2026-11-14T00:00:00.001Z"
        val between = "22222222-2222-4222-8222-222222222222"
        val research = "33333333-3333-4333-8333-333333333333"
        val archived = "77777777-7777-4777-8777-777777777777"
        val muted = "88888888-8888-4888-8888-888888888888"
        val published = CopyOnWriteArrayList<String>()
        val reject = AtomicBoolean(false)
        val newUnread = AtomicBoolean(false)

        fun label(value: String) = By.pkg(app.packageName).text(value)
        fun find(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }
        fun text(value: String) = find(label(value))
        fun gone(value: String) = check(device.wait(Until.gone(label(value)), 10_000)) {
            "Still visible: $value"
        }
        fun row(value: String) =
            checkNotNull(generateSequence(find(By.pkg(app.packageName).textStartsWith(value))) { it.parent }
                .firstOrNull { it.isClickable })
        fun filter(title: String) {
            find(By.pkg(app.packageName).desc(app.getString(R.string.chat_filter))).click()
            text(title).click()
        }
        fun waitForOrder(first: String, second: String) =
            check(device.wait(object : Condition<UiDevice, Boolean> {
                override fun apply(target: UiDevice): Boolean {
                    val a = target.findObject(label(first)) ?: return false
                    val b = target.findObject(label(second)) ?: return false
                    return a.visibleBounds.top < b.visibleBounds.top
                }
            }, 10_000) == true) { "$first did not move before $second" }

        fun awaitProjectWrites(activity: ActivityScenario<MainActivity>) {
            check(device.wait(object : Condition<UiDevice, Boolean> {
                override fun apply(target: UiDevice): Boolean {
                    var ready = false
                    activity.onActivity {
                        val list = ViewModelProvider(it)[SessionModel::class.java]
                            .uiState.value.ready?.chats?.uiState?.value
                        ready = list != null && list.projectList.canOrganize &&
                            list.projectsPhase == ChatReadPhase.Ready &&
                            list.threads.any { thread -> thread.id == CHAT_PERSONAL }
                    }
                    return ready
                }
            }, 10_000) == true) { "Project actions did not settle" }
        }

        fun project(id: String, name: String, rank: String, archived: Boolean = false) =
            """{"id":"$id","name":"$name","sortOrder":"$rank","archived":$archived,"lastArchivedAt":"$cutoff","createdAt":"$CHAT_DATE","updatedAt":"$cutoff"}"""

        fun publish(eventId: String, kind: String, extra: String) {
            published += """{"id":"$eventId","seqId":${published.size + 1},"projectId":"$CHAT_PROJECT","kind":"$kind","name":"Brand launch","createdAt":"$resultAt",$extra}"""
        }

        try {
            ChatListApiFixture().use { fixture ->
                fixture.projects = {
                    val projects = listOf(
                        project(CHAT_PROJECT, "Brand launch", "a0"),
                        project(between, "Field reports", "a1", true),
                        project(research, "Customer research", "a2"),
                    )
                    jsonResponse("""{"projects":[${projects.joinToString(",")}],"latestEventId":null,"latestSeqId":0}""")
                }
                fixture.projectEvents = { request ->
                    val since = request.requestUrl?.queryParameter("sinceSeqId")?.toInt() ?: 0
                    jsonResponse("""{"events":[${published.drop(since).joinToString(",")}],"hasMore":false}""")
                }
                fixture.events = { request ->
                    val events =
                        if (request.requestUrl?.queryParameter("sinceSeqId") == null) {
                            val launchChats = listOf(
                                chatEventWire(id = CHAT_EVENT, seq = 17, extra = ""","projectId":"$CHAT_PROJECT"""", title = "Pinned brief"),
                                chatEventWire(id = CHAT_PERSONAL, seq = 18, kind = "pinned"),
                                chatEventWire(id = CHAT_IN_PROJECT, seq = 19, thread = archived, extra = ""","projectId":"$CHAT_PROJECT"""", title = "Archived notes"),
                                chatEventWire(id = archived, seq = 20, thread = archived, kind = "archived"),
                                chatEventWire(id = muted, seq = 21, thread = muted, extra = ""","projectId":"$CHAT_PROJECT"""", title = "Social copy"),
                                chatEventWire(id = between, seq = 22, thread = muted, kind = "sort_touched", extra = ""","muted":true"""),
                                chatEventWire(id = research, seq = 23, thread = CHAT_IN_PROJECT, extra = ""","projectId":"$CHAT_PROJECT"""", title = "Prior task result"),
                            )
                            val researchChats = (1..22).map { index ->
                                val suffix = index.toString().padStart(12, '0')
                                chatEventWire(
                                    id = "74000000-0000-4000-8000-$suffix",
                                    seq = 23L + index,
                                    thread = "75000000-0000-4000-8000-$suffix",
                                    title = "Research session $index",
                                    extra = ""","projectId":"$research"""",
                                )
                            }
                            (launchChats + researchChats).joinToString(",")
                        } else ""
                    jsonResponse("""{"events":[$events],"hasMore":false}""")
                }
                fixture.indicators = {
                    val fresh = if (newUnread.get()) resultAt else CHAT_DATE
                    jsonResponse(
                        """{"threads":{"$CHAT_PERSONAL":"unread","$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_PERSONAL":"$fresh","$CHAT_IN_PROJECT":"$cutoff"}}""",
                    )
                }
                fixture.commandResponse = { request ->
                    when {
                        request.method == "PATCH" && request.path == "/api/projects/$CHAT_PROJECT" -> {
                            val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                            val isArchived = body.getValue("archived").jsonPrimitive.boolean
                            val eventId = body.getValue("eventId").jsonPrimitive.content
                            check(body.keys == setOf("eventId", "archived"))
                            publish(eventId, "renamed", """"archived":$isArchived,"lastArchivedAt":"$cutoff"""")
                            jsonResponse(project(CHAT_PROJECT, "Brand launch", "a0", isArchived))
                        }
                        request.method == "POST" && request.path == "/api/projects/$CHAT_PROJECT/reorder" -> {
                            val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                            check(body.getValue("targetId").jsonPrimitive.content == research)
                            val side = body.getValue("side").jsonPrimitive.content
                            if (reject.get()) {
                                check(side == "before")
                                MockResponse().setResponseCode(409)
                            } else {
                                val rank = when (side) {
                                    "before" -> "a0"
                                    "after" -> "a3"
                                    else -> error("Unexpected relative move: $side")
                                }
                                publish(body.getValue("eventId").jsonPrimitive.content, "sort_updated", """"sortOrder":"$rank"""")
                                MockResponse().setResponseCode(204)
                            }
                        }
                        else -> null
                    }
                }
                app.chatService = fixture.service
                app.realtimeService = realtime
                auth.state.value = testAuthenticationState(user = "project-organization-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use { activity ->
                  try {
                    device.awaitChatList(app)
                    awaitProjectWrites(activity)
                    row("Brand launch").click()
                    text("Pinned brief")
                    gone("Archived notes")
                    row("Brand launch").longClick()
                    text("Archive Project")
                    check(!row("Move Project up").isEnabled) { "Inbox first Project can move up" }
                    check(row("Move Project down").isEnabled) { "Inbox first Project cannot move down" }
                    ScreenshotCapture.capture("inbox-menu.png")
                    text("Archive Project").click()
                    gone("Brand launch")
                    awaitProjectWrites(activity)
                    filter("Archived")
                    row("Field reports")
                    text("Pinned brief")
                    text("Archived notes")
                    text("Social copy")
                    ScreenshotCapture.capture("archived.png")

                    filter("Muted")
                    find(By.pkg(app.packageName).textContains("Archived"))
                    text("Social copy")
                    gone("Pinned brief")
                    ScreenshotCapture.capture("muted.png")

                    filter("Archived")
                    row("Brand launch").longClick()
                    text("Restore Project").click()
                    gone("Pinned brief")
                    awaitProjectWrites(activity)
                    text("Archived notes")
                    text("Back to Inbox").click()
                    waitForOrder("Brand launch", "Customer research")
                    text("Pinned brief")
                    ScreenshotCapture.capture("restored.png")

                    row("Brand launch").longClick()
                    text("Move Project down").click()
                    waitForOrder("Customer research", "Brand launch")
                    awaitProjectWrites(activity)
                    text("Pinned brief")
                    ScreenshotCapture.capture("reordered.png")

                    row("Brand launch").longClick()
                    check(!row("Move Project down").isEnabled) { "Inbox last Project can move down" }
                    text("Archive Project").click()
                    gone("Brand launch")
                    awaitProjectWrites(activity)
                    filter("Unread")
                    gone("Pinned brief")
                    val recall = UUID.randomUUID().toString()
                    publish(recall, "renamed", """"archived":false,"lastArchivedAt":"$cutoff"""")
                    newUnread.set(true)
                    realtime.invalidate(ChatChanges(list = true, indicators = true))
                    text("Pinned brief")
                    gone("Prior task result")
                    ScreenshotCapture.capture("recalled.png")

                    text("Back to Inbox").click()
                    waitForOrder("Customer research", "Brand launch")
                    reject.set(true)
                    row("Brand launch").longClick()
                    text("Move Project up").click()
                    text("Could not update the Project.")
                    waitForOrder("Customer research", "Brand launch")
                    ScreenshotCapture.capture("rollback.png")

                    gone("Could not update the Project.")
                    reject.set(false)
                    row("Brand launch").longClick()
                    text("Move Project up").click()
                    waitForOrder("Brand launch", "Customer research")
                    awaitProjectWrites(activity)
                    row("Customer research").click()
                    find(By.pkg(app.packageName).textStartsWith("Research session "))
                    val listBounds = find(
                        By.pkg(app.packageName).desc(app.getString(R.string.chat_list_title)).scrollable(true)
                    ).visibleBounds
                    val rowBounds = row("Brand launch").visibleBounds
                    val x = (listBounds.left + rowBounds.left) / 2
                    val y = listBounds.top + listBounds.height() * 3 / 4
                    val slop = ViewConfiguration.get(app).scaledTouchSlop
                    val distance = rowBounds.top - listBounds.top +
                        slop + rowBounds.height() / 6
                    check(x > listBounds.left && device.swipe(x, y, x, y - distance, 18)) {
                        "Unable to scroll from ($x,$y) toward ($x,${y - distance}) in $listBounds"
                    }
                    device.waitForIdle()
                    val scrolledRow = row("Brand launch").visibleBounds
                    check(scrolledRow.top in listBounds.top..(listBounds.top + 2) &&
                        scrolledRow.height() < rowBounds.height()
                    ) {
                        "Brand launch did not become the partially visible first row: $scrolledRow / $listBounds"
                    }
                    ScreenshotCapture.capture("reorder-origin.png")

                    row("Brand launch").longClick()
                    text("Move Project down").click()
                    awaitProjectWrites(activity)
                    val revealed = row("Brand launch").visibleBounds
                    check(revealed.top > listBounds.centerY() && revealed.bottom <= listBounds.bottom) {
                        "Brand launch was not revealed near the lower edge: $revealed / $listBounds"
                    }
                    find(By.pkg(app.packageName).textStartsWith("Research session "))
                    ScreenshotCapture.capture("reorder-viewport.png")
                  } catch (failure: Throwable) {
                    runCatching { ScreenshotCapture.capture("diagnostic.png") }.onFailure(failure::addSuppressed)
                    runCatching {
                        val dump = File.createTempFile("project-organization-", ".xml", app.cacheDir)
                        try {
                            device.dumpWindowHierarchy(dump)
                            TestStorage().openOutputFile("diagnostic-hierarchy.xml").use { target ->
                                dump.inputStream().use { it.copyTo(target) }
                            }
                        } finally {
                            dump.delete()
                        }
                    }.onFailure(failure::addSuppressed)
                    throw failure
                  }
                }
            }
        } finally {
            auth.state.value = previousAuth
            app.chatService = previousService
            app.realtimeService = previousRealtime
            app.restoreApiPreferences(preferences)
            cache.restore()
        }
    }
}
