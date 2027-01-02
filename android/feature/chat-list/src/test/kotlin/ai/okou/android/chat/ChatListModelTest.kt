@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.IndicatorsThreadsValue as IndicatorValue
import ai.okou.android.chat.ChatListFilter as Filter
import ai.okou.android.chat.ChatReadPhase as Phase
import ai.okou.android.chat.ChatRowAction as Action
import ai.okou.android.chat.ProjectCreatePhase as CreatePhase
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class ChatListServerWaitModelTest : ChatListTestFixture() {
    private fun assertRetryTimes(
        expected: List<Long>,
        expectedIndicators: List<Long> = expected,
        interrupt: TestScope.(ChatListModel) -> Unit = {},
    ) = refreshedModelTest { service, model ->
        val listStarts = mutableListOf<Long>()
        val indicatorStarts = mutableListOf<Long>()
        service.listRead = {
            listStarts.add(currentTime)
            throw httpError(429, retryAfter = 9)
        }
        service.statusRead = {
            indicatorStarts.add(currentTime)
            throw httpError(429, retryAfter = 9)
        }
        refreshAll(model)
        advanceAndRun(1_000)
        interrupt(model)
        advanceAndRun(20_000 - currentTime)
        assertEquals("chat events", expected, listStarts)
        assertEquals("indicators", expectedIndicators, indicatorStarts)
    }

    @Test fun foregroundReadsHonorEachRetryAfter() = assertRetryTimes(listOf(0, 9_000, 18_000))

    @Test
    fun backgroundTimeCountsTowardRetryAfter() =
        assertRetryTimes(listOf(0, 9_000, 18_000)) { model ->
            model.activityForegroundChanged(false)
            advanceAndRun(1_000)
            model.activityForegroundChanged(true)
        }

    @Test
    fun timeAwayFromTheListCountsTowardRetryAfter() =
        assertRetryTimes(listOf(0, 9_000, 18_000)) { model ->
            model.listVisibilityChanged(false)
            advanceAndRun(1_000)
            model.listVisibilityChanged(true)
        }

    @Test
    fun expiredRetryAfterAllowsImmediateForegroundReads() =
        assertRetryTimes(listOf(0, 11_000, 20_000)) { model ->
            model.activityForegroundChanged(false)
            advanceAndRun(10_000)
            model.activityForegroundChanged(true)
        }

    @Test
    fun retryAfterDoesNotWakeBackgroundReads() =
        assertRetryTimes(listOf(0)) { it.activityForegroundChanged(false) }

    @Test
    fun searchCanCatchUpAfterRetryAfterExpiresWhileTheListIsHidden() =
        refreshedModelTest { service, model ->
            service.listRead = { throw httpError(429, retryAfter = 9) }
            refreshList(model)
            model.listVisibilityChanged(false)
            service.listRead = { page(chatEventWire(AltEventId, 18, CHAT_IN_PROJECT)) }
            val missing = setOf(CHAT_IN_PROJECT)
            advanceAndRun(8_999)
            assertEquals(missing, model.resolveSearchChats(missing))
            advanceAndRun(1)
            assertTrue(model.resolveSearchChats(missing).isEmpty())
        }

    @Test
    fun retryingChatsRespectsTheUnreadServerWait() =
        assertRetryTimes(listOf(0, 1_000, 10_000, 19_000), listOf(0, 9_000, 18_000)) {
            it.retryFirstLoad(ChatListResource.Chats)
        }

    @Test
    fun retryingUnreadRespectsTheChatServerWait() =
        assertRetryTimes(listOf(0, 9_000, 18_000), listOf(0, 1_000, 10_000, 19_000)) {
            it.retryFirstLoad(ChatListResource.Unread)
        }
}

internal class ChatListModelTest : ChatListTestFixture() {
    @Test
    fun manualRetryDoesNotInheritFailuresFromInFlightReads() =
        refreshedModelTest { service, model ->
            val previous = gate()
            service.listRead = {
                previous.await()
                EmptyChatEvents
            }
            service.statusRead = {
                previous.await()
                EmptyIndicators
            }
            refreshAll(model)
            runStep {
                model.retryFirstLoad(ChatListResource.Chats)
                model.retryFirstLoad(ChatListResource.Unread)
            }
            service.listRead = { page(chatEventWire(AltEventId, 18, CHAT_IN_PROJECT)) }
            service.statusRead = { EmptyIndicators }
            reject(previous, httpError(429, retryAfter = 9))
            assertTrue(model.state.threads.any { it.id == CHAT_IN_PROJECT })
            assertEquals(EmptyIndicators, model.state.indicators)
        }

    @Test
    fun failedArchiveVerificationDoesNotShortenTheListServerWait() =
        assertRetryAfterArchive(serverWaitSeconds = 9)

    @Test
    fun nonRetryableArchiveVerificationPreservesTheServerWaitOnReturn() =
        assertRetryAfterArchive(serverWaitSeconds = 9, verificationStatus = 400)

    @Test
    fun leavingDiscardsOnlyTheLongerLocalBackoffAfterArchive() =
        assertRetryAfterArchive(serverWaitSeconds = 3)

    private fun assertRetryAfterArchive(serverWaitSeconds: Long, verificationStatus: Int = 503) =
        refreshedModelTest(ArchiveService()) { service, model ->
            val starts = mutableListOf<Long>()
            service.beforeEvents = {
                starts.add(currentTime)
                when (starts.size) {
                    1 -> throw httpError(429, retryAfter = serverWaitSeconds)
                    2 -> throw httpError(verificationStatus)
                }
            }
            refreshList(model)
            advanceAndRun(1_000)
            runRowAction(model, Action.Archive)
            model.listVisibilityChanged(false)
            advanceAndRun(1_000)
            model.listVisibilityChanged(true)
            advanceAndRun(8_000)
            assertEquals(listOf(0L, 1_000L, serverWaitSeconds * 1_000), starts)
            assertTrue(model.state.confirmedThread(CHAT_PERSONAL).archived)
        }

