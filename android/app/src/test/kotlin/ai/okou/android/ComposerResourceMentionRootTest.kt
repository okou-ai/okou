package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ComposerInlineMention
import ai.okou.android.chat.ComposerMentionTarget
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftSendDestination
import ai.okou.android.chat.HistoryInlineReference
import ai.okou.android.chat.editableContent
import ai.okou.android.chat.plainDraftDocument
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.CountDownLatch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = MentionRootApplication::class,
)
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
        app.sendGate.countDown()
        waitExists(hasText("Research"))
        if (existingChat) {
            text("Research").performClick()
            waitTag("chat_$CHAT_IN_PROJECT")
            tag("chat_$CHAT_IN_PROJECT").performClick()
        } else text(str(R.string.chat_new_message)).performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        if (!existingChat) destination(CHAT_PROJECT)
        if (!feedback) waitExists(hasTestTag("message_input") and isEnabled())
        return input()
    }

    private fun destination(id: String?) {
        compose.runOnIdle {
            checkNotNull(editor).selectDestination(newChat, DraftSendDestination(id))
        }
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
            waitExists(artifact)
            node(artifact).performClick()
            input.assertIsFocused().assertTextContains("Weekly", substring = true)
            assertEquals(
                "Before Weekly  after @Weekly",
                input.fetchSemanticsNode().config[SemanticsProperties.InputText].text,
            )
            input.performTextInput("@wee")
            waitExists(computer)
            input.performKeyInput {
                pressKey(Key.DirectionDown)
                pressKey(Key.Enter)
            }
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
            assertEquals(
                listOf("text", "artifact", "text", "remote_device", "text"),
                parts.map { it.getValue("type").jsonPrimitive.content },
            )
            assertEquals("Before ", parts.first().getValue("text").jsonPrimitive.content)
            assertEquals(MentionArtifactId, parts[1].getValue("artifactId").jsonPrimitive.content)
            assertEquals("Weekly", parts[1].getValue("titleSnapshot").jsonPrimitive.content)
            assertEquals(MentionDeviceId, parts[3].getValue("deviceId").jsonPrimitive.content)
            assertEquals("Weekly", parts[3].getValue("nameSnapshot").jsonPrimitive.content)
            assertEquals(" after @Weekly", parts.last().getValue("text").jsonPrimitive.content)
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
        waitExists(artifact)
        node(artifact).performClick()
        input.performKeyInput { pressKey(Key.Backspace) }
        assertEquals(
            "Weekly",
            input.fetchSemanticsNode().config[SemanticsProperties.InputText].text,
        )
        sendButton().performClick()
        val retry = hasText(str(R.string.conversation_delivery_retry)) and hasClickAction()
        waitExists(retry, useUnmergedTree = true)
        fixture.rejectSend = false
        node(retry, useUnmergedTree = true).performClick()
        val part = sentParts().single()
        assertEquals("artifact", part.getValue("type").jsonPrimitive.content)
        assertEquals(MentionArtifactId, part.getValue("artifactId").jsonPrimitive.content)
        val attempts = fixture.requests.filter { it.requestUrl?.encodedPath == "/api/chat/events" }
        assertEquals(2, attempts.size)
        assertEquals(attempts.first().jsonBody(), attempts.last().jsonBody())
        confirm(HistoryInlineReference.Artifact(MentionArtifactId))
    }

    @Test
    fun remoteReplacementWithIdenticalTextKeepsItsNewIdAcrossReopen() {
        val input = open()
        input.performClick().performTextInput("@wee")
        waitExists(artifact)
        node(artifact).performClick()
        awaitConversation {
            fixture.drafts[workspacePath]?.editableContent()?.mentions?.singleOrNull()?.target ==
                ComposerMentionTarget.Artifact(MentionArtifactId, "Weekly")
        }
        val replacement =
            ComposerInlineMention(0, 6, ComposerMentionTarget.Artifact(CHAT_PERSONAL, "Weekly"))
        fixture.drafts[workspacePath] =
            plainDraftDocument("Weekly ", mentions = listOf(replacement))
        val model = checkNotNull(editor)
        compose.runOnIdle { model.open(newChat) }
        awaitConversation { model.uiState.value.mentions(newChat) == listOf(replacement) }
        input.assertIsFocused()
        desc("Back").performClick()
        waitExists(hasText(str(R.string.chat_new_message)))
        text(str(R.string.chat_new_message)).performClick()
        waitExists(hasTestTag("message_input") and isEnabled())
        input().assertTextContains("Weekly", substring = true)
        sendButton().performClick()
        assertEquals(
            CHAT_PERSONAL,
            sentParts().first().getValue("artifactId").jsonPrimitive.content,
        )
    }

    @Test
    fun quotesAndTextGapsBindOnlyInTheFocusedEditor() {
        fixture.drafts["/api/chat-threads/$CHAT_IN_PROJECT/draft"] =
            Json.parseToJsonElement(
                    """{"draftUserMessage":{"version":1,"parts":[
                {"type":"feedback","quote":"First","note":[]},
                {"type":"text","text":"Between "},
                {"type":"feedback","quote":"Next","note":[]}
            ]},"draftAttachments":null}""",
                )
                .jsonObject
        open(existingChat = true, feedback = true)
        val model = checkNotNull(editor)
        awaitConversation { model.uiState.value.draft(existing)?.feedbackBlocks?.size == 2 }
        val draft = checkNotNull(model.uiState.value.draft(existing))
        val gap = tag("composer_gap_${draft.textGaps[1].id}")
        waitExists(hasTestTag("composer_gap_${draft.textGaps[1].id}") and isEnabled())
        gap.performClick().performTextInputSelection(TextRange(8))
        gap.performTextInput("@wee")
        waitExists(artifact)
        node(artifact).performClick()
        gap.assertIsFocused()
        val note = tag("composer_quote_note_${draft.feedbackBlocks.first().id}")
        note.performClick().performTextInput("@wee")
        waitExists(computer)
        node(computer).performClick()
        note.assertIsFocused()
        assertTrue(fixture.inputs.isEmpty())
        sendButton().performClick()
        val parts = sentParts()
        assertEquals(
            listOf("feedback", "text", "artifact", "feedback"),
            parts.map { it.getValue("type").jsonPrimitive.content },
        )
        assertEquals("First", parts.first().getValue("quote").jsonPrimitive.content)
        val boundNote = parts.first().getValue("note").jsonArray.single().jsonObject
        assertEquals(MentionDeviceId, boundNote.getValue("deviceId").jsonPrimitive.content)
        assertEquals("Between ", parts[1].getValue("text").jsonPrimitive.content)
        assertEquals(MentionArtifactId, parts[2].getValue("artifactId").jsonPrimitive.content)
        assertEquals("Next", parts.last().getValue("quote").jsonPrimitive.content)
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun compactSearchExcludesPhonesAndUnlinkedComputersAndPicksTheBoundDevice() {
        app.contextGate.countDown()
        waitExists(hasText(str(R.string.chat_new_message)))
        text(str(R.string.chat_new_message)).performClick()
        waitExists(hasTestTag("message_input") and isEnabled())
        val input = input()
        input.performClick().performTextInput("@spare")
        waitExists(hasText("No matching references"))
        tag("composer-mention-search").performTextReplacement("wee")
        waitExists(computer)
        node(computer).performClick()
        input.assertIsFocused()
        captureOwners()
        awaitConversation {
            editor?.uiState?.value?.mentions(newChat)?.singleOrNull()?.target ==
                ComposerMentionTarget.Computer(MentionDeviceId, "Weekly")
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
            jsonResponse("""{"error":{"code":"FORBIDDEN","message":"No access"}}""")
                .setResponseCode(403)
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
        val result = hasContentDescription("$title, Artifact · Project chat")
        waitExists(result)
        node(result).performClick()
        input.assertIsFocused()
        sendButton().performClick()
        val part = sentParts().first()
        assertEquals("artifact", part.getValue("type").jsonPrimitive.content)
        assertEquals(MentionArtifactId, part.getValue("artifactId").jsonPrimitive.content)
        assertEquals(title, part.getValue("titleSnapshot").jsonPrimitive.content)
    }

    @Test
    fun clearingADeniedSearchRechecksTheCatalogBeforeBindingASameNameReplacement() {
        fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") {
            jsonResponse("""{"devices":[]}""")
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
        input.performKeyInput { pressKey(Key.Backspace) }
        awaitMatch(artifact).performClick()
        input.assertIsFocused()
        sendButton().performClick()
        assertEquals(
            CHAT_PERSONAL,
            sentParts().first().getValue("artifactId").jsonPrimitive.content,
        )
    }

    @Test
    fun aPartialCatalogIgnoresRetiredKeywordsAndChangedDestinations() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        fixture.chats.interceptCommandPath(MentionCandidatesPath, "GET") { request ->
            when (request.requestUrl?.queryParameter("keyword")) {
                null -> mentionArtifacts("Other", more = true)
                "week" -> {
                    entered.countDown()
                    release.await()
                    finished.countDown()
                    mentionArtifacts("Weekend")
                }
                else -> mentionArtifacts("Weekly")
            }
        }
        releaseLatches(release) {
            val input = open()
            input.performClick().performTextInput("@week")
            awaitConversation { entered.count == 0L }
            input.performTextInput("l")
            waitExists(artifact)
            release.countDown()
            awaitConversation { finished.count == 0L }
            node(artifact).assertIsDisplayed()
            destination(null)
            waitGone(artifact)
            node(computer).assertIsDisplayed()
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
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") {
            entered.countDown()
            release.await()
            finished.countDown()
            mentionDevices("Weekly A")
        }
        releaseLatches(release) {
            open().performClick().performTextInput("@wee")
            awaitConversation { entered.count == 0L }
            fixture.chats.interceptCommandPath(MentionDevicesPath, "GET") {
                mentionDevices("Weekly B", id = CHAT_PERSONAL)
            }
            val session = compose.runOnIdle {
                ViewModelProvider(compose.activity)[SessionModel::class.java]
            }
            (app.authentication as TestAuthentication).state.value =
                testAuthenticationState(workspace = "org-b")
            awaitConversation { session.uiState.value.ready?.identity?.workspaceId == "org-b" }
            waitExists(hasText(str(R.string.chat_new_message)))
            text(str(R.string.chat_new_message)).performClick()
            captureOwners()
            waitExists(hasTestTag("message_input") and isEnabled())
            input().performClick().performTextReplacement("@wee")
            val current = hasContentDescription("Weekly B, Computer")
            waitExists(current)
            release.countDown()
            awaitConversation { finished.count == 0L }
            desc("Weekly A, Computer").assertDoesNotExist()
            node(current).performClick()
            awaitConversation {
                editor?.uiState?.value?.mentions(newChat)?.singleOrNull()?.target ==
                    ComposerMentionTarget.Computer(CHAT_PERSONAL, "Weekly B")
            }
        }
    }
}
