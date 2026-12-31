package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.HistoryEvent as Event
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class StructuredUserMessageTest {
    private val suggestionId = "a1111111-1111-4111-8111-111111111111"
    private val artifactId = "12345678-1234-4234-8234-123456789abc"
    private val projectId = "22222222-2222-4222-8222-222222222222"

    private fun txt(t: String) = """{"type":"text","text":${JsonPrimitive(t)}}"""

    private fun proj(title: String) =
        """{"type":"project","projectId":"$projectId","nameSnapshot":${JsonPrimitive(title)}}"""

    private fun filePart(
        id: String = "f1",
        name: String = "brief.pdf",
        mime: String = "application/pdf",
    ) =
        """{"type":"file","fileId":"$id","filenameSnapshot":${JsonPrimitive(name)},"contentType":"$mime"}"""

    private fun fb(quote: String = "Quote", note: String = "", src: String? = null) =
        """{"type":"feedback","quote":${JsonPrimitive(quote)}${if (src != null) ""","source":$src""" else ""},"note":[$note]}"""

    private fun partsMsg(vararg parts: String, type: String = "input.prompt") =
        message(eventParts(*parts, type = type))

    @Test
    fun redactionWithoutACopyLeavesOnlyTheFilename() {
        val marks =
            """{"marks":[{"id":"cover","shape":"redact","rect":{"x":0.1,"y":0.2,"width":0.6,"height":0.3}}]}"""
        val file =
            """{"type":"file","fileId":"original","filenameSnapshot":"plan.jpg","contentType":"image/jpeg","annotations":$marks}"""
        val document = """{"version":1,"parts":[$file]}"""
        val projected = projectUserMessageBlocks(Json.parseToJsonElement(document))
        val input = event(document)
        val historyCheckpoint =
            HistoryCheckpoint(
                CHAT_PERSONAL,
                listOf(input),
                HistoryCursor(input.id, input.seqId),
            )
        val history = projectHistory(historyCheckpoint)
        for (blocks in listOf(projected, history.messages.single().blocks)) {
            val block = blocks.single()
            assertEquals("plan.jpg", block.title)
            assertNull(block.attachment)
            assertEquals("", block.text)
        }
        assertTrue(conversationShareRows(history).isEmpty())
    }

    @Test
    fun automationWithFeedbackDoesNotSubstituteBriefOrForceSingleLine() {
        val automation =
            """{"type":"automation","workflowName":"Review","automationBrief":"Fallback brief"}"""
        val projected =
            partsMsg(automation, fb("Quoted trigger", txt("Check this")), type = "input.automation")
        assertEquals(listOf(HistoryBlockKind.Feedback), projected.blocks.map { it.kind })
        assertFalse(checkNotNull(projected.trigger).singleLine)
    }

    @Test
    fun findAndQueueCoverSuggestionSummariesFeedbackNotesAndInlineReferences() = runTest {
        val suggestionEvent =
            eventParts(
                suggestionContextPart(
                    title = "Fix save permission",
                    rationale = "Avoid restoring denied access.",
                ),
                fb(
                    "Verbose internal stack trace",
                    """${txt("Apply ")},{"type":"artifact","artifactId":"$artifactId","titleSnapshot":"Design Spec"}""",
                ),
                seq = 1,
            )
        val inlineEvent =
            eventParts(
                txt("Compare "),
                proj("Android Core"),
                txt(" rollout on "),
                """{"type":"remote_device","deviceId":"$projectId","nameSnapshot":"Mac","chromeProfiles":[{"profileId":"$artifactId","name":"Office"}]}""",
                id = "77777777-7777-4777-8777-777777777777",
                seq = 2,
            )
        val legacyRefOnly =
            eventParts(
                """{"type":"annotation"}""",
                id = "88888888-8888-4888-8888-888888888888",
                seq = 3,
            )
        val rows = listOf(suggestionEvent, inlineEvent, legacyRefOnly)
        val transcript = projectEvents(rows)
        val expectedText = "Fix save permission\nAvoid restoring denied access.\nApply Design Spec"
        assertEquals(expectedText, transcript.messages[0].blocks.userSummaryText())
        val actual = transcript.messages[1].blocks.userSummaryText()
        assertEquals("Compare Android Core rollout on Mac · Office", actual)

        val search = ConversationFindRows(transcript.messages, rows)
        suspend fun find(query: String) = search.results(false, emptyMap(), query)
        val browse = find("")
        val expectedList = listOf(legacyRefOnly.id, inlineEvent.id, suggestionEvent.id)
        assertEquals(expectedList, browse.map { it.id })
        assertEquals("", browse[0].text)
        assertFalse(browse[0].attachmentOnly)
        assertEquals("Compare Android Core rollout on Mac · Office", browse[1].text)
        assertEquals(inlineEvent.id, find("Office").single().id)
        assertTrue(find(projectId).isEmpty())
        val expected = "Fix save permission Avoid restoring denied access. Apply Design Spec"
        assertEquals(expected, browse[2].text)

        val noteHit = find("Design Spec").single()
        assertEquals(suggestionEvent.id, noteHit.id)
        assertEquals("Design Spec", noteHit.text.substring(noteHit.match, noteHit.matchEnd))
        assertEquals(suggestionEvent.id, find("Fix save permission").single().id)
        assertTrue(find("Verbose internal stack trace").isEmpty())
        val inlineHit = find("Android Core").single()
        assertEquals(inlineEvent.id, inlineHit.id)
        assertEquals("Android Core", inlineHit.text.substring(inlineHit.match, inlineHit.matchEnd))
    }

    @Test
    fun findReachesFilesAfterInlineMentionsAcrossRepeatedMisses() = runTest {
        val mixed = eventParts(proj("Android Core"), filePart(id = "private-file-id"))
        val legacy =
            eventParts(
                """{"type":"attachment"}""",
                """{"type":"image"}""",
                id = HISTORY_LAST_EVENT,
                seq = 2,
            )
        val rows = listOf(mixed, legacy)
        val search = ConversationFindRows(projectEvents(rows).messages, rows)
        ConversationFindTextCache().use { cache ->
            suspend fun find(query: String) = search.results(false, emptyMap(), query, cache)
            assertTrue(find("").single { it.id == legacy.id }.attachmentOnly)
            assertTrue(find(projectId).isEmpty())
            assertTrue(find("private-file-id").isEmpty())
            val hit = find("brief").single()
            assertEquals(mixed.id, hit.id)
            assertEquals("brief.pdf", hit.text)
            assertNull(hit.passage)
            assertEquals(0, find("Android Core").single().passage?.bodyIndex)
        }
    }

    @Test
    fun interveningAttachmentsDoNotSplitInlineSummaryOrFindPassages() = runTest {
        val mixed =
            eventParts(
                txt("See "),
                filePart("f-1", "diagram.png", "image/png"),
                """{"type":"artifact","artifactId":"$artifactId","titleSnapshot":"Architecture"}""",
            )
        val projected = message(mixed)
        assertEquals("See Architecture\ndiagram.png", projected.blocks.userSummaryText())
        val search = ConversationFindRows(listOf(projected), listOf(mixed))
        val hit = search.results(false, emptyMap(), "See Architecture").single()
        assertEquals(mixed.id, hit.id)
        assertEquals("See Architecture", hit.text)

        val attachment = search.results(false, emptyMap(), "diagram").single()
        assertEquals(mixed.id, attachment.id)
        assertEquals("diagram.png", attachment.text)
        assertNull(attachment.passage)
    }

    private fun suggestionContextPart(
        suggestionId: String = this.suggestionId,
        optionId: String = "custom",
        title: String = "Card title",
        rationale: String = "Card rationale",
        attachmentIds: String = "[]",
        extraField: Boolean = false,
    ): String {
        val extra = if (extraField) ""","extra":true""" else ""
        val payload =
            """{"suggestionId":"$suggestionId","draftId":"${this.suggestionId}","optionId":"$optionId","titleSnapshot":${JsonPrimitive(title)},"rationaleSnapshot":${JsonPrimitive(rationale)},"contextVersion":"digest-1","attachmentIds":$attachmentIds$extra}"""
        return """{"type":"additional_info","text":${JsonPrimitive("Okou suggestion context v1:\n$payload")}}"""
    }

    private fun eventParts(
        vararg parts: String,
        id: String = HISTORY_RUN,
        seq: Long = 1,
        type: String = "input.prompt",
    ) = event("""{"version":1,"parts":[${parts.joinToString(",")}]}""", id, seq, type)

    private fun event(
        userMessageJson: String,
        id: String = HISTORY_RUN,
        seq: Long = 1,
        type: String = "input.prompt",
    ) =
        testHistoryEvent(
            id,
            seq,
            type = type,
            payload = """{"userMessage":$userMessageJson}""",
        )

    private fun message(event: Event) = projectEvents(event).messages.single()
}