    @Test
    fun returningResetsOrdinaryBackoffButKeepsAnEqualServerWait() =
        refreshedModelTest { service, model ->
            service.listRead = { throw httpError(503) }
            service.statusRead = { throw httpError(429, retryAfter = 3) }
            refreshAll(model)
            model.activityForegroundChanged(false)
            service.listRead = { EmptyChatEvents }
            service.statusRead = { EmptyIndicators }
            advanceAndRun(1_000)
            runStep { model.activityForegroundChanged(true) }
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            advanceAndRun(2_000)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
        }

    @Test
    fun returningDuringAListServerWaitRestoresRetryingAndSkeletonState() =
        catchUpModelTest { service, model ->
            var attempts = 0
            service.listRead = {
                if (++attempts == 1) throw httpError(429, retryAfter = 9)
                page()
            }
            refreshList(model)
            assertEquals(Phase.Failed, model.state.listPhase)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            assertNotNull(model.state.listSkeletonStartedAt)

            advanceAndRun(1_000)
            model.activityForegroundChanged(false)
            assertEquals(Phase.Idle, model.state.listPhase)
            assertNull(model.state.listReadFailure)
            assertNull(model.state.listSkeletonStartedAt)

            advanceAndRun(1_000)
            runStep { model.activityForegroundChanged(true) }
            assertEquals(1, attempts)
            assertEquals(Phase.Failed, model.state.listPhase)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            assertNotNull(model.state.listSkeletonStartedAt)

            model.activityForegroundChanged(false)
            assertEquals(Phase.Idle, model.state.listPhase)
            assertNull(model.state.listReadFailure)
            assertNull(model.state.listSkeletonStartedAt)

            advanceAndRun(1_000)
            runStep { model.activityForegroundChanged(true) }
            assertEquals(1, attempts)
            assertEquals(Phase.Failed, model.state.listPhase)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            assertNotNull(model.state.listSkeletonStartedAt)

            advanceAndRun(6_000)
            assertEquals(2, attempts)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertNull(model.state.listReadFailure)
            assertNull(model.state.listSkeletonStartedAt)
        }

    @Test
    fun lateWriteReadbackFailureKeepsReArmedListRetryingState() =
        refreshedModelTest(ArchiveService()) { service, model ->
            val readbackGate = SuspendGate()
            var attempts = 0
            service.beforeEvents = {
                when (++attempts) {
                    1 -> throw httpError(429, retryAfter = 9)
                    2 -> readbackGate.hold()
                }
            }
            refreshList(model)
            advanceAndRun(1_000)
            runRowAction(model, Action.Archive)
            assertTrue(readbackGate.started.isCompleted)
            model.activityForegroundChanged(false)
            advanceAndRun(1_000)
            runStep { model.activityForegroundChanged(true) }
            assertEquals(Phase.Loading, model.state.listPhase)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            assertNotNull(model.state.listSkeletonStartedAt)

            reject(readbackGate.release, httpError(503))
            assertEquals(2, attempts)
            assertEquals(Phase.Failed, model.state.listPhase)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            assertNotNull(model.state.listSkeletonStartedAt)

            advanceAndRun(7_000)
            assertEquals(3, attempts)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertNull(model.state.listReadFailure)
            assertNull(model.state.listSkeletonStartedAt)
            assertTrue(model.state.confirmedThread(CHAT_PERSONAL).archived)
        }

    @Test
    fun initialReadsReceivingRetryAfterWhileHiddenKeepTheirServerWaitsOnReturn() =
        catchUpModelTest { service, model ->
            val listGate = gate()
            val statusGate = deferred<Indicators>()
            val listStarts = mutableListOf<Long>()
            val statusStarts = mutableListOf<Long>()
            service.listRead = {
                listStarts.add(currentTime)
                if (listStarts.size == 1) listGate.await()
                EmptyChatEvents
            }
            service.statusRead = {
                statusStarts.add(currentTime)
                if (statusStarts.size == 1) statusGate.await() else EmptyIndicators
            }
            refreshAll(model)
            advanceAndRun(500)
            model.listVisibilityChanged(false)
            advanceAndRun(500)
            reject(listGate, httpError(429, retryAfter = 9))
            reject(statusGate, httpError(429, retryAfter = 9))
            advanceAndRun(1_000)
            model.listVisibilityChanged(true)
            advanceAndRun(8_000)
            assertEquals(listOf(0L, 10_000L), listStarts)
            assertEquals(listOf(0L, 10_000L), statusStarts)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
        }

    @Test
    fun hiddenInitialListFailureResetsOrdinaryBackoffAndRetryingState() = runTest {
        val cache = InMemoryChatListCache()
        cache.save(checkpointOf(page()), 1_234L)
        val attempt4Gate = gate()
        val listStarts = mutableListOf<Long>()
        val service =
            Service().apply {
                listRead = {
                    listStarts.add(currentTime)
                    when (listStarts.size) {
                        1,
                        2,
                        3 -> throw httpError(503)
                        4 -> {
                            attempt4Gate.await()
                            throw httpError(503)
                        }
                        5 -> throw httpError(503)
                        else -> EmptyChatEvents
                    }
                }
            }
        withCatchUpModel(service, cache = cache) { model ->
            refreshAll(model)
            advanceAndRun(12_000)
            assertEquals(listOf(0L, 3_000L, 6_000L, 12_000L), listStarts)
            assertEquals(ChatListSource.Cache, model.state.source)
            assertTrue(model.state.listRetryProgressVisible)
            model.listVisibilityChanged(false)
            advanceAndRun(500)
            release(attempt4Gate)
            assertEquals(Phase.Idle, model.state.listPhase)
            assertNull(model.state.listReadFailure)
            assertFalse(model.state.listRetryProgressVisible)
            advanceAndRun(500)
            model.listVisibilityChanged(true)
            advanceAndRun(3_000)
            assertEquals(listOf(0L, 3_000L, 6_000L, 12_000L, 13_000L, 16_000L), listStarts)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertFalse(model.state.listRetryProgressVisible)
        }
    }

