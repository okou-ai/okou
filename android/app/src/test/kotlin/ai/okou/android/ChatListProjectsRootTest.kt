package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.settings.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.*
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.*
import org.robolectric.annotation.*

private fun dialogText(text: String) = hasText(text) and inDialog()

private fun ChatListRootTestFixture.hasNodeCount(matcher: SemanticsMatcher, count: Int) =
    nodeCount(matcher) == count

private fun ChatListRootTestFixture.confirmedThread(id: String = CHAT_PERSONAL) =
    currentList()?.confirmedThreads?.singleOrNull { it.id == id }

internal class ChatListProjectsRootTest : ChatListRootTestFixture() {
    @Test
    fun emptyListActionsWaitForTheFirstConfirmedChatSnapshot() {
        val app = chatApp
        val chatsGate = LatchGate()
        app.fixture.events = { request ->
            val initialRead = request.queryParam("sinceSeqId") == null
            if (initialRead) chatsGate.release.await()
            val events = if (initialRead) chatEventWire() else ""
            """{"events":[$events],"hasMore":false}""".toJsonResponse()
        }
        val project = text("Research")
        val archiveEmpty = text("No archived chats")
        chatsGate.holdWhile {
            app.responseGate.signalAndAwait { waitText("Research") }
            scrollListTo(hasText("Research"))
            project.performClick()
            project.assert(keyDefined(SemanticsActions.Collapse))
            openFilter("Archived")
            archiveEmpty.assertDoesNotExist()
            openFilter("Chats")
            project.assertIsDisplayed()
        }
        openFilter("Archived")
        waitText("No archived chats")
        // One quiet line under For You, with no illustration, then the way back.
        val emptyBounds = archiveEmpty.displayedBounds()
        val showAll = text("Show all chats")
        tag("content-empty-illustration").assertDoesNotExist()
        assertTrue(emptyBounds.top >= tag("for_you_entry").bounds().bottom)
        assertMinTouchTarget(showAll.bounds())
        assertTrue(emptyBounds.bottom <= showAll.bounds().top)
        val emptyStyle = unmergedText("No archived chats").textLayoutResult().layoutInput.style
        assertEquals(OkouTypography.bodyMedium.fontSize, emptyStyle.fontSize)
        showAll.clickAndExpect { waitText("Research") }
        startProjectChat()
    }

    @Test
    fun aPopulatedProjectStartsItsOwnChatFromTheRowMenu() {
        startList()
        startProjectChat()
    }

