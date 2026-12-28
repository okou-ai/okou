package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.httpError
import ai.okou.android.chat.HistoryCursor as Cursor
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationHistoryModelTest {
    @Test
    fun visibleHistoryRetriesWithCappedBackoffAndStopsWhenTheVisitEnds() = runTest {
        val attempts = mutableListOf<Long>()
        val service =
            TestHistoryService().apply {
                rowsRead = { _, _ ->
                    attempts += testScheduler.currentTime
                    throw httpError(503, retryAfter = 1L.takeIf { attempts.size == 1 })
                }
            }
        withHistoryModel(service) { model ->
            model.open(testConfirmedChat())
            val visit = model.beginCurrentVisit()
            model.uiState.first { it.consecutiveReadFailures == 1 }
            val round = checkNotNull(model.state.readRound)
            val start = attempts.single()
            val retryWaits =
                listOf(1_000L, 3_000L, 3_000L, 6_000L, 12_000L, 24_000L, 48_000L, 48_000L)
            for (interval in retryWaits) {
                advanceAndRun(interval)
                assertTrue(round === model.state.readRound)
            }
            val expected =
                listOf(0L, 1_000L, 4_000L, 7_000L, 13_000L, 25_000L, 49_000L, 97_000L, 145_000L)
            assertEquals(expected, attempts.map { it - start })
            assertEquals(HistoryPhase.Loading, model.state.phase)
            model.endVisit(visit)
            expectAfter(96_000) { assertEquals(9, attempts.size) }
            assertNull(model.state.readRound)
        }
    }

    @Test
    fun unchangedCatchUpReusesTheCachedTranscriptAndProjectsNewEvents() = runTest {
        val baseline = historyCheckpoint()
        val started = CompletableDeferred<Cursor>()
        val response = CompletableDeferred<HistoryPage>()
        val service =
            TestHistoryService().apply {
                rowsRead = { _, cursor ->
                    started.complete(cursor)
                    response.await()
                }
            }
        val cache = FakeConversationHistoryCache().apply { saveHistory(baseline, 100) }
        withHistoryModel(service, cache = cache) { model ->
            model.open(testConfirmedChat())
            assertEquals(baseline.cursor, started.await())
            val cached = model.state
            val transcript = checkNotNull(cached.transcript)
            assertEquals(ChatListSource.Cache, cached.source)
            assertNull(cached.confirmation)

            response.complete(emptyHistoryPage(baseline.cursor))
            val unchanged = model.awaitPhase(HistoryPhase.Ready)
            assertSame(transcript, unchanged.transcript)
            assertEquals(ChatListSource.Network, unchanged.source)
            assertEquals(baseline.cursor, unchanged.confirmation?.cursor)

            val added = testHistoryEvent(id = "tail-event", seq = 38)
            val cursor = Cursor(added.id, added.seqId)
            service.rowsRead = { _, _ -> historyPage(added) }
            val changed = model.refreshReady()
            assertNotSame(transcript, changed.transcript)
            val expectedList = listOf(HISTORY_LAST_EVENT, added.id)
            assertEquals(expectedList, changed.transcript?.messages?.map { it.id })
            assertEquals(cursor, changed.confirmation?.cursor)
        }
    }

    @Test
    fun revisitingImmediatelyShowsTheConfirmedTimelineWhileCatchUpIsHeld() = runTest {
        val service = readService()
        val started = CompletableDeferred<Cursor>()
        val response = CompletableDeferred<HistoryPage>()
        withHistoryModel(service, canConfirmCachedRead = { _, _ -> true }) { model ->
            val original = model.openReady()
            model.openReady(CHAT_IN_PROJECT)
            val read = service.rowsRead
            service.rowsRead = { id, cursor ->
                if (id == CHAT_PERSONAL) {
                    started.complete(cursor)
                    response.await()
                } else read(id, cursor)
            }

            model.open(testConfirmedChat())
            val revisited = model.state
            assertSame(original.transcript, revisited.transcript)
            assertEquals(ChatListSource.Cache, revisited.source)
            assertNull(revisited.confirmation)
            val visit = checkNotNull(model.beginVisit(CHAT_PERSONAL, revisited.generation))
            val previous = checkNotNull(original.confirmation)
            val cached = checkNotNull(revisited.cachedConfirmation)
            assertEquals(previous.cursor, started.await())
            assertEquals(previous.readBoundary, cached.readBoundary)
            runStep { visit.confirmDisplayed(previous) }
            assertEquals(0, service.markCount)
            runStep { visit.confirmDisplayed(cached) }
            assertEquals(HistoryReadState.Confirmed, visit.readState.value)
            assertEquals(1, service.markCount)

            response.completeExceptionally(IOException("history unavailable"))
            val failed = model.awaitPhase(HistoryPhase.Failed)
            assertSame(original.transcript, failed.transcript)
            assertNull(failed.confirmation)
            service.rowsRead = read
            val refreshed = model.refreshReady()
            assertEquals(revisited.generation, checkNotNull(refreshed.confirmation).generation)
            assertEquals(1, service.markCount)
        }
    }

    @Test
    fun onlyRecentAccessibleTimelinesAreRestoredImmediately() = runTest {
        val service = TestHistoryService()
        val cache = FakeConversationHistoryCache()
        val model =
            withHistoryModel(service, cache) { model ->
                for (id in listOf(CHAT_PERSONAL, CHAT_IN_PROJECT, "third", "fourth", "fifth")) model
                    .openReady(id)
                model.open(testConfirmedChat())
                assertNull(model.state.transcript)
                model.awaitPhase(HistoryPhase.Ready)
                val anchor = ConversationAnchor(HISTORY_LAST_EVENT, 28f)
                model.rememberReadingAnchor(CHAT_PERSONAL, anchor)
                model.open(testConfirmedChat("fifth"))
                assertNotNull(model.state.transcript)
                model.awaitPhase(HistoryPhase.Ready)
                model.denyWarmRead(cache, CHAT_PERSONAL)
                assertNull(model.restoreReadingAnchor(CHAT_PERSONAL))
                model.open(testConfirmedChat())
                assertNull(model.state.transcript)
                model.awaitPhase(HistoryPhase.Ready)

                model.rememberReadingAnchor(CHAT_PERSONAL, anchor)
                assertEquals(anchor, model.restoreReadingAnchor(CHAT_PERSONAL))
                service.threadStatus = 403
                model.refresh()
                assertNull(model.awaitPhase(HistoryPhase.Missing).transcript)
                assertNull(model.restoreReadingAnchor(CHAT_PERSONAL))
                model.open(testConfirmedChat("fifth"))
                model.open(testConfirmedChat())
                assertEquals(HistoryPhase.Missing, model.state.phase)
                assertNull(model.state.transcript)
            }
        assertNull(model.state.transcript)
    }

    @Test
    fun replacedConversationIgnoresLateUncancellableResults() = runTest {
        val requestGate = SuspendGate()
        val detailStarted = CompletableDeferred<Unit>()
        val service =
            TestHistoryService(
                onThreadDetail = { id ->
                    if (id == CHAT_PERSONAL)
                        withContext(NonCancellable) {
                            detailStarted.signalAndAwait { requestGate.release.await() }
                            throw httpError(404, "CHAT_THREAD_NOT_FOUND")
                        }
                    ThreadDetail(CHAT_DATE)
                },
            )
        val readSingle = singlePageRowsRead { testHistoryEvent(thread = it) }
        service.rowsRead = { id, cursor ->
            if (id == CHAT_PERSONAL) withContext(NonCancellable) { requestGate.hold() }
            readSingle(id, cursor)
        }
        withHistoryModel(service, gates = listOf(requestGate.release)) { model ->
            model.open(testConfirmedChat())
            requestGate.started.await()
            detailStarted.await()
            model.openReady(CHAT_IN_PROJECT)
            val selected = model.uiState.first { it.detailPhase == ChatReadPhase.Ready }
            runStep { requestGate.release.complete(Unit) }
            assertEquals(CHAT_IN_PROJECT, model.state.thread!!.id)
            assertEquals(CHAT_DATE, model.state.detail?.lastReadAt)
            assertEquals(selected.confirmation, model.state.confirmation)
            assertEquals(HistoryPhase.Ready, model.state.phase)
            assertEquals(0, service.markCount)
        }
    }
}