    @Test
    fun manualRetryIgnoresNonRetryableFailureFromSupersededInFlightReads() =
        refreshedModelTest { service, model ->
            val previousList = gate()
            val previousStatus = deferred<Indicators>()
            var listCalls = 0
            var statusCalls = 0
            service.listRead = {
                when (++listCalls) {
                    1 -> previousList.await()
                    2 -> throw httpError(503)
                }
                EmptyChatEvents
            }
            service.statusRead = {
                when (++statusCalls) {
                    1 -> previousStatus.await()
                    2 -> throw httpError(503)
                    else -> EmptyIndicators
                }
            }
            model.selectFilter(Filter.Unread)
            refreshAll(model)
            runStep {
                model.retryFirstLoad(ChatListResource.Chats)
                model.retryFirstLoad(ChatListResource.Unread)
            }
            reject(previousList, httpError(400))
            reject(previousStatus, httpError(400))
            assertEquals(2, listCalls)
            assertEquals(2, statusCalls)
            assertTrue(model.state.listRetryProgressVisible)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            assertNull(model.state.markAllReadFeedback)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            advanceAndRun(3_000)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
        }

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
    fun confirmedEmptySnapshotsStayUsableAndQuietThroughRepeatedRefreshFailures() =
        refreshedModelTest({
            listRead = { EmptyChatEvents }
            statusRead = { EmptyIndicators }
        }) { service, model ->
            model.selectFilter(Filter.Unread)
            service.listRead = { throw httpError(503) }
            service.statusRead = { throw httpError(503) }
            service.projectEventsRead = { throw httpError(503) }
            refreshAll(model)
            advanceAndRun(6_000)

            val state = model.state
            assertEquals(
                ChatListLoad.Ready(projectRetryOrder = null),
                ChatListPresentation(state).load,
            )
            assertTrue(state.threads.isEmpty())
            assertTrue(state.listRetryProgressVisible)
            assertEquals(Phase.Loading, state.indicatorsPhase)
            assertNull(state.markAllReadFeedback)
            assertEquals(Phase.Failed, state.projectsPhase)
            assertNotNull(state.projectsSource)
            assertTrue(state.projects.isEmpty())
            assertNull(state.projectList.refreshFailureOrder)

            service.listRead = { EmptyChatEvents }
            service.statusRead = { EmptyIndicators }
            advanceAndRun(6_000)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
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
}

internal class ChatListMarkAllReadConfirmationTest : ChatListTestFixture() {
    private fun ChatListModel.unreadRetry() = state.markAllReadFeedback as MarkAllRead.Retry

    private fun markAllReadTest(exercise: suspend TestScope.(Service, ChatListModel) -> Unit) =
        refreshedModelTest(
            setup = {
                statusRead = { unreadOnly() }
                markAllReadWrite = {}
            },
            exercise = exercise,
        )

    @Test
    fun markAllReadVerifiesImmediatelyDuringAnIndicatorServerWait() =
        markAllReadTest { service, model ->
            service.statusRead = { throw httpError(429, retryAfter = 9) }
            refreshIndicators(model)
            service.statusRead = { EmptyIndicators }
            runStep { model.markAllRead() }
            assertFalse(model.isUnread())
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
        }

    @Test
    fun markAllReadPreemptsAWaitingIndicatorServerWaitWithPendingCursorRefresh() =
        markAllReadTest { service, model ->
            val starts = mutableListOf<Long>()
            service.statusRead = {
                starts.add(currentTime)
                if (starts.size == 1) throw httpError(429, retryAfter = 9)
                EmptyIndicators
            }
            refreshIndicators(model)
            advanceAndRun(500)
            model.requestIndicators(immediate = true, verifyReadCursors = true)
            advanceAndRun(500)
            runStep { model.markAllRead() }
            advanceAndRun(10_000)
            assertEquals(listOf(0L, 1_000L), starts)
            assertFalse(model.isUnread())
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
        }

    @Test
    fun markAllReadReportsNonRetryableReadbackFailureAndCoalescesInFlightRefresh() =
        markAllReadTest { service, model ->
            model.selectFilter(Filter.Unread)
            val inFlight = deferred<Indicators>()
            val starts = mutableListOf<Long>()
            service.statusRead = {
                starts.add(currentTime)
                if (starts.size == 1) inFlight.await() else throw httpError(400)
            }
            model.requestIndicators(immediate = true)
            advanceAndRun(100)
            model.requestIndicators(immediate = true)
            runStep { model.markAllRead() }
            complete(inFlight, unreadOnly())
            advanceAndRun(5_000)
            assertEquals(listOf(0L, 100L), starts)
            assertEquals(Phase.Failed, model.state.indicatorsPhase)
            assertTrue(model.state.markAllReadFeedback is MarkAllRead.Retry)
        }

    @Test
    fun markAllReadKeepsConfirmationFeedbackAcrossServerWaitAndManualRetry() =
        markAllReadTest { service, model ->
            val starts = mutableListOf<Long>()
            service.statusRead = {
                starts.add(currentTime)
                if (starts.size == 1) throw httpError(429, retryAfter = 9)
                throw httpError(400)
            }
            runStep { model.markAllRead() }
            advanceAndRun(8_999)
            assertNull(model.state.markAllReadFeedback)
            advanceAndRun(1)
            assertEquals(listOf(0L, 9_000L), starts)
            val failure = model.unreadRetry()
            runStep {
                model.retryUnreadConfirmation(failure)
                model.dismissMarkAllReadFeedback(failure)
            }
            val next = model.unreadRetry()
            assertNotEquals(failure, next)
            model.dismissMarkAllReadFeedback(next)
            refreshIndicators(model)
            assertEquals(listOf(0L, 9_000L, 9_000L, 9_000L), starts)
            assertNull(model.state.markAllReadFeedback)
        }

