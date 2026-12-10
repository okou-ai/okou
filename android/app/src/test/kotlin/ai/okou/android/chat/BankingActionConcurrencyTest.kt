package ai.okou.android.chat

import ai.okou.android.api.generated.SaveBankingGrantRequestDuration
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BankingActionConcurrencyTest {
    private val jobs = mutableListOf<Job>()

    private fun track(store: ViewModelStore, model: BankingActionModel) {
        jobs += checkNotNull(model.viewModelScope.coroutineContext[Job])
        store.put("bank", model)
    }

    private val key = BankingCardKey.forCard(bankingRequest, "message", bankingBlock.originalUrl)
    private val other =
        BankingCardKey.forCard(bankingRequest, "other-message", bankingBlock.originalUrl)

    @Test
    fun mountedCardsShareReadsAndDemandDuringAReadIsNotLost() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                val release = CountDownLatch(1)
                val entered = CompletableDeferred<Unit>()
                val secondRead = CompletableDeferred<Unit>()
                val reads = AtomicInteger()
                api.beforeRead = {
                    when (reads.incrementAndGet()) {
                        1 -> {
                            entered.complete(Unit)
                            assertTrue(release.await(10, TimeUnit.SECONDS))
                        }
                        2 -> secondRead.complete(Unit)
                    }
                }
                try {
                    val changes = MutableSharedFlow<Unit>()
                    val model =
                        BankingActionModel(
                            api.service,
                            api.composer.service,
                            changes,
                            {},
                            { throw it },
                        )
                    track(store, model)
                    model.activate(key, bankingRequest)
                    model.activate(other, bankingRequest)
                    entered.await()
                    changes.emit(Unit)
                    api.status = bankingStatusFixture(granted = true)
                    release.countDown()
                    model.state.first { it.matches(bankingRequest) && !it.reading }
                    // Wait for the invalidation read, not just the first response's publication.
                    secondRead.await()
                    model.state.first { !it.reading }
                    assertEquals(2, reads.get())
                    model.deactivate(key)
                    api.status = bankingStatusFixture(connected = false)
                    changes.emit(Unit)
                    model.state.first { it.status?.connection == null && !it.reading }
                    assertEquals(3, reads.get())
                    store.clear()
                } finally {
                    release.countDown()
                    store.clear()
                }
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun overlappingCardsCannotWriteTwiceAndReauthorizationExportsOnlyOpaqueFlags() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                val release = CountDownLatch(1)
                val entered = CompletableDeferred<Unit>()
                api.beforeWrite = {
                    entered.complete(Unit)
                    assertTrue(release.await(10, TimeUnit.SECONDS))
                }
                try {
                    val changes = MutableSharedFlow<Unit>()
                    val model =
                        BankingActionModel(
                            api.service,
                            api.composer.service,
                            changes,
                            {},
                            { throw it },
                        )
                    track(store, model)
                    model.activate(key, bankingRequest)
                    model.activate(other, bankingRequest)
                    model.state.first { !it.reading }
                    model.saveGrant(
                        key,
                        bankingRequest,
                        setOf(BANK_ACCOUNT),
                        SaveBankingGrantRequestDuration.VALUE_7D,
                    )
                    entered.await()
                    model.revokeGrant(other)
                    model.startConnect(other)
                    model.continueRequest(other, bankingRequest)
                    val recovered = model.recoverEntries()
                    assertEquals(setOf(key.clientEventId), recovered.keys)
                    assertEquals(
                        BankingWrite.Save,
                        recovered.getValue(key.clientEventId).write?.kind,
                    )
                    assertFalse(recovered.toString().contains(BANK_ACCOUNT))
                    assertEquals(1, api.requests.count { it.method == "POST" })
                    model.deactivate(key)
                    model.deactivate(other)
                    release.countDown()
                    model.state.first { !it.busy }
                    assertTrue(model.state.value.matches(bankingRequest))
                    store.clear()
                } finally {
                    release.countDown()
                    store.clear()
                }
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun backgroundedUnsafeConnectDoesNotRetainStaleWriteFailedOnReturn() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                val release = CountDownLatch(1)
                val entered = CompletableDeferred<Unit>()
                api.status = bankingStatusFixture(connected = false)
                api.connectUrl = "https://credential@connect.finicity.com/fixture"
                api.beforeWrite = {
                    entered.complete(Unit)
                    assertTrue(release.await(10, TimeUnit.SECONDS))
                }
                try {
                    val model =
                        BankingActionModel(
                            api.service,
                            api.composer.service,
                            MutableSharedFlow(),
                            {},
                            { throw it },
                        )
                    track(store, model)
                    model.activate(key, bankingRequest)
                    model.state.first { !it.reading }
                    model.startConnect(key)
                    entered.await()
                    model.deactivate(key)
                    release.countDown()
                    model.state.first { !it.busy }
                    assertTrue(model.state.value.writeFailed)
                    assertNull(model.state.value.connectLaunch)

                    model.activate(key, bankingRequest)
                    model.state.first { !it.reading && !it.writeFailed }
                    assertFalse(model.state.value.writeFailed)
                    store.clear()
                } finally {
                    release.countDown()
                    store.clear()
                }
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }
}
