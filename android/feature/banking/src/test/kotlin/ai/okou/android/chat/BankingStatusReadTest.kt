package ai.okou.android.chat

import ai.okou.android.SuspendGate
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.httpError
import ai.okou.android.completeOnExit
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class BankingStatusReadTest {
    private val key = BankingCardKey.forCard(bankingRequest, "message", bankingUrl)
    private val other = BankingCardKey.forCard(bankingRequest, "other", bankingUrl)
    private val resync = ChatChanges(resync = true)
    private val accessChanged = ChatChanges(bankingAccess = true)
    private val active = bankingStatusFixture(granted = true)
    private val revoked =
        active.copy(grant = active.grant!!.copy(status = BankingGrantStatus.REVOKED))
    private val continuation = FakeBankingContinuation()
    private val times = mutableListOf<Long>()
    private val sessions = mutableListOf<ApiFailure>()

    private fun TestScope.model(
        scope: CoroutineScope = this,
        saveGrant: suspend () -> BankingWorkspaceSnapshot = { error("Unexpected save") },
        read: suspend () -> BankingWorkspaceSnapshot,
    ): BankingActionModel {
        val service =
            object : BankingActionService {
                override suspend fun status(): BankingWorkspaceSnapshot {
                    times += testScheduler.currentTime
                    return read()
                }

                override suspend fun save(
                    accountIds: List<String>,
                    duration: BankingGrantDuration,
                    purpose: String,
                ) = saveGrant()

                override suspend fun connect(
                    mode: BankingConnectMode,
                    institutionLoginId: String?,
                ) = error("Unexpected connect")

                override suspend fun revoke() = error("Unexpected revoke")
            }
        return BankingActionModel(service, continuation, {}, { sessions += it }, scope)
    }

    private fun TestScope.openReview(
        read: suspend () -> BankingWorkspaceSnapshot,
    ): BankingActionModel {
        val model = model { if (times.size == 1) active else read() }
        model.activate(key)
        runCurrent()
        assertTrue(model.openEditor(key, bankingRequest))
        model.activate(key)
        return model
    }

    @Test
    fun distinctCardsShareAnInFlightReadButRefreshAfterItSettles() = runTest {
        val read = SuspendGate()
        val model =
            model(scope = this + UnconfinedTestDispatcher(testScheduler)) {
                if (times.size == 1) {
                    read.hold()
                    active
                } else revoked
            }
        completeOnExit(read.release) {
            model.activate(key)
            assertTrue(read.started.isCompleted)
            model.activate(other)
        }
        advanceUntilIdle()
        assertEquals(1, times.size)
        assertEquals(active, model.currentCard(key, bankingRequest).workspace.status)
        assertEquals(active, model.currentCard(other, bankingRequest).workspace.status)

        model.deactivate(other)
        model.activate(other)
        advanceUntilIdle()
        assertEquals(2, times.size)
        assertEquals(revoked, model.state.value.status)
    }

    @Test
    fun cardActivatedDuringSaveRequestsFreshStatusAfterTheWrite() = runTest {
        val save = SuspendGate()
        val model =
            model(
                saveGrant = {
                    save.hold()
                    active
                },
            ) {
                if (times.size == 1) bankingStatusFixture() else revoked
            }
        model.activate(key)
        runCurrent()
        completeOnExit(save.release) {
            model.saveGrant(bankingRequest, setOf(BANK_ACCOUNT), BankingGrantDuration.VALUE_7D)
            save.started.await()
            model.activate(other)
            runCurrent()
            assertEquals(1, times.size)
        }
        advanceUntilIdle()
        assertEquals(2, times.size)
        assertEquals(revoked, model.state.value.status)
    }

    @Test
    fun continueCannotCancelARevocationRead() = runTest {
        val refresh = SuspendGate()
        val model = openReview {
            refresh.hold()
            revoked
        }
        completeOnExit(refresh.release) {
            model.onChatChanges(accessChanged)
            refresh.started.await()
            model.continueRequest(key, bankingRequest)
            runCurrent()
            assertEquals(0, continuation.attempts.get())
        }
        advanceUntilIdle()

        val card = model.currentCard(key, bankingRequest)
        assertEquals(revoked, card.workspace.status)
        assertEquals(emptySet<String>(), card.workspace.editor?.selectedAccountIds)
        model.continueRequest(key, bankingRequest)
        advanceUntilIdle()
        assertEquals(0, continuation.attempts.get())
        assertEquals(2, times.size)
    }

    @Test
    fun inheritedChecksCannotBeSavedDuringOrAfterRevocation() = runTest {
        val refresh = SuspendGate()
        val model = openReview {
            refresh.hold()
            revoked
        }
        model.beginChange(key, checkNotNull(active.grant))
        assertEquals(setOf(BANK_ACCOUNT), model.state.value.editor?.selectedAccountIds)
        completeOnExit(refresh.release) {
            model.onChatChanges(accessChanged)
            refresh.started.await()
            model.saveEditorGrant(key)
            assertTrue(model.state.value.reading)
        }
        advanceUntilIdle()
        assertEquals(revoked, model.state.value.status)
        assertEquals(emptySet<String>(), model.state.value.editor?.selectedAccountIds)
        model.saveEditorGrant(key)
        advanceUntilIdle()
        assertEquals(0, continuation.attempts.get())
    }

    @Test
    fun refreshNeverRechecksDeselectedOrReturningAccounts() = runTest {
        val connection = checkNotNull(active.connection)
        val checking = connection.accounts.single()
        val savings = checking.copy(id = BANK_REPAIR_ACCOUNT, name = "Savings")
        var accounts = listOf(checking, savings)
        val model = openReview { active.copy(connection = connection.copy(accounts = accounts)) }
        model.beginChange(key, checkNotNull(active.grant))
        model.toggleAccount(key, checking.id, false)
        model.refresh()
        advanceUntilIdle()
        assertEquals(emptySet<String>(), model.state.value.editor?.selectedAccountIds)

        model.toggleAccount(key, checking.id, true)
        model.toggleAccount(key, savings.id, true)
        assertEquals(setOf(checking.id, savings.id), model.state.value.editor?.selectedAccountIds)
        accounts = listOf(checking.copy(repairRequired = true))
        model.refresh()
        advanceUntilIdle()
        assertEquals(emptySet<String>(), model.state.value.editor?.selectedAccountIds)
        accounts = listOf(checking, savings)
        model.refresh()
        advanceUntilIdle()
        assertEquals(emptySet<String>(), model.state.value.editor?.selectedAccountIds)
    }

    @Test
    fun revocationDuringAFailedSendPreventsAStaleRetry() = runTest {
        val send = SuspendGate()
        val refresh = SuspendGate()
        continuation.onSend = { send.hold() }
        continuation.failWith = ApiFailure.Network(IOException("offline"))
        val model = openReview {
            refresh.hold()
            revoked
        }
        completeOnExit(send.release, refresh.release) {
            model.continueRequest(key, bankingRequest)
            send.started.await()
            model.onChatChanges(accessChanged)
            assertEquals(1, times.size)
            send.release.complete(Unit)
            refresh.started.await()
            assertEquals(FollowupState.Failed, model.currentCard(key, bankingRequest).followup)
            model.continueRequest(key, bankingRequest)
        }
        advanceUntilIdle()

        val card = model.currentCard(key, bankingRequest)
        assertEquals(revoked, card.workspace.status)
        assertEquals(emptySet<String>(), card.workspace.editor?.selectedAccountIds)
        assertEquals(FollowupState.Idle, card.followup)
        assertEquals(1, continuation.attempts.get())
        assertEquals(2, times.size)
    }

    @Test
    fun aFailedRefreshCannotRevalidateCachedAccess() = runTest {
        val model = openReview {
            if (times.size == 2) throw httpError(400)
            active
        }
        model.onChatChanges(accessChanged)
        model.continueRequest(key, bankingRequest)
        advanceUntilIdle()
        assertTrue(model.state.value.failed)
        model.continueRequest(key, bankingRequest)
        advanceUntilIdle()
        assertEquals(0, continuation.attempts.get())

        model.refresh()
        advanceUntilIdle()
        model.continueRequest(key, bankingRequest)
        advanceUntilIdle()
        assertEquals(FollowupState.Sent, model.currentCard(key, bankingRequest).followup)
    }

    @Test
    fun onlyAReadCoveringTheLatestChangeCanRestoreExplicitContinue() = runTest {
        val older = SuspendGate()
        val latest = SuspendGate()
        val model = openReview {
            if (times.size == 2) older.hold() else latest.hold()
            active
        }
        completeOnExit(older.release, latest.release) {
            model.refresh()
            older.started.await()
            model.onChatChanges(resync)
            older.release.complete(Unit)
            latest.started.await()
            model.continueRequest(key, bankingRequest)
        }
        advanceUntilIdle()
        assertEquals(0, continuation.attempts.get())

        model.continueRequest(key, bankingRequest)
        advanceUntilIdle()
        assertEquals(1, continuation.attempts.get())
        assertEquals(3, times.size)
    }

    @Test
    fun ordinaryRefreshDoesNotBlockContinueOrCauseAnotherRead() = runTest {
        val refresh = SuspendGate()
        val model = openReview {
            refresh.hold()
            active
        }
        completeOnExit(refresh.release) {
            model.refresh()
            refresh.started.await()
            model.continueRequest(key, bankingRequest)
            runCurrent()
            assertEquals(FollowupState.Sent, model.currentCard(key, bankingRequest).followup)
        }
        advanceUntilIdle()
        assertEquals(1, continuation.attempts.get())
        assertEquals(2, times.size)
    }

    @Test
    fun statusRetryCoversResyncDuringBackoff() = runTest {
        val model = model {
            if (times.size == 1) throw ApiFailure.Network(IOException("offline"))
            bankingStatusFixture(granted = true)
        }
        model.activate(key)
        advanceTimeBy(1_000L)
        model.onChatChanges(resync)
        advanceUntilIdle()

        assertEquals(listOf(0L, 3_000L), times)
        assertTrue(model.state.value.matches(bankingRequest))
        assertFalse(model.state.value.reading)
    }

    @Test
    fun resyncDoesNotRestartRateLimitedStatusReads() = runTest {
        val last = SuspendGate()
        val model = model {
            if (times.size == 3) last.hold()
            throw httpError(429, retryAfter = 9)
        }
        completeOnExit(last.release) {
            model.activate(key)
            advanceTimeBy(1_000L)
            model.onChatChanges(resync)
            last.started.await()
            model.onChatChanges(resync)
        }
        advanceUntilIdle()

        assertEquals(listOf(0L, 9_000L, 18_000L), times)
        assertTrue(model.state.value.failed)
        assertFalse(model.state.value.reading)
    }

    @Test fun pauseDuringFirstStatusWaitKeepsBothRetries() = checkStatusPause(1_000L)

    @Test fun pauseDuringSecondStatusWaitKeepsOnlyTheLastRetry() = checkStatusPause(10_000L)

    private fun checkStatusPause(pauseAt: Long) = runTest {
        val model = model { throw httpError(429, retryAfter = 9) }
        model.activate(key)
        advanceTimeBy(pauseAt)
        model.deactivate(key)
        advanceTimeBy(1_000L)
        model.activate(key)
        advanceUntilIdle()

        assertEquals(listOf(0L, 9_000L, 18_000L), times)
        assertTrue(model.state.value.failed)
        assertFalse(model.state.value.reading)
    }

    @Test
    fun statusRetriesWhileOneObserverRemainsAndRecoversAfterAHiddenDeadline() = runTest {
        val model = model {
            if (times.size <= 2) throw httpError(429, retryAfter = 9)
            active
        }
        model.activate(key)
        model.activate(key)
        advanceTimeBy(1_000L)
        model.deactivate(key)
        advanceTimeBy(9_000L)
        model.deactivate(key)
        advanceTimeBy(10_000L)
        assertEquals(listOf(0L, 9_000L), times)

        model.activate(key)
        runCurrent()
        assertEquals(listOf(0L, 9_000L, 20_000L), times)
        assertEquals(active, model.state.value.status)
    }

    @Test
    fun lastObserverCancelsADispatchedRetryWithoutRestoringAnInvalidGrant() = runTest {
        var cancelled = false
        val model = model {
            when (times.size) {
                1 -> active
                2 -> throw httpError(429, retryAfter = 9)
                3 ->
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled = true
                    }
                else -> revoked
            }
        }
        model.activate(key)
        runCurrent()
        model.onChatChanges(accessChanged)
        advanceTimeBy(10_000L)
        model.deactivate(key)
        runCurrent()
        assertTrue(cancelled)
        assertTrue(model.state.value.grantInvalidated)

        model.activate(key)
        runCurrent()
        assertEquals(revoked, model.state.value.status)
        assertFalse(model.state.value.grantInvalidated)
    }

    @Test
    fun statusWaitBelongsToTheWorkspaceAcrossCardChanges() = runTest {
        val first = model(scope = backgroundScope) { throw httpError(429, retryAfter = 9) }
        first.activate(key)
        advanceTimeBy(1_000L)
        first.deactivate(key)
        first.activate(other)
        advanceTimeBy(9_000L)
        assertEquals(listOf(0L, 9_000L), times)

        backgroundScope.cancel()
        val next = model { active }
        next.activate(key)
        advanceTimeBy(10_000L)
        assertEquals(listOf(0L, 9_000L, 10_000L), times)
        assertEquals(active, next.state.value.status)
    }

    @Test
    fun resyncAfterStatusRetryDispatchReadsNewGrantOnce() = runTest {
        val retry = SuspendGate()
        val model = model {
            when (times.size) {
                1 -> throw ApiFailure.Network(IOException("offline"))
                2 -> retry.hold()
            }
            bankingStatusFixture(granted = times.size >= 3)
        }
        completeOnExit(retry.release) {
            model.activate(key)
            advanceTimeBy(3_500L)
            assertTrue(retry.started.isCompleted)
            repeat(2) { model.onChatChanges(resync) }
        }
        advanceUntilIdle()

        assertEquals(listOf(0L, 3_000L, 3_500L), times)
        assertTrue(model.state.value.matches(bankingRequest))
    }

    @Test
    fun authorizationLossDropsQueuedResyncAndClearsEditorAndStatus() {
        val forbidden = httpError(403)
        val update = ApiFailure.UpdateRequired(RequiredUpdate("0.4.0"))
        for (failure in listOf(forbidden, httpError(401), update)) {
            runTest {
                times.clear()
                sessions.clear()
                val gate = SuspendGate()
                val model = model {
                    if (times.size == 1) return@model bankingStatusFixture()
                    gate.hold()
                    throw failure
                }
                model.activate(key)
                runCurrent()
                assertTrue(model.openEditor(key, bankingRequest))
                completeOnExit(gate.release) {
                    model.refresh()
                    advanceTimeBy(1_000L)
                    model.onChatChanges(resync)
                }
                advanceUntilIdle()

                assertEquals(listOf(0L, 0L), times)
                assertNull(model.state.value.status)
                assertNull(model.state.value.editor)
                assertTrue(model.state.value.failed)
                assertEquals(if (failure === forbidden) emptyList() else listOf(failure), sessions)
            }
        }
    }

    @Test
    fun anOlderSaveCannotRevalidateAccessAfterTheLastCardUnmounts() = runTest {
        val save = SuspendGate()
        val refresh = SuspendGate()
        val model =
            model(
                saveGrant = {
                    save.hold()
                    active
                },
            ) {
                if (times.size == 1) return@model bankingStatusFixture()
                refresh.hold()
                revoked
            }
        model.activate(key)
        runCurrent()
        completeOnExit(save.release, refresh.release) {
            model.saveGrant(bankingRequest, setOf(BANK_ACCOUNT), BankingGrantDuration.VALUE_7D)
            save.started.await()
            model.onChatChanges(accessChanged)
            model.deactivate(key)
            save.release.complete(Unit)
            runCurrent()
            assertEquals(1, times.size)

            model.activate(key)
            refresh.started.await()
            model.continueRequest(key, bankingRequest)
        }
        advanceUntilIdle()
        assertEquals(0, continuation.attempts.get())
        assertEquals(revoked, model.state.value.status)
    }

    @Test
    fun resyncDuringAnExclusiveWriteRefreshesOnceAfterSuccessAndStopsOnDenial() {
        for (denied in listOf(false, true)) {
            runTest {
                times.clear()
                val save = SuspendGate()
                val model =
                    model(
                        saveGrant = {
                            save.hold()
                            if (denied) throw httpError(403)
                            bankingStatusFixture(granted = true)
                        },
                    ) {
                        bankingStatusFixture()
                    }
                model.activate(key)
                runCurrent()
                completeOnExit(save.release) {
                    model.saveGrant(
                        bankingRequest,
                        setOf(BANK_ACCOUNT),
                        BankingGrantDuration.VALUE_7D,
                    )
                    runCurrent()
                    assertTrue(model.state.value.busy)
                    repeat(2) { model.onChatChanges(resync) }
                    advanceTimeBy(1_000L)
                    assertEquals(listOf(0L), times)
                }
                advanceUntilIdle()

                assertFalse(model.state.value.busy)
                assertEquals(if (denied) listOf(0L) else listOf(0L, 1_000L), times)
                assertEquals(denied, model.state.value.status == null)
            }
        }
    }
}
