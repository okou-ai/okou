package ai.okou.android

import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.chat.ComposerTarget as Target
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.feature.composer.R as ComposerR
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import java.util.concurrent.*
import kotlinx.serialization.json.JsonObject
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

private const val SecondProject = "44444444-4444-4444-8444-555555555555"
private const val LongProjectName =
    "Research notes for the winter customer interviews and the international launch next spring"

open class ProjectComposerRootApplication : ComposerRootApplication() {
    override fun onCreate() {
        super.onCreate()
        remoteDeviceDirectoryService = fixture.workspace.remoteDeviceDirectory
        fixture.chats.projects = {
            """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"},{"id":"$SecondProject","name":"$LongProjectName","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":null,"latestSeqId":0}"""
                .toJsonResponse()
        }
    }
}

class EmptyProjectComposerApplication : ProjectComposerRootApplication() {
    override fun onCreate() {
        super.onCreate()
        fixture.chats.setInitialEvents("")
        fixture.chats.indicators = { """{"threads":{},"unreadAt":{}}""".toJsonResponse() }
        fixture.chats.projects = { httpStatusResponse(400) }
    }
}

@Config(application = ProjectComposerRootApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal abstract class ProjectComposerRootTestFixture : ChatComposerRootTestFixture() {
    protected val app
        get() = compose.activity.application as ProjectComposerRootApplication

    protected val input
        get() = tag("message_input")

    protected val send
        get() = desc("Send")

    protected fun startComposer(open: (() -> Unit)? = { text("New Message").performClick() }) {
        app.contextGate.countDown()
        if (open != null) open()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
    }
}

internal class WorkspaceFirstSendNavigationTest : ProjectComposerRootTestFixture() {
    private val back
        get() = desc("Back")

    private fun openProjectDraft(name: String) {
        awaitLabel(name).performSemanticsAction(SemanticsActions.OnLongClick)
        node(hasText("New chat") and inTag("workspace_popup")).assertDisplayedAndClick()
    }

    private fun sessionState() = onIdle { compose.activity.sessionModel().uiState.value }

    private fun activeChats() =
        sessionState().let {
            checkNotNull(it.ready?.chats ?: (it.opening as? OpeningWorkspace.Authorized)?.chats)
        }

    private fun holdCreatedReceipts() {
        val fixture = app.fixture
        val sendGate = app.sendGate
        fixture.beforeInputStatusReturn = { sendGate.await() }
        fixture.beforeHistoryReturn = { threadId ->
            if (fixture.created.any { it.str("clientThreadId") == threadId }) sendGate.await()
        }
    }

    @Test
    @Config(application = EmptyProjectComposerApplication::class)
    fun firstChatWaitingForItsNewProjectOffersOnlyInlineProjectRetry() {
        val current = app
        val api = current.fixture.chats
        holdCreatedReceipts()
        api.historyCatchUp = { emptyCatchUpResponse() }
        startComposer()
        val chats = activeChats()
        unmergedTag("composer_destination").performClick()
        text("New project").assertDisplayedAndClick()
        desc("Project name").performTextInput("Interviews")
        text("Use this name").performClick()
        input.performTextInput("First interview")
        send.assertEnabledAndClick()
        awaitConversation { current.fixture.inputs.size == 1 }
        val created = current.fixture.created.single()
        val threadId = created.str("clientThreadId")
        val projectId = created.str("projectId")
        api.setInitialEvents(
            chatEventWire(
                id = created.str("eventId"),
                thread = threadId,
                title = "Interview notes",
                extra = ",\"projectId\":\"$projectId\"",
            ),
        )
        onIdle { chats.refreshList() }
        awaitConversation { chats.uiState.value.threads.singleOrNull()?.id == threadId }

        val projects = LatchGate()
        projects.holdWhile {
            api.projects = {
                projects.hold()
                httpStatusResponse(400)
            }
            current.sendGate.signalAndAwait {
                awaitConversation {
                    projects.isStarted && editor?.uiState?.value?.firstInputPending == false
                }
            }
            clickBackAndExpect { waitTag("chat_list") }
            tag("chat_$threadId").assertDoesNotExist()
        }
        awaitTagNode("chat_list_first_read_status").assertIsDisplayed()
        node(listFeedback("Retry")).assertDoesNotExist()
        val retry = text("Retry").assertIsDisplayed()

        val reads = CopyOnWriteArrayList<String>()
        api.interceptCommand { request ->
            when (val path = checkNotNull(request.requestUrl).encodedPath) {
                "/api/chat-threads/snapshot",
                "/api/chat-threads/events",
                "/api/indicators",
                "/api/projects/snapshot",
                "/api/projects/events" -> reads += path
            }
            null
        }
        api.projects = {
            """{"projects":[{"id":"$projectId","name":"Interviews","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":null,"latestSeqId":0}"""
                .toJsonResponse()
        }
        retry.performClick()
        awaitTagNode("chat_$threadId").assertIsDisplayed()
        text("Interviews").assertIsDisplayed()
        text("Interview notes").assertIsDisplayed()
        retry.assertDoesNotExist()
        assertEquals(listOf("/api/projects/snapshot", "/api/projects/events"), reads)
    }

    @Test
    fun wideningTheListAfterAFirstSendKeepsTheWelcomeDraftSeparate() =
        widenListDuringFirstSend(acceptedBeforeResize = true)

    @Test
    fun wideningTheListDuringAPendingFirstSendKeepsTheDraftWithItsTranscript() =
        widenListDuringFirstSend(acceptedBeforeResize = false)

    private fun widenListDuringFirstSend(acceptedBeforeResize: Boolean) {
        val current = app
        holdCreatedReceipts()
        current.fixture.chats.historyCatchUp = { emptyCatchUpResponse() }
        startComposer()
        val chats = activeChats()
        input.performTextInput("First conversation")
        send.assertEnabledAndClick()
        awaitConversation { current.fixture.inputs.size == 1 }
        val threadId = current.fixture.created.single().str("clientThreadId")
        val followUp = "Only for the first conversation"
        input.performTextInput(followUp)
        back.clickAndExpect { waitTag("chat_list") }
        onIdle { chats.refreshList() }
        awaitConversation { chats.uiState.value.threads.any { it.id == threadId } }
        if (acceptedBeforeResize) {
            current.sendGate.signalAndAwait {
                awaitConversation {
                    editor?.uiState?.value?.entry(Target(threadId))?.receipt != null
                }
            }
        }

        withQualifiers("en-rUS-w1200dp-h800dp", recreate = ::recreate) {
            val sendEnabled = hasContentDescription("Send") and isEnabled()
            if (acceptedBeforeResize) {
                waitTag("workspace_new_chat")
                assertEquals(
                    "",
                    input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
                )
                input.performTextInput("Start another conversation")
                send.assertIsEnabled()
                tag("chat_$threadId").clickAndExpect { waitTag("conversation") }
                waitExists(sendEnabled)
            } else {
                waitTag("conversation")
                input.assertTextContains(followUp)
                send.assertIsNotEnabled()
                val selection = TextRange(3, 9)
                input.performClick()
                input.performTextInputSelection(selection)
                input.assertIsFocused()
                current.sendGate.signalAndAwait { waitExists(sendEnabled) }
                assertEquals(selection, input.assertIsFocused().selectionRange())
            }
            input.assertTextContains(followUp)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun firstSendConfirmationKeepsSettingsOpenAndHandsOffTheDraftOnReturn() {
        val current = app
        holdCreatedReceipts()
        current.fixture.chats.historyCatchUp = { emptyCatchUpResponse() }
        startComposer { openProjectDraft("Research") }
        val chats = activeChats()
        input.performTextInput("Start a Project chat")
        send.assertEnabledAndClick()
        awaitConversation { current.fixture.inputs.size == 1 }
        val threadId = current.fixture.created.single().str("clientThreadId")
        onIdle { chats.refreshList() }
        awaitConversation { chats.uiState.value.threads.any { it.id == threadId } }

        val followUp = "Keep this while in Settings"
        input.performTextInput(followUp)
        val settings = hasText("Settings") and hasClickAction().not()
        desc("Settings").clickAndExpect { waitExists(settings) }
        current.sendGate.signalAndAwait {
            awaitConversation { editor?.uiState?.value?.entry(Target(threadId))?.receipt != null }
        }
        node(settings).assertIsDisplayed()

        clickBackAndExpect { waitExists(hasContentDescription("Send") and isEnabled()) }
        input.assertTextContains(followUp)
        tag("conversation").assertIsDisplayed()
    }
}

internal class ProjectComposerDestinationTest : ProjectComposerRootTestFixture() {
    private val hint
        get() = unmergedTag("composer_destination")

    private val newProject
        get() = text("New project")

    private val useThisName
        get() = text("Use this name")

    private val projectNameInput
        get() = desc("Project name")

    private fun openNewProjectEditor() {
        hint.performClick()
        newProject.assertDisplayedAndClick()
    }

    private fun projectNameText() =
        projectNameInput.fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun discardProjectEdits() {
        text("Cancel").clickAndExpect { text("Discard").assertIsDisplayed() }
        text("Discard").clickAndExpect { projectNameInput.assertDoesNotExist() }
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
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun pickerAndUnconfirmedProjectNameSurviveActivityRecreation() {
        startComposer(open = null)
        hint.clickAndExpect { newProject.assertIsDisplayed() }
        recreate()
        newProject.assertDisplayedAndClick()
        val rawName = "a".repeat(ComposerProjectNameInputLimit)
        projectNameInput.performTextReplacement(rawName)
        projectNameInput.performTextReplacement(rawName + "b")
        projectNameInput.assertTextContains(rawName)
        val selection = TextRange(4)
        projectNameInput.performTextInputSelection(selection)
        useThisName.performClick()
        val lengthError = str(ChatListR.string.chat_project_name_too_long, ProjectNameLimit)
        text(lengthError).assertIsDisplayed()
        // MainActivity enforces the shared, whole-Bundle budget during recreation.
        recreate()
        projectNameInput.assertTextContains(rawName)
        assertEquals(selection, projectNameInput.selectionRange())
        text(lengthError).assertIsDisplayed()
        discardProjectEdits()
        assertDestination(null)
        openNewProjectEditor()
        assertEquals("", projectNameText())
        text(lengthError).assertDoesNotExist()
        projectNameInput.performTextInput("Interviews")
        useThisName.clickAndExpect { projectNameInput.assertDoesNotExist() }
        assertDestination("Interviews")
        recreate()
        projectNameInput.assertDoesNotExist()
        assertDestination("Interviews")
        openNewProjectEditor()
        assertEquals("Interviews", projectNameText())
        projectNameInput.performTextReplacement("Interviews draft")
        recreate()
        projectNameInput.assertTextContains("Interviews draft")
        discardProjectEdits()
        assertDestination("Interviews")
        openNewProjectEditor()
        assertEquals("Interviews", projectNameText())
    }

    @Test
    fun clearingTheFolderCannotTurnAnEarlierConfirmationIntoANameOnlyDestination() {
        app.fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") {
            mentionDevices("Studio")
        }
        startComposer()
        val composer = checkNotNull(editor)
        val folder = ProjectFolder("host", "/home/notes", "/home", "Studio")
        val saved = DraftSendDestination(projectName = "Interviews", folder = folder)
        onIdle { composer.selectDestination(Target(), saved) }
        openNewProjectEditor()
        awaitLabel("Studio").assertIsDisplayed()
        projectNameInput.performTextReplacement("  Field notes ")
        clickBeforeNextFrame(desc("Clear folder"), text("Use this project"))
        useThisName.assertIsEnabled()
        onIdle { assertEquals(saved, composer.uiState.value.entry(Target()).sendDestination) }
        projectNameInput.performImeAction()
        assertDestination("Field notes")
        onIdle {
            assertEquals(
                DraftSendDestination(projectName = "Field notes"),
                composer.uiState.value.entry(Target()).sendDestination,
            )
        }
        assertTrue(app.fixture.inputs.isEmpty())
        assertTrue(
            app.fixture.requests.none {
                it.method == "POST" && it.requestUrl?.encodedPath == "/api/projects"
            },
        )
    }

    private fun selectProjectForHomeDraft(draft: String) {
        startComposer()
        hint.performClick()
        awaitLabel("Research").clickAndExpect { assertDestination("Research") }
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
        val tap = send.clickAction()
        val composer = checkNotNull(editor)
        onIdle {
            assertTrue(composer.recoverDeletedProjectDraft(Target()) { it == CHAT_PROJECT })
            assertTrue(tap())
            assertFalse(composer.uiState.value.firstInputPending)
        }
        assertDestination(null)
        input.assertTextContains(draft)
        send.assertIsEnabled().clickAndExpect { assertSentOutside(draft) }
    }

    @Test
    fun recoveringTheProjectDraftRequiresFreshConfirmationToSkipAttachments() {
        val draft = "Keep this with the file"
        selectProjectForHomeDraft(draft)
        val target = Target()
        val composer = checkNotNull(editor)
        val file =
            checkNotNull(app.journalStore).registerAttachment("notes.txt", failingInputStream())
        onIdle { composer.addAttachments(DraftInput(target.key), listOf(file)) }
        val failed =
            hasContentDescription("notes.txt") and
                stateDesc(str(ComposerR.string.chat_attachment_unavailable))
        waitExists(failed)
        val confirmation = str(ComposerR.string.composer_skip_attachments_title)
        send.clickAndExpect { awaitLabel(confirmation).assertIsDisplayed() }
        onIdle { assertTrue(composer.recoverDeletedProjectDraft(target) { it == CHAT_PROJECT }) }
        waitGone(hasText(confirmation))
        assertDestination(null)
        input.assertTextContains(draft)
        node(failed).assertIsDisplayed()
        assertTrue(app.fixture.inputs.isEmpty())
        send.assertEnabledAndClick()
        awaitLabel(str(ComposerR.string.composer_skip_attachments_send)).performClick()
        assertSentOutside(draft)
    }
}
