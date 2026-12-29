package ai.okou.android.chat

import ai.okou.android.api.generated.*
import ai.okou.android.chat.ComposerInlineContent as InlineContent
import ai.okou.android.chat.EditableComposerDraft as Draft
import ai.okou.android.parseJsonObject
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class ComposerResourceDraftTest {
    private val workspace = "44444444-4444-4444-8444-444444444444"
    private val id = "11111111-1111-4111-8111-111111111111"
    private val artifact = """{"type":"artifact","artifactId":"$id","titleSnapshot":"Report🚀"}"""
    private val directory =
        """{"type":"workspace_file","workspaceId":"$workspace","path":"docs/设计 notes","entryKind":"directory"}"""
    private val skill =
        """{"type":"workspace_skill","workspaceId":"$workspace","path":"skills/review/SKILL.md","name":"review","scope":"personal"}"""
    private val deck =
        template(
            "presentation",
            """{"templateId":"deck","outputFormat":"pptx","colorSystemId":"ink","previewUrl":"https://example.org/cover"}""",
        )

    private fun template(kind: String, selection: String) =
        """{"type":"template","titleSnapshot":"Style","template":{"type":"$kind","selection":$selection}}"""

    private fun document(parts: String) =
        parseJsonObject(
            """{"draftUserMessage":{"version":1,"parts":[$parts]},"draftAttachments":null}""",
        )

    private fun assertSentMessage(expected: JsonObject, draft: Draft) =
        assertEquals(
            expected["draftUserMessage"],
            Json.encodeToJsonElement(wireMessage(draft.sendMessageParts())),
        )

    private fun JsonObject.restore(): Draft {
        val content = checkNotNull(editableContent())
        return Draft(
            text = content.text,
            mentions = content.mentions,
            feedbackBlocks = content.feedbackBlocks,
            textGaps = content.textGaps,
            attachments = content.restoreAttachments(emptyList()),
        )
    }

    @Test
    fun deletingOneOfTwoIdenticalTitlesKeepsOnlyTheOtherCatalogId() {
        val other = artifact.replace(id, workspace)
        val draft = document("$artifact,$other").restore()
        val first = draft.mentions.first()
        val edited = draft.editedText(draft.inlineContent.replaceRange(0, first.end, ""))
        assertEquals(document(other), edited.draftDocument())
        assertEquals(
            document("""{"type":"text","text":"Report🚀"}"""),
            edited.editedText(InlineContent(edited.text)).draftDocument(),
        )
    }

    @Test
    fun workflowPrefillAndSendRequirePlainWhitespaceAroundTheCommand() {
        val command = textDraftPart("/review")
        val title = artifact.replace("Report🚀", " Report")
        val blank = deck.replace("Style", " ")
        for (parts in listOf("$command,$title", "$blank,$command")) {
            val draft = document(parts).restore()
            assertFalse(draft.inlineContent.startsWithCommand("/review"))
            assertTrue(sentWorkflowNames(wireMessage(draft.sendMessageParts())).isEmpty())
        }

        val separated = document("${textDraftPart(" /review ")},$title").restore()
        assertTrue(separated.inlineContent.startsWithCommand("/review"))
        assertEquals(setOf("review"), sentWorkflowNames(wireMessage(separated.sendMessageParts())))
    }

    @Test
    fun deletingAQuoteAndRecoveringARejectedSendPreserveNeighboringBindings() {
        val quote = """{"type":"feedback","quote":"Review","note":[$skill]}"""
        val rejected = document("$artifact,$quote,$directory").restore()
        val block = rejected.feedbackBlocks.single()
        val (plain, _) = checkNotNull(rejected.withRemovedFeedback(block.id, block.id))
        val recovered = plain.appendFollowUp(document("$skill,$deck").restore())
        val expected =
            document(
                """$artifact,{"type":"text","text":"\n"},$directory,{"type":"text","text":"\n\n"},$skill,$deck""",
            )
        assertEquals(expected, recovered.draftDocument())
        assertSentMessage(expected, recovered)
    }

    @Test
    fun onlyNullRepresentsAnEmptyMessage() {
        assertEquals(plainDraftDocument(""), plainDraftDocument("").restore().draftDocument())
        val malformed = document("")
        assertNull(malformed.editableContent())
        assertNull(malformed.structuredContent())
    }

    @Test
    fun suggestionContextCannotHideMissingOrMismatchedUploads() {
        val context = parseJsonObject("""{"type":"additional_info","text":"Try"}""")
        val upload = ChatAttachmentReference("f", "Notes", "text/plain", 8, "/notes")
        val parts = listOf(context, parseJsonObject(skill), upload.draftPart())
        val files = listOf(upload)
        assertNull(handoffDraftContent(parts + upload.draftPart(), files))
        assertNull(handoffDraftContent(parts, files + upload))
        assertNull(handoffDraftContent(parts, listOf(upload.copy(filename = "Other"))))
        assertNull(handoffDraftContent(parts, listOf(upload.copy(contentType = "text/html"))))
    }

    @Test
    fun validExternalSourcesSurviveSuggestionSaveAndSend() {
        for (source in
            listOf(
                """{"type":"source","kind":"slack","href":"https://example.org/item"}""",
                """{"type":"source","kind":"mcp","clientId":"${"x".repeat(2048)}","clientName":"${"n".repeat(120)}"}""",
            )) {
            val original = document("$source,$skill")
            val draft = checkNotNull(Draft().combineHandoff(original, null, null))
            assertEquals(original, draft.draftDocument())
            assertSentMessage(original, draft)
        }
    }
}
