package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.WORKFLOW_RELEASE
import ai.okou.android.WORKFLOW_SHARED
import ai.okou.android.historyEventWire
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val IdField = "\"workflowId\":\"$WORKFLOW_RELEASE\","
private const val Snapshot =
    """{"version":1,${IdField}"name":"daily-digest","displayName":"Morning digest","recap":{"icon":"mail","steps":[{"title":" Fetch changes ","description":"Read the latest release notes","connectors":["github","github"]},{"title":"Notify","connectors":["gmail"]}],"outputs":[" Email ","Email"],"mermaid":"flowchart LR; A-->B"}}"""

private fun fence(body: String) = "```workflow-recap\n$body\n```"

internal fun recapEvent(seq: Long, content: String = fence(Snapshot), run: String? = HISTORY_RUN) =
    HistoryEvent.decode(
        historyEventWire(
            "save-$seq",
            seq,
            run = run,
            payload = """{"content":${JsonPrimitive(content)}}""",
        ),
    )

internal fun recapHistory(vararg rows: HistoryEvent) =
    projectHistory(
        HistoryCheckpoint(
            CHAT_PERSONAL,
            rows.toList(),
            HistoryCursor(rows.last().id, rows.last().seqId),
        ),
    )

class HistoryWorkflowRecapTest {
    private fun decodedRecap(content: String) = recapEvent(1, content).workflowRecap

    @Test
    fun onlyClosedStandaloneV1SnapshotsWithValidNestedFieldsArePromoted() {
        val message = fence(Snapshot)
        val invalid =
            listOf(
                "```workflow-recap\n```",
                fence("{"),
                "example\n$message",
                message.dropLast(1),
                "$message\nmore",
                message.padEnd(24001),
                message.replace("\"version\":1", "\"version\":\"1\""),
                message.replace("\"version\":1", "\"version\":01"),
                message.replace("Notify", "Notify\nreader"),
                message.replace("Notify", "Notify\treader"),
                message.replace("\"displayName\":\"Morning digest\",", ""),
                message.replace(WORKFLOW_RELEASE, "not-a-uuid"),
                message.replace(IdField, "\"workflowId\":null,"),
                message.replace("github", "Bad Slug"),
                message.replace("\"mail\"", "null"),
                message.replace("\"mail\"", "123"),
                message.replace("\"github\",\"github\"", List(9) { "\"github\"" }.joinToString()),
                message.replace("\"title\":\"Notify\"", "\"title\":null"),
                message.replace("\"Notify\"", "\"Notify\",\"description\":null"),
                message.replace("Read the latest release notes", "a".repeat(361)),
                message.replace("\"title\":", "\"extra\":true,\"title\":"),
                message.replace(" Fetch changes ", "  "),
                message.replace("flowchart LR", "flowchart XX"),
                message.replace("A-->B", "A```B"),
                message.replace("A-->B", "图".repeat(5500)),
            )
        for (text in invalid) {
            val block = recapHistory(recapEvent(1, text)).messages.single().blocks.single()
            assertEquals(text.take(120), HistoryBlockKind.Text, block.kind)
            assertEquals(text, block.text)
        }
        assertNotNull(decodedRecap(message.padEnd(24000)))
        val escaped =
            message.replace("\"version\":1", "\"version\":1.0").replace("Notify", "Notify\\nreader")
        assertEquals("Notify\nreader", decodedRecap(escaped)?.steps?.last()?.title)
        val anonymous =
            decodedRecap(
                fence(Snapshot.replace(IdField, "").replace("\"Morning digest\"", "null")),
            )
        assertEquals("daily-digest", anonymous?.title)
        assertNull(anonymous?.subtitle)
        assertNull(anonymous?.workflowId)
    }

    @Test
    fun savedTextLimitsCountUnicodeCodePointsWhileTheFenceCountsUtf16Units() {
        for ((field, limit) in
            listOf(
                "daily-digest" to 64,
                "Morning digest" to 256,
                "Fetch changes" to 120,
                "Read the latest release notes" to 360,
                "Email" to 120,
            )) {
            val text = "a".repeat(limit - 1) + "🌱"
            val message = fence(Snapshot.replace(field, text))
            assertNotNull(field, decodedRecap(message.padEnd(24000)))
            assertNull(field, decodedRecap(message.padEnd(24001)))
            assertNull(field, decodedRecap(fence(Snapshot.replace(field, text + "a"))))
        }
    }

    @Test
    fun userExamplesAndRunCompletionProseStayOrdinaryText() {
        val content = JsonPrimitive(fence(Snapshot))
        val user =
            HistoryEvent.decode(
                historyEventWire(
                    "input",
                    1,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":$content}]}}""",
                ),
            )
        val completion =
            HistoryEvent.decode(
                historyEventWire(
                    "end",
                    2,
                    type = "run.completed",
                    payload = """{"content":$content}""",
                ),
            )
        val messages = recapHistory(user, completion).messages
        assertEquals(listOf(HistoryRole.User, HistoryRole.Assistant), messages.map { it.role })
        assertTrue(messages.all { it.blocks.single().kind == HistoryBlockKind.Text })
    }

