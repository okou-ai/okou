package ai.okou.android.settings

import ai.okou.android.SuspendGate
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.httpError
import ai.okou.android.completeOnExit
import ai.okou.android.settings.CodexResetModel.Phase
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
    fun restoringCreditsOrIdentityRequiresFreshConfirmationEvenWithoutAnObserver() = runTest {
        val request = CodexResetRequest("account", "reset")
        val original = resettableCodexSubscription(request.accountId)
        val changes =
            listOf(
                original.copy(subscriptionResetCredits = 0),
                original.copy(accountEmail = "changed@example.test"),
            )
        for (changed in changes) {
            var account = original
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
                runStep { model.activate(request) }
                val stale = model.review(request)

                account = changed
                runStep { model.refreshVisible() }
                val intermediate = model.currentEntry(request)
                assertEquals(Phase.Ready, intermediate.phase)
                assertEquals(changed, intermediate.account)
                assertFalse(intermediate.canConfirm(stale))

                account = original
                runStep { model.refreshVisible() }
                assertEquals(original, model.currentEntry(request).account)
                val fresh = model.review(request)
                runStep { model.reset(request, stale) }
                assertTrue(writes.isEmpty())

                runStep {
                    model.reset(request, fresh)
                    model.reset(request, fresh)
                }
                assertEquals(listOf(request), writes)
            }
        }
    }

    @Test
    fun refreshAndTransientFailureSuspendReviewUntilEligibleCountUpdate() = runTest {
        val request = CodexResetRequest("account", "reset")
        var account = resettableCodexSubscription(request.accountId)
        var failing = false
        var writes = 0
        val service =
            fakeService(
                onSubscription = {
                    if (failing) throw httpError(503)
                    account
                },
                onReset = { _, _ ->
                    writes++
                    SubscriptionResetResult(SubscriptionResetOutcome.RESET)
                },
            )
        withModel(service) { model ->
            runStep { model.activate(request) }
            val review = model.review(request)
            failing = true
            runStep { model.refreshVisible() }
            assertEquals(Phase.Reading, model.currentEntry(request).phase)
            assertEquals(review, model.currentEntry(request).review)
            runStep { model.reset(request, review) }
            advanceUntilIdle()
            assertEquals(Phase.ReadFailed, model.currentEntry(request).phase)
            assertEquals(review, model.currentEntry(request).review)
            runStep { model.reset(request, review) }
            assertEquals(0, writes)

            failing = false
            account = account.copy(subscriptionResetCredits = 2)
            runStep { model.refreshVisible() }
            assertEquals(2L, model.currentEntry(request).account?.subscriptionResetCredits)
            runStep { model.reset(request, review) }
            assertEquals(1, writes)
        }
    }

    @Test
    fun twoKeysShareActivationRefreshAndEachRetryForOneAccount() = runTest {
        val first = CodexResetRequest("account", "first")
        val second = first.copy(idempotencyKey = "second")
        val account = resettableCodexSubscription(first.accountId)
        var reads = 0
        var failing = false
        val service =
            fakeService({
                reads++
                if (failing) throw httpError(503)
                account
            })
        withModel(service) { model ->
            runStep {
                model.activate(first)
                model.activate(second)
            }
            assertEquals(1, reads)
            reads = 0
            runStep { model.refreshVisible() }
            assertEquals(1, reads)
            for (request in listOf(first, second)) {
                assertEquals(account, model.currentEntry(request).account)
                assertEquals(account.visibleName, model.review(request).visibleName)
            }

            reads = 0
            failing = true
            model.refreshVisible()
            advanceUntilIdle()
            assertEquals(3, reads)
            for (request in listOf(first, second)) {
                assertEquals(Phase.ReadFailed, model.currentEntry(request).phase)
                assertEquals(account, model.currentEntry(request).account)
            }
        }
    }

    @Test
    fun staggeredRetryAfterWaitsShareOnlyTheCoincidentAttempt() = runTest {
        val first = CodexResetRequest("account", "first")
        val second = first.copy(idempotencyKey = "second")
        val times = mutableListOf<Long>()
        val service =
            fakeService({ id ->
                val now = testScheduler.currentTime
                times += now
                if (now < 27_000L) throw httpError(429, retryAfter = if (now == 10_000L) 8 else 9)
                resettableCodexSubscription(id)
            })
        withModel(service) { model ->
            model.activate(first)
            advanceTimeBy(10_000L)
            model.activate(second)
            advanceAndRun(8_000L)

            // At 18 s the first request exhausts its budget and the second has one retry left.
            assertEquals(Phase.ReadFailed, model.currentEntry(first).phase)
            assertEquals(Phase.Reading, model.currentEntry(second).phase)
            advanceUntilIdle()
            assertEquals(listOf(0L, 9_000L, 10_000L, 18_000L, 27_000L), times)
            assertEquals(Phase.Ready, model.currentEntry(second).phase)
        }
    }

    @Test
    fun sharedReadSurvivesOneDetachAndServesLaterDemandWithOneFollowUp() = runTest {
        val first = CodexResetRequest("account", "first")
        val second = first.copy(idempotencyKey = "second")
        val other = CodexResetRequest("other", "first")
        val gate = SuspendGate()
        var reads = 0
        val service =
            fakeService({ id ->
                if (id == other.accountId) return@fakeService resettableCodexSubscription(id)
                val version = ++reads
                if (version == 1) gate.hold()
                resettableCodexSubscription(id, "version$version@example.test")
            })
        withModel(service) { model ->
            completeOnExit(gate.release) {
                model.activate(first)
                model.activate(second)
                model.activate(other)
                gate.started.await()
                runCurrent()
                assertEquals(other.accountId, model.currentEntry(other).account?.id)
                assertEquals(Phase.Ready, model.currentEntry(other).phase)

                runStep {
                    model.deactivate(first)
                    model.refreshVisible()
                    model.refreshVisible()
                }
                assertEquals(1, reads)
                assertEquals(Phase.Reading, model.currentEntry(second).phase)
            }
            advanceUntilIdle()
            assertEquals(2, reads)
            assertNull(model.state.value[first])
            assertEquals(
                "version2@example.test",
                model.review(second).visibleName,
            )
        }
    }

    @Test
    fun resetReadsBackFreshCreditsWhileAnotherKeyHasAnOlderReadInFlight() = runTest {
        val reset = CodexResetRequest("account", "reset")
        val other = reset.copy(idempotencyKey = "other")
        val before = resettableCodexSubscription(reset.accountId)
        val after = before.copy(subscriptionResetCredits = 0)
        val gate = SuspendGate()
        val writes = mutableListOf<CodexResetRequest>()
        var reads = 0
        val service =
            fakeService(
                onSubscription = {
                    val snapshot = if (writes.isEmpty()) before else after
                    if (++reads == 2) gate.hold()
                    snapshot
                },
                onReset = { id, key ->
                    writes += CodexResetRequest(id, key)
                    SubscriptionResetResult(SubscriptionResetOutcome.RESET)
                },
            )
        withModel(service) { model ->
            runStep { model.activate(reset) }
            completeOnExit(gate.release) {
                model.activate(other)
                gate.started.await()
                runStep { model.reset(reset, model.review(reset)) }
                assertEquals(listOf(reset), writes)
                assertEquals(after, model.currentEntry(reset).account)
                assertEquals(Phase.Reading, model.currentEntry(other).phase)
            }
            advanceUntilIdle()
            assertEquals(3, reads)
            assertEquals(SubscriptionResetOutcome.RESET, model.currentEntry(reset).outcome)
            assertEquals(after, model.currentEntry(reset).account)
            assertNull(model.currentEntry(other).outcome)
        }
    }

    @Test
    fun sharedSessionFailureClearsBothCardsBeforeRetirementAndDropsLateResults() = runTest {
        val first = CodexResetRequest("account", "first")
        val second = first.copy(idempotencyKey = "second")
        val other = CodexResetRequest("other", "third")
        val late = SuspendGate()
        val failure = httpError(401)
        var denied = false
        val service =
            fakeService({ id ->
                if (id == other.accountId) withContext(NonCancellable) { late.hold() }
                else if (denied) throw failure
                resettableCodexSubscription(id)
            })
        val reported = mutableListOf<ApiFailure>()
        lateinit var current: CodexResetModel
        withModel(
            service,
            onFailure = {
                reported += it
                for (request in listOf(first, second)) {
                    assertEquals(Phase.Unavailable, current.currentEntry(request).phase)
                    assertNull(current.currentEntry(request).account)
                }
            },
            retireOnFailure = true,
        ) { model ->
            current = model
            completeOnExit(late.release) {
                model.activate(first)
                model.activate(second)
                model.activate(other)
                late.started.await()
                runCurrent()
                assertEquals(Phase.Ready, model.currentEntry(first).phase)
                assertEquals(Phase.Ready, model.currentEntry(second).phase)
                denied = true
                runStep { model.refreshVisible() }
                assertEquals(listOf(failure), reported)
            }
            advanceUntilIdle()
            assertNull(model.state.value[other])
        }
    }

    @Test fun pauseDuringFirstSubscriptionWaitKeepsBothRetries() = checkSubscriptionPause(1_000L)

    @Test
    fun pauseDuringSecondSubscriptionWaitKeepsOnlyTheLastRetry() = checkSubscriptionPause(10_000L)

    private fun checkSubscriptionPause(pauseAt: Long) = runTest {
        val request = CodexResetRequest("account", "operation")
        val times = mutableListOf<Long>()
        val service =
            fakeService(
                onSubscription = {
                    times += testScheduler.currentTime
                    throw httpError(429, retryAfter = 9)
                },
            )
        withModel(service) { model ->
            model.activate(request)
            advanceTimeBy(pauseAt)
            model.deactivate(request)
            advanceTimeBy(1_000L)
            model.activate(request)
            advanceUntilIdle()

            assertEquals(listOf(0L, 9_000L, 18_000L), times)
            assertEquals(Phase.ReadFailed, model.currentEntry(request).phase)
        }
    }

    @Test
    fun subscriptionWaitFollowsOnlyVisibleObserversOfTheSameRequest() = runTest {
        val request = CodexResetRequest("account", "operation")
        val other = request.copy(idempotencyKey = "other")
        val times = mutableListOf<Long>()
        val service =
            fakeService(
                onSubscription = { id ->
                    times += testScheduler.currentTime
                    if (times.size <= 2) throw httpError(429, retryAfter = 9)
                    resettableCodexSubscription(id)
                },
            )
        withModel(service) { model ->
            model.activate(request)
            model.activate(request)
            advanceTimeBy(1_000L)
            model.deactivate(request)
            advanceTimeBy(9_000L)
            model.deactivate(request)
            model.activate(other)
            advanceTimeBy(10_000L)

            assertEquals(listOf(0L, 9_000L, 10_000L), times)
            assertEquals(Phase.Ready, model.currentEntry(other).phase)
            assertNull(model.state.value[request])

            runStep { model.activate(request) }
            assertEquals(listOf(0L, 9_000L, 10_000L, 20_000L), times)
            assertEquals(Phase.Ready, model.currentEntry(request).phase)
        }
    }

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
    fun syncDuringLastSubscriptionAttemptSettlesUntilANewRefresh() = runTest {
        val request = CodexResetRequest("account", "reset")
        val times = mutableListOf<Long>()
        val last = SuspendGate()
        val service =
            fakeService(
                onSubscription = { accountId ->
                    times += testScheduler.currentTime
                    if (times.size == 3) last.hold()
                    if (times.size <= 3) throw httpError(429, retryAfter = 9)
                    resettableCodexSubscription(accountId, "recovered@example.test")
                },
            )
        withModel(service) { model ->
            completeOnExit(last.release) {
                model.activate(request)
                last.started.await()
                model.refreshVisible()
            }
            advanceUntilIdle()
            assertEquals(listOf(0L, 9_000L, 18_000L), times)
            assertEquals(Phase.ReadFailed, model.state.value[request]?.phase)

            runStep { model.refreshVisible() }
            assertEquals(Phase.Ready, model.state.value[request]?.phase)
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
                runStep { model.reset(completed, model.review(completed)) }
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
                runStep { model.reset(request, model.review(request)) }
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
                runStep { model.reset(request, model.review(request)) }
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
                val review = model.review(rejected)
                assertEquals(1, readCount)

                runStep { model.reset(rejected, review) }
                val after403Write = requireNotNull(model.state.value[rejected])
                assertEquals(Phase.ReadFailed, after403Write.phase)
                assertEquals("readable@example.test", after403Write.account?.accountEmail)
                assertEquals(1, readCount)

                runStep { model.refreshVisible() }
                assertEquals(Phase.Ready, model.state.value[rejected]?.phase)
                assertEquals(2, readCount)

                writeError = httpError(404)
                runStep { model.reset(rejected, review) }
                assertEquals(Phase.Ready, model.currentEntry(rejected).phase)
                runStep { model.reset(rejected, model.review(rejected)) }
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
                runStep { model.reset(uncertain, model.review(uncertain)) }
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
            val review = model.review(okReq)
            completeOnExit(okWriteGate.release, okPostReadGate.release) {
                runStep { model.reset(okReq, review) }
                assertTrue(okWriteGate.started.isCompleted)
                assertEquals(Phase.Applying, model.state.value[okReq]?.phase)
                assertEquals(1, okReads)
                assertEquals(1, okResets)

                runStep {
                    model.refreshVisible()
                    model.refreshVisible()
                    model.refreshVisible()
                    model.reset(okReq, review)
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
            completeOnExit(rejectedWriteGate.release, reconcileGate.release) {
                runStep { model.reset(rejectedReq, model.review(rejectedReq)) }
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
            completeOnExit(uncertainWriteGate.release) {
                runStep { model.reset(uncertainReq, model.review(uncertainReq)) }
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
            completeOnExit(offscreenWriteGate.release) {
                runStep { model.reset(offscreenReq, model.review(offscreenReq)) }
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
            runStep { model.reset(uncertain, model.review(uncertain)) }
            assertEquals(Phase.RetryApply, model.state.value[uncertain]?.phase)
            model.deactivate(uncertain)
            assertEquals(Phase.RetryApply, model.state.value[uncertain]?.phase)
        }
    }

    private fun CodexResetModel.review(request: CodexResetRequest) =
        requireNotNull(currentEntry(request).readyReview)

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