    @Test
    fun retryingUnreadConfirmationLeavesProjectsAndListServerWaitAlone() =
        markAllReadTest { service, model ->
            val listStarts = mutableListOf<Long>()
            var projectReads = 0
            var writes = 0
            var indicatorReads = 0
            service.listRead = {
                listStarts.add(currentTime)
                if (listStarts.size == 1) throw httpError(429, retryAfter = 60)
                EmptyChatEvents
            }
            service.projectEventsRead = {
                projectReads++
                EmptyProjectEvents
            }
            service.markAllReadWrite = { writes++ }
            service.statusRead = {
                if (++indicatorReads == 1) throw httpError(400)
                EmptyIndicators
            }
            refreshList(model)
            runStep { model.markAllRead() }
            val failure = model.unreadRetry()
            advanceAndRun(1_000)
            runStep { model.retryUnreadConfirmation(failure) }

            assertFalse(model.isUnread())
            assertNull(model.state.markAllReadFeedback)
            assertEquals(ChatListReadFailure.Retrying, model.state.listReadFailure)
            advanceAndRun(59_000)
            assertEquals(listOf(0L, 60_000L), listStarts)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals(0, projectReads)
            assertEquals(1, writes)
            assertEquals(2, indicatorReads)
        }

    @Test
    fun projectsAndUnreadRecoverIndependentlyWhileChatsAreRateLimited() =
        markAllReadTest { service, model ->
            val listStarts = mutableListOf<Long>()
            var projects = 0
            var indicators = 0
            var writes = 0
            service.listRead = {
                listStarts.add(currentTime)
                if (listStarts.size == 1) throw httpError(429, retryAfter = 60)
                EmptyChatEvents
            }
            service.projectEventsRead = {
                if (++projects == 1) throw httpError(404)
                EmptyProjectEvents
            }
            service.markAllReadWrite = { writes++ }
            service.statusRead = {
                if (++indicators == 1) throw httpError(400)
                EmptyIndicators
            }

            refreshList(model)
            runStep { model.markAllRead() }
            val offer = model.unreadRetry()
            refreshMetadata(model)
            val projectError = checkNotNull(model.state.projectList.refreshFailureOrder)
            assertTrue(offer.order < projectError)

            advanceAndRun(1_000)
            model.selectFilter(Filter.Archived)
            assertEquals(projectError, model.state.projectList.refreshFailureOrder)
            assertEquals(offer, model.state.markAllReadFeedback)
            runStep { model.retryFirstLoad(ChatListResource.Projects) }
            assertEquals(Phase.Ready, model.state.projectsPhase)
            assertNull(model.state.projectList.refreshFailureOrder)
            assertEquals(1, indicators)
            assertEquals(offer, model.state.markAllReadFeedback)

            runStep { model.retryUnreadConfirmation(offer) }
            model.selectFilter(Filter.Unread)
            assertFalse(model.isUnread())
            assertNull(model.state.markAllReadFeedback)
            refreshList(model)
            advanceAndRun(58_999)
            assertEquals(listOf(0L), listStarts)
            advanceAndRun(1)
            assertEquals(listOf(0L, 60_000L), listStarts)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals(2, projects)
            assertEquals(2, indicators)
            assertEquals(1, writes)
        }

    @Test
    fun earlierReadCannotConfirmANewerMarkAllRead() = markAllReadTest { service, model ->
        val first = deferred<Indicators>()
        service.statusRead = { first.await() }
        runStep { model.markAllRead() }
        service.statusRead = { throw httpError(400) }
        runStep { model.markAllRead() }
        complete(first, unreadOnly())
        assertTrue(model.isUnread())
        assertTrue(model.state.markAllReadFeedback is MarkAllRead.Retry)
    }

    @Test
    fun writeFailureDoesNotFollowALaterListVisit() = markAllReadTest { service, model ->
        val write = gate()
        service.markAllReadWrite = { write.await() }
        runStep { model.markAllRead() }
        model.listPaneVisibilityChanged(false)
        model.listPaneVisibilityChanged(true)
        assertFalse(model.state.canMarkAllRead())
        service.statusRead = { EmptyIndicators }
        reject(write, lostResponse("response lost"))
        assertFalse(model.state.markingAllRead)
        assertFalse(model.isUnread())
        assertNull(model.state.markAllReadFeedback)
    }

    @Test
    fun successfulInFlightConfirmationSatisfiesTheQueuedUnreadRetry() =
        markAllReadTest { service, model ->
            service.statusRead = { throw httpError(400) }
            runStep { model.markAllRead() }
            val failure = model.unreadRetry()
            val older = deferred<Indicators>()
            var reads = 0
            service.statusRead = {
                if (++reads > 1) throw httpError(400)
                older.await()
            }
            refreshIndicators(model)
            runStep {
                model.retryUnreadConfirmation(failure)
                model.dismissMarkAllReadFeedback(failure)
            }
            complete(older, EmptyIndicators)
            assertFalse(model.isUnread())
            assertEquals(1, reads)
            assertNull(model.state.markAllReadFeedback)
        }

    @Test
    fun unreadRetryQueuedBehindAnOlderReadReportsItsOwnFailureAndKeepsTheServerWait() =
        markAllReadTest { service, model ->
            service.statusRead = { throw httpError(400) }
            runStep { model.markAllRead() }
            val failure = model.unreadRetry()
            val older = deferred<Indicators>()
            service.statusRead = { older.await() }
            refreshIndicators(model)
            service.statusRead = { throw httpError(503) }
            runStep {
                model.retryUnreadConfirmation(failure)
                model.dismissMarkAllReadFeedback(failure)
            }
            assertNull(model.state.markAllReadFeedback)
            reject(older, httpError(429, retryAfter = 9))
            val next = model.unreadRetry()
            assertNotEquals(failure, next)

            service.statusRead = { EmptyIndicators }
            advanceAndRun(8_999)
            assertTrue(model.isUnread())
            advanceAndRun(1)
            assertFalse(model.isUnread())
            assertNull(model.state.markAllReadFeedback)
        }

    @Test
    fun listRetryDoesNotSupersedeAnInFlightUnreadRetry() = markAllReadTest { service, model ->
        service.statusRead = { throw httpError(400) }
        runStep { model.markAllRead() }
        val failure = model.unreadRetry()
        val check = deferred<Indicators>()
        var reads = 0
        service.statusRead = {
            reads++
            check.await()
        }
        runStep { model.retryUnreadConfirmation(failure) }
        runStep { model.retryFirstLoad(ChatListResource.Chats) }
        reject(check, httpError(503))
        assertEquals(1, reads)
        assertNotEquals(failure, model.unreadRetry())
    }