    @Test
    fun latestSaveWinsAcrossSteeringButNotAcrossWorkflowsRunsOrMissingIds() {
        val steer =
            HistoryEvent.decode(
                historyEventWire(
                    "steer",
                    3,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Change the format"}]}}""",
                ),
            )
        val anonymous = fence(Snapshot.replace(IdField, ""))
        val history =
            recapHistory(
                recapEvent(1, run = "earlier"),
                recapEvent(2),
                steer,
                recapEvent(4, fence(Snapshot.replace(WORKFLOW_RELEASE, WORKFLOW_SHARED))),
                recapEvent(5),
                recapEvent(6, anonymous),
                recapEvent(7, anonymous),
                recapEvent(8, "Additional details"),
                recapEvent(9, "Done"),
                HistoryEvent.decode(
                    historyEventWire("end", 10, type = "run.completed", payload = "null"),
                ),
                HistoryEvent.decode(
                    historyEventWire(
                        "prior-end",
                        11,
                        type = "run.completed",
                        run = "earlier",
                        payload = "null",
                    ),
                ),
            )
        assertTrue("save-2" in history.persistedIds)
        assertFalse(history.messages.any { it.id == "save-2" })
        val visible = listOf("save-1", "steer", "save-4", "save-5", "save-6", "save-7", "save-9")
        val turns = conversationTurns(history.messages, emptySet()).messages
        assertEquals(listOf("save-1", "steer", "save-9"), turns.map { it.message.id })
        assertEquals("save-4", turns.last().key)
        assertEquals(listOf("save-8"), turns.last().work.map { it.id })
        assertEquals(visible.drop(2), turns.last().results.map { it.id })
        for (id in visible) assertTrue(turns.any { it.includes(id) })
        assertEquals("save-9", turns.last().turnActions?.reply?.message?.id)
        val picker = conversationShareRows(history)
        assertEquals(visible, picker.map { it.message.id })
        assertEquals(visible.size, picker.map { it.key }.distinct().size)
        assertEquals(
            visible.drop(1),
            conversationShareRows(history, "save-9").map { it.message.id },
        )
    }

    @Test
    fun aSupersededSaveAnchorsTheReplyWithoutRemainingAVisibleMessage() {
        val first = recapEvent(1)
        val revised = recapEvent(2)
        val text = recapEvent(3, "Preparing")
        val latest = recapEvent(4)
        val done =
            HistoryEvent.decode(
                historyEventWire("end", 5, type = "run.completed", payload = "null"),
            )
        val history = recapHistory(first, revised, text, latest, done)
        val row = conversationTurns(history.messages, emptySet()).messages.single()
        assertEquals(first.id, row.key)
        assertFalse(row.includes(first.id))
        assertFalse(row.includes(revised.id))
        assertEquals(listOf(text.id), row.work.map { it.id })
        assertEquals(listOf(latest.id), row.results.map { it.id })
        assertEquals(listOf(latest.id), conversationShareRows(history).map { it.message.id })
    }

    @Test
    fun copyReplyIncludesTheSavedCardAndConfirmationButNotWorkHistory() = runTest {
        val history =
            recapHistory(
                recapEvent(1, "Preparing"),
                recapEvent(2),
                recapEvent(3, "Saved as a **private** workflow"),
            )
        val row = conversationTurns(history.messages, emptySet()).messages.last()
        val actions =
            resolveTurnActions(
                row,
                history,
                emptyMap(),
                emptyMap(),
                debugRunLinksEnabled = false,
                shareSelectionActive = false,
                canShareReply = true,
                canForkReply = true,
            )
        val copy = checkNotNull(actions?.activeCopyReply).copyText("Image", null, null)
        assertEquals(
            history.messages[1].blocks.single().text + "\n\nSaved as a private workflow",
            copy,
        )
    }

    @Test
    fun earlierCardStaysOutOfShareSelectionWhileTheRunIsReplying() {
        val history = recapHistory(recapEvent(1), recapEvent(2, "Working"))
        assertTrue(conversationShareRows(history).isEmpty())
    }

    @Test
    fun findAndCopyUseSavedLabelsWithoutIdsDiagramOrSupersededContent() = runTest {
        val rows =
            listOf(recapEvent(1, fence(Snapshot.replace("Notify", "Obsolete"))), recapEvent(2))
        val transcript = recapHistory(*rows.toTypedArray())
        val message = transcript.messages.single()
        val copy = listOf(message).copyText("Image", null, null)
        assertEquals(
            "Morning digest\ndaily-digest\nGitHub, Gmail\n1. Fetch changes (GitHub)\nRead the latest release notes\n2. Notify (Gmail)\n✓ Email",
            copy,
        )
        suspend fun find(query: String) =
            conversationFindResults(transcript.messages, rows, false, emptyMap(), query)
        assertEquals(message.id, find("Fetch changes").single().id)
        for (query in listOf("Obsolete", WORKFLOW_RELEASE, "mermaid", "flowchart")) {
            assertTrue(find(query).isEmpty())
        }
    }
}
