@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.IndicatorsThreadsValue as IndicatorValue
import ai.okou.android.api.generated.ProjectEventsEventsItemKind as ProjectEventKind
import ai.okou.android.chat.ChatListFilter as Filter
import ai.okou.android.chat.ChatReadPhase as Phase
import ai.okou.android.chat.ChatRowAction as Action
import ai.okou.android.chat.ProjectCreatePhase as CreatePhase
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModelStore
import java.io.IOException
import java.net.ConnectException
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class ChatListModelTest : ChatListTestFixture() {
    @Test
    fun chatRenameOnlySendsTheNameStillShownOnTheActivePage() {
        val titles = mutableListOf<String>()
        refreshedModelTest({ renameWrite = { _, title, _ -> titles += title } }) { _, model ->
            val names = WorkspaceNamePresentation()
            names.manageChat(WorkspaceRenameTarget.Chat(CHAT_PERSONAL, false), restoreFocus = false)
            val management = names.editor as ChatManagement
            val title = model.singleThread.title.orEmpty()
            fun openRename() =
                RenameEditor(title).also {
                    management.page = ChatManagementPage.Rename(it)
                    it.field.input.setTextAndPlaceCursorAtEnd("Beta")
                }
            val first = openRename()
            val form = first.form(title, enabled = true)
            first.field.input.setTextAndPlaceCursorAtEnd("Gamma")
            runStep { names.submitRename(first, form, model) }
            assertEquals("Gamma", first.field.input.text.toString())

            first.field.input.setTextAndPlaceCursorAtEnd("Beta")
            management.page = ChatManagementPage.Actions
            val active = openRename()
            runStep { names.submitRename(first, form, model) }
            assertNull(first.submitted)
            assertTrue(titles.isEmpty())

            runStep { names.submitRename(active, active.form(title, enabled = true), model) }
            assertEquals(listOf("Beta"), titles)
            assertEquals("Beta", active.submitted?.name)
        }
    }

    @Test
    fun aFailedRenameAllowsANewSaveBeforeTheOriginalEventArrives() {
        val latest = gate()
        val writes = mutableListOf<String>()
        var reads = 0
        var tail = EmptyChatEvents
        refreshedModelTest({
            eventsRead = { since ->
                reads++
                if (since == null) page() else tail
            }
            renameWrite = { _, _, eventId ->
                writes += eventId
                if (writes.size == 1) throw httpError(503)
                latest.await()
            }
        }) { _, model ->
            val originalReads = reads
            val first = checkNotNull(renameThread(model, "First title"))
            val failed = model.state
            assertEquals("Personal chat", failed.threads.single().title)
            assertEquals(Action.Rename, failed.failedRowAction?.action)
            assertTrue(failed.pendingRowActions.isEmpty())
            assertEquals(originalReads, reads)
            assertEquals(listOf(first.eventId), writes)
            val second = checkNotNull(renameThread(model, "Second title"))
            assertNotEquals(first.eventId, second.eventId)
            assertEquals(listOf(first.eventId, second.eventId), writes)
            tail = page(renamedEvent(18, "First title", first.eventId))
            refreshList(model)
            val synced = model.state
            assertEquals("First title", synced.threads.single().title)
            assertNull(synced.confirmedRenameIds[CHAT_PERSONAL])
            assertEquals(Action.Rename, synced.pendingRowActions[CHAT_PERSONAL])
            release(latest)
            val accepted = model.state
            assertEquals("Second title", accepted.threads.single().title)
            assertEquals(second.eventId, accepted.confirmedRenameIds[CHAT_PERSONAL])
            assertNull(accepted.failedRowAction)
        }
    }

    @Test
    fun chatRenameKeepsItsReceiptUntilAnEarlierSnapshotReadFinishes() {
        val write = gate()
        val earlierRead = gate()
        val readback = gate()
        val initialRows = replayChats(checkpointOf(page()))
        val earlierSnapshot = chatSnapshot("https://fixture.test/earlier", HISTORY_LAST_EVENT, 18)
        val laterSnapshot = chatSnapshot("https://fixture.test/later", seqId(20), 20)
        var snapshotReads = 0
        var earlierTailRead = false
        settledModelTest({
            chatSnapshotRead = {
                when (++snapshotReads) {
                    1 -> EmptyChatSnapshot
                    2 -> earlierSnapshot
                    else -> readback.await().let { laterSnapshot }
                }
            }
            chatArchiveRead = { url ->
                val title =
                    if (url == earlierSnapshot.url) "Earlier remote title" else "Later title"
                ChatArchive(listOf(initialRows.single().copy(title = title)))
            }
            eventsRead = { since ->
                when {
                    since == null -> page()
                    since == 18L && !earlierTailRead -> {
                        earlierTailRead = true
                        earlierRead.await()
                        EmptyChatEvents
                    }
                    since == 20L -> EmptyChatEvents
                    else -> throw httpError(410)
                }
            }
            renameWrite = { _, _, _ -> write.await() }
        }) { _, model ->
            assertNotNull(model.renameThread(CHAT_PERSONAL, "Receipt title"))
            refreshList(model)
            assertTrue(earlierTailRead)
            release(write)
            assertEquals("Receipt title", model.singleThread.title)
            release(earlierRead)
            assertEquals("Receipt title", model.singleThread.title)
            assertEquals(Phase.Loading, model.state.listPhase)
            release(readback, settle = true)
            assertEquals("Later title", model.singleThread.title)
        }
    }

    @Test
    fun confirmedChatRenameKeepsANewerWritePendingOnLateRejection() {
        val firstResponse = gate()
        val secondResponse = gate()
        var event: String? = null
        settledModelTest({
            eventsRead = { since ->
                when {
                    since == null -> page()
                    since < 18 -> page(listOfNotNull(event))
                    else -> EmptyChatEvents
                }
            }
            renameWrite = { _, title, _ ->
                if (title == "First title") firstResponse.await() else secondResponse.await()
            }
        }) { _, model ->
            val first = checkNotNull(renameThread(model, "First title"))
            event = renamedEvent(18, first.name, first.eventId)
            refreshList(model, settle = true)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            val second = checkNotNull(renameThread(model, "Second title"))
            reject(firstResponse, httpError(400))
            val pending = model.state
            assertEquals(Action.Rename, pending.pendingRowActions[CHAT_PERSONAL])
            assertEquals(first.name, pending.threads.single().title)
            assertNull(pending.failedRowAction)
            release(secondResponse, settle = true)
            val confirmed = model.state
            assertEquals(second.eventId, confirmed.confirmedRenameIds[CHAT_PERSONAL])
            assertEquals(second.name, confirmed.threads.single().title)
            assertNull(confirmed.pendingRowActions[CHAT_PERSONAL])
        }
    }

    @Test
    fun sendOrderReconciliationSurvivesBackoffAndFailedReads() = runTest {
        val other = laterChatEvent()
        for (requestDuringBackoff in listOf(false, true)) {
            val service = Service().apply { listRead = { page(chatEventWire(), other) } }
            withRefreshedModel(service) { model ->
                val baseline = model.state.threadIds()
                assertEquals(listOf(CHAT_IN_PROJECT, CHAT_PERSONAL), baseline)
                model.showOutgoingActivity(CHAT_PERSONAL, SortEventId)
                model.acknowledgeOutgoingActivity(SortEventId)
                var reads = 0
                service.listRead = {
                    if (++reads == 1) throw httpError(503)
                    EmptyChatEvents
                }
                if (requestDuringBackoff) model.refreshList() else model.refresh()
                runCurrent()
                assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
                if (requestDuringBackoff) model.refresh()
                advanceTimeBy(2_999)
                assertEquals(1, reads)
                assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
                advanceAndRun(1)
                assertEquals(2, reads)
                assertEquals(baseline, model.state.threadIds())
                model.showOutgoingActivity(CHAT_PERSONAL, SortEventId)
                model.acknowledgeOutgoingActivity(SortEventId)
                refreshList(model)
                assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
                val held = gate()
                service.listRead = {
                    held.await()
                    EmptyChatEvents
                }
                refreshAll(model)
                model.showOutgoingActivity(CHAT_PERSONAL, SortEventId)
                release(held)
                assertEquals(CHAT_PERSONAL, model.state.threads.first().id)
            }
        }
    }

    @Test
    fun archiveReadbackUsesItsRetryAfterForTheNextListAttempt() =
        refreshedModelTest(ArchiveService()) { source, model ->
            val startedAt = testScheduler.currentTime
            val reads = mutableListOf<Long>()
            source.beforeEvents = {
                reads.add(testScheduler.currentTime - startedAt)
                when (reads.size) {
                    1 -> throw httpError(503, retryAfter = 30)
                    2 -> throw httpError(503, retryAfter = 1)
                    else -> Unit
                }
            }
            refreshList(model)
            assertEquals(listOf(0L), reads)
            advanceTimeBy(1_000)
            runRowAction(model, Action.Archive)
            assertEquals(listOf(0L, 1_000L), reads)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            assertAtBoundary(1_000, 2, 3) { reads.size }
            assertEquals(listOf(0L, 1_000L, 2_000L), reads)
            assertTrue(model.state.confirmedThread(CHAT_PERSONAL).archived)
            assertEquals(Phase.Ready, model.state.listPhase)
            advanceAndRun(28_000)
            assertEquals(listOf(0L, 1_000L, 2_000L), reads)
        }

    @Test
    fun restoredAcceptedChatWaitsForTheListWhenDetailConfirmsItExists() {
        val detail = deferred<ThreadDetail>()
        var detailReads = 0
        val preview = ProvisionalChat(CHAT_IN_PROJECT, CHAT_PROJECT)
        refreshedModelTest({
            detailRead = { threadId ->
                assertEquals(preview.threadId, threadId)
                if (++detailReads == 1) throw httpError(503)
                detail.await()
            }
        }) { service, model ->
            runStep { model.retainAcceptedNewChats(listOf(preview), restored = true) }
            assertEquals(listOf(preview), model.state.acceptedNewChats)
            service.listRead = { EmptyChatEvents }
            refreshList(model)
            refreshList(model)
            assertEquals(2, detailReads)
            complete(detail, ThreadDetail(null))
            assertEquals(listOf(preview), model.state.acceptedNewChats)
            service.listRead = {
                page(chatEventWire(id = HISTORY_LAST_EVENT, seq = 18, thread = preview.threadId))
            }
            refreshList(model)
            assertTrue(model.state.threads.any { it.id == preview.threadId })
            assertTrue(model.state.acceptedNewChats.isEmpty())
            assertEquals(2, detailReads)
        }
    }

    @Test
    fun createAndDeleteInOneCatchUpRetireTheAcceptedPreview() =
        refreshedModelTest(settle = true, setup = { listRead = { page(chatEventWire()) } }) {
            service,
            model ->
            val preview = ProvisionalChat(CHAT_IN_PROJECT, CHAT_PROJECT)
            model.retainAcceptedNewChats(listOf(preview))
            assertEquals(listOf(preview), model.state.acceptedNewChats)
            service.listRead = {
                page(
                    chatEventWire(id = AltEventId, seq = 18, thread = preview.threadId),
                    deletedEvent(19, "88888888-8888-4888-8888-888888888888", preview.threadId),
                )
            }
            refreshList(model, settle = true)
            assertEquals(listOf(CHAT_PERSONAL), model.state.threadIds())
            assertTrue(model.state.acceptedNewChats.isEmpty())
            // A receipt arriving after the canonical deletion cannot restore the preview.
            model.retainAcceptedNewChats(listOf(preview))
            assertTrue(model.state.acceptedNewChats.isEmpty())
        }

    @Test
    fun cachedConfirmedDataIsExplicitWhileFreshNetworkIsHeldOrOffline() = runTest {
        val cache = InMemoryChatListCache()
        val response = deferred<ChatEvents>()
        cache.save(checkpointOf(page()), 1234)
        val service =
            Service().apply {
                listRead = { response.await() }
                statusRead = { throw IOException("offline") }
            }
        withRefreshedModel(service, cache = cache) { model ->
            try {
                assertEquals(ChatListSource.Cache, model.state.source)
                assertEquals(1234L, model.state.confirmedAt)
                assertEquals("Personal chat", model.singleThread.title)
                val actual = chatListGroups(model.state).last().threads.single().title
                assertEquals("Personal chat", actual)
                reject(response, IOException("offline"), settle = true)
                assertEquals(Phase.Failed, model.state.listPhase)
                assertEquals(ChatListSource.Cache, model.state.source)
            } finally {
                response.complete(page())
            }
        }
    }

    @Test
    fun chatListModelIsCacheStaleUsesInjectedWallClockAndRejectsBackwardClockJumps() {
        val confirmedAt = 1_000_000L
        var now = confirmedAt
        catchUpModelTest(wallMillis = { now }) { _, model ->
            assertFalse(model.isCacheStale(confirmedAt))
            now = confirmedAt + ContentReadFreshnessMillis
            assertFalse(model.isCacheStale(confirmedAt))
            now = confirmedAt + ContentReadFreshnessMillis + 1L
            assertTrue(model.isCacheStale(confirmedAt))
            now = confirmedAt - 1L
            assertTrue(model.isCacheStale(confirmedAt))
        }
    }
}

private fun FakeChatListService.replaceExpiredList(row: ConfirmedChat) {
    chatSnapshotRead = { chatSnapshot(eventId = seqId(19), seqId = 19) }
    chatArchiveRead = { ChatArchive(listOf(row)) }
    eventsRead = { since ->
        if (since == 17L) throw httpError(410)
        EmptyChatEvents
    }
}

internal class ChatListUnreadModelTest : ChatListTestFixture() {
    @Test
    fun newerIndicatorsRetireTheCachedUnreadSnapshotAndLocalReadIntent() = runTest {
        val cache = InMemoryChatListCache()
        val initial = unreadIndicators()
        assertTrue(cache.saveUnread(CachedUnread(1_000_000L, initial.unreadAt)))
        val stale = deferred<Indicators>()
        val readback = deferred<Indicators>()
        var indicatorReads = 0
        var readWrites = 0
        val service =
            Service().apply {
                readWrite = { threadId, _ ->
                    assertEquals(CHAT_PERSONAL, threadId)
                    readWrites++
                    ReadState(CHAT_DATE)
                }
                statusRead = {
                    if (++indicatorReads == 1) stale.await() else readback.await()
                }
            }
        withRefreshedModel(service, cache = cache, wallMillis = { 1_010_000L }) { model ->
            runStep { model.selectFilter(Filter.Unread) }
            assertEquals(initial.unreadAt, model.state.displayUnreadAt)
            runRowAction(model, Action.MarkRead)
            assertEquals(1, readWrites)
            complete(stale, initial)
            assertFalse(model.isUnread())
            val newer = "2099-01-01T00:00:00.000Z"
            complete(readback, initial.copy(unreadAt = mapOf(CHAT_PERSONAL to newer)))
            assertEquals(newer, model.state.displayUnreadAt?.get(CHAT_PERSONAL))
            assertTrue(model.isUnread())
            assertTrue(model.state.readIntents.isEmpty())
            assertNull(model.state.cachedUnread)
        }
    }

    @Test
    fun explicitMarkUnreadStopsAndOverridesAutomaticReadCallbackWithoutHistoryModel() = runTest {
        val autoGate = gate()
        val stopped = mutableListOf<String>()
        val unreadWrites = mutableListOf<String>()
        var autoJob: Job? = null
        val service =
            Service().apply {
                statusRead = { unreadIndicators() }
                readWrite = { _, _ ->
                    autoGate.await()
                    ReadState(CHAT_DATE)
                }
                unreadWrite = { threadId ->
                    unreadWrites += threadId
                    ReadState(null)
                }
            }
        withRefreshedModel(
            service = service,
            automaticReadSubmission = { threadId -> autoJob?.takeIf { threadId == CHAT_PERSONAL } },
            stopAutomaticRead = { stopped += it },
        ) { model ->
            val boundary = HistoryReadBoundary(HISTORY_LAST_EVENT, 37, CHAT_DATE)
            assertTrue(model.state.canConfirmCachedRead(CHAT_PERSONAL, boundary))
            val releaseRead =
                checkNotNull(model.readMutations.projectAutomaticRead(CHAT_PERSONAL, boundary))
            assertFalse(model.isUnread())
            autoJob = async {
                try {
                    model.readMutations.acknowledgeDisplayedRead(CHAT_PERSONAL, boundary)
                } finally {
                    releaseRead()
                }
            }
            runCurrent()
            assertFalse(model.isUnread())
            runRowAction(model, Action.MarkUnread)
            assertEquals(listOf(CHAT_PERSONAL), stopped)
            assertTrue(model.isUnread())
            assertFalse(model.state.canConfirmCachedRead(CHAT_PERSONAL, boundary))
            assertTrue(unreadWrites.isEmpty())
            release(autoGate, settle = true)
            assertEquals(listOf(CHAT_PERSONAL), unreadWrites)
            assertTrue(model.isUnread())
        }
    }

    @Test
    fun replacingAnAutomaticReadRetiresOnlyTheUndoWhoseChatBecomesUnread() = runTest {
        val newer = "2026-11-13T00:01:00.000Z"
        val service =
            ArchiveService().apply {
                statusRead = { unreadIndicators() }
                readWrite = { _, _ -> ReadState(CHAT_DATE) }
            }
        withRefreshedModel(service, settle = true) { model ->
            runRowAction(model, Action.Archive, CHAT_IN_PROJECT, settle = true)
            val archive = checkNotNull(model.state.rowUndo)
            model.selectFilter(Filter.Unread)
            service.statusRead = { EmptyIndicators }
            settleAfter {
                assertTrue(
                    model.performRowAction(CHAT_PERSONAL, Action.MarkRead, fromConversation = true),
                )
            }
            val read = checkNotNull(model.state.conversationUndo)

            fun display(seq: Long, at: String) =
                checkNotNull(
                    model.projectAutomaticRead(
                        CHAT_PERSONAL,
                        HistoryReadBoundary(seqId(seq), seq, at),
                    ),
                )

            val releaseFirst = display(38, newer)
            service.statusRead = { unreadIndicators(at = newer) }
            refreshIndicators(model, settle = true)
            assertFalse(model.isUnread())
            assertSame(read, model.state.conversationUndo)

            // The replacement display no longer covers the latest unread reply.
            val releaseNext = display(37, CHAT_DATE)
            assertTrue(model.isUnread())
            assertNull(model.state.conversationUndo)
            releaseFirst()
            assertFalse(model.undoRowAction(read))
            releaseNext()

            service.statusRead = { EmptyIndicators }
            refreshIndicators(model, settle = true)
            assertFalse(model.isUnread())
            assertNull(model.state.conversationUndo)
            assertSame(archive, model.state.rowUndo)
            undoRow(model, archive, settle = true)
            assertFalse(model.state.thread(CHAT_IN_PROJECT).archived)
            assertFalse(model.state.hasRowActionFailures)
        }
    }

    @Test
    fun wallClockJumpDuringRefreshKeepsTheUnreadSnapshot() = runTest {
        val cache = InMemoryChatListCache()
        var now = 1_000_000L
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        val indicators = deferred<Indicators>()
        val service = Service().apply { statusRead = { indicators.await() } }
        assertTrue(cache.saveUnread(CachedUnread(now, unread)))
        withRefreshedModel(service, cache = cache, wallMillis = { now }) { model ->
            assertEquals(unread, model.state.displayUnreadAt)
            // Advance wall time without advancing the coroutine test clock.
            now += 3_600_000L
            refreshAll(model)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            assertEquals(unread, model.state.displayUnreadAt)
        }
    }

    @Test
    fun aDefinitiveUnreadUndoSettlesWhileIndicatorsAreStillRefreshing() = runTest {
        val unread = unreadIndicators()
        for (rejected in listOf(false, true)) {
            val receipt = deferred<ReadState>()
            val readback = deferred<Indicators>()
            val source =
                Service().apply {
                    statusRead = { unread }
                    readWrite = { _, _ -> ReadState(CHAT_DATE) }
                    unreadWrite = { receipt.await() }
                }
            withRefreshedModel(source, settle = true) { model ->
                model.selectFilter(Filter.Unread)
                source.statusRead = { EmptyIndicators }
                runRowAction(model, Action.MarkRead, settle = true)
                val offer = checkNotNull(model.state.rowUndo)
                source.statusRead = { readback.await() }
                undoRow(model, offer)
                val applying = model.state
                assertEquals(ChatUndoPhase.Applying, applying.rowUndo?.phase)
                assertTrue(applying.isUnread(CHAT_PERSONAL))
                assertFalse(CHAT_PERSONAL in checkNotNull(applying.indicators).unreadAt)
                if (rejected) reject(receipt, httpError(403))
                else complete(receipt, ReadState(null))
                val settled = model.state
                assertEquals(Phase.Loading, settled.indicatorsPhase)
                assertNull(settled.rowUndo)
                assertEquals(rejected, settled.rowActionFailures.singleOrNull()?.fromUndo == true)
                assertFalse(CHAT_PERSONAL in settled.pendingRowActions)
                assertEquals(!rejected, settled.isUnread(CHAT_PERSONAL))
                complete(readback, if (rejected) EmptyIndicators else unread, settle = true)
                assertEquals(!rejected, model.isUnread())
            }
        }
    }

    @Test
    fun anUnreadUndoWithALostResponseSettlesTheOriginalReadProjection() {
        val earlierReadback = deferred<Indicators>()
        val unread = unreadIndicators()
        settledModelTest({
            statusRead = { unread }
            readWrite = { _, _ -> ReadState(CHAT_DATE) }
            unreadWrite = {
                statusRead = { unread }
                throw lostResponse()
            }
        }) { source, model ->
            model.selectFilter(Filter.Unread)
            source.statusRead = { earlierReadback.await() }
            runRowAction(model, Action.MarkRead)
            undoRow(model)
            assertEquals(ChatUndoPhase.Applying, model.state.rowUndo?.phase)
            assertTrue(model.isUnread())
            complete(earlierReadback, EmptyIndicators, settle = true)
            assertNull(model.state.rowUndo)
            assertTrue(model.isUnread())
        }
    }

    @Test
    fun rejectedMarkUnreadDropsReadUndoWhenAReplacementMutedTheChat() {
        val response = deferred<ReadState>()
        settledModelTest({
            statusRead = { unreadIndicators() }
            readWrite = { _, _ -> ReadState(CHAT_DATE) }
            unreadWrite = { response.await() }
        }) { service, model ->
            model.selectFilter(Filter.Unread)
            service.statusRead = { throw IOException("Indicators unavailable") }
            runRowAction(model, Action.MarkRead, settle = true)
            assertEquals(Action.MarkRead, model.state.rowUndo?.action)
            model.selectFilter(Filter.Inbox)
            runRowAction(model, Action.MarkUnread)
            service.replaceExpiredList(model.singleConfirmed.copy(muted = true))
            refreshList(model, settle = true)
            reject(response, httpError(400), settle = true)
            assertEquals(true, model.singleThread.muted)
            assertEquals(Action.MarkUnread, model.state.failedRowAction?.action)
            assertFalse(model.isUnread())
            assertNull(model.state.rowUndo)
        }
    }