    @Test
    fun unreadRetryReturning400PreservesTheServerWaitForRealtimeRefresh() =
        markAllReadTest { service, model ->
            service.statusRead = { throw httpError(400) }
            runStep { model.markAllRead() }
            val failure = model.unreadRetry()

            val starts = mutableListOf<Long>()
            service.statusRead = {
                starts.add(currentTime)
                when (starts.size) {
                    1 -> throw httpError(429, retryAfter = 9)
                    2 -> throw httpError(400)
                    else -> EmptyIndicators
                }
            }
            refreshIndicators(model)
            advanceAndRun(1_000)
            runStep {
                model.retryUnreadConfirmation(failure)
                model.dismissMarkAllReadFeedback(failure)
            }
            assertNotEquals(failure, model.unreadRetry())

            runStep { model.requestIndicators(immediate = true, verifyReadCursors = true) }
            advanceAndRun(8_000)
            assertEquals(listOf(0L, 1_000L, 9_000L), starts)
            assertFalse(model.isUnread())
            assertNull(model.state.markAllReadFeedback)
        }

    @Test
    fun repeatedMarkAllReadConfirmationFailuresOfferOneRetryInInbox() =
        markAllReadTest { service, model ->
            service.statusRead = { throw httpError(503) }
            runStep { model.markAllRead() }
            advanceAndRun(3_000)
            assertNull(model.state.markAllReadFeedback)
            advanceAndRun(3_000)
            assertTrue(model.isUnread())
            model.dismissMarkAllReadFeedback(model.unreadRetry())
            service.statusRead = { throw httpError(400) }
            advanceAndRun(6_000)
            assertEquals(Phase.Failed, model.state.indicatorsPhase)
            assertNull(model.state.markAllReadFeedback)
        }

    @Test
    fun markAllReadAfterRepeatedBackgroundFailuresOffersOneRetryInUnread() =
        markAllReadTest { service, model ->
            model.selectFilter(Filter.Unread)
            val starts = mutableListOf<Long>()
            var writes = 0
            service.markAllReadWrite = { writes++ }
            service.statusRead = {
                starts.add(currentTime)
                throw httpError(503)
            }
            refreshIndicators(model)
            advanceAndRun(6_000)
            assertNull(model.state.markAllReadFeedback)

            runStep { model.markAllRead() }
            model.dismissMarkAllReadFeedback(model.unreadRetry())
            advanceAndRun(12_000)
            assertEquals(listOf(0L, 3_000L, 6_000L, 6_000L, 18_000L), starts)
            assertEquals(1, writes)
            assertNull(model.state.markAllReadFeedback)
        }

    @Test
    fun recoveredMarkAllReadLeavesLaterRefreshFailuresQuiet() = markAllReadTest { service, model ->
        service.statusRead = { throw httpError(503) }
        runStep { model.markAllRead() }
        service.statusRead = { EmptyIndicators }
        advanceAndRun(3_000)
        assertFalse(model.isUnread())
        service.statusRead = { throw httpError(400) }
        refreshIndicators(model)
        assertEquals(Phase.Failed, model.state.indicatorsPhase)
        assertNull(model.state.markAllReadFeedback)
    }

    @Test
    fun switchingFiltersKeepsTheSameMarkAllReadConfirmationUntilDismissed() =
        markAllReadTest { service, model ->
            val readback = deferred<Indicators>()
            service.statusRead = { readback.await() }
            runStep { model.markAllRead() }
            model.selectFilter(Filter.Unread)
            reject(readback, httpError(400))

            assertTrue(model.isUnread())
            val failure = model.unreadRetry()
            model.selectFilter(Filter.Inbox)
            assertEquals(failure, model.state.markAllReadFeedback)
            model.dismissMarkAllReadFeedback(failure)
            assertNull(model.state.markAllReadFeedback)
        }

    @Test
    fun interruptedUnreadRetryRestoresTheOfferWithoutBypassingTheServerWaitOnResume() =
        markAllReadTest { service, model ->
            val held = deferred<Indicators>()
            var writes = 0
            var reads = 0
            service.markAllReadWrite = { writes++ }
            service.statusRead = {
                when (++reads) {
                    1 -> throw httpError(429, retryAfter = 9)
                    2 -> throw httpError(400)
                    3 -> held.await()
                    else -> EmptyIndicators
                }
            }
            refreshIndicators(model)
            runStep { model.markAllRead() }
            val offer = model.unreadRetry()
            runStep { model.retryUnreadConfirmation(offer) }
            assertNull(model.state.markAllReadFeedback)
            runStep { model.activityForegroundChanged(false) }
            runStep { model.activityForegroundChanged(true) }
            assertSame(offer, model.state.markAllReadFeedback)
            assertAtBoundary(9_000, before = 3, after = 4) { reads }
            assertFalse(model.isUnread())
            assertNull(model.state.markAllReadFeedback)
            assertEquals(1, writes)
        }

    @Test
    fun returningToListDuringMarkAllReadBackoffDoesNotReplayFeedback() =
        markAllReadTest { service, model ->
            service.statusRead = { throw httpError(503) }
            runStep { model.markAllRead() }
            model.listPaneVisibilityChanged(false)
            model.listPaneVisibilityChanged(true)
            service.statusRead = { throw httpError(400) }
            advanceAndRun(3_000)
            assertEquals(Phase.Failed, model.state.indicatorsPhase)
            assertNull(model.state.markAllReadFeedback)
        }

    @Test
    fun queuedMarkAllReadVerificationBelongsToTheOriginalPane() =
        markAllReadTest { service, model ->
            val oldRead = deferred<Indicators>()
            service.statusRead = { oldRead.await() }
            refreshIndicators(model)
            runStep { model.markAllRead() }
            model.listPaneVisibilityChanged(false)
            model.listPaneVisibilityChanged(true)
            service.statusRead = { throw httpError(400) }
            complete(oldRead, unreadOnly())
            assertEquals(Phase.Failed, model.state.indicatorsPhase)
            assertNull(model.state.markAllReadFeedback)
        }

