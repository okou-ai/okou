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
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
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
                            body.str("eventId"),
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
            text("Archive project").performClick()
            awaitOrganizingSettled { it.rows.single().archived == true }
            text("Research").assertDoesNotExist()
            tag("chat_list").assertIsFocused()
            assertEquals(before, currentList()?.threads)

            openFilter("Archived")
            text("Pinned chat").assertIsDisplayed()
            text("Archived chat").assertIsDisplayed()
            openProjectMenu("Research")
            text("Move up").assertDoesNotExist()
            text("Restore project").performClick()
            awaitOrganizingSettled { it.rows.single().archived == false }
            text("Pinned chat").assertDoesNotExist()
            text("Archived chat").assertIsDisplayed()
            text("Show all chats").performClick()
            text("Pinned chat").assertIsDisplayed()
            text("Archived chat").assertDoesNotExist()
            assertEquals(before, currentList()?.threads)
            assertEquals(
                listOf(true, false),
                writes.map { it.getValue("archived").jsonPrimitive.boolean },
            )
            writes.forEach {
                assertEquals(setOf("archived", "eventId"), it.keys)
                assertEquals(7, UUID.fromString(it.str("eventId")).version())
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
                                body.str("eventId"),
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
            text("Move up").assertIsNotEnabled()
            text("Move down").performClick()
            awaitOrganizingSettled {
                it.rows.map { project -> project.id } == listOf(hidden, second, CHAT_PROJECT)
            }
            research.assertIsFocused()
            assertTrue(operations.bounds().top < research.bounds().top)
            openProjectMenu("Research")
            text("Move down").assertIsNotEnabled()
            releaseLatches(releaseRejection) {
                text("Move up").performClick()
                waitFor { writes.size == 2 }
                research.assertIsFocused()
                assertTrue(research.bounds().top < operations.bounds().top)
            }
            waitOne(hasText("Couldn’t update the project."))
            research.assertIsFocused()
            assertTrue(operations.bounds().top < research.bounds().top)
            assertEquals(listOf("after", "before"), writes.map { it.str("side") })
            writes.forEach {
                assertEquals(setOf("eventId", "targetId", "side"), it.keys)
                assertEquals(second, it.str("targetId"))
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
            val sortOrder = if (body.str("side") == "after") "a2" else "a0"
            events +=
                seq to
                    projectEventJson(
                        body.str("eventId"),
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
            val firstRow = text("Research").bounds()
            assertEquals(rows.bounds().top, firstRow.top)
        }
        openProjectMenu("Research")
        text("Move down").performClick()
        awaitOrganizingSettled { it.rows.first().id == operations }

        val research = text("Research").assertIsDisplayed().assertIsFocused()
        val row = research.bounds()
        val list = rows.bounds()
        assertTrue(
            "Moved header should stay near the bottom of the viewport",
            row.top > (list.top + list.bottom) / 2,
        )
        assertTrue(row.bottom <= list.bottom)

        openProjectMenu("Research")
        text("Move up").performClick()
        awaitOrganizingSettled { it.rows.first().id == CHAT_PROJECT }
        val movedBack = research.assertIsDisplayed().assertIsFocused().bounds()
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
                        request.jsonCommandBody().str("eventId"),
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
            text("Archive project").performClick()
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
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun newProjectCanReceiveAnExistingChatWhenThereAreNoProjects() {
        val fixture = chatApp.fixture
        val events = fixture.rowEventTail()
        val projectId = AtomicReference<String>()
        fixture.projects = {
            jsonResponse("""{"projects":[],"latestEventId":null,"latestSeqId":0}""")
        }
        fixture.commandResponse = { request ->
            if (request.method == "POST" && request.path == "/api/projects") {
                val body = request.jsonCommandBody()
                val id = body.getValue("id").jsonPrimitive.content
                check(body.getValue("eventId").jsonPrimitive.content == id)
                check(body.getValue("fromThreadId").jsonPrimitive.content == CHAT_PERSONAL)
                check(body.getValue("name").jsonPrimitive.content == "Field notes")
                events +=
                    24L to
                        chatEventWire(
                            id = id,
                            seq = 24,
                            kind = "project_updated",
                            extra = ",\"projectId\":\"$id\"",
                        )
                projectId.set(id)
                projectReceipt(id).setResponseCode(201)
            } else null
        }
        val _ = startList()
        val chat = chatRow()
        fun openMoveCreation() {
            chat.performTouchInput { longClick() }
            text("Manage chat").performClick()
            text("Move to project").performClick()
            node(hasText("Outside projects") and hasAnyAncestor(isDialog())).assertDoesNotExist()
            node(hasText("New project") and hasAnyAncestor(isDialog())).performClick()
        }
        openMoveCreation()
        text("Cancel").performClick()
        assertEquals(null, projectId.get())
        chat.assertIsDisplayed()

        openMoveCreation()
        desc("Project name").performTextReplacement("Field notes")
        text("Create and move").performClick()
        waitFor {
            val id = projectId.get() ?: return@waitFor false
            currentList()?.confirmedThreads?.any { it.id == CHAT_PERSONAL && it.projectId == id } ==
                true
        }
        waitOne(createdProject())
        chat.assertIsDisplayed()
    }

    @Test
    fun longPressingNewChatOpensProjectCreationAndTappingStillStartsAChat() {
        startList()
        text("New Message").performTouchInput { longClick() }
        waitOne(hasContentDescription("Project name"))
        desc("Project name").assertIsFocused()
        confirmCreate().assertIsNotEnabled()
        text("Cancel").performClick()
        waitGone(hasContentDescription("Project name"))
        chatRow().assertIsDisplayed()

        text("New Message").performTouchInput { click() }
        waitTag("message_input")
        tag("message_input").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun confirmedCreationRevealsTheExpandedProjectBeforeRefreshWithoutChangingWideDetail() =
        withKeyboardMode { app ->
            val releaseWrite = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            val projectId = AtomicReference<String>()
            app.fixture.commandResponse = { request ->
                if (request.method == "POST" && request.path == "/api/projects") {
                    val body = request.jsonCommandBody()
                    val id = body.str("id")
                    check(id == body.str("eventId"))
                    check(body.str("name") == "Field notes")
                    projectId.set(id)
                    releaseWrite.await()
                    projectReceipt(id).setResponseCode(201)
                } else null
            }
            app.fixture.projectEvents = {
                if (projectId.get() != null) releaseRefresh.await()
                jsonResponse("""{"events":[],"hasMore":false}""")
            }
            releaseLatches(releaseWrite, releaseRefresh) {
                val _ = startList()
                chatRow().performClick()
                waitOne(hasText("Native history reply"))
                openFilter("Archived")
                text("Show all chats").assertExists()
                val name = openCreate()
                name.assertIsFocused().performTextReplacement("  Field notes  ")
                val action = confirmCreate()
                val actionBounds = action.bounds()
                val fieldBounds = name.bounds()
                action.focus(assertSuccess = false).assertIsFocused()
                action.performClick()
                waitFor { projectId.get() != null }
                val pending = text("Creating…")
                pending.assertIsDisplayed().assertIsNotEnabled().assertIsFocused()
                assertEquals(actionBounds, pending.bounds())
                assertEquals(fieldBounds, name.bounds())
                text("Cancel").assertIsNotEnabled()
                node(createdProject()).assertDoesNotExist()

                releaseWrite.countDown()
                waitOne(createdProject())
                node(createdProject()).assertIsDisplayed().assertIsFocused()
                text("No chats yet").assertIsDisplayed()
                text("Show all chats").assertDoesNotExist()
                text("Native history reply").assertIsDisplayed()

                openFilter("Archived")
                text("Show all chats").assertExists()
                text("Native history reply").assertIsDisplayed()
            }
        }

    @Test
    fun nameLengthIsValidatedOnlyOnSubmitAndRejectionKeepsTheNameEditable() =
        withKeyboardMode { app ->
            val writes = AtomicInteger()
            app.fixture.commandResponse = { request ->
                if (request.method == "POST" && request.path == "/api/projects") {
                    writes.incrementAndGet()
                    httpStatusResponse(400)
                } else null
            }
            val _ = startList()
            val filter = desc("Filter")
            filter.focus(assertSuccess = false).assertIsFocused()
            val field = openCreate()
            val warning = "Project name must be 120 characters or fewer."
            val overlong = "a".repeat(121)
            confirmCreate().assertIsNotEnabled()
            field.performTextReplacement(overlong)
            text(warning).assertDoesNotExist()
            confirmCreate().performClick()
            text(warning).assertIsDisplayed()
            assertEquals(0, writes.get())
            field.performTextReplacement("Field notes")
            text(warning).assertDoesNotExist()
            field.performTextReplacement(overlong)
            text(warning).assertDoesNotExist()
            field.performTextReplacement("Field notes")
            confirmCreate().performClick()
            val failure = "Couldn’t create the project. Your name is kept."
            waitOne(hasText(failure))
            field.assertTextContains("Field notes").performTextReplacement("Revised")
            text("Cancel").performClick()
            filter.assertIsFocused()
        }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun aCreationDeletedBeforeItsReplySettlesWithoutChangingTheFilter() = withKeyboardMode { app ->
        val releaseWrite = CountDownLatch(1)
        val projectId = AtomicReference<String>()
        val publishedEvents = AtomicReference("")
        app.fixture.commandResponse = { request ->
            if (request.method == "POST" && request.path == "/api/projects") {
                projectId.set(request.jsonCommandBody().str("id"))
                releaseWrite.await()
                httpStatusResponse(404)
            } else null
        }
        app.fixture.projectEvents = { request ->
            val events =
                publishedEvents
                    .get()
                    .takeIf { request.requestUrl?.queryParameter("sinceSeqId") == "0" }
                    .orEmpty()
            jsonResponse("""{"events":[$events],"hasMore":false}""")
        }
        releaseLatches(releaseWrite) {
            val _ = startList()
            val filter = desc("Filter")
            openFilter("Archived")
            filter.focus(assertSuccess = false).assertIsFocused()
            val name = openCreate()
            name.performTextReplacement("Field notes")
            confirmCreate().performClick()
            waitFor { projectId.get() != null }
            text("Creating…").assertIsDisplayed()

            val id = checkNotNull(projectId.get())
            publishedEvents.set(
                """
                        {"id":"$id","seqId":1,"projectId":"$id","kind":"created","name":"Field notes","createdAt":"$CHAT_DATE"},
                        {"id":"00000002-0000-4000-8000-000000000000","seqId":2,"projectId":"$id","kind":"deleted","name":null,"createdAt":"$CHAT_DATE"}
                    """
                    .trimIndent(),
            )
            refreshWorkspaceChats()
            waitGone(hasTestTag("name_dialog_field"))
            text("Show all chats").assertExists()
            filter.assertIsFocused()
            openFilter("Chats")
            text("Field notes").assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun anUnconfirmedResponseRestoresEditingAndCreateChecksTheOriginalId() {
        val id = AtomicReference<String>()
        val writes = AtomicInteger()
        val committed = AtomicBoolean(false)
        val lookups = AtomicInteger()
        val releaseReceipt = CountDownLatch(1)
        chatApp.fixture.commandResponse = { request ->
            when {
                request.method == "POST" && request.path == "/api/projects" -> {
                    writes.incrementAndGet()
                    val project = request.jsonCommandBody().str("id")
                    id.set(project)
                    jsonResponse(
                            """{"id":"$project","name":"Field notes","createdAt":"invalid","updatedAt":"$CHAT_DATE"}""",
                        )
                        .setResponseCode(201)
                }
                request.method == "GET" && request.path == "/api/projects/${id.get()}" -> {
                    lookups.incrementAndGet()
                    if (committed.get()) {
                        check(releaseReceipt.await(10, TimeUnit.SECONDS))
                        projectReceipt(id.get())
                    } else httpStatusResponse(404)
                }
                else -> null
            }
        }
        val _ = startList()
        text("Research").assertIsDisplayed()
        val field = openCreate()
        field.performTextReplacement("Field notes")
        confirmCreate().performClick()
        val failed = hasText("Couldn’t create the project. Your name is kept.")
        waitOne(failed)
        assertEquals(1, writes.get())
        assertEquals(1, lookups.get())
        field.assertTextContains("Field notes")
        confirmCreate().assertIsEnabled()
        field.performTextReplacement("Another draft")
        field.assertTextContains("Another draft")
        text("Cancel").performClick()
        field.assertDoesNotExist()
        openCreate().assertTextContains("Another draft")
        field.performTextReplacement("  Field notes  ")
        committed.set(true)
        releaseLatches(releaseReceipt) {
            confirmCreate().performClick()
            text("Checking whether the project was created.").assertIsDisplayed()
            text("Checking…").assertIsNotEnabled()
            text("Cancel").assertIsNotEnabled()
            node(failed).assertDoesNotExist()
        }
        waitOne(createdProject())
        field.assertDoesNotExist()
        text("No chats yet").assertIsDisplayed()
        assertEquals(1, writes.get())
        assertEquals(2, lookups.get())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun aLateCreationReceiptKeepsTheNewerDraftOpen() {
        val id = AtomicReference<String>()
        val publishCreation = AtomicBoolean(false)
        chatApp.fixture.commandResponse = { request ->
            when {
                request.method == "POST" && request.path == "/api/projects" -> {
                    id.set(request.jsonCommandBody().str("id"))
                    jsonResponse("{}").setResponseCode(201)
                }
                request.method == "GET" && request.path == "/api/projects/${id.get()}" ->
                    httpStatusResponse(404)
                else -> null
            }
        }
        chatApp.fixture.projectEvents = { request ->
            val events =
                if (
                    publishCreation.get() && request.requestUrl?.queryParameter("sinceSeqId") == "0"
                )
                    """{"id":"${id.get()}","seqId":1,"projectId":"${id.get()}","kind":"created","name":"Field notes","createdAt":"$CHAT_DATE"}"""
                else ""
            jsonResponse("""{"events":[$events],"hasMore":false}""")
        }
        val _ = startList()
        val field = openCreate()
        field.performTextReplacement("Field notes")
        confirmCreate().performClick()
        val failed = hasText("Couldn’t create the project. Your name is kept.")
        waitOne(failed)
        field.performTextReplacement("Another draft")

        publishCreation.set(true)
        refreshWorkspaceChats()
        waitFor {
            val state = currentList() ?: return@waitFor false
            state.projectList.creation == null && state.projects.count { it.id == id.get() } == 1
        }
        field.assertTextContains("Another draft")
        confirmCreate().assertIsEnabled()
        node(failed).assertDoesNotExist()
    }

    private fun awaitOrganizingSettled(predicate: (ProjectListUiState) -> Boolean) {
        waitFor { currentList()?.projectList?.let { !it.organizing && predicate(it) } == true }
    }

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    private fun openProjectMenu(name: String) {
        val row = text(name)
        row.focus(assertSuccess = false).assertIsFocused()
        row.press(Key.Menu)
    }

    private fun openCreate() =
        desc("Project name").also {
            openFilter("New project")
            waitOne(hasTestTag("name_dialog_field"))
            val bounds = it.getUnclippedBoundsInRoot()
            assertTrue(bounds.bottom - bounds.top >= 56.dp)
        }

    private fun confirmCreate() = text("Create")

    private fun createdProject() =
        hasText("Field notes") and SemanticsMatcher.keyIsDefined(SemanticsActions.Collapse)

    private fun projectReceipt(id: String) =
        jsonResponse(
            """{"id":"$id","name":"Field notes","sortOrder":"a1","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}""",
        )
}
