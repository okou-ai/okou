@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.IndicatorsThreadsValue as IndicatorValue
import ai.okou.android.api.httpError
import ai.okou.android.chat.ChatListFilter as Filter
import ai.okou.android.chat.ChatReadPhase as Phase
import ai.okou.android.chat.ChatRowAction as Action
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class ChatListWorkspaceIntegrationTest : ChatListWorkspaceTestFixture() {
    private suspend fun TestScope.verifyDiskHistoryCleared(
        service: TestChatBackend,
        clearedId: String,
        keptId: String,
        position: ConversationAnchor,
        settle: Boolean = false,
        exercise: suspend (ChatListModel) -> Unit,
    ) {
        val root = temporary.newFolder()
        testCache(root).useCache { disk ->
            withRefreshedModel(service, chatCache = disk, settle = settle) { model ->
                workspaceCache.saveHistory(historyCheckpoint(clearedId), 1234)
                workspaceCache.saveReadingAnchor(clearedId, position)
                workspaceCache.saveReadingAnchor(keptId, position)
                exercise(model)
            }
        }
        testCache(root).withLease {
            assertNull(it.loadHistory(clearedId))
            assertNull(it.loadReadingAnchor(clearedId))
            assertEquals(position, it.loadReadingAnchor(keptId))
        }
    }

    @Test
    fun remoteAndLocalDeletionsClearTheOpenChatAndItsPosition() = runTest {
        for (localRequest in listOf(false, true)) {
            var snapshot: ChatSnapshot? = null
            var deletion: String? = null
            val response = gate()
            val service =
                Service().apply {
                    detailRead = { ThreadDetail(null) }
                    historyRowsRead = { _, cursor -> HistoryPage(emptyList(), cursor, false) }
                    chatSnapshotRead = { snapshot ?: EmptyChatSnapshot }
                    chatArchiveRead = { ChatArchive(emptyList()) }
                    eventsRead = { since ->
                        when {
                            since == null -> page()
                            since == 17L && snapshot != null -> throw httpError(410)
                            since < 19 -> page(listOfNotNull(deletion))
                            else -> EmptyChatEvents
                        }
                    }
                    deleteWrite = { _, eventId ->
                        deletion = deletedEvent(19, eventId)
                        response.await()
                    }
                }
            val position = ConversationAnchor("event", 24f)
            verifyDiskHistoryCleared(
                service,
                CHAT_PERSONAL,
                CHAT_IN_PROJECT,
                position,
                settle = true,
            ) { model ->
                workspaceHistory.open(model.singleThread)
                assertNotNull(
                    workspaceHistory.uiState.first { it.phase == HistoryPhase.Ready }.transcript,
                )
                assertEquals(position, workspaceHistory.restoreReadingAnchor(CHAT_PERSONAL))
                completeOnExit(response) {
                    if (localRequest) {
                        runRowAction(model, Action.Delete)
                        assertNotNull(deletion)
                    } else {
                        // A snapshot omits hidden chats without revoking access.
                        snapshot = chatSnapshot()
                        refreshList(model, settle = true)
                        assertTrue(model.state.threads.isEmpty())
                        deletion = deletedEvent(19, CHAT_PROJECT)
                    }
                    assertNotNull(workspaceHistory.uiState.value.transcript)
                    assertEquals(position, workspaceHistory.restoreReadingAnchor(CHAT_PERSONAL))
                    refreshList(model, settle = true)
                    assertTrue(model.state.threads.isEmpty())
                    assertNull(workspaceHistory.uiState.value.transcript)
                    assertNull(workspaceHistory.restoreReadingAnchor(CHAT_PERSONAL))
                }
                advanceUntilIdle()
            }
        }
    }

    @Test
    fun aHeldDetailDoesNotBlockTheListOrIndicatorsAndAMissingChatKeepsItsOwnFailure() {
        val detail = deferred<ThreadDetail>()
        refreshedModelTest(
            settle = true,
            setup = {
                detailRead = { detail.await() }
                historySnapshotRead = { throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND") }
                historyRowsRead = { _, cursor -> HistoryPage(emptyList(), cursor, false) }
            },
        ) { service, model ->
            workspaceHistory.open(model.singleThread)
            workspaceHistory.uiState.first { it.phase == HistoryPhase.Ready }
            service.listRead = { page(renamedEvent(18, "Updated")) }
            service.statusRead = { EmptyIndicators }
            refreshList(model)
            refreshIndicators(model, settle = true)
            assertEquals("Updated", model.singleThread.title)
            assertEquals(EmptyIndicators, model.state.indicators)
            assertEquals(Phase.Loading, workspaceHistory.uiState.value.detailPhase)

            reject(detail, httpError(404, "CHAT_THREAD_NOT_FOUND"), settle = true)
            assertEquals(HistoryPhase.Missing, workspaceHistory.uiState.value.phase)
            assertNull(workspaceHistory.uiState.value.transcript)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
        }
    }

    @Test
    fun sendToMostRecentChatRollsBackToNewerActivityAndRetriesWithTheSameSortId() =
        refreshedModelTest(settle = true) { service, list ->
            val firstPost = deferred<SendRequestVariant1>()
            val response = gate()
            val delivery =
                object : FakeDraftComposerService() {
                    override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                        if (firstPost.complete(request)) response.await()
                        return super.sendInput(request)
                    }
                }
            val journal =
                ComposerJournalStore(
                    ApplicationProvider.getApplicationContext(),
                    temporary.newFolder(),
                    StandardTestDispatcher(testScheduler),
                )
            val owner = ViewModelStore()
            try {
                val composer = owner.testModel {
                    ChatComposerModel(
                        delivery,
                        journal,
                        identity,
                        authorized = { true },
                        onFailure = { throw it },
                        accepted = chatModels::refreshAfterSend,
                        sendActions = list.composerSendActions(),
                    )
                }
                val target = ComposerTarget(threadId = CHAT_PERSONAL)
                fun message() = composer.uiState.value.messagesFor(CHAT_PERSONAL).single()
                settleAfter { composer.open(target) }
                composer.edit(target, "Follow up")
                composer.send(target)
                assertTrue(message().sending)
                assertEquals("", composer.uiState.value.entry(target).text)
                val sortId = checkNotNull(firstPost.await().chatThreadSortEventId)

                service.listRead = { page(laterChatEvent()) }
                refreshList(list, settle = true)
                assertEquals(CHAT_IN_PROJECT, list.state.confirmedThreads.first().id)
                assertEquals(bothChats, list.state.threadIds())
                assertTrue(message().sending)

                service.listRead = { EmptyChatEvents }
                reject(response, httpError(422), settle = true)
                assertEquals(bothChats.reversed(), list.state.threadIds())
                val rejected = message()
                assertEquals(TextDisposition.Rejected, rejected.disposition)
                assertEquals("Follow up", rejected.text)

                settleAfter { composer.retryRejectedSend(CHAT_PERSONAL, rejected.eventId) }
                assertEquals(TextDisposition.Accepted, message().disposition)
                assertEquals(bothChats, list.state.threadIds())
                service.listRead = { page(chatEventWire(sortId, 19, kind = "sort_touched")) }
                refreshList(list, settle = true)
                assertEquals(bothChats.reversed(), list.state.threadIds())
                assertEquals(rejected.eventId, message().eventId)
            } finally {
                response.cancel()
                runStep { owner.clear() }
                journal.close()
            }
        }

    @Test
    fun sendReceiptKeepsActivityUntilTheSortEventOrAnExplicitReconciliation(): Unit =
        refreshedModelTest(
            settle = true,
            setup = { listRead = { page(chatEventWire(), laterChatEvent()) } },
        ) { service, model ->
            val baseline = model.state.threadIds()
            assertEquals(listOf(CHAT_IN_PROJECT, CHAT_PERSONAL), baseline)
            val older = gate()
            val afterSend = gate()
            var reads = 0
            service.listRead = {
                if (++reads == 1) older.await() else afterSend.await()
                EmptyChatEvents
            }
            model.showOutgoingActivity(CHAT_PERSONAL, SortEventId)
            assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            refreshList(model)
            model.acknowledgeOutgoingActivity(SortEventId)
            chatModels.refreshAfterSend(CHAT_PERSONAL)
            release(older)
            assertEquals(2, reads)
            assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            release(afterSend, settle = true)
            assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            refreshAll(model, settle = true)
            assertEquals(baseline, model.state.threadIds())
            model.showOutgoingActivity(CHAT_PERSONAL, SortEventId)
            assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            model.refreshAfterSendFailure(SortEventId, rejected = true)
            assertEquals(baseline, model.state.threadIds())
            advanceUntilIdle()
            model.showOutgoingActivity(CHAT_PERSONAL, SortEventId)
            settleAfter { model.refreshAfterSendFailure(SortEventId, rejected = false) }
            assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            service.listRead = {
                page(chatEventWire(id = SortEventId, seq = 19, kind = "sort_touched"))
            }
            refreshList(model, settle = true)
            // The matching event is authoritative even when its server position differs.
            assertEquals(baseline, model.state.threadIds())
            model.showOutgoingActivity(CHAT_PERSONAL, SortEventId)
            assertEquals(baseline, model.state.threadIds())
        }

    @Test
    fun delayedMissingChatReceiptReachesTheReplacementAfterTheOlderEditorDetaches() {
        val detail = deferred<ThreadDetail>()
        val started = gate()
        refreshedModelTest({
            detailRead = {
                started.signalAndAwait { detail.await() }
            }
        }) { _, chats ->
            val store =
                ComposerJournalStore(
                    ApplicationProvider.getApplicationContext(),
                    temporary.newFolder(),
                    StandardTestDispatcher(testScheduler),
                )
            val old = ViewModelStore()
            val replacement = ViewModelStore()
            val target = ComposerTarget(projectId = CHAT_PROJECT)
            val thread = ComposerTarget(threadId = CHAT_IN_PROJECT)
            val journal =
                ComposerJournal(
                    format = 3,
                    entries = mapOf(target.key to ComposerEntry(createdThreadId = CHAT_IN_PROJECT)),
                    drafts = mapOf(thread.key to EditableComposerDraft("Keep the follow-up")),
                )
            fun attach(owner: ViewModelStore) =
                ChatComposerModel(
                        null,
                        store,
                        identity,
                        { true },
                        {},
                        {},
                        sendActions = chats.composerSendActions(),
                    )
                    .also { owner.put("composer", it) }
            try {
                store.persist(identity, journal).await()
                attach(old)
                started.await()
                val current = attach(replacement)
                runStep { old.clear() }
                assertEquals(CHAT_IN_PROJECT, current.uiState.value.entry(target).createdThreadId)
                assertEquals(CHAT_IN_PROJECT, chats.state.acceptedNewChats.single().threadId)
                reject(detail, httpError(404))
                assertTrue(chats.state.acceptedNewChats.isEmpty())
                assertNull(current.uiState.value.entry(target).createdThreadId)
                val restored = store.load(identity).journal
                assertNull(restored.entries[target.key]?.createdThreadId)
                assertEquals("Keep the follow-up", restored.drafts.getValue(thread.key).text)
            } finally {
                old.clear()
                replacement.clear()
                store.close()
            }
        }
    }

    @Test
    fun replacementDuringDetailReadRechecksAnUnmatchedAcceptedChat() = runTest {
        val previousDetail = deferred<ThreadDetail>()
        val replacementDetail = deferred<ThreadDetail>()
        val preview = ProvisionalChat(CHAT_IN_PROJECT, CHAT_PROJECT)
        var replacement: ChatSnapshot? = null
        var detailReads = 0
        val service =
            Service().apply {
                chatSnapshotRead = { replacement ?: EmptyChatSnapshot }
                chatArchiveRead = { ChatArchive(emptyList()) }
                eventsRead = { since ->
                    when (since) {
                        null -> page()
                        17L -> throw httpError(410)
                        40L -> EmptyChatEvents
                        else -> error("Unexpected cursor $since")
                    }
                }
                detailRead = { threadId ->
                    assertEquals(preview.threadId, threadId)
                    if (++detailReads == 1) previousDetail.await() else replacementDetail.await()
                }
            }
        val position = ConversationAnchor(HISTORY_LAST_EVENT, 12f)
        verifyDiskHistoryCleared(service, preview.threadId, CHAT_PERSONAL, position) { model ->
            assertEquals(listOf(CHAT_PERSONAL), model.state.threadIds())
            val id = preview.threadId
            runStep { model.retainAcceptedNewChats(listOf(preview), restored = true) }
            assertEquals(1, detailReads)
            replacement = chatSnapshot(seqId = 40)
            refreshList(model)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertTrue(model.state.threads.isEmpty())
            assertEquals(listOf(preview), model.state.acceptedNewChats)
            assertEquals(1, detailReads)
            complete(previousDetail, ThreadDetail(null))
            assertEquals(listOf(preview), model.state.acceptedNewChats)
            assertEquals(2, detailReads)
            assertNotNull(workspaceCache.loadHistory(id))
            assertEquals(position, workspaceHistory.restoreReadingAnchor(id))
            reject(replacementDetail, httpError(404))
            assertTrue(model.state.acceptedNewChats.isEmpty())
            assertNull(workspaceHistory.restoreReadingAnchor(id))
        }
    }

    @Test
    fun aNewerDetailCheckSupersedesOnlyAnOlderDetailDenial() {
        val started = gate()
        val response = deferred<ThreadDetail>()
        catchUpModelTest({
            detailRead = {
                if (started.complete(Unit)) response.await() else ThreadDetail(null)
            }
        }) { _, model ->
            val id = CHAT_IN_PROJECT
            val history = historyCheckpoint(id)
            workspaceCache.saveHistory(history, 1234)
            val warming = workspaceCache.warmBaselineFor(id)
            val earlier = async { model.acceptedChatIsMissing(id) }
            started.await()
            assertEquals(false, model.acceptedChatIsMissing(id))
            response.completeExceptionally(httpError(404))
            assertNull(earlier.await())
            assertEquals(history, workspaceCache.loadHistory(id)?.checkpoint)
            workspaceHistory.denyWarmRead(warming)
            assertNull(workspaceCache.loadHistory(id))
        }
    }

    @Test
    fun acceptedChatMissingCheckHandlesDeletion403AndServiceFailure() {
        var status = 503
        catchUpModelTest(setup = { detailRead = { throw httpError(status) } }) { _, model ->
            val id = CHAT_IN_PROJECT
            val history = historyCheckpoint(id)
            workspaceCache.saveHistory(history, 1234)
            assertNull(model.acceptedChatIsMissing(id))
            assertEquals(history, workspaceCache.loadHistory(id)?.checkpoint)
            status = 403
            // Forbidden revokes cached content without proving that the chat was deleted.
            assertNull(model.acceptedChatIsMissing(id))
            advanceUntilIdle()
            assertNull(workspaceCache.loadHistory(id))
            status = 404
            workspaceCache.saveHistory(history, 1234)
            // forgetDeletedHistory registers the running removal synchronously before yielding IO.
            workspaceHistory.forgetDeletedHistory(id)
            val missing =
                async(start = CoroutineStart.UNDISPATCHED) { model.acceptedChatIsMissing(id) }
            assertEquals(true, missing.await())
            advanceUntilIdle()
            assertNull(workspaceCache.loadHistory(id))
        }
    }

    @Test
    fun detailAccessSupersessionRespectsDeletionBoundaries() {
        val details = RequestQueue<ThreadDetail>()
        val histories = RequestQueue<HistoryPage>()
        catchUpModelTest({
            detailRead = { details.next() }
            historyRowsRead = { _, _ -> histories.next() }
        }) { source, model ->
            val id = CHAT_IN_PROJECT
            val history = historyCheckpoint(id)
            val sync = ConversationHistorySync(source, UnconfinedTestDispatcher(testScheduler))
            fun asyncMissing(undispatched: Boolean = true) =
                async(
                    start =
                        if (undispatched) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT,
                ) {
                    model.acceptedChatIsMissing(id)
                }
            // A newer detail 200 started during an active deletion supersedes an older detail 404.
            val (s1, r1) = details.enqueue()
            val (s2, r2) = details.enqueue()
            workspaceHistory.forgetDeletedHistory(id)
            val olderDuringDelete = asyncMissing()
            val newerDuringDelete = asyncMissing()
            s1.await()
            s2.await()
            r2.complete(ThreadDetail(null))
            assertEquals(false, newerDuringDelete.await())
            r1.completeExceptionally(httpError(404))
            assertNull(olderDuringDelete.await())
            advanceUntilIdle()
            // A newer background history 200 started during an active deletion also supersedes
            // an older detail 404.
            val (ds, dr) = details.enqueue()
            val (hs, hr) = histories.enqueue()
            workspaceHistory.forgetDeletedHistory(id)
            val detailBeforeHistory = asyncMissing()
            val newerHistoryDuringDelete =
                async(start = CoroutineStart.UNDISPATCHED) {
                    workspaceHistory.readBackgroundHistory(id, sync, cached = history)
                }
            ds.await()
            hs.await()
            hr.complete(HistoryPage(emptyList(), history.cursor, false))
            assertEquals(history, newerHistoryDuringDelete.await())
            dr.completeExceptionally(httpError(404))
            assertNull(detailBeforeHistory.await())
            advanceUntilIdle()
            // Stale pre-deletion detail and history 200s retired by a later deletion cannot
            // suppress a 404.
            val (stale404S, stale404R) = details.enqueue()
            val (stale200S, stale200R) = details.enqueue()
            val (staleHistS, staleHistR) = histories.enqueue()
            val beforeDelete404 = asyncMissing(undispatched = false)
            stale404S.await()
            val beforeDelete200 = asyncMissing(undispatched = false)
            stale200S.await()
            val beforeDeleteHistory = async {
                workspaceHistory.readBackgroundHistory(id, sync, cached = history)
            }
            staleHistS.await()
            workspaceHistory.forgetDeletedHistory(id)
            stale200R.complete(ThreadDetail(null))
            assertEquals(false, beforeDelete200.await())
            staleHistR.complete(HistoryPage(emptyList(), history.cursor, false))
            assertEquals(history, beforeDeleteHistory.await())
            stale404R.completeExceptionally(httpError(404))
            assertEquals(true, beforeDelete404.await())
            advanceUntilIdle()
            // Foreground history confirmation still supersedes an older in-flight detail 404.
            val (fgS, fgR) = details.enqueue()
            val beforeSaveHistory = asyncMissing(undispatched = false)
            fgS.await()
            workspaceCache.saveHistory(history, 1234)
            fgR.completeExceptionally(httpError(404))
            assertNull(beforeSaveHistory.await())
            assertEquals(history, workspaceCache.loadHistory(id)?.checkpoint)
        }
    }

    private inner class ReopenedChatService(private val applyUndo: Boolean = false) : Service() {
        private val reply = testHistoryEvent(type = "run.completed")
        val unread = mutableSetOf(CHAT_PERSONAL)
        var beforeIndicatorResponse: suspend () -> Unit = {}

        override suspend fun indicators() =
            Indicators(
                    unread.associateWith { IndicatorValue.UNREAD },
                    unread.associateWith { CHAT_DATE },
                )
                .also { beforeIndicatorResponse() }

        override suspend fun threadDetail(threadId: String) =
            detailRead?.invoke(threadId)
                ?: ThreadDetail(if (threadId in unread) null else CHAT_DATE)

        override suspend fun historySnapshot(threadId: String): Nothing =
            throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
            if (cursor.seqId < reply.seqId)
                HistoryPage(listOf(reply), HistoryCursor(reply.id, reply.seqId), false)
            else HistoryPage(emptyList(), cursor, false)

        override suspend fun markRead(threadId: String, throughEventId: String?): ReadState =
            readWrite?.invoke(threadId, throughEventId)
                ?: run {
                    unread.remove(threadId)
                    ReadState(CHAT_DATE)
                }

        override suspend fun markUnread(threadId: String): ReadState =
            unreadWrite?.invoke(threadId)
                ?: run {
                    if (applyUndo) unread.add(threadId)
                    throw lostResponse()
                }
    }

    private suspend fun TestScope.openAndDisplayPersonal(
        model: ChatListModel,
        settle: Boolean = true,
    ) = run {
        val history = workspaceHistory
        history.open(model.state.thread(CHAT_PERSONAL))
        val visit =
            checkNotNull(history.beginVisit(CHAT_PERSONAL, history.uiState.value.generation))
        advanceUntilIdle()
        visit.confirmDisplayed(checkNotNull(history.uiState.value.confirmation))
        if (settle) advanceUntilIdle() else runCurrent()
        visit
    }

    @Test
    fun reopeningAChatSettlesAnEarlierUnconfirmedUnreadUndo() =
        refreshedModelTest(ReopenedChatService(applyUndo = false), settle = true) { _, model ->
            model.selectFilter(Filter.Unread)
            runRowAction(model, Action.MarkRead, settle = true)
            undoRow(model, settle = true)
            val awaitingReadback = model.state
            assertFalse(awaitingReadback.isUnread(CHAT_PERSONAL))
            assertNull(awaitingReadback.rowUndo)
            assertTrue(awaitingReadback.hasRowActionFailures)
            assertEquals(HistoryReadState.Confirmed, openAndDisplayPersonal(model).readState.value)
            assertFalse(model.isUnread())
            assertNull(model.state.rowUndo)
        }

    @Test
    fun aConfirmedReadSupersedesUnreadUndoRegardlessOfReadbackOrder() = runTest {
        for (readbackFirst in listOf(true, false)) {
            val source = ReopenedChatService(applyUndo = true)
            source.unread.add(CHAT_IN_PROJECT)
            source.listRead = {
                page(
                    chatEventWire(),
                    chatEventWire(id = HISTORY_LAST_EVENT, seq = 18, thread = CHAT_IN_PROJECT),
                )
            }
            withRefreshedModel(source, settle = true) { model ->
                model.selectFilter(Filter.Unread)
                runRowAction(model, Action.MarkRead, settle = true)

                val readbackGate = SuspendGate()
                source.beforeIndicatorResponse = { readbackGate.hold() }
                assertTrue(model.undoRowAction(checkNotNull(model.state.rowUndo)))
                readbackGate.started.await()
                assertEquals(Action.MarkUnread, model.state.pendingRowActions[CHAT_PERSONAL])
                assertTrue(model.isUnread())
                if (readbackFirst) {
                    release(readbackGate.release, settle = true)
                    assertTrue(model.isUnread())
                    assertNull(model.state.rowUndo)
                }
                runRowAction(model, Action.MarkRead, CHAT_IN_PROJECT, settle = true)
                val otherUndo = checkNotNull(model.state.rowUndo)
                assertEquals(CHAT_IN_PROJECT, otherUndo.threadId)
                val actual = openAndDisplayPersonal(model).readState.value
                assertEquals(HistoryReadState.Confirmed, actual)
                if (!readbackFirst) release(readbackGate.release, settle = true)
                val settled = model.state
                settled.assertRowIdle()
                assertFalse(settled.isUnread(CHAT_PERSONAL))
                assertFalse(CHAT_PERSONAL in source.unread)
                assertSame(otherUndo, settled.rowUndo)
            }
        }
    }

    @Test
    fun undoWaitsForAnEarlierReadAndFinishesBeforeTheReopenedVisitMarksRead() {
        val displayedRead = gate()
        var reads = 0
        var inverseWrites = 0
        val source =
            ReopenedChatService().apply {
                detailRead = { ThreadDetail(null) }
                readWrite = { threadId, _ ->
                    if (++reads == 2) displayedRead.await()
                    unread.remove(threadId)
                    ReadState(CHAT_DATE)
                }
                unreadWrite = { threadId ->
                    inverseWrites++
                    unread.add(threadId)
                    ReadState(null)
                }
            }
        refreshedModelTest(source, settle = true) { _, model ->
            model.selectFilter(Filter.Unread)
            runRowAction(model, Action.MarkRead, settle = true)
            val offer = checkNotNull(model.state.rowUndo)
            val visit = openAndDisplayPersonal(model, settle = false)
            assertEquals(HistoryReadState.Pending, visit.readState.value)
            undoRow(model, offer)
            assertTrue(model.state.rowUndo?.isApplying == true)
            assertTrue(model.isUnread())
            val reopened = openAndDisplayPersonal(model, settle = false)
            assertEquals(2, reads)
            assertEquals(0, inverseWrites)
            release(displayedRead, settle = true)
            assertEquals(1, inverseWrites)
            assertNull(model.state.rowUndo)
            assertEquals(HistoryReadState.Confirmed, reopened.readState.value)
            assertFalse(model.isUnread())
            assertFalse(CHAT_PERSONAL in source.unread)
        }
    }

    @Test
    fun deleteReconcilesAcknowledgementRejectionLostResponseAndConcurrentDeletion() = runTest {
        for (status in listOf(204, 400, 404, null)) {
            var deletion: String? = null
            var readbackUnavailable = false
            val readbackGate = SuspendGate()
            val source =
                Service().apply {
                    detailRead = { ThreadDetail(null) }
                    historyRowsRead = { _, cursor -> HistoryPage(emptyList(), cursor, false) }
                    eventsRead = { since ->
                        if (deletion != null) readbackGate.hold()
                        when {
                            readbackUnavailable -> throw IOException("List readback unavailable")
                            since == null -> page()
                            since < 18 -> page(listOfNotNull(deletion))
                            else -> EmptyChatEvents
                        }
                    }
                    deleteWrite = { threadId, eventId ->
                        if (status != 400)
                            deletion =
                                deletedEvent(
                                    18,
                                    if (status == 404) AltEventId else eventId,
                                    threadId,
                                )
                        when (status) {
                            204 -> readbackUnavailable = true
                            null -> throw IOException("Unavailable response")
                            else -> throw httpError(status)
                        }
                    }
                }
            val cache = testCache()
            val position = ConversationAnchor("event", 24f)
            val history = historyCheckpoint(CHAT_PERSONAL)
            cache.withLease {
                it.saveReadingAnchor(CHAT_PERSONAL, position)
                it.saveHistory(history, 1234)
            }
            withRefreshedModel(source, chatCache = cache, settle = true) { model ->
                workspaceHistory.open(model.singleThread)
                workspaceHistory.uiState.first { it.phase == HistoryPhase.Ready }
                assertEquals(position, workspaceHistory.restoreAnchor())
                model.performRowAction(CHAT_PERSONAL, Action.Delete)
                if (status != 400) {
                    readbackGate.started.await()
                    completeOnExit(readbackGate.release) {
                        val expected = if (status == 204) null else position
                        assertEquals(expected, workspaceHistory.restoreAnchor())
                        assertEquals(
                            status == 204,
                            workspaceHistory.uiState.value.transcript == null,
                        )
                    }
                }
                advanceUntilIdle()
                val state = model.state
                assertEquals(status == 400, workspaceHistory.uiState.value.transcript != null)
                if (status == 204) {
                    assertEquals(Phase.Failed, state.listPhase)
                    readbackUnavailable = false
                }
                val expectedPos = if (status == 400) position else null
                assertEquals(expectedPos, workspaceHistory.restoreAnchor())
                state.assertRowIdle(checkUndo = true, checkFailed = false)
                if (status == 400) {
                    assertEquals(CHAT_PERSONAL, state.threads.single().id)
                    assertTrue(state.hasRowActionFailures)
                } else {
                    if (status == 204) assertTrue(state.threads.single().hidden == true)
                    else assertTrue(state.threads.isEmpty())
                    assertFalse(state.hasRowActionFailures)
                    refreshAll(model, settle = true)
                    assertTrue(model.state.threads.isEmpty())
                }
            }
            cache.withLease {
                assertEquals(
                    if (status == 400) position else null,
                    it.loadReadingAnchor(CHAT_PERSONAL),
                )
                assertEquals(
                    if (status == 400) history else null,
                    it.loadHistory(CHAT_PERSONAL)?.checkpoint,
                )
            }
        }
    }

    private inner class LostReadReceipt : Service() {
        init {
            statusRead = { EmptyIndicators }
        }

        var detail: suspend () -> ThreadDetail = { ThreadDetail(CHAT_DATE) }

        suspend fun holdNextDetail(start: () -> Unit): CompletableDeferred<ThreadDetail> {
            val started = gate()
            val held = deferred<ThreadDetail>()
            detail = {
                detail = { ThreadDetail(null) }
                started.signalAndAwait { held.await() }
            }
            start()
            started.await()
            return held
        }

        override suspend fun markUnread(threadId: String): ReadState = throw lostResponse()

        override suspend fun threadDetail(threadId: String) = detail()

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
            HistoryPage(emptyList(), cursor, false)
    }

    private suspend fun TestScope.checkCursorDenial(
        retained: Boolean,
        exercise: suspend (ChatListModel, LostReadReceipt) -> Unit,
    ) {
        val source = LostReadReceipt()
        withRefreshedModel(source) { model ->
            val chat = model.singleThread
            val checkpoint = historyCheckpoint(chat.id)
            workspaceCache.saveHistory(checkpoint, 1234)
            val position = ConversationAnchor(HISTORY_LAST_EVENT, 12f)
            workspaceCache.saveReadingAnchor(chat.id, position)
            workspaceHistory.open(chat)
            workspaceHistory.uiState.first {
                it.phase == HistoryPhase.Ready && it.detailPhase == Phase.Ready
            }
            assertEquals(position, workspaceHistory.restoreReadingAnchor(chat.id))
            settleAfter { exercise(model, source) }
            assertEquals(retained, workspaceHistory.uiState.value.transcript != null)
            assertEquals(
                if (retained) position else null,
                workspaceHistory.restoreReadingAnchor(chat.id),
            )
            assertEquals(
                if (retained) checkpoint else null,
                workspaceCache.loadHistory(chat.id)?.checkpoint,
            )
            assertEquals(
                if (retained) position else null,
                workspaceCache.loadReadingAnchor(chat.id),
            )
        }
    }

    @Test
    fun readCursorDenialsClearOrPreserveHistoryAcrossForegroundAndRetryRaces() = runTest {
        // Direct 404 from read-cursor check clears open history and position.
        checkCursorDenial(retained = false) { model, service ->
            service.detail = { throw httpError(404) }
            assertTrue(model.performRowAction(CHAT_PERSONAL, Action.MarkUnread))
        }
        // Late read-cursor 404 cannot erase a reconfirmed history.
        checkCursorDenial(retained = true) { model, service ->
            val held = service.holdNextDetail {
                assertTrue(model.performRowAction(CHAT_PERSONAL, Action.MarkUnread))
            }
            workspaceHistory.refresh()
            workspaceHistory.uiState.first { it.phase == HistoryPhase.Ready }
            held.completeExceptionally(httpError(404))
        }
        // Successful detail retry supersedes a read-cursor denial started during backoff.
        checkCursorDenial(retained = true) { model, service ->
            service.detail = { throw httpError(503) }
            runStep { workspaceHistory.invalidateDetail(CHAT_PERSONAL) }
            assertEquals(Phase.Loading, workspaceHistory.uiState.value.detailPhase)
            val held = service.holdNextDetail {
                assertTrue(model.performRowAction(CHAT_PERSONAL, Action.MarkUnread))
            }
            workspaceHistory.uiState.first { it.detailPhase == Phase.Ready }
            held.completeExceptionally(httpError(404))
        }
        // Newer read-cursor check supersedes an older foreground detail denial.
        checkCursorDenial(retained = true) { model, service ->
            val held = service.holdNextDetail { workspaceHistory.invalidateDetail(CHAT_PERSONAL) }
            assertEquals(Phase.Loading, workspaceHistory.uiState.value.detailPhase)
            runRowAction(model, Action.MarkUnread)
            assertFalse(model.isUnread(CHAT_PERSONAL))
            assertEquals(Phase.Ready, workspaceHistory.uiState.value.detailPhase)
            assertEquals(ThreadDetail(null), workspaceHistory.uiState.value.detail)
            held.completeExceptionally(httpError(403))
        }
        // Read-cursor check during backoff cannot hide a later detail denial.
        checkCursorDenial(retained = false) { model, service ->
            service.detail = { throw httpError(503) }
            runStep { workspaceHistory.invalidateDetail(CHAT_PERSONAL) }
            val held = service.holdNextDetail {
                assertTrue(model.performRowAction(CHAT_PERSONAL, Action.MarkUnread))
            }
            complete(held, ThreadDetail(null))
            assertEquals(Phase.Loading, workspaceHistory.uiState.value.detailPhase)
            service.detail = { throw httpError(403) }
        }
        // Another chat's detail success cannot hide the open chat's denial.
        checkCursorDenial(retained = false) { model, service ->
            val held = service.holdNextDetail { workspaceHistory.invalidateDetail(CHAT_PERSONAL) }
            assertEquals(false, model.acceptedChatIsMissing(CHAT_IN_PROJECT))
            assertEquals(Phase.Loading, workspaceHistory.uiState.value.detailPhase)
            held.completeExceptionally(httpError(403))
        }
    }

    @Test
    fun projectPersistenceAndHistoryWarmingUseInjectedWallClock() = runTest {
        var wallNow = 1_700_000_000_000L
        val service =
            object : Service() {
                override suspend fun projectSnapshot() =
                    ProjectSnapshotVariant1(
                        listOf(
                            ProjectSnapshotVariant1ProjectsItem(
                                CHAT_PROJECT,
                                "Research",
                                CHAT_DATE,
                                CHAT_DATE,
                                sortOrder = "a0",
                                archived = false,
                            ),
                        ),
                        null,
                        0,
                    )

                override suspend fun projectEvents(since: Long) = EmptyProjectEvents

                override suspend fun historyCatchUp(
                    cursors: Map<String, HistoryCursor>,
                ): HistoryBatch =
                    HistoryBatch(
                        mapOf(
                            CHAT_IN_PROJECT to
                                listOf(testHistoryEvent(thread = CHAT_IN_PROJECT, seq = 42)),
                        ),
                        emptyList(),
                    )
            }
        withCatchUpModel(service, wallMillis = { wallNow }) { model ->
            runStep { model.refresh() }
            assertEquals(1_700_000_000_000L, workspaceCache.loadProjects()?.confirmedAt)

            wallNow = 1_700_000_123_000L
            warming.warmThread(CHAT_IN_PROJECT)
            val actual = workspaceCache.loadHistory(CHAT_IN_PROJECT)?.confirmedAt
            assertEquals(1_700_000_123_000L, actual)
        }
    }
}