    @Test
    fun pinReadbackDuringUnconfirmedMarkUnreadKeepsOnlyAValidUndoAfterRollback() = runTest {
        for (muted in listOf(false, true)) {
            val service =
                Service().apply {
                    statusRead = { unreadIndicators() }
                    readWrite = { _, _ -> ReadState(CHAT_DATE) }
                    unreadWrite = { throw lostResponse() }
                }
            withRefreshedModel(service, settle = true) { model ->
                model.selectFilter(Filter.Unread)
                service.statusRead = { EmptyIndicators }
                runRowAction(model, Action.MarkRead, settle = true)
                val offer = checkNotNull(model.state.rowUndo)
                model.selectFilter(Filter.Inbox)
                val verification = deferred<Indicators>()
                service.statusRead = { verification.await() }
                runRowAction(model, Action.MarkUnread)
                assertTrue(model.isUnread())
                assertTrue(model.state.pendingRowActions.isEmpty())
                assertFalse(model.undoRowAction(offer))
                service.pinWrite = { _, order, _ ->
                    service.replaceExpiredList(
                        model.singleConfirmed.copy(
                            muted = muted,
                            pinnedAt = CHAT_DATE,
                            pinOrder = order,
                        ),
                    )
                }
                runRowAction(model, Action.Pin, settle = true)
                assertNotNull(model.singleConfirmed.pinnedAt)
                reject(verification, IOException("Indicators unavailable"), settle = true)
                assertFalse(model.isUnread())
                assertEquals(muted, model.singleThread.muted)
                if (muted) assertNull(model.state.rowUndo)
                else assertSame(offer, model.state.rowUndo)
            }
        }
    }

    @Test
    fun markUnreadConfirmedByTheCursorRetiresReadUndoEvenWithoutAnIndicator() = runTest {
        for (beforeRetry in listOf(false, true)) {
            val service =
                Service().apply {
                    statusRead = { unreadIndicators() }
                    readWrite = { _, _ -> ReadState(CHAT_DATE) }
                    unreadWrite = { throw if (beforeRetry) connectFailure() else lostResponse() }
                    detailRead = { ThreadDetail(null) }
                }
            withRefreshedModel(service, settle = true) { model ->
                model.selectFilter(Filter.Unread)
                service.statusRead = { EmptyIndicators }
                runRowAction(model, Action.MarkRead, settle = true)
                assertEquals(Action.MarkRead, model.state.rowUndo?.action)
                model.selectFilter(Filter.Inbox)
                if (beforeRetry)
                    service.statusRead = { throw IOException("Indicators unavailable") }
                runRowAction(model, Action.MarkUnread, settle = true)
                if (beforeRetry) assertTrue(model.isUnread())
                assertNull(model.state.failedRowAction)
                assertNull(model.state.rowUndo)
            }
        }
    }

    @Test
    fun rejectedReadDoesNotRestoreAnUnreadActionWhoseVerificationAlreadyFinished() =
        checkOverlappingReads(loseSecondResponse = false)

    @Test
    fun twoLostResponsesKeepUndoDisabledUntilTheCursorResolvesTheEarlierUnread() =
        checkOverlappingReads(loseSecondResponse = true)

    private fun checkOverlappingReads(loseSecondResponse: Boolean) = runTest {
        for (unreadConfirmed in listOf(false, true)) {
            val service =
                Service().apply {
                    statusRead = { unreadIndicators() }
                    readWrite = { _, _ -> ReadState(CHAT_DATE) }
                    unreadWrite = { throw lostResponse() }
                    detailRead = { ThreadDetail(if (unreadConfirmed) null else CHAT_DATE) }
                }
            withRefreshedModel(service, settle = true) { model ->
                model.selectFilter(Filter.Unread)
                service.statusRead = { EmptyIndicators }
                runRowAction(model, Action.MarkRead, settle = true)
                val offer = checkNotNull(model.state.rowUndo)
                model.selectFilter(Filter.Inbox)

                val verification = deferred<Indicators>()
                val nextRead = deferred<ReadState>()
                service.statusRead = { verification.await() }
                service.readWrite = { _, _ -> nextRead.await() }
                runRowAction(model, Action.MarkUnread)
                assertTrue(model.isUnread())
                runRowAction(model, Action.MarkRead)
                if (loseSecondResponse) {
                    reject(nextRead, lostResponse())
                    assertTrue(model.state.pendingRowActions.isEmpty())
                    assertSame(offer, model.state.rowUndo)
                } else complete(verification, EmptyIndicators, settle = true)
                assertFalse(model.isUnread())
                assertFalse(model.undoRowAction(offer))

                if (loseSecondResponse) complete(verification, EmptyIndicators, settle = true)
                else reject(nextRead, httpError(400), settle = true)
                assertEquals(Action.MarkRead, model.state.failedRowAction?.action)
                assertFalse(model.isUnread())
                if (unreadConfirmed) {
                    assertNull(model.state.rowUndo)
                    assertFalse(model.undoRowAction(offer))
                } else {
                    assertSame(offer, model.state.rowUndo)
                    service.unreadWrite = { ReadState(null) }
                    service.statusRead = { unreadIndicators() }
                    undoRow(model, offer, settle = true)
                    assertTrue(model.isUnread())
                }
            }
        }
    }

    @Test
    fun anUnconfirmedUnreadUndoRollsBackAndAcceptsLaterReadback() {
        val unread = unreadIndicators()
        var inverseWrites = 0
        settledModelTest({
            statusRead = { unread }
            readWrite = { _, _ -> ReadState(CHAT_DATE) }
            unreadWrite = {
                inverseWrites++
                throw lostResponse()
            }
            detailRead = { ThreadDetail(CHAT_DATE) }
        }) { source, model ->
            model.selectFilter(Filter.Unread)
            source.statusRead = { EmptyIndicators }
            runRowAction(model, Action.MarkRead, settle = true)
            model.undoRowAction(checkNotNull(model.state.rowUndo))
            settleAfter { model.clearListRowUndo() }
            val pending = model.state
            pending.assertRowIdle(checkUndo = true, checkFailed = false)
            assertTrue(pending.rowActionFailures.single().fromUndo)
            assertEquals(EmptyIndicators, pending.indicators)
            assertFalse(pending.isUnread(CHAT_PERSONAL))
            source.statusRead = { unread }
            refreshIndicators(model, settle = true)
            assertTrue(model.isUnread())
            assertNull(model.state.rowUndo)
            assertEquals(1, inverseWrites)
        }
    }

    @Test
    fun bulkReadUsesOneWriteAndRefreshesAfterAnOlderIndicatorRequest() {
        val original = unreadIndicators()
        val newer = unreadIndicators(at = "2026-11-13T00:01:00.000Z")
        val write = gate()
        val olderRead = deferred<Indicators>()
        val readback = deferred<Indicators>()
        val readbackStarted = gate()
        var submissions = 0
        settledModelTest({
            statusRead = { original }
            markAllReadWrite = {
                submissions++
                write.await()
            }
        }) { source, model ->
            source.statusRead = { olderRead.await() }
            refreshIndicators(model)
            model.markAllRead()
            runStep { model.markAllRead() }
            val pending = model.state
            assertEquals(1, submissions)
            assertTrue(pending.markingAllRead)
            assertFalse(pending.canMarkAllRead())
            assertTrue(pending.isUnread(CHAT_PERSONAL))
            assertTrue(pending.pendingRowActions.isEmpty())
            source.statusRead = {
                readbackStarted.signalAndAwait { readback.await() }
            }
            release(write)
            assertFalse(readbackStarted.isCompleted)
            assertTrue(model.isUnread())
            complete(olderRead, original)
            assertTrue(readbackStarted.isCompleted)
            complete(readback, newer, settle = true)
            val settled = model.state
            assertEquals(newer, settled.indicators)
            assertFalse(settled.markingAllRead)
            assertTrue(settled.markAllReadFailures.isEmpty())
            assertEquals(1, submissions)
        }
    }

    @Test
    fun bulkReadDoesNotSettleAnInFlightIndividualReadWrite() {
        val original = unreadIndicators()
        val outstanding = deferred<ReadState>()
        val bulk = gate()
        var readbacks = 0
        settledModelTest({
            statusRead = { original }
            markAllReadWrite = { bulk.await() }
            readWrite = { _, _ -> outstanding.await() }
        }) { source, model ->
            runStep { model.markAllRead() }
            runRowAction(model, Action.MarkRead)
            assertFalse(model.isUnread())
            source.statusRead = { EmptyIndicators }
            release(bulk, settle = true)
            val pending = model.state
            assertFalse(pending.markingAllRead)
            assertEquals(EmptyIndicators, pending.indicators)
            assertEquals(Action.MarkRead, pending.pendingRowActions[CHAT_PERSONAL])
            assertEquals(Action.MarkRead, pending.readIntents[CHAT_PERSONAL]?.action)
            source.statusRead = {
                readbacks++
                EmptyIndicators
            }
            complete(outstanding, ReadState(CHAT_DATE), settle = true)
            val settled = model.state
            assertEquals(1, readbacks)
            settled.assertRowIdle(checkFailed = false, checkReadIntents = true)
            assertFalse(settled.isUnread(CHAT_PERSONAL))
        }
    }

    @Test
    fun aBulkReceiptFromARetiredWorkspaceDoesNotPublishNotificationReadback() {
        val original = unreadIndicators()
        val write = gate()
        var authorized = true
        val notificationReads = mutableListOf<Long>()
        refreshedModelTest(
            settle = true,
            authorized = { authorized },
            onNotificationsMayBeRead = { notificationReads += it },
            setup = {
                statusRead = { original }
                markAllReadWrite = { write.await() }
            },
        ) { _, model ->
            runStep { model.markAllRead() }
            assertTrue(model.state.markingAllRead)
            notificationReads.clear()
            authorized = false
            release(write, settle = true)
            assertTrue(notificationReads.isEmpty())
            assertEquals(original, model.state.indicators)
        }
    }

    @Test
    fun aLostBulkReadResponseReportsOneFailureAndUsesTheServerReadback() {
        val original = unreadIndicators()
        val readback = deferred<Indicators>()
        var submissions = 0
        settledModelTest({
            statusRead = { original }
            markAllReadWrite = {
                submissions++
                statusRead = { readback.await() }
                throw lostResponse("response lost")
            }
        }) { _, model ->
            runStep { model.markAllRead() }
            val failed = model.state
            assertFalse(failed.markingAllRead)
            assertEquals(1, failed.markAllReadFailures.size)
            assertTrue(failed.isUnread(CHAT_PERSONAL))
            complete(readback, EmptyIndicators, settle = true)
            assertEquals(1, submissions)
            assertFalse(model.isUnread())
            assertFalse(model.state.canMarkAllRead())
        }
    }

    @Test
    fun readMutationRollsBackOnUpdateRequiredAndUnauthenticatedButKeeps409ForReadback() {
        val failures = mutableListOf<Exception>()
        var nextFailure: Exception = ApiFailure.UpdateRequired(RequiredUpdate("0.3.0"))
        var readbackGate: CompletableDeferred<Unit>? = null
        var serverUnread = true
        refreshedModelTest(
            onFailure = failures::add,
            setup = {
                statusRead = {
                    readbackGate?.await()
                    if (serverUnread) unreadIndicators() else EmptyIndicators
                }
                detailRead = { ThreadDetail(if (serverUnread) null else CHAT_DATE) }
                readWrite = { _, _ -> throw nextFailure }
            },
        ) { _, model ->
            assertTrue(model.isUnread())
            for ((index, failure) in
                listOf(
                        ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")),
                        ApiFailure.Unauthenticated(),
                    )
                    .withIndex()) {
                nextFailure = failure
                val gate = gate()
                readbackGate = gate
                runRowAction(model, Action.MarkRead)
                assertTrue(model.isUnread())
                assertEquals(index + 1, model.state.rowActionFailures.size)
                assertSame(failure, failures.last())
                release(gate)
            }
            nextFailure = httpError(409)
            val conflictGate = gate()
            readbackGate = conflictGate
            serverUnread = false
            runRowAction(model, Action.MarkRead)
            assertFalse(model.isUnread())
            assertEquals(2, model.state.rowActionFailures.size)
            release(conflictGate)
            assertFalse(model.isUnread())
            assertEquals(2, model.state.rowActionFailures.size)
            assertTrue(model.state.pendingRowActions.isEmpty())
        }
    }
}

internal class ChatListRowActionsModelTest : ChatListTestFixture() {
    private fun archiveTest(
        setup: ArchiveService.() -> Unit = {},
        exercise: suspend TestScope.(ArchiveService, ChatListModel) -> Unit,
    ) = refreshedModelTest(ArchiveService().apply(setup), settle = true, exercise = exercise)

    private fun TestScope.archiveForUndo(model: ChatListModel, threadId: String = CHAT_PERSONAL) =
        run {
            runRowAction(model, Action.Archive, threadId, settle = true)
            checkNotNull(model.state.rowUndo)
        }

    @Test
    fun crossClientArchiveDuringRetrySettlesWithoutAnotherWriteOrUndo() {
        val events = mutableListOf(chatEventWire())
        var writes = 0
        refreshedModelTest({
            eventsRead = { page(events) }
            archiveWrite = { _, _, _ ->
                writes++
                throw connectFailure()
            }
        }) { _, model ->
            runRowAction(model, Action.Archive)
            events.add(chatEventWire(id = HISTORY_LAST_EVENT, seq = 18, kind = "archived"))
            refreshList(model)
            advanceAndRun(3_000)
            assertEquals(1, writes)
            assertTrue(model.singleThread.archived)
            model.state.assertRowIdle(checkUndo = true)
        }
    }

    @Test
    fun aLaterRejectedArchiveDoesNotHideAnEarlierConfirmedUndo() {
        val firstArchive = gate()
        val secondArchive = gate()
        val indicators = deferred<Indicators>()
        archiveTest({
            beforeArchive = { threadId ->
                if (threadId == CHAT_IN_PROJECT) {
                    secondArchive.await()
                    throw httpError(400)
                }
                firstArchive.await()
            }
        }) { source, model ->
            source.statusRead = { indicators.await() }
            model.performRowAction(CHAT_PERSONAL, Action.Archive)
            runStep { model.performRowAction(CHAT_IN_PROJECT, Action.Archive) }
            release(firstArchive, settle = true)
            val undo = model.state.rowUndo
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            assertEquals(CHAT_PERSONAL, undo?.threadId)
            release(secondArchive, settle = true)
            assertSame(undo, model.state.rowUndo)
            assertTrue(model.state.thread(CHAT_PERSONAL).archived)
            assertFalse(model.state.thread(CHAT_IN_PROJECT).archived)
            undoRow(model, checkNotNull(undo), settle = true)
            assertFalse(model.state.thread(CHAT_PERSONAL).archived)
            assertNull(model.state.rowUndo)
            complete(indicators, EmptyIndicators, settle = true)
        }
    }

    @Test
    fun archiveUndoAttemptsTheWriteAndDistinguishesRejectionFromAnUnknownResult() = runTest {
        for (error in listOf(httpError(403), IOException("Lost response"))) {
            val source = ArchiveService()
            val release = gate()
            var inverseWrites = 0
            source.beforeUnarchive = {
                inverseWrites++
                release.await()
                throw error
            }
            withRefreshedModel(source, settle = true) { model ->
                val offer = archiveForUndo(model)
                undoRow(model, offer)
                val applying = model.state
                val pendingUndo = checkNotNull(applying.rowUndo)
                assertEquals(ChatUndoPhase.Applying, pendingUndo.phase)
                assertEquals(offer.sequence, pendingUndo.sequence)
                assertFalse(applying.thread(CHAT_PERSONAL).archived)
                assertTrue(applying.confirmedThread(CHAT_PERSONAL).archived)
                model.undoRowAction(offer)
                model.undoRowAction(pendingUndo)
                assertEquals(1, inverseWrites)
                val rejected = error is ApiFailure.Http
                val readback = gate()
                if (rejected)
                    source.beforeEvents = {
                        readback.await()
                        throw IOException("Readback unavailable")
                    }
                release.complete(Unit)
                if (rejected) {
                    runCurrent()
                    val state = model.state
                    state.assertRowIdle(checkUndo = true, checkFailed = false)
                    assertTrue(state.rowActionFailures.single().fromUndo)
                    assertTrue(state.thread(CHAT_PERSONAL).archived)
                    readback.complete(Unit)
                }
                advanceUntilIdle()
                val state = model.state
                state.assertRowIdle(checkUndo = true, checkFailed = false)
                assertTrue(state.thread(CHAT_PERSONAL).archived)
                assertTrue(state.rowActionFailures.single().fromUndo)
                assertEquals(1, inverseWrites)
            }
        }
    }

    @Test
    fun undoRetriesKnownDeliveryFailuresAndRollsBackWhenTheBudgetEnds() {
        var inverseWrites = 0
        archiveTest({
            beforeUnarchive = {
                inverseWrites++
                throw connectFailure("Unreachable")
            }
        }) { _, model ->
            val offer = archiveForUndo(model)
            undoRow(model, offer)
            assertEquals(1, inverseWrites)
            advanceAndRun(3_000)
            assertEquals(2, inverseWrites)
            assertFalse(model.state.thread(CHAT_PERSONAL).archived)
            advanceUntilIdle()
            val failed = model.state.rowActionFailures.single()
            assertTrue(failed.fromUndo)
            assertNull(model.state.rowUndo)
            assertTrue(model.state.thread(CHAT_PERSONAL).archived)
            assertEquals(3, inverseWrites)
            assertSame(failed, model.state.rowActionFailures.single())
            settleAfter { model.undoRowAction(offer) }
            assertEquals(3, inverseWrites)
        }
    }

    @Test
    fun archiveAndUndoUseSuccessfulReceiptsWhenListVerificationFails() = runTest {
        for (responseLost in listOf(false, true)) {
            val source = ArchiveService()
            var inverseWrites = 0
            source.beforeUnarchive = { inverseWrites++ }
            source.afterUnarchive = { if (responseLost) throw lostResponse("Lost response") }
            withRefreshedModel(source, settle = true) { model ->
                source.beforeEvents = { throw IOException("Readback unavailable") }
                runRowAction(model, Action.Archive, settle = true)
                val offer =
                    checkNotNull(model.state.rowUndo) {
                        "An acknowledged archive can be undone while list verification fails"
                    }
                assertEquals(Action.Archive, offer.action)
                undoRow(model, offer, settle = true)
                val settled = model.state
                assertNull(settled.rowUndo)
                val failedUndo = settled.rowActionFailures.singleOrNull()?.fromUndo == true
                assertEquals(responseLost, failedUndo)
                assertEquals(responseLost, settled.thread(CHAT_PERSONAL).archived)
                assertEquals(1, inverseWrites)
                source.beforeEvents = {}
                refreshList(model, settle = true)
                assertNull(model.state.rowUndo)
                assertFalse(model.state.thread(CHAT_PERSONAL).archived)
                assertEquals(1, inverseWrites)
            }
        }
    }

    @Test
    fun archiveReversedInAReplacementSnapshotClearsTheOptimisticRowAndUndo() = runTest {
        for (failReadback in listOf(false, true)) {
            val service = Service()
            withRefreshedModel(service, settle = true) { model ->
                val original = model.singleThread
                service.archiveWrite = { _, _, _ -> }
                if (failReadback) service.eventsRead = { throw IOException("Readback unavailable") }
                else service.replaceExpiredList(original)

                runRowAction(model, Action.Archive, settle = true)
                if (failReadback) {
                    assertTrue(model.singleThread.archived)
                    assertEquals(Action.Archive, model.state.rowUndo?.action)
                    service.replaceExpiredList(original)
                    refreshList(model, settle = true)
                }
                assertEquals(Phase.Ready, model.state.listPhase)
                assertFalse(model.singleThread.archived)
                assertNull(model.state.rowUndo)
            }
        }
    }

    @Test
    fun rejectedActionRechecksArchiveUndoAgainstTheSnapshotReceivedDuringTheWrite() = runTest {
        for (action in listOf(Action.Unarchive, Action.MarkUnread)) {
            for (archived in listOf(false, true)) {
                val service = Service()
                withRefreshedModel(service, settle = true) { model ->
                    service.archiveWrite = { _, _, _ -> }
                    service.eventsRead = { throw IOException("Readback unavailable") }
                    val offer = archiveForUndo(model)
                    model.selectFilter(Filter.Archived)

                    val write = gate()
                    suspend fun reject(): Nothing {
                        write.await()
                        throw httpError(400)
                    }
                    service.archiveWrite = { _, _, _ -> reject() }
                    service.unreadWrite = { reject() }
                    service.statusRead = { throw IOException("Indicators unavailable") }
                    service.replaceExpiredList(model.singleConfirmed.copy(archived = archived))
                    runRowAction(model, action)
                    refreshList(model, settle = true)
                    assertEquals(action, model.state.pendingRowActions[CHAT_PERSONAL])
                    assertEquals(archived, model.singleConfirmed.archived)

                    release(write, settle = true)
                    assertTrue(model.state.pendingRowActions.isEmpty())
                    assertEquals(action, model.state.failedRowAction?.action)
                    assertEquals(archived, model.singleThread.archived)
                    if (archived) assertSame(offer, model.state.rowUndo)
                    else assertNull(model.state.rowUndo)
                }
            }
        }
    }

    @Test
    fun newerArchiveUndoSurvivesRejectedPriorUndoAndLateEarlierConfirmation() {
        val releaseInverse = gate()
        archiveTest({
            beforeUnarchive = {
                releaseInverse.await()
                throw httpError(403)
            }
        }) { _, model ->
            undoRow(model, archiveForUndo(model))
            assertEquals(ChatUndoPhase.Applying, model.state.rowUndo?.phase)
            val newerUndo = archiveForUndo(model, CHAT_IN_PROJECT)
            assertEquals(CHAT_IN_PROJECT, newerUndo.threadId)
            release(releaseInverse, settle = true)
            val state = model.state
            assertSame(newerUndo, state.rowUndo)
            assertTrue(state.thread(CHAT_PERSONAL).archived)
            val failure = state.rowActionFailures.single()
            assertTrue(failure.fromUndo)
            assertEquals(Action.Unarchive, failure.action)
        }
        val firstArchive = gate()
        archiveTest(
            setup = { beforeArchive = { if (it == CHAT_PERSONAL) firstArchive.await() } },
        ) { _, model ->
            model.performRowAction(CHAT_PERSONAL, Action.Archive)
            settleAfter { model.performRowAction(CHAT_IN_PROJECT, Action.Archive) }
            val undo = model.state.rowUndo
            assertEquals(CHAT_IN_PROJECT, undo?.threadId)
            release(firstArchive, settle = true)
            assertTrue(model.state.threads.all { it.archived })
            assertSame(undo, model.state.rowUndo)
            undoRow(model, checkNotNull(undo), settle = true)
            val archivedIds = model.state.threads.filter { it.archived }.map { it.id }
            assertEquals(listOf(CHAT_PERSONAL), archivedIds)
        }
    }

