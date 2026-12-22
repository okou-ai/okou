package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.HISTORY_RUN
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.SetThreadModelRequestCodexServiceTier
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.historyEventWire
import ai.okou.android.testConfirmedChat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ConversationModelChangesTest {
    @Test
    fun modelAndSpeedChangesBelongToDistinctRunsRatherThanSteersOrQueuedInputs() {
        val history =
            transcript(
                input(1, "one", "auto"),
                input(2, "two", "okou-1.0"),
                input(3, "two", "steer-must-not-replace-capture"),
                input(4, null, "unclaimed"),
                input(5, "three", "gpt-model", "priority"),
                input(6, "four", "gpt-model", "ultrafast"),
                input(7, "five", "gpt-model", "priority"),
                input(8, "six", "gpt-model"),
            )
        assertEquals(
            listOf(
                null,
                null,
                null,
                null,
                HistoryModelChangeKind.Model,
                HistoryModelChangeKind.Speed,
                HistoryModelChangeKind.Speed,
                HistoryModelChangeKind.FastMode,
            ),
            history.messages.map { it.modelChange?.kind },
        )
        assertEquals("gpt-model", history.messages[4].modelChange?.selection?.selectedModel)
        assertTrue(checkNotNull(history.messages[4].modelChange).selection.fast)
        assertFalse(checkNotNull(history.messages.last().modelChange).selection.fast)
        assertNull(history.messages[3].runModel)
    }

    @Test
    fun missingHistoricalAnnotationBreaksComparisonAndRejectedInputsDoNotChangeIt() {
        val history =
            transcript(
                input(1, "one", "original"),
                input(2, "two", null),
                input(3, "three", "next"),
                input(4, "rejected", "rejected", type = "input.rejected"),
                input(5, "four", "next", "priority", type = "input.automation"),
            )
        assertEquals(
            listOf(
                null,
                null,
                null,
                null,
                HistoryModelChange(
                    HistoryModelChangeKind.FastMode,
                    HistoryModelSelection("next", ChatArchiveChatThreadsItemServiceTier.PRIORITY),
                ),
            ),
            history.messages.map { it.modelChange },
        )
        assertNull(history.messages[3].runModel)
        assertEquals(listOf("Input 5"), history.messages.last().blocks.map { it.text })
    }

    @Test
    fun claimedReplacementAddsOnlyTheConfirmedNotice() {
        val queued = input(2, null, null)
        val first = input(1, "one", "original")
        assertTrue(transcript(first, queued).messages.all { it.modelChange == null })
        val claimed =
            HistoryEvent.decode(
                historyEventWire(
                    "event-3",
                    3,
                    type = "input.prompt",
                    run = "two",
                    revoke = queued.id,
                    payload = payload(3, "confirmed", null),
                ),
            )
        val history = transcript(first, queued, claimed)
        assertEquals(listOf(first.id, claimed.id), history.messages.map { it.id })
        assertEquals("confirmed", history.messages.last().modelChange?.selection?.selectedModel)
        assertEquals("confirmed", history.messages.last().runModel?.selectedModel)
    }

    @Test
    fun activePreviewUsesOptimisticEditsAndDisappearsOnRollbackOrCompletion() {
        val history = transcript(input(1, "one", "original"))
        val chat = testConfirmedChat(CHAT_PERSONAL, title = "Chat", selectedModel = "original")
        assertNull(history.activeModelChange(chat))
        val edit =
            ConversationModelEdit(
                SetThreadModelRequest(
                    model = "next",
                    eventId = "model-edit",
                    serviceTierEventId = "tier-edit",
                    codexServiceTier =
                        CanonicalOptional.Present(SetThreadModelRequestCodexServiceTier.FAST),
                ),
                expectedModel = null,
            )
        val effective = chat.withModelEdits(ConversationModelEdits(listOf(edit)))
        assertEquals(HistoryModelChangeKind.Model, history.activeModelChange(effective)?.kind)
        assertTrue(checkNotNull(history.activeModelChange(effective)).selection.fast)
        assertNull(history.activeModelChange(chat.withModelEdits(ConversationModelEdits())))
        for (execution in
            listOf(
                HistoryExecution.Completed,
                HistoryExecution.Cancelled,
                HistoryExecution.Failed,
            )) {
            assertNull(history.copy(execution = execution).activeModelChange(effective))
        }
    }

    @Test
    fun effortOnlyKeepsFastModeUntilAnExplicitClearChangesTheNextRun() {
        val history = transcript(input(1, "one", "gpt-model", "priority"))
        val chat =
            testConfirmedChat(
                CHAT_PERSONAL,
                title = null,
                selectedModel = "gpt-model",
                serviceTier = ChatArchiveChatThreadsItemServiceTier.PRIORITY,
            )
        val effort =
            ConversationModelEdit(
                SetThreadModelRequest("gpt-model", SetThreadModelRequestReasoningEffort.HIGH),
                expectedModel = "gpt-model",
            )
        val clear =
            ConversationModelEdit(
                SetThreadModelRequest(
                    "gpt-model",
                    codexServiceTier = CanonicalOptional.Present(null),
                ),
                expectedModel = "gpt-model",
            )
        val adjusted = chat.withModelEdits(ConversationModelEdits(listOf(effort)))
        assertEquals("HIGH", adjusted.modelSettings?.get("gpt-model")?.effort?.name)
        assertEquals(chat.serviceTier, adjusted.serviceTier)
        assertNull(history.activeModelChange(adjusted))

        val standard = chat.withModelEdits(ConversationModelEdits(listOf(effort, clear)))
        assertEquals(adjusted.modelSettings, standard.modelSettings)
        assertNull(standard.serviceTier)
        assertEquals(HistoryModelChangeKind.FastMode, history.activeModelChange(standard)?.kind)
    }

    @Test
    fun activeCaptureStaysWithItsFirstInputAndSpeedChangesHavePriorityOverFastMode() {
        val history =
            transcript(
                input(1, "one", "gpt-model", "ultrafast"),
                input(2, "one", "steer-model"),
            )
        val chat =
            testConfirmedChat(
                CHAT_PERSONAL,
                title = null,
                selectedModel = "gpt-model",
                serviceTier = ChatArchiveChatThreadsItemServiceTier.PRIORITY,
            )
        assertEquals(HistoryModelChangeKind.Speed, history.activeModelChange(chat)?.kind)
        assertTrue(checkNotNull(history.activeModelChange(chat)).selection.fast)
        assertNull(
            history.activeModelChange(
                chat.copy(serviceTier = ChatArchiveChatThreadsItemServiceTier.ULTRAFAST),
            ),
        )
        assertNull(transcript(input(1, null, "gpt-model")).activeModelChange(chat))
    }

    @Test
    fun artifactTitleRemainsVerbatimBetweenExistingMessageParts() {
        val title = "  **Report** [final](https://example.test/report)\n第二版  "
        val artifact = artifactPart(title)
        val event =
            promptEvent(
                """{"type":"text","text":"Review "}""",
                artifact,
                """{"type":"chat_thread","threadId":"$CHAT_PERSONAL","titleSnapshot":"Prior chat"}""",
                """{"type":"template","titleSnapshot":"Template"}""",
                """{"type":"project","nameSnapshot":"Project"}""",
            )
        val message = transcript(event).messages.single()
        assertEquals(
            listOf(
                HistoryBlockKind.Text,
                HistoryBlockKind.Reference,
                HistoryBlockKind.Reference,
                HistoryBlockKind.Reference,
                HistoryBlockKind.Reference,
            ),
            message.blocks.map { it.kind },
        )
        assertEquals("Review ", message.blocks.first().text)
        assertEquals(
            listOf(title, "Prior chat", "Template", "Project"),
            message.blocks.drop(1).map { it.title },
        )
        assertEquals(Json.parseToJsonElement(artifact).toString(), message.blocks[1].text)
        assertNull(message.blocks[1].attachment)
        assertNull(message.trigger)
        assertEquals(event.archiveJson(), HistoryEvent.decode(event.archiveJson()).archiveJson())
    }

    @Test
    fun artifactOnlyInputIsVisibleAndAcceptsCatalogUuidFormsWithoutTrimmingTitles() {
        val ids =
            listOf(
                "12345678-1234-4234-8234-123456789abc",
                "12345678-1234-7234-a234-123456789ABC",
                "00000000-0000-0000-0000-000000000000",
                "ffffffff-ffff-ffff-ffff-ffffffffffff",
            )
        for (id in ids) {
            val message = transcript(promptEvent(artifactPart(" ", id))).messages.single()
            assertEquals(HistoryBlockKind.Reference, message.blocks.single().kind)
            assertEquals(" ", message.blocks.single().title)
            assertEquals(true, message.visibleInConversation())
        }
    }

    @Test
    fun malformedArtifactPartsRemainUnsupportedAndRoundTripRawJson() {
        val malformed =
            listOf(
                """{"type":"artifact","artifactId":"short-id","titleSnapshot":"Report"}""",
                """{"type":"artifact","artifactId":"12345678-1234-4234-1234-123456789abc","titleSnapshot":"Report"}""",
                """{"type":"artifact","artifactId":"$ArtifactId","titleSnapshot":""}""",
                """{"type":"artifact","artifactId":"$ArtifactId","titleSnapshot":42}""",
                """{"type":"artifact","artifactId":"$ArtifactId","titleSnapshot":null}""",
                """{"type":"artifact","artifactId":"$ArtifactId"}""",
                """{"type":"artifact","titleSnapshot":"Report"}""",
                """{"type":"artifact","artifactId":"$ArtifactId","titleSnapshot":"Report","url":"https://example.test/report"}""",
            )
        for (part in malformed) {
            val event = promptEvent(part)
            val block = transcript(event).messages.single().blocks.single()
            assertEquals(part, HistoryBlockKind.Unsupported, block.kind)
            assertEquals(Json.parseToJsonElement(part).toString(), block.text)
            assertEquals(
                event.archiveJson(),
                HistoryEvent.decode(event.archiveJson()).archiveJson(),
            )
        }
    }

    @Test
    fun feedbackNoteDisplaysArtifactTitleAfterAnUnsupportedNote() {
        val artifact = artifactPart("https://example.test/looks-like-a-link")
        val feedback =
            """{"type":"feedback","quote":"Quoted passage","note":[{"type":"future_note","payload":{"keep":true}},$artifact]}"""
        val event = promptEvent(feedback)
        val message = transcript(event).messages.single()
        val block = message.blocks.single()
        assertEquals(HistoryBlockKind.Feedback, block.kind)
        assertEquals("Quoted passage", block.title)
        assertEquals(Json.parseToJsonElement(feedback).toString(), block.text)
        val projected = checkNotNull(block.feedback)
        assertEquals("Quoted passage", projected.quote)
        assertEquals(HistoryBlockKind.Unsupported, projected.note.first().kind)
        val noteArtifact = projected.note.last()
        assertEquals(HistoryBlockKind.Reference, noteArtifact.kind)
        assertEquals("https://example.test/looks-like-a-link", noteArtifact.title)
        assertEquals(HistoryInlineReference.Title, noteArtifact.inlineReference)
        assertEquals(Json.parseToJsonElement(artifact).toString(), noteArtifact.text)
        assertEquals(event.archiveJson(), HistoryEvent.decode(event.archiveJson()).archiveJson())
    }

    @Test
    fun unfamiliarPartsAndMalformedNoteArtifactsKeepTheirRawPayloads() {
        val future = """{"type":"future","payload":{"items":[1,null,{"flag":true}]}}"""
        val artifact =
            """{"type":"artifact","artifactId":"$ArtifactId","titleSnapshot":"Report","future":true}"""
        val feedback = """{"type":"feedback","quote":"Quote","note":[$artifact]}"""
        val event = promptEvent(future, feedback)
        val blocks = transcript(event).messages.single().blocks
        assertEquals(HistoryBlockKind.Unsupported, blocks.first().kind)
        assertEquals(Json.parseToJsonElement(future).toString(), blocks.first().text)
        assertEquals(HistoryBlockKind.Feedback, blocks.last().kind)
        val noteBlock = checkNotNull(blocks.last().feedback).note.single()
        assertEquals(HistoryBlockKind.Unsupported, noteBlock.kind)
        assertEquals(Json.parseToJsonElement(artifact).toString(), noteBlock.text)
        val restored = HistoryEvent.decode(event.archiveJson())
        assertEquals(
            Json.parseToJsonElement("""{"version":1,"parts":[$future,$feedback]}"""),
            restored.userMessage,
        )
        assertEquals(event.archiveJson(), restored.archiveJson())
    }

    @Test
    fun projectionPreservesStructuredUnknownsRejectionsAndRevocation() {
        val input =
            historyRow(
                "input",
                2,
                type = "input.prompt",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"hello"},{"type":"future","data":[null,7]}]}}""",
            )
        val rejected =
            historyRow(
                "rejected",
                7,
                type = "input.rejected",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"rejected content"}]},"error":"Not admitted"}""",
                revoke = "input",
            )
        val stopped =
            historyRow(
                seq = 17,
                type = "run.cancelled",
                payload = """{"error":"Stopped by user"}""",
            )
        val result = transcript(input, rejected, stopped)
        assertEquals(listOf("rejected", HISTORY_LAST_EVENT), result.messages.map { it.id })
        assertTrue(result.messages.first().rejected)
        assertEquals(
            listOf(HistoryBlock(HistoryBlockKind.Text, "rejected content")),
            result.messages.first().blocks,
        )
        assertEquals(HistoryExecution.Cancelled, result.execution)
        assertEquals("run.cancelled", result.messages.last().status)
        val raw = transcript(input)
        assertEquals(HistoryBlockKind.Unsupported, raw.messages.single().blocks.last().kind)
        assertTrue(raw.messages.single().blocks.last().text.contains("future"))
        val terminal =
            historyRow(seq = 17, type = "run.completed", payload = """{"content":"Final answer"}""")
        val budget =
            historyRow(
                "budget",
                7,
                type = "input.budget",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"More budget"}]}}""",
            )
        val content = transcript(budget, terminal)
        assertEquals(listOf("Final answer"), content.messages.flatMap { it.blocks }.map { it.text })
        val usage =
            historyRow(type = "usage.recorded", payload = """{"usage":{"futureMetric":5}}""")
        val usageOnly = transcript(usage)
        assertTrue(usageOnly.messages.isEmpty())
        assertEquals(setOf(usage.id), usageOnly.persistedIds)
        assertTrue(usage.archiveJson().contains("\"futureMetric\":5"))
    }

    @Test
    fun replyCopyPreservesTableCellAndRowBoundaries() {
        val table =
            "Outside\ttable\n\n| Evidence | Status |\n| --- | --- |\n" +
                "| `First\tsecond` | Checked |\n| Here&#13;&#10;there | |"
        assertEquals(
            "Outside\ttable\n\nEvidence\tStatus\nFirst second\tChecked\nHere there\t",
            conversationMarkdownForCopy(table, "Image"),
        )
        assertEquals(
            "Status\n\n",
            conversationMarkdownForCopy("| Status |\n| --- |\n| |\n| |", "Image"),
        )
    }

    @Test
    fun replyCopyUsesKnownStableTargetsAndLocalizedImageDescriptions() {
        val external = "https://example.com/evidence.png"
        val temporary = "$external?signature=temporary"
        val protected = "/artifacts/evidence01.png"
        val granted =
            listOf(external, temporary).associate {
                checkNotNull(inlineImageSource(it)) to "evidence.png"
            }
        val label = "图片"
        val source =
            "![]($external)\n\n![]($temporary)\n\n" +
                "[![Protected target]($external)]($protected)\n\n" +
                "[![Temporary target]($external)]($temporary)\n\n" +
                "[![]($protected)](https://example.com/notes)"
        assertEquals(
            "evidence.png [$external]\n\nevidence.png\n\nProtected target\n\nTemporary target\n\n$label",
            conversationMarkdownForCopy(source, label, granted),
        )
        assertEquals(
            "Protected target [${BuildConfig.WEB_ORIGIN.trimEnd('/')}$protected]",
            conversationMarkdownForCopy(
                "[![Protected target]($external)]($protected)",
                label,
                granted + (protected to "protected.png"),
            ),
        )
    }

    @Test
    fun artifactMarkdownIndexesNestedCodeAndGalleryTargetsInDocumentOrder() {
        val doc =
            ArtifactMarkdownDocument(
                "> ~~~kotlin\n> val number = 1\n> ~~~\n\n" +
                    "1. ![First](/artifacts/thumbnail1.png)\n" +
                    "2. [![Linked](/artifacts/thumbnail1.png)](https://example.org)\n\n" +
                    "| Chart |\n| --- |\n| ![Last](/artifacts/thumbnail1.png) |\n\n" +
                    "    indented block\n",
            )
        assertEquals(
            ConversationCodeSource("kotlin", "val number = 1\n", closed = true),
            doc.codeAt(ConversationCodeTarget("document", 0, "0/0")),
        )
        assertEquals(
            "indented block\n",
            doc.codeAt(ConversationCodeTarget("document", 0, "3"))?.text,
        )
        assertEquals(listOf("First", "Last"), doc.images.map { it.second.description })
        assertNotEquals(doc.images.first().first, doc.images.last().first)
    }

    private fun artifactPart(title: String, id: String = ArtifactId) =
        """{"type":"artifact","artifactId":"$id","titleSnapshot":${JsonPrimitive(title)}}"""

    private fun promptEvent(vararg parts: String): HistoryEvent =
        HistoryEvent.decode(
            historyEventWire(
                HISTORY_RUN,
                1,
                type = "input.prompt",
                payload = """{"userMessage":{"version":1,"parts":[${parts.joinToString(",")}]}}""",
            ),
        )

    private fun historyRow(
        id: String = HISTORY_LAST_EVENT,
        seq: Long = 37,
        thread: String = CHAT_PERSONAL,
        type: String = "output.message",
        payload: String = "{\"content\":\"reply\"}",
        revoke: String? = null,
    ) = HistoryEvent.decode(historyEventWire(id, seq, thread, type, payload, revoke = revoke))

    private fun input(
        seq: Long,
        run: String?,
        model: String?,
        tier: String? = null,
        type: String = "input.prompt",
    ) =
        HistoryEvent.decode(
            historyEventWire(
                "event-$seq",
                seq,
                type = type,
                run = run,
                payload = payload(seq, model, tier),
            ),
        )

    private fun payload(seq: Long, model: String?, tier: String?): String {
        val annotation =
            if (model == null) ""
            else
                ",{\"type\":\"model\",\"selectedModel\":${JsonPrimitive(model)}" +
                    (tier?.let { ",\"serviceTier\":${JsonPrimitive(it)}" } ?: "") +
                    "}"
        return """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Input $seq"}$annotation]}}"""
    }

    private fun transcript(vararg rows: HistoryEvent): HistoryTranscript =
        projectEvents(rows.toList())
}

private const val ArtifactId = "12345678-1234-4234-8234-123456789abc"
