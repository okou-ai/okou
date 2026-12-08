package ai.okou.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatListProjectMutationIsolationRootTest : ChatListRootTestFixture() {
    @Test
    fun pendingProjectDeletionKeepsAnotherProjectsRenameAndDeleteAvailable() {
        val app = compose.activity.application as ChatListApplication
        val fixture = app.fixture
        val operations = "33333333-3333-4333-8333-333333333333"
        val deleteStarted = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        val deleteHandlerExited = AtomicBoolean()
        val operationsDeleteStarted = CountDownLatch(1)
        val events = CopyOnWriteArrayList<Pair<Long, String>>()
        val chatEvents = fixture.rowEventTail()
        fixture.projects = {
            jsonResponse(
                """{"projects":[${project(CHAT_PROJECT, "Research", "a0")},${project(operations, "Operations", "a1")}],"latestEventId":null,"latestSeqId":0}""",
            )
        }
        fixture.projectEvents = { request ->
            val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLong() ?: 0
            val tail = events.filter { it.first > since }.joinToString(",") { it.second }
            jsonResponse("""{"events":[$tail],"hasMore":false}""")
        }
        fixture.commandResponse = { request ->
            when {
                request.method == "DELETE" &&
                    request.requestUrl?.encodedPath == "/api/projects/$CHAT_PROJECT" -> {
                    val eventId =
                        request.jsonCommandBody().getValue("eventId").jsonPrimitive.content
                    deleteStarted.countDown()
                    try {
                        check(releaseDelete.await(10, TimeUnit.SECONDS))
                        events +=
                            3L to projectEvent(eventId, 3, CHAT_PROJECT, "Research", "deleted")
                        chatEvents +=
                            24L to
                                chatEventWire(
                                    id = "00000024-0000-4000-8000-000000000000",
                                    seq = 24,
                                    thread = CHAT_IN_PROJECT,
                                    kind = "project_updated",
                                    extra = ""","projectId":null""",
                                )
                        MockResponse().setResponseCode(204)
                    } finally {
                        deleteHandlerExited.set(true)
                    }
                }
                request.method == "PATCH" &&
                    request.requestUrl?.encodedPath == "/api/projects/$operations" -> {
                    val body = request.jsonCommandBody()
                    val eventId = body.getValue("eventId").jsonPrimitive.content
                    val name = body.getValue("name").jsonPrimitive.content
                    events += 1L to projectEvent(eventId, 1, operations, name, "renamed")
                    jsonResponse(project(operations, name, "a1"))
                }
                request.method == "DELETE" &&
                    request.requestUrl?.encodedPath == "/api/projects/$operations" -> {
                    val eventId =
                        request.jsonCommandBody().getValue("eventId").jsonPrimitive.content
                    events +=
                        2L to projectEvent(eventId, 2, operations, "Operations renamed", "deleted")
                    operationsDeleteStarted.countDown()
                    MockResponse().setResponseCode(204)
                }
                else -> null
            }
        }

        try {
            app.responseGate.countDown()
            awaitListAndNames()
            compose.onNodeWithText("Research").performTouchInput { longClick() }
            compose.onNodeWithText("Delete Project").assertIsEnabled().performClick()
            compose.onNodeWithText("Delete Project").assertIsEnabled().performClick()
            compose.waitUntil(10_000) { compose.runOnIdle { deleteStarted.count == 0L } }
            compose.onNodeWithText("Delete Project?").assertDoesNotExist()
            compose.onNodeWithText("Research").assertDoesNotExist()
            assertFalse(deleteHandlerExited.get())

            compose.onNodeWithText("Operations").performTouchInput { longClick() }
            compose.onNodeWithText("Rename").assertIsEnabled().performClick()
            val editor = compose.onNodeWithContentDescription("Project name")
            editor.performTextReplacement("Operations renamed")
            compose.onNodeWithText("Save").assertIsEnabled().performClick()
            compose.waitUntilDoesNotExist(hasContentDescription("Project name"), 10_000)
            compose.waitUntilExactlyOneExists(hasText("Operations renamed"), 10_000)
            assertFalse(deleteHandlerExited.get())

            compose.onNodeWithText("Operations renamed").performTouchInput { longClick() }
            compose.onNodeWithText("Delete Project").assertIsEnabled().performClick()
            compose.onNodeWithText("Delete Project").assertIsEnabled().performClick()
            compose.waitUntil(10_000) {
                compose.runOnIdle { operationsDeleteStarted.count == 0L }
            }
            compose.waitUntil(10_000) {
                currentList()?.projectList?.pendingDeletes?.keys == setOf(CHAT_PROJECT)
            }
            compose.onNodeWithText("Delete Project?").assertDoesNotExist()
            compose.onNodeWithText("Operations renamed").assertDoesNotExist()
            assertFalse(deleteHandlerExited.get())
            assertEquals(1L, releaseDelete.count)

            releaseDelete.countDown()
            compose.waitUntil(10_000) {
                val list = currentList() ?: return@waitUntil false
                list.projects.isEmpty() &&
                    list.projectList.deletingProjectIds.isEmpty() &&
                    list.confirmedThreads.any {
                        it.id == CHAT_IN_PROJECT && it.projectId == null
                    }
            }
            assertTrue(deleteHandlerExited.get())
            compose.onNodeWithText("Research").assertDoesNotExist()
            compose.onNodeWithText("Operations renamed").assertDoesNotExist()
            compose.onNodeWithTag("chat_$CHAT_PERSONAL").assertIsDisplayed()
            compose.onNodeWithTag("chat_$CHAT_IN_PROJECT").assertIsDisplayed()
            compose.onNodeWithText("Couldn’t delete the Project.").assertDoesNotExist()
        } finally {
            releaseDelete.countDown()
        }
    }

    private fun project(id: String, name: String, rank: String) =
        """{"id":"$id","name":"$name","sortOrder":"$rank","archived":false,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}"""

    private fun projectEvent(id: String, seq: Long, project: String, name: String, kind: String) =
        """{"id":"$id","seqId":$seq,"projectId":"$project","kind":"$kind","name":"$name","createdAt":"$CHAT_DATE"}"""
}
