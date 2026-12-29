package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.ComposerInlineMention as Mention
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class ComposerMentionDocumentTest {
    private val chat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Topic")
    private val project = ComposerMentionTarget.Project(CHAT_PROJECT, "Research")
    private val mentions = listOf(Mention(0, 6, chat))

    private fun TextFieldState.applyTransform(
        start: Int,
        end: Int,
        replacement: String,
        caret: Int,
        current: List<Mention> = mentions,
        composition: TextRange? = null,
    ): List<Mention> {
        val input = ComposerInputEdit(ComposerInlineContent(text.toString(), current), 0)
        edit {
            replace(start, end, replacement)
            selection = TextRange(caret)
            input.transform(this, composition)
        }
        return input.content.mentions
    }

    private fun transform(
        initial: String,
        selection: TextRange,
        start: Int,
        end: Int,
        replacement: String,
        caret: Int,
        current: List<Mention> = mentions,
        composition: TextRange? = null,
    ): Pair<TextFieldState, List<Mention>> =
        TextFieldState(initial, selection).let {
            it to it.applyTransform(start, end, replacement, caret, current, composition)
        }

    @Test
    fun sameTitleReplacementSendsOnlyTheLatestBindingAndKeepsTypedLookalikesPlain() {
        val text = "@Topic @Topic"
        val replacement = chat.copy(threadId = CHAT_EVENT)
        val updated = listOf(mentions.single().copy(target = replacement))
        val parts = composerMessageParts(text, updated)
        assertEquals(listOf(replacement.messagePart(), textDraftPart(" @Topic")), parts)
        val saved = checkNotNull(plainDraftDocument(text, mentions = updated).editableContent())
        assertEquals(updated, saved.mentions)
        assertEquals(text, saved.text)
        assertEquals(parts, ComposerInlineContent(saved.text, saved.mentions).parts())
    }

    @Test
    fun duplicateInsertionAtTheLeftBoundaryMovesTheMention() {
        val (state, remaining) = transform("@Topic", TextRange(0), 0, 0, "@", 1)
        assertEquals("@@Topic", state.text.toString())
        assertEquals(listOf(Mention(1, 7, chat)), remaining)
    }

    @Test
    fun editsOutsideAMentionKeepItsBinding() {
        val (state, first) =
            transform(
                "Read @Topic soon",
                TextRange(5),
                5,
                5,
                "about ",
                11,
                listOf(Mention(5, 11, chat)),
            )
        assertEquals(listOf(Mention(11, 17, chat)), first)
        state.edit { selection = TextRange(22) }
        assertEquals(first, state.applyTransform(22, 22, "!", 23, first))
    }

    @Test
    fun boundaryBackspaceDeletesOnlyTheBoundMentionAndShiftsTheNextOne() {
        val values = mentions + Mention(8, 17, project)
        val (state, remaining) = transform("@Topiccc@Research", TextRange(6), 5, 6, "", 5, values)
        assertEquals("cc@Research", state.text.toString())
        assertEquals(TextRange(0), state.selection)
        assertEquals(listOf(Mention(2, 11, project)), remaining)
    }

    @Test
    fun forwardDeleteDoesNotConsumeTheBoundMention() {
        val (state, remaining) = transform("@Topicc", TextRange(6), 6, 7, "", 6)
        assertEquals(mentions, remaining)
        assertEquals("@Topic", state.text.toString())
    }

    @Test
    fun composingInsideAMentionUnbindsItWithoutDestroyingUserInput() {
        val (state, remaining) =
            transform("@Topic", TextRange(3), 2, 3, "友", 3, composition = TextRange(2, 3))
        assertEquals("@T友pic", state.text.toString())
        assertEquals(TextRange(3), state.selection)
        assertTrue(remaining.isEmpty())
        assertEquals(TextRange(3), snapMentionSelection(TextRange(3), TextRange(2, 3), mentions))
    }

    @Test
    fun composingBesideAMentionPreservesBothTheNativeCompositionAndBinding() {
        val (state, remaining) = transform("@Topic ", TextRange(7), 7, 7, "日", 8)
        assertEquals("@Topic 日", state.text.toString())
        assertEquals(TextRange(8), state.selection)
        assertEquals(mentions, remaining)
    }

    @Test
    fun replacingASelectedMentionWithPlainTextKeepsNoBinding() {
        val (state, remaining) = transform("@Topic", TextRange(0, 6), 0, 6, "@Topic copied", 13)
        assertEquals("@Topic copied", state.text.toString())
        assertEquals(TextRange(13), state.selection)
        assertTrue(remaining.isEmpty())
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
                Mention(7, 7 + chat.displayToken().length, chat),
                Mention(text.length - project.displayToken().length, text.length, project),
            )
        val expected =
            """@plain [\[A\\B\]](/chats/$CHAT_PERSONAL) [Research](/projects/$CHAT_PROJECT)"""
        assertEquals(expected, composerPromptText(text, spans))
    }
}
