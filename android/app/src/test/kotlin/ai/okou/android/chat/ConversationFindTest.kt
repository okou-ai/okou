package ai.okou.android.chat

import ai.okou.android.historyEventWire
import androidx.compose.runtime.snapshots.Snapshot
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConversationFindTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun overflowIsReusedUntilImageNamesChangeAndLeavesNoFile() {
        val folder = files.newFolder()
        val before = FindText("😀".repeat(40_000), listOf(FindPassage(2, 0, 2, 1, "2/4")))
        val after = FindText("replacement", emptyList())
        ConversationFindTextCache(folder).use { cache ->
            assertEquals(before, cache.text("reply") { before })
            assertEquals(before, cache.text("reply") { error("Overflow text was parsed again") })
            cache.forRenderInputs(mapOf("source" to "new name"), null)
            assertEquals(after, cache.text("reply") { after })
        }
        assertTrue(folder.list().orEmpty().isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun changingTimeFormatReindexesTheCurrentFindQuery() = runTest {
        val event = HistoryEvent.decode(historyEventWire(seq = 1))
        val reply =
            HistoryMessage(
                event.id,
                event.runId,
                HistoryRole.Assistant,
                listOf(
                    HistoryBlock(
                        HistoryBlockKind.Text,
                        "At <time datetime=\"2026-02-02T18:30:00Z\">fallback</time>.",
                    ),
                ),
            )
        val transcript =
            projectHistory(
                    HistoryCheckpoint(
                        event.threadId,
                        listOf(event),
                        HistoryCursor(event.id, event.seqId),
                    ),
                )
                .copy(messages = listOf(reply))
        val visit = ConversationFindVisit(transcript, listOf(event), false, false)
        val timeFormats = MutableStateFlow(MarkdownTimeFormat(Locale.US, "UTC", "HH:mm"))
        val dispatcher = StandardTestDispatcher(testScheduler)
        visit.commitQuery("18:30")
        backgroundScope.launch(dispatcher) {
            visit.search(dispatcher = dispatcher, timeFormats = timeFormats)
        }
        runCurrent()
        assertEquals(event.id, visit.results?.single()?.id)

        timeFormats.value = MarkdownTimeFormat(Locale.US, "America/Los_Angeles", "HH:mm")
        runCurrent()
        assertEquals(emptyList<FindResult>(), visit.results)
        Snapshot.withMutableSnapshot { visit.commitQuery("10:30") }
        runCurrent()
        assertEquals("At 10:30.", visit.results?.single()?.text)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun returningToTheSameQueryInOneSnapshotRestoresResults() = runTest {
        val event = HistoryEvent.decode(historyEventWire())
        val rows = listOf(event)
        val transcript =
            projectHistory(
                HistoryCheckpoint(event.threadId, rows, HistoryCursor(event.id, event.seqId)),
            )
        val visit = ConversationFindVisit(transcript, rows, false, false)
        visit.commitQuery("Native history")
        val dispatcher = StandardTestDispatcher(testScheduler)
        backgroundScope.launch(dispatcher) { visit.search(dispatcher = dispatcher) }
        runCurrent()
        assertEquals(event.id, visit.results?.single()?.id)

        Snapshot.withMutableSnapshot {
            visit.commitQuery("missing")
            visit.commitQuery("Native history")
        }
        assertNull(visit.results)
        runCurrent()

        assertEquals(event.id, visit.results?.single()?.id)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun openFindVisitUpdatesWhenABatchChangesBetweenACardAndALink() = runTest {
        val row = HistoryEvent.decode(historyEventWire())
        val body =
            """
            /mail/drafts/$firstMailId

            /mail/drafts/batch?batch=$mailBatchId

            Read the [inline draft](/mail/drafts/$firstMailId).
        """
                .trimIndent()
        val message =
            HistoryMessage(
                row.id,
                row.runId,
                HistoryRole.Assistant,
                listOf(HistoryBlock(HistoryBlockKind.Text, body)),
            )
        val transcript =
            projectHistory(
                HistoryCheckpoint(row.threadId, listOf(row), HistoryCursor(row.id, row.seqId)),
            )
        val visit =
            ConversationFindVisit(
                transcript.copy(messages = listOf(message)),
                listOf(row),
                artifactCards = false,
                restoreActionsFocus = false,
            )
        val linkPresentation = MutableStateFlow(MailLinkPresentation(batchEnabled = null))
        val dispatcher = StandardTestDispatcher(testScheduler)
        visit.commitQuery("mail/drafts")
        backgroundScope.launch(dispatcher) {
            visit.search(dispatcher = dispatcher, mailLinks = linkPresentation)
        }
        runCurrent()
        assertEquals(emptyList<FindResult>(), visit.results)

        linkPresentation.value = MailLinkPresentation(batchEnabled = false)
        runCurrent()
        assertEquals(1, visit.results?.single()?.passage?.index)
        assertTrue(checkNotNull(visit.results?.single()?.text).contains(mailBatchId))

        linkPresentation.value = MailLinkPresentation(batchEnabled = true)
        runCurrent()
        assertEquals(emptyList<FindResult>(), visit.results)

        linkPresentation.value = MailLinkPresentation(true, setOf(mailBatchId))
        runCurrent()
        assertEquals(1, visit.results?.single()?.passage?.index)

        Snapshot.withMutableSnapshot { visit.commitQuery("inline draft") }
        runCurrent()
        assertEquals(2, visit.results?.single()?.passage?.index)
    }

    @Test
    fun matchesUseTheirOwnEventTimeAndKeepUndatedMessages() = runTest {
        val replyTime = "2026-11-14T00:01:00Z"
        val reply = HistoryEvent.decode(historyEventWire(seq = 2, createdAt = replyTime))
        val request =
            HistoryEvent.decode(
                historyEventWire(
                    id = "77777777-7777-4777-8777-777777777771",
                    seq = 3,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Native history"}]}}""",
                    createdAt = "2026-11-13T23:59:00Z",
                ),
            )
        val undated =
            HistoryEvent.decode(
                historyEventWire(
                    id = "77777777-7777-4777-8777-777777777772",
                    seq = 4,
                    createdAt = "invalid",
                ),
            )
        val rows = listOf(reply, request, undated)
        val transcript =
            projectHistory(
                HistoryCheckpoint(reply.threadId, rows, HistoryCursor(undated.id, undated.seqId)),
            )
        val results =
            conversationFindResults(transcript.messages, rows, false, emptyMap(), "Native history")

        assertEquals(listOf(reply.id, request.id, undated.id), results.map { it.id })
        assertEquals(Instant.parse(replyTime).toEpochMilli(), results.first().occurredAtMillis)
        assertNull(results.last().occurredAtMillis)
    }

    @Test
    fun largeMatchesRetainOnlyExcerptsAndPreserveMarkdownTargets() = runTest {
        val older = HistoryEvent.decode(historyEventWire(seq = 1))
        val newer =
            HistoryEvent.decode(
                historyEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 2),
            )
        val reply = "intro\n\n" + "filler ".repeat(22_000) + "**chosen phrase**"
        val messages =
            listOf(
                HistoryMessage(
                    older.id,
                    older.runId,
                    HistoryRole.User,
                    listOf(HistoryBlock(HistoryBlockKind.Text, reply)),
                ),
                HistoryMessage(
                    newer.id,
                    newer.runId,
                    HistoryRole.Assistant,
                    listOf(HistoryBlock(HistoryBlockKind.Text, reply)),
                ),
            )
        val rows = listOf(older, newer)
        val results =
            conversationFindResults(
                messages,
                rows,
                false,
                emptyMap(),
                "chosen phrase",
            )

        assertEquals(listOf(newer.id, older.id), results.map { it.id })
        val replyHit = results.first()
        assertEquals(1, replyHit.passage?.index)
        assertEquals("chosen phrase", replyHit.text.substring(replyHit.match, replyHit.matchEnd))
        assertTrue(replyHit.text.length < 200)
        assertFalse(replyHit.text.contains("**"))
        val longQuery = "filler ".repeat(300).trim()
        val longMatch =
            conversationFindResults(messages, rows, false, emptyMap(), longQuery).first()
        assertTrue(longMatch.text.length <= 538)
        assertEquals(512, longMatch.matchEnd - longMatch.match)
        val prompt = conversationFindResults(messages, rows, false, emptyMap(), "").single()
        assertEquals(older.id, prompt.id)
        assertTrue(prompt.text.length <= 513)
    }

    @Test
    fun unavailableActionUrlsAreExcludedFromFindExcerptsWhileKeepingVisibleLabelsAndBlockIndices() =
        runTest {
            val row = HistoryEvent.decode(historyEventWire(seq = 1))
            val retired = "/connectors/accounts/11111111-1111-4111-8111-111111111111/select"
            val reply =
                "Check [Approve GitHub]($retired) now.\n\n$retired\n\n(https://a.okou.io/j0cekeay38.png)\n\nFinal visible paragraph."
            val messages =
                listOf(
                    HistoryMessage(
                        row.id,
                        row.runId,
                        HistoryRole.Assistant,
                        listOf(HistoryBlock(HistoryBlockKind.Text, reply)),
                    ),
                )
            val context =
                ConversationActionContext(
                    threadId = row.threadId,
                    orgId = "org_1",
                    userId = "user_1",
                )
            val rawUrlHits =
                conversationFindResults(
                    messages,
                    listOf(row),
                    artifactCards = true,
                    imageNames = emptyMap(),
                    keyword = "connectors/accounts",
                    actionContext = context,
                )
            assertTrue(rawUrlHits.isEmpty())

            val labelHit =
                conversationFindResults(
                        messages,
                        listOf(row),
                        artifactCards = true,
                        imageNames = emptyMap(),
                        keyword = "Approve GitHub",
                        actionContext = context,
                    )
                    .single()
            assertEquals(0, labelHit.passage?.index)

            val wrappedCardParenHits =
                conversationFindResults(
                    messages,
                    listOf(row),
                    artifactCards = true,
                    imageNames = emptyMap(),
                    keyword = "(j0cekeay38.png)",
                    actionContext = context,
                )
            assertTrue(wrappedCardParenHits.isEmpty())

            val wrappedCardTitleHit =
                conversationFindResults(
                        messages,
                        listOf(row),
                        artifactCards = true,
                        imageNames = emptyMap(),
                        keyword = "j0cekeay38.png",
                        actionContext = context,
                    )
                    .single()
            assertEquals(2, wrappedCardTitleHit.passage?.index)

            val tailHit =
                conversationFindResults(
                        messages,
                        listOf(row),
                        artifactCards = true,
                        imageNames = emptyMap(),
                        keyword = "Final visible",
                        actionContext = context,
                    )
                    .single()
            assertEquals(3, tailHit.passage?.index)

            val streamingTail =
                listOf(
                    HistoryMessage(
                        row.id,
                        row.runId,
                        HistoryRole.Assistant,
                        listOf(HistoryBlock(HistoryBlockKind.Text, "Pending $retired")),
                        streaming = true,
                    ),
                )
            val streamingUrlHit =
                conversationFindResults(
                    streamingTail,
                    listOf(row),
                    artifactCards = true,
                    imageNames = emptyMap(),
                    keyword = "connectors/accounts",
                    actionContext = context,
                )
            assertEquals(1, streamingUrlHit.size)
        }
}
