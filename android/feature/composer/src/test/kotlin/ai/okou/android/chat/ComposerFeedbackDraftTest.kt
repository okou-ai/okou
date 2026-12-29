package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.EditableComposerDraft as Draft
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class ComposerFeedbackDraftTest {
    private val chat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Topic")

    private fun sel(quote: String) = ComposerFeedbackSelection(quote)

    @Test
    fun parseFeedbackPartRejectsUnpairedAnchorInvalidRangesUnknownKeysAndUnsupportedNotes() {
        for (raw in
            listOf(
                """{"type":"feedback","quote":"","note":[]}""",
                """{"type":"feedback","quote":"Quote","note":[],"eventId":"$CHAT_EVENT"}""",
                """{"type":"feedback","quote":"Quote","note":[],"range":{"start":0,"end":5}}""",
                """{"type":"feedback","quote":"Quote","note":[],"eventId":"$CHAT_EVENT","range":{"start":5,"end":5}}""",
                """{"type":"feedback","quote":"Quote","note":[],"unexpected":true}""",
                """{"type":"feedback","quote":"Quote","note":[{"type":"artifact","artifactId":"art-1","titleSnapshot":"Spec"}]}""",
                """{"type":"feedback","quote":"Quote","note":[{"type":"workspace_file","path":"README.md"}]}""",
                """{"type":"feedback","quote":"Quote","note":[],"source":{"type":"mail","id":"m-1","status":"deleted"}}""",
                """{"type":"feedback","quote":"Quote","note":[],"source":{"type":"mail","id":"m-1","status":"sent","sentId":""}}""",
            )) {
            val part = parseJsonObject(raw)
            assertNull("Expected null for $part", parseFeedbackPart(part))
            val jsonText =
                """{"draftUserMessage":{"version":1,"parts":[$raw]},"draftAttachments":null}"""
            val doc = parseJsonObject(jsonText)
            assertNull("Expected unsupported draft for $part", doc.editableContent())
            assertNull("Expected unsupported handoff for $part", doc.structuredContent())
        }
    }

    @Test
    fun withAppendedShareTextAppendsToTrailingGapWithoutLosingQuotes() {
        val (quoted, _) = Draft().withAppendedFeedback(sel("Keep me"))
        val firstShare = quoted.withAppendedShareText("First share", emptyList())
        assertEquals(1, firstShare.feedbackBlocks.size)
        assertEquals("First share", firstShare.textGaps.last().text)

        val secondShare = firstShare.withAppendedShareText("Second share", emptyList())
        assertEquals(1, secondShare.feedbackBlocks.size)
        assertEquals("First share\n\nSecond share", secondShare.textGaps.last().text)
    }

    @Test
    fun localEditsAndClearsOverrideTheConfirmedListWhileSavedCopiesFollowIt() {
        val drafts =
            mapOf(
                "thread:$CHAT_PERSONAL" to Draft("Cached draft"),
                "thread:$CHAT_IN_PROJECT" to Draft("\u00a0", dirty = true),
                "thread:edited" to Draft("New edits", dirty = true),
                "new:" to Draft("New chat draft", dirty = true),
            )
        val flags = threadDraftFlags(drafts)
        val threads =
            listOf(
                testConfirmedChat().copy(hasDraft = false),
                testConfirmedChat(id = CHAT_IN_PROJECT).copy(hasDraft = true),
                testConfirmedChat(id = "remote-draft").copy(hasDraft = true),
            )
        val expected = setOf("remote-draft", "edited")
        assertEquals(expected, draftThreadIdsFromFlags(threads.confirmedDraftIds(), flags))
        assertEquals(setOf("edited"), draftThreadIdsFromFlags(emptySet(), flags))
    }
}
