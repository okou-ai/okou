package ai.okou.android

import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ProjectListUiState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatListProjectOrganizationRootTest : ChatListRootTestFixture() {
    @Test
    fun sideEffectFreeArchiveAndRestoreKeepExpansionAndReturnFocusToTheList() =
        withKeyboardMode { app ->
            val fixture = app.fixture
            val writes = CopyOnWriteArrayList<JsonObject>()
            val events = fixture.projectEventTail()
            fixture.interceptCommandPath("/api/projects/$CHAT_PROJECT", "PATCH") { request ->
                val body = request.jsonCommandBody()
                writes += body
                val archived = body.getValue("archived").jsonPrimitive.boolean
                val seq = writes.size.toLong()
                events +=
                    seq to
                        projectEventJson(
                            body.getValue("eventId").jsonPrimitive.content,
                            seq,
                            CHAT_PROJECT,
                            "renamed",
                            "Research",
                            ""","archived":$archived,"lastArchivedAt":"$CHAT_DATE"""",
                        )
                jsonResponse(projectJson(CHAT_PROJECT, "Research", "a0", archived))
            }
            val archivedChat = "99999999-9999-4999-8999-999999999999"
            fixture.setInitialEvents(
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
                ),
            )
            app.responseGate.countDown()
            waitFor {
                val state = currentList() ?: return@waitFor false
                state.projectList.canOrganize(CHAT_PROJECT) &&
                    state.projectsPhase == ChatReadPhase.Ready &&
                    state.threads.any { it.id == CHAT_PERSONAL } &&
                    state.threads.any { it.id == archivedChat }
            }
            setResearchExpanded(true)
            val before = checkNotNull(currentList()).threads
            assertTrue(before.first { it.id == CHAT_PERSONAL }.pinnedAt != null)
            assertTrue(before.first { it.id == archivedChat }.archived)
            text("Pinned chat").assertIsDisplayed()
            text("Archived chat").assertDoesNotExist()

            openProjectMenu("Research")
            text("Archive Project").performClick()
            awaitOrganizingSettled { it.rows.single().archived == true }
            text("Research").assertDoesNotExist()
            tag("chat_list").assertIsFocused()
            assertEquals(before, currentList()?.threads)

            openFilter("Archived")
            text("Pinned chat").assertIsDisplayed()
            text("Archived chat").assertIsDisplayed()
            openProjectMenu("Research")
            text("Move Project up").assertDoesNotExist()
            text("Restore Project").performClick()
            awaitOrganizingSettled { it.rows.single().archived == false }
            text("Pinned chat").assertDoesNotExist()
            text("Archived chat").assertIsDisplayed()
            text("Back to Inbox").performClick()
            text("Pinned chat").assertIsDisplayed()
            text("Archived chat").assertDoesNotExist()
            assertEquals(before, currentList()?.threads)
            assertEquals(
                listOf(true, false),
                writes.map { it.getValue("archived").jsonPrimitive.boolean },
            )
            writes.forEach {
                assertEquals(setOf("archived", "eventId"), it.keys)
                assertEquals(
                    7,
                    UUID.fromString(it.getValue("eventId").jsonPrimitive.content).version(),
                )
            }
        }

    @Test
    fun inboxMovesPastArchivedProjectsAndRejectionRollsBackWithListFeedback() =
        withKeyboardMode { app ->
            val fixture = app.fixture
            val hidden = "22222222-2222-4222-8222-222222222222"
            val second = "33333333-3333-4333-8333-333333333333"
            fixture.projects = {
                projectsSnapshotJson(
                    projectJson(CHAT_PROJECT, "Research", "a0", false),
                    projectJson(hidden, "Hidden project", "a1", true),
                    projectJson(second, "Operations", "a2", false),
                )
            }
            val writes = CopyOnWriteArrayList<JsonObject>()
            val events = fixture.projectEventTail()
            val releaseRejection = CountDownLatch(1)
            fixture.interceptCommandPath("/api/projects/$CHAT_PROJECT/reorder", "POST") { request ->
                val body = request.jsonCommandBody()
                writes += body
                if (writes.size == 1) {
                    events +=
                        1L to
                            projectEventJson(
                                body.getValue("eventId").jsonPrimitive.content,
                                1,
                                CHAT_PROJECT,
                                "sort_updated",
                                "Research",
                                ""","sortOrder":"a3"""",
                            )
                    httpStatusResponse(204)
                } else {
                    check(releaseRejection.await(10, TimeUnit.SECONDS))
                    httpStatusResponse(409)
                }
            }
            app.responseGate.countDown()
            waitFor { currentList()?.projectsPhase == ChatReadPhase.Ready }
            val research = text("Research")
            val operations = text("Operations")

            openProjectMenu("Research")
            text("Move Project up").assertIsNotEnabled()
            text("Move Project down").performClick()
            awaitOrganizingSettled {
                it.rows.map { project -> project.id } == listOf(hidden, second, CHAT_PROJECT)
            }
            research.assertIsFocused()
            assertTrue(
                operations.getUnclippedBoundsInRoot().top < research.getUnclippedBoundsInRoot().top,
            )
            openProjectMenu("Research")
            text("Move Project down").assertIsNotEnabled()
            releaseLatches(releaseRejection) {
                text("Move Project up").performClick()
                waitFor { writes.size == 2 }
                research.assertIsFocused()
                assertTrue(
                    research.getUnclippedBoundsInRoot().top <
                        operations.getUnclippedBoundsInRoot().top,
                )
            }
            waitOne(hasText("Couldn’t update the Project."))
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

    private fun assertProjectRevealedAfterMove(startAtProject: Boolean) = withKeyboardMode { app ->
        val fixture = app.fixture
        val operations = "33333333-3333-4333-8333-333333333333"
        fixture.projects = {
            val projects =
                listOf(
                    projectJson(CHAT_PROJECT, "Research", "a0", false),
                    projectJson(operations, "Operations", "a1", false),
                ) +
                    (1..16).map { index ->
                        val suffix = index.toString().padStart(12, '0')
                        projectJson(
                            "73000000-0000-4000-8000-$suffix",
                            "Other project $index",
                            "b$suffix",
                            false,
                        )
                    }
            projectsSnapshotJson(*projects.toTypedArray())
        }
        fixture.setInitialEvents(
            (1..16).map { index ->
                val suffix = index.toString().padStart(12, '0')
                chatEventWire(
                    id = "71000000-0000-4000-8000-$suffix",
                    seq = index.toLong(),
                    thread = "72000000-0000-4000-8000-$suffix",
                    title = "Operations chat $index",
                    extra = ""","projectId":"$operations"""",
                )
            },
        )
        val events = fixture.projectEventTail()
        fixture.interceptCommandPath("/api/projects/$CHAT_PROJECT/reorder", "POST") { request ->
            val body = request.jsonCommandBody()
            val seq = events.size + 1L
            val sortOrder =
                if (body.getValue("side").jsonPrimitive.content == "after") "a2" else "a0"
            events +=
                seq to
                    projectEventJson(
                        body.getValue("eventId").jsonPrimitive.content,
                        seq,
                        CHAT_PROJECT,
                        "sort_updated",
                        "Research",
                        ""","sortOrder":"$sortOrder"""",
                    )
            httpStatusResponse(204)
        }
        startList()
        waitFor { currentList()?.projectList?.canOrganize(CHAT_PROJECT) == true }
        text("Operations").performSemanticsAction(SemanticsActions.Expand)
        text("Operations chat 16").assertIsDisplayed()
        val rows = tag("chat_list")
        if (startAtProject) {
            rows.performScrollToIndex(1)
            val firstRow = text("Research").getUnclippedBoundsInRoot()
            assertEquals(rows.getUnclippedBoundsInRoot().top, firstRow.top)
        }
        openProjectMenu("Research")
        text("Move Project down").performClick()
        awaitOrganizingSettled { it.rows.first().id == operations }

        val research = text("Research").assertIsDisplayed().assertIsFocused()
        val row = research.getUnclippedBoundsInRoot()
        val list = rows.getUnclippedBoundsInRoot()
        assertTrue(
            "Moved header should stay near the bottom of the viewport",
            row.top > (list.top + list.bottom) / 2,
        )
        assertTrue(row.bottom <= list.bottom)

        openProjectMenu("Research")
        text("Move Project up").performClick()
        awaitOrganizingSettled { it.rows.first().id == CHAT_PROJECT }
        val movedBack = research.assertIsDisplayed().assertIsFocused().getUnclippedBoundsInRoot()
        assertTrue(movedBack.top < (list.top + list.bottom) / 2)
        assertTrue(movedBack.top >= list.top)
    }

    @Test
    fun pendingArchiveKeepsThePreviousUnreadOutOfTheProjectSummary() {
        val fixture = chatApp.fixture
        val requested = CountDownLatch(1)
        val commit = CountDownLatch(1)
        val events = fixture.projectEventTail()
        fixture.interceptCommandPath("/api/projects/$CHAT_PROJECT", "PATCH") { request ->
            requested.countDown()
            check(commit.await(10, TimeUnit.SECONDS))
            events +=
                1L to
                    projectEventJson(
                        request.jsonCommandBody().getValue("eventId").jsonPrimitive.content,
                        1,
                        CHAT_PROJECT,
                        "renamed",
                        "Research",
                        ""","archived":true,"lastArchivedAt":"$CHAT_DATE"""",
                    )
            jsonResponse(projectJson(CHAT_PROJECT, "Research", "a0", archived = true))
        }
        releaseLatches(commit) {
            startList()
            waitFor { currentList()?.projectList?.canOrganize(CHAT_PROJECT) == true }
            val research = text("Research")
            research.assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Unread 1"),
            )
            research.performSemanticsAction(SemanticsActions.OnLongClick)
            text("Archive Project").performClick()
            waitFor { requested.count == 0L }

            openFilter("Archived")
            research
                .assertIsDisplayed()
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
            research.performSemanticsAction(SemanticsActions.Expand)
            text("Project chat")
                .assert(
                    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Unread"),
                )
        }
    }

    @Test
    fun pendingProjectDeletionKeepsAnotherProjectsRenameAndDeleteAvailable() {
        val fixture = chatApp.fixture
        val operations = "33333333-3333-4333-8333-333333333333"
        val deleteStarted = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        val deleteHandlerExited = AtomicBoolean()
        val operationsDeleteStarted = CountDownLatch(1)
        val events = fixture.projectEventTail()
        val chatEvents = fixture.rowEventTail()
        fixture.projects = {
            projectsSnapshotJson(
                projectJson(CHAT_PROJECT, "Research", "a0", false),
                projectJson(operations, "Operations", "a1", false),
            )
        }
        fixture.interceptCommandPath("/api/projects/$CHAT_PROJECT", "DELETE") { request ->
            val eventId = request.jsonCommandBody().getValue("eventId").jsonPrimitive.content
            deleteStarted.countDown()
            try {
                check(releaseDelete.await(10, TimeUnit.SECONDS))
                events += 3L to projectEventJson(eventId, 3, CHAT_PROJECT, "deleted", "Research")
                chatEvents +=
                    24L to
                        chatEventWire(
                            id = "00000024-0000-4000-8000-000000000000",
                            seq = 24,
                            thread = CHAT_IN_PROJECT,
                            kind = "project_updated",
                            extra = ""","projectId":null""",
                        )
                httpStatusResponse(204)
            } finally {
                deleteHandlerExited.set(true)
            }
        }
        fixture.interceptCommandPath("/api/projects/$operations", "PATCH") { request ->
            val body = request.jsonCommandBody()
            val eventId = body.getValue("eventId").jsonPrimitive.content
            val name = body.getValue("name").jsonPrimitive.content
            events += 1L to projectEventJson(eventId, 1, operations, "renamed", name)
            jsonResponse(projectJson(operations, name, "a1", false))
        }
        fixture.interceptCommandPath("/api/projects/$operations", "DELETE") { request ->
            val eventId = request.jsonCommandBody().getValue("eventId").jsonPrimitive.content
            events +=
                2L to projectEventJson(eventId, 2, operations, "deleted", "Operations renamed")
            operationsDeleteStarted.countDown()
            httpStatusResponse(204)
        }

        releaseLatches(releaseDelete) {
            startList()
            confirmDelete("Research")
            waitFor { compose.runOnIdle { deleteStarted.count == 0L } }
            text("Delete Project?").assertDoesNotExist()
            text("Research").assertDoesNotExist()
            assertFalse(deleteHandlerExited.get())

            text("Operations").performTouchInput { longClick() }
            text("Rename").assertIsEnabled().performClick()
            desc("Project name").performTextReplacement("Operations renamed")
            text("Save").assertIsEnabled().performClick()
            compose.waitUntilDoesNotExist(hasContentDescription("Project name"), 10_000)
            waitOne(hasText("Operations renamed"))
            assertFalse(deleteHandlerExited.get())

            confirmDelete("Operations renamed")
            waitFor { compose.runOnIdle { operationsDeleteStarted.count == 0L } }
            waitFor { currentList()?.projectList?.pendingDeletes?.keys == setOf(CHAT_PROJECT) }
            text("Delete Project?").assertDoesNotExist()
            text("Operations renamed").assertDoesNotExist()
            assertFalse(deleteHandlerExited.get())
            assertEquals(1L, releaseDelete.count)

            releaseDelete.countDown()
            waitFor {
                val list = currentList() ?: return@waitFor false
                list.projects.isEmpty() &&
                    list.projectList.deletingProjectIds.isEmpty() &&
                    list.confirmedThreads.any { it.id == CHAT_IN_PROJECT && it.projectId == null }
            }
            assertTrue(deleteHandlerExited.get())
            text("Research").assertDoesNotExist()
            text("Operations renamed").assertDoesNotExist()
            chatRow().assertIsDisplayed()
            chatRow(CHAT_IN_PROJECT).assertIsDisplayed()
            text("Couldn’t delete the Project.").assertDoesNotExist()
        }
    }

    private fun confirmDelete(name: String) {
        text(name).performTouchInput { longClick() }
        text("Delete Project").assertIsEnabled().performClick()
        text("Delete Project").assertIsEnabled().performClick()
    }

    private fun awaitOrganizingSettled(predicate: (ProjectListUiState) -> Boolean) {
        waitFor { currentList()?.projectList?.let { !it.organizing && predicate(it) } == true }
    }

    private fun openProjectMenu(name: String) {
        val row = text(name)
        row.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        row.performKeyInput { pressKey(Key.Menu) }
    }
}
