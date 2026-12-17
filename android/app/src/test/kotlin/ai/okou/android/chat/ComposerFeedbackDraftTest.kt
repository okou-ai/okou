package ai.okou.android.chat

import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.api.generated.ComposerDraft
import androidx.compose.ui.text.AnnotatedString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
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

    @Test
    fun singleAndMultiQuoteDraftsRoundTripCanonicalDocumentAndPreserveRawWhitespace() {
        val quote1 =
            ComposerFeedbackBlock(
                id = "fb-1",
                quote = "First quoted passage",
                noteText = "  Check ${chat.displayToken()} now  ",
                noteMentions =
                    listOf(ComposerInlineMention(8, 8 + chat.displayToken().length, chat)),
                eventId = CHAT_EVENT,
                range = ComposerFeedbackRange(10, 30),
            )
        val quote2 =
            ComposerFeedbackBlock(
                id = "fb-2",
                quote = "Artifact excerpt",
                noteText = "",
                source = ComposerFeedbackSource.Artifact("file-9", "plan.md", "art-9"),
            )
        val draft =
            EditableComposerDraft(
                feedbackBlocks = listOf(quote1, quote2),
                textGaps =
                    listOf(
                        ComposerTextGap("gap-0", "  Before  "),
                        ComposerTextGap("gap-1", "   "),
                        ComposerTextGap(
                            "gap-2",
                            "  After ${project.displayToken()}  ",
                            listOf(
                                ComposerInlineMention(
                                    8,
                                    8 + project.displayToken().length,
                                    project,
                                ),
                            ),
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
        assertEquals(3, hydrated.textGaps.size)
        assertEquals("  Before  ", hydrated.textGaps[0].text)
        assertEquals("   ", hydrated.textGaps[1].text)
        assertEquals("  After ${project.displayToken()}  ", hydrated.textGaps[2].text)
        assertEquals(draft.textGaps[2].mentions, hydrated.textGaps[2].mentions)
        assertEquals(quote1.quote, hydrated.feedbackBlocks[0].quote)
        assertEquals(quote1.noteText, hydrated.feedbackBlocks[0].noteText)
        assertEquals(quote1.noteMentions, hydrated.feedbackBlocks[0].noteMentions)
        assertEquals(CHAT_EVENT, hydrated.feedbackBlocks[0].eventId)
        assertEquals(ComposerFeedbackRange(10, 30), hydrated.feedbackBlocks[0].range)
        assertEquals(quote2.source, hydrated.feedbackBlocks[1].source)
        assertTrue(draft.sameContentAs(hydrated.copy(attachments = listOf(voice, file))))

        val roundTrip =
            EditableComposerDraft(
                    feedbackBlocks = hydrated.feedbackBlocks,
                    textGaps = hydrated.textGaps,
                )
                .draftDocument(hydrated.attachments)
        assertEquals(document, roundTrip)
    }

    @Test
    fun sendMessagePartsTrimEdgesAndOmitBlankGapsWhileKeepingQuoteOnlyNotes() {
        val draft =
            EditableComposerDraft(
                feedbackBlocks =
                    listOf(
                        ComposerFeedbackBlock(
                            id = "fb-1",
                            quote = "First quote",
                            noteText = " \u00a0Tighten ${chat.displayToken()} \n",
                            noteMentions =
                                listOf(
                                    ComposerInlineMention(
                                        10,
                                        10 + chat.displayToken().length,
                                        chat,
                                    ),
                                ),
                        ),
                        ComposerFeedbackBlock(
                            id = "fb-2",
                            quote = "Second quote",
                            noteText = "   \t\n  ",
                        ),
                    ),
                textGaps =
                    listOf(
                        ComposerTextGap("gap-0", "  Lead in  "),
                        ComposerTextGap("gap-1", " \u00a0\n "),
                        ComposerTextGap("gap-2", "  Wrap up  "),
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

        val secondNote = parts[2]["note"]!!.jsonArray
        assertTrue(secondNote.isEmpty())

        val prompt =
            draft.sendPromptText(
                voicePrompt = "Voice",
                attachmentOnlyPrompt = "Attachment",
                hasVoice = false,
            )
        assertEquals(
            "Lead in\nFirst quote\nTighten [Topic](/chats/$CHAT_PERSONAL)\nSecond quote\nWrap up",
            prompt,
        )
    }

    @Test
    fun normalizeSelectionQuoteStripsWordJoinersTrimsWhitespaceAndPairsUnambiguousRange() {
        val full = listOf(AnnotatedString("Intro #ff0000\u2060 target phrase end"))
        val unique =
            normalizeSelectionQuote(
                selectedTexts =
                    listOf(AnnotatedString(" \u00a0#ff0000\u2060 target phrase\ufeff ")),
                selectableTexts = full,
                eventId = CHAT_EVENT,
            )
        assertNotNull(unique)
        assertEquals("#ff0000 target phrase", unique!!.quote)
        assertEquals(CHAT_EVENT, unique.eventId)
        assertEquals(ComposerFeedbackRange(6, 27), unique.range)

        val repeated = listOf(AnnotatedString("repeat word and repeat word again"))
        val ambiguous =
            normalizeSelectionQuote(
                selectedTexts = listOf(AnnotatedString("repeat word")),
                selectableTexts = repeated,
                eventId = CHAT_EVENT,
            )
        assertNotNull(ambiguous)
        assertEquals("repeat word", ambiguous!!.quote)
        assertNull(ambiguous.eventId)
        assertNull(ambiguous.range)

        val mailSource =
            ComposerFeedbackSource.Mail("mail-1", ComposerFeedbackMailStatus.SENT, "sent-1")
        val fromMail =
            normalizeSelectionQuote(
                selectedTexts = listOf(AnnotatedString("Mail body line")),
                selectableTexts = listOf(AnnotatedString("Mail body line")),
                eventId = CHAT_EVENT,
                source = mailSource,
            )
        assertEquals(
            ComposerFeedbackSelection(
                "Mail body line",
                eventId = null,
                range = null,
                source = mailSource,
            ),
            fromMail,
        )

        assertNull(
            normalizeSelectionQuote(
                selectedTexts = listOf(AnnotatedString(" \u2060\u00a0\n\t ")),
                selectableTexts = full,
                eventId = CHAT_EVENT,
            ),
        )
    }

    @Test
    fun parseFeedbackPartRejectsUnpairedAnchorInvalidRangesUnknownKeysAndUnsupportedNotes() {
        val invalidParts =
            listOf(
                buildJsonObject {
                    put("type", "feedback")
                    put("quote", "")
                    put("note", JsonArray(emptyList()))
                },
                buildJsonObject {
                    put("type", "feedback")
                    put("quote", "Quote")
                    put("note", JsonArray(emptyList()))
                    put("eventId", CHAT_EVENT)
                },
                buildJsonObject {
                    put("type", "feedback")
                    put("quote", "Quote")
                    put("note", JsonArray(emptyList()))
                    put(
                        "range",
                        buildJsonObject {
                            put("start", 0)
                            put("end", 5)
                        },
                    )
                },
                buildJsonObject {
                    put("type", "feedback")
                    put("quote", "Quote")
                    put("note", JsonArray(emptyList()))
                    put("eventId", CHAT_EVENT)
                    put(
                        "range",
                        buildJsonObject {
                            put("start", 5)
                            put("end", 5)
                        },
                    )
                },
                buildJsonObject {
                    put("type", "feedback")
                    put("quote", "Quote")
                    put("note", JsonArray(emptyList()))
                    put("unexpected", true)
                },
                buildJsonObject {
                    put("type", "feedback")
                    put("quote", "Quote")
                    put(
                        "note",
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("type", "artifact")
                                    put("artifactId", "art-1")
                                    put("titleSnapshot", "Spec")
                                },
                            ),
                        ),
                    )
                },
                buildJsonObject {
                    put("type", "feedback")
                    put("quote", "Quote")
                    put(
                        "note",
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("type", "workspace_file")
                                    put("path", "README.md")
                                },
                            ),
                        ),
                    )
                },
                buildJsonObject {
                    put("type", "feedback")
                    put("quote", "Quote")
                    put("note", JsonArray(emptyList()))
                    put(
                        "source",
                        buildJsonObject {
                            put("type", "mail")
                            put("id", "m-1")
                            put("status", "deleted")
                        },
                    )
                },
                buildJsonObject {
                    put("type", "feedback")
                    put("quote", "Quote")
                    put("note", JsonArray(emptyList()))
                    put(
                        "source",
                        buildJsonObject {
                            put("type", "mail")
                            put("id", "m-1")
                            put("status", "sent")
                            put("sentId", "")
                        },
                    )
                },
            )
        for (part in invalidParts) {
            assertNull("Expected null for $part", parseFeedbackPart(part))
            val document = buildJsonObject {
                put(
                    "draftUserMessage",
                    buildJsonObject {
                        put("version", JsonPrimitive(1))
                        put("parts", JsonArray(listOf(part)))
                    },
                )
                put("draftAttachments", JsonNull)
            }
            assertNull("Expected unsupported draft for $part", document.editableContent())
        }
    }

    @Test
    fun parseFeedbackPartPreservesMailAndArtifactSources() {
        val sources =
            listOf(
                ComposerFeedbackSource.Mail("m-1", ComposerFeedbackMailStatus.DRAFT),
                ComposerFeedbackSource.Mail("m-2", ComposerFeedbackMailStatus.SENT, "s-2"),
                ComposerFeedbackSource.Mail("m-3", ComposerFeedbackMailStatus.SENT),
                ComposerFeedbackSource.Artifact("f-1", "spec.md"),
                ComposerFeedbackSource.Artifact("f-2", "notes.md", "art-2"),
            )
        for (source in sources) {
            val part =
                ComposerFeedbackBlock(id = "id", quote = "Excerpt", source = source)
                    .toDraftPart(trimForSend = false)
            val parsed = checkNotNull(parseFeedbackPart(part))
            assertEquals(source, parsed.source)
            assertEquals(part, parsed.toDraftPart(trimForSend = false))
        }
    }

    @Test
    fun appendingEditingAndRemovingFeedbackManagesGapsMentionsAndFocus() {
        val introMention = ComposerInlineMention(6, 6 + chat.displayToken().length, chat)
        val initial =
            EditableComposerDraft(
                text = "Intro ${chat.displayToken()}",
                mentions = listOf(introMention),
            )
        val (withFirst, firstId) =
            initial.withAppendedFeedback(
                ComposerFeedbackSelection("Quote one"),
            )
        assertTrue(withFirst.hasFeedback)
        assertEquals("", withFirst.text)
        assertTrue(withFirst.mentions.isEmpty())
        assertEquals(2, withFirst.textGaps.size)
        assertEquals("Intro ${chat.displayToken()}", withFirst.textGaps[0].text)
        assertEquals(listOf(introMention), withFirst.textGaps[0].mentions)

        val midGapId = withFirst.textGaps[1].id
        val midMention = ComposerInlineMention(4, 4 + project.displayToken().length, project)
        val withMid =
            checkNotNull(
                withFirst.withEditedBlock(
                    midGapId,
                    "Mid ${project.displayToken()}",
                    listOf(midMention),
                ),
            )
        val (withSecond, secondId) =
            withMid.withAppendedFeedback(
                ComposerFeedbackSelection("Quote two"),
            )

        val (afterFirstRemoved, nextFocus) =
            checkNotNull(
                withSecond.withRemovedFeedback(firstId, firstId),
            )
        assertEquals(1, afterFirstRemoved.feedbackBlocks.size)
        assertEquals(secondId, afterFirstRemoved.feedbackBlocks.single().id)
        val mergedGap = afterFirstRemoved.textGaps[0]
        assertEquals(mergedGap.id, nextFocus)
        val expectedText = "Intro ${chat.displayToken()}\nMid ${project.displayToken()}"
        assertEquals(expectedText, mergedGap.text)
        val shift = "Intro ${chat.displayToken()}\n".length
        assertEquals(listOf(introMention, midMention.shiftedBy(shift)), mergedGap.mentions)

        val (plain, plainFocus) =
            checkNotNull(
                afterFirstRemoved.withRemovedFeedback(secondId, secondId),
            )
        assertFalse(plain.hasFeedback)
        assertNull(plainFocus)
        assertEquals(expectedText, plain.text)
        assertEquals(listOf(introMention, midMention.shiftedBy(shift)), plain.mentions)
    }

    @Test
    fun sameContentAsIgnoresLocalBlockIdsAndDetectsSemanticDiffs() {
        val block =
            ComposerFeedbackBlock(
                id = "local-1",
                quote = "Quote",
                noteText = "Note",
                eventId = CHAT_EVENT,
                range = ComposerFeedbackRange(0, 5),
            )
        val draft =
            EditableComposerDraft(
                feedbackBlocks = listOf(block),
                textGaps = listOf(ComposerTextGap("lg-0", "A"), ComposerTextGap("lg-1", "B")),
            )
        val remoteSame =
            EditableDraftContent(
                text = "",
                attachments = emptyList(),
                feedbackBlocks = listOf(block.copy(id = "remote-1")),
                textGaps = listOf(ComposerTextGap("rg-0", "A"), ComposerTextGap("rg-1", "B")),
            )
        assertTrue(draft.sameContentAs(remoteSame))
        assertFalse(
            draft.sameContentAs(
                remoteSame.copy(
                    feedbackBlocks = listOf(block.copy(id = "remote-1", noteText = "Diff")),
                ),
            ),
        )
        assertFalse(
            draft.sameContentAs(
                remoteSame.copy(
                    textGaps = listOf(ComposerTextGap("rg-0", "A"), ComposerTextGap("rg-1", "C")),
                ),
            ),
        )
    }

    @Test
    fun mergeRejectedWithPreservesQuotesGapsAndMentionsFromBothDrafts() {
        val rejected =
            EditableComposerDraft(
                feedbackBlocks = listOf(ComposerFeedbackBlock("fb-1", "Rejected quote", "Note 1")),
                textGaps = listOf(ComposerTextGap("g-0"), ComposerTextGap("g-1", "End")),
            )
        val newerMention = ComposerInlineMention(4, 4 + chat.displayToken().length, chat)
        val newer =
            EditableComposerDraft(
                text = "New ${chat.displayToken()}",
                mentions = listOf(newerMention),
            )
        val merged = rejected.mergeRejectedWith(newer)
        assertEquals(1, merged.feedbackBlocks.size)
        assertEquals("Rejected quote", merged.feedbackBlocks.single().quote)
        assertEquals("End\n\nNew ${chat.displayToken()}", merged.textGaps[1].text)
        assertEquals(listOf(newerMention.shiftedBy("End\n\n".length)), merged.textGaps[1].mentions)
    }

    @Test
    fun quoteOnlyDraftCountsAsContentForListIndicatorsAndClearResetsFeedback() {
        val (quoted, _) =
            EditableComposerDraft(dirty = true)
                .withAppendedFeedback(
                    ComposerFeedbackSelection("Quote only"),
                )
        assertTrue(quoted.hasContent)
        assertEquals(
            setOf(CHAT_PERSONAL),
            draftThreadIdsForList(emptySet(), mapOf("thread:$CHAT_PERSONAL" to quoted)),
        )
        val cleared = quoted.cleared()
        assertFalse(cleared.hasContent)
        assertFalse(cleared.hasFeedback)
        assertEquals(
            emptySet<String>(),
            draftThreadIdsForList(setOf(CHAT_PERSONAL), mapOf("thread:$CHAT_PERSONAL" to cleared)),
        )
    }

    @Test
    fun withAppendedShareTextAppendsToTrailingGapWithoutLosingQuotes() {
        val (quoted, _) =
            EditableComposerDraft()
                .withAppendedFeedback(ComposerFeedbackSelection("Keep me"))
        val firstShare = quoted.withAppendedShareText("First share", emptyList())
        assertEquals(1, firstShare.feedbackBlocks.size)
        assertEquals("First share", firstShare.textGaps.last().text)

        val secondShare = firstShare.withAppendedShareText("Second share", emptyList())
        assertEquals(1, secondShare.feedbackBlocks.size)
        assertEquals("First share\n\nSecond share", secondShare.textGaps.last().text)
    }
}