    @Test
    fun failedMarkAllReadReportsOnlyTheCommandErrorWhenReconciliationAlsoFails() =
        markAllReadTest { service, model ->
            service.markAllReadWrite = { throw lostResponse("response lost") }
            service.statusRead = { throw httpError(503) }
            runStep { model.markAllRead() }
            val error = model.state.markAllReadFeedback
            assertTrue(error is MarkAllRead.WriteFailed)
            model.dismissMarkAllReadFeedback(checkNotNull(error))

            service.statusRead = { throw httpError(400) }
            advanceAndRun(3_000)
            assertEquals(Phase.Failed, model.state.indicatorsPhase)
            assertTrue(model.isUnread())
            assertNull(model.state.markAllReadFeedback)
        }
}

internal class ChatListReadMutationModelTest : ChatListTestFixture() {
    @Test
    fun unreadRetryDeliveredAfterPauseWaitsForTheListToResume() =
        refreshedModelTest(
            setup = {
                statusRead = { unreadOnly() }
                markAllReadWrite = {}
            },
        ) { service, model ->
            service.statusRead = { throw httpError(400) }
            runStep { model.markAllRead() }
            val offer = model.state.markAllReadFeedback as MarkAllRead.Retry
            model.activityForegroundChanged(false)
            var reads = 0
            service.statusRead = {
                if (++reads == 1) throw httpError(503)
                EmptyIndicators
            }
            runStep { model.retryUnreadConfirmation(offer) }
            assertEquals(0, reads)
            runStep { model.activityForegroundChanged(true) }
            assertEquals(1, reads)
            assertTrue(model.state.markAllReadFeedback is MarkAllRead.Retry)
            assertAtBoundary(3_000, before = 1, after = 2) { reads }
            assertFalse(model.isUnread())
            assertNull(model.state.markAllReadFeedback)
        }

    @Test
    fun aBulkWriteFailureWhilePausedStaysWithTheSameListPane() {
        val write = gate()
        refreshedModelTest(
            setup = {
                statusRead = { unreadOnly() }
                markAllReadWrite = { write.await() }
            },
        ) { _, model ->
            runStep { model.markAllRead() }
            model.activityForegroundChanged(false)
            reject(write, lostResponse("response lost"))
            runStep { model.activityForegroundChanged(true) }
            assertTrue(model.state.markAllReadFeedback is MarkAllRead.WriteFailed)
            model.listPaneVisibilityChanged(false)
            assertNull(model.state.markAllReadFeedback)
        }
    }

