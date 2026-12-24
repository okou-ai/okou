package ai.okou.android

import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.ReadyWorkspace
import ai.okou.android.chat.ComposerProjectNameInputLimit
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftInput
import ai.okou.android.chat.ProjectNameLimit
import ai.okou.android.chat.failingInputStream
import ai.okou.android.chat.registerAttachment
import ai.okou.android.share.IncomingShare
import androidx.activity.ComponentDialog
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

private const val SecondProject = "44444444-4444-4444-8444-555555555555"
private const val LongProjectName =
    "Research notes for the winter customer interviews and the international launch next spring"

class ProjectComposerRootApplication : ComposerRootApplication() {
    override fun onCreate() {
        super.onCreate()
        fixture.chats.projects = {
            jsonResponse(
                """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"},{"id":"$SecondProject","name":"$LongProjectName","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":null,"latestSeqId":0}""",
            )
        }
    }
}

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ProjectComposerRootApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ProjectComposerDestinationTest : ChatComposerRootTestFixture() {
    private val app
        get() = compose.activity.application as ProjectComposerRootApplication

    private val hint
        get() = unmergedTag("composer_destination")

    private val input
        get() = tag("message_input")

    private val card
        get() = tag("chat_input_card")

    private val back
        get() = desc("Back")

    private val send
        get() = desc("Send")

    private val newProject
        get() = text("New project")

    private val useThisName
        get() = text("Use this name")

    private val projectNameInput
        get() = node(hasSetTextAction() and hasAnyAncestor(isDialog()))

    private fun jsonError(status: Int, code: String, message: String) =
        jsonResponse("""{"error":{"code":"$code","message":"$message"}}""").setResponseCode(status)

    private fun startComposer(open: (() -> Unit)? = { text("New Message").performClick() }) {
        app.contextGate.countDown()
        if (open != null) open()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
    }

    private fun openProjectDraft(name: String) {
        awaitLabel(name).performSemanticsAction(SemanticsActions.OnLongClick)
        node(hasText("New chat") and inTag("workspace_popup")).assertIsDisplayed().performClick()
    }

    private fun openNewProjectEditor() {
        hint.performClick()
        newProject.assertIsDisplayed().performClick()
    }

    private fun chooseNewProjectName(name: String) {
        hint.performTouchInput { click() }
        awaitMatch(hasText("New project", ignoreCase = true)).performClick()
        projectNameInput.performTextInput(name)
        useThisName.performClick()
    }

    private fun sessionState() = compose.runOnIdle {
        compose.activity.sessionModel().uiState.value
    }

    private fun activeChats() =
        sessionState().let {
            checkNotNull(it.ready?.chats ?: (it.opening as? OpeningWorkspace.Authorized)?.chats)
        }

    private fun awaitProjectSettled(workspace: ReadyWorkspace, projectId: String) {
        awaitConversation {
            workspace.projectExpansion.state.value.expandedIds?.contains(projectId) == true &&
                workspace.composer.uiState.value.journal
                    ?.awaitingProjectChildren
                    ?.containsKey(projectId) == false
        }
    }

    private fun projectCreatedEventsHandler(
        projectId: () -> String?,
    ): (RecordedRequest) -> MockResponse = { request ->
        val id = projectId()
        val event =
            if (id != null && request.requestUrl?.queryParameter("sinceSeqId") == "0")
                """{"id":"$id","seqId":1,"projectId":"$id","kind":"created","name":"Interviews","createdAt":"$CHAT_DATE"}"""
            else ""
        jsonResponse("""{"events":[$event],"hasMore":false}""")
    }

    private fun holdCreatedReceipts() {
        val fixture = app.fixture
        val sendGate = app.sendGate
        fixture.beforeInputStatusReturn = { sendGate.await() }
        fixture.beforeHistoryReturn = { threadId ->
            if (fixture.created.any { it.str("clientThreadId") == threadId }) sendGate.await()
        }
    }

    private fun projectNameText() =
        projectNameInput.fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun dismissLatestDialog() {
        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() as ComponentDialog }
        compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
    }

    private fun chatListRow(text: String) = node(hasText(text) and inTag("chat_list"))

    private fun deleteProjectFromList(name: String) {
        chatListRow(name).performSemanticsAction(SemanticsActions.OnLongClick)
        clickThrough("Delete project", "Delete project")
    }

    private fun assertEditorPreserved(draft: String, selection: TextRange, editorId: Int? = null) {
        input.assertTextContains(draft)
        val node = input.fetchSemanticsNode()
        if (editorId != null) assertEquals(editorId, node.id)
        assertEquals(selection, node.config[SemanticsProperties.TextSelectionRange])
    }

    /** Null for a chat outside every project, which names no place to send to. */
    private fun assertDestination(name: String?) {
        tag("composer_destination")
            .assertContentDescriptionEquals(name?.let { "Send to $it" } ?: "No project")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
        input.assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ContentDescription,
                listOf(name?.let { "Message. Send to $it" } ?: "Message"),
            ),
        )
        val targetBounds = hint.displayedBounds()
        // The chip sits above the entire composer, including any inline attachment row.
        val composerBounds = tag("chat_composer").displayedBounds()
        assertEquals(composerBounds.left, targetBounds.left)
        assertEquals(6f, (composerBounds.top - targetBounds.bottom).value, 1f)
        assertTrue(targetBounds.right <= composerBounds.right)
    }

    @Test
    fun projectEntryPointsRelabelTheSharedDraftWithoutChangingTheLayout() {
        startComposer()
        val draft = "Shared workspace draft"
        input.performTextReplacement(draft)
        val welcome = tag("new_chat_greeting")
        val welcomeBounds = welcome.getUnclippedBoundsInRoot()
        val cardBounds = card.getUnclippedBoundsInRoot()
        assertDestination(null)
        back.performClick()
        val projectRow = awaitLabel("Research")
        val collapsed = SemanticsMatcher.keyIsDefined(SemanticsActions.Expand)
        projectRow.assert(collapsed)
        projectRow.performTouchInput { swipe(center, center - Offset(96.dp.toPx(), 0f)) }
        projectRow.assert(collapsed)
        input.assertDoesNotExist()
        // A full swipe starts the project's chat, as a full iOS swipe commits its first action.
        projectRow.performTouchInput {
            val start = centerLeft + Offset(8.dp.toPx(), 0f)
            swipe(start, start + Offset(300.dp.toPx(), 0f))
        }
        assertDestination("Research")
        input.assertTextContains(draft)
        assertEquals(welcomeBounds, welcome.getUnclippedBoundsInRoot())
        assertEquals(cardBounds, card.getUnclippedBoundsInRoot())
        back.performClick()
        openProjectDraft(LongProjectName)
        assertDestination(LongProjectName)
        input.assertTextContains(draft)
        val layout =
            compose
                .onNode(
                    hasText("Send to $LongProjectName") and inTag("composer_destination"),
                    useUnmergedTree = true,
                )
                .textLayoutResult()
        assertEquals(1, layout.lineCount)
        assertTrue(layout.isLineEllipsized(0))
        input.performTextReplacement("Draft edited in the second Project")
        back.performClick()
        openProjectDraft("Research")
        assertDestination("Research")
        input.assertTextContains("Draft edited in the second Project")
        back.performClick()
        text("Research").performClick()
        // Project metadata and chat rows are published independently.
        val projectChat = hasText("Project chat") and hasTestTag("chat_$CHAT_IN_PROJECT")
        awaitMatch(projectChat).performClick()
        assertDisplayed("Research")
        input.assertIsDisplayed()
        hint.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun pickerAndUnconfirmedProjectNameSurviveActivityRecreation() {
        startComposer(open = null)
        hint.performClick()
        newProject.assertIsDisplayed()
        recreate()
        newProject.assertIsDisplayed().performClick()
        val rawName = "a".repeat(ComposerProjectNameInputLimit)
        projectNameInput.performTextReplacement(rawName)
        projectNameInput.performTextReplacement(rawName + "b")
        projectNameInput.assertTextContains(rawName)
        val selection = TextRange(4)
        projectNameInput.performTextInputSelection(selection)
        useThisName.performClick()
        val lengthError = str(R.string.chat_project_name_too_long, ProjectNameLimit)
        text(lengthError).assertIsDisplayed()
        // MainActivity enforces the shared, whole-Bundle budget during recreation.
        recreate()
        projectNameInput.assertTextContains(rawName)
        assertEquals(selection, projectNameInput.selectionRange())
        text(lengthError).assertIsDisplayed()
        dismissLatestDialog()
        projectNameInput.assertDoesNotExist()
        assertDestination(null)
        openNewProjectEditor()
        assertEquals("", projectNameText())
        text(lengthError).assertDoesNotExist()
        projectNameInput.performTextInput("Interviews")
        useThisName.performClick()
        projectNameInput.assertDoesNotExist()
        assertDestination("Interviews")
        recreate()
        projectNameInput.assertDoesNotExist()
        assertDestination("Interviews")
        openNewProjectEditor()
        assertEquals("Interviews", projectNameText())
        projectNameInput.performTextReplacement("Interviews draft")
        recreate()
        projectNameInput.assertTextContains("Interviews draft")
        dismissLatestDialog()
        projectNameInput.assertDoesNotExist()
        assertDestination("Interviews")
        openNewProjectEditor()
        assertEquals("Interviews", projectNameText())
    }

    @Test
    fun warmShareDismissesOpenProjectComposerNameEditorWithoutReopeningOnReturn() {
        startComposer { openProjectDraft("Research") }
        openNewProjectEditor()
        projectNameInput.performTextInput("Stale name")
        compose.runOnIdle { app.incomingShares.submit(IncomingShare(text = "Shared note")) }
        waitExists(hasText("Shared note"))
        projectNameInput.assertDoesNotExist()
        assertDestination(null)
        back.performClick()
        openProjectDraft("Research")
        assertDestination("Research")
        projectNameInput.assertDoesNotExist()
        newProject.assertDoesNotExist()
        openNewProjectEditor()
        assertEquals("", projectNameText())
    }

    @Test
    fun selectingOrNamingADestinationKeepsTheEditorAndSendsOneRequest() {
        startComposer()
        val session = compose.runOnIdle {
            compose.activity.sessionModel()
        }
        awaitConversation {
            session.uiState.value.ready?.chats?.uiState?.value?.projects?.any {
                it.id == CHAT_PROJECT
            } == true
        }
        val chats = checkNotNull(session.uiState.value.ready).chats
        val draft = "Keep this draft"
        input.performTextInput(draft)
        val selection = TextRange(1, 5)
        input.performTextInputSelection(selection)
        val editorId = input.fetchSemanticsNode().id
        hint
            .assertTouchHeightIsEqualTo(48.dp, 0.5.dp)
            .performSemanticsAction(SemanticsActions.OnClick)
        waitExists(hasText("Research"))
        val outside = text("Outside projects").getUnclippedBoundsInRoot()
        val create = newProject.getUnclippedBoundsInRoot()
        val research = text("Research").getUnclippedBoundsInRoot()
        assertTrue(outside.top < create.top && create.top < research.top)
        text("Research").performClick()
        assertDestination("Research")
        assertEditorPreserved(draft, selection)
        chooseNewProjectName("Interviews")
        assertDestination("Interviews")
        assertEditorPreserved(draft, selection, editorId)
        assertTrue(
            app.fixture.requests.none {
                it.method == "POST" && it.requestUrl?.encodedPath == "/api/projects"
            },
        )
        send.performClick()
        awaitConversation { app.fixture.inputs.size == 1 }
        hint.assertDoesNotExist()
        assertEquals(
            "Interviews",
            (app.fixture.inputs.values.single()["destination"] as JsonObject).str("name"),
        )
        assertTrue(
            app.fixture.requests.none {
                it.method == "POST" && it.requestUrl?.encodedPath == "/api/chat-threads"
            },
        )
        val created = app.fixture.created.single()
        val projectId = created.str("projectId")
        val threadId = created.str("clientThreadId")
        app.sendGate.countDown()
        awaitConversation { chats.uiState.value.threads.any { it.id == threadId } }
        waitExists(hasText("New conversation"))
        back.performClick()
        assertMissing(text("Interviews"), tag("chat_$threadId"))
        app.fixture.chats.projectEvents = projectCreatedEventsHandler({ projectId })
        compose.runOnIdle { chats.invalidateProjectMetadata() }
        waitExists(hasText("Interviews"))
        tag("chat_$threadId").assertIsDisplayed()
    }

    private fun selectProjectForHomeDraft(draft: String) {
        startComposer()
        hint.performClick()
        awaitLabel("Research").performClick()
        assertDestination("Research")
        input.performTextInput(draft)
    }

    private fun assertSentOutside(draft: String) {
        awaitConversation { app.fixture.inputs.size == 1 }
        val accepted = app.fixture.inputs.values.single()
        assertEquals(draft, accepted.str("prompt"))
        assertEquals("outside", (accepted["destination"] as JsonObject).str("kind"))
    }

    @Test
    fun aSendTapFromTheDeletedProjectCannotSendOutsideBeforeRecomposition() {
        val draft = "Project notes"
        selectProjectForHomeDraft(draft)
        val tap =
            checkNotNull(
                send.assertIsEnabled().fetchSemanticsNode().config[SemanticsActions.OnClick].action,
            )
        val composer = checkNotNull(editor)
        compose.runOnIdle {
            assertTrue(composer.recoverDeletedProjectDraft(ComposerTarget()) { it == CHAT_PROJECT })
            assertTrue(tap())
            assertFalse(composer.uiState.value.firstInputPending)
        }
        assertDestination(null)
        input.assertTextContains(draft)
        send.assertIsEnabled().performClick()
        assertSentOutside(draft)
    }

    @Test
    fun recoveringTheProjectDraftRequiresFreshConfirmationToSkipAttachments() {
        val draft = "Keep this with the file"
        selectProjectForHomeDraft(draft)
        val target = ComposerTarget()
        val composer = checkNotNull(editor)
        val file =
            checkNotNull(app.journalStore).registerAttachment("notes.txt", failingInputStream())
        compose.runOnIdle { composer.addAttachments(DraftInput(target.key), listOf(file)) }
        val failed =
            hasContentDescription("notes.txt") and stateDesc(str(R.string.chat_attachment_failed))
        waitExists(failed)
        val confirmation = str(R.string.composer_skip_attachments_title)
        send.performClick()
        awaitLabel(confirmation).assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(composer.recoverDeletedProjectDraft(target) { it == CHAT_PROJECT })
        }
        waitGone(hasText(confirmation))
        assertDestination(null)
        input.assertTextContains(draft)
        node(failed).assertIsDisplayed()
        assertTrue(app.fixture.inputs.isEmpty())
        send.assertIsEnabled().performClick()
        awaitLabel(str(R.string.composer_skip_attachments_send)).performClick()
        assertSentOutside(draft)
    }

    @Test
    fun unavailableProjectKeepsSendDisabledAfterTheSnackbarExpires() {
        val current = app
        val fallback = current.fixture.chats.commandResponse
        current.fixture.chats.commandResponse = { request ->
            if (request.method == "POST" && request.requestUrl?.encodedPath == "/api/chat/events") {
                errorResponse(
                    "PROJECT_DESTINATION_UNAVAILABLE",
                    "The selected Project is unavailable",
                    404,
                )
            } else fallback(request)
        }
        startComposer { openProjectDraft("Research") }
        val prompt = "Keep my Project draft"
        input.performTextInput(prompt)
        send.assertIsEnabled().performClick()
        val message = str(R.string.composer_project_target_unavailable)
        val inFeedback = hasText(message) and inTag("conversation_feedback")
        val notice = awaitMatch(inFeedback).assertIsDisplayed()
        assertDestination("Research")
        input.assertTextContains(prompt)
        send.assertIsNotEnabled()
        advance(5_500)
        notice.assertDoesNotExist()
        send.assertIsNotEnabled()
        hint.assertIsEnabled().performTouchInput { click() }
        text("Outside projects").performClick()
        assertDestination(null)
        input.assertTextContains(prompt)
        send.assertIsEnabled()
    }

    @Test
    fun anExpiredReplayLeavesTheEditorUsableUntilTheOriginalHistoryConfirms() {
        val current = app
        val fixture = current.fixture
        val releaseList = CountDownLatch(1)
        val releaseRetryCheck = CountDownLatch(1)
        val sends = AtomicInteger()
        val checks = CopyOnWriteArrayList<String>()
        val commandResponse = fixture.chats.commandResponse
        fixture.beforeListReturn = { if (it) releaseList.await() }
        fixture.chats.commandResponse = { request ->
            val path = checkNotNull(request.requestUrl).encodedPath
            when {
                request.method == "POST" && path == "/api/chat/events" ->
                    if (sends.incrementAndGet() == 1)
                        checkNotNull(commandResponse(request))
                            .setResponseCode(503)
                            .setHeader("Retry-After", "0")
                    else
                        errorResponse("CONFLICT", "First input identity is invalid or expired", 409)
                            .setHeader("Retry-After", "0")
                path.endsWith("/status") && "/inputs/" in path -> {
                    checks += path
                    if (checks.size == 2) releaseRetryCheck.await()
                    errorResponse("NOT_FOUND", "Chat not found", 404)
                }
                else -> commandResponse(request)
            }
        }
        current.sendGate.countDown()
        releaseLatches(releaseList, releaseRetryCheck) {
            startComposer()
            chooseNewProjectName("Interviews")
            input.performTextInput("Original first message")
            send.assertIsEnabled().performClick()
            awaitConversation {
                editor
                    ?.uiState
                    ?.value
                    ?.entry(ComposerTarget())
                    ?.pending
                    ?.firstInput
                    ?.confirmationOnly == true
            }
            val created = fixture.created.single()
            val threadId = created.str("clientThreadId")
            val projectId = created.str("projectId")
            val eventId = created.str("clientEventId")
            assertEquals(2, sends.get())
            hint.assertDoesNotExist()
            input.assertContentDescriptionEquals("Message")
            assertMissing("Interviews")
            desc(current.getString(R.string.voice_record)).assertIsDisplayed().assertIsEnabled()
            send.assertIsNotEnabled()
            assertSlowSendShown(eventId)
            input.assertIsEnabled().performTextReplacement("Newer draft")
            send.assertIsNotEnabled()
            awaitConversation { checks.size == 2 }
            assertSlowSendShown(eventId)
            compose
                .onAllNodes(hasText("Original first message"), useUnmergedTree = true)
                .assertCountEquals(1)
            assertEquals(List(2) { "/api/chat-threads/$threadId/inputs/$eventId/status" }, checks)
            tag("chat_$threadId").assertDoesNotExist()
            fixture.chats.projectEvents = projectCreatedEventsHandler({ projectId })
            releaseList.countDown()
            val chats = activeChats()
            compose.runOnIdle { chats.refreshList() }
            waitExists(hasText("New conversation"))
            input.assertTextContains("Newer draft")
            send.assertIsEnabled()
            hint.assertDoesNotExist()
            assertDisplayed("Interviews")
            messageDelivery(eventId, "Sending…").assertDoesNotExist()
            tag("chat_list").assertDoesNotExist()
            awaitProjectSettled(readyWorkspace(), projectId)
            back.performClick()
            waitExists(hasText("Interviews"))
            tag("chat_$threadId").assertIsDisplayed()
            assertEquals(setOf(eventId), fixture.inputs.keys)
            assertEquals(2, sends.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun anAcceptedProjectChildSettlesWhileWideSearchReplacesTheList() {
        val current = app
        startComposer(open = null)
        chooseNewProjectName("Interviews")
        input.performTextInput("First message for Interviews")
        send.assertIsEnabled().performClick()
        awaitConversation { current.fixture.created.size == 1 }
        val projectId = current.fixture.created.single().str("projectId")
        current.sendGate.countDown()
        val workspace = readySession()
        awaitConversation {
            workspace.composer.uiState.value.journal
                ?.awaitingProjectChildren
                ?.containsKey(projectId) == true
        }
        tag("workspace_search_entry").performClick()
        tag("chat_search_query").assertIsDisplayed()
        tag("chat_list").assertDoesNotExist()
        current.fixture.chats.projectEvents = projectCreatedEventsHandler({ projectId })
        compose.runOnIdle { workspace.chats.invalidateProjectMetadata() }
        awaitProjectSettled(workspace, projectId)
        tag("chat_search_query").assertIsDisplayed()
    }

    @Test
    fun aChatMovedOutsideBeforeItsNewProjectIsListedRemainsVisible() {
        val threadId = sendNamedProjectWithChangedChild("project_updated")
        awaitTagNode("chat_$threadId").assertIsDisplayed()
        assertMissing("Interviews")
    }

    @Test
    fun aNewProjectRemainsVisibleWhenItsFirstChatWasAlreadyDeleted() {
        val threadId = sendNamedProjectWithChangedChild("deleted")
        awaitLabel("Interviews").assertIsDisplayed()
        tag("chat_$threadId").assertDoesNotExist()
    }

    private fun sendNamedProjectWithChangedChild(kind: String): String {
        val current = app
        val fixture = current.fixture
        val originalResponses = fixture.chats.commandResponse
        val eventId = UUID.randomUUID().toString()
        val changeSequence = 31L
        // The change is already in the chat feed when the fixture records the send.
        fixture.additionalCreatedChatListEvent = { createdChats, since ->
            val created = createdChats.singleOrNull()
            if (created == null || since >= changeSequence) null
            else
                chatEventWire(
                    eventId,
                    changeSequence,
                    created.str("clientThreadId"),
                    kind,
                    extra = if (kind == "project_updated") ",\"projectId\":null" else "",
                )
        }
        if (kind == "deleted") {
            fixture.chats.commandResponse = { request ->
                val id = fixture.created.singleOrNull()?.str("clientThreadId")
                if (
                    id != null &&
                        request.method == "GET" &&
                        request.requestUrl?.encodedPath == "/api/chat-threads/$id"
                ) {
                    errorResponse("NOT_FOUND", "Chat was deleted", 404)
                } else originalResponses(request)
            }
            fixture.chats.projectEvents =
                projectCreatedEventsHandler({ fixture.created.singleOrNull()?.str("projectId") })
        }
        startComposer()
        chooseNewProjectName("Interviews")
        input.performTextInput("First message for Interviews")
        send.assertIsEnabled().performClick()
        awaitConversation { fixture.inputs.size == 1 }
        back.performClick()
        current.sendGate.countDown()
        return fixture.created.single().str("clientThreadId")
    }

    @Test
    fun aSystemShareWaitsForTheProjectFirstInputBeforeOpeningAFreshDraft() {
        val current = app
        holdCreatedReceipts()
        startComposer { openProjectDraft("Research") }
        input.performTextInput("First message for the Project")
        send.assertIsEnabled().performClick()
        awaitConversation {
            current.fixture.inputs.size == 1 &&
                editor?.uiState?.value?.entry(ComposerTarget(projectId = CHAT_PROJECT))?.pending !=
                    null
        }
        val share = IncomingShare(text = "Shared question for a separate chat")
        compose.runOnIdle { current.incomingShares.submit(share) }
        compose.runOnIdle { assertEquals(share.id, current.incomingShares.pending.value?.id) }
        current.sendGate.countDown()
        waitExists(hasSetTextAction() and hasText(share.text))
        assertNull(current.incomingShares.pending.value)
        assertEquals(CHAT_PROJECT, current.fixture.created.single().str("projectId"))
    }

    @Test
    fun aFirstSendWithListReadbackAlreadyAvailableKeepsFocusAndSelection() {
        val current = app
        // List publication can proceed while every authoritative input receipt is held.
        holdCreatedReceipts()
        current.fixture.chats.historyCatchUp = {
            jsonResponse("""{"events":{},"notFoundThreads":[]}""")
        }
        startComposer { openProjectDraft("Research") }
        val chats = activeChats()
        val prompt = "First message in the selected Project"
        input.performTextInput(prompt)
        send.assertIsEnabled().performClick()
        // The bubble appears immediately. The slow-send indicator follows on the test clock.
        awaitConversation {
            val id = current.fixture.inputs.keys.singleOrNull() ?: return@awaitConversation false
            messageText(id, prompt).isDisplayed()
        }
        val create = current.fixture.created.single()
        assertEquals(CHAT_PROJECT, create.str("projectId"))
        val threadId = create.str("clientThreadId")
        compose.runOnIdle { chats.refreshList() }
        awaitConversation { chats.uiState.value.threads.any { it.id == threadId } }
        val pending =
            checkNotNull(
                editor?.uiState?.value?.entry(ComposerTarget(projectId = CHAT_PROJECT))?.pending,
            )
        assertSlowSendShown(pending.eventId)
        hint.assertDoesNotExist()
        input.assertContentDescriptionEquals("Message")
        assertDisplayed("Research")
        val next = "Draft while waiting for confirmation"
        val selection = TextRange(3, 9)
        input.performClick()
        input.performTextReplacement(next)
        input.performTextInputSelection(selection)
        val editorId = input.assertIsFocused().fetchSemanticsNode().id
        val pendingCard = card.bounds()
        val viewport = tag("conversation").bounds()
        current.sendGate.countDown()
        waitExists(hasText("New conversation"))
        input.assertIsFocused()
        assertEditorPreserved(next, selection, editorId)
        assertEquals(
            listOf("Message"),
            input.fetchSemanticsNode().config[SemanticsProperties.ContentDescription],
        )
        assertEquals(pendingCard, card.bounds())
        assertEquals(viewport, tag("conversation").bounds())
        waitGone(hasTestTag("composer_destination"))
        hint.assertDoesNotExist()
        assertDisplayed("Research")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun deletingTheTargetedProjectRecoversAnUnsentNewChatDraftToWorkspaceNewChat() {
        val current = app
        val fallback = current.fixture.chats.commandResponse
        val deleteGate = LatchGate()
        current.fixture.chats.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath
            when {
                request.method == "DELETE" && path == "/api/projects/$CHAT_PROJECT" -> {
                    deleteGate.hold()
                    httpStatusResponse(409)
                }
                request.method == "DELETE" && path == "/api/projects/$SecondProject" ->
                    httpStatusResponse(204)
                else -> fallback(request)
            }
        }
        val sheetSecondProject = hasText(LongProjectName) and !inTag("chat_list")
        startComposer(open = null)
        hint.performTouchInput { click() }
        awaitMatch(sheetSecondProject).performClick()
        assertDestination(LongProjectName)
        openProjectDraft("Research")
        val draft = "Keep my unsent Project draft"
        val selection = TextRange(5, 14)
        input.performTextInput(draft)
        input.performTextInputSelection(selection)
        val editorId = input.fetchSemanticsNode().id
        assertDestination("Research")
        releaseLatches(deleteGate.release) {
            deleteProjectFromList("Research")
            assertMissing("Delete project?")
            chatListRow("Research").assertDoesNotExist()
            assertDestination(null)
            assertEditorPreserved(draft, selection, editorId)
            compose.waitUntil(10_000) { deleteGate.started.count == 0L }
        }
        val inListFeedback = inTag("chat_list_feedback")
        waitExists(hasText("Couldn’t delete the project.") and inListFeedback)
        chatListRow("Research").assertIsDisplayed()
        assertDestination(null)
        assertEditorPreserved(draft, selection, editorId)
        openProjectDraft("Research")
        assertDestination("Research")
        input.performTextInputSelection(selection)
        val secondEditorId = input.fetchSemanticsNode().id
        hint.performTouchInput { click() }
        awaitMatch(sheetSecondProject).performClick()
        assertDestination(LongProjectName)
        deleteProjectFromList(LongProjectName)
        assertDestination(null)
        assertEditorPreserved(draft, selection, secondEditorId)
    }

    private fun readyWorkspace(): ReadyWorkspace = checkNotNull(sessionState().ready)
}
