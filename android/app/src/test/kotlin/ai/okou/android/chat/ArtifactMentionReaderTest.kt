package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.historyEventWire
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArtifactMentionReaderTest {
    @Test
    fun artifactTitleRemainsVerbatimBetweenExistingMessageParts() {
        val title = "  **Report** [final](https://example.test/report)\n第二版  "
        val artifact = artifactPart(title)
        val event =
            event(
                """{"type":"text","text":"Review "}""",
                artifact,
                """{"type":"chat_thread","threadId":"$CHAT_PERSONAL","titleSnapshot":"Prior chat"}""",
                """{"type":"template","titleSnapshot":"Template"}""",
                """{"type":"project","nameSnapshot":"Project"}""",
            )
        val message = message(event)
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
            val message = message(event(artifactPart(" ", id)))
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
            val event = event(part)
            val block = message(event).blocks.single()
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
        val event = event(feedback)
        val message = message(event)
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
        val event = event(future, feedback)
        val blocks = message(event).blocks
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

    private fun artifactPart(title: String, id: String = ArtifactId) =
        """{"type":"artifact","artifactId":"$id","titleSnapshot":${JsonPrimitive(title)}}"""

    private fun event(vararg parts: String): HistoryEvent =
        HistoryEvent.decode(
            historyEventWire(
                HISTORY_RUN,
                1,
                type = "input.prompt",
                payload = """{"userMessage":{"version":1,"parts":[${parts.joinToString(",")}]}}""",
            ),
        )

    private fun message(event: HistoryEvent) =
        projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(event),
                    HistoryCursor(event.id, event.seqId),
                ),
            )
            .messages
            .single()
}

private const val ArtifactId = "12345678-1234-4234-8234-123456789abc"
