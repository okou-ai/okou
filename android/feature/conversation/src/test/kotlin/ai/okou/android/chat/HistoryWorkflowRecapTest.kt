package ai.okou.android.chat

import ai.okou.android.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

private const val IdField = "\"workflowId\":\"$WORKFLOW_RELEASE\","
private const val Snapshot =
    """{"version":1,${IdField}"name":"daily-digest","displayName":"Morning digest","recap":{"icon":"mail","steps":[{"title":" Fetch changes ","description":"Read the latest release notes","connectors":["github","github"]},{"title":"Notify","connectors":["gmail"]}],"outputs":[" Email ","Email"],"mermaid":"flowchart LR; A-->B"}}"""

private fun fence(body: String) = "```workflow-recap\n$body\n```"

class HistoryWorkflowRecapTest {
    private fun decodedRecap(content: String) = recapEvent(1, content).workflowRecap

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
    fun copyReplyIncludesTheSavedCardAndConfirmationButNotWorkHistory() = runTest {
        val history =
            projectEvents(
                recapEvent(1, "Preparing"),
                recapEvent(2),
                recapEvent(3, "Saved as a **private** workflow"),
            )
        val actions =
            resolveTurnActions(
                conversationTurns(history.messages, emptySet()).messages.last(),
                history,
                emptyMap(),
                emptyMap(),
                debugRunLinksEnabled = false,
                shareSelectionActive = false,
                canShareReply = true,
                canForkReply = true,
            )
        val copy = checkNotNull(actions?.activeCopyReply).copyText("Image", null, null)
        val expected = history.messages[1].blocks.single().text + "\n\nSaved as a private workflow"
        assertEquals(expected, copy)
    }

    @Test
    fun earlierCardStaysOutOfShareSelectionWhileTheRunIsReplying() {
        val history = projectEvents(recapEvent(1), recapEvent(2, "Working"))
        assertTrue(conversationShareRows(history).isEmpty())
    }

    @Test
    fun findAndCopyUseSavedLabelsWithoutIdsDiagramOrSupersededContent() = runTest {
        val rows =
            listOf(recapEvent(1, fence(Snapshot.replace("Notify", "Obsolete"))), recapEvent(2))
        val transcript = projectEvents(*rows.toTypedArray())
        val message = transcript.messages.single()
        val copy = listOf(message).copyText("Image", null, null)
        val expected =
            "Morning digest\ndaily-digest\nGitHub, Gmail\n1. Fetch changes (GitHub)\nRead the latest release notes\n2. Notify (Gmail)\n✓ Email"
        assertEquals(expected, copy)
        val search = ConversationFindRows(transcript.messages, rows)
        suspend fun find(query: String) = search.results(false, emptyMap(), query)
        assertEquals(message.id, find("Fetch changes").single().id)
        for (query in listOf("Obsolete", WORKFLOW_RELEASE, "mermaid", "flowchart")) {
            assertTrue(find(query).isEmpty())
        }
    }
}
