package ai.okou.android.settings

import ai.okou.android.SuspendGate
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.httpError
import ai.okou.android.completeOnExit
import ai.okou.android.settings.CodexResetModel.Phase
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CodexResetModelTest {
    @Test
    fun ordinaryDeniedReadClearsAccountCancelsQueuedReadAndRecoversOnExplicitTriggers() = runTest {
        val request = CodexResetRequest("denied-account", "denied-op")
        var reads = 0
        var mode = "initial"
        val denyGate = SuspendGate()
        val service =
            fakeService(
                onSubscription = { accountId ->
                    reads++
                    when (mode) {
                        "initial" -> resettableCodexSubscription(accountId, "initial@example.test")
                        "deny-gated" -> {
                            denyGate.hold()
                            throw httpError(403)
                        }
                        "deny" -> throw httpError(403)
                        "transient" -> throw httpError(503)
                        "restored-resync" ->
                            resettableCodexSubscription(accountId, "restored-resync@example.test")
                        "restored-lifecycle" ->
                            resettableCodexSubscription(
                                accountId,
                                "restored-lifecycle@example.test",
                            )
                        else -> error("Unexpected mode: $mode")
                    }
                },
            )
        withModel(service) { model ->
            completeOnExit(denyGate.release) {
                runStep { model.activate(request) }
                assertEquals(Phase.Ready, model.state.value[request]?.phase)
                assertEquals(
                    "initial@example.test",
                    model.state.value[request]?.account?.accountEmail,
                )
                assertEquals(1, reads)

                mode = "deny-gated"
                runStep { model.refreshVisible() }
                denyGate.started.await()
                runStep { model.refreshVisible() }
                runStep { model.refreshVisible() }
                runStep { denyGate.release.complete(Unit) }
                advanceUntilIdle()

                val denied = requireNotNull(model.state.value[request])
                assertEquals(Phase.Unavailable, denied.phase)
                assertNull(denied.account)
                assertFalse(denied.removed)
                assertEquals(2, reads)

                mode = "transient"
                runStep { model.refreshVisible() }
                advanceUntilIdle()
                val stillDenied = requireNotNull(model.state.value[request])
                assertEquals(Phase.Unavailable, stillDenied.phase)
                assertNull(stillDenied.account)
                assertFalse(stillDenied.removed)
                assertEquals(5, reads)

                mode = "restored-resync"
                runStep { model.refreshVisible() }
                val recoveredByResync = requireNotNull(model.state.value[request])
                assertEquals(Phase.Ready, recoveredByResync.phase)
                assertEquals(
                    "restored-resync@example.test",
                    recoveredByResync.account?.accountEmail,
                )
                assertFalse(recoveredByResync.removed)
                assertEquals(6, reads)

                mode = "deny"
                runStep { model.refreshVisible() }
                val deniedAgain = requireNotNull(model.state.value[request])
                assertEquals(Phase.Unavailable, deniedAgain.phase)
                assertNull(deniedAgain.account)
                assertFalse(deniedAgain.removed)
                assertEquals(7, reads)

                mode = "restored-lifecycle"
                runStep { model.deactivate(request) }
                assertEquals(Phase.Unavailable, model.state.value[request]?.phase)
                assertNull(model.state.value[request]?.account)
                runStep { model.activate(request) }
                val recoveredByLifecycle = requireNotNull(model.state.value[request])
                assertEquals(Phase.Ready, recoveredByLifecycle.phase)
                assertEquals(
                    "restored-lifecycle@example.test",
                    recoveredByLifecycle.account?.accountEmail,
                )
                assertEquals(8, reads)
            }
        }
    }

    @Test
    fun ordinaryConfirmedRemovalClearsAccountCancelsQueuedReadAndStaysTerminal() = runTest {
        val mismatch = resettableCodexSubscription("other-account", "other@example.test")
        val scenarios =
            listOf<Pair<String, () -> ModelAccountSubscription>>(
                "404" to { throw httpError(404) },
                "410" to { throw httpError(410) },
                "mismatch" to { mismatch },
            )
        for ((name, failWith) in scenarios) {
            val request = CodexResetRequest("removed-$name", "op-$name")
            var reads = 0
            var restored = false
            val gate = SuspendGate()
            val service =
                fakeService(
                    onSubscription = { accountId ->
                        when (++reads) {
                            1 -> resettableCodexSubscription(accountId, "loaded-$name@example.test")
                            2 -> {
                                gate.hold()
                                failWith()
                            }
                            else ->
                                if (restored) {
                                    resettableCodexSubscription(accountId, "back@example.test")
                                } else {
                                    error("Unexpected read $reads for $name")
                                }
                        }
                    },
                )
            withModel(service) { model ->
                completeOnExit(gate.release) {
                    runStep { model.activate(request) }
                    assertEquals(Phase.Ready, model.state.value[request]?.phase)

                    runStep { model.refreshVisible() }
                    gate.started.await()
                    runStep { model.refreshVisible() }
                    runStep { gate.release.complete(Unit) }
                    advanceUntilIdle()

                    val removed = requireNotNull(model.state.value[request])
                    assertEquals(Phase.Unavailable, removed.phase)
                    assertNull(removed.account)
                    assertTrue(removed.removed)
                    assertEquals(2, reads)

                    restored = true
                    runStep { model.refreshVisible() }
                    runStep { model.refreshVisible() }
                    runStep { model.deactivate(request) }
                    runStep { model.activate(request) }
                    advanceUntilIdle()

                    val afterTriggers = requireNotNull(model.state.value[request])
                    assertEquals(Phase.Unavailable, afterTriggers.phase)
                    assertNull(afterTriggers.account)
                    assertTrue(afterTriggers.removed)
                    assertEquals(2, reads)
                }
            }
        }
    }

    @Test
    fun ordinarySessionFailureClearsAccountCancelsQueuedReadAndReportsFailure() = runTest {
        val failures =
            listOf(
                httpError(401),
                ApiFailure.Unauthenticated(),
                ApiFailure.UpdateRequired(RequiredUpdate("0.4.0")),
            )
        for ((index, failure) in failures.withIndex()) {
            val request = CodexResetRequest("session-$index", "op-$index")
            var reads = 0
            val gate = SuspendGate()
            val reported = mutableListOf<ApiFailure>()
            val service =
                fakeService(
                    onSubscription = { accountId ->
                        when (++reads) {
                            1 -> resettableCodexSubscription(accountId, "active@example.test")
                            2 -> {
                                gate.hold()
                                throw failure
                            }
                            else -> error("Unexpected read $reads")
                        }
                    },
                )
            withModel(service, onFailure = { reported += it }) { model ->
                completeOnExit(gate.release) {
                    runStep { model.activate(request) }
                    assertEquals(Phase.Ready, model.state.value[request]?.phase)

                    runStep { model.refreshVisible() }
                    gate.started.await()
                    runStep { model.refreshVisible() }
                    runStep { gate.release.complete(Unit) }
                    advanceUntilIdle()

                    val entry = requireNotNull(model.state.value[request])
                    assertEquals(Phase.Unavailable, entry.phase)
                    assertNull(entry.account)
                    assertFalse(entry.removed)
                    assertEquals(2, reads)
                    assertEquals(listOf(failure), reported)
                }
            }
        }
    }

    @Test
    fun ordinaryTransientReadFailurePreservesAuthorizedAccount() = runTest {
        val request = CodexResetRequest("transient-account", "transient-op")
        var mode = "initial"
        val service =
            fakeService(
                onSubscription = { accountId ->
                    when (mode) {
                        "initial" -> resettableCodexSubscription(accountId, "keep@example.test")
                        "503" -> throw httpError(503)
                        "network" -> throw ApiFailure.Network(IOException("offline"))
                        "fresh" -> resettableCodexSubscription(accountId, "fresh@example.test")
                        else -> error("Unexpected mode: $mode")
                    }
                },
            )
        withModel(service) { model ->
            runStep { model.activate(request) }
            assertEquals("keep@example.test", model.state.value[request]?.account?.accountEmail)

            mode = "503"
            runStep { model.refreshVisible() }
            advanceUntilIdle()
            assertEquals(Phase.ReadFailed, model.state.value[request]?.phase)
            assertEquals("keep@example.test", model.state.value[request]?.account?.accountEmail)

            mode = "network"
            runStep { model.refreshVisible() }
            advanceUntilIdle()
            assertEquals(Phase.ReadFailed, model.state.value[request]?.phase)
            assertEquals("keep@example.test", model.state.value[request]?.account?.accountEmail)

            mode = "fresh"
            runStep { model.refreshVisible() }
            assertEquals(Phase.Ready, model.state.value[request]?.phase)
            assertEquals("fresh@example.test", model.state.value[request]?.account?.accountEmail)
        }
    }

    @Test
    fun lateCancelledReadResultDoesNotRestoreClearedAccountOnOrdinaryOrCompletedPaths() = runTest {
        val ordinary = CodexResetRequest("late-ordinary", "late-ordinary-op")
        var ordinaryCalls = 0
        val ordinaryStaleStarted = CompletableDeferred<Unit>()
        val releaseOrdinaryStale = CompletableDeferred<Unit>()
        val ordinaryService =
            fakeService(
                onSubscription = { accountId ->
                    when (++ordinaryCalls) {
                        1 -> resettableCodexSubscription(accountId, "initial@example.test")
                        2 -> {
                            ordinaryStaleStarted.complete(Unit)
                            withContext(NonCancellable) {
                                releaseOrdinaryStale.await()
                                resettableCodexSubscription(accountId, "stale@example.test")
                            }
                        }
                        else -> throw httpError(403)
                    }
                },
            )
        withModel(ordinaryService) { model ->
            completeOnExit(releaseOrdinaryStale) {
                runStep { model.activate(ordinary) }
                assertEquals(Phase.Ready, model.state.value[ordinary]?.phase)

                runStep { model.refreshVisible() }
                ordinaryStaleStarted.await()
                runStep { model.deactivate(ordinary) }
                runStep { model.activate(ordinary) }
                assertEquals(Phase.Unavailable, model.state.value[ordinary]?.phase)
                assertNull(model.state.value[ordinary]?.account)

                releaseOrdinaryStale.complete(Unit)
                runCurrent()
                assertEquals(Phase.Unavailable, model.state.value[ordinary]?.phase)
                assertNull(model.state.value[ordinary]?.account)
            }
        }

        val completed = CodexResetRequest("late-completed", "late-completed-op")
        var completedCalls = 0
        val completedStaleStarted = CompletableDeferred<Unit>()
        val releaseCompletedStale = CompletableDeferred<Unit>()
        val completedService =
            fakeService(
                onSubscription = { accountId ->
                    when (++completedCalls) {
                        1,
                        2 -> resettableCodexSubscription(accountId, "done@example.test")
                        3 -> {
                            completedStaleStarted.complete(Unit)
                            withContext(NonCancellable) {
                                releaseCompletedStale.await()
                                resettableCodexSubscription(accountId, "stale-done@example.test")
                            }
                        }
                        else -> throw httpError(404)
                    }
                },
                onReset = { _, _ -> SubscriptionResetResult(SubscriptionResetOutcome.RESET) },
            )
        withModel(completedService) { model ->
            completeOnExit(releaseCompletedStale) {
                runStep { model.activate(completed) }
                val account = requireNotNull(model.state.value[completed]?.account)
                runStep { model.reset(completed, account) }
                assertEquals(Phase.ResetDone, model.state.value[completed]?.phase)

                runStep { model.refreshVisible() }
                completedStaleStarted.await()
                runStep { model.deactivate(completed) }
                runStep { model.activate(completed) }
                val removed = requireNotNull(model.state.value[completed])
                assertEquals(Phase.ResetDone, removed.phase)
                assertEquals(SubscriptionResetOutcome.RESET, removed.outcome)
                assertNull(removed.account)
                assertTrue(removed.removed)

                releaseCompletedStale.complete(Unit)
                runCurrent()
                val settled = requireNotNull(model.state.value[completed])
                assertEquals(Phase.ResetDone, settled.phase)
                assertEquals(SubscriptionResetOutcome.RESET, settled.outcome)
                assertNull(settled.account)
                assertTrue(settled.removed)
            }
        }
    }

    @Test
    fun completedResetClearsAccountOnDenialAndRemovalWhilePreservingOutcome() = runTest {
        val request = CodexResetRequest("done-account", "done-op")
        var reads = 0
        var mode = "ready"
        val denyGate = SuspendGate()
        val removeGate = SuspendGate()
        val service =
            fakeService(
                onSubscription = { accountId ->
                    reads++
                    when (mode) {
                        "ready" ->
                            resettableCodexSubscription(accountId, "after-reset@example.test")
                        "deny-gated" -> {
                            denyGate.hold()
                            throw httpError(403)
                        }
                        "transient" -> throw httpError(503)
                        "restored" ->
                            resettableCodexSubscription(accountId, "restored@example.test")
                        "remove-gated" -> {
                            removeGate.hold()
                            throw httpError(404)
                        }
                        else -> error("Unexpected mode: $mode")
                    }
                },
                onReset = { _, _ -> SubscriptionResetResult(SubscriptionResetOutcome.RESET) },
            )
        withModel(service) { model ->
            completeOnExit(denyGate.release, removeGate.release) {
                runStep { model.activate(request) }
                val initial = requireNotNull(model.state.value[request]?.account)
                runStep { model.reset(request, initial) }
                assertEquals(Phase.ResetDone, model.state.value[request]?.phase)
                assertEquals(SubscriptionResetOutcome.RESET, model.state.value[request]?.outcome)
                assertEquals(2, reads)

                mode = "deny-gated"
                runStep { model.refreshVisible() }
                denyGate.started.await()
                runStep { model.refreshVisible() }
                runStep { denyGate.release.complete(Unit) }
                advanceUntilIdle()

                val denied = requireNotNull(model.state.value[request])
                assertEquals(Phase.ResetDone, denied.phase)
                assertEquals(SubscriptionResetOutcome.RESET, denied.outcome)
                assertNull(denied.account)
                assertFalse(denied.removed)
                assertEquals(3, reads)

                mode = "transient"
                runStep { model.refreshVisible() }
                advanceUntilIdle()
                assertNull(model.state.value[request]?.account)
                assertEquals(SubscriptionResetOutcome.RESET, model.state.value[request]?.outcome)
                assertEquals(6, reads)

                mode = "restored"
                runStep { model.deactivate(request) }
                runStep { model.activate(request) }
                val restored = requireNotNull(model.state.value[request])
                assertEquals(Phase.ResetDone, restored.phase)
                assertEquals(SubscriptionResetOutcome.RESET, restored.outcome)
                assertEquals("restored@example.test", restored.account?.accountEmail)
                assertFalse(restored.removed)
                assertEquals(7, reads)

                mode = "transient"
                runStep { model.refreshVisible() }
                advanceUntilIdle()
                assertEquals(
                    "restored@example.test",
                    model.state.value[request]?.account?.accountEmail,
                )
                assertEquals(SubscriptionResetOutcome.RESET, model.state.value[request]?.outcome)
                assertEquals(10, reads)

                mode = "remove-gated"
                runStep { model.refreshVisible() }
                removeGate.started.await()
                runStep { model.refreshVisible() }
                runStep { removeGate.release.complete(Unit) }
                advanceUntilIdle()

                val removed = requireNotNull(model.state.value[request])
                assertEquals(Phase.ResetDone, removed.phase)
                assertEquals(SubscriptionResetOutcome.RESET, removed.outcome)
                assertNull(removed.account)
                assertTrue(removed.removed)
                assertEquals(11, reads)

                mode = "restored"
                runStep { model.refreshVisible() }
                runStep { model.deactivate(request) }
                runStep { model.activate(request) }
                advanceUntilIdle()
                assertNull(model.state.value[request]?.account)
                assertEquals(SubscriptionResetOutcome.RESET, model.state.value[request]?.outcome)
                assertTrue(model.state.value[request]?.removed == true)
                assertEquals(11, reads)
            }
        }
    }

    @Test
    fun completedResetSessionFailureClearsAccountCancelsQueuedReadAndPreservesOutcome() = runTest {
        val request = CodexResetRequest("done-session", "done-session-op")
        var reads = 0
        val gate = SuspendGate()
        val reported = mutableListOf<ApiFailure>()
        val unauthorized = httpError(401)
        val service =
            fakeService(
                onSubscription = { accountId ->
                    when (++reads) {
                        1,
                        2 -> resettableCodexSubscription(accountId, "done@example.test")
                        3 -> {
                            gate.hold()
                            throw unauthorized
                        }
                        else -> error("Unexpected read $reads")
                    }
                },
                onReset = { _, _ -> SubscriptionResetResult(SubscriptionResetOutcome.RESET) },
            )
        withModel(service, onFailure = { reported += it }) { model ->
            completeOnExit(gate.release) {
                runStep { model.activate(request) }
                val account = requireNotNull(model.state.value[request]?.account)
                runStep { model.reset(request, account) }
                assertEquals(Phase.ResetDone, model.state.value[request]?.phase)

                runStep { model.refreshVisible() }
                gate.started.await()
                runStep { model.refreshVisible() }
                runStep { gate.release.complete(Unit) }
                advanceUntilIdle()

                val entry = requireNotNull(model.state.value[request])
                assertEquals(Phase.ResetDone, entry.phase)
                assertEquals(SubscriptionResetOutcome.RESET, entry.outcome)
                assertNull(entry.account)
                assertFalse(entry.removed)
                assertEquals(3, reads)
                assertEquals(listOf<ApiFailure>(unauthorized), reported)
            }
        }
    }

    @Test
    fun rejectedWritePreservesAuthorizedAccountAndUncertainWritePreservesOriginalIdentity() =
        runTest {
            val rejected = CodexResetRequest("write-reject", "write-reject-op")
            var readCount = 0
            var readMode = "ok"
            var writeError: ApiFailure = httpError(403)
            val rejectedService =
                fakeService(
                    onSubscription = { accountId ->
                        readCount++
                        when (readMode) {
                            "ok" -> resettableCodexSubscription(accountId, "readable@example.test")
                            "404" -> throw httpError(404)
                            else -> error("Unexpected read mode: $readMode")
                        }
                    },
                    onReset = { _, _ -> throw writeError },
                )
            withModel(rejectedService) { model ->
                runStep { model.activate(rejected) }
                val account = requireNotNull(model.state.value[rejected]?.account)
                assertEquals(1, readCount)

                runStep { model.reset(rejected, account) }
                val after403Write = requireNotNull(model.state.value[rejected])
                assertEquals(Phase.ReadFailed, after403Write.phase)
                assertEquals("readable@example.test", after403Write.account?.accountEmail)
                assertEquals(1, readCount)

                runStep { model.refreshVisible() }
                assertEquals(Phase.Ready, model.state.value[rejected]?.phase)
                assertEquals(2, readCount)

                writeError = httpError(404)
                runStep { model.reset(rejected, account) }
                val after404Write = requireNotNull(model.state.value[rejected])
                assertEquals(Phase.ReadFailed, after404Write.phase)
                assertEquals("readable@example.test", after404Write.account?.accountEmail)
                assertEquals(2, readCount)

                readMode = "404"
                runStep { model.refreshVisible() }
                val afterAuthoritativeRead = requireNotNull(model.state.value[rejected])
                assertEquals(Phase.Unavailable, afterAuthoritativeRead.phase)
                assertNull(afterAuthoritativeRead.account)
                assertTrue(afterAuthoritativeRead.removed)
                assertEquals(3, readCount)
            }

            val uncertain = CodexResetRequest("write-uncertain", "write-uncertain-op")
            var uncertainReads = 0
            var writeAttempts = 0
            val uncertainService =
                fakeService(
                    onSubscription = { accountId ->
                        uncertainReads++
                        resettableCodexSubscription(accountId, "original@example.test")
                    },
                    onReset = { _, _ ->
                        when (++writeAttempts) {
                            1 -> throw httpError(503)
                            2 -> throw httpError(403)
                            else ->
                                SubscriptionResetResult(SubscriptionResetOutcome.ALREADYREDEEMED)
                        }
                    },
                )
            withModel(uncertainService) { model ->
                runStep { model.activate(uncertain) }
                val account = requireNotNull(model.state.value[uncertain]?.account)
                runStep { model.reset(uncertain, account) }
                assertEquals(Phase.RetryApply, model.state.value[uncertain]?.phase)
                assertEquals(
                    "original@example.test",
                    model.state.value[uncertain]?.account?.accountEmail,
                )

                runStep { model.refreshVisible() }
                assertEquals(Phase.RetryApply, model.state.value[uncertain]?.phase)
                assertEquals(1, uncertainReads)

                runStep { model.retryReset(uncertain) }
                assertEquals(Phase.RetryApply, model.state.value[uncertain]?.phase)
                assertEquals(
                    "original@example.test",
                    model.state.value[uncertain]?.account?.accountEmail,
                )

                runStep { model.retryReset(uncertain) }
                assertEquals(Phase.ResetDone, model.state.value[uncertain]?.phase)
                assertEquals(
                    SubscriptionResetOutcome.ALREADYREDEEMED,
                    model.state.value[uncertain]?.outcome,
                )
            }
        }

    @Test
    fun queuedRefreshKeepsTheAccountVisibleWithoutFlashingReadFailed() = runTest {
        val suppressReq = CodexResetRequest("suppress", "suppress-op")
        var suppressReads = 0
        val finalAttemptGate = SuspendGate()
        val recoveryGate = SuspendGate()
        val suppressService =
            fakeService(
                onSubscription = { accountId ->
                    when (++suppressReads) {
                        1 -> resettableCodexSubscription(accountId, "keep@example.test")
                        2,
                        3 -> throw httpError(503)
                        4 -> {
                            finalAttemptGate.hold()
                            throw httpError(503)
                        }
                        5 -> {
                            recoveryGate.hold()
                            resettableCodexSubscription(accountId, "recovered@example.test")
                        }
                        else -> error("Unexpected read #$suppressReads")
                    }
                },
            )
        withModel(suppressService) { model ->
            val observedPhases = mutableListOf<Phase>()
            val collector =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    model.observe(suppressReq).collect { observedPhases += it.phase }
                }
            try {
                runStep { model.activate(suppressReq) }
                observedPhases.clear()

                completeOnExit(finalAttemptGate.release, recoveryGate.release) {
                    runStep { model.refreshVisible() }
                    advanceAndRun(3_000L)
                    advanceAndRun(3_000L)
                    assertTrue(finalAttemptGate.started.isCompleted)
                    assertEquals(4, suppressReads)

                    runStep { model.refreshVisible() }
                    runStep { finalAttemptGate.release.complete(Unit) }
                    assertTrue(recoveryGate.started.isCompleted)
                    assertEquals(5, suppressReads)
                    assertEquals(Phase.Reading, model.state.value[suppressReq]?.phase)
                    assertEquals(
                        "keep@example.test",
                        model.state.value[suppressReq]?.account?.accountEmail,
                    )
                    assertTrue(observedPhases.none { it == Phase.ReadFailed })

                    runStep { recoveryGate.release.complete(Unit) }
                }
                assertEquals(Phase.Ready, model.state.value[suppressReq]?.phase)
                assertEquals(
                    "recovered@example.test",
                    model.state.value[suppressReq]?.account?.accountEmail,
                )
                assertTrue(observedPhases.none { it == Phase.ReadFailed })
            } finally {
                collector.cancel()
            }
        }
    }

    @Test
    fun duplicateVisibilityPreservesRetryWaitFinalUnmountCancelsAndRequestsStayIndependent() =
        runTest {
            // Duplicate mounts preserve Retry-After across one unmount; final unmount cancels
            // active retry work.
            val dupReq = CodexResetRequest("dup-account", "dup-op")
            val dupTimes = mutableListOf<Long>()
            val dupRetryGate = SuspendGate()
            var cancelled = false
            val dupService =
                fakeService(
                    onSubscription = { accountId ->
                        dupTimes += testScheduler.currentTime
                        if (dupTimes.size == 1) {
                            throw httpError(429, retryAfter = 7)
                        } else {
                            try {
                                dupRetryGate.hold()
                                resettableCodexSubscription(accountId, "late@example.test")
                            } catch (error: CancellationException) {
                                cancelled = true
                                throw error
                            }
                        }
                    },
                )
            withModel(dupService) { model ->
                val start = testScheduler.currentTime
                completeOnExit(dupRetryGate.release) {
                    runStep {
                        model.activate(dupReq)
                        model.activate(dupReq)
                    }
                    assertEquals(listOf(start), dupTimes)

                    runStep { model.deactivate(dupReq) }
                    advanceAndRun(6_999L)
                    assertEquals(listOf(start), dupTimes)
                    advanceAndRun(1L)
                    assertTrue(dupRetryGate.started.isCompleted)
                    assertEquals(listOf(start, start + 7_000L), dupTimes)
                    assertEquals(Phase.Reading, model.state.value[dupReq]?.phase)

                    runStep { model.deactivate(dupReq) }
                    assertTrue(cancelled)
                    assertNull(model.state.value[dupReq])
                }
                advanceAndRun(30_000L)
                assertEquals(listOf(start, start + 7_000L), dupTimes)
            }

            // Final unmount during retry backoff cancels the scheduled retry and restores Ready
            // when a confirmed account exists.
            val backoffReq = CodexResetRequest("backoff-account", "backoff-op")
            val backoffTimes = mutableListOf<Long>()
            val backoffService =
                fakeService(
                    onSubscription = { accountId ->
                        backoffTimes += testScheduler.currentTime
                        if (backoffTimes.size == 1) {
                            resettableCodexSubscription(accountId, "keep@example.test")
                        } else {
                            throw ApiFailure.Network(IOException("offline"))
                        }
                    },
                )
            withModel(backoffService) { model ->
                val start = testScheduler.currentTime
                runStep { model.activate(backoffReq) }
                runStep { model.refreshVisible() }
                assertEquals(listOf(start, start), backoffTimes)
                assertEquals(Phase.Reading, model.state.value[backoffReq]?.phase)

                advanceAndRun(1_000L)
                runStep { model.deactivate(backoffReq) }
                assertEquals(Phase.Ready, model.state.value[backoffReq]?.phase)
                assertEquals(
                    "keep@example.test",
                    model.state.value[backoffReq]?.account?.accountEmail,
                )

                advanceAndRun(30_000L)
                assertEquals(listOf(start, start), backoffTimes)
                assertEquals(Phase.Ready, model.state.value[backoffReq]?.phase)
            }

            // Unrelated ResetRequests coalesce, retry, and cancel independently.
            val firstReq = CodexResetRequest("first-account", "first-op")
            val secondReq = CodexResetRequest("second-account", "second-op")
            val timesByAccount = mutableMapOf<String, MutableList<Long>>()
            val independentService =
                fakeService(
                    onSubscription = { accountId ->
                        val times = timesByAccount.getOrPut(accountId) { mutableListOf() }
                        times += testScheduler.currentTime
                        if (accountId == firstReq.accountId) {
                            if (times.size == 1) throw httpError(429, retryAfter = 9)
                            resettableCodexSubscription(accountId, "first@example.test")
                        } else {
                            resettableCodexSubscription(
                                accountId,
                                "second-${times.size}@example.test",
                            )
                        }
                    },
                )
            withModel(independentService) { model ->
                val start = testScheduler.currentTime
                runStep { model.activate(firstReq) }
                assertEquals(listOf(start), timesByAccount[firstReq.accountId])

                runStep { model.activate(secondReq) }
                assertEquals(Phase.Ready, model.state.value[secondReq]?.phase)
                assertEquals(
                    "second-1@example.test",
                    model.state.value[secondReq]?.account?.accountEmail,
                )

                runStep { model.deactivate(secondReq) }
                advanceAndRun(9_000L)
                assertEquals(listOf(start, start + 9_000L), timesByAccount[firstReq.accountId])
                assertEquals(Phase.Ready, model.state.value[firstReq]?.phase)
                assertEquals(
                    "first@example.test",
                    model.state.value[firstReq]?.account?.accountEmail,
                )
                assertEquals(listOf(start), timesByAccount[secondReq.accountId])
            }
        }

    @Test
    fun retrySessionFailureClearsTheAccountBeforeNotifyingTheOwner() = runTest {
        val sessionErrors =
            listOf(
                httpError(401),
                ApiFailure.Unauthenticated(),
                ApiFailure.UpdateRequired(RequiredUpdate("0.4.0")),
            )
        for ((index, failure) in sessionErrors.withIndex()) {
            for (retireOnFailure in listOf(false, true)) {
                val req =
                    CodexResetRequest(
                        "retry-session-$index-$retireOnFailure",
                        "retry-session-op-$index-$retireOnFailure",
                    )
                var reads = 0
                val gate = SuspendGate()
                val reported = mutableListOf<ApiFailure>()
                var entryDuringCallback: CodexResetModel.Entry? = null
                lateinit var currentModel: CodexResetModel
                val service =
                    fakeService(
                        onSubscription = { accountId ->
                            when (++reads) {
                                1 -> resettableCodexSubscription(accountId, "active@example.test")
                                2 -> throw ApiFailure.Network(IOException("offline"))
                                3 -> {
                                    gate.hold()
                                    throw failure
                                }
                                else -> error("Unexpected read #$reads")
                            }
                        },
                    )
                withModel(
                    service = service,
                    onFailure = { error ->
                        reported += error
                        entryDuringCallback = currentModel.state.value[req]
                    },
                    retireOnFailure = retireOnFailure,
                ) { model ->
                    currentModel = model
                    runStep { model.activate(req) }
                    runStep { model.refreshVisible() }
                    completeOnExit(gate.release) {
                        advanceAndRun(3_000L)
                        assertTrue(gate.started.isCompleted)
                        runStep { model.refreshVisible() }
                        runStep { gate.release.complete(Unit) }
                    }
                    advanceUntilIdle()
                    val during = requireNotNull(entryDuringCallback)
                    assertEquals(Phase.Unavailable, during.phase)
                    assertNull(during.account)
                    val settled = requireNotNull(model.state.value[req])
                    assertEquals(Phase.Unavailable, settled.phase)
                    assertNull(settled.account)
                    assertFalse(settled.removed)
                    assertEquals(3, reads)
                    assertEquals(listOf(failure), reported)
                }
            }
        }
    }

    @Test
    fun queuedRefreshPreservesTheCompletedResetOutcome() = runTest {
        val doneReq = CodexResetRequest("done-coalesce", "done-coalesce-op")
        val doneTimes = mutableListOf<Long>()
        val doneService =
            fakeService(
                onSubscription = { accountId ->
                    doneTimes += testScheduler.currentTime
                    when (doneTimes.size) {
                        1 -> resettableCodexSubscription(accountId, "before@example.test")
                        2 -> throw ApiFailure.Network(IOException("offline"))
                        3 -> resettableCodexSubscription(accountId, "after-reset@example.test")
                        else -> error("Unexpected read #${doneTimes.size}")
                    }
                },
                onReset = { _, _ -> SubscriptionResetResult(SubscriptionResetOutcome.RESET) },
            )
        withModel(doneService) { model ->
            val start = testScheduler.currentTime
            runStep { model.activate(doneReq) }
            val initial = requireNotNull(model.state.value[doneReq]?.account)
            runStep { model.reset(doneReq, initial) }
            assertEquals(Phase.ResetDone, model.state.value[doneReq]?.phase)
            assertEquals(SubscriptionResetOutcome.RESET, model.state.value[doneReq]?.outcome)
            assertEquals(listOf(start, start), doneTimes)

            advanceAndRun(1_000L)
            runStep {
                model.refreshVisible()
                model.refreshVisible()
                model.refreshVisible()
            }
            assertEquals(listOf(start, start), doneTimes)

            advanceAndRun(2_000L)
            advanceAndRun(10_000L)
            assertEquals(listOf(start, start, start + 3_000L), doneTimes)
            val settled = requireNotNull(model.state.value[doneReq])
            assertEquals(Phase.ResetDone, settled.phase)
            assertEquals(SubscriptionResetOutcome.RESET, settled.outcome)
            assertEquals("after-reset@example.test", settled.account?.accountEmail)
        }
    }

    @Test
    fun resyncDuringHeldWriteDefersUntilSettleAndPreservesWriteOutcomes() = runTest {
        // 1. Held write succeeding: zero reads while held, duplicate reset ignored, exactly one
        // immediate post-reset refresh after settle.
        val okReq = CodexResetRequest("held-ok", "held-ok-op")
        var okReads = 0
        var okResets = 0
        val okWriteGate = SuspendGate()
        val okPostReadGate = SuspendGate()
        val okService =
            fakeService(
                onSubscription = { accountId ->
                    when (++okReads) {
                        1 -> resettableCodexSubscription(accountId, "before@example.test")
                        2 -> {
                            okPostReadGate.hold()
                            resettableCodexSubscription(accountId, "after@example.test")
                        }
                        else -> error("Unexpected read #$okReads")
                    }
                },
                onReset = { _, _ ->
                    okResets++
                    okWriteGate.hold()
                    SubscriptionResetResult(SubscriptionResetOutcome.RESET)
                },
            )
        withModel(okService) { model ->
            runStep { model.activate(okReq) }
            val account = requireNotNull(model.state.value[okReq]?.account)
            completeOnExit(okWriteGate.release, okPostReadGate.release) {
                runStep { model.reset(okReq, account) }
                assertTrue(okWriteGate.started.isCompleted)
                assertEquals(Phase.Applying, model.state.value[okReq]?.phase)
                assertEquals(1, okReads)
                assertEquals(1, okResets)

                runStep {
                    model.refreshVisible()
                    model.refreshVisible()
                    model.refreshVisible()
                    model.reset(okReq, account)
                }
                assertEquals(Phase.Applying, model.state.value[okReq]?.phase)
                assertEquals(1, okReads)
                assertEquals(1, okResets)

                runStep { okWriteGate.release.complete(Unit) }
                assertTrue(okPostReadGate.started.isCompleted)
                assertEquals(Phase.ResetDone, model.state.value[okReq]?.phase)
                assertEquals(SubscriptionResetOutcome.RESET, model.state.value[okReq]?.outcome)
                assertEquals(2, okReads)
                assertEquals(1, okResets)

                runStep { okPostReadGate.release.complete(Unit) }
            }
            advanceUntilIdle()
            assertEquals(2, okReads)
            assertEquals(1, okResets)
            assertEquals(Phase.ResetDone, model.state.value[okReq]?.phase)
            assertEquals(SubscriptionResetOutcome.RESET, model.state.value[okReq]?.outcome)
            assertEquals("after@example.test", model.state.value[okReq]?.account?.accountEmail)
        }

        // 2. Held write rejected (403) with a queued resync: zero reads while held, then one
        // authoritative refresh after settle.
        val rejectedReq = CodexResetRequest("held-reject", "held-reject-op")
        var rejectedReads = 0
        var rejectedResets = 0
        val rejectedWriteGate = SuspendGate()
        val reconcileGate = SuspendGate()
        val rejectedService =
            fakeService(
                onSubscription = { accountId ->
                    when (++rejectedReads) {
                        1 -> resettableCodexSubscription(accountId, "readable@example.test")
                        2 -> {
                            reconcileGate.hold()
                            throw httpError(403)
                        }
                        else -> error("Unexpected read #$rejectedReads")
                    }
                },
                onReset = { _, _ ->
                    rejectedResets++
                    rejectedWriteGate.hold()
                    throw httpError(403)
                },
            )
        withModel(rejectedService) { model ->
            runStep { model.activate(rejectedReq) }
            val account = requireNotNull(model.state.value[rejectedReq]?.account)
            completeOnExit(rejectedWriteGate.release, reconcileGate.release) {
                runStep { model.reset(rejectedReq, account) }
                assertTrue(rejectedWriteGate.started.isCompleted)
                runStep {
                    model.refreshVisible()
                    model.refreshVisible()
                }
                assertEquals(Phase.Applying, model.state.value[rejectedReq]?.phase)
                assertEquals(1, rejectedReads)
                assertEquals(1, rejectedResets)

                runStep { rejectedWriteGate.release.complete(Unit) }
                assertTrue(reconcileGate.started.isCompleted)
                assertEquals(Phase.Reading, model.state.value[rejectedReq]?.phase)
                assertEquals(2, rejectedReads)
                assertEquals(1, rejectedResets)

                runStep { reconcileGate.release.complete(Unit) }
            }
            advanceUntilIdle()
            assertEquals(Phase.Unavailable, model.state.value[rejectedReq]?.phase)
            assertNull(model.state.value[rejectedReq]?.account)
            assertEquals(2, rejectedReads)
            assertEquals(1, rejectedResets)
        }

        // 3. Held write uncertain (503) with a queued resync: stays RetryApply, never reads or
        // submits a reset, and retryReset checks the original idempotency key.
        val uncertainReq = CodexResetRequest("held-uncertain", "uncertain-key")
        var uncertainReads = 0
        val attempts = mutableListOf<CodexResetRequest>()
        val uncertainWriteGate = SuspendGate()
        val uncertainService =
            fakeService(
                onSubscription = { accountId ->
                    uncertainReads++
                    resettableCodexSubscription(accountId, "original@example.test")
                },
                onReset = { accountId, key ->
                    attempts += CodexResetRequest(accountId, key)
                    if (attempts.size == 1) {
                        uncertainWriteGate.hold()
                        throw httpError(503)
                    } else {
                        SubscriptionResetResult(SubscriptionResetOutcome.ALREADYREDEEMED)
                    }
                },
            )
        withModel(uncertainService) { model ->
            runStep { model.activate(uncertainReq) }
            val account = requireNotNull(model.state.value[uncertainReq]?.account)
            completeOnExit(uncertainWriteGate.release) {
                runStep { model.reset(uncertainReq, account) }
                assertTrue(uncertainWriteGate.started.isCompleted)
                runStep {
                    model.refreshVisible()
                    model.refreshVisible()
                }
                assertEquals(Phase.Applying, model.state.value[uncertainReq]?.phase)
                assertEquals(1, uncertainReads)
                assertEquals(listOf(uncertainReq), attempts)

                runStep { uncertainWriteGate.release.complete(Unit) }
            }
            advanceUntilIdle()
            assertEquals(Phase.RetryApply, model.state.value[uncertainReq]?.phase)
            assertEquals(
                "original@example.test",
                model.state.value[uncertainReq]?.account?.accountEmail,
            )
            assertEquals(1, uncertainReads)
            assertEquals(listOf(uncertainReq), attempts)

            runStep { model.retryReset(uncertainReq) }
            assertEquals(Phase.ResetDone, model.state.value[uncertainReq]?.phase)
            assertEquals(
                SubscriptionResetOutcome.ALREADYREDEEMED,
                model.state.value[uncertainReq]?.outcome,
            )
            assertEquals(listOf(uncertainReq, uncertainReq), attempts)
            assertEquals(2, uncertainReads)
        }

        // 4. Held write deactivated offscreen still completes without offscreen reads and
        // refreshes on next activate.
        val offscreenReq = CodexResetRequest("held-offscreen", "held-offscreen-op")
        var offscreenReads = 0
        val offscreenWriteGate = SuspendGate()
        val offscreenService =
            fakeService(
                onSubscription = { accountId ->
                    when (++offscreenReads) {
                        1 -> resettableCodexSubscription(accountId, "initial@example.test")
                        2 -> resettableCodexSubscription(accountId, "reentered@example.test")
                        else -> error("Unexpected read #$offscreenReads")
                    }
                },
                onReset = { _, _ ->
                    offscreenWriteGate.hold()
                    SubscriptionResetResult(SubscriptionResetOutcome.RESET)
                },
            )
        withModel(offscreenService) { model ->
            runStep { model.activate(offscreenReq) }
            val account = requireNotNull(model.state.value[offscreenReq]?.account)
            completeOnExit(offscreenWriteGate.release) {
                runStep { model.reset(offscreenReq, account) }
                assertTrue(offscreenWriteGate.started.isCompleted)
                runStep {
                    model.refreshVisible()
                    model.deactivate(offscreenReq)
                }
                assertEquals(Phase.Applying, model.state.value[offscreenReq]?.phase)
                assertEquals(1, offscreenReads)

                runStep { offscreenWriteGate.release.complete(Unit) }
            }
            advanceUntilIdle()
            assertEquals(Phase.ResetDone, model.state.value[offscreenReq]?.phase)
            assertEquals(SubscriptionResetOutcome.RESET, model.state.value[offscreenReq]?.outcome)
            assertEquals(1, offscreenReads)

            runStep { model.activate(offscreenReq) }
            assertEquals(2, offscreenReads)
            assertEquals(
                "reentered@example.test",
                model.state.value[offscreenReq]?.account?.accountEmail,
            )
        }
    }

    @Test
    fun resetIgnoresTapWhileScheduledRefreshHasNotDispatched() = runTest {
        val request = CodexResetRequest("pre-dispatch", "pre-dispatch-op")
        var reads = 0
        var resets = 0
        val service =
            fakeService(
                onSubscription = { accountId ->
                    when (++reads) {
                        1 -> resettableCodexSubscription(accountId, "initial@example.test")
                        2 -> resettableCodexSubscription(accountId, "refreshed@example.test")
                        else -> error("Unexpected read #$reads")
                    }
                },
                onReset = { _, _ ->
                    resets++
                    SubscriptionResetResult(SubscriptionResetOutcome.RESET)
                },
            )
        withModel(service) { model ->
            runStep { model.activate(request) }
            val initial = requireNotNull(model.state.value[request]?.account)
            assertEquals(1, reads)

            model.refreshVisible()
            model.reset(request, initial)
            runCurrent()

            assertEquals(0, resets)
            assertEquals(2, reads)
            assertEquals(Phase.Ready, model.state.value[request]?.phase)
            assertEquals(
                "refreshed@example.test",
                model.state.value[request]?.account?.accountEmail,
            )
        }
    }

    @Test
    fun confirmationRequiresTheReviewedAccountAndSettlesOnlyItsOwnRequest() = runTest {
        val request = CodexResetRequest("account", "first")
        val other = request.copy(idempotencyKey = "second")
        val reviewed = resettableCodexSubscription(request.accountId, "before@example.test")
        val updated = reviewed.copy(accountEmail = "after@example.test")
        var account = reviewed
        val writes = mutableListOf<CodexResetRequest>()
        val service =
            fakeService(
                onSubscription = { account },
                onReset = { id, key ->
                    writes += CodexResetRequest(id, key)
                    SubscriptionResetResult(SubscriptionResetOutcome.RESET)
                },
            )
        withModel(service) { model ->
            runStep {
                model.activate(request)
                model.activate(other)
            }
            assertTrue(model.currentEntry(request).canConfirm(reviewed))
            account = updated
            runStep { model.refreshVisible() }

            val differentId = updated.copy(id = "another-account")
            val entry = model.currentEntry(request)
            assertFalse(entry.canConfirm(reviewed))
            assertFalse(entry.canConfirm(differentId))
            runStep {
                model.reset(request, reviewed)
                model.reset(request, differentId)
            }
            assertTrue(writes.isEmpty())

            runStep { model.reset(request, updated) }
            assertEquals(listOf(request), writes)
            assertEquals(SubscriptionResetOutcome.RESET, model.currentEntry(request).outcome)
            assertEquals(Phase.Ready, model.currentEntry(other).phase)
        }
    }

    @Test
    fun keepsUncertainResetAndCancelsOffscreenReadImmediately() = runTest {
        val loading = CodexResetRequest("visible-account", "visible-op")
        val readStarted = CompletableDeferred<Unit>()
        val holdRead = CompletableDeferred<ModelAccountSubscription>()
        var cancelled = false
        val blockingService =
            fakeService({
                readStarted.complete(Unit)
                try {
                    holdRead.await()
                } finally {
                    cancelled = true
                }
            })
        withModel(blockingService) { model ->
            runStep { model.activate(loading) }
            readStarted.await()
            assertEquals(Phase.Reading, model.state.value[loading]?.phase)
            runStep { model.deactivate(loading) }
            assertEquals(true, cancelled)
            assertEquals(null, model.state.value[loading])
        }

        val uncertain = CodexResetRequest("subscription", "operation")
        val service =
            fakeService(
                onSubscription = { resettableCodexSubscription(it) },
                onReset = { _, _ -> throw httpError(503) },
            )
        withModel(service) { model ->
            runStep { model.activate(uncertain) }
            val account = requireNotNull(model.state.value[uncertain]?.account)
            runStep { model.reset(uncertain, account) }
            assertEquals(Phase.RetryApply, model.state.value[uncertain]?.phase)
            model.deactivate(uncertain)
            assertEquals(Phase.RetryApply, model.state.value[uncertain]?.phase)
        }
    }

    @Test
    fun cancelledReadFailureDoesNotClobberReactivatedRead() = runTest {
        val request = CodexResetRequest("cancel-account", "cancel-op")
        var calls = 0
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondGate = SuspendGate()
        val service =
            fakeService({ accountId ->
                if (++calls == 1) {
                    firstStarted.complete(Unit)
                    withContext(NonCancellable) {
                        releaseFirst.await()
                        throw httpError(400)
                    }
                } else {
                    secondGate.hold()
                    resettableCodexSubscription(accountId, "fresh@example.com")
                }
            })
        withModel(service) { model ->
            completeOnExit(releaseFirst, secondGate.release) {
                runStep { model.activate(request) }
                firstStarted.await()

                runStep { model.deactivate(request) }
                assertEquals(null, model.state.value[request])

                runStep { model.activate(request) }
                secondGate.started.await()
                assertEquals(Phase.Reading, model.state.value[request]?.phase)

                runStep { releaseFirst.complete(Unit) }
                assertEquals(Phase.Reading, model.state.value[request]?.phase)

                runStep { secondGate.release.complete(Unit) }
                assertEquals(Phase.Ready, model.state.value[request]?.phase)
                assertEquals("fresh@example.com", model.state.value[request]?.account?.accountEmail)
            }
        }
    }

    private fun fakeService(
        onSubscription: suspend (String) -> ModelAccountSubscription,
        onReset: suspend (String, String) -> SubscriptionResetResult = { _, _ -> error("unused") },
    ): CodexResetService =
        object : CodexResetService {
            override suspend fun subscription(accountId: String) = onSubscription(accountId)

            override suspend fun resetSubscription(accountId: String, idempotencyKey: String) =
                onReset(accountId, idempotencyKey)
        }

    private suspend fun TestScope.withModel(
        service: CodexResetService,
        onFailure: (ApiFailure) -> Unit = { throw it },
        retireOnFailure: Boolean = false,
        block: suspend (CodexResetModel) -> Unit,
    ) {
        val job = Job(coroutineContext.job)
        val model =
            CodexResetModel(
                service = service,
                onFailure = { failure ->
                    onFailure(failure)
                    if (retireOnFailure) job.cancel()
                },
                scope = CoroutineScope(coroutineContext + job),
            )
        try {
            block(model)
        } finally {
            job.cancelAndJoin()
        }
    }
}
