package ai.okou.android

import ai.okou.android.chat.ChatReadPhase
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatListProjectOrganizationRootTest : ChatListRootTestFixture() {
    @Test
    fun sideEffectFreeArchiveAndRestoreKeepExpansionAndReturnFocusToTheList() = withKeyboard {
        val app = compose.activity.application as ChatListApplication
        val fixture = app.fixture
        val writes = CopyOnWriteArrayList<JsonObject>()
        val events = projectTail(fixture)
        fixture.commandResponse = { request ->
            if (request.method == "PATCH" && request.path == "/api/projects/$CHAT_PROJECT") {
                val body = request.jsonCommandBody()
                writes += body
                val archived = body.getValue("archived").jsonPrimitive.boolean
                val eventId = body.getValue("eventId").jsonPrimitive.content
                events +=
                    projectEvent(
                        eventId,
                        writes.size.toLong(),
                        CHAT_PROJECT,
                        "Research",
                        "renamed",
                        ""","archived":$archived,"lastArchivedAt":"$CHAT_DATE"""",
                    )
                jsonResponse(project(CHAT_PROJECT, "Research", "a0", archived))
            } else null
        }
        val archivedChat = "99999999-9999-4999-8999-999999999999"
        fixture.events = { request ->
            val events =
                if (request.requestUrl?.queryParameter("sinceSeqId") == null) {
                    listOf(
                            chatEventWire(
                                extra = ""","projectId":"$CHAT_PROJECT"""",
                                title = "Pinned chat",
                            ),
                            chatEventWire(id = CHAT_PERSONAL, seq = 18, kind = "pinned"),
                            chatEventWire(
                                id = CHAT_IN_PROJECT,
                                seq = 19,
                                thread = archivedChat,
                                extra = ""","projectId":"$CHAT_PROJECT"""",
                                title = "Archived chat",
                            ),
                            chatEventWire(
                                id = archivedChat,
                                seq = 20,
                                thread = archivedChat,
                                kind = "archived",
                            ),
                        )
                        .joinToString(",")
                } else ""
            jsonResponse("""{"events":[$events],"hasMore":false}""")
        }
        app.responseGate.countDown()
        compose.waitUntil(10_000) {
            val state = currentList() ?: return@waitUntil false
            state.projectList.canOrganize(CHAT_PROJECT) &&
                state.projectsPhase == ChatReadPhase.Ready &&
                state.threads.any { it.id == CHAT_PERSONAL } &&
                state.threads.any { it.id == archivedChat }
        }
        setResearchExpanded(true)
        val before = checkNotNull(currentList()).threads
        assertTrue(before.first { it.id == CHAT_PERSONAL }.pinnedAt != null)
        assertTrue(before.first { it.id == archivedChat }.archived)
        compose.onNodeWithText("Pinned chat").assertIsDisplayed()
        compose.onNodeWithText("Archived chat").assertDoesNotExist()

        openProjectMenu("Research")
        compose.onNodeWithText("Archive Project").performClick()
        compose.waitUntil(10_000) {
            currentList()?.projectList?.let {
                !it.organizing && it.rows.single().archived == true
            } == true
        }
        compose.onNodeWithText("Research").assertDoesNotExist()
        compose.onNodeWithTag("chat_list").assertIsFocused()
        assertEquals(before, currentList()?.threads)

        compose.onNodeWithContentDescription("Filter").performClick()
        compose.onNodeWithText("Archived").performClick()
        compose.onNodeWithText("Pinned chat").assertIsDisplayed()
        compose.onNodeWithText("Archived chat").assertIsDisplayed()
        openProjectMenu("Research")
        compose.onNodeWithText("Move Project up").assertDoesNotExist()
        compose.onNodeWithText("Restore Project").performClick()
        compose.waitUntil(10_000) {
            currentList()?.projectList?.let {
                !it.organizing && it.rows.single().archived == false
            } == true
        }
        compose.onNodeWithText("Pinned chat").assertDoesNotExist()
        compose.onNodeWithText("Archived chat").assertIsDisplayed()
        compose.onNodeWithText("Back to Inbox").performClick()
        compose.onNodeWithText("Pinned chat").assertIsDisplayed()
        compose.onNodeWithText("Archived chat").assertDoesNotExist()
        assertEquals(before, currentList()?.threads)
        assertEquals(
            listOf(true, false),
            writes.map { it.getValue("archived").jsonPrimitive.boolean },
        )
        writes.forEach {
            assertEquals(setOf("archived", "eventId"), it.keys)
            assertEquals(7, UUID.fromString(it.getValue("eventId").jsonPrimitive.content).version())
        }
    }

    @Test
    fun inboxMovesPastArchivedProjectsAndRejectionRollsBackWithListFeedback() = withKeyboard {
        val app = compose.activity.application as ChatListApplication
        val fixture = app.fixture
        val hidden = "22222222-2222-4222-8222-222222222222"
        val second = "33333333-3333-4333-8333-333333333333"
        fixture.projects = {
            val projects =
                listOf(
                    project(CHAT_PROJECT, "Research", "a0"),
                    project(hidden, "Hidden project", "a1", archived = true),
                    project(second, "Operations", "a2"),
                )
            jsonResponse(
                """{"projects":[${projects.joinToString(",")}],"latestEventId":null,"latestSeqId":0}""",
            )
        }
        val writes = CopyOnWriteArrayList<JsonObject>()
        val events = projectTail(fixture)
        val releaseRejection = CountDownLatch(1)
        fixture.commandResponse = { request ->
            if (request.method == "POST" && request.path == "/api/projects/$CHAT_PROJECT/reorder") {
                val body = request.jsonCommandBody()
                writes += body
                if (writes.size == 1) {
                    val eventId = body.getValue("eventId").jsonPrimitive.content
                    events +=
                        projectEvent(
                            eventId,
                            1,
                            CHAT_PROJECT,
                            "Research",
                            "sort_updated",
                            ""","sortOrder":"a3"""",
                        )
                    MockResponse().setResponseCode(204)
                } else {
                    check(releaseRejection.await(10, TimeUnit.SECONDS))
                    MockResponse().setResponseCode(409)
                }
            } else null
        }
        app.responseGate.countDown()
        compose.waitUntil(10_000) { currentList()?.projectsPhase == ChatReadPhase.Ready }
        val research = compose.onNodeWithText("Research")
        val operations = compose.onNodeWithText("Operations")

        openProjectMenu("Research")
        compose.onNodeWithText("Move Project up").assertIsNotEnabled()
        compose.onNodeWithText("Move Project down").performClick()
        compose.waitUntil(10_000) {
            currentList()?.projectList?.let {
                !it.organizing &&
                    it.rows.map { project -> project.id } == listOf(hidden, second, CHAT_PROJECT)
            } == true
        }
        research.assertIsFocused()
        assertTrue(
            operations.getUnclippedBoundsInRoot().top < research.getUnclippedBoundsInRoot().top,
        )
        openProjectMenu("Research")
        compose.onNodeWithText("Move Project down").assertIsNotEnabled()
        try {
            compose.onNodeWithText("Move Project up").performClick()
            compose.waitUntil(10_000) { writes.size == 2 }
            research.assertIsFocused()
            assertTrue(
                research.getUnclippedBoundsInRoot().top < operations.getUnclippedBoundsInRoot().top,
            )
        } finally {
            releaseRejection.countDown()
        }
        compose.waitUntilExactlyOneExists(hasText("Couldn’t update the Project."), 10_000)
        research.assertIsFocused()
        assertTrue(
            operations.getUnclippedBoundsInRoot().top < research.getUnclippedBoundsInRoot().top,
        )
        assertEquals(
            listOf("after", "before"),
            writes.map { it.getValue("side").jsonPrimitive.content },
        )
        writes.forEach {
            assertEquals(setOf("eventId", "targetId", "side"), it.keys)
            assertEquals(second, it.getValue("targetId").jsonPrimitive.content)
        }
    }

    @Test
    fun movingPastAnExpandedProjectRevealsTheMovedHeaderAtTheViewportEdge() =
        assertProjectRevealedAfterMove(startAtProject = false)

    @Test
    fun movingTheFirstVisibleProjectRevealsItAtTheViewportEdge() =
        assertProjectRevealedAfterMove(startAtProject = true)

    private fun assertProjectRevealedAfterMove(startAtProject: Boolean) = withKeyboard {
        val app = compose.activity.application as ChatListApplication
        val fixture = app.fixture
        val operations = "33333333-3333-4333-8333-333333333333"
        fixture.projects = {
            val projects =
                listOf(
                    project(CHAT_PROJECT, "Research", "a0"),
                    project(operations, "Operations", "a1"),
                ) +
                    (1..16).map { index ->
                        val suffix = index.toString().padStart(12, '0')
                        project(
                            "73000000-0000-4000-8000-$suffix",
                            "Other project $index",
                            "b$suffix",
                        )
                    }
            jsonResponse(
                """{"projects":[${projects.joinToString(",")}],"latestEventId":null,"latestSeqId":0}""",
            )
        }
        val children =
            (1..16).joinToString(",") { index ->
                val suffix = index.toString().padStart(12, '0')
                chatEventWire(
                    id = "71000000-0000-4000-8000-$suffix",
                    seq = index.toLong(),
                    thread = "72000000-0000-4000-8000-$suffix",
                    title = "Operations chat $index",
                    extra = ""","projectId":"$operations"""",
                )
            }
        fixture.events = { request ->
            val rows =
                if (request.requestUrl?.queryParameter("sinceSeqId") == null) children else ""
            jsonResponse("""{"events":[$rows],"hasMore":false}""")
        }
        val events = projectTail(fixture)
        fixture.commandResponse = { request ->
            if (request.method == "POST" && request.path == "/api/projects/$CHAT_PROJECT/reorder") {
                val body = request.jsonCommandBody()
                val id = body.getValue("eventId").jsonPrimitive.content
                val sortOrder =
                    if (body.getValue("side").jsonPrimitive.content == "after") "a2" else "a0"
                events +=
                    projectEvent(
                        id,
                        events.size + 1L,
                        CHAT_PROJECT,
                        "Research",
                        "sort_updated",
                        ""","sortOrder":"$sortOrder"""",
                    )
                MockResponse().setResponseCode(204)
            } else null
        }
        app.responseGate.countDown()
        awaitListAndNames()
        compose.waitUntil(10_000) { currentList()?.projectList?.canOrganize(CHAT_PROJECT) == true }
        compose.onNodeWithText("Operations").performSemanticsAction(SemanticsActions.Expand)
        compose.onNodeWithText("Operations chat 16").assertIsDisplayed()
        val rows = compose.onNodeWithTag("chat_list")
        if (startAtProject) {
            rows.performScrollToIndex(1)
            val firstRow = compose.onNodeWithText("Research").getUnclippedBoundsInRoot()
            assertEquals(rows.getUnclippedBoundsInRoot().top, firstRow.top)
        }
        openProjectMenu("Research")
        compose.onNodeWithText("Move Project down").performClick()
        compose.waitUntil(10_000) {
            currentList()?.projectList?.let {
                !it.organizing && it.rows.first().id == operations
            } == true
        }

        val research = compose.onNodeWithText("Research").assertIsDisplayed().assertIsFocused()
        val row = research.getUnclippedBoundsInRoot()
        val list = rows.getUnclippedBoundsInRoot()
        assertTrue(
            "Moved header should stay near the bottom of the viewport",
            row.top > (list.top + list.bottom) / 2,
        )
        assertTrue(row.bottom <= list.bottom)

        openProjectMenu("Research")
        compose.onNodeWithText("Move Project up").performClick()
        compose.waitUntil(10_000) {
            currentList()?.projectList?.let {
                !it.organizing && it.rows.first().id == CHAT_PROJECT
            } == true
        }
        val movedBack = research.assertIsDisplayed().assertIsFocused().getUnclippedBoundsInRoot()
        assertTrue(movedBack.top < (list.top + list.bottom) / 2)
        assertTrue(movedBack.top >= list.top)
    }

    @Test
    fun pendingArchiveKeepsThePreviousUnreadOutOfTheProjectSummary() {
        val app = compose.activity.application as ChatListApplication
        val fixture = app.fixture
        val requested = CountDownLatch(1)
        val commit = CountDownLatch(1)
        val events = projectTail(fixture)
        fixture.commandResponse = { request ->
            if (request.method == "PATCH" && request.path == "/api/projects/$CHAT_PROJECT") {
                requested.countDown()
                check(commit.await(10, TimeUnit.SECONDS))
                val id = request.jsonCommandBody().getValue("eventId").jsonPrimitive.content
                events +=
                    projectEvent(
                        id,
                        1,
                        CHAT_PROJECT,
                        "Research",
                        "renamed",
                        ""","archived":true,"lastArchivedAt":"$CHAT_DATE"""",
                    )
                jsonResponse(project(CHAT_PROJECT, "Research", "a0", archived = true))
            } else null
        }
        try {
            app.responseGate.countDown()
            awaitListAndNames()
            compose.waitUntil(10_000) {
                currentList()?.projectList?.canOrganize(CHAT_PROJECT) == true
            }
            val research = compose.onNodeWithText("Research")
            research.assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Unread 1"),
            )
            research.performSemanticsAction(SemanticsActions.OnLongClick)
            compose.onNodeWithText("Archive Project").performClick()
            compose.waitUntil(10_000) { requested.count == 0L }

            compose.onNodeWithContentDescription("Filter").performClick()
            compose.onNodeWithText("Archived").performClick()
            research
                .assertIsDisplayed()
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
            research.performSemanticsAction(SemanticsActions.Expand)
            compose
                .onNodeWithText("Project chat")
                .assert(
                    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Unread"),
                )
        } finally {
            commit.countDown()
        }
    }

    private fun withKeyboard(test: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            test()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    private fun openProjectMenu(name: String) {
        val row = compose.onNodeWithText(name)
        row.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        row.performKeyInput { pressKey(Key.Menu) }
    }

    private fun projectTail(fixture: ChatListApiFixture): MutableList<String> {
        val events = CopyOnWriteArrayList<String>()
        fixture.projectEvents = { request ->
            val since = request.requestUrl?.queryParameter("sinceSeqId")?.toInt() ?: 0
            jsonResponse("""{"events":[${events.drop(since).joinToString(",")}],"hasMore":false}""")
        }
        return events
    }

    private fun project(id: String, name: String, rank: String, archived: Boolean = false) =
        """{"id":"$id","name":"$name","sortOrder":"$rank","archived":$archived,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}"""

    private fun projectEvent(
        id: String,
        seq: Long,
        project: String,
        name: String,
        kind: String,
        metadata: String,
    ) =
        """{"id":"$id","seqId":$seq,"projectId":"$project","kind":"$kind","name":"$name","createdAt":"$CHAT_DATE"$metadata}"""
}
