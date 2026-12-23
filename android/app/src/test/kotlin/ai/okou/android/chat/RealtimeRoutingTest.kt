package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.TestRealtimeService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.SessionOutputDelta
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonResponse
import ai.okou.android.rowEventTail
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class RealtimeRoutingTest {
    @Test
    fun draftNotificationsRetainBothTargetsWithoutInvalidatingHistory() {
        val fresh = checkNotNull(chatChanges("draftChanged:new"))
        val thread = checkNotNull(chatChanges("draftChanged:$CHAT_PERSONAL"))
        assertEquals(ChatChanges(draftTargets = setOf("new", CHAT_PERSONAL)), fresh + thread)
        assertNull(chatChanges("draftChanged:invalid"))
    }

    @get:Rule val temporary = TemporaryFolder()

    private val threadPath = "/api/chat-threads/$CHAT_PERSONAL"
    private val indicatorsChange = ChatChanges(indicators = true)
    private val readCursorChange = ChatChanges(readCursor = true)

    private fun TestScope.deliver(realtime: TestRealtimeService, changes: ChatChanges) {
        realtime.invalidate(changes)
        runCurrent()
    }

    private fun detailChanges(id: String = CHAT_PERSONAL) = ChatChanges(detailThreads = setOf(id))

    private fun messageChanges(id: String = CHAT_PERSONAL) = ChatChanges(messageThreads = setOf(id))

    private fun record(api: ChatListApiFixture): ConcurrentLinkedQueue<String> =
        ConcurrentLinkedQueue<String>().also { paths ->
            api.commandResponse = { request ->
                paths.add(checkNotNull(request.requestUrl).encodedPath)
                null
            }
        }

    private fun indicators(api: ChatListApiFixture, stamp: String) {
        api.indicators = {
            jsonResponse(
                """{"threads":{"$CHAT_PERSONAL":"unread"},"unreadAt":{"$CHAT_PERSONAL":"$stamp"}}""",
            )
        }
    }

    private suspend fun ChatListModel.observedIndicators(stamp: String) {
        uiState.first {
            it.indicatorsPhase == ChatReadPhase.Ready &&
                it.indicators?.unreadAt?.get(CHAT_PERSONAL) == stamp
        }
    }

    private suspend fun TestScope.deliverIndicators(
        api: ChatListApiFixture,
        model: ChatListModel,
        realtime: TestRealtimeService,
        stamp: String,
        changes: ChatChanges,
    ) {
        indicators(api, stamp)
        deliver(realtime, changes)
        model.observedIndicators(stamp)
        runCurrent()
    }

    private fun ChatListModel.openThread(id: String) =
        history.open(uiState.value.threads.single { it.id == id })

    private suspend fun ChatListModel.awaitHistoryReady() =
        history.uiState.first {
            it.phase == HistoryPhase.Ready && it.detailPhase == ChatReadPhase.Ready
        }

    private fun assertOnlyThreadPaths(paths: Collection<String>) =
        assertTrue(paths.all { it.startsWith(threadPath) })

    private fun withReadyWorkspace(block: suspend ReadyChatListModel.() -> Unit) =
        withReadyChatListModel(
            temporary.newFolder(),
            onError = { throw it },
            refreshMetadata = true,
            block = block,
        )

    private fun withReadyModel(
        block: suspend TestScope.(ChatListApiFixture, ChatListModel, TestRealtimeService) -> Unit,
    ) = withReadyWorkspace { scope.block(api, model, realtime) }

    @Test
    fun streamedOutputStaysTransientWhilePersistenceRefreshesHistoryAndWarming() =
        withReadyModel { api, model, realtime ->
            val history = model.history
            val runId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
            val inputId = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
            val eventId = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
            val persisted = AtomicBoolean()
            api.historyRows = { request ->
                val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0
                val saved = persisted.get()
                val rows = buildList {
                    if (since < 41)
                        add(
                            historyEventWire(
                                inputId,
                                41,
                                type = "input.prompt",
                                payload =
                                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Start routed output"}]}}""",
                                run = runId,
                            ),
                        )
                    if (saved && since < 42)
                        add(
                            historyEventWire(
                                eventId,
                                42,
                                payload = """{"content":"Saved routed answer"}""",
                                run = runId,
                            ),
                        )
                }
                    .joinToString(",")
                val lastId = if (saved) eventId else inputId
                val lastSeq = if (saved) 42 else 41
                jsonResponse(
                    """{"rows":[$rows],"cursor":{"lastEventId":"$lastId","lastSeqId":$lastSeq},"hasMore":false}""",
                )
            }
            checkNotNull(history.beginVisit(CHAT_PERSONAL, history.uiState.value.generation))
            model.awaitHistoryReady()
            val target = checkNotNull(realtime.target.first { it?.runId == runId })
            runCurrent()
            val confirmation = history.uiState.value.confirmation
            val paths = record(api)
            fun chunk(index: Long, text: String) =
                RunOutputSignal.Delta(
                    SessionOutputDelta(
                        target.threadId,
                        target.runId,
                        eventId,
                        "routed-output",
                        CHAT_DATE,
                        index,
                        text,
                    ),
                )
            realtime.output(chunk(0, "Live routed "))
            realtime.output(chunk(2, "answer"))
            history.output.state.first {
                it.messages.singleOrNull()?.blocks?.singleOrNull()?.text == "Live routed answer"
            }
            runCurrent()
            assertEquals(confirmation, history.uiState.value.confirmation)
            assertEquals(HistoryPhase.Ready, history.uiState.value.phase)
            assertTrue(paths.isEmpty())

            api.historyDetail = { httpStatusResponse(503) }
            realtime.invalidate(detailChanges())
            history.uiState.first { it.detailPhase == ChatReadPhase.Failed }
            assertEquals(confirmation, history.uiState.value.confirmation)
            assertEquals(
                "Live routed answer",
                history.output.state.value.messages.single().blocks.single().text,
            )
            assertEquals(List(3) { threadPath }, paths.toList())
            paths.clear()

            persisted.set(true)
            realtime.invalidate(messageChanges())
            val saved =
                history.uiState.first {
                    it.phase == HistoryPhase.Ready &&
                        it.transcript?.messages?.any { message -> message.id == eventId } == true
                }
            runCurrent()
            val messages =
                checkNotNull(saved.transcript)
                    .withOutput(history.output.state.value, CHAT_PERSONAL)
                    .filter { it.id == eventId }
            assertEquals("Saved routed answer", messages.single().blocks.single().text)
            assertTrue(history.output.state.value.messages.isEmpty())
            assertEquals(1, paths.count { it.endsWith("/event-rows") })
            assertOnlyThreadPaths(paths)
        }

    @Test
    fun detailChangesRefreshOnlySelectedDetailAndMessagesCatchUpHistory() = withReadyWorkspace {
        val paths = record(api)
        val confirmation = history.uiState.value.confirmation
        val warmed = warming.state.value
        val selectedDetail = checkNotNull(chatChanges("chatThreadDetailChanged:$CHAT_PERSONAL"))
        val otherDetail = checkNotNull(chatChanges("chatThreadDetailChanged:$CHAT_IN_PROJECT"))
        api.historyDetail = { jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""") }
        realtime.invalidate(selectedDetail + otherDetail)
        history.uiState.first {
            it.detailPhase == ChatReadPhase.Ready && it.detail?.lastReadAt == CHAT_DATE
        }
        scope.advanceTimeBy(1_000)
        runCurrent()
        assertEquals(warmed, warming.state.value)
        assertEquals(confirmation, history.uiState.value.confirmation)
        assertEquals(HistoryPhase.Ready, history.uiState.value.phase)
        assertEquals(ChatReadPhase.Ready, model.uiState.value.listPhase)
        assertEquals(listOf(threadPath), paths.toList())

        paths.clear()
        api.historyDetail = { jsonResponse("""{"lastReadAt":null}""") }
        val message = checkNotNull(chatChanges("chatThreadMessageCreated:$CHAT_PERSONAL"))
        realtime.invalidate(message + selectedDetail + otherDetail)
        history.uiState.first {
            it.phase == HistoryPhase.Ready &&
                it.confirmation != confirmation &&
                it.detailPhase == ChatReadPhase.Ready &&
                it.detail?.lastReadAt == null
        }
        runCurrent()
        assertEquals(1, paths.count { it == threadPath })
        assertEquals(1, paths.count { it == "$threadPath/event-rows" })
        assertEquals(2, paths.size)
    }

    @Test
    fun heldDetailFailureDoesNotDelayMessageHistoryOrEraseItsConfirmation() =
        withReadyModel { api, model, realtime ->
            val paths = record(api)
            val previous = model.history.uiState.value.confirmation
            withGate { gate ->
                api.historyDetail = { gate.hold { httpStatusResponse(503) } }
                deliver(realtime, detailChanges())
                gate.awaitEnteredBlocking()
                realtime.invalidate(messageChanges())
                val confirmed =
                    model.history.uiState.first {
                        it.phase == HistoryPhase.Ready && it.confirmation != previous
                    }
                assertEquals(ChatReadPhase.Loading, confirmed.detailPhase)
                gate.open()
                val failed = model.history.uiState.first { it.detailPhase == ChatReadPhase.Failed }
                assertEquals(503, (failed.detailFailure as ApiFailure.Http).status)
                assertEquals(confirmed.confirmation, failed.confirmation)
                assertEquals(confirmed.transcript, failed.transcript)
                assertEquals(HistoryPhase.Ready, failed.phase)
                assertEquals(3, paths.count { it == threadPath })
                assertEquals(1, paths.count { it.endsWith("/event-rows") })
            }
        }

    @Test
    fun heldHistoryDoesNotDelayDetailOrReplaceItsFreshResult() =
        withReadyModel { api, model, realtime ->
            val rows = api.historyRows
            val paths = record(api)
            withGate { gate ->
                api.historyRows = { gate.hold { rows(it) } }
                api.historyDetail = { jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""") }
                deliver(realtime, messageChanges())
                gate.awaitEnteredBlocking()
                realtime.invalidate(detailChanges())
                val detail =
                    model.history.uiState.first {
                        it.detailPhase == ChatReadPhase.Ready && it.detail?.lastReadAt == CHAT_DATE
                    }
                assertEquals(HistoryPhase.Loading, detail.phase)
                gate.open()
                val confirmed = model.history.uiState.first { it.phase == HistoryPhase.Ready }
                assertEquals(detail.detail, confirmed.detail)
                assertEquals(1, paths.count { it == threadPath })
                assertEquals(1, paths.count { it.endsWith("/event-rows") })
            }
        }

    @Test
    fun heldDetailCannotPublishIntoANewlySelectedConversation() =
        withReadyModel { api, model, realtime ->
            val staleReadAt = "2026-11-12T00:00:00.000Z"
            withGate { gate ->
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == threadPath) {
                        gate.hold { jsonResponse("""{"lastReadAt":"$staleReadAt"}""") }
                    } else null
                }
                deliver(realtime, detailChanges())
                gate.awaitEnteredBlocking()
                model.openThread(CHAT_IN_PROJECT)
                model.awaitHistoryReady()
                gate.open()
                gate.awaitAnswered()
                api.historyDetail = { jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""") }
                realtime.invalidate(detailChanges(CHAT_IN_PROJECT))
                val current =
                    model.history.uiState.first {
                        it.detailPhase == ChatReadPhase.Ready && it.detail?.lastReadAt != null
                    }
                assertEquals(CHAT_IN_PROJECT, current.thread?.id)
                assertEquals(CHAT_DATE, current.detail?.lastReadAt)
                assertEquals(HistoryPhase.Ready, current.phase)
            }
        }

    @Test
    fun unrelatedMessagesAndReadCursorsDoNotRefetchUnchangedListOrSelectedHistory() =
        withReadyModel { api, model, realtime ->
            val paths = record(api)
            val confirmation = model.history.uiState.value.confirmation
            realtime.invalidate(messageChanges(CHAT_IN_PROJECT))
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(confirmation, model.history.uiState.value.confirmation)
            assertEquals(ChatReadPhase.Ready, model.uiState.value.listPhase)
            assertTrue(paths.isEmpty())

            deliverIndicators(api, model, realtime, "2026-11-13T00:00:01Z", readCursorChange)
            assertEquals(listOf("/api/indicators"), paths.toList())
            assertEquals(confirmation, model.history.uiState.value.confirmation)
            assertEquals(HistoryPhase.Ready, model.history.uiState.value.phase)
            assertEquals(ChatReadPhase.Ready, model.uiState.value.listPhase)
        }

    @Test
    fun listSignalsRefreshProjectNavigationWithoutRefetchingHistoryOrIndicators() =
        withReadyModel { api, model, realtime ->
            val paths = record(api)
            val confirmation = model.history.uiState.value.confirmation
            api.events = { request ->
                val fresh =
                    (request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0) < 41
                jsonResponse(
                    """{"events":[${if (fresh) chatEventWire(seq = 41, id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", kind = "renamed", title = "Changed title") else ""}],"hasMore":false}""",
                )
            }
            api.projectEvents = {
                jsonResponse(
                    """{"events":[{"id":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb","seqId":41,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"Changed project","createdAt":"2026-11-14T00:00:00Z"}],"hasMore":false}""",
                )
            }
            deliver(realtime, ChatChanges(list = true))
            model.uiState.first {
                it.listPhase == ChatReadPhase.Ready &&
                    it.projectsPhase == ChatReadPhase.Ready &&
                    it.threads.any { row -> row.title == "Changed title" } &&
                    it.projects.any { row -> row.name == "Changed project" }
            }
            runCurrent()
            assertEquals(listOf("/api/chat-threads/events", "/api/projects/events"), paths.sorted())
            assertEquals(confirmation, model.history.uiState.value.confirmation)
        }

    @Test
    fun runStateBurstsShareADeadlineAndReadCursorDemandWakesTheTrailingRefresh() =
        withReadyModel { api, model, realtime ->
            val paths = record(api)
            advanceTimeBy(1_000)
            val first = "2026-11-13T00:00:01Z"
            deliverIndicators(api, model, realtime, first, indicatorsChange)
            assertEquals(1, paths.size)

            val second = "2026-11-13T00:00:02Z"
            indicators(api, second)
            repeat(20) { deliver(realtime, indicatorsChange) }
            advanceTimeBy(999)
            runCurrent()
            assertEquals(first, model.uiState.value.indicators?.unreadAt?.get(CHAT_PERSONAL))
            assertEquals(1, paths.size)
            advanceTimeBy(1)
            runCurrent()
            model.observedIndicators(second)
            runCurrent()
            assertEquals(2, paths.size)

            val third = "2026-11-13T00:00:03Z"
            val immediateAt = testScheduler.currentTime
            indicators(api, third)
            deliver(realtime, indicatorsChange)
            deliver(realtime, readCursorChange)
            model.observedIndicators(third)
            runCurrent()
            assertEquals(immediateAt, testScheduler.currentTime)
            assertEquals(3, paths.size)
            assertTrue(paths.all { it == "/api/indicators" })
        }

    @Test
    fun laterStatusDemandCannotDowngradeAReadCursorQueuedBehindAnActiveRead() =
        withReadyModel { api, model, realtime ->
            withGate { gate ->
                api.indicators = { gate.hold { jsonResponse("""{"threads":{},"unreadAt":{}}""") } }
                advanceTimeBy(1_000)
                deliver(realtime, indicatorsChange)
                gate.awaitEntered()
                val immediateAt = testScheduler.currentTime
                val stamp = "2026-11-13T00:00:04Z"
                indicators(api, stamp)
                deliver(realtime, readCursorChange)
                deliver(realtime, indicatorsChange)
                gate.open()
                model.observedIndicators(stamp)
                assertEquals(immediateAt, testScheduler.currentTime)
            }
        }

    @Test
    fun readCursorDuringAManualReadRetainsDemandFromTheThrottledWorker() =
        withReadyModel { api, model, realtime ->
            advanceTimeBy(1_000)
            deliverIndicators(api, model, realtime, "2026-11-13T00:00:01Z", indicatorsChange)
            deliver(realtime, indicatorsChange)
            withGate { gate ->
                api.indicators = { gate.hold { jsonResponse("""{"threads":{},"unreadAt":{}}""") } }
                model.refreshIndicators()
                runCurrent()
                // The HTTP server runs off the test dispatcher. Rendezvous without advancing the
                // virtual throttle deadline while waiting for that real request to arrive.
                gate.awaitEnteredBlocking()
                val stamp = "2026-11-13T00:00:05Z"
                indicators(api, stamp)
                deliver(realtime, readCursorChange)
                gate.open()
                model.uiState.first { it.indicatorsPhase == ChatReadPhase.Ready }
                runCurrent()
                assertTrue(
                    "Read-cursor demand needs a new read after the held manual response",
                    model.uiState.value.indicatorsPhase == ChatReadPhase.Loading ||
                        model.uiState.value.indicators?.unreadAt?.get(CHAT_PERSONAL) == stamp,
                )
                model.observedIndicators(stamp)
            }
        }

    @Test
    fun messageDemandDuringAHeldReadCatchesUpAgainWithoutRefreshingOtherResources() =
        withReadyModel { api, model, realtime ->
            val paths = record(api)
            val sequence = AtomicLong(41)
            withGate { gate ->
                api.historyRows = { request ->
                    val seq = sequence.get()
                    if (seq == 41L) gate.hold()
                    val id = "aaaaaaaa-aaaa-4aaa-8aaa-${seq.toString().padStart(12, '0')}"
                    val fresh =
                        (request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0) <
                            seq
                    val row = historyEventWire(id, seq, payload = """{"content":"Message $seq"}""")
                    jsonResponse(
                        """{"rows":[${if (fresh) row else ""}],"cursor":{"lastEventId":"$id","lastSeqId":$seq},"hasMore":false}""",
                    )
                }
                deliver(realtime, messageChanges())
                gate.awaitEntered()
                sequence.set(52)
                repeat(50) { realtime.invalidate(messageChanges()) }
                runCurrent()
                gate.open()
                model.history.uiState.first {
                    it.phase == HistoryPhase.Ready &&
                        it.confirmation?.cursor?.seqId == 52L &&
                        it.transcript?.messages?.any { message ->
                            message.blocks.any { block -> block.text == "Message 52" }
                        } == true
                }
                runCurrent()
                assertEquals(2, paths.count { it.endsWith("/event-rows") })
                assertOnlyThreadPaths(paths)
            }
        }

    @Test
    fun queuedHistoryDemandKeepsItsSelectionGeneration() = withReadyModel { api, model, _ ->
        val paths = record(api)
        model.history.invalidate(CHAT_PERSONAL)
        model.openThread(CHAT_IN_PROJECT)
        runCurrent()
        model.history.uiState.first { it.phase == HistoryPhase.Ready }
        runCurrent()
        assertEquals(HistoryPhase.Ready, model.history.uiState.value.phase)
        // The timeline can finish before the separate detail request reaches the server.
        model.history.uiState.first { it.detailPhase == ChatReadPhase.Ready }
        assertEquals(1, paths.count { it == "/api/chat-threads/$CHAT_IN_PROJECT" })
        assertEquals(CHAT_IN_PROJECT, model.history.uiState.value.thread?.id)
    }

    @Test
    fun reconnectRefreshesListUnreadAndSelectedHistoryWhileWarmingIsBlocked() = withReadyWorkspace {
        withGate { gate ->
            val paths = record(api)
            val revision = warming.state.value.revision
            val initial = history.uiState.value.confirmation
            val catchUp = api.historyCatchUp
            api.historyCatchUp = { request -> gate.hold { catchUp(request) } }
            updates.foreground(false)
            updates.foreground(true)
            gate.awaitEntered()
            history.uiState.first { it.phase == HistoryPhase.Ready && it.confirmation != initial }
            model.uiState.first {
                it.listPhase == ChatReadPhase.Ready && it.indicatorsPhase == ChatReadPhase.Ready
            }

            realtime.snapshot.value = RealtimeSnapshot(RealtimePhase.Unavailable)
            updates.phase.first { it == RealtimePhase.Unavailable }
            val before = history.uiState.value.confirmation
            val stamp = "2026-11-13T00:00:01Z"
            indicators(api, stamp)
            api.rowEventTail() +=
                41L to
                    chatEventWire(
                        seq = 41,
                        id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                        kind = "renamed",
                        title = "After reconnect",
                    )
            realtime.snapshot.value =
                RealtimeSnapshot(
                    RealtimePhase.Connected,
                    revision = 1,
                    changes = ChatChanges(resync = true),
                )
            model.uiState.first { it.threads.any { row -> row.title == "After reconnect" } }
            model.observedIndicators(stamp)
            history.uiState.first { it.phase == HistoryPhase.Ready && it.confirmation != before }
            assertEquals(ChatReadPhase.Loading, warming.state.value.phase)

            gate.open()
            awaitWarming(revision)
            runCurrent()
            assertEquals(1, paths.count { it == "/api/chat/events/catch-up" })
            assertEquals(0, api.readRequests.get())
        }
    }

    @Test
    fun heldHistoryAndFailedIndicatorsDoNotBlockListOrDropTrailingCanonicalChange() =
        withReadyWorkspace {
            updates.foreground(false)
            runCurrent()
            withGate { gate ->
                api.beforeHistoryResponse = { request ->
                    if (request.requestUrl?.pathSegments?.last() == "event-rows") gate.hold()
                }
                api.indicators = { httpStatusResponse(503) }
                api.events = { request ->
                    val fresh =
                        (request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0) < 30
                    jsonResponse(
                        """{"events":[${if (fresh) chatEventWire(seq = 30, id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", kind = "renamed", title = "External title") else ""}],"hasMore":false}""",
                    )
                }
                updates.foreground(true)
                model.uiState.first {
                    it.threads.any { row -> row.title == "External title" } &&
                        it.indicatorsRetryProgressVisible
                }
                assertEquals(HistoryPhase.Loading, model.history.uiState.value.phase)
                api.events = { request ->
                    val fresh =
                        request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull()?.let {
                            it < 41
                        } != false
                    jsonResponse(
                        """{"events":[${if (fresh) chatEventWire(seq = 41, id = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", kind = "renamed", title = "Trailing title") else ""}],"hasMore":false}""",
                    )
                }
                val added = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
                api.historyRows = { request ->
                    val fresh =
                        request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull()?.let {
                            it < 41
                        } != false
                    val input =
                        historyEventWire(
                            added,
                            41,
                            CHAT_PERSONAL,
                            "input.prompt",
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"External input"}]}}""",
                            run = null,
                        )
                    jsonResponse(
                        """{"rows":[${if (fresh) input else ""}],"cursor":{"lastEventId":"$added","lastSeqId":41},"hasMore":false}""",
                    )
                }
                repeat(50) { realtime.invalidate() }
                model.uiState.first { it.threads.any { row -> row.title == "Trailing title" } }
                assertEquals(HistoryPhase.Loading, model.history.uiState.value.phase)
                gate.open()
                val history =
                    model.history.uiState.first {
                        it.phase == HistoryPhase.Ready &&
                            it.transcript?.messages?.any { row ->
                                row.blocks.any { block -> block.text == "External input" }
                            } == true
                    }
                assertEquals(1, history.transcript!!.messages.count { it.id == added })
                assertTrue(model.uiState.value.indicatorsRetryProgressVisible)
                api.indicators = { jsonResponse("""{"threads":{},"unreadAt":{}}""") }
                model.uiState.first { it.indicatorsPhase == ChatReadPhase.Ready }
                assertFalse(model.uiState.value.indicatorsRetryProgressVisible)
            }
        }
}