    @Test
    fun rowAndReadOwnersWireChatWriteRetriesOnHttp429() = runTest {
        val events = mutableListOf(chatEventWire())
        val archiveWrites = mutableListOf<Pair<Long, String>>()
        val readWrites = mutableListOf<Long>()
        var unread = true
        val source =
            Service().apply {
                listRead = { page(events) }
                statusRead = { if (unread) unreadIndicators() else readIndicators }
                detailRead = { ThreadDetail(if (unread) null else CHAT_DATE) }
                readWrite = { _, _ ->
                    readWrites += testScheduler.currentTime
                    if (readWrites.size == 1) throw httpError(429, retryAfter = 2L)
                    unread = false
                    ReadState(CHAT_DATE)
                }
                archiveWrite = { _, _, eventId ->
                    archiveWrites += testScheduler.currentTime to eventId
                    if (archiveWrites.size == 1) throw httpError(429, retryAfter = 2L)
                    events += chatEventWire(eventId, 18, kind = "archived")
                }
            }
        withRefreshedModel(source) { model ->
            val readStart = testScheduler.currentTime
            runRowAction(model, Action.MarkRead)
            assertAtBoundary(2_000, 1) { readWrites.size }
            assertEquals(listOf(0L, 2_000L), readWrites.map { it - readStart })
            assertFalse(model.state.isUnread(CHAT_PERSONAL))

            val archiveStart = testScheduler.currentTime
            runRowAction(model, Action.Archive)
            assertAtBoundary(2_000, 1) { archiveWrites.size }
            assertEquals(listOf(0L, 2_000L), archiveWrites.map { it.first - archiveStart })
            assertEquals(1, archiveWrites.map { it.second }.distinct().size)
            assertAllTrue(model.singleThread.archived, model.state.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun deleteRetries429WithRetryAfterAndShortCircuitsWhenFeedConfirmsDeletion() = runTest {
        val events = mutableListOf(chatEventWire())
        val deletes = mutableListOf<Pair<Long, String>>()
        val source =
            Service().apply {
                listRead = { page(events) }
                deleteWrite = { _, eventId ->
                    deletes += testScheduler.currentTime to eventId
                    when (deletes.size) {
                        1 -> throw httpError(429, retryAfter = 2L)
                        2 -> throw ApiFailure.Network(ConnectException("Offline"))
                        else -> events += chatEventWire(eventId, 18, kind = "deleted")
                    }
                }
            }
        withRefreshedModel(source) { model ->
            val started = testScheduler.currentTime
            runRowAction(model, Action.Delete)
            assertEquals(1, deletes.size)
            assertAtBoundary(2_000, 1, 2) { deletes.size }
            advanceAndRun(3_000)
            assertEquals(listOf(0L, 2_000L, 5_000L), deletes.map { it.first - started })
            assertEquals(1, deletes.map { it.second }.distinct().size)
            assertAllTrue(model.state.threads.isEmpty(), model.state.rowActionFailures.isEmpty())
        }

        // Concurrent canonical deletion during backoff settles without retrying the delete write.
        val concurrentEvents = mutableListOf(chatEventWire())
        val concurrentDeletes = mutableListOf<String>()
        val concurrent =
            Service().apply {
                listRead = { page(concurrentEvents) }
                deleteWrite = { _, eventId ->
                    concurrentDeletes += eventId
                    throw httpError(429, retryAfter = 3L)
                }
            }
        withRefreshedModel(concurrent) { model ->
            runRowAction(model, Action.Delete)
            assertEquals(1, concurrentDeletes.size)
            concurrentEvents += chatEventWire(AltEventId, 18, kind = "deleted")
            refreshList(model)
            advanceAndRun(3_000)
            assertEquals(1, concurrentDeletes.size)
            assertAllTrue(model.state.threads.isEmpty(), model.state.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun deleteReadbackAfterInboxExitRestoresTheRowWithoutPublishingOldFeedback() {
        val requestGate = SuspendGate()
        var listReads = 0
        settledModelTest({
            eventsRead = { since ->
                listReads++
                if (since == null) page() else EmptyChatEvents
            }
            deleteWrite = { _, _ ->
                requestGate.hold()
                // A 404 alone does not establish that the chat was already deleted.
                throw httpError(404)
            }
        }) { _, model ->
            val readsBeforeDelete = listReads
            runRowAction(model, Action.Delete)
            assertTrue(requestGate.started.isCompleted)
            assertEquals(Action.Delete, model.state.pendingRowActions[CHAT_PERSONAL])
            model.listPaneVisibilityChanged(false)
            model.listPaneVisibilityChanged(true)

            release(requestGate.release, settle = true)
            val settled = model.state
            assertEquals(CHAT_PERSONAL, settled.threads.single().id)
            assertTrue(listReads > readsBeforeDelete)
            settled.assertRowIdle()
        }
    }

    @Test
    fun rejectedDeleteRestoresTheRowWhileRefreshIsHeldAndLeavesOtherActionsUsable() = runTest {
        for (updateRequired in listOf(false, true)) {
            val refresh = gate()
            val rejection = gate()
            val failures = mutableListOf<Exception>()
            val events =
                mutableListOf(
                    chatEventWire(),
                    chatEventWire(id = HISTORY_LAST_EVENT, seq = 18, thread = CHAT_IN_PROJECT),
                )
            var reads = 0
            val source =
                Service().apply {
                    eventsRead = { since ->
                        if (since != null && ++reads == 1) {
                            refresh.await()
                            throw lostResponse("Unavailable list")
                        }
                        page(events)
                    }
                    deleteWrite = { _, _ ->
                        rejection.await()
                        throw if (updateRequired) ApiFailure.UpdateRequired(RequiredUpdate("0.3.0"))
                        else httpError(400)
                    }
                    archiveWrite = { threadId, _, eventId ->
                        events.add(archiveEvent(19, id = eventId, thread = threadId))
                    }
                }
            withRefreshedModel(source, onFailure = failures::add) { model ->
                refreshList(model)
                runRowAction(model, Action.Delete)
                assertTrue(model.state.thread(CHAT_PERSONAL).hidden == true)
                release(rejection)
                val rolledBack = model.state
                assertEquals(Phase.Loading, rolledBack.listPhase)
                assertTrue(rolledBack.pendingRowActions.isEmpty())
                assertEquals(Action.Delete, rolledBack.failedRowAction?.action)
                assertEquals(bothChats.toSet(), rolledBack.groupThreadIds().toSet())
                if (updateRequired) {
                    val failure = failures.single() as ApiFailure.UpdateRequired
                    assertEquals("0.3.0", failure.requirement.minimumSupportedVersion)
                    release(refresh)
                } else {
                    assertEquals(400, (failures.single() as ApiFailure.Http).status)
                    release(refresh)
                    assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
                    assertTrue(Action.Pin in model.state.actionsFor(CHAT_IN_PROJECT))
                    runRowAction(model, Action.Archive, CHAT_IN_PROJECT)
                    assertEquals(CHAT_IN_PROJECT, model.state.rowUndo?.threadId)
                    assertEquals(Phase.Ready, model.state.listPhase)
                }
            }
        }
    }

    @Test
    fun chatRenameKeepsItsReceiptWhileEarlierFeedResponsesArrive() {
        val write = gate()
        val earlierRead = gate()
        val read = gate()
        var tail = EmptyChatEvents
        val writes = mutableListOf<String>()
        refreshedModelTest({
            eventsRead = { since ->
                when {
                    since == null -> page()
                    since < 18 -> {
                        earlierRead.await()
                        page(renamedEvent(18, "Earlier remote title"))
                    }
                    else -> read.await().let { tail }
                }
            }
            renameWrite = { _, _, eventId ->
                writes += eventId
                write.await()
            }
        }) { _, model ->
            assertNotNull(renameThread(model, "Receipt title"))
            assertEquals("Personal chat", model.singleThread.title)
            refreshList(model)
            assertEquals(Phase.Loading, model.state.listPhase)
            release(write)
            assertEquals("Receipt title", model.state.threadsByRecency.single().title)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            assertNotNull(renameThread(model, "Second title"))
            assertEquals(2, writes.size)
            assertEquals("Second title", model.state.threadsByRecency.single().title)
            release(earlierRead)
            assertEquals("Second title", model.state.threadsByRecency.single().title)
            assertEquals(Phase.Loading, model.state.listPhase)
            tail = page(renamedEvent(19, "Receipt title", writes.first()))
            release(read, settle = true)
            assertEquals("Second title", model.singleThread.title)
            tail =
                page(
                    renamedEvent(20, "Second title", writes.last()),
                    renamedEvent(21, "Remote title", HISTORY_LAST_EVENT),
                )
            refreshList(model, settle = true)
            assertEquals("Remote title", model.singleThread.title)
        }
    }

    @Test
    fun rejectedRenameKeepsTheTitleWhileReadingTheMissingTarget() {
        val rejection = gate()
        val readback = gate()
        refreshedModelTest({
            eventsRead = { since ->
                if (since == null) page()
                else {
                    readback.await()
                    page(deletedEvent(18, HISTORY_LAST_EVENT))
                }
            }
            renameWrite = { _, _, _ ->
                rejection.await()
                throw httpError(404)
            }
        }) { _, model ->
            renameThread(model, "Requested title")
            assertEquals("Personal chat", model.singleThread.title)
            release(rejection)
            val rolledBack = model.state
            assertEquals(Phase.Loading, rolledBack.listPhase)
            assertEquals("Personal chat", rolledBack.threads.single().title)
            assertTrue(rolledBack.pendingRowActions.isEmpty())
            assertEquals(Action.Rename, rolledBack.failedRowAction?.action)
            release(readback)
            assertTrue(model.state.threads.isEmpty())
        }
    }

    @Test
    fun aLostRenameResponseSettlesWhileTheNormalListReadCanRetry() {
        val events = mutableListOf(chatEventWire())
        var attempts = 0
        refreshedModelTest({
            eventsRead = { since ->
                if (since != null && ++attempts == 1) throw httpError(503)
                page(events)
            }
            renameWrite = { _, title, eventId ->
                events.add(renamedEvent(18, title, eventId))
                throw lostResponse("Response lost after commit")
            }
        }) { _, model ->
            renameThread(model, "Local title")
            val failed = model.state
            assertEquals("Personal chat", failed.threads.single().title)
            assertEquals(Action.Rename, checkNotNull(failed.failedRowAction).action)
            assertEquals(0, attempts)
            refreshList(model)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            events.add(renamedEvent(19, "Newer title", HISTORY_LAST_EVENT))
            advanceAndRun(3_000)
            val settled = model.state
            assertEquals(Phase.Ready, settled.listPhase)
            assertEquals("Newer title", settled.threads.single().title)
            assertNull(settled.failedRowAction)
            assertNull(settled.confirmedRenameIds[CHAT_PERSONAL])
            assertEquals(2, attempts)
        }
    }

    @Test
    fun retiredWorkspaceRowResponseCannotPublishOrScheduleReadback() = runTest {
        for (action in listOf(Action.Archive, Action.Delete)) {
            val response = gate()
            var authorized = true
            var reads = 0
            val source =
                if (action == Action.Archive)
                    ArchiveService().apply {
                        beforeEvents = { reads++ }
                        beforeArchive = {
                            withContext(NonCancellable) {
                                response.await()
                                throw httpError(404)
                            }
                        }
                    }
                else
                    Service().apply {
                        eventsRead = { since ->
                            reads++
                            if (since == null) page() else EmptyChatEvents
                        }
                        deleteWrite = { _, _ -> response.await() }
                    }
            withRefreshedModel(source, authorized = { authorized }, settle = true) { model ->
                completeOnExit(response) {
                    runRowAction(model, action)
                    val pending = model.state
                    val readsBeforeRetirement = reads
                    if (action == Action.Archive) assertTrue(pending.thread(CHAT_PERSONAL).archived)
                    assertEquals(action, pending.pendingRowActions[CHAT_PERSONAL])
                    authorized = false
                    release(response, settle = true)
                    assertSame(pending, model.state)
                    assertEquals(readsBeforeRetirement, reads)
                }
            }
        }
    }

    @Test
    fun uncertainArchiveAndUnarchiveEachRollBackUntilCanonicalEventsArrive() {
        val events = mutableListOf(chatEventWire())
        val requests = mutableListOf<String>()
        refreshedModelTest({
            eventsRead = { page(events) }
            archiveWrite = { _, _, eventId ->
                requests.add(eventId)
                throw lostResponse()
            }
        }) { _, model ->
            runRowAction(model, Action.Archive)
            assertFalse(model.singleThread.archived)
            assertEquals(Action.Archive, model.state.failedRowAction?.action)
            assertTrue(model.state.pendingRowActions.isEmpty())
            assertFalse(model.performRowAction(CHAT_PERSONAL, Action.Unarchive))
            events.add(chatEventWire(id = requests.first(), seq = 18, kind = "archived"))
            refreshList(model)
            assertTrue(model.singleConfirmed.archived)
            assertTrue(model.singleThread.archived)
            runRowAction(model, Action.Unarchive)
            assertEquals(Action.Unarchive, model.state.failedRowAction?.action)
            assertTrue(model.singleThread.archived)
            events.add(chatEventWire(id = HISTORY_LAST_EVENT, seq = 19, kind = "unarchived"))
            refreshList(model)
            assertFalse(model.singleConfirmed.archived)
            assertFalse(model.singleThread.archived)
            assertNull(model.state.rowUndo)
            assertEquals(2, requests.size)
        }
    }

    @Test
    fun anEarlierReadbackCannotSettleTheNextIntent() {
        val commitRead = deferred<ReadState>()
        val stale = deferred<Indicators>()
        val commitUnread = deferred<ReadState>()
        settledModelTest({
            statusRead = { unreadIndicators() }
            readWrite = { _, _ -> commitRead.await() }
            unreadWrite = { commitUnread.await() }
        }) { source, model ->
            runRowAction(model, Action.MarkRead)
            assertFalse(model.isUnread())
            assertTrue(model.state.groupThreadIds(Filter.Unread).isEmpty())
            source.statusRead = { stale.await() }
            complete(commitRead, ReadState(CHAT_DATE))
            assertFalse(model.isUnread())
            runRowAction(model, Action.MarkUnread)
            assertTrue(model.isUnread())
            complete(stale, EmptyIndicators)
            assertTrue(model.isUnread())
            source.statusRead = { EmptyIndicators }
            reject(commitUnread, httpError(404), settle = true)
            assertFalse(model.isUnread())
            assertEquals(Action.MarkUnread, model.state.failedRowAction?.action)
        }
    }

    @Test
    fun mixedOptimisticRowsSurviveAnOlderReadAndSettleWithTheirOwnEvidence() {
        val events = mutableListOf(chatEventWire(), laterChatEvent(HISTORY_LAST_EVENT))
        var reads = 0
        val olderRead = gate()
        val trailingRead = gate()
        val preview = ProvisionalChat("cccccccc-cccc-4ccc-8ccc-cccccccccccc", CHAT_PROJECT)
        settledModelTest({
            listRead = {
                reads++
                page(events)
            }
            renameWrite = { _, title, eventId -> events.add(renamedEvent(19, title, eventId)) }
        }) { source, model ->
            assertEquals(CHAT_IN_PROJECT, model.state.threadsByRecency.first().id)
            val initialReads = reads
            source.listRead = {
                reads++
                val captured = page(events)
                when (reads - initialReads) {
                    1 -> olderRead.await()
                    2 -> trailingRead.await()
                }
                captured
            }
            refreshList(model)
            model.renameThread(CHAT_PERSONAL, "Local edit")
            model.showOutgoingActivity(CHAT_PERSONAL, SortEventId)
            model.retainAcceptedNewChats(listOf(preview))
            refreshList(model)
            assertEquals(initialReads + 1, reads)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            events.add(projectMemberEvent(20, preview.threadId, CHAT_PROJECT, AltEventId))
            release(olderRead)
            assertEquals(initialReads + 2, reads)
            val held = model.state
            assertEquals("Local edit", held.thread(CHAT_PERSONAL).title)
            assertEquals(listOf(preview), held.acceptedNewChats)
            assertEquals(CHAT_PERSONAL, held.threadsByRecency.first().id)
            release(trailingRead, settle = true)
            val confirmed = model.state
            confirmed.assertRowIdle()
            assertTrue(confirmed.acceptedNewChats.isEmpty())
            assertEquals(CHAT_PROJECT, confirmed.thread(preview.threadId).projectId)
            assertEquals(CHAT_PERSONAL, confirmed.threadsByRecency.first().id)
            events.add(renamedEvent(21, "Remote edit", "dddddddd-dddd-4ddd-8ddd-dddddddddddd"))
            refreshList(model, settle = true)
            assertEquals("Remote edit", model.state.thread(CHAT_PERSONAL).title)
            model.refreshAfterSendFailure(SortEventId, rejected = true)
            assertEquals(CHAT_IN_PROJECT, model.state.threadsByRecency.first().id)
        }
    }
}

internal class ChatListProjectMembershipModelTest : ChatListTestFixture() {
    private val otherProject = "bcf53013-dfc9-4136-9de3-d3d070d8c488"

    private fun orgTest(
        setup: ProjectOrganizationService.() -> Unit = {},
        additionalProjectId: String? = null,
        settle: Boolean = false,
        exercise: suspend TestScope.(ProjectOrganizationService, ChatListModel) -> Unit,
    ) =
        refreshedModelTest(
            ProjectOrganizationService(additionalProjectId).apply(setup),
            settle = settle,
            exercise = exercise,
        )

    private fun assertProjectDeletedAndSettled(state: ChatListUiState) {
        assertTrue(state.projects.isEmpty())
        assertNull(state.thread(CHAT_IN_PROJECT).projectId)
        assertNull(state.confirmedThread(CHAT_IN_PROJECT).projectId)
        assertTrue(state.projectList.deleteFeedback.isEmpty())
        assertFalse(state.projectList.isDeleting(CHAT_PROJECT))
    }

    @Test
    fun projectMoveShowsTheDestinationImmediatelyAndSettlesALostResponseFromTheExactEvent() {
        val response = gate()
        orgTest({
            moveResponse = { thread, project, event ->
                response.await()
                publishMembership(thread, project, event)
                throw lostResponse("Response lost after commit")
            }
        }) { source, model ->
            val before = model.state.thread(CHAT_PERSONAL)
            assertFalse(model.moveThreadToProject(CHAT_PERSONAL, CHAT_IN_PROJECT))
            moveThread(model, CHAT_PERSONAL, CHAT_PROJECT)
            val pending = model.state
            assertEquals(bothChats, chatListGroups(pending).first().threads.map { it.id })
            assertEquals(before.copy(projectId = CHAT_PROJECT), pending.thread(CHAT_PERSONAL))
            assertFalse(model.moveThreadToProject(CHAT_PERSONAL, null))
            assertEquals(7, UUID.fromString(source.moveIds.single()).version())
            release(response)
            val confirmed = model.state
            assertEquals(CHAT_PROJECT, confirmed.thread(CHAT_PERSONAL).projectId)
            assertEquals(before.pinOrder, confirmed.thread(CHAT_PERSONAL).pinOrder)
            assertEquals(CHAT_PROJECT, confirmed.confirmedThread(CHAT_PERSONAL).projectId)
            confirmed.assertRowIdle()
        }
    }

    @Test
    fun projectMovesRestoreSourceOnRejectionAndConfirmAcrossPanes() =
        orgTest(setup = { moveResponse = { _, _, _ -> throw httpError(409) } }) { source, model ->
            moveThread(model, CHAT_PERSONAL, CHAT_PROJECT)
            val failed = model.state
            assertEquals(Action.MoveProject, failed.failedRowAction?.action)
            val chat = failed.thread(CHAT_PERSONAL)
            assertNull(chat.projectId)
            assertEquals("a0", chat.pinOrder)
            model.dismissRowActionFailure(checkNotNull(failed.failedRowAction))
            source.moveResponse = source::publishMembership
            assertTrue(model.moveThreadToProject(CHAT_PERSONAL, CHAT_PROJECT))
            assertTrue(model.moveThreadToProject(CHAT_IN_PROJECT, null, fromConversation = true))
            runCurrent()
            val state = model.state
            assertEquals(CHAT_PROJECT, state.confirmedThread(CHAT_PERSONAL).projectId)
            assertNull(state.confirmedThread(CHAT_IN_PROJECT).projectId)
            state.assertRowIdle()
        }

    @Test
    fun unknownProjectDeletionSettlesWithoutReadbackAndLateSyncRegroupsChats() {
        val response = gate()
        orgTest({
            deleteResponse = {
                response.await()
                throw lostResponse("Response unavailable")
            }
        }) { source, model ->
            val original = model.state.threads.associateBy { it.id }
            source.projectReadUnavailable = true
            source.chatReadUnavailable = true
            deleteProject(model)
            val deleting = model.state
            assertEquals(setOf(CHAT_PROJECT), deleting.projectList.pendingDeletes.keys)
            assertTrue(deleting.projects.isEmpty())
            assertNull(deleting.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(listOf(CHAT_PERSONAL, CHAT_IN_PROJECT), deleting.singleGroupIds())
            val expected = original[CHAT_IN_PROJECT]?.pinOrder
            assertEquals(expected, deleting.thread(CHAT_IN_PROJECT).pinOrder)
            assertEquals(CHAT_PROJECT, deleting.confirmedThread(CHAT_IN_PROJECT).projectId)
            model.deleteProject(CHAT_PROJECT)
            release(response)
            assertEquals(1, source.deleteIds.size)
            advanceAndRun(3_000)
            assertEquals(2, source.deleteIds.size)
            advanceAndRun(3_000)
            val failed = model.state
            val feedback = failed.projectList.deleteFeedback.single()
            val eventId = source.deleteIds.distinct().single()
            assertEquals(3, source.deleteIds.size)
            assertEquals(CHAT_PROJECT, feedback.projectId)
            assertEquals(eventId, feedback.eventId)
            assertEquals(7, UUID.fromString(eventId).version())
            assertEquals(listOf("Research"), failed.projects.map { it.name })
            assertEquals(original, failed.threads.associateBy { it.id })
            model.assertPhases(list = Phase.Ready, projects = Phase.Ready)
            assertTrue(failed.projectList.pendingDeletes.isEmpty())
            assertTrue(failed.canDeleteProject(CHAT_PROJECT))
            source.publishDeletion(eventId)
            source.projectReadUnavailable = false
            source.chatReadUnavailable = false
            refreshAll(model)
            val confirmed = model.state
            assertTrue(confirmed.projects.isEmpty())
            assertEquals(3, source.deleteIds.size)
            assertSame(feedback, confirmed.projectList.deleteFeedback.single())
            assertEquals(listOf(CHAT_PERSONAL, CHAT_IN_PROJECT), confirmed.singleGroupIds())
            val expectedValue = original[CHAT_IN_PROJECT]?.pinOrder
            assertEquals(expectedValue, confirmed.thread(CHAT_IN_PROJECT).pinOrder)
            assertEquals(IndicatorValue.ACTIVE, confirmed.indicatorOf(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun failedProjectDeletionKeepsFeedbackOnTheSameListAfterBackgrounding() {
        val response = gate()
        orgTest({
            deleteResponse = {
                response.await()
                throw httpError(503)
            }
        }) { source, model ->
            deleteProject(model)
            assertEquals(setOf(CHAT_PROJECT), model.state.projectList.pendingDeletes.keys)
            assertTrue(model.state.projects.isEmpty())
            model.activityForegroundChanged(false)
            response.complete(Unit)
            advanceAndRun(6_000)
            assertTrue(model.state.projectList.pendingDeletes.isEmpty())
            assertEquals(3, source.deleteIds.size)
            assertEquals(1, source.deleteIds.distinct().size)
            runStep { model.activityForegroundChanged(true) }
            val state = model.state
            assertEquals(CHAT_PROJECT, state.projectList.deleteFeedback.singleOrNull()?.projectId)
            assertEquals(CHAT_PROJECT, state.projects.single().id)
            assertEquals(CHAT_PROJECT, state.thread(CHAT_IN_PROJECT).projectId)
            assertTrue(state.canDeleteProject(CHAT_PROJECT))
        }
    }

    @Test
    fun acknowledgedDeletionRecoversThroughNormalSynchronization() =
        orgTest(setup = { deleteResponse = ::publishDeletion }) { source, model ->
            source.projectReadUnavailable = true
            source.chatReadUnavailable = true
            deleteProject(model)
            val waiting = model.state
            assertTrue(waiting.projectList.pendingDeletes.isEmpty())
            assertTrue(waiting.projectList.isDeleting(CHAT_PROJECT))
            assertAllTrue(waiting.projectList.deleteFeedback.isEmpty(), waiting.projects.isEmpty())
            assertNull(waiting.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(CHAT_PROJECT, waiting.confirmedThread(CHAT_IN_PROJECT).projectId)
            assertEquals(listOf(CHAT_PERSONAL, CHAT_IN_PROJECT), waiting.singleGroupIds())
            deleteProject(model)
            assertEquals(1, source.deleteIds.size)
            source.projectReadUnavailable = false
            source.chatReadUnavailable = false
            advanceAndRun(3_000)
            assertProjectDeletedAndSettled(model.state)
        }

    @Test
    fun aFailedRenameLetsAnAcknowledgedDeletionFinishSyncing() =
        orgTest(
            additionalProjectId = otherProject,
            setup = { deleteResponse = ::publishDeletion },
        ) { source, model ->
            source.projectReadUnavailable = true
            deleteProject(model)
            assertTrue(model.state.projectList.isDeleting(CHAT_PROJECT))
            assertEquals(listOf(otherProject), model.state.projectIds)
            val rename = checkNotNull(renameProject(model, "Planning", otherProject))
            assertNull(model.state.renamingProjectId)
            val rejection = ProjectRenameRejection(otherProject, rename.eventId)
            assertEquals(rejection, model.state.projectRenameRejection)
            deleteProject(model)
            assertEquals(1, source.deleteIds.size)
            source.projectReadUnavailable = false
            advanceAndRun(3_000)
            val synced = model.state
            assertEquals(listOf(otherProject), synced.projectIds)
            assertFalse(synced.projectList.isDeleting(CHAT_PROJECT))
            assertEquals(1, source.deleteIds.size)
            assertEquals(rejection, synced.projectRenameRejection)
            source.deleteResponse = { event -> source.publishDeletion(event, otherProject) }
            deleteProject(model, otherProject, settle = true)
            assertTrue(model.state.projects.isEmpty())
            assertNull(model.state.projectRenameRejection)
        }

    @Test
    fun confirmedProjectDeletionKeepsMembershipAfterAnUnconfirmedMoveRollsBack() =
        orgTest({
            moveResponse = { _, _, _ -> throw lostResponse("Move response unavailable") }
            deleteResponse = ::publishDeletion
        }) { _, model ->
            val original = model.state.thread(CHAT_PERSONAL)
            moveThread(model, CHAT_PERSONAL, CHAT_PROJECT)
            val moving = model.state
            assertEquals(original, moving.thread(CHAT_PERSONAL))
            assertEquals(Action.MoveProject, moving.failedRowAction?.action)
            model.dismissRowActionFailure(checkNotNull(moving.failedRowAction))
            deleteProject(model)
            val deleted = model.state
            assertTrue(deleted.projects.isEmpty())
            assertEquals(original, deleted.thread(CHAT_PERSONAL))
            assertEquals(listOf(CHAT_PERSONAL, CHAT_IN_PROJECT), deleted.singleGroupIds())
            assertNull(deleted.failedRowAction)
        }

    @Test
    fun deletionRegroupsChatsAfterAnUnconfirmedMoveWhenTheChatFeedRecovers() {
        val destination = otherProject
        orgTest(
            additionalProjectId = destination,
            setup = {
                moveResponse = { _, _, _ -> throw lostResponse("Move response unavailable") }
                deleteResponse = ::publishDeletion
            },
        ) { source, model ->
            moveThread(model, CHAT_IN_PROJECT, destination)
            val uncertainMove = model.state
            assertEquals(CHAT_PROJECT, uncertainMove.thread(CHAT_IN_PROJECT).projectId)
            val failure = checkNotNull(uncertainMove.failedRowAction)
            assertEquals(Action.MoveProject, failure.action)
            source.chatReadUnavailable = true
            deleteProject(model)
            val waiting = model.state
            assertEquals(listOf(destination), waiting.projectIds)
            assertNull(waiting.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(CHAT_PROJECT, waiting.confirmedThread(CHAT_IN_PROJECT).projectId)
            assertTrue(waiting.projectList.isDeleting(CHAT_PROJECT))
            source.chatReadUnavailable = false
            advanceAndRun(3_000)
            val regrouped = model.state
            val outside = regrouped.group()
            assertEquals(listOf(CHAT_PERSONAL, CHAT_IN_PROJECT), outside.threads.map { it.id })
            assertEquals("a2", outside.threads.single { it.id == CHAT_IN_PROJECT }.pinOrder)
            assertNull(outside.threads.single { it.id == CHAT_IN_PROJECT }.projectId)
            assertNull(regrouped.confirmedThread(CHAT_IN_PROJECT).projectId)
            assertFalse(regrouped.projectList.isDeleting(CHAT_PROJECT))
            assertSame(failure, regrouped.failedRowAction)
            model.dismissRowActionFailure(failure)
            val originalMove = source.moveIds.single()
            source.publishMembership(CHAT_IN_PROJECT, destination, originalMove)
            refreshList(model)
            assertEquals(destination, model.state.thread(CHAT_IN_PROJECT).projectId)
            assertNull(model.state.failedRowAction)
            assertEquals(listOf(originalMove), source.moveIds)
        }
    }

    @Test
    fun anUnconfirmedMoveYieldsToMembershipObservedWhileItWasInFlight() {
        val response = gate()
        orgTest(
            additionalProjectId = otherProject,
            setup = {
                moveResponse = { _, _, _ ->
                    response.await()
                    throw lostResponse("Move response unavailable")
                }
            },
        ) { source, model ->
            moveThread(model, CHAT_IN_PROJECT, null)
            source.publishMembership(CHAT_IN_PROJECT, otherProject, seqId(21))
            refreshList(model)
            assertNull(model.state.thread(CHAT_IN_PROJECT).projectId)
            release(response)
            val unconfirmed = model.state
            assertEquals(otherProject, unconfirmed.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(Action.MoveProject, unconfirmed.failedRowAction?.action)
            source.publishMembership(CHAT_IN_PROJECT, CHAT_PROJECT, seqId(22))
            refreshList(model)
            assertEquals(CHAT_PROJECT, model.state.thread(CHAT_IN_PROJECT).projectId)
        }
    }

    @Test
    fun moveToProjectDeletedDuringTheRequestKeepsConfirmedMembershipAndDetachment() = runTest {
        for (case in listOf("lost", "unavailableChat", "detachedBeforeResponse")) {
            val responseLost = case == "lost"
            val source = ProjectOrganizationService()
            val response = gate()
            source.moveResponse = { thread, project, event ->
                if (!responseLost) source.publishMembership(thread, project, event)
                response.await()
                if (responseLost) throw lostResponse("Move response unavailable")
            }
            withRefreshedModel(source) { model ->
                val original = model.state.thread(CHAT_PERSONAL)
                moveThread(model, CHAT_PERSONAL, CHAT_PROJECT)
                source.publishDeletion(seqId(22))
                if (!responseLost) source.publishMembership(CHAT_PERSONAL, null, seqId(23))
                if (case == "unavailableChat") source.chatReadUnavailable = true
                if (case == "detachedBeforeResponse") refreshAll(model) else refreshMetadata(model)
                val beforeRelease = model.state
                assertTrue(beforeRelease.projects.isEmpty())
                if (case == "detachedBeforeResponse")
                    assertNull(beforeRelease.thread(CHAT_PERSONAL).projectId)
                assertEquals(Action.MoveProject, beforeRelease.pendingRowActions[CHAT_PERSONAL])
                release(response)
                val settled = model.state
                assertTrue(settled.projects.isEmpty())
                assertEquals(original, settled.thread(CHAT_PERSONAL))
                assertNull(settled.pendingRowActions[CHAT_PERSONAL])
                assertEquals(
                    if (responseLost) Action.MoveProject else null,
                    settled.rowActionFailures.singleOrNull()?.action,
                )
            }
        }
    }

    @Test
    fun projectCommandsWaitForTheirOwnConnectionFailure() =
        orgTest(
            settle = true,
            setup = {
                moveResponse = { _, _, _ -> throw connectFailure() }
                deleteResponse = { throw connectFailure() }
            },
        ) { source, model ->
            assertTrue(model.state.canRenameProject(CHAT_PROJECT))
            assertTrue(model.moveThreadToProject(CHAT_PERSONAL, CHAT_PROJECT))
            advanceUntilIdle()
            assertEquals(3, source.moveIds.size)
            assertEquals(1, source.moveIds.distinct().size)
            assertNull(model.state.thread(CHAT_PERSONAL).projectId)
            assertTrue(model.state.failedRowAction?.connectionFailed == true)
            deleteProject(model, settle = true)
            val failed = model.state
            assertEquals(3, source.deleteIds.size)
            assertEquals(1, source.deleteIds.distinct().size)
            assertEquals(CHAT_PROJECT, failed.projectList.deleteFeedback.single().projectId)
            assertEquals(CHAT_PROJECT, failed.projects.single().id)
            assertEquals(CHAT_PROJECT, failed.thread(CHAT_IN_PROJECT).projectId)
            assertTrue(failed.canDeleteProject(CHAT_PROJECT))
            source.deleteResponse = { source.publishDeletion(it) }
            deleteProject(model, settle = true)
            assertEquals(4, source.deleteIds.size)
            assertEquals(2, source.deleteIds.distinct().size)
            assertTrue(model.state.projects.isEmpty())
            assertNull(model.state.thread(CHAT_IN_PROJECT).projectId)
            assertTrue(model.state.projectList.deleteFeedback.isEmpty())
        }

    @Test
    fun optimisticProjectDeletionUpdatesFiltersAndPreservesNewerConfirmedStateOnRollback() {
        val response = gate()
        orgTest({
            publishProjectArchived(true, seqId(25))
            deleteResponse = {
                response.await()
                throw httpError(409)
            }
        }) { source, model ->
            assertEquals(listOf(CHAT_PERSONAL), model.state.groupThreadIds(Filter.Inbox))
            assertEquals(listOf(CHAT_PROJECT), model.state.archivedProjectIds())
            deleteProject(model)
            val deleting = model.state
            assertTrue(deleting.projects.isEmpty())
            assertEquals(bothChats, deleting.singleGroupIds(Filter.Inbox))
            assertTrue(
                chatListGroups(deleting, Filter.Archived).none {
                    it.project != null || it.threads.isNotEmpty()
                },
            )
            // Newer confirmed updates arriving while deletion is in flight survive rollback.
            source.publishProjectRename("Renamed", seqId(26))
            refreshMetadata(model)
            assertTrue(model.state.projects.isEmpty())
            release(response)
            val rolledBack = model.state
            assertEquals(1, source.deleteIds.size)
            assertEquals(listOf("Renamed"), rolledBack.projects.map { it.name })
            assertEquals(CHAT_PROJECT, rolledBack.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(listOf(CHAT_PROJECT), rolledBack.archivedProjectIds())
            assertEquals(CHAT_PROJECT, rolledBack.projectList.deleteFeedback.single().projectId)
        }
    }

    @Test
    fun projectDeletionRetriesShortCircuitsOnReceiptAndSettlesConcurrent404() {
        val source = ProjectOrganizationService(additionalProjectId = otherProject)
        val otherDeletes = mutableListOf<String>()
        val service =
            object : ChatListService by source {
                override suspend fun deleteProject(projectId: String, eventId: String) {
                    if (projectId == otherProject) {
                        otherDeletes += eventId
                        source.publishDeletion(eventId, projectId)
                    } else source.deleteProject(projectId, eventId)
                }
            }
        var attempts = 0
        source.deleteResponse = {
            when (++attempts) {
                1 -> throw httpError(429, retryAfter = 5)
                2 -> throw httpError(503)
                else -> error("Should short-circuit after feed receipt")
            }
        }
        refreshedModelTest(service) { _, model ->
            deleteProject(model)
            assertEquals(1, source.deleteIds.size)
            model.deleteProject(CHAT_PROJECT)
            deleteProject(model, otherProject)
            assertEquals(1, source.deleteIds.size)
            assertEquals(1, otherDeletes.size)
            assertEquals(setOf(CHAT_PROJECT), model.state.projectList.pendingDeletes.keys)
            assertTrue(model.state.projects.none { it.id == otherProject })
            advanceAndRun(3_000)
            assertEquals(1, source.deleteIds.size)
            advanceAndRun(2_000)
            assertEquals(2, source.deleteIds.size)
            assertEquals(1, source.deleteIds.distinct().size)
            // Normal sync observes the deletion receipt during the second retry wait.
            source.publishDeletion(source.deleteIds.first())
            refreshMetadata(model)
            advanceAndRun(3_000)
            assertEquals(2, source.deleteIds.size)
            assertProjectDeletedAndSettled(model.state)
        }
        orgTest({
            archiveResponse = { _, _ ->
                throw httpError(429, retryAfter = 8L * 24 * 60 * 60)
            }
            deleteResponse = {
                publishDeletion(seqId(27))
                throw httpError(404)
            }
        }) { concurrent, model ->
            // Retry-After exceeding operation freshness stops immediately without replaying.
            assertTrue(model.setProjectArchived(CHAT_PROJECT, true))
            runCurrent()
            assertEquals(1, concurrent.archiveIds.size)
            assertFalse(model.state.projectList.organizing)
            assertNotEquals(true, model.singleProject.archived)
            deleteProject(model, settle = true)
            assertEquals(1, concurrent.deleteIds.size)
            assertProjectDeletedAndSettled(model.state)
        }
    }

    @Test
    fun projectDeletionDuringUnconfirmedMoveAvoidsOrphanGroupAndRestoresOnRollback() {
        val response = gate()
        orgTest({
            moveResponse = { _, _, _ -> }
            deleteResponse = {
                response.await()
                throw httpError(409)
            }
        }) { source, model ->
            source.chatReadUnavailable = true
            moveThread(model, CHAT_PERSONAL, CHAT_PROJECT)
            assertEquals(CHAT_PROJECT, model.state.thread(CHAT_PERSONAL).projectId)
            deleteProject(model)
            val deleting = model.state
            assertTrue(deleting.projects.isEmpty())
            assertNull(deleting.thread(CHAT_PERSONAL).projectId)
            assertNull(deleting.thread(CHAT_IN_PROJECT).projectId)
            assertEquals(1, chatListGroups(deleting).size)
            release(response)
            val rolledBack = model.state
            assertEquals(listOf(CHAT_PROJECT), rolledBack.projectIds)
            assertEquals(CHAT_PROJECT, rolledBack.thread(CHAT_PERSONAL).projectId)
            assertEquals(CHAT_PROJECT, rolledBack.projectList.deleteFeedback.single().projectId)
        }
    }
}

internal class ChatListProjectNameTest : ChatListTestFixture() {
    private val nameAtLimit = "a".repeat(119) + "🚀"

    @Test
    fun projectRenameChecksTheRenderedEditBeforeValidatingOrSending() {
        refreshedModelTest(HeldProjectRenameService(), settle = true) { service, model ->
            val names = WorkspaceNamePresentation()
            val project = model.singleProject
            names.openProject(project.id, restoreFocus = false, list = model.state)
            val editor = (names.editor as ProjectRename).editor
            fun edit(name: String): RenameForm {
                editor.field.input.setTextAndPlaceCursorAtEnd(name)
                return editor.form(project.name, enabled = true)
            }
            val rendered = edit("Beta")
            edit("Gamma")
            runStep { names.submitRename(editor, rendered, model) }
            assertTrue(service.sent.isEmpty())
            assertNull(editor.submitted)
            assertEquals("Gamma", editor.field.input.text.toString())

            val overlong = edit(nameAtLimit + "x")
            names.submitRename(editor, rendered, model)
            assertNull(editor.field.overlongSubmission)
            names.submitRename(editor, overlong, model)
            assertEquals(nameAtLimit + "x", editor.field.overlongSubmission)

            val valid = edit("\uFEFFBeta ")
            names.openProject(project.id, restoreFocus = false, list = model.state)
            runStep { names.submitRename(editor, valid, model) }
            assertTrue(service.sent.isEmpty())
            val active = (names.editor as ProjectRename).editor
            active.field.input.setTextAndPlaceCursorAtEnd("\uFEFFBeta ")
            runStep { names.submitRename(active, active.form(project.name, true), model) }
            assertEquals(listOf(checkNotNull(active.submitted).eventId), service.sent)
            release(service.response, settle = true)
            assertEquals("Beta", model.singleProject.name)
        }
    }

    @Test
    fun folderSuggestionKeepsTheLastWholeCodePointAndPlacesTheCursorAfterIt() {
        val editor = ProjectCreationEditor(restoreFocus = false)
        editor.selectFolder(ProjectFolder("host", "/home/${nameAtLimit}more", "/home", "Studio"))
        assertEquals(nameAtLimit, editor.field.submitProjectName())
        assertEquals(TextRange(nameAtLimit.length), editor.field.input.selection)
        assertEquals(editor.field.input.selection, editor.field.focusedSelection)

        val overlong = WorkspaceNameField(nameAtLimit + "x")
        assertNull(overlong.submitProjectName())
        assertEquals(nameAtLimit + "x", overlong.overlongSubmission)
    }

    @Test
    fun creationKeepsControlSeparatorsAndTrimsByteOrderMarks() {
        catchUpModelTest({
            createProjectWrite = { confirmedProject(it.name, it.id) }
        }) { _, model ->
            settleAfter { model.createProject("\uFEFF") }
            assertNull(model.state.projectList.creation)
            settleAfter { model.createProject("\uFEFF\u001C\uFEFF") }
            assertEquals("\u001C", model.singleProject.name)
        }
    }

    @Test
    fun renameUsesProjectWhitespaceForSubmissionAndChangeDetection() {
        val input = "\uFEFF\u001C\uFEFF"
        refreshedModelTest(HeldProjectRenameService(), settle = true) { service, model ->
            assertNull(renameProject(model, "\uFEFF"))
            assertEquals("\u001C", renameProject(model, input)?.name)
            release(service.response, settle = true)
            assertEquals("\u001C", model.singleProject.name)
            assertNull(renameProject(model, input))
        }
    }

    @Test
    fun creationChecksCodePointsAfterTrimmingTheName() {
        catchUpModelTest({
            createProjectWrite = { confirmedProject(it.name, it.id) }
        }) { _, model ->
            settleAfter { model.createProject(nameAtLimit + "x") }
            assertNull(model.state.projectList.creation)
            settleAfter { model.createProject("\uFEFF$nameAtLimit ") }
            assertEquals(nameAtLimit, model.singleProject.name)
        }
    }

    @Test
    fun renameChecksCodePointsAfterTrimmingTheName() {
        refreshedModelTest(HeldProjectRenameService(), settle = true) { service, model ->
            assertNull(renameProject(model, nameAtLimit + "x"))
            assertEquals(nameAtLimit, renameProject(model, " $nameAtLimit ")?.name)
            release(service.response, settle = true)
            assertEquals(nameAtLimit, model.singleProject.name)
        }
    }
}

internal class ChatListProjectMetadataModelTest : ChatListTestFixture() {
    @Test
    fun onlyAnAuthoritativeProjectAbsenceCanRecoverADraftDuringCatchUp() {
        val empty = ProjectListUiState(source = ChatListSource.Network, phase = Phase.Ready)
        assertTrue(empty.isDeletedForDraft(CHAT_PROJECT))
        assertFalse(empty.copy(source = ChatListSource.Cache).isDeletedForDraft(CHAT_PROJECT))
        assertFalse(empty.copy(phase = Phase.Loading).isDeletedForDraft(CHAT_PROJECT))
        for (phase in listOf(CreatePhase.Creating, CreatePhase.Checking, CreatePhase.Unconfirmed)) {
            val request = CreateProjectRequest(CHAT_PROJECT, CHAT_PROJECT, "Research")
            val creating = ProjectCreation(request, phase)
            assertFalse(empty.copy(creation = creating).isDeletedForDraft(CHAT_PROJECT))
        }
    }

    private fun cachedRenameTest(
        setup: HeldProjectRenameService.() -> Unit = {},
        exercise:
            suspend TestScope.(
                HeldProjectRenameService,
                CompletableDeferred<Unit>,
                ChatListModel,
                InMemoryChatListCache,
            ) -> Unit,
    ) = runTest {
        val initialRead = gate()
        val service = HeldProjectRenameService(initialRead).apply(setup)
        withCachedProjectRename(service) { model, cache ->
            exercise(service, initialRead, model, cache)
        }
    }

    @Test
    fun temporaryCreateAndMoveFailuresUseTheSameOperationAndLookItUpBeforeRetrying() {
        val calls = mutableListOf<Pair<String, String>>()
        catchUpModelTest({
            createProjectWrite = { request ->
                val projectId = request.id
                val name = request.name
                val fromThreadId = request.fromThreadId
                calls += "POST" to projectId
                assertEquals("Research", name)
                assertEquals(CHAT_PERSONAL, fromThreadId)
                if (calls.count { it.first == "POST" } == 1) throw httpError(503)
                confirmedProject(name, projectId, "a0")
            }
            projectDetailRead = { projectId ->
                calls += "GET" to projectId
                throw httpError(404)
            }
        }) { _, model ->
            runCurrent()
            runStep { model.createProject(" Research ", fromThreadId = CHAT_PERSONAL) }
            val creation = checkNotNull(model.state.projectList.creation)
            assertEquals(CreatePhase.Checking, creation.phase)
            assertTrue(model.state.projects.isEmpty())
            runStep { model.createProject("Another project") }
            assertEquals(listOf("POST" to creation.id), calls)
            advanceUntilIdle()
            val expectedValue =
                listOf("POST" to creation.id, "GET" to creation.id, "POST" to creation.id)
            assertEquals(expectedValue, calls)
            val expected = creation.copy(phase = CreatePhase.Confirmed)
            assertEquals(expected, model.state.projectList.creation)
            assertEquals(creation.id, model.singleProject.id)
        }
    }

    @Test
    fun onlyAbsolutePathsThatSurviveApiTrimmingCanBeBound() {
        for (path in
            listOf(
                "",
                "relative",
                "~/Project",
                "/x\n",
                "/a\rb",
                "/a\u0000b",
                "/Atlas ",
                "/Atlas\uFEFF",
            )) {
            assertFalse(path.validProjectPath())
        }
    }

    @Test
    fun folderAddressesKeepExactNamesAndStopAtHomeOrRoot() {
        fun checkFolder(
            home: String,
            path: String,
            address: String,
            name: String?,
            trail: List<String>,
        ) {
            val listing =
                FolderRead.Listing(path, trail.dropLast(1).lastOrNull(), home, emptyList(), false)
            val page = ProjectFolderBrowser.Page("host", "Studio", address)
            page.complete(checkNotNull(page.request), listing)
            val selected = checkNotNull(page.selection)
            assertEquals(trail, selected.breadcrumbs)
            assertEquals(address, ProjectFolder("host", selected.path, home, "Studio").displayPath)
            assertEquals(name, selected.path.projectFolderName())
        }
        checkFolder("/", "/", "~", null, listOf("/"))
        checkFolder("/", "/Atlas", "~/Atlas", "Atlas", listOf("/", "/Atlas"))
        checkFolder("/home", "/home", "~", "home", listOf("/home"))
        checkFolder(
            "/home",
            "/home2/Atlas",
            "/home2/Atlas",
            "Atlas",
            listOf("/", "/home2", "/home2/Atlas"),
        )
        checkFolder(
            "/",
            "/Atlas /notes",
            "~/Atlas /notes",
            "notes",
            listOf("/", "/Atlas ", "/Atlas /notes"),
        )
        val home = "/\u0301team\u0600"
        val name = "\u0301Work"
        checkFolder(home, "$home/$name", "~/$name", name, listOf(home, "$home/$name"))
    }

    @Test
    fun aFolderReplyMustMatchTheRequestedSpelling() {
        val listing = FolderRead.Listing("/home/é", "/home", "/home", emptyList(), false)
        for (address in listOf("~/e\u0301", "~/é ", "~/é//")) {
            val page = ProjectFolderBrowser.Page("host", "Studio", address)
            page.complete(checkNotNull(page.request), listing)
            assertNull(page.selection)
            assertNull(page.read?.listing)
        }
    }

    @Test
    fun projectFolderPathLimitCountsUnicodeCodePoints() {
        val path = "/📁" + "/folder".repeat(146)
        assertTrue(path.validProjectPath())
        assertFalse((path + "\u0301").validProjectPath())
    }

    @Test
    fun aFolderIsPartOfTheCreateAndMoveReceiptIdentity() {
        val writes = mutableListOf<CreateProjectRequest>()
        catchUpModelTest({
            createProjectWrite = {
                writes += it
                throw ApiFailure.IncompatibleResponse()
            }
            projectDetailRead = { throw httpError(404) }
        }) { _, model ->
            val folder = ProjectFolder("first", "/a", "/home", "Studio")
            for (choice in
                listOf(
                    folder,
                    folder.copy(home = "/new-home", computerName = "Renamed"),
                    folder.copy(path = "/b"),
                    folder.copy(path = "/b", connectionId = "second"),
                    null,
                )) {
                val name = if (writes.isEmpty()) "\uFEFFNotes " else " Notes "
                settleAfter { model.createProject(name, CHAT_PERSONAL, choice) }
                assertEquals(CreatePhase.Unconfirmed, model.state.projectList.creation?.phase)
            }
            assertEquals(5, writes.size)
            assertEquals(writes[0], writes[1])
            assertEquals(4, writes.distinctBy { it.id }.size)
            assertTrue(
                writes.all {
                    it.eventId == it.id && it.name == "Notes" && it.fromThreadId == CHAT_PERSONAL
                },
            )
            assertEquals(
                listOf("first", "first", "first", "second", null),
                writes.map { it.connectionId },
            )
            assertEquals(listOf("/a", "/a", "/b", "/b", null), writes.map { it.path })
        }
    }

    @Test
    fun editingAnUnconfirmedCreationStartsAnotherOperation() {
        val writes = mutableListOf<Pair<String, String>>()
        val lookups = mutableListOf<String>()
        catchUpModelTest({
            createProjectWrite = { request ->
                val projectId = request.id
                val name = request.name
                writes += projectId to name
                if (writes.size == 1) throw ApiFailure.IncompatibleResponse()
                confirmedProject(name, projectId, "a0")
            }
            projectDetailRead = { projectId ->
                lookups += projectId
                throw httpError(404)
            }
        }) { _, model ->
            settleAfter { model.createProject("First name") }
            val first = checkNotNull(model.state.projectList.creation)
            assertEquals(CreatePhase.Unconfirmed, first.phase)
            settleAfter { model.createProject("New name") }
            val created = model.singleProject
            assertNotEquals(first.id, created.id)
            assertEquals(listOf(first.id to "First name", created.id to "New name"), writes)
            assertEquals(listOf(first.id), lookups)
        }
    }

    @Test
    fun projectCreationTreatsRateLimitAsUnexecutedInsteadOfUnconfirmed() {
        var attempts = 0
        var lookups = 0
        catchUpModelTest({
            createProjectWrite = {
                attempts++
                throw httpError(429, retryAfter = 0L)
            }
            projectDetailRead = {
                lookups++
                throw httpError(404)
            }
        }) { _, model ->
            settleAfter { model.createProject("Launch") }
            assertEquals(3, attempts)
            assertEquals(0, lookups)
            assertEquals(CreatePhase.Rejected, model.state.projectList.creation?.phase)
        }
    }

    @Test
    fun projectRenamePublishesTheReturnedNameBeforeAnEarlierReadFinishes() {
        val earlierRead = gate()
        val readback = gate()
        val service = HeldProjectRenameService().apply { responseName = "Current name" }
        refreshedModelTest(service, settle = true) { _, model ->
            val submission = checkNotNull(renameProject(model, "Submitted name"))
            val exactEvent = projectEvent(name = submission.name, id = submission.eventId)
            service.receipt = exactEvent
            service.nextProjectRead = earlierRead
            refreshMetadata(model)
            release(service.response)
            assertEquals("Current name", model.singleProject.name)
            val expected = submission.eventId
            assertEquals(expected, model.state.projectList.confirmedRenameIds[CHAT_PROJECT])
            service.receipt = exactEvent.copy(id = CHAT_EVENT, seqId = 2, name = "Latest name")
            service.nextProjectRead = readback
            release(earlierRead)
            assertEquals("Current name", model.singleProject.name)
            release(readback, settle = true)
            assertEquals("Latest name", model.singleProject.name)
        }
    }

    @Test
    fun projectRenameKeepsItsReceiptWhileAnEarlierFeedResponseArrives() {
        val readback = gate()
        // An earlier rename and the write receipt can share the same wire timestamp.
        val earlierEvent = projectEvent(name = "Earlier remote name")
        cachedRenameTest(setup = { receipt = earlierEvent }) { service, earlierRead, model, _ ->
            assertNotNull(renameProject(model, "After"))
            assertEquals("Before", model.singleProject.name)
            release(service.response)
            assertEquals(Phase.Loading, model.state.projectsPhase)
            assertEquals("After", model.singleProject.name)
            service.nextProjectRead = readback
            service.receipt =
                earlierEvent.copy(id = service.sent.single(), seqId = 2, name = "After")
            release(earlierRead)
            assertEquals(Phase.Loading, model.state.projectsPhase)
            assertEquals("After", model.singleProject.name)
            release(readback, settle = true)
            assertEquals("After", model.singleProject.name)
        }
    }

    @Test
    fun rejectedCachedProjectRenameKeepsConfirmedNameWhileInitialReadIsHeld() =
        cachedRenameTest { service, initialRead, model, _ ->
            val projectReads = service.projectReads
            renameProject(model, "Rejected")
            assertEquals("Before", model.singleProject.name)
            reject(service.response, httpError(404), settle = true)
            val state = model.state
            assertEquals("Before", state.projects.single().name)
            assertNull(state.renamingProjectId)
            state.assertProjectRenameRejected(service.sent.single())
            assertEquals(projectReads, service.projectReads)
            assertEquals(1, service.sent.size)
            release(initialRead, settle = true)
            service.receipt = projectEvent(kind = ProjectEventKind.DELETED)
            refreshMetadata(model, settle = true)
            assertTrue(model.state.projects.isEmpty())
        }

    @Test
    fun unchangedProjectRefreshKeepsPendingRenameAndHidesAnUnavailableCollection() =
        cachedRenameTest { service, initialRead, model, _ ->
            renameProject(model, "Pending")
            assertEquals("Before", model.singleProject.name)
            release(initialRead, settle = true)
            val refreshed = model.state
            assertEquals(Phase.Ready, refreshed.projectsPhase)
            assertEquals(ChatListSource.Network, refreshed.projectsSource)
            assertEquals("Before", refreshed.projects.single().name)
            assertEquals(CHAT_PROJECT, refreshed.renamingProjectId)
            service.collectionUnavailable = true
            refreshMetadata(model, settle = true)
            val unavailable = model.state
            assertEquals(Phase.Failed, unavailable.projectsPhase)
            assertNull(unavailable.projectsSource)
            assertTrue(unavailable.projects.isEmpty())
            assertFalse(unavailable.canRenameProject(CHAT_PROJECT))
            reject(service.response, lostResponse("Lost response"), settle = true)
            assertTrue(model.state.projects.isEmpty())
            assertNull(model.state.renamingProjectId)
            service.collectionUnavailable = false
            refreshMetadata(model, settle = true)
            val recovered = model.state
            assertEquals(Phase.Ready, recovered.projectsPhase)
            assertEquals("Before", recovered.projects.single().name)
            assertTrue(recovered.canRenameProject(CHAT_PROJECT))
            assertEquals(0, service.projectSnapshots)
        }

    @Test
    fun cachedProjectRenameEndsBeforeTheInitialReadAndAppliesTheLateEventSilently() =
        cachedRenameTest { service, initialRead, model, cache ->
            renameProject(model, "After")
            val eventId = service.sent.single()
            assertEquals("Before", model.singleProject.name)
            assertEquals("Before", cache.savedProjectName())
            service.receipt = projectEvent(name = "After", id = eventId)
            reject(service.response, lostResponse("Lost response"))
            val failed = model.state
            assertEquals("Before", failed.projects.single().name)
            assertNull(failed.renamingProjectId)
            failed.assertProjectRenameRejected(eventId)
            release(initialRead, settle = true)
            // The held read captured its response before the mutation.
            assertEquals("Before", model.singleProject.name)
            refreshMetadata(model, settle = true)
            val state = model.state
            assertEquals(ChatListSource.Network, state.projectsSource)
            assertEquals("After", state.projects.single().name)
            assertAllNull(state.renamingProjectId, state.projectRenameRejection)
            assertNull(state.projectList.confirmedRenameIds[CHAT_PROJECT])
            assertEquals(eventId, checkNotNull(cache.loadProjects()).checkpoint.cursor.eventId)
            assertEquals("After", cache.savedProjectName())
        }

    @Test
    fun projectRenameIgnoresARejectionFromARetiredWorkspace() {
        var authorized = true
        refreshedModelTest(
            HeldProjectRenameService(),
            authorized = { authorized },
            settle = true,
        ) { service, model ->
            renameProject(model, "After")
            assertEquals(1, service.sent.size)
            authorized = false
            val replacementStore = ViewModelStore()
            val dispatcher = StandardTestDispatcher(testScheduler)
            try {
                val replacement =
                    createListModel(
                        replacementStore,
                        HeldProjectRenameService(projectName = "Other workspace"),
                        InMemoryChatListCache(),
                        dispatcher,
                        workspace = identity.copy(workspaceId = "org-b"),
                    )
                refreshAll(replacement, settle = true)
                val replacementProjects = replacement.state.projectList
                assertEquals("Other workspace", replacementProjects.rows.single().name)
                reject(service.response, httpError(404), settle = true)
                assertNull(model.state.projectRenameRejection)
                assertEquals(replacementProjects, replacement.state.projectList)
            } finally {
                runStep { replacementStore.clear() }
            }
        }
    }

    @Test
    fun observedProjectRenameReceiptTakesPrecedenceOverLateRejection() =
        refreshedModelTest(HeldProjectRenameService(), settle = true) { service, model ->
            val firstResponse = service.response
            renameProject(model, "After")
            val originalId = service.sent.single()
            service.receipt = projectEvent(name = "From another client")
            refreshMetadata(model, settle = true)
            assertEquals("From another client", model.singleProject.name)
            assertEquals(CHAT_PROJECT, model.state.renamingProjectId)
            service.receipt = projectEvent(name = "After", id = originalId, seqId = 2)
            refreshMetadata(model, settle = true)
            assertNull(model.state.renamingProjectId)
            service.response = gate()
            assertNotNull(renameProject(model, "Second name"))
            reject(firstResponse, httpError(409, "CONFLICT"))
            assertEquals(CHAT_PROJECT, model.state.renamingProjectId)
            assertNull(model.state.projectRenameRejection)
            assertEquals("After", model.singleProject.name)
            release(service.response, settle = true)
            val state = model.state
            assertEquals("Second name", state.projects.single().name)
            assertAllNull(state.projectRenameRejection, state.renamingProjectId)
        }

    @Test
    fun laterProjectRenameReceiptClearsOnlyItsRejection() =
        refreshedModelTest(HeldProjectRenameService(), settle = true) { service, model ->
            renameProject(model, "After")
            val originalId = service.sent.single()
            val unrelated = projectEvent(name = "After")
            val eventRead = gate()
            service.receipt = unrelated
            service.nextProjectRead = eventRead
            refreshMetadata(model)
            reject(service.response, httpError(409, "CONFLICT"))
            val rejection = ProjectRenameRejection(CHAT_PROJECT, originalId)
            val rejected = model.state
            assertEquals(Phase.Loading, rejected.projectsPhase)
            assertEquals("Before", rejected.projects.single().name)
            assertEquals(rejection, rejected.projectRenameRejection)
            release(eventRead, settle = true)
            val afterUnrelatedReceipt = model.state
            assertEquals("After", afterUnrelatedReceipt.projects.single().name)
            assertEquals(rejection, afterUnrelatedReceipt.projectRenameRejection)
            assertNull(afterUnrelatedReceipt.projectList.confirmedRenameIds[CHAT_PROJECT])
            service.receipt = unrelated.copy(id = originalId, seqId = 2)
            refreshMetadata(model, settle = true)
            val afterMatchingReceipt = model.state
            assertEquals("After", afterMatchingReceipt.projects.single().name)
            assertNull(afterMatchingReceipt.projectRenameRejection)
            assertNull(afterMatchingReceipt.projectList.confirmedRenameIds[CHAT_PROJECT])
        }

    @Test
    fun projectRenameKeepsTheAttemptedNameAfterAConnectionFailure() =
        refreshedModelTest(HeldProjectRenameService(), settle = true) { service, model ->
            renameProject(model, "Field notes")
            assertEquals("Before", model.singleProject.name)
            reject(service.response, connectFailure(), settle = true)
            val failed = model.state
            assertEquals("Before", failed.projects.single().name)
            val eventId = service.sent.single()
            failed.assertProjectRenameRejected(eventId)
            service.receipt = projectEvent(name = "Field notes")
            service.response = CompletableDeferred(Unit)
            val next = checkNotNull(renameProject(model, "Field notes", settle = true))
            assertNotEquals(eventId, next.eventId)
            assertEquals(listOf(eventId, next.eventId), service.sent)
            assertEquals("Field notes", model.singleProject.name)
        }

    @Test
    fun projectRefreshHandlesExpiredCursorReplacement() {
        val project = projectItem("Before")
        var snapshot = ProjectSnapshotVariant1(listOf(project), null, 0)
        settledModelTest({
            projectSnapshotRead = { snapshot }
            projectEventsRead = { since ->
                if (since < snapshot.latestSeqId) throw httpError(410)
                EmptyProjectEvents
            }
        }) { _, model ->
            assertEquals("Before", model.singleProject.name)
            snapshot =
                ProjectSnapshotVariant1(listOf(project.copy(name = "Replacement")), CHAT_EVENT, 17)
            refreshMetadata(model, settle = true)
            val replaced = model.state
            assertEquals(Phase.Ready, replaced.projectsPhase)
            assertEquals("Replacement", replaced.projects.single().name)
            refreshMetadata(model, settle = true)
            assertEquals(replaced.projectList, model.state.projectList)
        }
    }

    @Test
    fun heldProjectSnapshotDoesNotBlockTheListAndFailureRetainsConfirmedContent() = runTest {
        val cache = InMemoryChatListCache()
        val snapshot = deferred<ProjectSnapshot>()
        val service = Service().apply { projectSnapshotRead = { snapshot.await() } }
        try {
            withRefreshedModel(service, cache = cache) { model ->
                assertEquals(ChatListSource.Network, model.state.source)
                assertEquals("Personal chat", model.singleThread.title)
                assertEquals(Phase.Ready, model.state.indicatorsPhase)
                reject(snapshot, IOException("offline"), settle = true)
                assertEquals(Phase.Failed, model.state.projectsPhase)
                assertEquals("Personal chat", model.singleThread.title)
            }
        } finally {
            snapshot.cancel()
        }
        assertEquals("Personal chat", cache.savedChatTitle())
    }
}

internal class ChatListPinModelTest : ChatListTestFixture() {
    private val outsideFirst = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
    private val outsideSecond = "33333333-3333-4333-8333-333333333333"
    private val outsideThird = CHAT_PERSONAL
    private val projectPinned = CHAT_IN_PROJECT
    private val projectUnpinned = "44444444-4444-4444-8444-444444444444"

    private fun ChatListUiState.assertPinLockState(locked: Boolean, checkProject: Boolean = false) {
        val actions = actionsFor(outsideThird)
        assertEquals(!locked, Action.Unpin in actions)
        assertEquals(!locked, Action.MovePinUp in actions)
        if (checkProject) assertTrue(Action.Pin in actionsFor(projectUnpinned, CHAT_PROJECT))
    }

    private fun backToBackPinEvents(existing: String, first: String, second: String) =
        mutableListOf(
            chatEventWire(id = seqId(17), thread = existing),
            pinEvent(seqId(18), 18, existing, "pinned", "a0"),
            chatEventWire(id = seqId(19), seq = 19, thread = first),
            chatEventWire(id = seqId(20), seq = 20, thread = second),
        )

    private fun twoGroupPinEvents() =
        (pinnedEvents(outsideFirst, outsideSecond, outsideThird) +
                listOf(
                    projectMemberEvent(25, projectPinned),
                    pinEvent(seqId(26), 26, projectPinned, "pinned", "a0"),
                    projectMemberEvent(27, projectUnpinned),
                ))
            .toMutableList()

    private fun Service.gatedPinEventsRead(
        events: List<String>,
        readback: CompletableDeferred<Unit>,
    ) {
        eventsRead = { since ->
            if (since != null) readback.await()
            page(events)
        }
    }

    @Test
    fun unreadFilterMovesNextToTheVisiblePinAndPreservesOtherRanks() {
        val first = outsideFirst
        val hidden = CHAT_IN_PROJECT
        val last = CHAT_PERSONAL
        val events = pinnedEvents(first, hidden, last).toMutableList()
        val writes = mutableListOf<String>()
        settledModelTest({
            eventsRead = { page(events) }
            pinReorderWrite = { threadId, pinOrder, eventId ->
                writes.add(threadId)
                events.add(pinEvent(eventId, 23, threadId, pinOrder = pinOrder))
            }
            statusRead = {
                Indicators(
                    mapOf(first to IndicatorValue.UNREAD, last to IndicatorValue.UNREAD),
                    mapOf(first to CHAT_DATE, last to CHAT_DATE),
                )
            }
        }) { _, model ->
            model.selectFilter(Filter.Unread)
            assertEquals(listOf(first, last), model.state.singleGroupIds())
            runRowAction(model, Action.MovePinUp, last, settle = true)
            val state = model.state
            assertEquals(listOf(last), writes)
            assertEquals(listOf(last, first), state.singleGroupIds())
            assertEquals(listOf(last, first, hidden), state.threadIds())
            assertEquals("a0", state.thread(hidden).pinOrder)
        }
    }

    @Test
    fun aPinMoveRetryUsesTheConfirmedOrderAndAcceptsAnAuthoritativeRank() {
        val first = outsideFirst
        val middle = CHAT_IN_PROJECT
        val last = CHAT_PERSONAL
        val events = pinnedEvents(first, middle, last, pinOrder = { "a$it" }).toMutableList()
        val requested = mutableListOf<String>()
        refreshedModelTest({
            eventsRead = { page(events) }
            pinReorderWrite = { threadId, pinOrder, _ ->
                assertEquals(first, threadId)
                requested.add(pinOrder)
                if (requested.size == 1) throw lostResponse()
                throw connectFailure("Request not delivered")
            }
        }) { _, model ->
            runRowAction(model, Action.MovePinDown, first)
            assertEquals(listOf(first, middle, last), model.state.threadIds())
            assertEquals(Action.MovePinDown, model.state.failedRowAction?.action)
            model.dismissRowActionFailure(checkNotNull(model.state.failedRowAction))
            runRowAction(model, Action.MovePinDown, first)
            events.add(pinEvent(HISTORY_LAST_EVENT, 23, first, pinOrder = "a1V"))
            refreshList(model)
            advanceAndRun(3_000)
            val confirmed = model.state
            assertEquals(listOf("a1V", "a1V"), requested)
            assertEquals(listOf(middle, first, last), confirmed.threadIds())
            assertNull(confirmed.failedRowAction)
        }
    }

    @Test
    fun rejectedPinReorderKeepsTheSubmittedStepAndDiscardsTheUnsentStep() {
        val moved = outsideFirst
        val next = CHAT_IN_PROJECT
        val rejected = outsideSecond
        val submitted = CHAT_PERSONAL
        val events = pinnedEvents(moved, next, rejected, submitted).toMutableList()
        val hold = gate()
        val readback = gate()
        val requested = mutableListOf<String>()
        refreshedModelTest({
            gatedPinEventsRead(events, readback)
            pinReorderWrite = { threadId, pinOrder, eventId ->
                requested.add(threadId)
                if (threadId == rejected) {
                    hold.await()
                    throw httpError(400)
                }
                events.add(pinEvent(eventId, 25, threadId, pinOrder = pinOrder))
            }
        }) { _, model ->
            runRowAction(model, Action.MovePinDown, moved)
            assertEquals(listOf(next, moved, rejected, submitted), model.state.threadIds())
            release(hold)
            val partial = model.state
            assertEquals(Phase.Loading, partial.listPhase)
            assertEquals(Action.MovePinDown, partial.failedRowAction?.action)
            assertEquals(listOf(submitted, rejected), requested)
            val expected = mapOf(moved to "a0", next to "a0", rejected to "a0", submitted to "a3")
            assertEquals(expected, partial.threads.associate { it.id to it.pinOrder })
            events.add(pinEvent(HISTORY_LAST_EVENT, 26, submitted, pinOrder = "a4"))
            release(readback)
            assertTrue(model.state.pendingRowActions.isEmpty())
            assertEquals("a4", model.state.thread(submitted).pinOrder)
        }
    }

    @Test
    fun aPartialPinMoveRestoresItsUnknownRankAndAppliesTheLateEvent() {
        val moved = outsideFirst
        val submitted = CHAT_PERSONAL
        val events = pinnedEvents(moved, CHAT_IN_PROJECT, submitted).toMutableList()
        val attempted = mutableListOf<String>()
        var readUnavailable = false
        refreshedModelTest({
            eventsRead = { since ->
                if (since != null && readUnavailable) throw httpError(503)
                page(events)
            }
            pinReorderWrite = { threadId, _, _ ->
                attempted.add(threadId)
                throw lostResponse()
            }
        }) { _, model ->
            runRowAction(model, Action.MovePinDown, moved)
            val partial = model.state
            val failure = checkNotNull(partial.failedRowAction)
            assertEquals(Action.MovePinDown, failure.action)
            assertEquals("a0", partial.thread(moved).pinOrder)
            assertEquals("a0", partial.thread(submitted).pinOrder)
            readUnavailable = true
            model.refreshList()
            runStep { model.dismissRowActionFailure(failure) }
            val retrying = model.state
            assertEquals(ChatListReadFailure.Retrying, retrying.listReadFailure)
            assertEquals("a0", retrying.thread(submitted).pinOrder)
            readUnavailable = false
            advanceAndRun(3_000)
            val recovered = model.state
            assertEquals(Phase.Ready, recovered.listPhase)
            assertEquals("a0", recovered.thread(submitted).pinOrder)
            assertEquals("a0", recovered.confirmedThread(submitted).pinOrder)
            events.add(pinEvent(HISTORY_LAST_EVENT, 23, submitted, pinOrder = "a2"))
            refreshList(model)
            assertEquals("a2", model.state.confirmedThread(submitted).pinOrder)
            assertEquals(listOf(submitted), attempted)
        }
    }

    @Test
    fun backToBackPinningInSameGroupUsesOptimisticRanksWhileWriteAndReadbackWait() {
        val existing = outsideFirst
        val first = CHAT_PERSONAL
        val second = CHAT_IN_PROJECT
        val events = backToBackPinEvents(existing, first, second)
        val firstWrite = gate()
        val secondWrite = gate()
        val readback = gate()
        val writes = mutableListOf<Pair<String, String?>>()
        var nextSeq = 21L
        refreshedModelTest({
            gatedPinEventsRead(events, readback)
            pinWrite = { threadId, pinOrder, eventId ->
                writes += threadId to pinOrder
                if (threadId == first) firstWrite.await() else secondWrite.await()
                events += pinEvent(eventId, nextSeq++, threadId, "pinned", pinOrder)
            }
        }) { _, model ->
            runRowAction(model, Action.Pin, first)
            val afterFirst = model.state
            assertEquals(Action.Pin, afterFirst.pendingRowActions[first])
            assertTrue(Action.Pin in afterFirst.actionsFor(second))
            assertTrue(Action.Unpin in afterFirst.actionsFor(existing))
            runRowAction(model, Action.Pin, second)
            assertEquals(listOf(second, first, existing), model.state.threadIds())
            val firstRank = checkNotNull(writes.single { it.first == first }.second)
            val secondRank = checkNotNull(writes.single { it.first == second }.second)
            assertTrue(secondRank < firstRank && firstRank < "a0")
            firstWrite.complete(Unit)
            release(secondWrite)
            // Even while confirmation readback is held, pin actions stay available on other rows.
            assertTrue(Action.MovePinUp in model.state.actionsFor(existing))
            release(readback)
            val settled = model.state
            assertTrue(settled.pendingRowActions.isEmpty())
            assertEquals(listOf(second, first, existing), settled.confirmedThreads.map { it.id })
        }
    }

    @Test
    fun rejectedFirstBackToBackPinLeavesSecondPinValidlyOrdered() {
        val existing = outsideFirst
        val first = CHAT_PERSONAL
        val second = CHAT_IN_PROJECT
        val events = backToBackPinEvents(existing, first, second)
        val firstWrite = gate()
        refreshedModelTest({
            eventsRead = { page(events) }
            pinWrite = { threadId, pinOrder, eventId ->
                if (threadId == first) {
                    firstWrite.await()
                    throw httpError(400)
                }
                events += pinEvent(eventId, 21, threadId, "pinned", pinOrder)
            }
        }) { _, model ->
            runRowAction(model, Action.Pin, first)
            runRowAction(model, Action.Pin, second)
            release(firstWrite)
            val settled = model.state
            assertEquals(Action.Pin, settled.failedRowAction?.action)
            assertEquals(listOf(second, existing, first), settled.threadIds())
            assertNull(settled.thread(first).pinnedAt)
            assertNotNull(settled.thread(second).pinnedAt)
            assertTrue(checkNotNull(settled.thread(second).pinOrder) < "a0")
        }
    }

    @Test
    fun pinReorderLocksOwnGroupOnlyDuringSubmitAndNeverBlocksOtherGroupsOrUnpin() {
        val events = twoGroupPinEvents()
        val reorderWrite = gate()
        val unpinWrite = gate()
        val readback = gate()
        var nextSeq = 28L
        refreshedModelTest({
            gatedPinEventsRead(events, readback)
            projectSnapshotRead = { singleProjectSnapshot() }
            pinReorderWrite = { threadId, pinOrder, eventId ->
                reorderWrite.await()
                events += pinEvent(eventId, nextSeq++, threadId, pinOrder = pinOrder)
            }
            pinWrite = { threadId, pinOrder, eventId ->
                if (pinOrder == null) unpinWrite.await()
                val kind = if (pinOrder == null) "unpinned" else "pinned"
                events += pinEvent(eventId, nextSeq++, threadId, kind, pinOrder)
            }
        }) { _, model ->
            // Start tied-suffix MovePinDown in Outside Projects and hold it during submit.
            runRowAction(model, Action.MovePinDown, outsideFirst)
            val duringSubmit = model.state
            // Same group locks Pin/Unpin/MovePin* while tied-suffix reorder writes are in flight;
            // independent Project group remains completely unlocked (including Conversation Unpin).
            duringSubmit.assertPinLockState(locked = true, checkProject = true)
            assertFalse(Action.Unpin in duringSubmit.rowActions(duringSubmit.thread(outsideThird)))
            assertTrue(Action.Unpin in duringSubmit.actionsFor(projectPinned, CHAT_PROJECT))
            assertTrue(Action.Unpin in duringSubmit.rowActions(duringSubmit.thread(projectPinned)))
            // Unpin in Project group never blocks pinning another chat in that same Project group.
            runRowAction(model, Action.Unpin, projectPinned)
            assertTrue(Action.Pin in model.state.actionsFor(projectUnpinned, CHAT_PROJECT))
            // Releasing submit unlocks Outside Projects immediately even while awaitListRead waits.
            release(reorderWrite)
            model.state.assertPinLockState(locked = false)
            unpinWrite.complete(Unit)
            release(readback)
            assertTrue(model.state.pendingRowActions.isEmpty())
            assertTrue(model.state.activePinOrderLocks.isEmpty())
        }
    }

    @Test
    fun pinActionsRemainAvailableOnNetworkReadFailureWhileCacheWaitsForNetwork() = runTest {
        val cache = InMemoryChatListCache()
        val firstChat = confirmedChat(pinnedAt = CHAT_DATE, pinOrder = "a0")
        val secondChat = confirmedChat(CHAT_IN_PROJECT, "Second")
        val cursor = ChatCursor(CHAT_EVENT, 17)
        val archive = ChatArchive(listOf(firstChat, secondChat))
        cache.save(ChatCheckpoint(archive, cursor, emptyList(), cursor), 100L)
        val initialRead = gate()
        var failFollowUpRead = false
        val events =
            mutableListOf(
                chatEventWire(id = seqId(18), seq = 18),
                pinEvent(seqId(19), 19, CHAT_PERSONAL, "pinned", "a0"),
                chatEventWire(id = seqId(20), seq = 20, thread = CHAT_IN_PROJECT),
            )
        val source =
            Service().apply {
                eventsRead = { since ->
                    if (since == 17L && !initialRead.isCompleted) initialRead.await()
                    if (failFollowUpRead) throw httpError(500)
                    page(events)
                }
            }
        withRefreshedModel(source, cache = cache) { model ->
            val cached = model.state
            assertEquals(ChatListSource.Cache, cached.source)
            assertFalse(Action.Pin in cached.actionsFor(CHAT_IN_PROJECT))
            release(initialRead)
            assertEquals(ChatListSource.Network, model.state.source)
            failFollowUpRead = true
            refreshList(model)
            val failed = model.state
            assertEquals(Phase.Failed, failed.listPhase)
            assertEquals(ChatListReadFailure.Retrying, failed.listReadFailure)
            assertTrue(Action.Pin in failed.actionsFor(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun moveProjectOnlyGatesDeletionOfInvolvedProjectsDuringSubmit() {
        val otherProject = "55555555-5555-4555-8555-555555555555"
        val source = ProjectOrganizationService(additionalProjectId = otherProject)
        val moveWrite = gate()
        val readback = gate()
        var blockReadback = false
        val wrapped =
            object : ChatListService by source {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    if (blockReadback && since != null) readback.await()
                    return source.chatEvents(since)
                }
            }
        source.moveResponse = { thread, project, event ->
            moveWrite.await()
            source.publishMembership(thread, project, event)
        }
        refreshedModelTest(wrapped) { _, model ->
            assertTrue(model.state.canDeleteProject(CHAT_PROJECT))
            assertTrue(model.state.canDeleteProject(otherProject))
            blockReadback = true
            moveThread(model, CHAT_PERSONAL, CHAT_PROJECT)
            val duringSubmit = model.state
            assertFalse(duringSubmit.canDeleteProject(CHAT_PROJECT))
            assertTrue(duringSubmit.canDeleteProject(otherProject))
            release(moveWrite)
            val duringReadback = model.state
            assertEquals(Action.MoveProject, duringReadback.pendingRowActions[CHAT_PERSONAL])
            assertTrue(duringReadback.canDeleteProject(CHAT_PROJECT))
            assertTrue(duringReadback.canDeleteProject(otherProject))
            release(readback)
            assertTrue(model.state.pendingRowActions.isEmpty())
            assertTrue(model.state.inFlightProjectMoves.isEmpty())
        }
    }

    @Test
    fun uncertainPinMoveKeepsOwnGroupLockUntilReadbackSettlesWhileLeavingOtherGroupsUnlocked() {
        val events = twoGroupPinEvents()
        val readback = gate()
        refreshedModelTest({
            gatedPinEventsRead(events, readback)
            projectSnapshotRead = { singleProjectSnapshot() }
            pinReorderWrite = { _, _, _ -> throw lostResponse() }
        }) { _, model ->
            runRowAction(model, Action.MovePinDown, outsideFirst)
            // While confirm waits for readback on the uncertain write, own group stays locked.
            val waitingReadback = model.state
            assertTrue(outsideFirst in waitingReadback.activePinOrderLocks)
            waitingReadback.assertPinLockState(locked = true, checkProject = true)
            release(readback)
            val settled = model.state
            assertEquals(Action.MovePinDown, settled.failedRowAction?.action)
            assertTrue(settled.pendingRowActions.isEmpty())
            assertTrue(settled.activePinOrderLocks.isEmpty())
            settled.assertPinLockState(locked = false)
        }
    }
}

internal class ChatListUnreadReconciliationModelTest : ChatListTestFixture() {
    @Test
    fun earlierUnreadReadbackCannotUndoAReadWithoutAPreviousWatermark() {
        val unreadReadback = deferred<Indicators>()
        val readResponse = deferred<ReadState>()
        val unread = unreadIndicators()
        settledModelTest({
            statusRead = { EmptyIndicators }
            unreadWrite = { ReadState(null) }
            readWrite = { _, _ -> readResponse.await() }
        }) { source, model ->
            source.statusRead = { unreadReadback.await() }
            runRowAction(model, Action.MarkUnread)
            assertTrue(model.isUnread())
            runRowAction(model, Action.MarkRead)
            assertFalse(model.isUnread())
            complete(unreadReadback, unread)
            assertFalse(model.isUnread())
            source.statusRead = { unread }
            reject(readResponse, httpError(404), settle = true)
            assertTrue(model.isUnread())
        }
    }

    @Test
    fun rejectedUnreadKeepsAnEarlierReadReceiptWhileIndicatorsArePending() {
        val readback = deferred<Indicators>()
        settledModelTest({
            statusRead = { unreadIndicators() }
            readWrite = { _, _ -> ReadState(CHAT_DATE) }
            unreadWrite = { throw httpError(404) }
        }) { source, model ->
            source.statusRead = { readback.await() }
            runRowAction(model, Action.MarkRead)
            assertFalse(model.isUnread())
            model.performRowAction(CHAT_PERSONAL, Action.MarkUnread)
            assertTrue(model.isUnread())
            runCurrent()
            assertFalse(model.isUnread())
            assertEquals(Action.MarkUnread, model.state.failedRowAction?.action)
            model.dismissRowActionFailure(checkNotNull(model.state.failedRowAction))
            reject(readback, IOException("status unavailable"), settle = true)
            assertEquals(Phase.Failed, model.state.indicatorsPhase)
            assertNull(model.state.failedRowAction)
            assertFalse(model.isUnread())
            source.statusRead = { EmptyIndicators }
            refreshIndicators(model, settle = true)
            assertFalse(model.isUnread())
        }
    }

    @Test
    fun indicatorRefreshConfirmsALostUnreadResponseOutsideTheUnreadWindow() {
        var lastReadAt: String? = CHAT_DATE
        var writes = 0
        refreshedModelTest({
            statusRead = { EmptyIndicators }
            unreadWrite = {
                writes++
                throw lostResponse()
            }
            detailRead = { ThreadDetail(lastReadAt) }
        }) { _, model ->
            runRowAction(model, Action.MarkUnread)
            val pending = model.state
            assertFalse(pending.isUnread(CHAT_PERSONAL))
            assertEquals(Action.MarkUnread, pending.failedRowAction?.action)
            model.dismissRowActionFailure(checkNotNull(pending.failedRowAction))
            lastReadAt = null
            refreshIndicators(model)
            model.state.assertRowIdle(checkUndo = true, checkReadIntents = true)
            assertEquals(1, writes)
        }
    }

    private fun lostReadThenUnreadTest(
        setup: Service.() -> Unit,
        exercise:
            suspend TestScope.(
                Service,
                ChatListModel,
                CompletableDeferred<Indicators>,
                suspend () -> Indicators,
            ) -> Unit,
    ) {
        val firstReadback = deferred<Indicators>()
        refreshedModelTest({
            statusRead = { unreadIndicators() }
            readWrite = { _, _ -> throw lostResponse() }
            detailRead = { ThreadDetail(null) }
            setup()
        }) { source, model ->
            val unreadSnapshot = source.statusRead
            source.statusRead = { firstReadback.await() }
            runRowAction(model, Action.MarkRead)
            assertFalse(model.isUnread())
            runRowAction(model, Action.MarkUnread)
            exercise(source, model, firstReadback, unreadSnapshot)
        }
    }

    @Test
    fun canonical401FromReadCursorConfirmationReachesTheSessionOwner() {
        val rejected = httpError(401)
        val failures = mutableListOf<Exception>()
        var confirmations = 0
        refreshedModelTest(
            onFailure = { failures.add(it) },
            setup = {
                statusRead = { EmptyIndicators }
                unreadWrite = { throw lostResponse() }
                detailRead = {
                    confirmations++
                    throw rejected
                }
            },
        ) { _, model ->
            runRowAction(model, Action.MarkUnread)
            assertEquals(1, confirmations)
            assertTrue(failures.contains(rejected))
        }
    }

    @Test
    fun anOldUnreadSnapshotCannotConfirmTheInverseOfAnUnconfirmedRead() {
        var lastReadAt: String? = null
        lostReadThenUnreadTest({
            readWrite = { _, _ -> throw lostResponse("Read response lost") }
            unreadWrite = { throw lostResponse("Unread response lost") }
            detailRead = { ThreadDetail(lastReadAt) }
        }) { source, model, firstReadback, unreadSnapshot ->
            source.statusRead = unreadSnapshot
            complete(firstReadback, unreadSnapshot())
            val pending = checkNotNull(model.state.failedRowAction)
            assertEquals(Action.MarkUnread, pending.action)
            assertTrue(model.isUnread())
            // The first write appears after the indicator snapshot was taken.
            lastReadAt = CHAT_DATE
            refreshIndicators(model)
            assertSame(pending, model.state.failedRowAction)
            assertTrue(model.isUnread())
            lastReadAt = null
            model.dismissRowActionFailure(pending)
            refreshIndicators(model)
            val confirmed = model.state
            assertTrue(confirmed.isUnread(CHAT_PERSONAL))
            confirmed.assertRowIdle(checkUndo = true, checkReadIntents = true)
        }
    }

    @Test
    fun unreadWriteWinsOverEarlierUnconfirmedReadEvenAfterRetry() {
        lostReadThenUnreadTest(setup = { unreadWrite = { ReadState(null) } }) {
            source,
            model,
            firstReadback,
            unreadSnapshot ->
            source.statusRead = unreadSnapshot
            complete(firstReadback, EmptyIndicators)
            assertTrue(model.isUnread())
            model.state.assertRowIdle(checkReadIntents = true)
        }
        var unreadWrites = 0
        lostReadThenUnreadTest({
            unreadWrite = {
                if (++unreadWrites == 1) throw connectFailure("Request not delivered")
                ReadState(null)
            }
        }) { source, model, firstReadback, unreadSnapshot ->
            assertEquals(1, unreadWrites)
            advanceAndRun(3_000)
            assertEquals(2, unreadWrites)
            source.statusRead = unreadSnapshot
            complete(firstReadback, unreadSnapshot())
            assertTrue(model.isUnread())
            assertNull(model.state.failedRowAction)
        }
    }

    @Test
    fun aRetryPreflightCannotEraseANewerUnreadSnapshot() {
        var confirmedReadAt: String? = null
        var writes = 0
        refreshedModelTest({
            statusRead = {
                if (confirmedReadAt == null) unreadIndicators() else EmptyIndicators
            }
            readWrite = { _, _ ->
                writes++
                throw connectFailure("Request not delivered")
            }
            detailRead = {
                val snapshot = ThreadDetail(confirmedReadAt)
                // Another client marks unread before the trailing indicators request.
                confirmedReadAt = null
                snapshot
            }
        }) { _, model ->
            model.selectFilter(Filter.Unread)
            runRowAction(model, Action.MarkRead)
            assertFalse(model.isUnread())
            confirmedReadAt = CHAT_DATE
            advanceAndRun(3_000)
            val settled = model.state
            assertEquals(1, writes)
            assertTrue(settled.isUnread(CHAT_PERSONAL))
            settled.assertRowIdle(checkUndo = true, checkFailed = false, checkReadIntents = true)
        }
    }

    @Test
    fun ambiguousUnreadWriteRollsBackOfflineAndReconcilesAfterReconnect() {
        val response = deferred<ReadState>()
        settledModelTest({
            statusRead = { EmptyIndicators }
            unreadWrite = { response.await() }
        }) { source, model ->
            runRowAction(model, Action.MarkUnread)
            assertTrue(model.isUnread())
            source.statusRead = { throw IOException("offline") }
            reject(response, IOException("response lost"), settle = true)
            assertEquals(Phase.Failed, model.state.indicatorsPhase)
            assertEquals(Action.MarkUnread, model.state.failedRowAction?.action)
            assertFalse(model.isUnread())
            source.statusRead = { unreadIndicators() }
            refreshIndicators(model, settle = true)
            assertTrue(model.isUnread())
            assertTrue(model.state.readIntents.isEmpty())
        }
    }

    @Test
    fun aRejectedUnmuteKeepsItsReadReceiptWhileIndicatorsAreHeld() {
        val refresh = deferred<Indicators>()
        val service =
            MuteService(initiallyMuted = true).apply {
                muteWrite = { _, _, _ -> throw httpError(400) }
            }
        refreshedModelTest(service) { source, model ->
            assertTrue(model.isUnread())
            source.statusRead = { refresh.await() }
            runRowAction(model, Action.Unmute)
            val state = model.state
            assertTrue(state.threads.single().muted == true)
            assertFalse(state.isUnread(CHAT_PERSONAL))
            assertTrue(state.pendingRowActions.isEmpty())
            assertEquals(Phase.Loading, state.indicatorsPhase)
            assertEquals(Action.Unmute, state.failedRowAction?.action)
            complete(refresh, EmptyIndicators)
            assertFalse(model.isUnread())
        }
    }

    @Test
    fun unmuteConfirmsListIndependentlyOfIndicatorReadbackFailure() {
        val oldStatus = deferred<Indicators>()
        val service = MuteService(initiallyMuted = true, initialUnread = EmptyIndicators)
        refreshedModelTest(service, settle = true) { source, model ->
            source.statusRead = { oldStatus.await() }
            refreshIndicators(model)
            source.statusRead = { throw IOException("offline") }
            runRowAction(model, Action.Unmute)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            assertEquals(false, model.singleThread.muted)
            assertEquals(Phase.Ready, model.state.listPhase)
            runRowAction(model, Action.Mute)
            assertEquals(true, model.singleThread.muted)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            source.listRead = { throw IOException("offline") }
            complete(
                oldStatus,
                Indicators(
                    mapOf(
                        CHAT_PERSONAL to IndicatorValue.UNREAD,
                        CHAT_IN_PROJECT to IndicatorValue.ACTIVE,
                    ),
                    mapOf(CHAT_PERSONAL to CHAT_DATE),
                ),
                settle = true,
            )
            val state = model.state
            assertEquals(true, state.threads.single().muted)
            state.assertRowIdle()
            model.assertPhases(list = Phase.Ready, indicators = Phase.Failed)
            val indicators = checkNotNull(state.indicators)
            assertEquals(activeIndicators(CHAT_IN_PROJECT).threads, indicators.threads)
            assertTrue(indicators.unreadAt.isEmpty())
        }
    }

    @Test
    fun failedIndicatorWriteReadbackContinuesTheExistingBackoff() {
        val attempts = mutableListOf<Long>()
        refreshedModelTest(
            wallMillis = { 1_000L },
            setup = {
                statusRead = { unreadOnly() }
                readWrite = { _, _ -> ReadState(CHAT_DATE) }
            },
        ) { service, model ->
            model.selectFilter(Filter.Unread)
            assertTrue(model.isUnread())
            val startedAt = testScheduler.currentTime
            service.statusRead = {
                attempts.add(testScheduler.currentTime - startedAt)
                when (attempts.size) {
                    1,
                    2,
                    4 -> throw httpError(503)
                    3 -> throw httpError(429, retryAfter = 5)
                    else -> EmptyIndicators
                }
            }
            refreshIndicators(model)
            advanceTimeBy(4_000)
            assertEquals(listOf(0L, 3_000L), attempts)
            assertNull(model.state.indicatorsRefreshFailureOrder)
            runRowAction(model, Action.MarkRead)
            assertEquals(listOf(0L, 3_000L, 4_000L), attempts)
            assertFalse(model.state.listRetryProgressVisible)
            assertFalse(model.isUnread())
            assertFalse(CHAT_PERSONAL in model.state.pendingRowActions)
            model.selectFilter(Filter.Archived)
            model.selectFilter(Filter.Unread)
            assertAtBoundary(5_000, 3, 4) { attempts.size }
            assertEquals(listOf(0L, 3_000L, 4_000L, 9_000L), attempts)
            advanceAndRun(5_999)
            assertEquals(4, attempts.size)
            advanceAndRun(1)
            assertEquals(listOf(0L, 3_000L, 4_000L, 9_000L, 15_000L), attempts)
            assertEquals(emptyMap<String, String>(), model.state.displayUnreadAt)
            assertNull(model.state.indicatorsRefreshFailureOrder)
        }
    }
}

internal class ChatListIndicatorReadBatchModelTest : ChatListTestFixture() {
    private val thirdChat = "88888888-8888-4888-8888-888888888888"
    private val threadIds = listOf(CHAT_PERSONAL, CHAT_IN_PROJECT, thirdChat)
    private val unread = Indicators(emptyMap(), threadIds.associateWith { CHAT_DATE })

    private inner class HeldIndicatorsService : Service() {
        val reads = mutableListOf<CompletableDeferred<Indicators>>()
        val writes = mutableListOf<String>()
        val cursorReads = mutableListOf<String>()
        var loseWriteResponses = false
        var indicatorRequests = 0
        var finishedIndicatorRequests = 0

        init {
            listRead = {
                page(
                    threadIds.mapIndexed { index, threadId ->
                        chatEventWire(
                            "${index + 1}0000000-0000-4000-8000-000000000000",
                            17L + index,
                            threadId,
                        )
                    },
                )
            }
            detailRead = { threadId ->
                cursorReads.add(threadId)
                ThreadDetail(CHAT_DATE)
            }
        }

        override suspend fun indicators(): Indicators {
            indicatorRequests++
            if (indicatorRequests == 1) return unread
            val response = deferred<Indicators>()
            reads.add(response)
            return try {
                response.await()
            } finally {
                finishedIndicatorRequests++
            }
        }

        override suspend fun markRead(threadId: String, throughEventId: String?): ReadState {
            writes.add(threadId)
            if (loseWriteResponses) throw lostResponse("Write response lost")
            return ReadState(CHAT_DATE)
        }
    }

    private fun projectChatEvent() =
        chatEventWire(id = AltEventId, seq = 18, thread = CHAT_IN_PROJECT)

    private fun <S : Service> ownedModelTest(
        service: S,
        block: suspend TestScope.(S, ChatListModel, ViewModelStore) -> Unit,
    ) = runTest {
        val store = ViewModelStore()
        withMainDispatcher(store) { dispatcher ->
            val model =
                createListModel(
                    store = store,
                    service = service,
                    cache = InMemoryChatListCache(),
                    dispatcher = dispatcher,
                    wallMillis = { 1_000L },
                )
            refreshAll(model)
            block(service, model, store)
        }
    }

    private fun TestScope.startSharedReadVerification(
        model: ChatListModel,
        service: HeldIndicatorsService,
    ) {
        refreshIndicators(model)
        assertTrue(model.performRowAction(CHAT_PERSONAL, Action.MarkRead))
        assertTrue(model.performRowAction(CHAT_IN_PROJECT, Action.MarkRead))
        runCurrent()
        complete(service.reads[0], unread)
        assertEquals(2, service.reads.size)
    }

    @Test
    fun writesWaitingBehindAnOlderIndicatorReadShareOneVerification() =
        refreshedModelTest(HeldIndicatorsService()) { service, model ->
            refreshIndicators(model)
            assertEquals(1, service.reads.size)
            assertTrue(model.performRowAction(CHAT_PERSONAL, Action.MarkRead))
            assertTrue(model.performRowAction(CHAT_IN_PROJECT, Action.MarkRead))
            runCurrent()
            assertEquals(setOf(CHAT_PERSONAL, CHAT_IN_PROJECT), service.writes.toSet())
            assertEquals(1, service.reads.size)
            assertFalse(model.isUnread())
            assertFalse(model.isUnread(CHAT_IN_PROJECT))
            complete(service.reads[0], unread)
            assertEquals(2, service.reads.size)
            complete(service.reads[1], EmptyIndicators)
            assertEquals(3, service.indicatorRequests)
            model.state.assertRowIdle(checkReadIntents = true)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
        }

    @Test
    fun aWriteFinishedDuringVerificationRequiresTheNextRequest() =
        refreshedModelTest(HeldIndicatorsService().apply { loseWriteResponses = true }) {
            service,
            model ->
            startSharedReadVerification(model, service)
            runRowAction(model, Action.MarkRead, thirdChat)
            assertEquals(threadIds.toSet(), service.writes.toSet())
            complete(service.reads[1], unread)
            assertEquals(3, service.reads.size)
            assertEquals(setOf(CHAT_PERSONAL, CHAT_IN_PROJECT), service.cursorReads.toSet())
            assertEquals(2, service.cursorReads.size)
            assertFalse(model.isUnread())
            assertFalse(model.isUnread(CHAT_IN_PROJECT))
            assertEquals(setOf(thirdChat), model.state.readIntents.keys)
            assertFalse(model.isUnread(thirdChat))
            complete(service.reads[2], Indicators(emptyMap(), mapOf(thirdChat to CHAT_DATE)))
            assertEquals(4, service.indicatorRequests)
            assertEquals(threadIds.toSet(), service.cursorReads.toSet())
            assertFalse(model.isUnread(thirdChat))
            model.state.assertRowIdle(checkReadIntents = true)
        }

    @Test
    fun sharedFailureEndsWriteConfirmationWhileBackgroundRecoveryContinues() =
        refreshedModelTest(HeldIndicatorsService().apply { loseWriteResponses = true }) {
            service,
            model ->
            startSharedReadVerification(model, service)
            reject(service.reads[1], httpError(503))
            val failed = model.state
            assertTrue(failed.readIntents.isEmpty())
            assertTrue(failed.isUnread(CHAT_PERSONAL))
            assertTrue(failed.isUnread(CHAT_IN_PROJECT))
            assertEquals(Action.MarkRead, failed.failedRowAction?.action)
            assertEquals(3, service.indicatorRequests)
            advanceAndRun(3_000)
            assertEquals(3, service.reads.size)
            complete(service.reads[2], EmptyIndicators)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            assertFalse(model.isUnread())
            assertFalse(model.isUnread(CHAT_IN_PROJECT))
            assertEquals(4, service.indicatorRequests)
        }

    @Test
    fun ownerRetirementCancelsActiveQueuedAndPostMuteIndicatorVerification() {
        ownedModelTest(HeldIndicatorsService()) { service, model, store ->
            startSharedReadVerification(model, service)
            runRowAction(model, Action.MarkRead, thirdChat)
            assertEquals(threadIds.toSet(), service.writes.toSet())
            runStep { store.clear() }
            val retired = model.state
            assertEquals(2, service.finishedIndicatorRequests)
            complete(service.reads[1], EmptyIndicators)
            assertEquals(3, service.indicatorRequests)
            assertEquals(retired, model.state)
        }
        val response = deferred<Indicators>()
        var finishedIndicatorReads = 0
        ownedModelTest(MuteService()) { service, model, store ->
            service.statusRead = {
                try {
                    response.await()
                } finally {
                    finishedIndicatorReads++
                }
            }
            runRowAction(model, Action.Mute)
            assertEquals(true, model.singleConfirmed.muted)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            runStep { store.clear() }
            val retired = model.state
            assertEquals(1, finishedIndicatorReads)
            complete(response, EmptyIndicators)
            assertEquals(retired, model.state)
            assertFalse(model.performRowAction(CHAT_PERSONAL, Action.Unmute))
        }
    }

    @Test
    fun muteWaitsForItsListConfirmationThenAllowsUnmuteWhileIndicatorsAreHeld() {
        val listResponse = gate()
        val statusResponse = deferred<Indicators>()
        refreshedModelTest(MuteService()) { service, model ->
            service.listRead = {
                listResponse.await()
                page(service.events)
            }
            service.statusRead = { statusResponse.await() }
            runRowAction(model, Action.Mute)
            val pending = model.state
            assertEquals(true, pending.threads.single().muted)
            assertTrue(pending.confirmedThreads.single().muted != true)
            assertEquals(Action.Mute, pending.pendingRowActions[CHAT_PERSONAL])
            assertFalse(model.performRowAction(CHAT_PERSONAL, Action.Unmute))
            assertEquals(listOf("mute"), service.commands)
            release(listResponse)
            val confirmed = model.state
            assertEquals(true, confirmed.confirmedThreads.single().muted)
            assertNull(confirmed.pendingRowActions[CHAT_PERSONAL])
            assertEquals(Phase.Loading, confirmed.indicatorsPhase)
            runRowAction(model, Action.Unmute)
            assertEquals(listOf("mute", "mark-read", "unmute"), service.commands)
            assertEquals(false, model.singleConfirmed.muted)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            complete(statusResponse, EmptyIndicators)
            assertEquals(false, model.singleThread.muted)
            assertTrue(model.state.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun anOlderMuteIndicatorResponseDoesNotReleaseANewerUnmuteWrite() {
        val statusResponse = deferred<Indicators>()
        val readReceipt = deferred<ReadState>()
        refreshedModelTest(MuteService()) { service, model ->
            service.statusRead = { statusResponse.await() }
            runRowAction(model, Action.Mute)
            assertEquals(true, model.singleConfirmed.muted)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            service.acknowledgeRead = { readReceipt.await() }
            runRowAction(model, Action.Unmute)
            assertEquals(listOf("mute", "mark-read"), service.commands)
            assertEquals(Action.Unmute, model.state.pendingRowActions[CHAT_PERSONAL])
            complete(statusResponse, EmptyIndicators)
            assertEquals(Action.Unmute, model.state.pendingRowActions[CHAT_PERSONAL])
            assertFalse(model.performRowAction(CHAT_PERSONAL, Action.Mute))
            assertEquals(listOf("mute", "mark-read"), service.commands)
            complete(readReceipt, ReadState(CHAT_DATE))
            assertEquals(listOf("mute", "mark-read", "unmute"), service.commands)
            assertEquals(false, model.singleConfirmed.muted)
            model.state.assertRowIdle()
        }
    }

    @Test
    fun unmuteAcknowledgesReadBeforeItsWriteAndRetainsANewerUnreadIntent() {
        val oldStatus = deferred<Indicators>()
        val nextStatus = deferred<Indicators>()
        val readReceipt = deferred<ReadState>()
        var reads = 0
        refreshedModelTest(MuteService(initiallyMuted = true)) { service, model ->
            service.statusRead = { if (++reads == 1) oldStatus.await() else nextStatus.await() }
            refreshIndicators(model)
            service.acknowledgeRead = { readReceipt.await() }
            runRowAction(model, Action.Unmute)
            assertEquals(listOf("mark-read"), service.commands)
            assertEquals(Action.Unmute, model.state.pendingRowActions[CHAT_PERSONAL])
            assertFalse(model.performRowAction(CHAT_PERSONAL, Action.MarkUnread))
            complete(readReceipt, ReadState(CHAT_DATE))
            assertEquals(listOf("mark-read", "unmute"), service.commands)
            assertEquals(false, model.singleConfirmed.muted)
            assertNull(model.state.pendingRowActions[CHAT_PERSONAL])
            assertFalse(model.isUnread())
            runRowAction(model, Action.MarkUnread)
            assertEquals(listOf("mark-read", "unmute", "mark-unread"), service.commands)
            assertTrue(model.isUnread())
            complete(oldStatus, EmptyIndicators)
            assertEquals(2, reads)
            assertTrue(model.isUnread())
            assertEquals(Action.MarkUnread, model.state.readIntents[CHAT_PERSONAL]?.action)
            complete(nextStatus, unreadOnly())
            assertTrue(model.isUnread())
            model.state.assertRowIdle(checkReadIntents = true)
        }
    }

    @Test
    fun theFirstProjectReadStartsInTheForegroundListScope() {
        var projectReads = 0
        catchUpModelTest({
            projectSnapshotRead = {
                projectReads++
                throw httpError(400)
            }
        }) { _, model ->
            model.activityForegroundChanged(false)
            refreshAll(model)
            assertEquals(0, projectReads)
            runStep { model.activityForegroundChanged(true) }
            val state = model.state
            assertEquals(1, projectReads)
            assertEquals(Phase.Failed, state.projectsPhase)
            assertTrue(state.projectList.refreshFailureOrder != null)
        }
    }

    @Test
    fun backgroundingCancelsBothInFlightRequestsAndResumesWithConfirmedContent() =
        refreshedModelTest { service, model ->
            val cached = model.state
            assertFalse(cached.threads.isEmpty())
            val cancelled = mutableSetOf<String>()
            val releaseCancelledIndicator = gate()
            service.listRead = {
                try {
                    awaitCancellation()
                } finally {
                    cancelled.add("list")
                }
            }
            service.statusRead = {
                try {
                    awaitCancellation()
                } finally {
                    cancelled.add("indicators")
                    withContext(NonCancellable) { releaseCancelledIndicator.await() }
                }
            }
            val returnedUnread = mapOf(CHAT_PERSONAL to CHAT_DATE)
            completeOnExit(releaseCancelledIndicator) {
                refreshAll(model)
                model.assertPhases(list = Phase.Loading, indicators = Phase.Loading)
                runStep { model.activityForegroundChanged(false) }
                assertEquals(setOf("list", "indicators"), cancelled)
                assertEquals(cached.threads, model.state.threads)
                assertEquals(cached.indicators, model.state.indicators)
                service.listRead = { EmptyChatEvents }
                service.statusRead = { Indicators(emptyMap(), returnedUnread) }
                runStep { model.activityForegroundChanged(true) }
                assertEquals(Phase.Ready, model.state.listPhase)
                assertEquals(cached.indicators, model.state.indicators)
            }
            runCurrent()
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            assertEquals(cached.threads, model.state.threads)
            assertEquals(returnedUnread, model.state.displayUnreadAt)
        }

    @Test
    fun aWriteReadbackFromBeforeBackgroundingCannotDelayTheResumedListRead() =
        refreshedModelTest(ArchiveService()) { service, model ->
            val readbackGate = SuspendGate()
            service.beforeEvents = { readbackGate.hold() }
            runRowAction(model, Action.Archive)
            assertTrue(readbackGate.started.isCompleted)
            model.activityForegroundChanged(false)
            runStep { model.activityForegroundChanged(true) }
            assertEquals(Phase.Loading, model.state.listPhase)
            assertFalse(model.state.confirmedThread(CHAT_PERSONAL).archived)
            service.beforeEvents = {}
            reject(readbackGate.release, httpError(503, retryAfter = 60))
            assertEquals(Phase.Ready, model.state.listPhase)
            assertTrue(model.state.confirmedThread(CHAT_PERSONAL).archived)
        }

    @Test
    fun resumingQueuesFreshIndicatorsBehindAnExplicitWriteReadback() {
        val initialUnread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        val updatedUnread = mapOf(CHAT_PERSONAL to "2026-11-14T00:00:00.000Z")
        refreshedModelTest({
            statusRead = { Indicators(emptyMap(), initialUnread) }
            readWrite = { _, _ -> ReadState(CHAT_DATE) }
        }) { service, model ->
            assertEquals(initialUnread, model.state.displayUnreadAt)
            val writeReadback = deferred<Indicators>()
            service.statusRead = { writeReadback.await() }
            runRowAction(model, Action.MarkRead)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            model.activityForegroundChanged(false)
            service.statusRead = { Indicators(emptyMap(), updatedUnread) }
            runStep { model.activityForegroundChanged(true) }
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            assertEquals(initialUnread, model.state.displayUnreadAt)
            complete(writeReadback, EmptyIndicators)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            assertEquals(updatedUnread, model.state.displayUnreadAt)
        }
    }

    @Test
    fun hiddenListSupportsExplicitThreadAndSearchCatchUpWithoutAutomaticReads() =
        refreshedModelTest { service, model ->
            model.listVisibilityChanged(false)
            service.listRead = { throw httpError(503, retryAfter = 60) }
            assertEquals(ThreadResolution.ReadFailed, model.resolveThread(CHAT_IN_PROJECT))
            assertEquals(Phase.Ready, model.state.listPhase)
            service.listRead = { EmptyChatEvents }
            assertEquals(ThreadResolution.Missing, model.resolveThread(CHAT_IN_PROJECT))
            var reads = 0
            service.listRead = {
                reads++
                page(projectChatEvent())
            }
            refreshList(model)
            assertEquals(0, reads)
            assertTrue(model.resolveSearchChats(setOf(CHAT_IN_PROJECT)).isEmpty())
            assertEquals(1, reads)
        }

    @Test
    fun alreadyVisibleThreadAndSearchChatsResolveWithoutWaitingForDelayedRefresh() =
        refreshedModelTest { service, model ->
            val delayedRefresh = deferred<ChatEvents>()
            var reads = 0
            service.listRead = {
                reads++
                delayedRefresh.await()
            }
            try {
                refreshList(model)
                assertEquals(1, reads)
                assertEquals(Phase.Loading, model.state.listPhase)

                val expected = model.singleThread
                assertEquals(
                    ThreadResolution.Found(expected),
                    model.resolveThread(CHAT_PERSONAL, respectRetryDeadline = true),
                )
                assertTrue(model.resolveSearchChats(setOf(CHAT_PERSONAL)).isEmpty())
                assertTrue(model.resolveSearchChats(emptySet()).isEmpty())
                assertEquals(1, reads)

                complete(delayedRefresh, EmptyChatEvents)
                assertEquals(1, reads)
                assertEquals(Phase.Ready, model.state.listPhase)
            } finally {
                delayedRefresh.cancel()
            }
        }

    @Test
    fun retryDeadlineSuppressesMissingResolutionWhileKeepingVisibleHitsAndHiddenCatchUp() =
        refreshedModelTest { service, model ->
            service.listRead = { throw httpError(503, retryAfter = 60) }
            refreshList(model)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)

            var reads = 0
            service.listRead = {
                reads++
                page(projectChatEvent())
            }
            assertEquals(
                ThreadResolution.Found(model.singleThread),
                model.resolveThread(CHAT_PERSONAL, respectRetryDeadline = true),
            )
            assertEquals(
                ThreadResolution.ReadFailed,
                model.resolveThread(CHAT_IN_PROJECT, respectRetryDeadline = true),
            )
            assertEquals(setOf(CHAT_IN_PROJECT), model.resolveSearchChats(setOf(CHAT_IN_PROJECT)))
            assertEquals(0, reads)

            model.listVisibilityChanged(false)
            refreshList(model)
            assertEquals(0, reads)
            val resolved = model.resolveThread(CHAT_IN_PROJECT, respectRetryDeadline = true)
            assertEquals(ThreadResolution.Found(model.state.thread(CHAT_IN_PROJECT)), resolved)
            assertEquals(1, reads)
        }

    @Test
    fun retiredOrCancelledResolutionRejectsVisibleChatsAndSkipsCancelledCatchUp() {
        ownedModelTest(Service()) { service, model, store ->
            val delayedRefresh = deferred<ChatEvents>()
            var reads = 0
            service.listRead = {
                reads++
                delayedRefresh.await()
            }
            try {
                refreshList(model)
                assertEquals(1, reads)
                val cancelledCaller = launch {
                    model.resolveThread(CHAT_IN_PROJECT, respectRetryDeadline = true)
                }
                runCurrent()
                cancelledCaller.cancel()
                runCurrent()
                complete(delayedRefresh, EmptyChatEvents)
                assertEquals(1, reads)
            } finally {
                delayedRefresh.cancel()
            }

            store.clear()
            assertCancelled { model.resolveThread(CHAT_PERSONAL, respectRetryDeadline = true) }
            assertCancelled { model.resolveSearchChats(setOf(CHAT_PERSONAL)) }
        }

        var allowed = true
        refreshedModelTest(authorized = { allowed }) { _, model ->
            allowed = false
            assertCancelled { model.resolveThread(CHAT_PERSONAL, respectRetryDeadline = true) }
            assertCancelled { model.resolveSearchChats(setOf(CHAT_PERSONAL)) }
        }
    }

    @Test
    fun hiddenRowRejectedByVisibleResolutionWhileSearchKeepsPresenceAndMissReusesInFlightRead() {
        val hiddenProject =
            chatEventWire(
                id = AltEventId,
                seq = 18,
                thread = CHAT_IN_PROJECT,
                extra = ",\"hidden\":true",
            )
        val thirdChatId = "88888888-8888-4888-8888-888888888888"
        val thirdChat =
            chatEventWire(id = seqId(19), seq = 19, thread = thirdChatId, title = "Third")
        val unhideProject =
            chatEventWire(
                id = seqId(20),
                seq = 20,
                thread = CHAT_IN_PROJECT,
                kind = "sort_touched",
                extra = ",\"hidden\":false",
            )
        val initialEvents = page(chatEventWire(), hiddenProject)
        refreshedModelTest({ listRead = { initialEvents } }) { service, model ->
            assertEquals(true, model.state.thread(CHAT_IN_PROJECT).hidden)

            val heldRefresh = deferred<ChatEvents>()
            var reads = 0
            service.listRead = {
                reads++
                heldRefresh.await()
            }
            try {
                refreshList(model)
                assertEquals(1, reads)
                // Hidden rows remain present for search without waiting on an unrelated refresh.
                assertTrue(model.resolveSearchChats(setOf(CHAT_IN_PROJECT)).isEmpty())
                assertEquals(1, reads)

                // A missing destination waiting behind an in-flight read reuses its result without
                // starting a second catch-up request.
                val pendingMissing = async {
                    model.resolveThread(thirdChatId, respectRetryDeadline = true)
                }
                runCurrent()
                assertFalse(pendingMissing.isCompleted)
                complete(heldRefresh, page(thirdChat))
                assertEquals(
                    ThreadResolution.Found(model.state.thread(thirdChatId)),
                    pendingMissing.await(),
                )
                assertEquals(1, reads)
            } finally {
                heldRefresh.cancel()
            }

            service.listRead = {
                reads++
                EmptyChatEvents
            }
            assertEquals(
                ThreadResolution.Missing,
                model.resolveThread(CHAT_IN_PROJECT, respectRetryDeadline = true),
            )
            assertEquals(2, reads)

            service.listRead = {
                reads++
                page(unhideProject)
            }
            val unhidden = model.resolveThread(CHAT_IN_PROJECT, respectRetryDeadline = true)
            assertEquals(ThreadResolution.Found(model.state.thread(CHAT_IN_PROJECT)), unhidden)
            assertEquals(false, model.state.thread(CHAT_IN_PROJECT).hidden)
            assertEquals(3, reads)
        }
    }

    private suspend fun assertCancelled(block: suspend () -> Unit) {
        var cancelled = false
        try {
            block()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }
}

internal class ChatListRefreshModelTest : ChatListTestFixture() {
    private fun ChatListModel.markersAfter(
        marker: OrderedDraftMarker,
        threadId: String = CHAT_PERSONAL,
    ): Set<String> =
        resolveDraftThreadIds(
            confirmedIds = state.threads.confirmedDraftIds(),
            confirmedDrafts = mapOf(threadId to marker),
            listReadOrder = state.draftListReadOrder,
        )

    @Test
    fun aListReadStartedBeforeTheResetCannotRestoreTheSentDraft() =
        refreshedModelTest { service, model ->
            val read = deferred<ChatEvents>()
            service.listRead = { read.await() }
            refreshList(model)
            val clear = ConfirmedDraftMarker(hasContent = false)
            val event =
                chatEventWire(AltEventId, 18, kind = "sort_touched", extra = ",\"hasDraft\":true")
            complete(read, page(listOf(event)))
            assertEquals(true, model.singleThread.hasDraft)
            assertTrue(model.markersAfter(clear).isEmpty())

            service.listRead = { EmptyChatEvents }
            refreshList(model)
            assertEquals(setOf(CHAT_PERSONAL), model.markersAfter(clear))
        }

    @Test
    fun backgroundRebaseCanRevealANewerDraftButCannotUndoALaterClear() =
        refreshedModelTest { service, model ->
            val read = deferred<ChatEvents>()
            val snapshot = deferred<ChatSnapshot>()
            service.listRead = { read.await() }
            service.chatSnapshotRead = { snapshot.await() }
            refreshList(model)
            val beforeRebase = ConfirmedDraftMarker(hasContent = false)
            // A long incremental tail starts a separate snapshot and catch-up read.
            complete(read, page((18L..118L).map { renamedEvent(it, "Before rebase") }))
            val row = model.singleThread
            assertEquals("Before rebase", row.title)
            val duringRebase = ConfirmedDraftMarker(hasContent = false)
            service.chatArchiveRead = { ChatArchive(listOf(row.copy(hasDraft = true))) }
            service.listRead = { EmptyChatEvents }
            complete(snapshot, chatSnapshot(eventId = seqId(119), seqId = 119))
            assertEquals(true, model.singleThread.hasDraft)
            assertEquals(setOf(CHAT_PERSONAL), model.markersAfter(beforeRebase))
            assertTrue(model.markersAfter(duringRebase).isEmpty())
        }

    @Test
    fun backgroundRebaseHandlesInFlightSendClearLateResponseAndOtherDeviceReplacement() =
        refreshedModelTest({
            listRead = {
                page(
                    chatEventWire(seq = 17, thread = CHAT_PERSONAL),
                    chatEventWire(id = AltEventId, seq = 18, thread = CHAT_IN_PROJECT),
                )
            }
        }) { service, model ->
            val syncRead = deferred<ChatEvents>()
            val rebaseSnapshot = deferred<ChatSnapshot>()
            service.listRead = { syncRead.await() }
            service.chatSnapshotRead = { rebaseSnapshot.await() }
            refreshList(model)
            // Send or clear after sync start beats the late response carrying hasDraft=true.
            val sentAfterSyncStart = ConfirmedDraftMarker(hasContent = false)
            complete(
                syncRead,
                page(
                    (19L..119L).map {
                        chatEventWire(
                            seqId(it),
                            it,
                            kind = "sort_touched",
                            extra = ",\"hasDraft\":true",
                        )
                    },
                ),
            )
            val personal = model.state.thread(CHAT_PERSONAL)
            val second = model.state.thread(CHAT_IN_PROJECT)
            assertEquals(true, personal.hasDraft)
            assertNotEquals(true, second.hasDraft)
            assertTrue(model.markersAfter(sentAfterSyncStart).isEmpty())
            // Rebase started after sentAfterSyncStart reveals another device's hasDraft=true on
            // CHAT_PERSONAL, while a clear confirmed during rebase beats that rebase's true flag
            // and a local save during rebase beats that rebase's false flag on CHAT_IN_PROJECT.
            val clearedDuringRebase = ConfirmedDraftMarker(hasContent = false)
            val savedDuringRebase = ConfirmedDraftMarker(hasContent = true)
            service.chatArchiveRead = {
                ChatArchive(listOf(personal.copy(hasDraft = true), second.copy(hasDraft = false)))
            }
            service.listRead = { EmptyChatEvents }
            complete(rebaseSnapshot, chatSnapshot(eventId = seqId(120), seqId = 120))
            assertEquals(true, model.state.thread(CHAT_PERSONAL).hasDraft)
            assertEquals(false, model.state.thread(CHAT_IN_PROJECT).hasDraft)
            assertEquals(setOf(CHAT_PERSONAL), model.markersAfter(sentAfterSyncStart))
            assertTrue(model.markersAfter(clearedDuringRebase).isEmpty())
            val expected = setOf(CHAT_PERSONAL, CHAT_IN_PROJECT)
            assertEquals(expected, model.markersAfter(savedDuringRebase, CHAT_IN_PROJECT))
        }

    @Test
    fun listSyncUsesInjectedDraftReadOrderBoundaryAtRequestStart() {
        var order = 100L
        refreshedModelTest(draftReadOrder = { order }) { service, model ->
            assertEquals(100L, model.state.draftListReadOrder)
            val read = deferred<ChatEvents>()
            val snapshot = deferred<ChatSnapshot>()
            service.listRead = { read.await() }
            service.chatSnapshotRead = { snapshot.await() }
            order = 200L
            refreshList(model)
            // Advancing the order while the request is in flight must not shift the read boundary.
            order = 300L
            complete(read, page((18L..118L).map { renamedEvent(it, "Tail") }))
            assertEquals(200L, model.state.draftListReadOrder)
            val row = model.singleThread
            // Rebase captured order=300L at start even if order advances before snapshot returns.
            order = 400L
            service.chatArchiveRead = { ChatArchive(listOf(row.copy(hasDraft = true))) }
            service.listRead = { EmptyChatEvents }
            complete(snapshot, chatSnapshot(eventId = seqId(119), seqId = 119))
            assertEquals(300L, model.state.draftListReadOrder)
        }
    }

    @Test
    fun listRetriesUseTheDesignScheduleAndResetAfterSuccess() {
        var now = 1_000L
        refreshedModelTest(wallMillis = { now }) { service, model ->
            val cachedRows = model.state.threads
            assertTrue(cachedRows.isNotEmpty())
            val firstAttempt = deferred<ChatEvents>()
            val recovery = deferred<ChatEvents>()
            val unavailable = httpError(503)
            val attempts = mutableListOf<Long>()
            val retryTimes =
                listOf(3_000L, 6_000L, 12_000L, 24_000L, 48_000L, 96_000L, 144_000L, 192_000L)
            val startedAt = testScheduler.currentTime
            service.listRead = {
                attempts.add(testScheduler.currentTime - startedAt)
                when (attempts.size) {
                    1 -> firstAttempt.await()
                    in 2..retryTimes.size -> throw unavailable
                    else -> recovery.await()
                }
            }
            now += 600_000L
            refreshList(model)
            assertEquals(listOf(0L), attempts)
            now++
            reject(firstAttempt, unavailable)
            var notice: Long? = null
            for ((index, time) in retryTimes.withIndex()) {
                val state = model.state
                assertEquals(ChatListReadFailure.Retrying, state.listReadFailure)
                assertEquals(index >= 2, state.listRetryProgressVisible)
                // The list says so on the third failure, and once for the whole streak.
                if (index == 2) notice = checkNotNull(state.listRefreshFailureOrder)
                assertEquals(notice, state.listRefreshFailureOrder)
                assertEquals(cachedRows, state.threads)
                val wait = startedAt + time - testScheduler.currentTime
                assertAtBoundary(wait, index + 1, index + 2) { attempts.size }
            }
            assertEquals(listOf(0L) + retryTimes, attempts)
            assertEquals(Phase.Loading, model.state.listPhase)
            assertTrue(model.state.listRetryProgressVisible)
            complete(recovery, page())
            assertEquals(Phase.Ready, model.state.listPhase)
            assertAllNull(model.state.listReadFailure, model.state.listRefreshFailureOrder)
            assertFalse(model.state.listRetryProgressVisible)
            var subsequentAttempts = 0
            service.listRead = {
                if (++subsequentAttempts == 1) throw httpError(503)
                page()
            }
            refreshList(model)
            assertFalse(model.state.listRetryProgressVisible)
            advanceAndRun(3_000)
            assertEquals(2, subsequentAttempts)
            assertEquals(Phase.Ready, model.state.listPhase)
        }
    }

    @Test
    fun serverDelaysOverrideOnlyTheCurrentListAndIndicatorRetrySlots() {
        var fail = false
        val listAttempts = mutableListOf<Long>()
        val indicatorAttempts = mutableListOf<Long>()
        refreshedModelTest { service, model ->
            val startedAt = testScheduler.currentTime
            service.listRead = {
                if (fail) {
                    listAttempts.add(testScheduler.currentTime - startedAt)
                    when (listAttempts.size) {
                        1 -> throw httpError(503, retryAfter = 1)
                        2 -> throw httpError(429, retryAfter = 0)
                        3 -> throw httpError(503)
                    }
                }
                page()
            }
            service.statusRead = {
                if (fail) {
                    indicatorAttempts.add(testScheduler.currentTime - startedAt)
                    when (indicatorAttempts.size) {
                        1 -> throw httpError(503, retryAfter = 2)
                        2 -> throw httpError(429, retryAfter = 0)
                        3 -> throw httpError(503, retryAfter = -1)
                    }
                }
                EmptyIndicators
            }
            fail = true
            refreshAll(model)
            assertEquals(listOf(0L), listAttempts)
            assertEquals(listOf(0L), indicatorAttempts)
            assertAtBoundary(1_000, 1, 3) { listAttempts.size }
            assertEquals(listOf(0L, 1_000L, 1_000L), listAttempts)
            assertEquals(listOf(0L), indicatorAttempts)
            assertNotNull(model.state.listRefreshFailureOrder)
            advanceAndRun(1_000)
            assertEquals(listOf(0L, 2_000L, 2_000L), indicatorAttempts)
            // Only Unread depends on this read, so the inbox does not report it.
            assertNull(model.state.indicatorsRefreshFailureOrder)
            advanceAndRun(1_999)
            assertEachCount(3, listAttempts.size, indicatorAttempts.size)
            advanceAndRun(1)
            assertEquals(listOf(0L, 1_000L, 1_000L, 4_000L), listAttempts)
            assertNull(model.state.listRefreshFailureOrder)
            advanceAndRun(1_000)
            assertEquals(listOf(0L, 2_000L, 2_000L, 5_000L), indicatorAttempts)
        }
    }

    @Test
    fun endingTheListScopeDiscardsBothServerRetryDeadlines() {
        var attempts = 0
        var indicatorAttempts = 0
        var failing = false
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        refreshedModelTest({
            chatSnapshotRead = { chatSnapshot("https://example.test/archive", null, null) }
            chatArchiveRead = {
                if (++attempts == 1) throw SignedTransferHttpException(429, retryAfterSeconds = 20)
                ChatArchive(emptyList())
            }
            listRead = {
                if (failing) {
                    attempts++
                    throw httpError(503)
                }
                page()
            }
            statusRead = {
                if (++indicatorAttempts == 1) throw httpError(503, retryAfter = 18)
                if (failing) throw httpError(503)
                Indicators(emptyMap(), unread)
            }
        }) { _, model ->
            assertEachCount(1, attempts, indicatorAttempts)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            advanceTimeBy(1_000)
            model.selectFilter(Filter.Archived)
            runStep { model.selectFilter(Filter.Unread) }
            assertEachCount(1, attempts, indicatorAttempts)
            model.listVisibilityChanged(false)
            assertNull(model.state.listReadFailure)
            assertEquals(Phase.Idle, model.state.indicatorsPhase)
            advanceTimeBy(4_000)
            runStep { model.listVisibilityChanged(true) }
            assertEachCount(2, attempts, indicatorAttempts)
            model.assertPhases(list = Phase.Ready, indicators = Phase.Ready)
            assertEquals(unread, model.state.displayUnreadAt)
            advanceAndRun(20_000)
            assertEachCount(2, attempts, indicatorAttempts)
            // Reopening after backoff starts restarts backoff while keeping confirmed unread.
            failing = true
            refreshAll(model)
            advanceAndRun(6_000)
            assertEachCount(5, attempts, indicatorAttempts)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            assertTrue(model.state.listRetryProgressVisible)
            model.listVisibilityChanged(false)
            advanceAndRun(60_000)
            assertEachCount(5, attempts, indicatorAttempts)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            assertFalse(model.state.listRetryProgressVisible)
            assertEquals(unread, model.state.displayUnreadAt)
            runStep { model.listVisibilityChanged(true) }
            assertEachCount(6, attempts, indicatorAttempts)
            assertFalse(model.state.listRetryProgressVisible)
            assertEquals(unread, model.state.displayUnreadAt)
            failing = false
            advanceAndRun(3_000)
            model.assertPhases(list = Phase.Ready, indicators = Phase.Ready)
        }
    }

    @Test
    fun rowWriteVerificationDoesNotWaitForBackgroundIndicatorRetry() {
        var now = 1_000L
        val verification = deferred<Indicators>()
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        var attempts = 0
        refreshedModelTest(
            wallMillis = { now },
            setup = {
                statusRead = {
                    when (++attempts) {
                        1 -> Indicators(emptyMap(), unread)
                        2 -> throw httpError(503)
                        else -> verification.await()
                    }
                }
                readWrite = { _, _ -> ReadState(CHAT_DATE) }
            },
        ) { _, model ->
            assertTrue(model.isUnread())
            now += 600_001L
            refreshIndicators(model)
            assertEquals(2, attempts)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            runRowAction(model, Action.MarkRead)
            assertEquals(3, attempts)
            complete(verification, EmptyIndicators)
            assertFalse(model.isUnread())
            assertNull(model.state.failedRowAction)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            advanceAndRun(6_000)
            assertEquals(3, attempts)
        }
    }

    @Test
    fun listRetriesStopOnAccessFailure() {
        refreshedModelTest { service, model ->
            var attempts = 0
            service.listRead = { throw httpError(if (++attempts <= 3) 503 else 403) }
            refreshList(model)
            advanceAndRun(6_000)
            assertTrue(model.state.listRetryProgressVisible)
            advanceAndRun(6_000)
            assertEquals(ChatListReadFailure.NeedsRetry, model.state.listReadFailure)
            assertFalse(model.state.listRetryProgressVisible)
            advanceAndRun(60_000)
            assertEquals(4, attempts)
        }
    }

    @Test
    fun heldListDoesNotBlockMetadataStatusRefreshAndItsFailureCanRetry() {
        val response = deferred<ChatEvents>()
        refreshedModelTest(setup = { listRead = { response.await() } }) { service, model ->
            try {
                assertEquals(Phase.Loading, model.state.listPhase)
                assertEquals(IndicatorValue.UNREAD, model.state.indicatorOf())
                service.statusRead = { activeIndicators() }
                refreshIndicators(model)
                assertEquals(IndicatorValue.ACTIVE, model.state.indicatorOf())
                service.statusRead = { throw IOException("offline") }
                refreshIndicators(model)
                assertEquals(Phase.Failed, model.state.indicatorsPhase)
                assertEquals(IndicatorValue.ACTIVE, model.state.indicatorOf())
                reject(response, IOException("offline"), settle = true)
                assertEquals(Phase.Failed, model.state.listPhase)
                assertNull(model.state.confirmedAt)
                service.listRead = { page() }
                refreshList(model, settle = true)
                assertEquals("Personal chat", model.singleThread.title)
                assertEquals(Phase.Ready, model.state.listPhase)
            } finally {
                response.complete(page())
            }
        }
    }

    @Test
    fun backgroundRebaseYieldsToNewerReadsAndPreservesPendingMutationConfirmation() = runTest {
        val store = ViewModelStore()
        val superseded = deferred<ChatSnapshot>()
        val current = deferred<ChatSnapshot>()
        val renameEventId = deferred<String>()
        val renameResponse = gate()
        val checkpoint =
            checkpointOf(
                page(
                    listOf(chatEventWire(seq = 1)) + (2L..101L).map { renamedEvent(it, "Cached") },
                ),
            )
        val row = replayChats(checkpoint).single()
        val oldSnapshot = chatSnapshot("https://fixture.test/old", seqId(103), 103)
        val newSnapshot = chatSnapshot("https://fixture.test/new", seqId(105), 105)
        var snapshotReads = 0
        val service =
            Service().apply {
                chatSnapshotRead = {
                    if (++snapshotReads == 1) withContext(NonCancellable) { superseded.await() }
                    else current.await()
                }
                chatArchiveRead = { url ->
                    val title = if (url == oldSnapshot.url) "Superseded" else "Other device"
                    ChatArchive(listOf(row.copy(title = title)))
                }
                renameWrite = { _, _, eventId ->
                    renameEventId.complete(eventId)
                    renameResponse.await()
                }
                eventsRead = { since ->
                    when (since) {
                        101L -> page(renamedEvent(102, "First increment"))
                        102L -> page(renamedEvent(103, "Newest"))
                        103L ->
                            if (renameEventId.isCompleted)
                                page(
                                    renamedEvent(104, "Local rename", renameEventId.await()),
                                    renamedEvent(105, "Other device"),
                                )
                            else EmptyChatEvents
                        105L -> EmptyChatEvents
                        else -> error("Unexpected cursor $since")
                    }
                }
            }
        withMainDispatcher(
            store,
            onFinally = {
                superseded.complete(oldSnapshot)
                current.complete(newSnapshot)
                renameResponse.complete(Unit)
            },
        ) { dispatcher ->
            val cache = InMemoryChatListCache()
            cache.save(checkpoint, 1234)
            val model = createListModel(store, service, cache, dispatcher)
            refreshAll(model)
            assertEquals(1, snapshotReads)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals("First increment", model.singleThread.title)
            refreshList(model)
            assertEquals(2, snapshotReads)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals("Newest", model.singleThread.title)
            complete(superseded, oldSnapshot)
            assertEquals("Newest", model.singleThread.title)
            runStep { model.renameThread(CHAT_PERSONAL, "Local rename") }
            assertTrue(renameEventId.isCompleted)
            complete(current, newSnapshot)
            assertEquals("Newest", model.singleThread.title)
            release(renameResponse, settle = true)
            assertNull(model.state.failedRowAction)
            assertEquals("Other device", model.singleThread.title)
            runStep { store.clear() }
            val saved = checkNotNull(cache.load()).checkpoint
            assertEquals(ChatCursor(seqId(105), 105), saved.snapshotCursor)
            assertTrue(saved.events.isEmpty())
            assertEquals("Other device", replayChats(saved).single().title)
        }
    }

    @Test
    fun coldAndStaleEmptyListsKeepRetryingWithoutReportingTheFirstFailure() {
        var now = 1_000L
        val firstAttempt = deferred<ChatEvents>()
        val recovery = deferred<ChatEvents>()
        refreshedModelTest(wallMillis = { now }, setup = { listRead = { EmptyChatEvents } }) {
            service,
            model ->
            val confirmed = model.state
            assertEquals(now, confirmed.confirmedAt)
            assertTrue(confirmed.threads.isEmpty())
            now += 600_001L
            service.listRead = { firstAttempt.await() }
            refreshList(model)
            assertEquals(Phase.Loading, model.state.listPhase)
            service.listRead = { recovery.await() }
            reject(firstAttempt, httpError(503))
            assertEquals(Phase.Failed, model.state.listPhase)
            assertNull(model.state.listRefreshFailureOrder)
            assertTrue(model.state.threads.isEmpty())
            advanceAndRun(3_000)
            assertEquals(Phase.Loading, model.state.listPhase)
            assertFalse(model.state.listRetryProgressVisible)
            complete(recovery, EmptyChatEvents)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals(now, model.state.confirmedAt)
            assertNull(model.state.listRefreshFailureOrder)
        }
        var attempts = 0
        refreshedModelTest({
            listRead = {
                when (++attempts) {
                    1 -> throw httpError(503, retryAfter = 0)
                    2 -> throw httpError(503, retryAfter = 1)
                    3 -> throw httpError(503)
                }
                page()
            }
        }) { _, model ->
            assertEquals(2, attempts)
            assertAtBoundary(1_000, 2, 3) { attempts }
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            assertNull(model.state.confirmedAt)
            assertFalse(model.state.listRetryProgressVisible)
            advanceAndRun(6_000)
            assertEquals(4, attempts)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertTrue(model.state.threads.isNotEmpty())
        }
    }

    @Test
    fun retryFromTheNoticeReadsAtOnceAndReportsTheNextFailure() {
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        var listAttempts = 0
        var indicatorAttempts = 0
        var failing = false
        refreshedModelTest({
            listRead = {
                if (failing) {
                    listAttempts++
                    throw httpError(503)
                }
                page()
            }
            statusRead = {
                if (failing) {
                    indicatorAttempts++
                    throw httpError(503)
                }
                Indicators(emptyMap(), unread)
            }
        }) { _, model ->
            model.selectFilter(Filter.Unread)
            failing = true
            refreshAll(model)
            advanceAndRun(6_000)
            assertEachCount(3, listAttempts, indicatorAttempts)
            val list = checkNotNull(model.state.listRefreshFailureOrder)
            val indicators = checkNotNull(model.state.indicatorsRefreshFailureOrder)
            model.dismissListRefreshFailure(list)
            model.dismissListRefreshFailure(indicators)
            runStep { model.retryListReads() }
            assertEachCount(4, listAttempts, indicatorAttempts)
            assertTrue(checkNotNull(model.state.listRefreshFailureOrder) > list)
            assertTrue(checkNotNull(model.state.indicatorsRefreshFailureOrder) > indicators)
            failing = false
            runStep { model.retryListReads() }
            model.assertPhases(list = Phase.Ready, indicators = Phase.Ready)
            assertNull(model.state.listRefreshFailureOrder)
            assertNull(model.state.indicatorsRefreshFailureOrder)
        }
    }

    @Test
    fun confirmationRevisionAdvancesOnEquivalentListAndIndicatorConfirmationsOnly() {
        var failReads = false
        refreshedModelTest(
            setup = {
                eventsRead = { since ->
                    if (failReads) throw httpError(400)
                    if (since == null) page() else EmptyChatEvents
                }
                statusRead = {
                    if (failReads) throw httpError(400)
                    EmptyIndicators
                }
            },
            wallMillis = { 1_000L },
        ) { _, model ->
            val afterInitial = model.state.confirmationRevision
            assertTrue(afterInitial >= 2L)

            // Equivalent list refresh advances confirmationRevision even with constant wallMillis.
            refreshList(model)
            assertEquals(afterInitial + 1L, model.state.confirmationRevision)
            assertEquals(1_000L, model.state.confirmedAt)

            // Equivalent indicators refresh also advances confirmationRevision independently.
            refreshIndicators(model)
            assertEquals(afterInitial + 2L, model.state.confirmationRevision)

            // Filter changes and failed reads leave confirmationRevision unchanged.
            model.selectFilter(Filter.Archived)
            assertEquals(afterInitial + 2L, model.state.confirmationRevision)

            failReads = true
            refreshList(model)
            refreshIndicators(model)
            assertEquals(afterInitial + 2L, model.state.confirmationRevision)
        }
    }
}