    @Test
    fun successfulProjectRenameClosesWithTheNameReturnedByTheServer() {
        val fixture = chatApp.fixture
        val writeSent = AtomicBoolean()
        val readback = LatchGate()
        val readEvents = fixture.projectEvents
        fixture.projectEvents = { request ->
            if (writeSent.get()) readback.hold()
            readEvents(request)
        }
        fixture.interceptCommandPath("/api/projects/$CHAT_PROJECT", "PATCH") { request ->
            check(request.jsonBody().str("name") == "\u001C")
            writeSent.set(true)
            projectJson(name = "Newer name").toJsonResponse()
        }
        startList()
        readback.holdWhile {
            text("Research").longPress()
            text("Rename").performClick()
            val editor = desc("Project name")
            editor.performTextReplacement("\uFEFF")
            text("Save").assertIsNotEnabled()
            editor.performTextReplacement("\uFEFF\u001C\uFEFF")
            editor.assertTextContains("\uFEFF\u001C\uFEFF")
            text("Save").assertIsEnabled()
            editor.performImeAction()
            waitText("Newer name")
            assertMissing(editor, text("Project name saved"))
            assertDisplayed("Newer name")
            waitStarted(readback)
            text("Newer name").longPress()
            text("Rename").assertEnabledAndClick()
            editor.assertTextContains("Newer name")
            text("Save").assertIsNotEnabled()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w450dp-h850dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun ambiguousProjectRenameReportsFailureForANewerDraftAndAppliesTheLateEventSilently() {
        val fixture = chatApp.fixture
        val pending = LatchGate()
        val writes = CopyOnWriteArrayList<String>()
        val reads = AtomicInteger()
        fixture.interceptCommandPath("/api/projects/$CHAT_PROJECT", "PATCH") { request ->
            val body = request.jsonBody()
            check(body.str("name") == "Field notes")
            writes += body.str("eventId")
            pending.release.await()
            httpStatusResponse(503)
        }
        val projectEvents = fixture.projectEventTail()
        val readProjectEvents = fixture.projectEvents
        fixture.projectEvents = { request ->
            reads.incrementAndGet()
            readProjectEvents(request)
        }
        startList()
        val editor = desc("Project name")
        val save = text("Save")
        var beforeSaveReads = 0
        pending.holdWhile {
            text("Research").longPress()
            text("Rename").performClick()
            editor.performTextReplacement("a".repeat(121))
            val nameTooLong = str(ChatListR.string.chat_project_name_too_long, 120)
            val lengthError = unmergedText(nameTooLong)
            lengthError.assertDoesNotExist()
            val fieldBounds = editor.bounds()
            val saveBounds = save.bounds()
            save.performClick()
            lengthError.assertIsDisplayed()
            editor.assert(errorState(nameTooLong))
            assertEquals(fieldBounds, editor.bounds())
            assertEquals(saveBounds, save.bounds())
            assertTrue(writes.isEmpty())
            editor.performTextReplacement("  Field notes  ")
            lengthError.assertDoesNotExist()
            assertEquals(saveBounds, save.bounds())
            val beforeSave = System.currentTimeMillis()
            beforeSaveReads = reads.get()
            save.performClick()
            waitFor { writes.size == 1 }
            val operationId = UUID.fromString(writes.first())
            val issuedAt = operationId.mostSignificantBits ushr 16
            assertEquals(7, operationId.version())
            assertEquals(2, operationId.variant())
            assertTrue(issuedAt in beforeSave..System.currentTimeMillis())
            editor.assertTextContains("  Field notes  ")
            assertEquals(saveBounds, text(UiR.string.settings_saving).assertIsNotEnabled().bounds())
            text("Cancel").assertIsNotEnabled()
            assertEquals("Research", currentList()?.projects?.single()?.name)
            editor.replaceAndSelect("New project draft", TextRange(2, 6))
        }
        waitText(SAVE_FAILED)
        editor
            .assertTextContains("New project draft")
            .assertIsFocused()
            .assert(errorState(SAVE_FAILED))
        assertEquals(TextRange(2, 6), editor.selectionRange())
        save.assertIsEnabled()
        assertEquals(beforeSaveReads, reads.get())
        assertEquals("Research", currentList()?.projects?.single()?.name)
        projectEvents +=
            1L to projectEventJson(writes.single(), 1, CHAT_PROJECT, "renamed", "Field notes")
        refreshWorkspaceChats()
        waitList { it.projects.singleOrNull()?.name == "Field notes" }
        editor.assertTextContains("New project draft")
        save.assertIsEnabled()
        assertMissing(text(SAVE_FAILED), text("Project name saved"))
        editor.replaceTextAndExpect("  Field notes  ") { save.assertIsNotEnabled() }
        assertEquals(1, writes.size)
        text("Cancel").clickAndExpect { editor.assertDoesNotExist() }
        assertDisplayed("Field notes")
    }

    @Test
    fun rejectedProjectRenameLeavesTheListAndUndoInPlace() {
        val rename = LatchGate()
        chatApp.fixture.installArchiveCommands { request ->
            if (request.requestUrl?.encodedPath == "/api/projects/$CHAT_PROJECT") {
                rename.hold()
                httpStatusResponse(409)
            } else null
        }
        startList()
        val chat = chatRow()
        text("Research").performClick()
        val projectChild = chatRow(CHAT_IN_PROJECT)
        val positionBeforeRejection = rename.holdWhile {
            val chats = readySession().chats
            compose.runOnIdle { chats.renameProject(CHAT_PROJECT, "Field notes") }
            waitStarted(rename)
            assertDisplayed("Research")
            scrollListTo(hasChatRow())
            chat.swipeArchive()
            waitAnyText("Chat archived")
            projectChild.displayedBounds().top
        }
        waitList { it.projectList.canRename(CHAT_PROJECT) }
        assertDisplayed("Research")
        assertEquals(positionBeforeRejection, projectChild.bounds().top)
        text("Undo").assertIsDisplayed().assertEnabledAndClick()
        awaitRowActionSettled(CHAT_PERSONAL)
        chat.assertIsDisplayed()
    }

    @Test
    @KeyboardInput
    fun keyboardMoveFocusesTheCollapsedDestinationWithoutOpeningIt() = withProjectMove {
        chatRow().focusAndPress(Key.Menu)
        text("Manage chat").focusAndPress(Key.Enter)
        text("Move to project").focusAndPress(Key.Enter)
        chooseResearchByKeyboard()
        assertCollapsedProjectMove()
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun keyboardConversationMovePickerFocusesTheVisibleProjectWhenTheFilterExcludesTheChat() =
        withProjectMove(includeSecondProject = true) {
            openPersonalConversation()
            openFilter("Unread")
            chatRow().assertDoesNotExist()
            assertDisplayed("Research")
            openConversationMovePicker()
            assertTrue(
                node(dialogText("Research")).bounds().top <
                    node(dialogText("New project")).bounds().top,
            )
            node(dialogText("Archived destination")).assertDoesNotExist()
            chooseResearchByKeyboard()
            assertCollapsedProjectMove()
            assertDisplayed("Personal chat", "Hello history")
        }

    @Test
    @KeyboardInput
    fun compactConversationMoveKeepsTheOriginFocusedAndSettlesSilently() = withProjectMove {
        openPersonalConversation()
        chooseConversationMove()
        assertMoveSettledSilently()
        tag("chat_list").assertDoesNotExist()
        desc("Chat actions").assertIsFocused()
        assertDisplayed("Hello history")
        clickBackAndExpect { tag("chat_list").assertIsDisplayed() }
        assertMissing(chatRow(), tag("chat_list_feedback"))
    }

    private fun withProjectMove(includeSecondProject: Boolean = false, block: () -> Unit) {
        val app = chatApp
        if (includeSecondProject)
            app.fixture.projects = {
                projectsSnapshotJson(
                    projectJson(),
                    projectJson("77777777-7777-4777-8777-777777777777", "Delivery"),
                    projectJson(
                        "88888888-8888-4888-8888-888888888888",
                        "Archived destination",
                        archived = true,
                    ),
                )
            }
        app.fixture.installProjectMoveCommand()
        startList()
        block()
    }

    private fun openPersonalConversation() {
        chatRow().clickAndExpect { waitText("Hello history") }
    }

    private fun chooseConversationMove() {
        openConversationMovePicker()
        chooseResearchByKeyboard()
    }

    private fun openConversationMovePicker() {
        desc("Chat actions").focusAndPress(Key.Enter)
        text("Manage chat").focusAndPress(Key.Enter)
        text("Move to project").focusAndPress(Key.Enter)
    }

    private fun chooseResearchByKeyboard() {
        node(dialogText("Research")).focusAndPress(Key.Enter)
    }

    private fun assertCollapsedProjectMove() {
        assertMoveSettledSilently()
        node(hasText("Research") and inTag("chat_list"))
            .assertIsFocused()
            .assert(keyDefined(SemanticsActions.Expand))
        assertMissing(chatRow(), text("Project chat"))
    }

    private fun assertMoveSettledSilently() {
        waitList { list ->
            CHAT_PERSONAL !in list.pendingRowActions &&
                list.confirmedThreads.singleOrNull { it.id == CHAT_PERSONAL }?.projectId ==
                    CHAT_PROJECT
        }
        assertMissing(tag("chat_list_feedback"), tag("conversation_feedback"))
    }

    @Test
    @KeyboardInput
    fun optimisticProjectDeletionClosesDialogImmediatelyAndRollsBackWithSnackbar() {
        val app = chatApp
        val deleteIds = CopyOnWriteArrayList<String>()
        app.fixture.setInitialEvents(
            listOf(
                chatEventWire(),
                projectChatEvent(),
                pinnedChatEvent(24, "a0"),
                pinnedChatEvent(25, "a2", CHAT_IN_PROJECT),
            ),
        )
        val delete =
            app.fixture.holdProjectDeleteGate(503, retryAfter = "0") {
                deleteIds += it.commandEventId()
            }
        startList()
        val projectRow = text("Research")
        projectRow.focusAndPress(Key.Menu)
        text("Delete project").clickAndExpect { text("Delete project?").assertIsDisplayed() }
        node(dialogText(str(ChatListR.string.chat_project_delete_description))).assertIsDisplayed()
        assertEquals(0, deleteIds.size)
        text("Cancel").clickAndExpect { assertMissing("Delete project?") }
        projectRow.assertIsFocused()
        projectRow.press(Key.Menu)
        text("Delete project").clickAndExpect { assertDisplayed("Delete project?") }
        delete.holdWhile {
            text("Delete project").assertEnabledAndClick()
            assertMissing("Delete project?", "Research")
            assertDisplayed(chatRow(), chatRow(CHAT_IN_PROJECT))
            assertTrue(chatRow().topPx() < chatRow(CHAT_IN_PROJECT).topPx())
            waitFor { deleteIds.size == 1 }
        }
        val failure = listFeedback(PROJECT_DELETE_FAILED)
        waitExists(failure)
        assertMissing("Delete project?")
        assertDisplayed(text("Research"), node(failure))
        node(listFeedback("Try again")).assertDoesNotExist()
        assertEquals(3, deleteIds.size)
        assertEquals(1, deleteIds.distinct().size)
        assertEquals(CHAT_PROJECT, thread(CHAT_IN_PROJECT)?.projectId)
    }

    @Test
    fun unknownProjectDeletionDoesNotReplayFeedbackAfterLeavingTheList() {
        val delete = chatApp.fixture.holdProjectDeleteGate(503, retryAfter = "0")
        startList()
        delete.holdWhile {
            confirmProjectDelete()
            waitStarted(delete)
            assertMissing("Delete project?")
            chatRow().clickAndExpect { tag("chat_list").assertDoesNotExist() }

            delete.release.signalAndAwait { waitList { !it.projectList.isDeleting(CHAT_PROJECT) } }
            text(PROJECT_DELETE_FAILED).assertDoesNotExist()
            clickBackAndExpect { assertDisplayed("Research") }
            text(PROJECT_DELETE_FAILED).assertDoesNotExist()
        }
    }

    @Test
    fun movingAChatPreservesAQueuedProjectDeletionError() {
        val fixture = chatApp.fixture
        val events = fixture.rowEventTail()
        val delete = fixture.holdProjectDeleteGate(409)
        fixture.interceptThread("archive") { httpStatusResponse(400) }
        fixture.installProjectMoveCommand(events)
        startList()
        val archiveError = listFeedback("Couldn’t complete “Archive chat”.")
        val projectError = listFeedback(PROJECT_DELETE_FAILED)
        delete.holdWhile {
            confirmProjectDelete()
            waitStarted(delete)
            assertMissing("Delete project?")

            chooseRowAction("Archive chat")
            waitExists(archiveError)
            delete.release.countDown()
            waitList { list ->
                !list.projectList.isDeleting(CHAT_PROJECT) &&
                    list.projects.any { it.id == CHAT_PROJECT }
            }
            assertDisplayedWithout(node(archiveError), node(projectError))
            chooseRowManagement("Move to project")
            node(dialogText("Research")).performClick()
            waitFor { thread()?.projectId == CHAT_PROJECT }
            advanceAndExpect(FEEDBACK_TIMEOUT_MILLIS) { node(projectError).assertIsDisplayed() }
        }
    }

    @Test
    fun projectDeletionRegroupsChatsWithoutAdditionalSuccessFeedback() {
        val fixture = chatApp.fixture
        val chatReadAvailable = AtomicBoolean(false)
        val events = fixture.rowEventTail()
        val projectEvents = fixture.projectEventTail()
        val readChatEvents = fixture.events
        fixture.events = { request ->
            if (projectEvents.isNotEmpty() && !chatReadAvailable.get()) httpStatusResponse(503)
            else readChatEvents(request)
        }
        val deleteApplied = AtomicBoolean(false)
        fixture.interceptCommandPath("/api/projects/$CHAT_PROJECT", "DELETE") { request ->
            events +=
                24L to
                    chatEventWire(
                        "00000024-0000-4000-8000-000000000000",
                        24,
                        CHAT_IN_PROJECT,
                        "project_updated",
                        extra = ",\"projectId\":null",
                    )
            projectEvents +=
                1L to projectEventJson(request.commandEventId(), 1, CHAT_PROJECT, "deleted")
            deleteApplied.set(true)
            httpStatusResponse(204)
        }
        startList()
        confirmProjectDelete()

        assertMissing("Delete project?", "Research")
        waitList {
            deleteApplied.get() && it.projects.isEmpty() && it.projectList.isDeleting(CHAT_PROJECT)
        }
        val deletionMessage = "Project deleted and its chats moved outside Projects."
        assertNull(checkNotNull(thread(CHAT_IN_PROJECT)).projectId)
        assertEquals(CHAT_PROJECT, confirmedThread(CHAT_IN_PROJECT)?.projectId)
        assertDisplayedWithout(text("Project chat"), text(deletionMessage))
        chatReadAvailable.set(true)
        refreshWorkspaceChats()
        waitList { state ->
            val confirmed = state.confirmedThreads.singleOrNull { it.id == CHAT_IN_PROJECT }
            confirmed != null &&
                confirmed.projectId == null &&
                !state.projectList.isDeleting(CHAT_PROJECT)
        }
        assertDisplayedWithout(text("Project chat"), text(deletionMessage))
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun projectPinMoveRestoresTheFailedRankAndAcceptsItsLateEvent() {
        val fixture = chatApp.fixture
        val neighbor = "99999999-9999-4999-8999-999999999999"
        fun seed(seq: Long, id: String, title: String, rank: String, project: Boolean) =
            listOf(
                chatEventWire(
                    "00000000-0000-4000-8000-${seq.toString().padStart(12, '0')}",
                    seq,
                    id,
                    title = title,
                    extra = if (project) ",\"projectId\":\"$CHAT_PROJECT\"" else "",
                ),
                pinnedChatEvent(seq + 1, rank, id),
            )
        fixture.setInitialEvents(
            seed(17, CHAT_PERSONAL, "First Project pin", "a0", true) +
                seed(19, neighbor, "Neighbor pin", "a1", true) +
                seed(21, CHAT_IN_PROJECT, "Tied Project pin", "a1", true) +
                seed(23, "18888888-8888-4888-8888-888888888888", "Outside pin", "a1", false),
        )
        val events = fixture.rowEventTail()
        val rejectMoved = AtomicBoolean(true)
        val commands = CopyOnWriteArrayList<RecordedRequest>()
        fixture.commandResponse = { request ->
            val url = request.requestUrl
            if (request.method != "POST" || request.lastSegment() != "pin-order") null
            else {
                val id = checkNotNull(url).pathSegments[2]
                commands += request
                if (id == CHAT_PERSONAL && rejectMoved.get()) httpStatusResponse(503)
                else {
                    val seq = 24L + commands.size
                    val body = request.jsonBody()
                    events +=
                        seq to
                            chatEventWire(
                                body.str("eventId"),
                                seq,
                                id,
                                "sort_touched",
                                extra = ",\"pinOrder\":${body.getValue("pinOrder")}",
                            )
                    httpStatusResponse(204)
                }
            }
        }
        startList()
        setResearchExpanded(true)
        val first = chatRow()
        val target = chatRow(neighbor)
        val failedMove = "Couldn’t complete “Move down”."
        first.longClickAction()
        assertMissing("Move up")
        text("Move down").clickAndExpect { waitAnyText(failedMove) }
        assertMissing("Refresh chats")
        assertTrue(first.topPx() < target.topPx())
        assertEquals(2, commands.size)
        val lost = commands.last().jsonBody()
        events +=
            26L to
                chatEventWire(
                    lost.str("eventId"),
                    26,
                    kind = "sort_touched",
                    extra = ",\"pinOrder\":${lost.getValue("pinOrder")}",
                )
        refreshWorkspaceChats()
        waitFor { confirmedThread()?.pinOrder == "a2" }
        advanceAndExpect(FEEDBACK_TIMEOUT_MILLIS) { text(failedMove).assertDoesNotExist() }
        rejectMoved.set(false)
        first.longClickAction()
        text("Move up").clickAndExpect { awaitRowActionSettled(CHAT_PERSONAL) }
        waitFor { first.topPx() < target.topPx() }
        assertTrue(first.topPx() < chatRow(CHAT_IN_PROJECT).topPx())
        assertEquals(
            listOf(CHAT_IN_PROJECT to "a3", CHAT_PERSONAL to "a2", CHAT_PERSONAL to "a0"),
            commands.map { it.requestUrl?.pathSegments?.get(2) to it.jsonBody().str("pinOrder") },
        )
        assertEquals(3, commands.map { it.commandEventId() }.toSet().size)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun twoPaneProjectDeletionClearsOpenConversationSubtitleAndRestoresOnRollback() {
        val delete = chatApp.fixture.holdProjectDeleteGate(409)
        startList()
        text("Research").performClick()
        chatRow(CHAT_IN_PROJECT).clickAndExpect { waitFor { hasNodeCount(hasText("Research"), 2) } }
        delete.holdWhile {
            confirmProjectDelete(node(hasText("Research") and inTag("chat_list")))
            waitStarted(delete)
            assertMissing("Delete project?", "Research")
            assertNull(checkNotNull(thread(CHAT_IN_PROJECT)).projectId)
        }
        waitExists(listFeedback(PROJECT_DELETE_FAILED))
        waitFor { hasNodeCount(hasText("Research"), 2) }
        assertEquals(CHAT_PROJECT, thread(CHAT_IN_PROJECT)?.projectId)
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1000dp-h800dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun rowHoverAndKeyboardFocusKeepTheirOwnFeedback() {
        startList()
        val chat = chatRow()
        val project = text("Research")
        // Sidebar rows sit on the sidebar ground; the selected pill is its translucent state fill.
        val tokens = okouColors(dark = false).tokens
        val ground = tokens.sidebar
        val foreground = tokens.sidebarForeground
        val selected = tokens.stateSelected.compositeOver(ground)
        val ordinaryHover = foreground.copy(alpha = .08f).compositeOver(ground)
        val selectedHover = foreground.copy(alpha = .08f).compositeOver(selected)
        project.requestFocusAndAssert()
        assertFocusOutline(project, ground, foreground)
        project.performMouseInput { moveTo(center) }
        assertFocusOutline(project, ordinaryHover, foreground)
        chat.performMouseInput { moveTo(center) }
        project.assertIsFocused()
        assertFocusOutline(project, ground, foreground)
        val chatPixels = chat.pixels()
        assertColorClose(chatPixels[chatPixels.width / 2, 0], ordinaryHover)
        chat.performMouseInput { exit() }
        // Keep the native press ripple out of the hover and focus captures.
        chat
            .performSemanticsAction(SemanticsActions.OnClick)
            .assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        chat.requestFocusAndAssert()
        assertFocusOutline(chat, selected, foreground)
        chat.performMouseInput { enter(center) }
        assertFocusOutline(chat, selectedHover, foreground)
    }

    @Test
    fun emptyInboxWaitsForProjectsAndRecoversFromTheirFirstFailure() = withGate { projects ->
        val fixture = chatApp.fixture
        fixture.events = { """{"events":[],"hasMore":false}""".toJsonResponse() }
        fixture.projects = {
            awaitLatch(projects.release)
            httpStatusResponse(400)
        }
        val loading = hasText(str(ChatListR.string.chat_loading))
        val inboxEmpty = text(ChatListR.string.chat_empty)
        val failure = hasTestTag("chat_list_first_read_status")
        val sitting = tag("content-empty-illustration")
        chatApp.responseGate.signalAndAwait { waitList { it.confirmedAt != null } }
        waitExists(loading, 5_000)
        assertMissing(inboxEmpty, sitting)
        openFilter("Archived")
        assertDisplayed(text("No archived chats"))
        text("Show all chats").performClick()
        projects.release.signalAndAwait { waitExists(failure, 5_000) }
        assertDisplayed(node(failure), text(ChatListR.string.chat_new_message))
        assertMissing(
            node(loading),
            inboxEmpty,
            sitting,
            text(ChatListR.string.chat_metadata_unavailable),
        )
        fixture.projects = { projectsSnapshotJson() }
        refreshWorkspaceChats()
        waitText(str(ChatListR.string.chat_empty), timeoutMillis = 5_000)
        assertDisplayed(inboxEmpty)
        assertMissing(sitting, node(failure))
    }

    @Test
    fun aLateProjectFailureDoesNotNotifyAfterReturningToTheList() = withGate { project ->
        val fixture = startList().fixture
        fixture.projectEvents = {
            project.hold(10)
            httpStatusResponse(400)
        }
        val snackbar = listFeedback(str(ChatListR.string.chat_metadata_unavailable))
        refreshWorkspaceChats()
        waitStarted(project)
        openPersonalChat()
        assertDisplayedWithout(tag("conversation"), tag("chat_list"))
        clickBackAndExpect { assertDisplayed("Personal chat") }
        project.release.signalAndAwait { waitList { it.projectsPhase == ChatReadPhase.Failed } }
        text(ChatListR.string.chat_metadata_unavailable).assertDoesNotExist()
        refreshWorkspaceChats()
        awaitMatch(snackbar, 5_000).assertIsDisplayed()
    }

    private fun startProjectChat() {
        scrollListTo(hasText("Research"))
        text("Research").performSemanticsAction(SemanticsActions.OnLongClick)
        text("New chat").performClick()
        node(hasText("Research") and !hasTestTag("composer_destination")).assertExists()
        assertDisplayed(desc("Send to Research"), tag("message_input"))
    }
}
