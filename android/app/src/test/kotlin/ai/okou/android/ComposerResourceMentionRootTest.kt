package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.feature.conversation.R as ConversationR
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import java.util.concurrent.CountDownLatch
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

class MentionRootApplication : ComposerRootApplication() {
    override fun onCreate() {
        super.onCreate()
        remoteDeviceDirectoryService = fixture.service.remoteDeviceDirectory
        fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") { mentionDevices("Weekly") }
        fixture.chats.interceptCommandPath(MentionCandidatesPath, "GET") {
            mentionArtifacts("Weekly")
        }
    }
}

@Config(application = MentionRootApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerResourceMentionRootTest : ChatComposerRootTestFixture() {
    private val app
        get() = compose.activity.application as MentionRootApplication

    private val fixture
        get() = app.fixture

    private val computer = hasContentDescription("Weekly, Computer")
    private val artifact = hasContentDescription("Weekly, Artifact · Project chat")
    private val newChat = ComposerTarget()
    private val existing = ComposerTarget(CHAT_IN_PROJECT)
    private val workspacePath = "/api/chat-drafts/composer"

    private fun open(
        existingChat: Boolean = false,
        feedback: Boolean = false,
    ): SemanticsNodeInteraction {
        app.contextGate.countDown()
        app.sendGate.signalAndAwait { waitExists(hasText("Research")) }
        if (existingChat) {
            text("Research").clickAndExpect { waitTag("chat_$CHAT_IN_PROJECT") }
            tag("chat_$CHAT_IN_PROJECT").performClick()
        } else text(str(ChatListR.string.chat_new_message)).performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        if (!existingChat) destination(CHAT_PROJECT)
        if (!feedback) waitExists(hasTestTag("message_input") and isEnabled())
        return input()
    }

    private fun destination(id: String?) {
        onIdle { checkNotNull(editor).selectDestination(newChat, DraftSendDestination(id)) }
    }

    private fun sentParts(): List<JsonObject> {
        awaitConversation { fixture.inputs.isNotEmpty() }
        return fixture.inputs.values
            .single()
            .getValue("userMessage")
            .jsonObject
            .getValue("parts")
            .jsonArray
            .map { it.jsonObject }
    }

    private fun confirm(vararg references: HistoryInlineReference) {
        val id = fixture.inputs.keys.single()
        val history = readySession().history
        awaitConversation {
            val transcript = history.uiState.value.transcript
            transcript != null &&
                id in transcript.persistedIds &&
                transcript.messages
                    .firstOrNull { it.id == id }
                    ?.blocks
                    ?.mapNotNull { it.inlineReference } == references.toList()
        }
        waitExists(hasTestTag("message_$id"), useUnmergedTree = true)
    }

    @Test
    fun sameNameSelectionsBindDifferentIdsInPlaceAndSurviveAutosaveAndSend() =
        withTouchMode(false) {
            val input = open()
            input.performClick().performTextInput("Before @wee  after @Weekly")
            input.performTextInputSelection(TextRange(11))
            waitExists(computer)
            awaitMatch(artifact).performClick()
            input.assertIsFocused().assertTextContains("Weekly", substring = true)
            input.assertRawDraft("Before Weekly  after @Weekly")
            input.performTextInput("@wee")
            waitExists(computer)
            input.selectNextSuggestion()
            input.assertIsFocused()
            val selected =
                listOf(
                    ComposerMentionTarget.Artifact(MentionArtifactId, "Weekly"),
                    ComposerMentionTarget.Computer(MentionDeviceId, "Weekly"),
                )
            awaitConversation {
                fixture.drafts[workspacePath]?.editableContent()?.mentions?.map { it.target } ==
                    selected
            }
            assertTrue(fixture.inputs.isEmpty())
            sendButton().performClick()
            val parts = sentParts()
            val expected = listOf("text", "artifact", "text", "remote_device", "text")
            assertEquals(expected, parts.map { it.str("type") })
            assertEquals("Before ", parts.first().str("text"))
            assertEquals(MentionArtifactId, parts[1].str("artifactId"))
            assertEquals("Weekly", parts[1].str("titleSnapshot"))
            assertEquals(MentionDeviceId, parts[3].str("deviceId"))
            assertEquals("Weekly", parts[3].str("nameSnapshot"))
            assertEquals(" after @Weekly", parts.last().str("text"))
            confirm(
                HistoryInlineReference.Artifact(MentionArtifactId),
                HistoryInlineReference.Computer(MentionDeviceId, emptyList()),
            )
        }

    @Test
    fun existingChatRetriesAnArtifactOnlyMessageWithTheSameIdentity() {
        fixture.rejectSend = true
        val input = open(existingChat = true)
        input.performClick().performTextInput("@wee")
        waitExists(computer)
        awaitMatch(artifact).performClick()
        input.press(Key.Backspace)
        input.assertRawDraft("Weekly")
        sendButton().performClick()
        val retry =
            hasText(str(ConversationR.string.conversation_delivery_retry)) and hasClickAction()
        waitExists(retry, useUnmergedTree = true)
        fixture.rejectSend = false
        node(retry, useUnmergedTree = true).performClick()
        val part = sentParts().single()
        assertEquals("artifact", part.str("type"))
        assertEquals(MentionArtifactId, part.str("artifactId"))
        val attempts = fixture.requests.filter { it.requestUrl?.encodedPath == "/api/chat/events" }
        assertEquals(2, attempts.size)
        assertEquals(attempts.first().jsonBody(), attempts.last().jsonBody())
        confirm(HistoryInlineReference.Artifact(MentionArtifactId))
    }

    @Test
    fun remoteReplacementWithIdenticalTextKeepsItsNewIdAcrossReopen() {
        val input = open()
        input.performClick().performTextInput("@wee")
        waitExists(computer)
        awaitMatch(artifact).performClick()
        awaitConversation {
            fixture.drafts[workspacePath]?.editableContent()?.mentions?.singleOrNull()?.target ==
                ComposerMentionTarget.Artifact(MentionArtifactId, "Weekly")
        }
        val replacement =
            ComposerInlineMention(0, 6, ComposerMentionTarget.Artifact(CHAT_PERSONAL, "Weekly"))
        fixture.drafts[workspacePath] =
            plainDraftDocument("Weekly ", mentions = listOf(replacement))
        val model = checkNotNull(editor)
        onIdle { model.open(newChat) }
        awaitConversation { model.uiState.value.mentions(newChat) == listOf(replacement) }
        input.assertIsFocused()
        desc("Back").clickAndExpect { waitExists(hasText(str(ChatListR.string.chat_new_message))) }
        text(str(ChatListR.string.chat_new_message)).performClick()
        waitExists(hasTestTag("message_input") and isEnabled())
        input().assertTextContains("Weekly", substring = true)
        sendButton().performClick()
        assertEquals(CHAT_PERSONAL, sentParts().first().str("artifactId"))
    }

    @Test
    fun quotesAndTextGapsBindOnlyInTheFocusedEditor() {
        fixture.drafts["/api/chat-threads/$CHAT_IN_PROJECT/draft"] =
            parseJsonObject(
                """{"draftUserMessage":{"version":1,"parts":[
                {"type":"feedback","quote":"First","note":[]},
                {"type":"text","text":"Between "},
                {"type":"feedback","quote":"Next","note":[]}
            ]},"draftAttachments":null}""",
            )

        open(existingChat = true, feedback = true)
        val model = checkNotNull(editor)
        awaitConversation { model.uiState.value.draft(existing)?.feedbackBlocks?.size == 2 }
        val draft = checkNotNull(model.uiState.value.draft(existing))
        val gap = tag("composer_gap_${draft.textGaps[1].id}")
        waitExists(hasTestTag("composer_gap_${draft.textGaps[1].id}") and isEnabled())
        gap.performClick().performTextInputSelection(TextRange(8))
        gap.performTextInput("@wee")
        waitExists(computer)
        awaitMatch(artifact).clickAndExpect { gap.assertIsFocused() }
        val note = tag("composer_quote_note_${draft.feedbackBlocks.first().id}")
        note.performClick().performTextInput("@wee")
        awaitMatch(computer).clickAndExpect { note.assertIsFocused() }
        assertTrue(fixture.inputs.isEmpty())
        sendButton().performClick()
        val parts = sentParts()
        val expected = listOf("feedback", "text", "artifact", "feedback")
        assertEquals(expected, parts.map { it.str("type") })
        assertEquals("First", parts.first().str("quote"))
        val boundNote = parts.first().getValue("note").jsonArray.single().jsonObject
        assertEquals(MentionDeviceId, boundNote.str("deviceId"))
        assertEquals("Between ", parts[1].str("text"))
        assertEquals(MentionArtifactId, parts[2].str("artifactId"))
        assertEquals("Next", parts.last().str("quote"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun compactSearchExcludesUnlinkedComputersAndPicksTheLinkedPhone() {
        app.contextGate.countDown()
        waitExists(hasText(str(ChatListR.string.chat_new_message)))
        text(str(ChatListR.string.chat_new_message)).performClick()
        waitExists(hasTestTag("message_input") and isEnabled())
        val input = input()
        input.performClick().performTextInput("@laptop")
        waitExists(hasText("No matching references"))
        tag("composer-mention-search").performTextReplacement("spare")
        val phone = hasContentDescription("Spare phone, Computer")
        waitExists(phone)
        node(hasText("Spare laptop")).assertDoesNotExist()
        awaitMatch(phone).clickAndExpect { input.assertIsFocused() }
        captureOwners()
        awaitConversation {
            editor?.uiState?.value?.mentions(newChat)?.singleOrNull()?.target ==
                ComposerMentionTarget.Computer(MentionPhoneDeviceId, "Spare phone")
        }
        assertTrue(fixture.inputs.isEmpty())
    }

    @Test
    fun directoryRevocationDropsTheTargetWithoutLosingOtherChoicesOrFocus() {
        val input = open()
        input.performClick().performTextInput("@wee")
        waitExists(computer)
        waitExists(artifact)
        fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") {
            """{"error":{"code":"FORBIDDEN","message":"No access"}}""".toJsonResponse(403)
        }
        (app.realtimeService as TestRealtimeService).invalidate(ChatChanges(remoteDevices = true))
        waitExists(hasText("Some references are unavailable"))
        node(computer).assertDoesNotExist()
        input.assertIsFocused().assertTextContains("@wee")
        node(artifact).performClick()
        input.assertIsFocused().assertTextContains("Weekly", substring = true)
    }

    @Test
    fun aSupplementaryCharacterInALongArtifactQueryCountsOnce() {
        val title = "📄".repeat(251) + ".pdf"
        fixture.chats.interceptCommandPath(MentionCandidatesPath, "GET") { request ->
            if (request.requestUrl?.queryParameter("keyword") == title) mentionArtifacts(title)
            else mentionArtifacts("Other", more = true)
        }
        val input = open()
        input.performClick().performTextInput("@$title")
        awaitMatch(hasContentDescription("$title, Artifact · Project chat")).performClick()
        input.assertIsFocused()
        sendButton().performClick()
        val part = sentParts().first()
        assertEquals("artifact", part.str("type"))
        assertEquals(MentionArtifactId, part.str("artifactId"))
        assertEquals(title, part.str("titleSnapshot"))
    }

    @Test
    fun clearingADeniedSearchRechecksTheCatalogBeforeBindingASameNameReplacement() {
        fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") {
            """{"devices":[]}""".toJsonResponse()
        }
        fixture.chats.interceptCommandPath(MentionCandidatesPath, "GET") { request ->
            if (request.requestUrl?.queryParameter("keyword") == null)
                mentionArtifacts("Weekly", more = true)
            else errorResponse("FORBIDDEN", "No access", 403)
        }
        val input = open()
        input.performClick().performTextInput("@w")
        waitExists(hasText("Some references are unavailable"))
        input.assertIsFocused().assertTextContains("@w")

        fixture.chats.interceptCommandPath(MentionCandidatesPath, "GET") {
            mentionArtifacts("Weekly", id = CHAT_PERSONAL)
        }
        input.press(Key.Backspace)
        awaitMatch(artifact).clickAndExpect { input.assertIsFocused() }
        sendButton().performClick()
        assertEquals(CHAT_PERSONAL, sentParts().first().str("artifactId"))
    }

    @Test
    fun aPartialCatalogIgnoresRetiredKeywordsAndChangedDestinations() {
        val response = LatchGate()
        val finished = CountDownLatch(1)
        fixture.chats.interceptCommandPath(MentionCandidatesPath, "GET") { request ->
            when (request.requestUrl?.queryParameter("keyword")) {
                null -> mentionArtifacts("Other", more = true)
                "week" -> {
                    response.hold()
                    finished.countDown()
                    mentionArtifacts("Weekend")
                }
                else -> mentionArtifacts("Weekly")
            }
        }
        releaseLatches(response.release) {
            val input = open()
            input.performClick().performTextInput("@week")
            awaitConversation { response.started.count == 0L }
            input.performTextInput("l")
            waitExists(artifact)
            response.release.signalAndAwait { awaitConversation { finished.count == 0L } }
            node(artifact).assertIsDisplayed()
            destination(null)
            waitGone(artifact)
            awaitMatch(computer).assertIsDisplayed()
            fixture.chats.interceptCommandPath(MentionCandidatesPath, "GET") {
                mentionArtifacts("Weekly", project = CHAT_PERSONAL)
            }
            destination(CHAT_PROJECT)
            waitExists(hasText("Some references are unavailable"))
            node(artifact).assertDoesNotExist()
            input.assertIsFocused().assertTextContains("@weekl")
        }
    }

    @Test
    fun aLateDirectoryResponseCannotSupplyAnotherWorkspace() {
        val response = LatchGate()
        val finished = CountDownLatch(1)
        fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") {
            response.hold()
            finished.countDown()
            mentionDevices("Weekly A")
        }
        releaseLatches(response.release) {
            open().performClick().performTextInput("@wee")
            awaitConversation { response.started.count == 0L }
            fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") {
                mentionDevices("Weekly B", id = CHAT_PERSONAL)
            }
            val session = onIdle { compose.activity.sessionModel() }
            (app.authentication as TestAuthentication).state.value =
                testAuthenticationState(workspace = "org-b")
            awaitConversation { session.uiState.value.ready?.identity?.workspaceId == "org-b" }
            waitExists(hasText(str(ChatListR.string.chat_new_message)))
            text(str(ChatListR.string.chat_new_message)).performClick()
            captureOwners()
            waitExists(hasTestTag("message_input") and isEnabled())
            input().performClick().performTextReplacement("@wee")
            val current = hasContentDescription("Weekly B, Computer")
            waitExists(current)
            response.release.signalAndAwait { awaitConversation { finished.count == 0L } }
            desc("Weekly A, Computer").assertDoesNotExist()
            node(current).performClick()
            awaitConversation {
                editor?.uiState?.value?.mentions(newChat)?.singleOrNull()?.target ==
                    ComposerMentionTarget.Computer(CHAT_PERSONAL, "Weekly B")
            }
        }
    }
}
