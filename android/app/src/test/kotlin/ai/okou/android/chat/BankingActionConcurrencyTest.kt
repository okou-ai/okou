package ai.okou.android.chat

import ai.okou.android.api.generated.SaveBankingGrantRequestDuration
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BankingActionConcurrencyTest {
    private val key = BankingCardKey.forCard(bankingRequest, "message", bankingBlock.originalUrl)
    private val other =
        BankingCardKey.forCard(bankingRequest, "other-message", bankingBlock.originalUrl)

    private fun bankingTest(
        changes: Flow<ChatChanges> = emptyFlow(),
        clock: Clock = Clock.System,
        configure: (BankingApiFixture) -> Unit = {},
        block: suspend TestScope.(BankingApiFixture, BankingActionModel, ViewModelStore) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val jobs = mutableListOf<Job>()
        try {
            BankingApiFixture().use { api ->
                configure(api)
                val store = ViewModelStore()
                try {
                    val cards =
                        ConversationActionCards.forTesting(changes) { scope ->
                            ConversationActionCardStores(
                                bankingActions =
                                    BankingActionModel(
                                        api.service,
                                        api.composer.service,
                                        {},
                                        { throw it },
                                        scope,
                                        clock = clock,
                                    ),
                            )
                        }
                    jobs += checkNotNull(cards.viewModelScope.coroutineContext[Job])
                    store.put("cards", cards)
                    block(api, checkNotNull(cards.bankingActions), store)
                } finally {
                    store.clear()
                }
            }
        } finally {
            try {
                jobs.forEach { it.join() }
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    private suspend fun withHeldWrite(
        api: BankingApiFixture,
        block: suspend (TestGate) -> Unit,
    ) = withGate { gate ->
        api.beforeWrite = { gate.hold() }
        block(gate)
    }

    @Test
    fun expiryRechecksOnInteractionAndOnReturn() {
        var now = Instant.parse("2026-12-01T00:00:00Z")
        val clock =
            object : Clock {
                override fun now() = now
            }
        val initial = bankingStatusFixture(granted = true)
        bankingTest(clock = clock) { api, model, _ ->
            fun renew(lifetime: Int) {
                api.status =
                    initial.copy(
                        grant =
                            initial.grant!!.copy(expiresAt = (now + lifetime.seconds).toString()),
                    )
            }
            renew(5)
            model.activate(key)
            val original =
                checkNotNull(model.state.first { it.matches(bankingRequest) }.activeGrant)
            renew(15)
            model.refresh()
            val renewed = checkNotNull(model.state.first { it.status == api.status }.activeGrant)
            now += 6.seconds
            assertTrue(model.recheckGrant(renewed))
            assertTrue(model.state.value.matches(bankingRequest))
            // An old confirmation must not revoke the renewed grant.
            model.revokeGrant(original)
            model.state.first { !it.busy }
            assertTrue(api.requests.none { it.method == "POST" })
            now += 9.seconds
            assertFalse(model.recheckGrant(renewed))
            assertTrue(model.state.value.grantExpired)
            assertFalse(model.state.value.matches(bankingRequest))
            assertEquals(2, api.requests.size)
            assertTrue(api.composer.inputs.isEmpty())

            renew(5)
            model.refresh()
            model.state.first { it.matches(bankingRequest) }
            model.deactivate(key)
            now += 6.seconds
            api.readStatus = 400
            model.activate(key)
            assertFalse(model.state.value.matches(bankingRequest))
            model.state.first { it.failed }
            assertTrue(model.state.value.grantExpired)
        }
    }

    @Test
    fun mountedCardsShareReadsAndDemandDuringAReadIsNotLost() {
        val changes = MutableSharedFlow<ChatChanges>()
        bankingTest(changes = changes) { api, model, store ->
            val secondRead = CompletableDeferred<Unit>()
            val reads = AtomicInteger()
            withGate { gate ->
                api.beforeRead = {
                    when (reads.incrementAndGet()) {
                        1 -> gate.hold()
                        2 -> secondRead.complete(Unit)
                    }
                }
                model.activate(key)
                model.activate(other)
                gate.awaitEntered()
                changes.emit(ChatChanges(bankingAccess = true))
                api.status = bankingStatusFixture(granted = true)
                gate.open()
                model.state.first { it.matches(bankingRequest) && !it.reading }
                // Wait for the invalidation read, not just the first response's publication.
                secondRead.await()
                model.state.first { !it.reading }
                assertEquals(2, reads.get())
                model.deactivate(key)
                api.status = bankingStatusFixture(connected = false)
                changes.emit(ChatChanges(bankingAccess = true))
                model.state.first { it.status?.connection == null && !it.reading }
                assertEquals(3, reads.get())
                store.clear()
            }
        }
    }

    @Test
    fun overlappingCardsCannotWriteTwice() {
        val changes = MutableSharedFlow<ChatChanges>()
        bankingTest(
            changes = changes,
            configure = { it.status = bankingStatusFixture(granted = true) },
        ) { api, model, store ->
            withHeldWrite(api) { gate ->
                model.activate(key)
                model.activate(other)
                val grant = checkNotNull(model.state.first { !it.reading }.activeGrant)
                model.saveGrant(
                    bankingRequest,
                    setOf(BANK_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                gate.awaitEntered()
                model.revokeGrant(grant)
                model.startConnect(other)
                model.continueRequest(other, bankingRequest)
                assertEquals(1, api.requests.count { it.method == "POST" })
                model.deactivate(key)
                model.deactivate(other)
                gate.open()
                model.state.first { !it.busy }
                assertTrue(model.state.value.matches(bankingRequest))
                assertNotEquals(grant, model.state.value.activeGrant)
                store.clear()
            }
        }
    }

    @Test
    fun backgroundedUnsafeConnectDoesNotRetainStaleWriteFailedOnReturn() =
        bankingTest(
            configure = {
                it.status = bankingStatusFixture(connected = false)
                it.connectUrl = "https://credential@connect.finicity.com/fixture"
            },
        ) { api, model, store ->
            withHeldWrite(api) { gate ->
                model.activate(key)
                model.state.first { !it.reading }
                model.startConnect(key)
                gate.awaitEntered()
                model.deactivate(key)
                gate.open()
                model.state.first { !it.busy }
                assertTrue(model.state.value.writeFailed)
                assertNull(model.state.value.connectLaunch)

                model.activate(key)
                model.state.first { !it.reading && !it.writeFailed }
                assertFalse(model.state.value.writeFailed)
                store.clear()
            }
        }
}
