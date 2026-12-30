package ai.okou.android.auth

import ai.okou.android.*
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
            switches.applyEffective(mapOf("desktopWebChat" to true))
            gate.complete(Unit)

            val merged = setOf("_debug", "desktopWebChat")
            assertEquals(merged, first.await())
            assertEquals(merged, second.await())
            assertEquals(merged, switches.snapshot.value.full)
            assertEquals(true, switches.snapshot.value["desktopWebChat"])
            switches.markDisabled("_debug")
            assertEquals(false, switches.snapshot.value["_debug"])

            assertEquals(setOf("futureFeature"), switches.read())
            assertEquals(2, reads.get())
            assertEquals(setOf("futureFeature"), switches.snapshot.value.full)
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
                    setOf("desktopWebChat", "usageSubscriptionTokens", "futureFeature")
                }
                2 -> setOf("desktopWebChat")
                else -> {
                    thirdGate.hold()
                    setOf("desktopWebChat")
                }
            }
        }) { switches ->
            switches.applyEffective(mapOf("_debug" to true))
            assertEquals(true, switches.snapshot.value["_debug"])
            assertNull(switches.snapshot.value["desktopWebChat"])

            val stale = async { switches.read() }
            requestGate.started.await()
            switches.applyEffective(mapOf("desktopWebChat" to false))
            switches.markDisabled("usageSubscriptionTokens")
            requestGate.release.complete(Unit)

            val resolved = stale.await()
            assertFalse("desktopWebChat" in resolved)
            assertFalse("usageSubscriptionTokens" in resolved)
            assertTrue("futureFeature" in resolved)
            assertEquals(false, switches.snapshot.value["desktopWebChat"])
            assertEquals(false, switches.snapshot.value["usageSubscriptionTokens"])
            assertEquals(true, switches.snapshot.value["futureFeature"])

            assertEquals(setOf("desktopWebChat"), switches.read())
            assertEquals(true, switches.snapshot.value["desktopWebChat"])
            assertEquals(false, switches.snapshot.value["futureFeature"])
            assertEquals(false, switches.snapshot.value["_debug"])

            // Prior local mutations before a later read must not resurrect stale values when
            // another switch changes while that later read is in flight.
            switches.applyEffective(mapOf("_debug" to true))
            assertEquals(true, switches.snapshot.value["_debug"])
            val later = async { switches.read() }
            thirdGate.started.await()
            switches.markDisabled("desktopWebChat")
            thirdGate.release.signalAndAwait { assertEquals(emptySet<String>(), later.await()) }
            assertEquals(false, switches.snapshot.value["_debug"])
            assertEquals(false, switches.snapshot.value["desktopWebChat"])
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
                        setOf("_debug", "desktopWebChat")
                    }
                else -> {
                    secondGate.hold()
                    setOf("desktopWebChat", "futureFeature")
                }
            }
        }) { switches ->
            completeOnExit(firstGate.release, secondGate.release) {
                val cancelledCaller = launch { switches.read() }
                firstGate.started.await()
                runStep { cancelledCaller.cancel() }

                val replacement = async { switches.read() }
                secondGate.started.await()
                switches.markDisabled("desktopWebChat")
                runStep { firstGate.release.complete(Unit) }

                assertNull(switches.snapshot.value.full)
                assertEquals(false, switches.snapshot.value["desktopWebChat"])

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
