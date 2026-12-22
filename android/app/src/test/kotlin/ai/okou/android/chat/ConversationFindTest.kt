package ai.okou.android.chat

import ai.okou.android.historyEventWire
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.input.InputMode
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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

    private fun textMessage(
        event: HistoryEvent,
        text: String,
        role: HistoryRole = HistoryRole.Assistant,
        streaming: Boolean = false,
    ) =
        HistoryMessage(
            event.id,
            event.runId,
            role,
            listOf(HistoryBlock(HistoryBlockKind.Text, text)),
            streaming = streaming,
        )

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.startVisit(
        event: HistoryEvent,
        query: String,
        replyText: String? = null,
        timeFormats: MutableStateFlow<MarkdownTimeFormat>? = null,
    ): ConversationFindVisit {
        val rows = listOf(event)
        val base =
            projectHistory(
                HistoryCheckpoint(event.threadId, rows, HistoryCursor(event.id, event.seqId)),
            )
        val transcript =
            if (replyText == null) base
            else base.copy(messages = listOf(textMessage(event, replyText)))
        val visit =
            ConversationFindVisit(
                transcript,
                rows,
                artifactCards = false,
                restoreActionsFocus = false,
            )
        val dispatcher = StandardTestDispatcher(testScheduler)
        visit.commitQuery(query)
        backgroundScope.launch(dispatcher) {
            if (timeFormats != null)
                visit.search(dispatcher = dispatcher, timeFormats = timeFormats)
            else visit.search(dispatcher = dispatcher)
        }
        runCurrent()
        return visit
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.commitAndRun(visit: ConversationFindVisit, query: String) {
        Snapshot.withMutableSnapshot { visit.commitQuery(query) }
        runCurrent()
    }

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
        val timeFormats = MutableStateFlow(MarkdownTimeFormat(Locale.US, "UTC", "HH:mm"))
        val visit =
            startVisit(
                event,
                query = "18:30",
                replyText = "At <time datetime=\"2026-02-02T18:30:00Z\">fallback</time>.",
                timeFormats = timeFormats,
            )
        assertEquals(event.id, visit.results?.single()?.id)

        timeFormats.value = MarkdownTimeFormat(Locale.US, "America/Los_Angeles", "HH:mm")
        runCurrent()
        assertEquals(emptyList<FindResult>(), visit.results)
        commitAndRun(visit, "10:30")
        assertEquals("At 10:30.", visit.results?.single()?.text)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun returningToTheSameQueryInOneSnapshotRestoresResults() = runTest {
        val event = HistoryEvent.decode(historyEventWire())
        val visit = startVisit(event, query = "Native history")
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
    fun standaloneMailActionUrlsAreOmittedFromFindWhileInlineLinksKeepBlockIndices() = runTest {
        val row = HistoryEvent.decode(historyEventWire())
        val body =
            """
            /mail/drafts/$firstMailId

            /mail/drafts/batch?batch=$mailBatchId

            Read the [inline draft](/mail/drafts/$firstMailId) and [inline batch](/mail/drafts/batch?batch=$mailBatchId).
        """
                .trimIndent()
        val visit = startVisit(row, query = "mail/drafts", replyText = body)
        assertEquals(emptyList<FindResult>(), visit.results)

        commitAndRun(visit, "inline draft")
        assertEquals(2, visit.results?.single()?.passage?.index)

        commitAndRun(visit, "inline batch")
        assertEquals(2, visit.results?.single()?.passage?.index)
    }

    @Test
    fun copyAndFindReadThePreviewAndKeepOrdinaryHtmlAsCode() = runTest {
        val preview = HistoryEvent.decode(historyEventWire(seq = 1))
        val code =
            HistoryEvent.decode(
                historyEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 2),
            )
        val html =
            """
            <style>.report-accent { color: blue } .old { display: none }</style>
            <p class="report-accent">Sales &amp; <b>Tax</b></p>
            <span class="old">Archived</span>
            <div style="color: red; display: none !important">Draft</div>
            <span hidden>Internal</span><script>notify()</script><button>Submit</button>
            """
                .trimIndent()
        val reply = textMessage(preview, "Before\n```html-preview\n$html\n```\nAfter")
        val example = textMessage(code, "```html\n$html\n```")
        val messages = listOf(reply, example)
        assertEquals(
            "Before\n\nSales & Tax\n\nAfter\n\n$html",
            messages.copyText("Image", null, null, htmlPreviewEnabled = true),
        )
        suspend fun find(keyword: String) =
            conversationFindResults(
                messages,
                listOf(preview, code),
                false,
                emptyMap(),
                keyword,
                actionContext =
                    ConversationActionContext(preview.threadId, htmlPreviewEnabled = true),
            )
        val hit = find("Sales & Tax").single()
        assertEquals(preview.id, hit.id)
        assertEquals("Sales & Tax", hit.text)
        assertEquals(1, hit.passage?.index)
        assertEquals(listOf(code.id), find("report-accent").map { it.id })
        assertEquals(listOf(code.id), find("Archived").map { it.id })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun restoredFindRechecksTheSameQueryWhenHtmlPreviewIsDisabled() = runTest {
        val row = HistoryEvent.decode(historyEventWire())
        val html = "<p class=\"report-accent\">Sales</p>"
        val message = textMessage(row, "```html-preview\n$html\n```")
        val rows = listOf(row)
        val transcript =
            projectHistory(HistoryCheckpoint(row.threadId, rows, HistoryCursor(row.id, row.seqId)))
                .copy(messages = listOf(message))
        val visit =
            ConversationFindVisit(
                null,
                emptyList(),
                false,
                false,
                threadId = row.threadId,
                awaitingSnapshot = true,
                initialQuery = "report-accent",
            )
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first =
            backgroundScope.launch(dispatcher) {
                visit.search(dispatcher = dispatcher, htmlPreviewEnabled = true)
            }
        runCurrent()
        Snapshot.withMutableSnapshot { visit.hydrateSnapshot(transcript, rows, false, null) }
        runCurrent()
        assertEquals(emptyList<FindResult>(), visit.results)
        first.cancel()
        backgroundScope.launch(dispatcher) {
            visit.search(dispatcher = dispatcher, htmlPreviewEnabled = false)
        }
        runCurrent()
        assertEquals(html, visit.results?.single()?.text)
        assertEquals(
            html,
            transcript.messages.copyText("Image", null, null, htmlPreviewEnabled = false),
        )
    }

    @Test
    fun cachedReplyShowsOnlyProseInCopyAndFindUntilTheCardModelIsAvailable() = runTest {
        val row = HistoryEvent.decode(historyEventWire(seq = 1))
        val messages = listOf(textMessage(row, "Choose\n\n$PlanOptionsFence\n\nAfter"))
        val model: OptionsActionModel? = null
        val pending = model.textFor(row.threadId, enabled = true)
        suspend fun find(keyword: String) =
            conversationFindResults(
                messages,
                listOf(row),
                false,
                emptyMap(),
                keyword,
                optionsText = pending,
            )
        assertEquals("Choose\n\nAfter", messages.copyText("Image", null, null, pending))
        assertTrue(find("First preview").isEmpty())
        assertEquals(2, find("After").single().passage?.index)
    }

    @Test
    fun inlineOptionsCopyAndFindKeepLinkLabelsAndVisibleUrls() = runTest {
        val row = HistoryEvent.decode(historyEventWire(seq = 1))
        val fence =
            PlanOptionsFence.replace(
                "First **preview**",
                "[Read more](https://example.org/hidden-target) or https://example.org/visible",
            )
        val messages = listOf(textMessage(row, fence))
        val options = OptionsText(row.threadId)
        val visible = "Read more or https://example.org/visible"
        assertEquals("Plan\nBrief\n$visible", messages.copyText("Image", null, null, options))
        suspend fun find(keyword: String) =
            conversationFindResults(
                messages,
                listOf(row),
                false,
                emptyMap(),
                keyword,
                optionsText = options,
            )
        assertTrue(find("hidden-target").isEmpty())
        assertEquals("Plan Brief $visible", find("Read more").single().text)
    }

    @Test
    fun inlineOptionsIndexOnlyVisibleTextAndKeepTheOriginalBlockPosition() = runTest {
        val row = HistoryEvent.decode(historyEventWire(seq = 1))
        val body = "Choose\n\n$PlanOptionsFence\n\nAfter"
        suspend fun find(keyword: String, source: String = body, enabled: Boolean = true) =
            conversationFindResults(
                listOf(textMessage(row, source, streaming = true)),
                listOf(row),
                false,
                emptyMap(),
                keyword,
                actionContext = ConversationActionContext(row.threadId),
                optionsText = if (enabled) OptionsText(row.threadId) else null,
            )

        assertTrue(find("Hidden detail").isEmpty())
        assertTrue(find("actions").isEmpty())
        assertTrue(find("Brief", body.substringBeforeLast("```")).isEmpty())
        val hit = find("First preview").single()
        assertEquals("Plan Brief First preview", hit.text)
        assertEquals(row.id, hit.id)
        assertEquals(1, hit.passage?.index)
        assertEquals(2, find("After").single().passage?.index)
        assertEquals(1, find("Hidden detail", enabled = false).size)
        assertEquals(1, find("Hidden detail", PlanOptionsFence.prependIndent("> ")).size)
        assertEquals(1, find("Hidden detail", body.replace("confirm", "bad")).size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun returningToFindRechecksTheSelectedPreviewInTheHydratedSnapshot() = runTest {
        val row = HistoryEvent.decode(historyEventWire(seq = 1))
        val message = textMessage(row, "Choose\n\n$PlanOptionsFence")
        val transcript =
            projectHistory(
                    HistoryCheckpoint(row.threadId, listOf(row), HistoryCursor(row.id, row.seqId)),
                )
                .copy(messages = listOf(message))
        val visit =
            ConversationFindVisit(
                null,
                emptyList(),
                false,
                false,
                threadId = row.threadId,
                awaitingSnapshot = true,
                initialQuery = "Hidden detail",
            )
        val dispatcher = StandardTestDispatcher(testScheduler)
        val request =
            checkNotNull(parseOptionsFence(PlanOptionsJson, row.threadId, "${row.id}/0", 0))
        var selection = OptionsText(row.threadId)
        val first =
            backgroundScope.launch(dispatcher) {
                visit.search(dispatcher = dispatcher) { selection }
            }
        runCurrent()
        selection = OptionsText(row.threadId, mapOf(request.requestId to "two"))
        Snapshot.withMutableSnapshot { visit.hydrateSnapshot(transcript, listOf(row), false, null) }
        runCurrent()
        assertEquals("Plan Long Hidden detail", visit.results?.single()?.text)
        visit.open(checkNotNull(visit.results).single())
        assertEquals(row.id, visit.target?.id)
        assertEquals("1", visit.target?.markdownBlockPath)
        first.cancel()

        selection = OptionsText(row.threadId)
        visit.returnToResults(InputMode.Touch)
        backgroundScope.launch(dispatcher) {
            visit.search(dispatcher = dispatcher) { selection }
        }
        runCurrent()
        assertEquals(emptyList<FindResult>(), visit.results)
        commitAndRun(visit, "First preview")
        assertEquals("Plan Brief First preview", visit.results?.single()?.text)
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
            listOf(textMessage(older, reply, HistoryRole.User), textMessage(newer, reply))
        val rows = listOf(older, newer)
        suspend fun find(keyword: String) =
            conversationFindResults(messages, rows, false, emptyMap(), keyword)

        val results = find("chosen phrase")
        assertEquals(listOf(newer.id, older.id), results.map { it.id })
        val replyHit = results.first()
        assertEquals(1, replyHit.passage?.index)
        assertEquals("chosen phrase", replyHit.text.substring(replyHit.match, replyHit.matchEnd))
        assertTrue(replyHit.text.length < 200)
        assertFalse(replyHit.text.contains("**"))
        val longMatch = find("filler ".repeat(300).trim()).first()
        assertTrue(longMatch.text.length <= 538)
        assertEquals(512, longMatch.matchEnd - longMatch.match)
        val prompt = find("").single()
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
            val messages = listOf(textMessage(row, reply))
            val context =
                ConversationActionContext(
                    threadId = row.threadId,
                    orgId = "org_1",
                    userId = "user_1",
                )
            suspend fun find(keyword: String, msgs: List<HistoryMessage> = messages) =
                conversationFindResults(
                    msgs,
                    listOf(row),
                    artifactCards = true,
                    imageNames = emptyMap(),
                    keyword = keyword,
                    actionContext = context,
                )

            assertTrue(find("connectors/accounts").isEmpty())
            assertEquals(0, find("Approve GitHub").single().passage?.index)
            assertTrue(find("(j0cekeay38.png)").isEmpty())
            assertEquals(2, find("j0cekeay38.png").single().passage?.index)
            assertEquals(3, find("Final visible").single().passage?.index)

            val streamingTail = listOf(textMessage(row, "Pending $retired", streaming = true))
            assertEquals(1, find("connectors/accounts", streamingTail).size)
        }
}