    @Test
    fun resumingTheSameListConfirmsThePausedCommandWithoutRepeatingIt() {
        val write = gate()
        var writes = 0
        refreshedModelTest(
            setup = {
                statusRead = { unreadOnly() }
                markAllReadWrite = {
                    writes++
                    write.await()
                }
            },
        ) { service, model ->
            runStep { model.markAllRead() }
            model.activityForegroundChanged(false)
            release(write)
            service.statusRead = { throw httpError(400) }
            runStep { model.activityForegroundChanged(true) }
            val retry = model.state.markAllReadFeedback as MarkAllRead.Retry
            service.statusRead = { EmptyIndicators }
            runStep { model.retryUnreadConfirmation(retry) }
            assertFalse(model.isUnread())
            assertNull(model.state.markAllReadFeedback)
            assertEquals(1, writes)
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
            assertTrue(failed.markAllReadFeedback is MarkAllRead.WriteFailed)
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

    @Test
    fun resourceLevel403And404OnReadMutationsDoNotEscalateToSessionFailure() {
        for (failure in listOf(httpError(403, "FORBIDDEN"), httpError(404, "NOT_FOUND"))) {
            val failures = mutableListOf<Exception>()
            refreshedModelTest(
                onFailure = failures::add,
                setup = {
                    statusRead = { unreadIndicators() }
                    readWrite = { _, _ -> throw failure }
                    markAllReadWrite = { throw failure }
                },
            ) { _, model ->
                runRowAction(model, Action.MarkRead)
                runStep { model.markAllRead() }
                assertTrue(failures.isEmpty())
            }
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
                assertNotNull(model.state.projectList.refreshFailureOrder)
                model.listPaneVisibilityChanged(false)
                model.listPaneVisibilityChanged(true)
                assertNull(model.state.projectList.refreshFailureOrder)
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
    fun movesUseCurrentVisibleNeighborsButKeepHiddenAndArchivedRanks() {
        val hidden = seqId(90)
        val events =
            pinnedEvents(outsideFirst, outsideSecond, outsideThird, hidden) { "a$it" }
                .toMutableList()
        events += mutedEvent(25, true, thread = outsideSecond)
        events += archiveEvent(26, thread = outsideThird)
        events += chatEventWire(seqId(27), 27, hidden, "sort_touched", ",\"hidden\":true")
        events += projectMemberEvent(28, projectPinned)
        events += pinEvent(seqId(29), 29, projectPinned, "pinned", "a2V")
        refreshedModelTest({
            eventsRead = { page(events) }
            projectSnapshotRead = { singleProjectSnapshot() }
            statusRead = {
                val unread = listOf(outsideFirst, outsideSecond, outsideThird)
                Indicators(emptyMap(), unread.associateWith { CHAT_DATE })
            }
            pinReorderWrite = { id, rank, eventId ->
                events += pinEvent(eventId, 30, id, pinOrder = rank)
            }
        }) { _, model ->
            assertTrue(Action.MovePinDown in model.state.actionsFor(outsideFirst))
            model.selectFilter(Filter.Muted)
            assertFalse(model.performRowAction(outsideFirst, Action.MovePinDown))
            assertFalse(model.performRowAction(outsideSecond, Action.MovePinUp))

            model.selectFilter(Filter.Unread)
            assertEquals(listOf(outsideFirst, outsideThird), model.state.groupThreadIds())
            runRowAction(model, Action.MovePinDown, outsideFirst)
            assertEquals(listOf(outsideThird, outsideFirst), model.state.groupThreadIds())
            // Between the archived a2 and hidden a3. The other project's a2V is independent.
            assertEquals("a2V", model.state.confirmedThread(outsideFirst).pinOrder)
            assertFalse(model.performRowAction(outsideFirst, Action.MovePinDown))
            model.state.assertRowIdle()
        }
    }

    @Test
    fun aNewProjectUnreadCutoffInvalidatesThePinMenuSelection() {
        refreshedModelTest({
            listRead = { page(projectMemberEvent(17)) }
            projectSnapshotRead = { singleProjectSnapshot() }
            statusRead = { unreadIndicators(CHAT_IN_PROJECT) }
        }) { service, model ->
            model.selectFilter(Filter.Unread)
            assertTrue(Action.Pin in model.state.actionsFor(CHAT_IN_PROJECT, CHAT_PROJECT))
            service.projectEventsRead = {
                projectEvents(projectEvent(name = "Research", lastArchivedAt = CHAT_DATE))
            }
            refreshMetadata(model)
            assertTrue(model.state.groupThreadIds().isEmpty())
            assertFalse(model.performRowAction(CHAT_IN_PROJECT, Action.Pin))
            model.state.assertRowIdle()
        }
    }

    @Test
    fun archivedProjectPinsUseTheirOwnRanksAndCanMoveInMuted() {
        val unknown = seqId(90)
        val events =
            mutableListOf(
                chatEventWire(),
                pinEvent(seqId(18), 18, kind = "pinned", pinOrder = "Zy"),
                projectMemberEvent(19, projectPinned),
                pinEvent(seqId(20), 20, projectPinned, "pinned", "a0"),
                projectMemberEvent(21, projectUnpinned),
                mutedEvent(22, true, thread = projectPinned),
                mutedEvent(23, true, thread = projectUnpinned),
                projectMemberEvent(24, unknown, projectId = seqId(91)),
            )
        refreshedModelTest({
            eventsRead = { page(events) }
            projectSnapshotRead = {
                ProjectSnapshotVariant1(listOf(projectItem().copy(archived = true)), null, 0)
            }
            pinWrite = { id, rank, eventId -> events += pinEvent(eventId, 25, id, "pinned", rank) }
            pinReorderWrite = { id, rank, eventId ->
                events += pinEvent(eventId, 26, id, pinOrder = rank)
            }
        }) { _, model ->
            assertFalse(model.performRowAction(unknown, Action.Pin))
            assertFalse(model.performRowAction(projectUnpinned, Action.Pin))
            model.selectFilter(Filter.Archived)
            runRowAction(model, Action.Pin, projectUnpinned)
            assertEquals("Zz", model.state.confirmedThread(projectUnpinned).pinOrder)
            assertFalse(model.performRowAction(projectUnpinned, Action.Pin))

            model.selectFilter(Filter.Muted)
            assertEquals(listOf(projectUnpinned, projectPinned), model.state.groupThreadIds())
            runRowAction(model, Action.MovePinUp, projectPinned)
            assertEquals(listOf(projectPinned, projectUnpinned), model.state.groupThreadIds())
            model.state.assertRowIdle()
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
    fun failedWriteVerificationWhileAwayPreservesTheOriginalIndicatorWait() =
        refreshedModelTest(HeldIndicatorsService()) { service, model ->
            refreshIndicators(model)
            reject(service.reads[0], httpError(429, retryAfter = 9))
            advanceAndRun(1_000)
            runRowAction(model, Action.MarkRead)
            model.activityForegroundChanged(false)
            reject(service.reads[1], httpError(503))
            advanceAndRun(1_000)
            runStep { model.activityForegroundChanged(true) }
            assertAtBoundary(7_000, before = 2, after = 3) { service.reads.size }
            complete(service.reads[2], EmptyIndicators)
        }

    @Test
    fun anIndicatorReadbackFromBeforeBackgroundingCannotDelayTheResumedRead() =
        refreshedModelTest(HeldIndicatorsService()) { service, model ->
            runRowAction(model, Action.MarkRead)
            model.activityForegroundChanged(false)
            runStep { model.activityForegroundChanged(true) }
            reject(service.reads[0], httpError(503, retryAfter = 60))
            assertEquals(2, service.reads.size)
            complete(service.reads[1], EmptyIndicators)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
        }

    @Test
    fun indicatorWriteReadbackKeepsItsServerWaitAcrossNavigation() =
        refreshedModelTest(HeldIndicatorsService()) { service, model ->
            startSharedReadVerification(model, service)
            reject(service.reads[1], httpError(429, retryAfter = 9))
            advanceAndRun(1_000)
            model.listVisibilityChanged(false)
            advanceAndRun(1_000)
            runStep { model.listVisibilityChanged(true) }
            assertAtBoundary(7_000, before = 2, after = 3) { service.reads.size }
            complete(service.reads[2], EmptyIndicators)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
        }

    @Test
    fun writeVerificationPreemptsAWaitingIndicatorServerWaitWithPendingCursorRefresh() =
        refreshedModelTest(HeldIndicatorsService().apply { loseWriteResponses = true }) {
            service,
            model ->
            runRowAction(model, Action.MarkRead)
            reject(service.reads[0], httpError(503))
            advanceAndRun(3_000)
            reject(service.reads[1], httpError(429, retryAfter = 9))
            advanceAndRun(500)
            model.requestIndicators(immediate = true, verifyReadCursors = true)
            advanceAndRun(500)
            service.loseWriteResponses = false
            assertTrue(model.performRowAction(CHAT_IN_PROJECT, Action.MarkRead))
            runCurrent()
            assertEquals(3, service.reads.size)
            complete(service.reads[2], EmptyIndicators)
            advanceAndRun(10_000)
            assertEquals(3, service.reads.size)
            assertEquals(listOf(CHAT_PERSONAL), service.cursorReads)
            assertFalse(model.isUnread(CHAT_PERSONAL))
            assertFalse(model.isUnread(CHAT_IN_PROJECT))
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
        }

    @Test
    fun ordinaryIndicatorBackoffResetsAfterExitingDuringInitialListLoad() =
        catchUpModelTest { service, model ->
            val listGate = gate()
            val statusStarts = mutableListOf<Long>()
            service.listRead = {
                listGate.await()
                EmptyChatEvents
            }
            service.statusRead = {
                statusStarts.add(currentTime)
                if (statusStarts.size <= 4) throw httpError(503)
                EmptyIndicators
            }
            refreshAll(model)
            advanceAndRun(7_000)
            model.listVisibilityChanged(false)
            advanceAndRun(12_000)
            model.listVisibilityChanged(true)
            advanceAndRun(15_000)
            assertEquals(listOf(0L, 3_000L, 6_000L, 19_000L, 22_000L), statusStarts)
            release(listGate)
        }

    @Test
    fun hiddenInitialIndicatorServerWaitDoesNotExtendAfterExpiringAway() =
        catchUpModelTest { service, model ->
            val listGate = gate()
            val statusStarts = mutableListOf<Long>()
            service.listRead = {
                listGate.await()
                EmptyChatEvents
            }
            service.statusRead = {
                statusStarts.add(currentTime)
                if (statusStarts.size == 1) throw httpError(429, retryAfter = 9)
                EmptyIndicators
            }
            refreshAll(model)
            advanceAndRun(1_000)
            model.listVisibilityChanged(false)
            advanceAndRun(10_000)
            assertEquals(listOf(0L), statusStarts)
            model.listVisibilityChanged(true)
            advanceAndRun(0)
            assertEquals(listOf(0L, 11_000L), statusStarts)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            release(listGate)
        }

    @Test
    fun hiddenInitialIndicatorWaitResetsStateAndBackoffOnExit() = runTest {
        val cache = InMemoryChatListCache()
        cache.save(checkpointOf(page()), 1_234L)
        val listGate = gate()
        val statusStarts = mutableListOf<Long>()
        val service =
            Service().apply {
                listRead = {
                    listGate.await()
                    EmptyChatEvents
                }
                statusRead = {
                    statusStarts.add(currentTime)
                    if (statusStarts.size <= 5) throw httpError(503)
                    EmptyIndicators
                }
                muteWrite = { _, _, _ -> }
            }
        withCatchUpModel(service, cache = cache) { model ->
            refreshAll(model)
            advanceAndRun(7_000)
            assertEquals(listOf(0L, 3_000L, 6_000L), statusStarts)
            model.performRowAction(CHAT_PERSONAL, Action.Mute)
            advanceAndRun(0)
            assertEquals(listOf(0L, 3_000L, 6_000L, 7_000L), statusStarts)
            advanceAndRun(1_000)
            model.listVisibilityChanged(false)
            advanceAndRun(12_000)
            assertEquals(listOf(0L, 3_000L, 6_000L, 7_000L), statusStarts)
            assertEquals(Phase.Idle, model.state.indicatorsPhase)
            assertNull(model.state.indicatorsSkeletonStartedAt)
            model.listVisibilityChanged(true)
            advanceAndRun(3_000)
            assertEquals(listOf(0L, 3_000L, 6_000L, 7_000L, 20_000L, 23_000L), statusStarts)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            release(listGate)
        }
    }

    @Test
    fun hiddenInitialIndicatorWaitAndBackgroundWriteReadbackPreserveServerWait() = runTest {
        val cache = InMemoryChatListCache()
        cache.save(checkpointOf(page()), 1_234L)
        val listGate = gate()
        val statusStarts = mutableListOf<Long>()
        val service =
            Service().apply {
                listRead = {
                    listGate.await()
                    EmptyChatEvents
                }
                statusRead = {
                    statusStarts.add(currentTime)
                    when (statusStarts.size) {
                        1 -> throw httpError(429, retryAfter = 9)
                        2 -> throw httpError(503)
                        else -> EmptyIndicators
                    }
                }
                muteWrite = { _, _, _ -> }
            }
        withCatchUpModel(service, cache = cache) { model ->
            refreshAll(model)
            assertEquals(listOf(0L), statusStarts)
            advanceAndRun(200)
            model.listVisibilityChanged(false)
            assertEquals(Phase.Idle, model.state.indicatorsPhase)
            assertNull(model.state.indicatorsSkeletonStartedAt)
            advanceAndRun(300)
            model.performRowAction(CHAT_PERSONAL, Action.Mute)
            advanceAndRun(0)
            assertEquals(listOf(0L, 500L), statusStarts)
            assertEquals(Phase.Idle, model.state.indicatorsPhase)
            advanceAndRun(500)
            model.activityForegroundChanged(false)
            advanceAndRun(1_000)
            model.activityForegroundChanged(true)
            advanceAndRun(1_000)
            assertEquals(listOf(0L, 500L), statusStarts)
            model.listVisibilityChanged(true)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            assertNotNull(model.state.indicatorsSkeletonStartedAt)
            advanceAndRun(5_999)
            assertEquals(listOf(0L, 500L), statusStarts)
            advanceAndRun(1)
            assertEquals(listOf(0L, 500L, 9_000L), statusStarts)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            release(listGate)
        }
    }

    @Test
    fun immediateManualRetryBeforeQueuedIndicatorReadStartsStillRunsOnFailure() =
        refreshedModelTest { service, model ->
            var statusCalls = 0
            service.statusRead = {
                when (++statusCalls) {
                    1 -> throw httpError(503)
                    else -> EmptyIndicators
                }
            }
            model.refreshIndicators()
            model.retryFirstLoad(ChatListResource.Unread)
            runCurrent()
            assertEquals(2, statusCalls)
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
        }

    @Test
    fun supersededNonRetryableReadPreservesCursorVerificationOnManualRetry() =
        refreshedModelTest(HeldIndicatorsService().apply { loseWriteResponses = true }) {
            service,
            model ->
            runRowAction(model, Action.MarkRead)
            reject(service.reads[0], httpError(503))
            advanceAndRun(1_000)
            model.requestIndicators(immediate = true, verifyReadCursors = true)
            advanceAndRun(2_000)
            assertEquals(2, service.reads.size)
            runStep { model.retryFirstLoad(ChatListResource.Unread) }
            reject(service.reads[1], httpError(400))
            assertEquals(3, service.reads.size)
            complete(service.reads[2], EmptyIndicators)
            assertEquals(listOf(CHAT_PERSONAL), service.cursorReads)
            assertFalse(model.isUnread(CHAT_PERSONAL))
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
}
