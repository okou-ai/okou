package ai.okou.android.chat

import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.api.generated.ComposerDraft
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ComposerMentionDocumentTest {
    private val chat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Topic")
    private val project = ComposerMentionTarget.Project(CHAT_PROJECT, "Research")
    private val mentions = listOf(ComposerInlineMention(0, 6, chat))

    @Test
    fun duplicateInsertionAtTheLeftBoundaryMovesTheMention() {
        val result =
            applyComposerTextEdit(
                TextFieldValue("@Topic", TextRange(0)),
                mentions,
                TextFieldValue("@@Topic", TextRange(1)),
            )
        assertEquals(listOf(ComposerInlineMention(1, 7, chat)), result.mentions)
    }

    @Test
    fun editsOutsideAMentionKeepItsBinding() {
        val previous = TextFieldValue("Read @Topic soon", TextRange(5))
        val original = listOf(ComposerInlineMention(5, 11, chat))
        val result =
            applyComposerTextEdit(
                previous,
                original,
                TextFieldValue("Read about @Topic soon", TextRange(11)),
            )
        assertEquals(listOf(ComposerInlineMention(11, 17, chat)), result.mentions)
        val append =
            applyComposerTextEdit(
                result.value.copy(selection = TextRange(22)),
                result.mentions,
                TextFieldValue("Read about @Topic soon!", TextRange(23)),
            )
        assertEquals(result.mentions, append.mentions)
    }

    @Test
    fun caretSkipsTokenAndReverseSelectionExpandsToItsBoundary() {
        val previous = TextFieldValue("@Topic end", TextRange(0))
        val caret =
            applyComposerTextEdit(previous, mentions, previous.copy(selection = TextRange(1)))
        assertEquals(TextRange(6), caret.value.selection)
        val selection =
            applyComposerTextEdit(previous, mentions, previous.copy(selection = TextRange(8, 2)))
        assertEquals(TextRange(8, 0), selection.value.selection)
    }

    @Test
    fun boundaryBackspaceDeletesOnlyTheBoundMentionAndShiftsTheNextOne() {
        val values = mentions + ComposerInlineMention(8, 17, project)
        val result =
            applyComposerTextEdit(
                TextFieldValue("@Topiccc@Research", TextRange(6)),
                values,
                TextFieldValue("@Topicc@Research", TextRange(5)),
            )
        assertEquals(TextFieldValue("cc@Research", TextRange(0)), result.value)
        assertEquals(listOf(ComposerInlineMention(2, 11, project)), result.mentions)
    }

    @Test
    fun forwardDeleteDoesNotConsumeTheBoundMention() {
        val result =
            applyComposerTextEdit(
                TextFieldValue("@Topicc", TextRange(6)),
                mentions,
                TextFieldValue("@Topic", TextRange(6)),
            )
        assertEquals(mentions, result.mentions)
        assertEquals("@Topic", result.value.text)
    }

    @Test
    fun composingInsideAMentionUnbindsItWithoutDestroyingUserInput() {
        val before = TextFieldValue("@Topic", TextRange(3), TextRange(2, 3))
        val after = TextFieldValue("@T友pic", TextRange(3), TextRange(2, 3))
        val result = applyComposerTextEdit(before, mentions, after)
        assertEquals(after, result.value)
        assertTrue(result.mentions.isEmpty())
    }

    @Test
    fun composingBesideAMentionPreservesBothTheNativeCompositionAndBinding() {
        val before = TextFieldValue("@Topic ", TextRange(7))
        val after = TextFieldValue("@Topic 日", TextRange(8), TextRange(7, 8))
        val result = applyComposerTextEdit(before, mentions, after)
        assertEquals(after, result.value)
        assertEquals(mentions, result.mentions)
    }

    @Test
    fun replacingASelectedMentionWithPlainTextKeepsNoBinding() {
        val before = TextFieldValue("@Topic", TextRange(0, 6))
        val after = TextFieldValue("@Topic copied", TextRange(13))
        val result = applyComposerTextEdit(before, mentions, after)
        assertEquals(after, result.value)
        assertTrue(result.mentions.isEmpty())
    }

    @Test
    fun preservesInterleavedTextSnapshotsAndAttachmentsThroughCanonicalDraftRoundTrip() {
        val chat = chat.copy(titleSnapshot = "A\n[B]")
        val text = "See @A [B]\n\n@Research"
        val spans =
            listOf(ComposerInlineMention(4, 10, chat), ComposerInlineMention(12, 21, project))
        val file = ChatAttachmentReference("file-id", "note.txt", "text/plain", 8, "/artifacts/abc")
        val document: ComposerDraft = plainDraftDocument(text, listOf(file), mentions = spans)
        val parts = checkNotNull(document.messageParts())
        assertEquals(
            listOf("text", "chat_thread", "text", "project", "file"),
            parts.map { it.stringField("type") },
        )
        assertEquals("A\n[B]", parts[1].stringField("titleSnapshot"))
        assertEquals("\n\n", parts[2].stringField("text"))
        val editable = checkNotNull(document.editableContent())
        assertEquals(spans, editable.mentions)
        assertEquals(text, editable.text)
        assertEquals(
            document,
            plainDraftDocument(editable.text, editable.attachments, mentions = editable.mentions),
        )
    }

    @Test
    fun normalDraftsKeepForwardedRunsAndUnsupportedPartsUntouched() {
        val forwarded = buildJsonObject {
            put("type", "chat_thread")
            put("threadId", CHAT_PERSONAL)
            put("titleSnapshot", "Topic")
            put("runId", CHAT_EVENT)
        }
        for (part in
            listOf(forwarded) +
                listOf("artifact", "template", "feedback").map { type ->
                    buildJsonObject { put("type", type) }
                }) {
            val document = plainDraftDocument("Text")
            val raw = buildJsonObject {
                put("version", 1)
                put("parts", JsonArray(listOf(textDraftPart("Text"), part)))
            }
            assertNull(JsonObject(document + ("draftUserMessage" to raw)).editableContent())
        }
    }

    @Test
    fun encodesEscapedMarkdownLinksOnlyForBoundMentions() {
        val chat = chat.copy(titleSnapshot = """[A\B]""")
        val text = "@plain ${chat.displayToken()} @Research"
        val spans =
            listOf(
                ComposerInlineMention(7, 7 + chat.displayToken().length, chat),
                ComposerInlineMention(
                    text.length - project.displayToken().length,
                    text.length,
                    project,
                ),
            )
        assertEquals(
            """@plain [\[A\\B\]](/chats/$CHAT_PERSONAL) [Research](/projects/$CHAT_PROJECT)""",
            composerPromptText(text, spans),
        )
    }
}
