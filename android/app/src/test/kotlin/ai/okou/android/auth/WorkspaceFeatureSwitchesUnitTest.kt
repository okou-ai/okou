package ai.okou.android.auth

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
                        setOf("_debug", "mailBatchSend")
                    }
                    else -> setOf("futureFeature")
                }
            },
        ) { _, switches ->
            val first = async { switches.read() }
            val second = async { switches.read() }
            runCurrent()
            assertEquals(1, reads.get())
            gate.complete(Unit)

            assertEquals(setOf("_debug", "mailBatchSend"), first.await())
            assertEquals(setOf("_debug", "mailBatchSend"), second.await())
            assertEquals(setOf("_debug", "mailBatchSend"), switches.snapshot.value.full)

            assertEquals(setOf("futureFeature"), switches.read())
            assertEquals(2, reads.get())
            assertEquals(setOf("futureFeature"), switches.snapshot.value.full)
        }
    }

    @Test
    fun cancellingOneWaiterKeepsReadAliveAndCancellingLastWaiterCancelsRead() {
        val firstStarted = CompletableDeferred<Unit>()
        val firstGate = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val secondCancelled = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        withSwitchStore(
            readEnabled = {
                when (calls.incrementAndGet()) {
                    1 -> {
                        firstStarted.complete(Unit)
                        firstGate.await()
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
        ) { _, switches ->
            val first = async { switches.read() }
            val second = async { switches.read() }
            firstStarted.await()
            first.cancel()
            runCurrent()
            assertFalse(firstGate.isCompleted)
            firstGate.complete(Unit)
            assertEquals(setOf("_debug"), second.await())

            val sole = launch { switches.read() }
            secondStarted.await()
            sole.cancel()
            secondCancelled.await()
        }
    }

    @Test
    fun applyEffectiveAndMarkDisabledBeatOlderInFlightReadAndPreserveUnmentionedKeys() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val thirdEntered = CompletableDeferred<Unit>()
        val thirdRelease = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        withSwitchStore(
            readEnabled = {
                when (calls.incrementAndGet()) {
                    1 -> {
                        entered.complete(Unit)
                        release.await()
                        setOf("mailBatchSend", "usageSubscriptionTokens", "futureFeature")
                    }
                    2 -> setOf("mailBatchSend")
                    else -> {
                        thirdEntered.complete(Unit)
                        thirdRelease.await()
                        setOf("mailBatchSend")
                    }
                }
            },
        ) { _, switches ->
            switches.applyEffective(mapOf("_debug" to true))
            assertEquals(true, switches.snapshot.value["_debug"])
            assertNull(switches.snapshot.value["mailBatchSend"])

            val stale = async { switches.read() }
            entered.await()
            switches.applyEffective(mapOf("mailBatchSend" to false))
            switches.markDisabled("usageSubscriptionTokens")
            release.complete(Unit)

            val resolved = stale.await()
            assertFalse("mailBatchSend" in resolved)
            assertFalse("usageSubscriptionTokens" in resolved)
            assertTrue("futureFeature" in resolved)
            assertEquals(false, switches.snapshot.value["mailBatchSend"])
            assertEquals(false, switches.snapshot.value["usageSubscriptionTokens"])
            assertEquals(true, switches.snapshot.value["futureFeature"])

            assertEquals(setOf("mailBatchSend"), switches.read())
            assertEquals(true, switches.snapshot.value["mailBatchSend"])
            assertEquals(false, switches.snapshot.value["futureFeature"])
            assertEquals(false, switches.snapshot.value["_debug"])

            // Prior local mutations before a later read must not resurrect stale values when
            // another switch changes while that later read is in flight.
            switches.applyEffective(mapOf("_debug" to true))
            assertEquals(true, switches.snapshot.value["_debug"])
            val later = async { switches.read() }
            thirdEntered.await()
            switches.markDisabled("mailBatchSend")
            thirdRelease.complete(Unit)
            assertEquals(emptySet<String>(), later.await())
            assertEquals(false, switches.snapshot.value["_debug"])
            assertEquals(false, switches.snapshot.value["mailBatchSend"])
        }
    }

    @Test
    fun supersededCancelledReadCannotOverwriteSnapshotOrStealNewerPendingMutations() {
        val firstEntered = CompletableDeferred<Unit>()
        val firstRelease = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val secondRelease = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        withSwitchStore(
            readEnabled = {
                when (calls.incrementAndGet()) {
                    1 ->
                        withContext(NonCancellable) {
                            firstEntered.complete(Unit)
                            firstRelease.await()
                            setOf("_debug", "mailBatchSend")
                        }
                    else -> {
                        secondEntered.complete(Unit)
                        secondRelease.await()
                        setOf("mailBatchSend", "futureFeature")
                    }
                }
            },
        ) { _, switches ->
            try {
                val cancelledCaller = launch { switches.read() }
                firstEntered.await()
                cancelledCaller.cancel()
                runCurrent()

                val replacement = async { switches.read() }
                secondEntered.await()
                switches.markDisabled("mailBatchSend")
                firstRelease.complete(Unit)
                runCurrent()

                assertNull(switches.snapshot.value.full)
                assertEquals(false, switches.snapshot.value["mailBatchSend"])

                secondRelease.complete(Unit)
                assertEquals(setOf("futureFeature"), replacement.await())
                assertEquals(setOf("futureFeature"), switches.snapshot.value.full)
            } finally {
                firstRelease.complete(Unit)
                secondRelease.complete(Unit)
            }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun withSwitchStore(
    readEnabled: suspend () -> Set<String>,
    block: suspend TestScope.(ViewModelStore, WorkspaceFeatureSwitches) -> Unit,
) = runTest {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val store = ViewModelStore()
    try {
        val switches = WorkspaceFeatureSwitches(readEnabled = readEnabled)
        store.put("switches", switches)
        block(store, switches)
    } finally {
        try {
            withContext(NonCancellable) { store.clearAndJoin() }
        } finally {
            Dispatchers.resetMain()
        }
    }
}

internal suspend fun ViewModelStore.clearAndJoin() {
    val jobs = keys().mapNotNull { key -> get(key)?.viewModelScope?.coroutineContext?.get(Job) }
    clear()
    jobs.forEach { it.join() }
}
