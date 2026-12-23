package ai.okou.android.chat

import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.api.generated.ComposerDraft
import androidx.compose.ui.text.AnnotatedString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ComposerFeedbackDraftTest {
    private val chat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Topic")
    private val project = ComposerMentionTarget.Project(CHAT_PROJECT, "Research")
    private val file =
        ChatAttachmentReference("file-1", "notes.txt", "text/plain", 42, "/artifacts/file-1.txt")
    private val voice = voiceReference("11111111-1111-4111-8111-111111111111")

    private fun mentionAt(start: Int, target: ComposerMentionTarget) =
        ComposerInlineMention(start, start + target.displayToken().length, target)

    private fun gap(id: String, text: String = "", m: List<ComposerInlineMention> = emptyList()) =
        ComposerTextGap(id, text, m)

    private fun sel(quote: String) = ComposerFeedbackSelection(quote)

    private fun annotated(vararg values: String) = values.map(::AnnotatedString)

    private fun parseObject(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun singleAndMultiQuoteDraftsRoundTripCanonicalDocumentAndPreserveRawWhitespace() {
        val quote1 =
            ComposerFeedbackBlock(
                "fb-1",
                "First quoted passage",
                "  Check ${chat.displayToken()} now  ",
                listOf(mentionAt(8, chat)),
                CHAT_EVENT,
                ComposerFeedbackRange(10, 30),
            )
        val quote2 =
            ComposerFeedbackBlock(
                id = "fb-2",
                quote = "Artifact excerpt",
                source = ComposerFeedbackSource.Artifact("file-9", "plan.md", "art-9"),
            )
        val draft =
            EditableComposerDraft(
                feedbackBlocks = listOf(quote1, quote2),
                textGaps =
                    listOf(
                        gap("gap-0", "  Before  "),
                        gap("gap-1", "   "),
                        gap(
                            "gap-2",
                            "  After ${project.displayToken()}  ",
                            listOf(mentionAt(8, project)),
                        ),
                    ),
                attachments = listOf(voice.restoredAttachment(), file.restoredAttachment()),
            )
        val document: ComposerDraft = draft.draftDocument(listOf(voice, file))
        assertNull(document.plainText())
        val hydrated = checkNotNull(document.editableContent())
        assertEquals("", hydrated.text)
        assertTrue(hydrated.mentions.isEmpty())
        assertEquals(listOf(file, voice), hydrated.attachments)
        assertEquals(2, hydrated.feedbackBlocks.size)
        assertEquals(
            listOf("  Before  ", "   ", "  After ${project.displayToken()}  "),
            hydrated.textGaps.map { it.text },
        )
        assertEquals(draft.textGaps[2].mentions, hydrated.textGaps[2].mentions)
        val first = hydrated.feedbackBlocks[0]
        assertEquals(quote1.quote, first.quote)
        assertEquals(quote1.noteText, first.noteText)
        assertEquals(quote1.noteMentions, first.noteMentions)
        assertEquals(CHAT_EVENT, first.eventId)
        assertEquals(ComposerFeedbackRange(10, 30), first.range)
        assertEquals(quote2.source, hydrated.feedbackBlocks[1].source)
        assertEquals(draft, draft.refreshed(hydrated.copy(attachments = listOf(voice, file)), null))
        assertEquals(
            document,
            EditableComposerDraft(
                    feedbackBlocks = hydrated.feedbackBlocks,
                    textGaps = hydrated.textGaps,
                )
                .draftDocument(hydrated.attachments),
        )
    }

    @Test
    fun sendMessagePartsTrimEdgesAndOmitBlankGapsWhileKeepingQuoteOnlyNotes() {
        val draft =
            EditableComposerDraft(
                feedbackBlocks =
                    listOf(
                        ComposerFeedbackBlock(
                            "fb-1",
                            "First quote",
                            " \u00a0Tighten ${chat.displayToken()} \n",
                            listOf(mentionAt(10, chat)),
                        ),
                        ComposerFeedbackBlock("fb-2", "Second quote", "   \t\n  "),
                    ),
                textGaps =
                    listOf(
                        gap("gap-0", "  Lead in  "),
                        gap("gap-1", " \u00a0\n "),
                        gap("gap-2", "  Wrap up  "),
                    ),
            )
        val parts = draft.sendMessageParts()
        assertEquals(
            listOf("text", "feedback", "feedback", "text"),
            parts.map { it.stringField("type") },
        )
        assertEquals("Lead in", parts[0].stringField("text"))
        assertEquals("Wrap up", parts[3].stringField("text"))

        val firstNote = parts[1]["note"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("text", "chat_thread"), firstNote.map { it.stringField("type") })
        assertEquals("Tighten ", firstNote[0].stringField("text"))
        assertTrue(parts[2]["note"]!!.jsonArray.isEmpty())
        assertEquals(
            "Lead in\nFirst quote\nTighten [Topic](/chats/$CHAT_PERSONAL)\nSecond quote\nWrap up",
            draft.sendPromptText("Voice", "Attachment", hasVoice = false),
        )
    }

    @Test
    fun normalizeSelectionQuoteStripsWordJoinersTrimsWhitespaceAndPairsUnambiguousRange() {
        val full = annotated("Intro #ff0000\u2060 target phrase end")
        val unique =
            normalizeSelectionQuote(
                annotated(" \u00a0#ff0000\u2060 target phrase\ufeff "),
                full,
                CHAT_EVENT,
            )
        assertNotNull(unique)
        assertEquals("#ff0000 target phrase", unique!!.quote)
        assertEquals(CHAT_EVENT, unique.eventId)
        assertEquals(ComposerFeedbackRange(6, 27), unique.range)

        val ambiguous =
            normalizeSelectionQuote(
                annotated("repeat word"),
                annotated("repeat word and repeat word again"),
                CHAT_EVENT,
            )
        assertNotNull(ambiguous)
        assertEquals("repeat word", ambiguous!!.quote)
        assertNull(ambiguous.eventId)
        assertNull(ambiguous.range)

        val mail = ComposerFeedbackSource.Mail("mail-1", ComposerFeedbackMailStatus.SENT, "sent-1")
        assertEquals(
            ComposerFeedbackSelection("Mail body line", source = mail),
            normalizeSelectionQuote(
                annotated("Mail body line"),
                annotated("Mail body line"),
                CHAT_EVENT,
                mail,
            ),
        )
        assertNull(normalizeSelectionQuote(annotated(" \u2060\u00a0\n\t "), full, CHAT_EVENT))
    }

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
            val part = parseObject(raw)
            assertNull("Expected null for $part", parseFeedbackPart(part))
            val doc =
                parseObject(
                    """{"draftUserMessage":{"version":1,"parts":[$raw]},"draftAttachments":null}""",
                )
            assertNull("Expected unsupported draft for $part", doc.editableContent())
            assertNull("Expected unsupported handoff for $part", doc.structuredContent())
        }
    }

    @Test
    fun parseFeedbackPartPreservesMailAndArtifactSources() {
        for (source in
            listOf(
                ComposerFeedbackSource.Mail("m-1", ComposerFeedbackMailStatus.DRAFT),
                ComposerFeedbackSource.Mail("m-2", ComposerFeedbackMailStatus.SENT, "s-2"),
                ComposerFeedbackSource.Mail("m-3", ComposerFeedbackMailStatus.SENT),
                ComposerFeedbackSource.Artifact("f-1", "spec.md"),
                ComposerFeedbackSource.Artifact("f-2", "notes.md", "art-2"),
            )) {
            val part =
                ComposerFeedbackBlock(id = "id", quote = "Excerpt", source = source)
                    .toDraftPart(trimForSend = false)
            val parsed = checkNotNull(parseFeedbackPart(part))
            assertEquals("$source", source, parsed.source)
            assertEquals("$source", part, parsed.toDraftPart(trimForSend = false))
        }
    }

    @Test
    fun appendingEditingAndRemovingFeedbackManagesGapsMentionsAndFocus() {
        val introMention = mentionAt(6, chat)
        val initial =
            EditableComposerDraft("Intro ${chat.displayToken()}", mentions = listOf(introMention))
        val (withFirst, firstId) = initial.withAppendedFeedback(sel("Quote one"))
        assertTrue(withFirst.hasFeedback)
        assertEquals("", withFirst.text)
        assertTrue(withFirst.mentions.isEmpty())
        assertEquals(2, withFirst.textGaps.size)
        assertEquals("Intro ${chat.displayToken()}", withFirst.textGaps[0].text)
        assertEquals(listOf(introMention), withFirst.textGaps[0].mentions)

        val midMention = mentionAt(4, project)
        val withMid =
            checkNotNull(
                withFirst.withEditedBlock(
                    withFirst.textGaps[1].id,
                    ComposerInlineContent("Mid ${project.displayToken()}", listOf(midMention)),
                ),
            )
        val (withSecond, secondId) = withMid.withAppendedFeedback(sel("Quote two"))
        val (afterFirstRemoved, nextFocus) =
            checkNotNull(withSecond.withRemovedFeedback(firstId, firstId))
        assertEquals(1, afterFirstRemoved.feedbackBlocks.size)
        assertEquals(secondId, afterFirstRemoved.feedbackBlocks.single().id)
        val mergedGap = afterFirstRemoved.textGaps[0]
        assertEquals(mergedGap.id, nextFocus)
        val expectedText = "Intro ${chat.displayToken()}\nMid ${project.displayToken()}"
        val expectedMentions =
            listOf(introMention, midMention.shiftedBy("Intro ${chat.displayToken()}\n".length))
        assertEquals(expectedText, mergedGap.text)
        assertEquals(expectedMentions, mergedGap.mentions)

        val (plain, plainFocus) =
            checkNotNull(afterFirstRemoved.withRemovedFeedback(secondId, secondId))
        assertFalse(plain.hasFeedback)
        assertNull(plainFocus)
        assertEquals(expectedText, plain.text)
        assertEquals(expectedMentions, plain.mentions)
    }

    @Test
    fun refreshingQuotesKeepsEditorIdsAndAppliesRemoteChanges() {
        val block =
            ComposerFeedbackBlock(
                "local-1",
                "Quote",
                "Note",
                eventId = CHAT_EVENT,
                range = ComposerFeedbackRange(0, 5),
            )
        val draft =
            EditableComposerDraft(
                feedbackBlocks = listOf(block),
                textGaps = listOf(gap("lg-0", "A"), gap("lg-1", "B")),
            )
        val remoteSame =
            EditableDraftContent(
                "",
                emptyList(),
                feedbackBlocks = listOf(block.copy(id = "remote-1")),
                textGaps = listOf(gap("rg-0", "A"), gap("rg-1", "B")),
            )
        assertEquals(draft, draft.refreshed(remoteSame, null))
        val sync = parseObject("""{"revision":2}""")
        assertEquals(draft.copy(sync = sync), draft.refreshed(remoteSame, sync))
        val changes =
            remoteSame.copy(
                feedbackBlocks = listOf(block.copy(id = "remote-1", noteText = "Diff")),
                textGaps = listOf(gap("rg-0", "A"), gap("rg-1", "C")),
            )
        assertEquals(
            draft.copy(
                feedbackBlocks = listOf(block.copy(noteText = "Diff")),
                textGaps = listOf(gap("lg-0", "A"), gap("lg-1", "C")),
            ),
            draft.refreshed(changes, null),
        )
        val replacement = block.copy(id = "remote-2", eventId = CHAT_PERSONAL)
        val replaced = draft.refreshed(remoteSame.copy(feedbackBlocks = listOf(replacement)), null)
        assertNull(replaced.blockContent(block.id))
        assertNull(replaced.blockContent("lg-0"))
        assertEquals(replacement, replaced.feedbackBlocks.single())
    }

    @Test
    fun mergeRejectedWithPreservesQuotesGapsAndMentionsFromBothDrafts() {
        val rejected =
            EditableComposerDraft(
                feedbackBlocks = listOf(ComposerFeedbackBlock("fb-1", "Rejected quote", "Note 1")),
                textGaps = listOf(gap("g-0"), gap("g-1", "End")),
            )
        val newerMention = mentionAt(4, chat)
        val merged =
            rejected.mergeRejectedWith(
                EditableComposerDraft(
                    "New ${chat.displayToken()}",
                    mentions = listOf(newerMention),
                ),
            )
        assertEquals(1, merged.feedbackBlocks.size)
        assertEquals("Rejected quote", merged.feedbackBlocks.single().quote)
        assertEquals("End\n\nNew ${chat.displayToken()}", merged.textGaps[1].text)
        assertEquals(listOf(newerMention.shiftedBy("End\n\n".length)), merged.textGaps[1].mentions)
    }

    @Test
    fun quoteOnlyDraftCountsAsContentForListIndicatorsAndClearResetsFeedback() {
        val (quoted, _) =
            EditableComposerDraft(dirty = true).withAppendedFeedback(sel("Quote only"))
        assertTrue(quoted.hasContent)
        assertEquals(
            setOf(CHAT_PERSONAL),
            draftThreadIdsFromFlags(
                emptySet(),
                threadDraftFlags(mapOf("thread:$CHAT_PERSONAL" to quoted)),
            ),
        )
        val cleared = quoted.cleared()
        assertFalse(cleared.hasContent)
        assertFalse(cleared.hasFeedback)
        assertFalse(cleared.needsSave)
        val deleted =
            checkNotNull(quoted.withRemovedFeedback(quoted.feedbackBlocks.single().id, null)).first
        assertTrue(deleted.dirty)
        assertEquals(
            emptySet<String>(),
            draftThreadIdsFromFlags(
                setOf(CHAT_PERSONAL),
                threadDraftFlags(mapOf("thread:$CHAT_PERSONAL" to deleted)),
            ),
        )
    }

    @Test
    fun withAppendedShareTextAppendsToTrailingGapWithoutLosingQuotes() {
        val (quoted, _) = EditableComposerDraft().withAppendedFeedback(sel("Keep me"))
        val firstShare = quoted.withAppendedShareText("First share", emptyList())
        assertEquals(1, firstShare.feedbackBlocks.size)
        assertEquals("First share", firstShare.textGaps.last().text)

        val secondShare = firstShare.withAppendedShareText("Second share", emptyList())
        assertEquals(1, secondShare.feedbackBlocks.size)
        assertEquals("First share\n\nSecond share", secondShare.textGaps.last().text)
    }
}
