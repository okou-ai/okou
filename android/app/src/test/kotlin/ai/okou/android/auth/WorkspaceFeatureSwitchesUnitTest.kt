package ai.okou.android.auth

import ai.okou.android.SuspendGate
import ai.okou.android.completeOnExit
import ai.okou.android.runStep
import ai.okou.android.withTestMain
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceFeatureSwitchesUnitTest {
    @Test
    fun concurrentReadsCoalesceIntoOneRequestAndNextReadRefreshesLive() {
        val reads = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        withSwitchStore(
            readEnabled = {
                when (reads.incrementAndGet()) {
                    1 -> {
                        gate.await()
                        setOf("_debug")
                    }
                    else -> setOf("futureFeature")
                }
            },
        ) { switches ->
            val first = async { switches.read() }
            val second = async { switches.read() }
            runCurrent()
            assertEquals(1, reads.get())
            switches.applyEffective(mapOf("markdownHtmlPreview" to true))
            gate.complete(Unit)

            val merged = setOf("_debug", "markdownHtmlPreview")
            assertEquals(merged, first.await())
            assertEquals(merged, second.await())
            assertEquals(merged, switches.snapshot.value.full)
            assertEquals(true, switches.snapshot.value["markdownHtmlPreview"])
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
        withSwitchStore(
            readEnabled = {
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
            },
        ) { switches ->
            val first = async { switches.read() }
            val second = async { switches.read() }
            firstBarrier.started.await()
            runStep { first.cancel() }
            assertFalse(firstBarrier.release.isCompleted)
            firstBarrier.release.complete(Unit)
            assertEquals(setOf("_debug"), second.await())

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
        withSwitchStore(
            readEnabled = {
                when (calls.incrementAndGet()) {
                    1 -> {
                        requestGate.hold()
                        setOf("markdownHtmlPreview", "usageSubscriptionTokens", "futureFeature")
                    }
                    2 -> setOf("markdownHtmlPreview")
                    else -> {
                        thirdGate.hold()
                        setOf("markdownHtmlPreview")
                    }
                }
            },
        ) { switches ->
            switches.applyEffective(mapOf("_debug" to true))
            assertEquals(true, switches.snapshot.value["_debug"])
            assertNull(switches.snapshot.value["markdownHtmlPreview"])

            val stale = async { switches.read() }
            requestGate.started.await()
            switches.applyEffective(mapOf("markdownHtmlPreview" to false))
            switches.markDisabled("usageSubscriptionTokens")
            requestGate.release.complete(Unit)

            val resolved = stale.await()
            assertFalse("markdownHtmlPreview" in resolved)
            assertFalse("usageSubscriptionTokens" in resolved)
            assertTrue("futureFeature" in resolved)
            assertEquals(false, switches.snapshot.value["markdownHtmlPreview"])
            assertEquals(false, switches.snapshot.value["usageSubscriptionTokens"])
            assertEquals(true, switches.snapshot.value["futureFeature"])

            assertEquals(setOf("markdownHtmlPreview"), switches.read())
            assertEquals(true, switches.snapshot.value["markdownHtmlPreview"])
            assertEquals(false, switches.snapshot.value["futureFeature"])
            assertEquals(false, switches.snapshot.value["_debug"])

            // Prior local mutations before a later read must not resurrect stale values when
            // another switch changes while that later read is in flight.
            switches.applyEffective(mapOf("_debug" to true))
            assertEquals(true, switches.snapshot.value["_debug"])
            val later = async { switches.read() }
            thirdGate.started.await()
            switches.markDisabled("markdownHtmlPreview")
            thirdGate.release.complete(Unit)
            assertEquals(emptySet<String>(), later.await())
            assertEquals(false, switches.snapshot.value["_debug"])
            assertEquals(false, switches.snapshot.value["markdownHtmlPreview"])
        }
    }

    @Test
    fun supersededCancelledReadCannotOverwriteSnapshotOrStealNewerPendingMutations() {
        val firstGate = SuspendGate()
        val secondGate = SuspendGate()
        val calls = AtomicInteger()
        withSwitchStore(
            readEnabled = {
                when (calls.incrementAndGet()) {
                    1 ->
                        withContext(NonCancellable) {
                            firstGate.hold()
                            setOf("_debug", "markdownHtmlPreview")
                        }
                    else -> {
                        secondGate.hold()
                        setOf("markdownHtmlPreview", "futureFeature")
                    }
                }
            },
        ) { switches ->
            completeOnExit(firstGate.release, secondGate.release) {
                val cancelledCaller = launch { switches.read() }
                firstGate.started.await()
                runStep { cancelledCaller.cancel() }

                val replacement = async { switches.read() }
                secondGate.started.await()
                switches.markDisabled("markdownHtmlPreview")
                runStep { firstGate.release.complete(Unit) }

                assertNull(switches.snapshot.value.full)
                assertEquals(false, switches.snapshot.value["markdownHtmlPreview"])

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

internal suspend fun ViewModelStore.clearAndJoin() {
    val jobs = keys().mapNotNull { key -> get(key)?.viewModelScope?.coroutineContext?.get(Job) }
    clear()
    jobs.forEach { it.join() }
}
