package ai.okou.android.auth

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.expectFailure
import ai.okou.android.api.httpError
import androidx.lifecycle.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceFeatureSwitchesUnitTest {
    @Test
    fun concurrentReadsCoalesceIntoOneRequestAndNextReadRefreshesLive() {
        val reads = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        withSwitchStore({
            when (reads.incrementAndGet()) {
                1 -> {
                    gate.await()
                    setOf("_debug")
                }
                else -> setOf("futureFeature")
            }
        }) { switches ->
            val first = async { switches.read() }
            val second = async { switches.read() }
            expectCurrent { assertEquals(1, reads.get()) }
            switches.applyEffective(mapOf("chatForms" to true))
            gate.complete(Unit)

            val merged = setOf("_debug", "chatForms")
            assertEquals(merged, first.await())
            assertEquals(merged, second.await())
            assertEquals(merged, switches.snapshot.value.full)
            assertEquals(true, switches.snapshot.value["chatForms"])
            switches.markDisabled("_debug")
            assertEquals(false, switches.snapshot.value["_debug"])

            assertEquals(setOf("futureFeature"), switches.read())
            assertEquals(2, reads.get())
            assertEquals(setOf("futureFeature"), switches.snapshot.value.full)
        }
    }

    @Test
    fun joinedDenialRetainsOnlyChangesConfirmedDuringTheRead() {
        val gate = SuspendGate()
        var reads = 0
        withSwitchStore({
            if (++reads == 1) {
                gate.hold()
                throw httpError(403)
            }
            setOf("chatForms")
        }) { switches ->
            switches.applyEffective(mapOf("_debug" to true, "futureFeature" to false))
            val callers = List(2) { async { expectFailure<ApiFailure.Http> { switches.read() } } }
            gate.started.await()
            switches.applyEffective(mapOf("chatForms" to true))
            switches.markDisabled("usageSubscriptionTokens")
            gate.release.complete(Unit)

            assertEquals(listOf(403, 403), callers.awaitAll().map { it.status })
            assertEquals(1, reads)
            val snapshot = switches.snapshot.value
            assertNull(snapshot["_debug"])
            assertNull(snapshot["futureFeature"])
            assertEquals(true, snapshot["chatForms"])
            assertEquals(false, snapshot["usageSubscriptionTokens"])

            assertEquals(setOf("chatForms"), switches.read())
            assertEquals(false, switches.snapshot.value["_debug"])
        }
    }

    @Test
    fun lateDenialCannotRevokeAReplacementRead() {
        val gate = SuspendGate()
        var reads = 0
        withSwitchStore({
            if (++reads == 1) {
                withContext(NonCancellable) {
                    gate.hold()
                    throw httpError(403)
                }
            }
            setOf("_debug")
        }) { switches ->
            completeOnExit(gate.release) {
                val first = launch { switches.read() }
                gate.started.await()
                first.cancelAndJoin()
                switches.read()
                runStep { gate.release.complete(Unit) }
                assertEquals(setOf("_debug"), switches.snapshot.value.full)
            }
        }
    }

    @Test
    fun cancellingOneWaiterKeepsReadAliveAndCancellingLastWaiterCancelsRead() {
        val firstBarrier = SuspendGate()
        val secondStarted = CompletableDeferred<Unit>()
        val secondCancelled = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        withSwitchStore({
            when (calls.incrementAndGet()) {
                1 -> {
                    firstBarrier.hold()
                    setOf("_debug")
                }
                else -> {
                    secondStarted.complete(Unit)
                    try {
                        CompletableDeferred<Unit>().await()
                    } catch (cancelled: CancellationException) {
                        secondCancelled.complete(Unit)
                        throw cancelled
                    }
                    emptySet()
                }
            }
        }) { switches ->
            val first = async { switches.read() }
            val second = async { switches.read() }
            firstBarrier.started.await()
            runStep { first.cancel() }
            assertFalse(firstBarrier.release.isCompleted)
            firstBarrier.release.signalAndAwait { assertEquals(setOf("_debug"), second.await()) }

            val sole = launch { switches.read() }
            secondStarted.await()
            sole.cancel()
            secondCancelled.await()
        }
    }

    @Test
    fun applyEffectiveAndMarkDisabledBeatOlderInFlightReadAndPreserveUnmentionedKeys() {
        val requestGate = SuspendGate()
        val thirdGate = SuspendGate()
        val calls = AtomicInteger()
        withSwitchStore({
            when (calls.incrementAndGet()) {
                1 -> {
                    requestGate.hold()
                    setOf("chatForms", "usageSubscriptionTokens", "futureFeature")
                }
                2 -> setOf("chatForms")
                else -> {
                    thirdGate.hold()
                    setOf("chatForms")
                }
            }
        }) { switches ->
            switches.applyEffective(mapOf("_debug" to true))
            assertEquals(true, switches.snapshot.value["_debug"])
            assertNull(switches.snapshot.value["chatForms"])

            val stale = async { switches.read() }
            requestGate.started.await()
            switches.applyEffective(mapOf("chatForms" to false))
            switches.markDisabled("usageSubscriptionTokens")
            requestGate.release.complete(Unit)

            val resolved = stale.await()
            assertFalse("chatForms" in resolved)
            assertFalse("usageSubscriptionTokens" in resolved)
            assertTrue("futureFeature" in resolved)
            assertEquals(false, switches.snapshot.value["chatForms"])
            assertEquals(false, switches.snapshot.value["usageSubscriptionTokens"])
            assertEquals(true, switches.snapshot.value["futureFeature"])

            assertEquals(setOf("chatForms"), switches.read())
            assertEquals(true, switches.snapshot.value["chatForms"])
            assertEquals(false, switches.snapshot.value["futureFeature"])
            assertEquals(false, switches.snapshot.value["_debug"])

            // Prior local mutations before a later read must not resurrect stale values when
            // another switch changes while that later read is in flight.
            switches.applyEffective(mapOf("_debug" to true))
            assertEquals(true, switches.snapshot.value["_debug"])
            val later = async { switches.read() }
            thirdGate.started.await()
            switches.markDisabled("chatForms")
            thirdGate.release.signalAndAwait { assertEquals(emptySet<String>(), later.await()) }
            assertEquals(false, switches.snapshot.value["_debug"])
            assertEquals(false, switches.snapshot.value["chatForms"])
        }
    }

    @Test
    fun supersededCancelledReadCannotOverwriteSnapshotOrStealNewerPendingMutations() {
        val firstGate = SuspendGate()
        val secondGate = SuspendGate()
        val calls = AtomicInteger()
        withSwitchStore({
            when (calls.incrementAndGet()) {
                1 ->
                    withContext(NonCancellable) {
                        firstGate.hold()
                        setOf("_debug", "chatForms")
                    }
                else -> {
                    secondGate.hold()
                    setOf("chatForms", "futureFeature")
                }
            }
        }) { switches ->
            completeOnExit(firstGate.release, secondGate.release) {
                val cancelledCaller = launch { switches.read() }
                firstGate.started.await()
                runStep { cancelledCaller.cancel() }

                val replacement = async { switches.read() }
                secondGate.started.await()
                switches.markDisabled("chatForms")
                runStep { firstGate.release.complete(Unit) }

                assertNull(switches.snapshot.value.full)
                assertEquals(false, switches.snapshot.value["chatForms"])

                secondGate.release.complete(Unit)
                assertEquals(setOf("futureFeature"), replacement.await())
                assertEquals(setOf("futureFeature"), switches.snapshot.value.full)
            }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun withSwitchStore(
    readEnabled: suspend () -> Set<String>,
    block: suspend TestScope.(WorkspaceFeatureSwitches) -> Unit,
) = runTest {
    withTestMain(StandardTestDispatcher(testScheduler)) {
        val store = ViewModelStore()
        try {
            val switches = WorkspaceFeatureSwitches(readEnabled = readEnabled)
            store.put("switches", switches)
            block(switches)
        } finally {
            withContext(NonCancellable) { store.clearAndJoin() }
        }
    }
}
