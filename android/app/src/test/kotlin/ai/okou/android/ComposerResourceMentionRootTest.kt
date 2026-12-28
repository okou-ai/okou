package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.feature.conversation.R as ConversationR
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
        remoteDeviceDirectoryService = fixture.workspace.remoteDeviceDirectory
        fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") { mentionDevices("Weekly") }
        fixture.chats.interceptCommandPath("/api/artifact-mention-candidates", "GET") {
            if (it.requestUrl?.queryParameter("keyword") != "rese") return@interceptCommandPath null
            """{"artifacts":[{"id":"$MentionArtifactId","title":"Research report",
                "sourceChatThread":{"id":"$CHAT_PERSONAL","title":"Personal chat"}}]}"""
                .toJsonResponse()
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

    private val savedArtifact = ComposerMentionTarget.Artifact(MentionArtifactId, "Weekly")
    private val computer = hasContentDescription("Weekly, Computer")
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
    fun savedArtifactAndNewComputerKeepTheirOwnIdsAcrossAutosaveAndSend() =
        withTouchMode(false) {
            fixture.drafts[workspacePath] =
                plainDraftDocument(
                    "Before Weekly  after @Weekly",
                    mentions = listOf(ComposerInlineMention(7, 13, savedArtifact)),
                )
            val input = open()
            awaitConversation {
                editor?.uiState?.value?.mentions(newChat)?.singleOrNull()?.target == savedArtifact
            }
            input.performClick().performTextInputSelection(TextRange(14))
            input.performTextInput("@wee")
            waitExists(computer)
            awaitMatch(computer).performClick()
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
        fixture.drafts["/api/chat-threads/$CHAT_IN_PROJECT/draft"] =
            plainDraftDocument(
                "Weekly",
                mentions = listOf(ComposerInlineMention(0, 6, savedArtifact)),
            )
        open(existingChat = true)
        awaitConversation {
            editor?.uiState?.value?.mentions(existing)?.singleOrNull()?.target == savedArtifact
        }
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
        fixture.drafts[workspacePath] =
            plainDraftDocument(
                "Weekly ",
                mentions = listOf(ComposerInlineMention(0, 6, savedArtifact)),
            )
        val input = open()
        awaitConversation {
            editor?.uiState?.value?.mentions(newChat)?.singleOrNull()?.target == savedArtifact
        }
        input.performClick()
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
        gap.performTextInput("@spare")
        awaitMatch(hasContentDescription("Spare phone, Computer")).clickAndExpect {
            gap.assertIsFocused()
        }
        val note = tag("composer_quote_note_${draft.feedbackBlocks.first().id}")
        note.performClick().performTextInput("@wee")
        awaitMatch(computer).clickAndExpect { note.assertIsFocused() }
        assertTrue(fixture.inputs.isEmpty())
        sendButton().performClick()
        val parts = sentParts()
        val expected = listOf("feedback", "text", "remote_device", "feedback")
        assertEquals(expected, parts.map { it.str("type") })
        assertEquals("First", parts.first().str("quote"))
        val boundNote = parts.first().getValue("note").jsonArray.single().jsonObject
        assertEquals(MentionDeviceId, boundNote.str("deviceId"))
        assertEquals("Between ", parts[1].str("text"))
        assertEquals(MentionPhoneDeviceId, parts[2].str("deviceId"))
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
        fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") { mentionDevices("Research") }
        val input = open()
        input.performClick().performTextInput("@rese")
        val device = hasContentDescription("Research, Computer")
        val report = hasContentDescription("Research report, Artifact · Personal chat")
        waitExists(device)
        waitExists(report)
        node(hasContentDescription("Research, Project")).assertDoesNotExist()
        fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") {
            """{"error":{"code":"FORBIDDEN","message":"No access"}}""".toJsonResponse(403)
        }
        (app.realtimeService as TestRealtimeService).invalidate(ChatChanges(remoteDevices = true))
        waitExists(hasText("Some references are unavailable"))
        node(device).assertDoesNotExist()
        input.assertIsFocused().assertTextContains("@rese")
        node(report).performClick()
        input.assertIsFocused().assertRawDraft("Research report ")
        sendButton().performClick()
        val reference = sentParts().first()
        assertEquals("artifact", reference.str("type"))
        assertEquals(MentionArtifactId, reference.str("artifactId"))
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
