package ai.okou.android.chat

import ai.okou.android.SuspendGate
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.httpError
import ai.okou.android.completeOnExit
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class BankingStatusReadTest {
    private val key = BankingCardKey.forCard(bankingRequest, "message", bankingUrl)
    private val resync = ChatChanges(resync = true)
    private val times = mutableListOf<Long>()
    private val sessions = mutableListOf<ApiFailure>()

    private fun TestScope.model(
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
        return BankingActionModel(service, FakeBankingContinuation(), {}, { sessions += it }, this)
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
        val model = model { throw httpError(429, retryAfter = 9) }
        model.activate(key)
        advanceTimeBy(1_000L)
        model.onChatChanges(resync)
        advanceUntilIdle()

        assertEquals(listOf(0L, 9_000L, 18_000L), times)
        assertTrue(model.state.value.failed)
        assertFalse(model.state.value.reading)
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
