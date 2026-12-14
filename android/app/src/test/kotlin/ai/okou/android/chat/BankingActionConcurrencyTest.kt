package ai.okou.android.chat

import ai.okou.android.api.generated.SaveBankingGrantRequestDuration
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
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
    fun visibleExpiryTracksReplacementAndRechecksHiddenTimeOnReturn() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        var now = Instant.parse("2026-12-01T00:00:00Z")
        val clock =
            object : Clock {
                override fun now() = now
            }
        try {
            BankingApiFixture().use { api ->
                val initial = bankingStatusFixture(granted = true)
                fun renew(lifetime: Int) {
                    api.status =
                        initial.copy(
                            grant =
                                initial.grant!!.copy(
                                    expiresAt = (now + lifetime.seconds).toString(),
                                ),
                        )
                }
                renew(5)
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                        clock = clock,
                    )
                track(store, model)
                model.startObservingExpiry()
                model.activate(key, bankingRequest)
                val original =
                    checkNotNull(model.state.first { it.matches(bankingRequest) }.activeGrant)
                renew(15)
                model.refresh()
                model.state.first { it.status == api.status }
                // A second card leaves while the first still needs the renewed deadline.
                model.startObservingExpiry()
                model.stopObservingExpiry()
                now += 6.seconds
                advanceTimeBy(6_000)
                runCurrent()
                assertTrue(model.state.value.matches(bankingRequest))
                // An old confirmation must not revoke the renewed grant.
                model.revokeGrant(key, original)
                model.state.first { !it.busy }
                assertTrue(api.requests.none { it.method == "POST" })
                now += 9.seconds
                advanceTimeBy(9_000)
                runCurrent()
                assertTrue(model.state.value.grantExpired)
                assertFalse(model.state.value.matches(bankingRequest))
                assertEquals(2, api.requests.size)
                assertTrue(api.composer.inputs.isEmpty())

                renew(5)
                model.refresh()
                model.state.first { it.matches(bankingRequest) }
                model.deactivate(key)
                model.stopObservingExpiry()
                now += 6.seconds
                advanceTimeBy(6_000)
                api.readStatus = 400
                model.startObservingExpiry()
                model.activate(key, bankingRequest)
                assertFalse(model.state.value.matches(bankingRequest))
                model.state.first { it.failed }
                assertTrue(model.state.value.grantExpired)
                model.stopObservingExpiry()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aStaleConfirmationCannotSubmitAnAccountThatLeftAndReturned() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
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
                val reviewed = model.state.first { !it.reading }.choices.getValue(BANK_ACCOUNT)
                api.status = bankingStatusFixture(connected = false)
                model.refresh()
                model.state.first { !it.reading && !it.hasManageableAccounts }
                api.status = bankingStatusFixture()
                model.refresh()
                model.state.first { !it.reading && it.hasManageableAccounts }
                model.saveGrant(
                    key,
                    bankingRequest,
                    setOf(reviewed),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                model.state.first { !it.busy }
                assertTrue(api.requests.none { it.method == "POST" })
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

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
                api.status = bankingStatusFixture(granted = true)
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
                    val grant = checkNotNull(model.state.first { !it.reading }.activeGrant)
                    model.saveGrant(
                        key,
                        bankingRequest,
                        setOf(model.state.value.choices.getValue(BANK_ACCOUNT)),
                        SaveBankingGrantRequestDuration.VALUE_7D,
                    )
                    entered.await()
                    model.revokeGrant(other, grant)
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
                    assertNotEquals(grant, model.state.value.activeGrant)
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
