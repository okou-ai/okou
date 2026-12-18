package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorPolicySaveTest {
    private val primaryKey = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
    private val secondaryKey = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_SECONDARY)
    private val allowedPolicy =
        ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = null)

    @Test
    fun timedChoicesProjectWallClockExpiryAndAdoptServerConfirmation() {
        val fixedNow = Instant.parse("2026-12-05T10:00:00Z")
        val serverExpiresAt = Instant.parse("2026-12-05T11:05:00Z")
        val wallClock =
            object : Clock {
                override fun now(): Instant = fixedNow
            }
        withStore(wallClock = wallClock, onError = { throw AssertionError(it) }) {
            fixture,
            store,
            saved ->
            val gate = CountDownLatch(1)
            fixture.policyWriteHandler = { id, choice ->
                assertEquals(CONNECTOR_CALENDAR_PRIMARY, id)
                assertEquals("allow-1h", choice)
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """{"connectionId":"$id","allowed":true,"enabled":true,"expiresAt":"$serverExpiresAt"}""",
                    )
            }
            fixture.policyWriteReplyGate = gate
            try {
                store.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.ALLOW_1H)
                val optimistic =
                    store.state.value.displayedPolicy(
                        CONNECTOR_CALENDAR,
                        CONNECTOR_CALENDAR_PRIMARY,
                        allowedPolicy,
                    )
                assertEquals(
                    ConnectorMemberPolicy(
                        allowed = true,
                        enabled = true,
                        expiresAt = fixedNow + 1.hours,
                    ),
                    optimistic,
                )
                assertEquals(
                    fixedNow + 24.hours,
                    ConnectorAccountPolicyRequestPolicy.ALLOW_24H.optimisticPolicy(fixedNow)
                        .expiresAt,
                )
                assertEquals(
                    fixedNow + 7.days,
                    ConnectorAccountPolicyRequestPolicy.ALLOW_7D.optimisticPolicy(fixedNow)
                        .expiresAt,
                )
                fixture.policyWriteReplyStarted.awaitAssert()
            } finally {
                gate.countDown()
            }
            store.awaitPendingCleared(primaryKey)
            val confirmedAfter = saved[primaryKey]
            assertEquals(serverExpiresAt, confirmedAfter?.expiresAt)
            assertNotEquals(fixedNow + 1.hours, confirmedAfter?.expiresAt)
        }
    }

    @Test
    fun consecutiveSameAccountSelectionsCoalesceAndSkipIntermediateWrites() =
        withStore(onError = { throw AssertionError(it) }) { fixture, store, saved ->
            val firstStarted = CountDownLatch(1)
            val firstGate = CountDownLatch(1)
            fixture.onPolicyWriteReply = {
                firstStarted.countDown()
                firstGate.await()
            }
            try {
                store.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.DENY)
                firstStarted.awaitAssert()

                // Queue two newer choices while DENY is in flight; ALLOW_1H must be coalesced away.
                store.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.ALLOW_1H)
                store.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.ALLOW_7D)
                assertEquals(
                    ConnectorAccountPolicyRequestPolicy.ALLOW_7D,
                    store.state.value.pendingPolicies[primaryKey]?.choice,
                )
                fixture.onPolicyWriteReply = null
            } finally {
                firstGate.countDown()
            }
            store.awaitPendingCleared(primaryKey)
            assertEquals(
                listOf(
                    CONNECTOR_CALENDAR_PRIMARY to "deny",
                    CONNECTOR_CALENDAR_PRIMARY to "allow-7d",
                ),
                fixture.policyWriteChoices.toList(),
            )
            assertTrue(store.state.value.policyFailures.isEmpty())
            assertTrue(saved[primaryKey]?.expiresAt != null)
        }

    @Test
    fun revertingAfterAnUncertainWriteStillSubmitsFollowUpToConverge() =
        withStore { fixture, store, saved ->
            val firstStarted = CountDownLatch(1)
            val firstGate = CountDownLatch(1)
            fixture.losePolicyReply = true
            fixture.onPolicyWriteReply = {
                firstStarted.countDown()
                firstGate.await()
            }
            try {
                store.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.DENY)
                firstStarted.awaitAssert()

                // User reverts back to ALLOW_ALWAYS while DENY gets a 503 after committing.
                store.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.ALLOW_ALWAYS)
                fixture.losePolicyReply = false
                fixture.onPolicyWriteReply = null
            } finally {
                firstGate.countDown()
            }
            store.awaitPendingCleared(primaryKey)
            assertEquals(
                listOf(
                    CONNECTOR_CALENDAR_PRIMARY to "deny",
                    CONNECTOR_CALENDAR_PRIMARY to "allow-always",
                ),
                fixture.policyWriteChoices.toList(),
            )
            assertTrue(store.state.value.policyFailures.isEmpty())
            assertEquals(true, saved[primaryKey]?.enabled)
        }

    @Test
    fun distinctAccountsSaveConcurrentlyWithoutBlockingEachOther() =
        withStore(onError = { throw AssertionError(it) }) { fixture, store, saved ->
            fixture.connectCalendarSecondary()
            val primaryStarted = CountDownLatch(1)
            val primaryGate = CountDownLatch(1)
            fixture.onPolicyWriteReply = { id ->
                if (id == CONNECTOR_CALENDAR_PRIMARY) {
                    primaryStarted.countDown()
                    primaryGate.await()
                }
            }
            try {
                store.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.DENY)
                primaryStarted.awaitAssert()

                // Secondary account finishes while primary is still blocked in flight.
                store.saveCalendarPolicy(
                    ConnectorAccountPolicyRequestPolicy.DENY,
                    connectionId = CONNECTOR_CALENDAR_SECONDARY,
                )
                store.awaitPendingCleared(secondaryKey)
                assertTrue(primaryKey in store.state.value.pendingPolicies)
                assertEquals(false, saved[secondaryKey]?.enabled)
            } finally {
                primaryGate.countDown()
            }
            store.awaitPendingCleared(primaryKey)
        }

    @Test
    fun repeatedCurrentPermanentSelectionIsANoOp() =
        withStore(onError = { throw AssertionError(it) }) { fixture, store, _ ->
            store.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.ALLOW_ALWAYS)
            assertTrue(store.state.value.pendingPolicies.isEmpty())
            assertTrue(fixture.policyWriteChoices.isEmpty())
        }

    @Test
    fun cancellingAccountOrServiceCancelsPendingWritesAndClearsStaleFailures() =
        withStore { fixture, store, _ ->
            fixture.connectCalendarSecondary()
            fixture.rejectPolicyWrite = 400
            store.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.DENY)
            store.awaitSingleFailure(primaryKey)
            store.cancelAccount(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            assertTrue(store.state.value.policyFailures.isEmpty())

            // Queue a long retry wait, then cancel the account (as on disconnect).
            fixture.rejectPolicyWrite = 429
            fixture.policyWriteRetryAfterSeconds = 60
            val retryQueued = CountDownLatch(1)
            fixture.onPolicyWriteReply = { retryQueued.countDown() }
            store.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.DENY)
            retryQueued.awaitAssert()
            assertTrue(primaryKey in store.state.value.pendingPolicies)

            store.cancelAccount(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            assertTrue(store.state.value.pendingPolicies.isEmpty())

            // Service-wide cancel stops pending writes and purges service failures.
            val secondaryRetryQueued = CountDownLatch(1)
            fixture.onPolicyWriteReply = { id ->
                if (id == CONNECTOR_CALENDAR_SECONDARY) secondaryRetryQueued.countDown()
            }
            fixture.policyWriteHandler = { id, _ ->
                if (id == CONNECTOR_CALENDAR_PRIMARY) MockResponse().setResponseCode(400) else null
            }
            store.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.DENY)
            store.saveCalendarPolicy(
                ConnectorAccountPolicyRequestPolicy.DENY,
                connectionId = CONNECTOR_CALENDAR_SECONDARY,
            )
            secondaryRetryQueued.awaitAssert()
            withTimeout(10.seconds) {
                store.state.first {
                    primaryKey !in it.pendingPolicies &&
                        secondaryKey in it.pendingPolicies &&
                        it.policyFailures.size == 1
                }
            }
            store.cancelService(CONNECTOR_CALENDAR)
            assertTrue(store.state.value.pendingPolicies.isEmpty())
            assertTrue(store.state.value.policyFailures.isEmpty())
        }

    @Test
    fun newSelectionClearsStaleFailureForSameAccountWithoutClearingSibling() =
        withStore { fixture, store, _ ->
            fixture.connectCalendarSecondary()
            val gate = CountDownLatch(1)
            try {
                fixture.rejectPolicyWrite = 400
                store.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.DENY)
                store.saveCalendarPolicy(
                    ConnectorAccountPolicyRequestPolicy.ALLOW_1H,
                    connectionId = CONNECTOR_CALENDAR_SECONDARY,
                )
                withTimeout(10.seconds) {
                    store.state.first {
                        primaryKey !in it.pendingPolicies &&
                            secondaryKey !in it.pendingPolicies &&
                            it.policyFailures.size == 2
                    }
                }

                fixture.rejectPolicyWrite = null
                fixture.policyWriteReplyGate = gate
                store.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.ALLOW_1H)
                assertEquals(
                    listOf(CONNECTOR_CALENDAR_SECONDARY),
                    store.state.value.policyFailures.map { it.value.connectionId },
                )
            } finally {
                gate.countDown()
            }
        }

    @Test
    fun cancelledReverificationClearsPendingPolicyWithoutError() =
        withStore(onError = { throw AssertionError(it) }) { fixture, store, saved ->
            val reverifyAttempts = AtomicInteger()
            fixture.onReverify = {
                reverifyAttempts.incrementAndGet()
                throw CancellationException("Session reverification cancelled")
            }

            store.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.ALLOW_1H)
            assertTrue(primaryKey in store.state.value.pendingPolicies)
            withTimeout(10.seconds) { store.state.first { primaryKey !in it.pendingPolicies } }
            assertEquals(1, reverifyAttempts.get())
            assertTrue(store.state.value.policyFailures.isEmpty())
            assertTrue(saved.isEmpty())
            assertTrue(fixture.policyWriteChoices.isEmpty())

            fixture.onReverify = null
            store.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.ALLOW_1H)
            withTimeout(10.seconds) { store.state.first { primaryKey !in it.pendingPolicies } }
            assertTrue(saved[primaryKey]?.enabled == true)
            assertEquals(1, fixture.policyWriteChoices.size)
        }

    private fun withStore(
        wallClock: Clock = Clock.System,
        onError: (Exception) -> Unit = {},
        block:
            suspend CoroutineScope.(
                ConnectorApiFixture,
                ConnectorMemberPolicyStore,
                Map<ConnectorAccountKey, ConnectorMemberPolicy>,
            ) -> Unit,
    ) = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val owner = SupervisorJob(coroutineContext.job)
            val saved = ConcurrentHashMap<ConnectorAccountKey, ConnectorMemberPolicy>()
            val store =
                ConnectorMemberPolicyStore(
                    fixture.service,
                    CoroutineScope(coroutineContext + owner),
                    { true },
                    wallClock = wallClock,
                    onPolicySaved = { slug, connectionId, policy ->
                        saved[ConnectorAccountKey(slug, connectionId)] = policy
                    },
                    onError = onError,
                )
            try {
                block(fixture, store, saved)
            } finally {
                owner.cancelAndJoin()
            }
        }
    }

    private fun ConnectorMemberPolicyStore.saveCalendarPolicy(
        choice: ConnectorAccountPolicyRequestPolicy,
        connectionId: String = CONNECTOR_CALENDAR_PRIMARY,
        confirmed: ConnectorMemberPolicy? = allowedPolicy,
    ) = savePolicy(CONNECTOR_CALENDAR, connectionId, choice, confirmed)

    private suspend fun ConnectorMemberPolicyStore.awaitPendingCleared(key: ConnectorAccountKey) {
        withTimeout(10.seconds) { state.first { key !in it.pendingPolicies } }
    }

    private suspend fun ConnectorMemberPolicyStore.awaitSingleFailure(key: ConnectorAccountKey) =
        withTimeout(10.seconds) {
            state
                .first { key !in it.pendingPolicies && it.policyFailures.isNotEmpty() }
                .policyFailures
                .single()
        }

    private suspend fun CountDownLatch.awaitAssert() {
        withContext(Dispatchers.IO) { assertTrue(await(10, TimeUnit.SECONDS)) }
    }
}
