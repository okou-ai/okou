package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.ChatReplayFixture.uuid
import ai.okou.android.chat.ConversationFindVisit as FindVisit
import androidx.compose.runtime.snapshots.Snapshot
import java.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class ConversationFindTest {
    @get:Rule val files = TemporaryFolder()

    private fun observeMessages(source: List<HistoryMessage>, onRead: () -> Unit) =
        object : AbstractList<HistoryMessage>() {
            override val size = source.size

            override fun get(index: Int): HistoryMessage {
                onRead()
                return source[index]
            }
        }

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
            textBlocks(text),
            streaming = streaming,
        )

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.commitAndRun(visit: FindVisit, query: String) {
        Snapshot.withMutableSnapshot { visit.commitQuery(query) }
        runCurrent()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun repeatedQueriesKeepEventOrderAndSkipUnsearchableRowsWithoutRescanningMessages() = runTest {
        val rows = (1..6).map { testHistoryEvent(uuid(it), it.toLong()) }
        val projected =
            listOf(
                textMessage(rows.last(), "Shared reply"),
                textMessage(rows[1], "Shared system", HistoryRole.System),
                textMessage(rows[2], "Shared rejected", HistoryRole.User).copy(rejected = true),
                textMessage(rows[3], "Shared queued", HistoryRole.User).copy(queued = true),
                // The fifth event has no projected message.
                textMessage(rows.first(), "Shared prompt", HistoryRole.User),
            )
        var reads = 0
        val messages = observeMessages(projected) { reads++ }
        val transcript = HistoryTranscript(messages, HistoryExecution.Idle, 0)
        val visit = FindVisit(transcript, rows, false, false)
        val dispatcher = StandardTestDispatcher(testScheduler)
        backgroundScope.launch(dispatcher) { visit.search(dispatcher = dispatcher) }
        expectCurrent { assertEquals(rows.first().id, visit.results?.single()?.id) }

        reads = 0
        commitAndRun(visit, "shared")
        assertEquals(listOf(rows.last().id, rows.first().id), visit.results?.map { it.id })
        commitAndRun(visit, "reply")
        assertEquals(rows.last().id, visit.results?.single()?.id)
        commitAndRun(visit, "")
        assertEquals(rows.first().id, visit.results?.single()?.id)
        assertEquals(0, reads)
    }

    @Test
    fun cancelledPreparationStopsEarlyAndTheNextQuerySeesAllMessages() = runTest {
        val rows = (1..8).map { testHistoryEvent(uuid(it), it.toLong()) }
        val projected = projectEvents(rows).messages
        var firstSearch: Job? = null
        var reads = 0
        val messages =
            observeMessages(projected) {
                reads++
                firstSearch?.cancel()
            }
        val search = ConversationFindRows(messages, rows)
        val first = launch {
            firstSearch = coroutineContext.job
            search.results(false, emptyMap(), "Native")
        }
        first.join()
        assertTrue(first.isCancelled)
        assertTrue(reads < messages.size)

        firstSearch = null
        val results = search.results(false, emptyMap(), "history")
        assertEquals(rows.reversed().map { it.id }, results.map { it.id })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun renamedImageRefreshesTheHitAndOpensTheSamePassage() = runTest {
        val row = testHistoryEvent()
        val source = "/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.png"
        val names = MutableStateFlow(mapOf(source to "before.png"))
        val message = textMessage(row, "Intro\n\nSee ![Diagram]($source)")
        val transcript = HistoryTranscript(listOf(message), HistoryExecution.Idle, 0)
        val visit = FindVisit(transcript, listOf(row), true, false, names, initialQuery = "before")
        val dispatcher = StandardTestDispatcher(testScheduler)
        backgroundScope.launch(dispatcher) {
            visit.search(dispatcher = dispatcher, artifactParser = WorkspaceArtifactParser)
        }
        expectCurrent { assertEquals(row.id, visit.results?.single()?.id) }

        names.value = mapOf(source to "after.png")
        expectCurrent { assertEquals(emptyList<FindResult>(), visit.results) }
        commitAndRun(visit, "after")
        visit.open(checkNotNull(visit.results).single())
        assertEquals(row.id, visit.target?.id)
        assertEquals("1", visit.target?.markdownBlockPath)
        assertEquals(0, visit.target?.bodyIndex)
        assertEquals("1/0", visit.target?.markdownImage)
    }

    @Test
    fun copyAndFindReadThePreviewAndKeepOrdinaryHtmlAsCode() = runTest {
        val preview = testHistoryEvent(seq = 1)
        val code = testHistoryEvent(id = "77777777-7777-4777-8777-777777777777", seq = 2)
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
        val messages = listOf(reply, textMessage(code, "```html\n$html\n```"))
        val expected = "Before\n\nSales & Tax\n\nAfter\n\n$html"
        assertEquals(expected, messages.copyText("Image", null, null))
        val search = ConversationFindRows(messages, listOf(preview, code))
        suspend fun find(keyword: String) =
            search.results(
                false,
                emptyMap(),
                keyword,
                actionContext = ConversationActionContext(preview.threadId),
            )
        val hit = find("Sales & Tax").single()
        assertEquals(preview.id, hit.id)
        assertEquals("Sales & Tax", hit.text)
        assertEquals(1, hit.passage?.index)
        assertEquals(listOf(code.id), find("report-accent").map { it.id })
        assertEquals(listOf(code.id), find("Archived").map { it.id })
    }

    @Test
    fun cachedReplyShowsOnlyProseInCopyAndFindUntilTheCardModelIsAvailable() = runTest {
        val row = testHistoryEvent(seq = 1)
        val messages = listOf(textMessage(row, "Choose\n\n$PlanOptionsFence\n\nAfter"))
        val model: OptionsActionModel? = null
        val pending = model.textFor(row.threadId, enabled = true)
        val search = ConversationFindRows(messages, listOf(row))
        suspend fun find(keyword: String) =
            search.results(false, emptyMap(), keyword, optionsText = pending)
        assertEquals("Choose\n\nAfter", messages.copyText("Image", null, null, pending))
        assertTrue(find("First preview").isEmpty())
        assertEquals(2, find("After").single().passage?.index)
    }

    @Test
    fun inlineOptionsCopyAndFindKeepLinkLabelsAndVisibleUrls() = runTest {
        val row = testHistoryEvent(seq = 1)
        val linkSource =
            "[Read more](https://example.org/hidden-target) or https://example.org/visible"
        val fence = PlanOptionsFence.replace("First **preview**", linkSource)
        val messages = listOf(textMessage(row, fence))
        val options = OptionsText(row.threadId)
        val visible = "Read more or https://example.org/visible"
        assertEquals("Plan\nBrief\n$visible", messages.copyText("Image", null, null, options))
        val search = ConversationFindRows(messages, listOf(row))
        suspend fun find(keyword: String) =
            search.results(false, emptyMap(), keyword, optionsText = options)
        assertTrue(find("hidden-target").isEmpty())
        assertEquals("Plan Brief $visible", find("Read more").single().text)
    }

    @Test
    fun inlineOptionsIndexOnlyVisibleTextAndKeepTheOriginalBlockPosition() = runTest {
        val row = testHistoryEvent(seq = 1)
        val body = "Choose\n\n$PlanOptionsFence\n\nAfter"
        suspend fun find(keyword: String, source: String = body, enabled: Boolean = true) =
            ConversationFindRows(listOf(textMessage(row, source, streaming = true)), listOf(row))
                .results(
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

    @Test
    fun matchesUseTheirOwnEventTimeAndKeepUndatedMessages() = runTest {
        val replyTime = "2026-11-14T00:01:00Z"
        val reply = testHistoryEvent(seq = 2, createdAt = replyTime)
        val request =
            testHistoryEvent(
                "77777777-7777-4777-8777-777777777771",
                3,
                type = "input.prompt",
                payload = promptPartsPayload("""{"type":"text","text":"Native history"}"""),
                createdAt = "2026-11-13T23:59:00Z",
            )
        val undated =
            testHistoryEvent("77777777-7777-4777-8777-777777777772", seq = 4, createdAt = "invalid")
        val rows = listOf(reply, request, undated)
        val transcript = projectEvents(rows, threadId = reply.threadId)
        val results =
            ConversationFindRows(transcript.messages, rows)
                .results(false, emptyMap(), "Native history")

        assertEquals(listOf(reply.id, request.id, undated.id), results.map { it.id })
        assertEquals(Instant.parse(replyTime).toEpochMilli(), results.first().occurredAtMillis)
        assertNull(results.last().occurredAtMillis)
    }

    @Test
    fun largeMatchesRetainOnlyExcerptsAndPreserveMarkdownTargets() = runTest {
        val older = testHistoryEvent(seq = 1)
        val newer = testHistoryEvent(id = "77777777-7777-4777-8777-777777777777", seq = 2)
        val reply = "intro\n\n" + "filler ".repeat(22_000) + "**chosen phrase**"
        val messages =
            listOf(textMessage(older, reply, HistoryRole.User), textMessage(newer, reply))
        val rows = listOf(older, newer)
        val search = ConversationFindRows(messages, rows)
        suspend fun find(keyword: String) = search.results(false, emptyMap(), keyword)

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
            val row = testHistoryEvent(seq = 1)
            val retired = "/connectors/accounts/11111111-1111-4111-8111-111111111111/select"
            val reply =
                "Check [Approve GitHub]($retired) now.\n\n$retired\n\n(https://a.okou.io/j0cekeay38.png)\n\nFinal visible paragraph."
            val messages = listOf(textMessage(row, reply))
            val context =
                ConversationActionContext(row.threadId, orgId = "org_1", userId = "user_1")
            suspend fun find(keyword: String, msgs: List<HistoryMessage> = messages) =
                ConversationFindRows(msgs, listOf(row))
                    .results(
                        artifactCards = true,
                        imageNames = emptyMap(),
                        keyword = keyword,
                        actionContext = context,
                        artifactParser = WorkspaceArtifactParser,
                        externalActions = WorkspaceExternalActions(),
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
