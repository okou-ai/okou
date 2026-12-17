package ai.okou.android

import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerProjectNameInputLimit
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ProjectNameLimit
import ai.okou.android.share.IncomingShare
import androidx.activity.ComponentDialog
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ProjectComposerRootApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ProjectComposerDestinationTest : ChatComposerRootTestFixture() {
    private val hint
        get() = compose.onNodeWithTag("composer_destination", useUnmergedTree = true)

    private val input
        get() = compose.onNodeWithTag("message_input")

    private val card
        get() = compose.onNodeWithTag("chat_input_card")

    private fun openProjectDraft(name: String) {
        compose.waitUntilExactlyOneExists(hasText(name), 10_000)
        compose.onNodeWithText(name).performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("New chat in this Project").assertIsDisplayed().performClick()
    }

    private fun assertDestination(name: String) {
        compose
            .onNodeWithTag("composer_destination")
            .assertContentDescriptionEquals("Send to $name")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
        input.assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ContentDescription,
                listOf("Message. Send to $name"),
            ),
        )
        val targetBounds = hint.assertIsDisplayed().getUnclippedBoundsInRoot()
        val cardBounds = card.getUnclippedBoundsInRoot()
        assertEquals(cardBounds.left, targetBounds.left)
        assertEquals(6f, (cardBounds.top - targetBounds.bottom).value, 1f)
        assertTrue(targetBounds.right <= cardBounds.right)
    }

    @Test
    fun projectEntryPointsRelabelTheSharedDraftWithoutChangingTheLayout() {
        val app = compose.activity.application as ProjectComposerRootApplication
        app.contextGate.countDown()
        compose.onNodeWithText("New chat").performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        val draft = "Shared workspace draft"
        input.performTextReplacement(draft)
        val welcome = compose.onNodeWithText(app.getString(R.string.conversation_welcome))
        val welcomeBounds = welcome.getUnclippedBoundsInRoot()
        val cardBounds = card.getUnclippedBoundsInRoot()
        assertDestination("Outside Projects")
        val back = compose.onNodeWithContentDescription("Back")

        back.performClick()
        compose.waitUntilExactlyOneExists(hasText("Research"), 10_000)
        val projectRow = compose.onNodeWithText("Research")
        val collapsed = SemanticsMatcher.keyIsDefined(SemanticsActions.Expand)
        projectRow.assert(collapsed)
        projectRow.performTouchInput { swipe(center, center - Offset(96.dp.toPx(), 0f)) }
        projectRow.assert(collapsed)
        input.assertDoesNotExist()
        projectRow.performTouchInput { swipe(center, center + Offset(96.dp.toPx(), 0f)) }
        assertDestination("Research")
        input.assertTextContains(draft)
        assertEquals(welcomeBounds, welcome.getUnclippedBoundsInRoot())
        assertEquals(cardBounds, card.getUnclippedBoundsInRoot())

        back.performClick()
        openProjectDraft(LongProjectName)
        assertDestination(LongProjectName)
        input.assertTextContains(draft)
        val layouts = mutableListOf<TextLayoutResult>()
        compose
            .onNode(
                hasText("Send to $LongProjectName") and
                    hasAnyAncestor(hasTestTag("composer_destination")),
                useUnmergedTree = true,
            )
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
        assertEquals(1, layouts.single().lineCount)
        assertTrue(layouts.single().isLineEllipsized(0))

        input.performTextReplacement("Draft edited in the second Project")
        back.performClick()
        openProjectDraft("Research")
        assertDestination("Research")
        input.assertTextContains("Draft edited in the second Project")
        back.performClick()
        compose.onNodeWithText("Research").performClick()
        // Project metadata and chat rows are published independently.
        val projectChat = hasText("Project chat") and hasTestTag("chat_$CHAT_IN_PROJECT")
        compose.waitUntilExactlyOneExists(projectChat, 10_000)
        compose.onNode(projectChat).performClick()
        compose.onNodeWithText("Research").assertIsDisplayed()
        input.assertIsDisplayed()
        hint.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun pickerAndUnconfirmedProjectNameSurviveActivityRecreation() {
        val app = compose.activity.application as ProjectComposerRootApplication
        app.contextGate.countDown()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        val newProject = compose.onNodeWithText("New Project")
        val name =
            compose.onNode(
                hasSetTextAction() and hasAnyAncestor(hasTestTag("create_project_sheet")),
            )
        val useName = compose.onNodeWithText("Use this name")

        hint.performClick()
        newProject.assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        newProject.assertIsDisplayed().performClick()

        val rawName = "a".repeat(ComposerProjectNameInputLimit)
        name.performTextReplacement(rawName)
        name.performTextReplacement(rawName + "b")
        name.assertTextContains(rawName)
        val selection = TextRange(4)
        name.performTextInputSelection(selection)
        useName.performClick()
        val lengthError = app.getString(R.string.chat_project_name_too_long, ProjectNameLimit)
        compose.onNodeWithText(lengthError).assertIsDisplayed()

        // MainActivity enforces the shared, whole-Bundle budget during recreation.
        compose.activityRule.scenario.recreate()
        name.assertTextContains(rawName)
        assertEquals(
            selection,
            name.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
        compose.onNodeWithText(lengthError).assertIsDisplayed()

        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() as ComponentDialog }
        compose.runOnIdle { dialog.onBackPressedDispatcher.onBackPressed() }
        name.assertDoesNotExist()
        assertDestination("Outside Projects")

        hint.performClick()
        newProject.performClick()
        assertEquals("", name.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        compose.onNodeWithText(lengthError).assertDoesNotExist()
        name.performTextInput("Interviews")
        useName.performClick()
        name.assertDoesNotExist()
        assertDestination("Interviews")
        compose.activityRule.scenario.recreate()
        name.assertDoesNotExist()
        assertDestination("Interviews")

        hint.performClick()
        newProject.performClick()
        assertEquals(
            "Interviews",
            name.fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
        )
        name.performTextReplacement("Interviews draft")
        compose.activityRule.scenario.recreate()
        name.assertTextContains("Interviews draft")
        val secondDialog = compose.runOnIdle { ShadowDialog.getLatestDialog() as ComponentDialog }
        compose.runOnIdle { secondDialog.onBackPressedDispatcher.onBackPressed() }
        name.assertDoesNotExist()
        assertDestination("Interviews")
        hint.performClick()
        newProject.performClick()
        assertEquals(
            "Interviews",
            name.fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
        )
    }

    @Test
    fun warmShareDismissesOpenProjectComposerNameEditorWithoutReopeningOnReturn() {
        val app = compose.activity.application as ProjectComposerRootApplication
        app.contextGate.countDown()
        openProjectDraft("Research")
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        val newProject = compose.onNodeWithText("New Project")
        val name =
            compose.onNode(
                hasSetTextAction() and hasAnyAncestor(hasTestTag("create_project_sheet")),
            )

        hint.performClick()
        newProject.assertIsDisplayed().performClick()
        name.performTextInput("Stale name")

        compose.runOnIdle { app.incomingShares.submit(IncomingShare(text = "Shared note")) }
        compose.waitUntilExactlyOneExists(hasText("Shared note"), 10_000)
        name.assertDoesNotExist()
        assertDestination("Outside Projects")

        compose.onNodeWithContentDescription("Back").performClick()
        openProjectDraft("Research")
        assertDestination("Research")
        name.assertDoesNotExist()
        newProject.assertDoesNotExist()

        hint.performClick()
        newProject.assertIsDisplayed().performClick()
        assertEquals("", name.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    @Test
    fun selectingOrNamingADestinationKeepsTheEditorAndSendsOneRequest() {
        val app = compose.activity.application as ProjectComposerRootApplication
        app.contextGate.countDown()
        compose.onNodeWithText("New chat").performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        val session = compose.runOnIdle {
            ViewModelProvider(compose.activity)[SessionModel::class.java]
        }
        awaitConversation {
            session.uiState.value.ready?.chats?.uiState?.value?.projects?.any {
                it.id == CHAT_PROJECT
            } == true
        }
        val chats = checkNotNull(session.uiState.value.ready).chats
        input.performTextInput("Keep this draft")
        val selection = TextRange(1, 5)
        input.performTextInputSelection(selection)
        val editorId = input.fetchSemanticsNode().id
        hint
            .assertTouchHeightIsEqualTo(48.dp, 0.5.dp)
            .performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntilExactlyOneExists(hasText("Research"), 10_000)
        val outside = compose.onNodeWithText("Outside Projects").getUnclippedBoundsInRoot()
        val create = compose.onNodeWithText("New Project").getUnclippedBoundsInRoot()
        val research = compose.onNodeWithText("Research").getUnclippedBoundsInRoot()
        assertTrue(outside.top < create.top && create.top < research.top)
        compose.onNodeWithText("Research").performClick()
        assertDestination("Research")
        input.assertTextContains("Keep this draft")
        assertEquals(
            selection,
            input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
        hint.performTouchInput { click() }
        compose.waitUntilExactlyOneExists(hasText("New project", ignoreCase = true), 10_000)
        compose.onNodeWithText("New project", ignoreCase = true).performClick()
        compose
            .onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("create_project_sheet")))
            .performTextInput("Interviews")
        compose.onNodeWithText("Use this name").performClick()
        assertDestination("Interviews")
        assertEquals(editorId, input.fetchSemanticsNode().id)
        assertEquals(
            selection,
            input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
        assertTrue(
            app.fixture.requests.none {
                it.method == "POST" && it.requestUrl?.encodedPath == "/api/projects"
            },
        )
        compose.onNodeWithContentDescription("Send").performClick()
        awaitConversation { app.fixture.inputs.size == 1 }
        hint.assertDoesNotExist()
        assertEquals(
            "Interviews",
            (app.fixture.inputs.values.single()["destination"] as JsonObject)
                .getValue("name")
                .jsonPrimitive
                .content,
        )
        assertTrue(
            app.fixture.requests.none {
                it.method == "POST" && it.requestUrl?.encodedPath == "/api/chat-threads"
            },
        )
        val created = app.fixture.created.single()
        val projectId = created.getValue("projectId").jsonPrimitive.content
        val threadId = created.getValue("clientThreadId").jsonPrimitive.content
        app.sendGate.countDown()
        awaitConversation { chats.uiState.value.threads.any { it.id == threadId } }
        compose.waitUntilExactlyOneExists(hasText("New conversation"), 10_000)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Interviews").assertDoesNotExist()
        compose.onNodeWithTag("chat_$threadId").assertDoesNotExist()

        app.fixture.chats.projectEvents = { request ->
            val event =
                if (request.requestUrl?.queryParameter("sinceSeqId") == "0")
                    """{"id":"$projectId","seqId":1,"projectId":"$projectId","kind":"created","name":"Interviews","createdAt":"$CHAT_DATE"}"""
                else ""
            jsonResponse(
                """{"events":[$event],"hasMore":false}""",
            )
        }
        compose.runOnIdle { chats.invalidateProjectMetadata() }
        compose.waitUntilExactlyOneExists(hasText("Interviews"), 10_000)
        compose.onNodeWithTag("chat_$threadId").assertIsDisplayed()
    }

    @Test
    fun unavailableProjectKeepsSendDisabledAfterTheSnackbarExpires() {
        val app = compose.activity.application as ProjectComposerRootApplication
        val fallback = app.fixture.chats.commandResponse
        app.fixture.chats.commandResponse = { request ->
            if (request.method == "POST" && request.requestUrl?.encodedPath == "/api/chat/events") {
                jsonResponse(
                        """{"error":{"code":"PROJECT_DESTINATION_UNAVAILABLE","message":"The selected Project is unavailable"}}""",
                    )
                    .setResponseCode(404)
            } else fallback(request)
        }
        app.contextGate.countDown()
        openProjectDraft("Research")
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }

        val prompt = "Keep my Project draft"
        input.performTextInput(prompt)
        val send = compose.onNodeWithContentDescription("Send")
        send.assertIsEnabled().performClick()
        val message = app.getString(R.string.composer_project_target_unavailable)
        val inFeedback = hasText(message) and hasAnyAncestor(hasTestTag("conversation_feedback"))
        compose.waitUntilExactlyOneExists(inFeedback, 10_000)
        val notice = compose.onNode(inFeedback).assertIsDisplayed()
        assertDestination("Research")
        input.assertTextContains(prompt)
        send.assertIsNotEnabled()

        compose.mainClock.advanceTimeBy(5_500)
        notice.assertDoesNotExist()
        send.assertIsNotEnabled()
        hint.assertIsEnabled().performTouchInput { click() }
        compose.onNodeWithText("Outside Projects").performClick()
        assertDestination("Outside Projects")
        input.assertTextContains(prompt)
        send.assertIsEnabled()
    }

    @Test
    fun anExpiredReplayLeavesTheEditorUsableUntilTheOriginalHistoryConfirms() {
        val app = compose.activity.application as ProjectComposerRootApplication
        val fixture = app.fixture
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
                        jsonResponse(
                                """{"error":{"code":"CONFLICT","message":"First input identity is invalid or expired"}}""",
                            )
                            .setResponseCode(409)
                            .setHeader("Retry-After", "0")
                path.endsWith("/status") && "/inputs/" in path -> {
                    checks += path
                    if (checks.size == 2) releaseRetryCheck.await()
                    jsonResponse("""{"error":{"code":"NOT_FOUND","message":"Chat not found"}}""")
                        .setResponseCode(404)
                }
                else -> commandResponse(request)
            }
        }
        app.contextGate.countDown()
        app.sendGate.countDown()
        try {
            compose.onNodeWithText("New chat").performClick()
            captureOwners()
            awaitConversation { editor?.uiState?.value?.journal != null }
            hint.performTouchInput { click() }
            compose.onNodeWithText("New project", ignoreCase = true).performClick()
            compose
                .onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("create_project_sheet")))
                .performTextInput("Interviews")
            compose.onNodeWithText("Use this name").performClick()
            input.performTextInput("Original first message")
            val send = compose.onNodeWithContentDescription("Send")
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
            val threadId = created.getValue("clientThreadId").jsonPrimitive.content
            val projectId = created.getValue("projectId").jsonPrimitive.content
            val eventId = created.getValue("clientEventId").jsonPrimitive.content
            assertEquals(2, sends.get())
            hint.assertDoesNotExist()
            input.assertContentDescriptionEquals("Message")
            compose.onNodeWithText("Interviews").assertDoesNotExist()
            compose
                .onNodeWithContentDescription(app.getString(R.string.voice_record))
                .assertIsDisplayed()
                .assertIsEnabled()
            send.assertDoesNotExist()
            messageDelivery(eventId, "Sending…").assertIsDisplayed()
            input.assertIsEnabled().performTextReplacement("Newer draft")
            send.assertIsNotEnabled()
            awaitConversation { checks.size == 2 }
            messageDelivery(eventId, "Sending…").assertIsDisplayed()
            compose
                .onAllNodes(hasText("Original first message"), useUnmergedTree = true)
                .assertCountEquals(1)
            assertEquals(List(2) { "/api/chat-threads/$threadId/inputs/$eventId/status" }, checks)
            compose.onNodeWithTag("chat_$threadId").assertDoesNotExist()

            fixture.chats.projectEvents = { request ->
                val event =
                    if (request.requestUrl?.queryParameter("sinceSeqId") == "0")
                        """{"id":"$projectId","seqId":1,"projectId":"$projectId","kind":"created","name":"Interviews","createdAt":"$CHAT_DATE"}"""
                    else ""
                jsonResponse("""{"events":[$event],"hasMore":false}""")
            }
            releaseList.countDown()
            compose.runOnIdle {
                val state =
                    ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value
                checkNotNull(
                        state.ready?.chats
                            ?: (state.opening as? OpeningWorkspace.Authorized)?.chats,
                    )
                    .refreshList()
            }
            compose.waitUntilExactlyOneExists(hasText("New conversation"), 10_000)
            input.assertTextContains("Newer draft")
            send.assertIsEnabled()
            hint.assertDoesNotExist()
            compose.onNodeWithText("Interviews").assertIsDisplayed()
            messageDelivery(eventId, "Sending…").assertDoesNotExist()
            compose.onNodeWithTag("chat_list").assertDoesNotExist()
            val workspace = compose.runOnIdle {
                checkNotNull(
                    ViewModelProvider(compose.activity)[SessionModel::class.java]
                        .uiState
                        .value
                        .ready,
                )
            }
            awaitConversation {
                workspace.projectExpansion.state.value.expandedIds?.contains(projectId) == true &&
                    workspace.composer.uiState.value.journal
                        ?.awaitingProjectChildren
                        ?.containsKey(projectId) == false
            }
            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitUntilExactlyOneExists(hasText("Interviews"), 10_000)
            compose.onNodeWithTag("chat_$threadId").assertIsDisplayed()
            assertEquals(setOf(eventId), fixture.inputs.keys)
            assertEquals(2, sends.get())
        } finally {
            releaseList.countDown()
            releaseRetryCheck.countDown()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun anAcceptedProjectChildSettlesWhileWideSearchReplacesTheList() {
        val app = compose.activity.application as ProjectComposerRootApplication
        app.contextGate.countDown()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        hint.performTouchInput { click() }
        compose.onNodeWithText("New project", ignoreCase = true).performClick()
        compose
            .onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("create_project_sheet")))
            .performTextInput("Interviews")
        compose.onNodeWithText("Use this name").performClick()
        input.performTextInput("First message for Interviews")
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        awaitConversation { app.fixture.created.size == 1 }
        val projectId = app.fixture.created.single().getValue("projectId").jsonPrimitive.content
        app.sendGate.countDown()
        val workspace = compose.runOnIdle {
            checkNotNull(
                ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready,
            )
        }
        awaitConversation {
            workspace.composer.uiState.value.journal
                ?.awaitingProjectChildren
                ?.containsKey(projectId) == true
        }

        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("chat_search_query").assertIsDisplayed()
        compose.onNodeWithTag("chat_list").assertDoesNotExist()
        app.fixture.chats.projectEvents = { request ->
            val event =
                if (request.requestUrl?.queryParameter("sinceSeqId") == "0")
                    """{"id":"$projectId","seqId":1,"projectId":"$projectId","kind":"created","name":"Interviews","createdAt":"$CHAT_DATE"}"""
                else ""
            jsonResponse("""{"events":[$event],"hasMore":false}""")
        }
        compose.runOnIdle { workspace.chats.invalidateProjectMetadata() }
        awaitConversation {
            workspace.projectExpansion.state.value.expandedIds?.contains(projectId) == true &&
                workspace.composer.uiState.value.journal
                    ?.awaitingProjectChildren
                    ?.containsKey(projectId) == false
        }
        compose.onNodeWithTag("chat_search_query").assertIsDisplayed()
    }

    @Test
    fun aChatMovedOutsideBeforeItsNewProjectIsListedRemainsVisible() {
        val threadId = sendNamedProjectWithChangedChild("project_updated")

        compose.waitUntilExactlyOneExists(hasTestTag("chat_$threadId"), 10_000)
        compose.onNodeWithTag("chat_$threadId").assertIsDisplayed()
        compose.onNodeWithText("Interviews").assertDoesNotExist()
    }

    @Test
    fun aNewProjectRemainsVisibleWhenItsFirstChatWasAlreadyDeleted() {
        val threadId = sendNamedProjectWithChangedChild("deleted")

        compose.waitUntilExactlyOneExists(hasText("Interviews"), 10_000)
        compose.onNodeWithText("Interviews").assertIsDisplayed()
        compose.onNodeWithTag("chat_$threadId").assertDoesNotExist()
    }

    private fun sendNamedProjectWithChangedChild(kind: String): String {
        val app = compose.activity.application as ProjectComposerRootApplication
        val fixture = app.fixture
        val originalResponses = fixture.chats.commandResponse
        val eventId = UUID.randomUUID().toString()
        val changeSequence = 31L
        // The change is already in the chat feed when the fixture records the send.
        fixture.additionalCreatedChatListEvent = { createdChats, since ->
            val created = createdChats.singleOrNull()
            if (created == null || since >= changeSequence) null
            else
                chatEventWire(
                    id = eventId,
                    seq = changeSequence,
                    thread = created.getValue("clientThreadId").jsonPrimitive.content,
                    kind = kind,
                    extra = if (kind == "project_updated") ",\"projectId\":null" else "",
                )
        }
        if (kind == "deleted") {
            fixture.chats.commandResponse = { request ->
                val created = fixture.created.singleOrNull()
                val id = created?.getValue("clientThreadId")?.jsonPrimitive?.content
                if (
                    id != null &&
                        request.method == "GET" &&
                        request.requestUrl?.encodedPath == "/api/chat-threads/$id"
                ) {
                    jsonResponse("""{"error":{"code":"NOT_FOUND","message":"Chat was deleted"}}""")
                        .setResponseCode(404)
                } else originalResponses(request)
            }
            fixture.chats.projectEvents = { request ->
                val created = fixture.created.singleOrNull()
                val projectId = created?.getValue("projectId")?.jsonPrimitive?.content
                val event =
                    if (
                        projectId != null && request.requestUrl?.queryParameter("sinceSeqId") == "0"
                    )
                        """{"id":"$projectId","seqId":1,"projectId":"$projectId","kind":"created","name":"Interviews","createdAt":"$CHAT_DATE"}"""
                    else ""
                jsonResponse("""{"events":[$event],"hasMore":false}""")
            }
        }
        app.contextGate.countDown()
        compose.onNodeWithText("New chat").performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        hint.performTouchInput { click() }
        compose.waitUntilExactlyOneExists(hasText("New project", ignoreCase = true), 10_000)
        compose.onNodeWithText("New project", ignoreCase = true).performClick()
        compose
            .onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("create_project_sheet")))
            .performTextInput("Interviews")
        compose.onNodeWithText("Use this name").performClick()
        input.performTextInput("First message for Interviews")
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        awaitConversation { fixture.inputs.size == 1 }
        compose.onNodeWithContentDescription("Back").performClick()
        app.sendGate.countDown()
        return fixture.created.single().getValue("clientThreadId").jsonPrimitive.content
    }

    @Test
    fun aSystemShareWaitsForTheProjectFirstInputBeforeOpeningAFreshDraft() {
        val app = compose.activity.application as ProjectComposerRootApplication
        app.fixture.beforeInputStatusReturn = { app.sendGate.await() }
        app.fixture.beforeHistoryReturn = { threadId ->
            if (
                app.fixture.created.any {
                    it.getValue("clientThreadId").jsonPrimitive.content == threadId
                }
            ) {
                app.sendGate.await()
            }
        }
        app.contextGate.countDown()
        openProjectDraft("Research")
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        input.performTextInput("First message for the Project")
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        awaitConversation {
            app.fixture.inputs.size == 1 &&
                editor?.uiState?.value?.entry(ComposerTarget(projectId = CHAT_PROJECT))?.pending !=
                    null
        }

        val share = IncomingShare(text = "Shared question for a separate chat")
        compose.runOnIdle { app.incomingShares.submit(share) }
        compose.runOnIdle { assertEquals(share.id, app.incomingShares.pending.value?.id) }

        app.sendGate.countDown()
        compose.waitUntilExactlyOneExists(hasSetTextAction() and hasText(share.text), 10_000)
        assertNull(app.incomingShares.pending.value)
        assertEquals(
            CHAT_PROJECT,
            app.fixture.created.single().getValue("projectId").jsonPrimitive.content,
        )
    }

    @Test
    fun aFirstSendWithListReadbackAlreadyAvailableKeepsFocusAndSelection() {
        val app = compose.activity.application as ProjectComposerRootApplication
        // List publication can proceed while every authoritative input receipt is held.
        app.fixture.beforeInputStatusReturn = { app.sendGate.await() }
        app.fixture.beforeHistoryReturn = { threadId ->
            if (
                app.fixture.created.any {
                    it.getValue("clientThreadId").jsonPrimitive.content == threadId
                }
            )
                app.sendGate.await()
        }
        app.fixture.chats.historyCatchUp = {
            jsonResponse("""{"events":{},"notFoundThreads":[]}""")
        }
        app.contextGate.countDown()
        openProjectDraft("Research")
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        val chats = compose.runOnIdle {
            val state = ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value
            checkNotNull(
                state.ready?.chats ?: (state.opening as? OpeningWorkspace.Authorized)?.chats,
            )
        }
        val first = "First message in the selected Project"
        input.performTextInput(first)
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        awaitConversation { app.fixture.inputs.size == 1 }
        val create = app.fixture.created.single()
        assertEquals(CHAT_PROJECT, create.getValue("projectId").jsonPrimitive.content)
        val threadId = create.getValue("clientThreadId").jsonPrimitive.content
        compose.runOnIdle { chats.refreshList() }
        awaitConversation { chats.uiState.value.threads.any { it.id == threadId } }
        val pending =
            checkNotNull(
                editor?.uiState?.value?.entry(ComposerTarget(projectId = CHAT_PROJECT))?.pending,
            )
        messageDelivery(pending.eventId, "Sending…").assertIsDisplayed()
        hint.assertDoesNotExist()
        input.assertContentDescriptionEquals("Message")
        compose.onNodeWithText("Research").assertIsDisplayed()

        val next = "Draft while waiting for confirmation"
        val selection = TextRange(3, 9)
        input.performClick()
        input.performTextReplacement(next)
        input.performTextInputSelection(selection)
        val editorId = input.assertIsFocused().fetchSemanticsNode().id
        val pendingCard = card.getUnclippedBoundsInRoot()
        val viewport = compose.onNodeWithTag("conversation").getUnclippedBoundsInRoot()

        app.sendGate.countDown()
        compose.waitUntilExactlyOneExists(hasText("New conversation"), 10_000)
        input.assertIsFocused().assertTextContains(next)
        val activeEditor = input.fetchSemanticsNode()
        assertEquals(listOf("Message"), activeEditor.config[SemanticsProperties.ContentDescription])
        assertEquals(editorId, activeEditor.id)
        assertEquals(selection, activeEditor.config[SemanticsProperties.TextSelectionRange])
        assertEquals(pendingCard, card.getUnclippedBoundsInRoot())
        assertEquals(viewport, compose.onNodeWithTag("conversation").getUnclippedBoundsInRoot())
        compose.waitUntilDoesNotExist(hasTestTag("composer_destination"), 10_000)
        hint.assertDoesNotExist()
        compose.onNodeWithText("Research").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun deletingTheTargetedProjectRecoversAnUnsentNewChatDraftToWorkspaceNewChat() {
        val app = compose.activity.application as ProjectComposerRootApplication
        val fallback = app.fixture.chats.commandResponse
        val deleteStarted = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        app.fixture.chats.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath
            when {
                request.method == "DELETE" && path == "/api/projects/$CHAT_PROJECT" -> {
                    deleteStarted.countDown()
                    releaseDelete.await()
                    MockResponse().setResponseCode(409)
                }
                request.method == "DELETE" && path == "/api/projects/$SecondProject" ->
                    MockResponse().setResponseCode(204)
                else -> fallback(request)
            }
        }
        app.contextGate.countDown()
        val sheetSecondProject =
            hasText(LongProjectName) and !hasAnyAncestor(hasTestTag("chat_list"))
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        hint.performTouchInput { click() }
        compose.waitUntilExactlyOneExists(sheetSecondProject, 10_000)
        compose.onNode(sheetSecondProject).performClick()
        assertDestination(LongProjectName)
        openProjectDraft("Research")

        val draft = "Keep my unsent Project draft"
        val selection = TextRange(5, 14)
        input.performTextInput(draft)
        input.performTextInputSelection(selection)
        val editorId = input.fetchSemanticsNode().id
        assertDestination("Research")
        try {
            compose
                .onNode(hasText("Research") and hasAnyAncestor(hasTestTag("chat_list")))
                .performSemanticsAction(SemanticsActions.OnLongClick)
            compose.onNodeWithText("Delete Project").performClick()
            compose.onNodeWithText("Delete Project").performClick()
            compose.onNodeWithText("Delete Project?").assertDoesNotExist()
            compose
                .onNode(hasText("Research") and hasAnyAncestor(hasTestTag("chat_list")))
                .assertDoesNotExist()
            assertDestination("Outside Projects")
            input.assertTextContains(draft)
            assertEquals(editorId, input.fetchSemanticsNode().id)
            assertEquals(
                selection,
                input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
            )
            compose.waitUntil(10_000) { deleteStarted.count == 0L }
        } finally {
            releaseDelete.countDown()
        }
        val inListFeedback = hasAnyAncestor(hasTestTag("chat_list_feedback"))
        compose.waitUntilExactlyOneExists(
            hasText("Couldn’t delete the Project.") and inListFeedback,
            10_000,
        )
        compose
            .onNode(hasText("Research") and hasAnyAncestor(hasTestTag("chat_list")))
            .assertIsDisplayed()
        assertDestination("Outside Projects")
        input.assertTextContains(draft)
        assertEquals(editorId, input.fetchSemanticsNode().id)
        assertEquals(
            selection,
            input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )

        openProjectDraft("Research")
        assertDestination("Research")
        input.performTextInputSelection(selection)
        val secondEditorId = input.fetchSemanticsNode().id
        hint.performTouchInput { click() }
        compose.waitUntilExactlyOneExists(sheetSecondProject, 10_000)
        compose.onNode(sheetSecondProject).performClick()
        assertDestination(LongProjectName)
        compose
            .onNode(hasText(LongProjectName) and hasAnyAncestor(hasTestTag("chat_list")))
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Delete Project").performClick()
        compose.onNodeWithText("Delete Project").performClick()
        assertDestination("Outside Projects")
        input.assertTextContains(draft)
        assertEquals(secondEditorId, input.fetchSemanticsNode().id)
        assertEquals(
            selection,
            input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
    }
}
