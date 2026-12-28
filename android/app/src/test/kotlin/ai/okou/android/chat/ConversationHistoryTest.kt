package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.auth.*
import ai.okou.android.auth.scopeHash
import ai.okou.android.chat.ConversationFollowup as Followup
import ai.okou.android.chat.ConversationHistoryModel as HistoryModel
import ai.okou.android.chat.HistoryCheckpoint as Checkpoint
import ai.okou.android.chat.HistoryCursor as Cursor
import ai.okou.android.httpStatusResponse
import java.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.*
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.*
import org.junit.Assert.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ConversationHistoryTest : ConversationHistoryTestFixture() {
    @Test
    fun followupSuggestionsAreNotSharedAcrossReopenedWorkspacesOrAccounts() = runTest {
        val store = cache()
        var requests = 0
        val service = TestHistoryService { _, _ ->
            Followup("Suggestion ${++requests}", ConversationFollowupKind.Talk)
        }

        suspend fun checkSuggestion(scope: WorkspaceIdentity, expected: Int) {
            withHistoryModel(service, openLease(store, scope)) { model, _ ->
                model.openReady()
                val visit = model.beginCurrentVisit()
                visit.showFollowup("event-2")
                val result = visit.followup.first { it != null }
                assertEquals("Suggestion $expected", result?.followup?.prompt)
                model.endVisit(visit)
            }
        }

        checkSuggestion(identity, 1)
        checkSuggestion(identity, 2)
        checkSuggestion(identity.copy(workspaceId = "different-workspace"), 3)
        checkSuggestion(identity.copy(userId = "different-user"), 4)
        assertEquals(4, requests)
    }

    @Test
    fun readingPositionsEvictLeastRecentlyUsedThreadsAndPruneOnlyLegacyFiles() = runTest {
        val directory = temporary.newFolder()
        val store = cache(directory)
        val lease = openLease(store)
        val key = identity.workspaceStorageKey()
        val file = directory.resolve("reading-$key.json")
        val anchor = ConversationAnchor(HISTORY_LAST_EVENT, -27f)
        val initial = (1..200).associate { "thread-$it" to anchor }
        file.writeText(Json.encodeToString(initial))
        val legacy = directory.resolve("${scopeHash(listOf(key, CHAT_PERSONAL))}-reading.json")
        legacy.writeText(Json.encodeToString(anchor))
        val unrelated = directory.resolve("another-reading.json").apply { writeText("keep") }
        assertEquals(anchor, lease.loadReadingAnchor("thread-1"))
        lease.saveReadingAnchor(CHAT_PERSONAL, anchor)
        store.removeLegacyReadingAnchors()
        assertFalse(legacy.exists())
        assertTrue(unrelated.exists())
        val actual = Json.decodeFromString<Map<String, ConversationAnchor>>(file.readText()).size
        assertEquals(200, actual)
        store.close()
        val current = openLease(store)
        assertEquals(anchor, current.loadReadingAnchor("thread-1"))
        assertNull(current.loadReadingAnchor("thread-2"))
        assertEquals(anchor, current.loadReadingAnchor(CHAT_PERSONAL))
        current.deleteHistory(CHAT_PERSONAL)
        val reopened = openLease(store)
        assertNull(reopened.loadReadingAnchor(CHAT_PERSONAL))
        assertEquals(anchor, reopened.loadReadingAnchor("thread-1"))
    }

    @Test
    fun corruptReadingPositionsCanBeReplacedAndReopened() = runTest {
        val directory = temporary.newFolder()
        directory.resolve("reading-${identity.workspaceStorageKey()}.json").writeText("{")
        val anchor = ConversationAnchor(HISTORY_LAST_EVENT, -27f)
        val store = cache(directory)
        val lease = openLease(store)
        assertNull(lease.loadReadingAnchor(CHAT_PERSONAL))
        assertTrue(lease.saveReadingAnchor(CHAT_PERSONAL, anchor))
        store.close()
        assertEquals(anchor, openLease(store).loadReadingAnchor(CHAT_PERSONAL))
    }

    @Test
    fun readingAnchorSurvivesReopenAndStaysScopedToAccountWorkspaceAndThread() = runTest {
        val directory = temporary.newFolder()
        val anchor = ConversationAnchor(HISTORY_LAST_EVENT, -27f)
        val original = cache(directory)
        openLease(original).saveReadingAnchor(CHAT_PERSONAL, anchor)
        original.close()

        val reopened = cache(directory)
        val actual =
            openLease(reopened, identity.copy(userId = "other-user"))
                .loadReadingAnchor(CHAT_PERSONAL)
        assertNull(actual)
        val result =
            openLease(reopened, identity.copy(workspaceId = "other-workspace"))
                .loadReadingAnchor(CHAT_PERSONAL)
        assertNull(result)
        val lease = openLease(reopened, identity.copy(sessionId = "renewed"))
        assertNull(lease.loadReadingAnchor(CHAT_IN_PROJECT))
        assertEquals(anchor, lease.loadReadingAnchor(CHAT_PERSONAL))
        lease.saveReadingAnchor(CHAT_PERSONAL, null)
        assertNull(lease.loadReadingAnchor(CHAT_PERSONAL))
    }

    @Test
    fun interruptedSignedHistoryArchiveRecoversAndHonorsRetryAfter() = runChatApiTest { fixture ->
        val archiveBody = "${historyEventWire()}\n"
        fixture.stubSnapshot()
        fixture.historyArchive = {
            MockResponse()
                .setBody(archiveBody)
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        }
        val snapshotStarts = mutableListOf<Long>()
        val service =
            object : ConversationHistoryService by fixture.service.conversation {
                override suspend fun historySnapshot(threadId: String): HistorySnapshot {
                    snapshotStarts += testScheduler.currentTime
                    return fixture.service.conversation.historySnapshot(threadId)
                }
            }
        withHistoryModel(service, lease = openLease(scope = fixture.identity)) { model, lease ->
            suspend fun awaitFailure(expected: Int) =
                model.uiState
                    .first {
                        it.phase != HistoryPhase.Loading || it.consecutiveReadFailures >= expected
                    }
                    .also {
                        assertEquals(HistoryPhase.Loading, it.phase)
                        assertEquals(expected, it.consecutiveReadFailures)
                    }

            model.openVisit()
            assertNull(awaitFailure(1).transcript)

            fixture.historyArchive = { httpStatusResponse(429, "12") }
            advanceAndRun(3_000)
            awaitFailure(2)

            fixture.historyArchive = { httpStatusResponse(503, "-1") }
            advanceTimeBy(11_999)
            assertEquals(listOf(0L, 3_000L), snapshotStarts)
            advanceAndRun(1)
            awaitFailure(3)

            fixture.historyArchive = { MockResponse().setBody(archiveBody) }
            advanceTimeBy(2_999)
            assertEquals(listOf(0L, 3_000L, 15_000L), snapshotStarts)
            advanceAndRun(1)
            val loaded = model.uiState.first { it.phase != HistoryPhase.Loading }
            assertEquals(HistoryPhase.Ready, loaded.phase)
            assertEquals(0, loaded.consecutiveReadFailures)
            assertEquals(HISTORY_LAST_EVENT, loaded.transcript?.messages?.single()?.id)
            assertEquals(listOf(0L, 3_000L, 15_000L, 18_000L), snapshotStarts)
            val expectedCursor = Cursor(HISTORY_LAST_EVENT, 37)
            assertEquals(expectedCursor, lease.loadHistory(CHAT_PERSONAL)?.checkpoint?.cursor)
        }
    }

    @Test
    fun actualGzipNdjsonTransportAndCanonicalPairedTailDoNotLeakApiCredentials() =
        runChatApiTest { fixture ->
            val wire = historyEventWire()
            fixture.stubSnapshot()
            fixture.historyArchive = {
                val compressed = Buffer()
                GzipSink(compressed).buffer().use { it.writeUtf8("$wire\n") }
                MockResponse().setHeader("Content-Encoding", "gzip").setBody(compressed)
            }
            val result =
                ConversationHistorySync(fixture.service.conversation)
                    .synchronize(CHAT_PERSONAL, null)
            assertEquals(listOf(HISTORY_LAST_EVENT), result.rows.map { it.id })
            assertEquals(Cursor(HISTORY_LAST_EVENT, 37), result.cursor)
            val requests = List(4) { fixture.server.requireRequest() }
            val signed = requests.single { it.path == "/history-archive" }
            assertNull(signed.getHeader("Authorization"))
            assertNull(signed.getHeader("X-Client-Type"))
            val tails = requests.filter {
                it.requestUrl?.encodedPath?.endsWith("/event-rows") == true
            }
            assertEquals(2, tails.size)
            assertTrue(
                tails.all {
                    it.requestUrl!!.queryParameter("sinceEventId") == HISTORY_LAST_EVENT &&
                        it.requestUrl!!.queryParameter("sinceSeqId") == "37"
                },
            )
            assertEquals(0, fixture.readRequests.get())
            fixture.historyArchive = { MockResponse().setBody(wire) }
            assertThrows(ApiFailure.IncompatibleResponse::class.java) {
                runBlocking {
                    ConversationHistorySync(fixture.service.conversation)
                        .synchronize(CHAT_PERSONAL, null)
                }
            }
        }

    @Test
    fun largeUnicodeHistoryRowStreamsAndReopensWithoutCursorWindowLimits() =
        runChatApiTest { fixture ->
            val content = "界".repeat(800_000)
            val wire = replyEventWire(text = content)
            fixture.stubSnapshot()
            fixture.historyArchive = { MockResponse().setBody("$wire\n") }
            val checkpoint =
                ConversationHistorySync(fixture.service.conversation)
                    .synchronize(CHAT_PERSONAL, null)
            val root = temporary.newFolder()
            val first = cache(root)
            openLease(first, fixture.identity).saveHistory(checkpoint, 100)
            first.close()
            val restored =
                checkNotNull(openLease(cache(root), fixture.identity).loadHistory(CHAT_PERSONAL))
            val actual = projectHistory(restored.checkpoint).messages.single().blocks.single().text
            assertEquals(content, actual)
        }

    @Test
    fun missingSnapshotStartsAtZeroButMissingConversationNeverDoes() = runTest {
        val service = TestHistoryService()
        val result = ConversationHistorySync(service).synchronize(CHAT_PERSONAL, null)
        assertEquals(listOf(Cursor(), Cursor(HISTORY_LAST_EVENT, 37)), service.requested)
        assertEquals(37L, result.cursor.seqId)
        assertEquals(0, service.markCount)
        service.threadStatus = 404
        val before = service.requested.size
        try {
            ConversationHistorySync(service).synchronize(CHAT_PERSONAL, null)
            fail("Missing conversation must fail")
        } catch (error: ApiFailure.Http) {
            assertEquals(404, error.status)
        }
        assertEquals(before, service.requested.size)
    }

    @Test
    fun expiredCachedCursorRebuildsOnceAndMalformedProgressDoesNotPublishPartialHistory() =
        runTest {
            val service = TestHistoryService()
            var expired = true
            val readSingle = singlePageRowsRead { row(thread = it) }
            service.rowsRead = { id, cursor ->
                if (expired) {
                    expired = false
                    throw httpError(410)
                }
                readSingle(id, cursor)
            }
            val sync = ConversationHistorySync(service)
            assertTrue(sync.synchronize(CHAT_PERSONAL, checkpoint()).replaced)
            service.rowsRead = { _, _ -> throw httpError(410) }
            assertIncompatible("An immediately expired snapshot is invalid") {
                sync.synchronize(CHAT_PERSONAL, null)
            }
            service.rowsRead = { _, cursor -> HistoryPage(emptyList(), cursor, true) }
            assertIncompatible("No-progress page must fail") {
                sync.synchronize(CHAT_PERSONAL, checkpoint())
            }
            service.rowsRead = { _, _ -> historyPage(row(thread = CHAT_IN_PROJECT)) }
            assertIncompatible("Wrong-thread data must fail") {
                sync.synchronize(CHAT_PERSONAL, null)
            }
        }

    @Test
    fun historyUsesRealDiskReopenAndRetiredWorkspaceCannotReadIt() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val lease = openLease(store)
        val events =
            listOf(row(type = "run.failed", payload = """{"error":"private diagnostic"}"""))
        val value = Checkpoint(CHAT_PERSONAL, events, Cursor(HISTORY_LAST_EVENT, 37))
        lease.saveHistory(value, 100)
        assertEquals(value.rows, lease.loadHistory(CHAT_PERSONAL)!!.checkpoint.rows)
        store.close()
        val reopened = cache(root)
        val current = openLease(reopened, identity.copy(sessionId = "renewed"))
        assertEquals(value, current.loadHistory(CHAT_PERSONAL)!!.checkpoint)
        assertNull(
            openLease(reopened, identity.copy(userId = "another")).loadHistory(CHAT_PERSONAL),
        )
        expectFailure<kotlinx.coroutines.CancellationException>("Retired lease cannot write") {
            current.saveHistory(value, 200)
        }
        val actual =
            openLease(reopened, identity.copy(authorizationScope = "changed"))
                .loadHistory(CHAT_PERSONAL)
        assertNull(actual)
    }

    @Test
    fun exactReceiptsReuseCommittedRowsAndRequireReloadAfterARebuiltPrefix() = runTest {
        val lease = openLease()
        val incoming = checkpoint().copy(replaced = true)
        val matching = checkNotNull(lease.saveHistory(incoming, 100))
        assertSame(incoming.rows, matching.checkpoint.rows)
        assertFalse(matching.checkpoint.replaced)
        assertEquals(100L, matching.confirmedAt)

        val addition = row(id = "another-event", seq = 38)
        val newer =
            matching.checkpoint.copy(
                rows = incoming.rows + addition,
                cursor = Cursor(addition.id, addition.seqId),
            )
        val append = checkNotNull(lease.saveHistory(newer, 200, matching))
        assertSame(newer.rows, append.checkpoint.rows)

        val archived = row(id = "archived-event", seq = 36)
        val rebuilt = newer.copy(rows = listOf(archived) + newer.rows, replaced = true)
        lease.saveWarmedHistory(rebuilt, 200, lease.warmBaselineFor(CHAT_PERSONAL)) { null }
        val adopted = checkNotNull(lease.loadHistory(CHAT_PERSONAL))
        assertEquals(rebuilt.copy(replaced = false), adopted.checkpoint)
        assertEquals(200L, adopted.confirmedAt)

        val tail = row(id = "tail-event", seq = 39)
        val staleAppend = newer.copy(rows = newer.rows + tail, cursor = Cursor(tail.id, tail.seqId))
        assertNull(lease.saveHistory(staleAppend, 300, append))
        val persisted = checkNotNull(lease.loadHistory(CHAT_PERSONAL))
        assertEquals(rebuilt.rows + tail, persisted.checkpoint.rows)
    }

    @Test
    fun roomHistoryPreservesOrderedRowsAcrossBatches() = runTest {
        val lease = openLease()
        fun rows(range: IntRange) = range.map { row(id = "event-$it", seq = 2L * it) }
        fun checkpoint(rows: List<HistoryEvent>, replaced: Boolean = false) =
            Checkpoint(CHAT_PERSONAL, rows, Cursor(rows.last().id, rows.last().seqId), replaced)

        val initial = checkpoint(rows(1..256), replaced = true)
        lease.saveHistory(initial, 100)
        val loaded = checkNotNull(lease.loadHistory(CHAT_PERSONAL))
        assertEquals(initial.copy(replaced = false), loaded.checkpoint)

        val appended = checkpoint(initial.rows + rows(257..385))
        lease.saveHistory(appended, 200, loaded)
        assertEquals(appended, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)

        val replacement = checkpoint(rows(300..555), replaced = true)
        lease.saveWarmedHistory(replacement, 300, lease.warmBaselineFor(CHAT_PERSONAL)) { null }
        val expected = replacement.copy(replaced = false)
        assertEquals(expected, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
    }

    @Test
    fun laterRoomWriteBatchFailureRollsBackRowsAndCursor() = runTest {
        val lease = openLease()
        val original = checkpoint()
        lease.saveHistory(original, 100)
        val rows = (38L..165L).map { row(id = "event-$it", seq = it) } + row(seq = 166)
        val incoming = Checkpoint(CHAT_PERSONAL, rows, Cursor(rows.last().id, 166))

        val failure = runCatching { lease.saveHistory(incoming, 200) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("UNIQUE constraint failed"))
        val saved = checkNotNull(lease.loadHistory(CHAT_PERSONAL))
        assertEquals(original, saved.checkpoint)
        assertEquals(100L, saved.confirmedAt)
    }

    @Test
    fun reopeningAdoptsThePrefixRebuiltByWarmingAtTheSameCursor() = runTest {
        val baseline = checkpoint()
        val archived = row(id = "archived-event", seq = 36)
        val warmed = baseline.copy(rows = listOf(archived) + baseline.rows, replaced = true)
        val service = TestHistoryService()
        val lease = openLease().apply { saveHistory(baseline, 100) }
        withHistoryModel(service, lease = lease) { model, _ ->
            val initial = model.openReady()
            model.openReady(CHAT_IN_PROJECT)
            lease.saveWarmedHistory(warmed, 200, lease.warmBaselineFor(CHAT_PERSONAL)) {
                model.state.thread?.id
            }

            model.open(thread())
            assertSame(initial.transcript, model.state.transcript)
            val published = model.awaitPhase(HistoryPhase.Ready)
            assertEquals(baseline.cursor, service.requested.last())
            assertNotSame(initial.transcript, published.transcript)
            assertEquals(warmed.rows.map { it.id }, published.transcript?.messages?.map { it.id })
            assertEquals(baseline.cursor, published.confirmation?.cursor)
        }
    }

    @Test
    fun anInFlightCatchUpPublishesTheNewerStoredCursor() = runTest {
        val receiptGate = SuspendGate()
        val baseline = checkpoint()
        val older = row(id = "older-event", seq = 38)
        val newer = row(id = "newer-event", seq = 39)
        val service =
            TestHistoryService().apply {
                rowsRead = { _, _ ->
                    receiptGate.hold()
                    historyPage(older)
                }
            }
        val lease = openLease().apply { saveHistory(baseline, 100) }
        withHistoryModel(service, lease = lease) { model, _ ->
            model.open(thread())
            receiptGate.started.await()
            val newRows = baseline.rows + listOf(older, newer)
            val stored = baseline.copy(rows = newRows, cursor = Cursor(newer.id, newer.seqId))
            lease.saveHistory(stored, 200)
            receiptGate.release.complete(Unit)
            val published = model.awaitPhase(HistoryPhase.Ready)
            assertEquals(stored.cursor, published.confirmation?.cursor)
            assertEquals(stored, model.checkpoint(CHAT_PERSONAL))
            assertEquals(stored, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
    }

    @Test
    fun heavyInactiveTimelinesAreEvictedAndReopenFromDisk() = runTest {
        val service =
            TestHistoryService().apply {
                rowsRead = singlePageRowsRead { id ->
                    val size = if (id == "oversized") 12_000 else 3_000
                    val payload = """{"content":"${"x".repeat(size)}"}"""
                    testHistoryEvent(thread = id, payload = payload)
                }
            }
        withHistoryModel(service, recentTimelineBudget = 24 * 1024L) { model, _ ->
            for (id in listOf("first", "second", "oversized")) model.openReady(id)
            model.open(thread("second"))
            assertNotNull(model.state.transcript)
            model.awaitPhase(HistoryPhase.Ready)

            model.open(thread("first"))
            assertNull(model.state.transcript)
            model.uiState.first { it.transcript != null }
            model.awaitPhase(HistoryPhase.Ready)

            model.open(thread("oversized"))
            assertNull(model.state.transcript)
            model.uiState.first { it.transcript != null }
        }
    }

    @Test
    fun failedDiskWriteKeepsConfirmedMessagesAndRetriesWithoutADataLossFallback() = runTest {
        val root = temporary.newFile()
        withHistoryModel(lease = openLease(cache(root))) { model, lease ->
            val unsaved = model.openReady()
            assertNull(lease.loadHistory(CHAT_PERSONAL))
            val actual = unsaved.transcript!!.messages.single().blocks.single().text
            assertEquals("**Native history** reply", actual)
            assertTrue(root.delete())
            assertTrue(root.mkdir())
            val repaired = model.refreshReady()
            assertEquals(unsaved.transcript, repaired.transcript)
            assertEquals(checkpoint().cursor, repaired.confirmation?.cursor)
            val expectedCursor = repaired.confirmation?.cursor
            assertEquals(expectedCursor, lease.loadHistory(CHAT_PERSONAL)?.checkpoint?.cursor)
        }
    }
}

private val HistoryModel.state: ConversationUiState
    get() = uiState.value

private fun ChatListApiFixture.stubSnapshot() {
    historySnapshot = {
        """{"url":"${server.url("/history-archive")}","expiresInSeconds":60,"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":37}"""
            .toJsonResponse()
    }
}

private suspend fun assertIncompatible(message: String, block: suspend () -> Unit) {
    expectFailure<ApiFailure.IncompatibleResponse>(message) { block() }
}

private suspend fun HistoryModel.refreshReady(): ConversationUiState {
    refresh()
    return awaitPhase(HistoryPhase.Ready)
}
