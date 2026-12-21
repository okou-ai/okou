package ai.okou.android.chat

import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.api.generated.ComposerDraft
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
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
    fun computerDraftSpansRestoreAsStructuredReferencesForSaveSendAndHistory() {
        val device = ComposerMentionTarget.Computer(CHAT_PERSONAL, "Work Mac")
        val span = buildJsonObject {
            put("type", "text")
            put("text", "@Work Mac")
            put("remoteDeviceId", CHAT_PERSONAL)
        }
        fun draft(part: JsonObject): ComposerDraft = buildJsonObject {
            put("draftAttachments", kotlinx.serialization.json.JsonNull)
            put(
                "draftUserMessage",
                buildJsonObject {
                    put("version", 1)
                    put("parts", JsonArray(listOf(part, textDraftPart(" review"))))
                },
            )
        }
        val content = checkNotNull(draft(span).editableContent())
        assertEquals("@Work Mac review", content.text)
        assertEquals(listOf(ComposerInlineMention(0, 9, device)), content.mentions)
        assertEquals(content.text, composerPromptText(content.text, content.mentions))
        val saved = plainDraftDocument(content.text, mentions = content.mentions)
        assertEquals(draft(device.messagePart()), saved)
        assertEquals(content, saved.editableContent())
        val blocks = projectUserMessageBlocks(saved["draftUserMessage"])
        assertEquals(HistoryBlockKind.Reference, blocks.first().kind)
        assertTrue(blocks.first().isInlineUserContent())
        assertTrue(content.mentions.afterTextEdit(1, 2, 0).isEmpty())
        assertNull(
            draft(
                    buildJsonObject {
                        put("type", "text")
                        put("text", "ordinary text")
                        put("remoteDeviceId", CHAT_PERSONAL)
                    },
                )
                .editableContent(),
        )
    }

    @Test
    fun duplicateInsertionAtTheLeftBoundaryMovesTheMention() {
        val state = TextFieldState("@Topic", TextRange(0))
        var remaining = mentions
        state.edit {
            replace(0, 0, "@")
            selection = TextRange(1)
            remaining = applyMentionInputTransform(this, null, mentions)
        }
        assertEquals("@@Topic", state.text.toString())
        assertEquals(listOf(ComposerInlineMention(1, 7, chat)), remaining)
    }

    @Test
    fun editsOutsideAMentionKeepItsBinding() {
        val state = TextFieldState("Read @Topic soon", TextRange(5))
        var remaining = listOf(ComposerInlineMention(5, 11, chat))
        state.edit {
            replace(5, 5, "about ")
            selection = TextRange(11)
            remaining = applyMentionInputTransform(this, null, remaining)
        }
        assertEquals(listOf(ComposerInlineMention(11, 17, chat)), remaining)
        state.edit { selection = TextRange(22) }
        val beforeAppend = remaining
        state.edit {
            replace(22, 22, "!")
            selection = TextRange(23)
            remaining = applyMentionInputTransform(this, null, remaining)
        }
        assertEquals(beforeAppend, remaining)
    }

    @Test
    fun characterKeysCrossTheWholeMentionRegardlessOfItsLastCharacter() {
        val start = "See ".length
        for (suffix in listOf("", "🚀", "𠮷", "e\u0301", "👩‍💻")) {
            val target = project.copy(nameSnapshot = "Research$suffix")
            val end = start + target.displayToken().length
            val spans = listOf(ComposerInlineMention(start, end, target))
            assertEquals(
                TextRange(start),
                moveAcrossMention(TextRange(end), spans, backward = true),
            )
            assertEquals(
                TextRange(end),
                moveAcrossMention(TextRange(start), spans, backward = false),
            )
        }
    }

    @Test
    fun placementBeforeTheEmojiSnapsToTheNearerEndAndRangesExpandInEitherDirection() {
        val target = chat.copy(titleSnapshot = "Topic🚀")
        val end = target.displayToken().length
        val spans = listOf(ComposerInlineMention(0, end, target))
        val beforeEmoji = TextRange("@Topic".length)
        assertEquals(TextRange(end), snapMentionSelection(beforeEmoji, null, spans))
        assertEquals(TextRange(0), snapMentionSelection(TextRange(1), null, spans))
        assertEquals(TextRange(10, 0), snapMentionSelection(TextRange(10, 2), null, spans))
        assertEquals(TextRange(0, end), snapMentionSelection(TextRange(0, 2), null, spans))
        assertNull(moveAcrossMention(TextRange(0, end), spans, backward = true))
        assertNull(moveAcrossMention(TextRange(end + 1), spans, backward = true))
    }

    @Test
    fun boundaryBackspaceDeletesOnlyTheBoundMentionAndShiftsTheNextOne() {
        val values = mentions + ComposerInlineMention(8, 17, project)
        val state = TextFieldState("@Topiccc@Research", TextRange(6))
        var remaining = values
        state.edit {
            replace(5, 6, "")
            selection = TextRange(5)
            remaining = applyMentionInputTransform(this, null, values)
        }
        assertEquals("cc@Research", state.text.toString())
        assertEquals(TextRange(0), state.selection)
        assertEquals(listOf(ComposerInlineMention(2, 11, project)), remaining)
    }

    @Test
    fun forwardDeleteDoesNotConsumeTheBoundMention() {
        val state = TextFieldState("@Topicc", TextRange(6))
        var remaining = mentions
        state.edit {
            replace(6, 7, "")
            selection = TextRange(6)
            remaining = applyMentionInputTransform(this, null, mentions)
        }
        assertEquals(mentions, remaining)
        assertEquals("@Topic", state.text.toString())
    }

    @Test
    fun composingInsideAMentionUnbindsItWithoutDestroyingUserInput() {
        val state = TextFieldState("@Topic", TextRange(3))
        var remaining = mentions
        state.edit {
            replace(2, 3, "友")
            selection = TextRange(3)
            remaining = applyMentionInputTransform(this, TextRange(2, 3), mentions)
        }
        assertEquals("@T友pic", state.text.toString())
        assertEquals(TextRange(3), state.selection)
        assertTrue(remaining.isEmpty())
        assertEquals(
            TextRange(3),
            snapMentionSelection(TextRange(3), TextRange(2, 3), mentions),
        )
    }

    @Test
    fun composingBesideAMentionPreservesBothTheNativeCompositionAndBinding() {
        val state = TextFieldState("@Topic ", TextRange(7))
        var remaining = mentions
        state.edit {
            replace(7, 7, "日")
            selection = TextRange(8)
            remaining = applyMentionInputTransform(this, null, mentions)
        }
        assertEquals("@Topic 日", state.text.toString())
        assertEquals(TextRange(8), state.selection)
        assertEquals(mentions, remaining)
    }

    @Test
    fun replacingASelectedMentionWithPlainTextKeepsNoBinding() {
        val state = TextFieldState("@Topic", TextRange(0, 6))
        var remaining = mentions
        state.edit {
            replace(0, 6, "@Topic copied")
            selection = TextRange(13)
            remaining = applyMentionInputTransform(this, null, mentions)
        }
        assertEquals("@Topic copied", state.text.toString())
        assertEquals(TextRange(13), state.selection)
        assertTrue(remaining.isEmpty())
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
