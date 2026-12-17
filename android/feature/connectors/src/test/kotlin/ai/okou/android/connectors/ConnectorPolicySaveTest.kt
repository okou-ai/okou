package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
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
        withOptions(wallClock = wallClock, onError = { throw AssertionError(it) }) {
            fixture,
            options ->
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
                val confirmed =
                    options.openAndLoadCalendar().policies.data?.get(CONNECTOR_CALENDAR_PRIMARY)
                options.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.ALLOW_1H)
                val optimistic =
                    options.state.value.displayedPolicy(
                        CONNECTOR_CALENDAR,
                        CONNECTOR_CALENDAR_PRIMARY,
                        confirmed,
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
            options.awaitPendingCleared(primaryKey)
            val confirmedAfter = options.calendarPolicy()
            assertEquals(serverExpiresAt, confirmedAfter?.expiresAt)
            assertNotEquals(fixedNow + 1.hours, confirmedAfter?.expiresAt)
        }
    }

    @Test
    fun consecutiveSameAccountSelectionsCoalesceAndSkipIntermediateWrites() =
        withOptions(onError = { throw AssertionError(it) }) { fixture, options ->
            val firstStarted = CountDownLatch(1)
            val firstGate = CountDownLatch(1)
            fixture.onPolicyWriteReply = {
                firstStarted.countDown()
                firstGate.await()
            }
            try {
                options.openAndLoadCalendar()
                options.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.DENY)
                firstStarted.awaitAssert()

                // Queue two newer choices while DENY is in flight; ALLOW_1H must be coalesced away.
                options.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.ALLOW_1H)
                options.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.ALLOW_7D)
                assertEquals(
                    ConnectorAccountPolicyRequestPolicy.ALLOW_7D,
                    options.state.value.pendingPolicies[primaryKey]?.choice,
                )
                fixture.onPolicyWriteReply = null
            } finally {
                firstGate.countDown()
            }
            options.awaitPendingCleared(primaryKey)
            assertEquals(
                listOf(
                    CONNECTOR_CALENDAR_PRIMARY to "deny",
                    CONNECTOR_CALENDAR_PRIMARY to "allow-7d",
                ),
                fixture.policyWriteChoices.toList(),
            )
            assertTrue(options.state.value.policyFailures.isEmpty())
            assertTrue(options.calendarPolicy()?.expiresAt != null)
        }

    @Test
    fun revertingAfterAnUncertainWriteStillSubmitsFollowUpToConverge() =
        withOptions { fixture, options ->
            val firstStarted = CountDownLatch(1)
            val firstGate = CountDownLatch(1)
            fixture.losePolicyReply = true
            fixture.onPolicyWriteReply = {
                firstStarted.countDown()
                firstGate.await()
            }
            try {
                options.openAndLoadCalendar()
                options.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.DENY)
                firstStarted.awaitAssert()

                // User reverts back to ALLOW_ALWAYS while DENY gets a 503 after committing.
                options.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.ALLOW_ALWAYS)
                fixture.losePolicyReply = false
                fixture.onPolicyWriteReply = null
            } finally {
                firstGate.countDown()
            }
            options.awaitPendingCleared(primaryKey)
            assertEquals(
                listOf(
                    CONNECTOR_CALENDAR_PRIMARY to "deny",
                    CONNECTOR_CALENDAR_PRIMARY to "allow-always",
                ),
                fixture.policyWriteChoices.toList(),
            )
            assertTrue(options.state.value.policyFailures.isEmpty())
            assertEquals(true, options.calendarPolicy()?.enabled)
        }

    @Test
    fun distinctAccountsSaveConcurrentlyWithoutBlockingEachOther() =
        withOptions(onError = { throw AssertionError(it) }) { fixture, options ->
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
                options.openAndLoadCalendar()
                options.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.DENY)
                primaryStarted.awaitAssert()

                // Secondary account finishes while primary is still blocked in flight.
                options.saveCalendarPolicy(
                    ConnectorAccountPolicyRequestPolicy.DENY,
                    connectionId = CONNECTOR_CALENDAR_SECONDARY,
                )
                options.awaitPendingCleared(secondaryKey)
                assertTrue(primaryKey in options.state.value.pendingPolicies)
                assertEquals(false, options.calendarPolicy(CONNECTOR_CALENDAR_SECONDARY)?.enabled)
            } finally {
                primaryGate.countDown()
            }
            options.awaitPendingCleared(primaryKey)
        }

    @Test
    fun repeatedCurrentPermanentSelectionIsANoOp() =
        withOptions(onError = { throw AssertionError(it) }) { fixture, options ->
            options.openAndLoadCalendar()
            options.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.ALLOW_ALWAYS)
            assertTrue(options.state.value.pendingPolicies.isEmpty())
            assertTrue(fixture.policyWriteChoices.isEmpty())
        }

    @Test
    fun handingOffComposerOriginRoutesPendingAndQueuedFailuresToCreatedChat() =
        withOptions { fixture, options ->
            val gate = CountDownLatch(1)
            fixture.rejectPolicyWrite = 400
            fixture.policyWriteReplyGate = gate
            val createdKey = "thread:t-created"
            try {
                options.openAndLoadCalendar()
                options.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.DENY)
                fixture.policyWriteReplyStarted.awaitAssert()
                options.handOffPolicyOrigin("draft", createdKey)
                assertEquals(
                    ConnectorPolicyOrigin.Composer(createdKey),
                    options.state.value.pendingPolicies[primaryKey]?.origin,
                )
            } finally {
                gate.countDown()
            }
            val failure = options.awaitSingleFailure(primaryKey)
            assertEquals(ConnectorPolicyOrigin.Composer(createdKey), failure.value.origin)
            options.handOffPolicyOrigin(createdKey, "thread:t-next")
            val moved = options.state.value.policyFailures.single()
            assertEquals(ConnectorPolicyOrigin.Composer("thread:t-next"), moved.value.origin)
        }

    @Test
    fun reselectingPendingChoiceFromAnotherSurfaceUpdatesFailureOriginWithoutDuplicateRequest() =
        withOptions { fixture, options ->
            val gate = CountDownLatch(1)
            fixture.rejectPolicyWrite = 400
            fixture.policyWriteReplyGate = gate
            try {
                options.openAndLoadCalendar()
                options.saveCalendarPolicy(
                    ConnectorAccountPolicyRequestPolicy.DENY,
                    origin = "thread:chat-a",
                )
                fixture.policyWriteReplyStarted.awaitAssert()
                options.saveCalendarDirectoryPolicy(ConnectorAccountPolicyRequestPolicy.DENY)
                assertEquals(
                    ConnectorPolicyOrigin.Directory(CONNECTOR_CALENDAR),
                    options.state.value.pendingPolicies[primaryKey]?.origin,
                )
            } finally {
                gate.countDown()
            }
            val failure = options.awaitSingleFailure(primaryKey)
            assertEquals(ConnectorPolicyOrigin.Directory(CONNECTOR_CALENDAR), failure.value.origin)
            assertEquals(
                listOf(CONNECTOR_CALENDAR_PRIMARY to "deny"),
                fixture.policyWriteChoices.toList(),
            )
        }

    @Test
    fun invalidatingAccountOrDiscardingServiceCancelsPendingWritesAndClearsStaleFailures() =
        withOptions { fixture, options ->
            fixture.connectCalendarSecondary()
            options.openAndLoadCalendar()
            fixture.rejectPolicyWrite = 400
            options.saveCalendarDirectoryPolicy(ConnectorAccountPolicyRequestPolicy.DENY)
            options.awaitSingleFailure(primaryKey)
            options.invalidate(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            assertTrue(options.state.value.policyFailures.isEmpty())

            // Queue a long retry wait, then invalidate the account (as on disconnect).
            fixture.rejectPolicyWrite = 429
            fixture.policyWriteRetryAfterSeconds = 60
            val retryQueued = CountDownLatch(1)
            fixture.onPolicyWriteReply = { retryQueued.countDown() }
            options.saveCalendarDirectoryPolicy(
                ConnectorAccountPolicyRequestPolicy.DENY,
                fallback = allowedPolicy,
            )
            retryQueued.awaitAssert()
            assertTrue(primaryKey in options.state.value.pendingPolicies)

            options.invalidate(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            assertTrue(options.state.value.pendingPolicies.isEmpty())

            // Service-wide discard cancels pending writes and purges service failures.
            val secondaryRetryQueued = CountDownLatch(1)
            fixture.onPolicyWriteReply = { id ->
                if (id == CONNECTOR_CALENDAR_SECONDARY) secondaryRetryQueued.countDown()
            }
            fixture.policyWriteHandler = { id, _ ->
                if (id == CONNECTOR_CALENDAR_PRIMARY) MockResponse().setResponseCode(400) else null
            }
            options.saveCalendarDirectoryPolicy(
                ConnectorAccountPolicyRequestPolicy.DENY,
                fallback = allowedPolicy,
            )
            options.saveCalendarDirectoryPolicy(
                ConnectorAccountPolicyRequestPolicy.DENY,
                connectionId = CONNECTOR_CALENDAR_SECONDARY,
                fallback = allowedPolicy,
            )
            secondaryRetryQueued.awaitAssert()
            withTimeout(10.seconds) {
                options.state.first {
                    primaryKey !in it.pendingPolicies &&
                        secondaryKey in it.pendingPolicies &&
                        it.policyFailures.size == 1
                }
            }
            options.discardServiceAccounts(CONNECTOR_CALENDAR)
            assertTrue(options.state.value.pendingPolicies.isEmpty())
            assertTrue(options.state.value.policyFailures.isEmpty())
        }

    @Test
    fun newSelectionClearsStaleFailureForSameAccountAndOrdersLaterReadFailuresAfterIt() =
        withOptions { fixture, options ->
            fixture.connectCalendarSecondary()
            val gate = CountDownLatch(1)
            try {
                options.openAndLoadCalendar()
                fixture.rejectPolicyWrite = 400
                options.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.DENY)
                options.saveCalendarPolicy(
                    ConnectorAccountPolicyRequestPolicy.ALLOW_1H,
                    connectionId = CONNECTOR_CALENDAR_SECONDARY,
                )
                withTimeout(10.seconds) {
                    options.state.first {
                        primaryKey !in it.pendingPolicies &&
                            secondaryKey !in it.pendingPolicies &&
                            it.policyFailures.size == 2
                    }
                }

                val secondaryFailure =
                    options.state.value.policyFailures.single {
                        it.value.connectionId == CONNECTOR_CALENDAR_SECONDARY
                    }
                fixture.accountRetryAfterSeconds = 0
                fixture.failAccountReads = true
                options.invalidate(CONNECTOR_CALENDAR)
                options.showOverview(opening = false)
                withTimeout(10.seconds) {
                    options.state.first { it.overview.confirmedAt != null }
                }
                options.showAccounts(CONNECTOR_CALENDAR, opening = true)
                val accountFailureRound =
                    options.awaitCalendar { it.accounts.failureRound != null }.accounts.failureRound
                assertTrue(checkNotNull(accountFailureRound) > secondaryFailure.order)

                fixture.failAccountReads = false
                options.showAccounts(CONNECTOR_CALENDAR, opening = true)
                options.awaitCalendar {
                    it.accounts.data != null && it.policies.confirmedAt != null
                }
                fixture.rejectPolicyWrite = null
                fixture.policyWriteReplyGate = gate
                options.saveCalendarPolicy(ConnectorAccountPolicyRequestPolicy.ALLOW_1H)
                assertEquals(
                    listOf(CONNECTOR_CALENDAR_SECONDARY),
                    options.state.value.policyFailures.map { it.value.connectionId },
                )
            } finally {
                gate.countDown()
            }
        }

    private fun withOptions(
        wallClock: Clock = Clock.System,
        onError: (Exception) -> Unit = {},
        block: suspend CoroutineScope.(ConnectorApiFixture, ChatConnectorOptions) -> Unit,
    ) = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val owner = SupervisorJob(coroutineContext.job)
            val options =
                ChatConnectorOptions(
                    fixture.service,
                    CoroutineScope(coroutineContext + owner),
                    { true },
                    TestTimeSource(),
                    wallClock = wallClock,
                    onError = onError,
                )
            try {
                block(fixture, options)
            } finally {
                owner.cancelAndJoin()
            }
        }
    }

    private suspend fun ChatConnectorOptions.openAndLoadCalendar(): ChatConnectorDetails {
        showOverview(opening = true)
        withTimeout(10.seconds) { state.first { it.overview.data != null } }
        showAccounts(CONNECTOR_CALENDAR, opening = true)
        return awaitCalendar { it.policies.confirmedAt != null }
    }

    private fun ChatConnectorOptions.saveCalendarPolicy(
        choice: ConnectorAccountPolicyRequestPolicy,
        connectionId: String = CONNECTOR_CALENDAR_PRIMARY,
        origin: String = "draft",
    ) = savePolicy(origin, CONNECTOR_CALENDAR, connectionId, choice)

    private fun ChatConnectorOptions.saveCalendarDirectoryPolicy(
        choice: ConnectorAccountPolicyRequestPolicy,
        connectionId: String = CONNECTOR_CALENDAR_PRIMARY,
        fallback: ConnectorMemberPolicy? = null,
    ) {
        if (fallback == null) {
            saveDirectoryPolicy(CONNECTOR_CALENDAR, connectionId, choice)
        } else {
            saveDirectoryPolicy(CONNECTOR_CALENDAR, connectionId, choice, fallback)
        }
    }

    private fun ChatConnectorOptions.calendarPolicy(
        connectionId: String = CONNECTOR_CALENDAR_PRIMARY,
    ): ConnectorMemberPolicy? =
        state.value.details[CONNECTOR_CALENDAR]?.policies?.data?.get(connectionId)

    private suspend fun ChatConnectorOptions.awaitPendingCleared(key: ConnectorAccountKey) {
        withTimeout(10.seconds) { state.first { key !in it.pendingPolicies } }
    }

    private suspend fun ChatConnectorOptions.awaitSingleFailure(key: ConnectorAccountKey) =
        withTimeout(10.seconds) {
            state
                .first { key !in it.pendingPolicies && it.policyFailures.isNotEmpty() }
                .policyFailures
                .single()
        }

    private suspend fun CountDownLatch.awaitAssert() {
        withContext(Dispatchers.IO) { assertTrue(await(10, TimeUnit.SECONDS)) }
    }

    private suspend fun ChatConnectorOptions.awaitCalendar(
        predicate: (ChatConnectorDetails) -> Boolean,
    ): ChatConnectorDetails =
        withTimeout(10.seconds) {
            state
                .first { it.details[CONNECTOR_CALENDAR]?.let(predicate) == true }
                .details
                .getValue(CONNECTOR_CALENDAR)
        }
}
