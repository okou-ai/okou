package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import ai.okou.android.chat.ComposerTarget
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
            val key = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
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
                options.openCalendar()
                val confirmed =
                    options
                        .awaitCalendar { it.policies.confirmedAt != null }
                        .policies
                        .data
                        ?.get(CONNECTOR_CALENDAR_PRIMARY)
                options.savePolicy(
                    ComposerTarget(),
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.ALLOW_1H,
                )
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
                withContext(Dispatchers.IO) {
                    assertTrue(fixture.policyWriteReplyStarted.await(10, TimeUnit.SECONDS))
                }
            } finally {
                gate.countDown()
            }
            withTimeout(10.seconds) { options.state.first { key !in it.pendingPolicies } }
            val confirmedAfter =
                options.state.value.details[CONNECTOR_CALENDAR]
                    ?.policies
                    ?.data
                    ?.get(CONNECTOR_CALENDAR_PRIMARY)
            assertEquals(serverExpiresAt, confirmedAfter?.expiresAt)
            assertNotEquals(fixedNow + 1.hours, confirmedAfter?.expiresAt)
        }
    }

    @Test
    fun consecutiveSameAccountSelectionsCoalesceAndSkipIntermediateWrites() =
        withOptions(onError = { throw AssertionError(it) }) { fixture, options ->
            val key = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            val firstStarted = CountDownLatch(1)
            val firstGate = CountDownLatch(1)
            fixture.onPolicyWriteReply = {
                firstStarted.countDown()
                firstGate.await()
            }
            try {
                options.openCalendar()
                options.awaitCalendar { it.policies.confirmedAt != null }

                options.savePolicy(
                    ComposerTarget(),
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                withContext(Dispatchers.IO) { assertTrue(firstStarted.await(10, TimeUnit.SECONDS)) }

                // Queue two newer choices while DENY is in flight; ALLOW_1H must be coalesced away.
                options.savePolicy(
                    ComposerTarget(),
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.ALLOW_1H,
                )
                options.savePolicy(
                    ComposerTarget(),
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.ALLOW_7D,
                )
                assertEquals(
                    ConnectorAccountPolicyRequestPolicy.ALLOW_7D,
                    options.state.value.pendingPolicies[key]?.choice,
                )
                fixture.onPolicyWriteReply = null
            } finally {
                firstGate.countDown()
            }
            withTimeout(10.seconds) { options.state.first { key !in it.pendingPolicies } }
            assertEquals(
                listOf(
                    CONNECTOR_CALENDAR_PRIMARY to "deny",
                    CONNECTOR_CALENDAR_PRIMARY to "allow-7d",
                ),
                fixture.policyWriteChoices.toList(),
            )
            assertTrue(options.state.value.policyFailures.isEmpty())
            assertTrue(
                options.state.value.details[CONNECTOR_CALENDAR]
                    ?.policies
                    ?.data
                    ?.get(CONNECTOR_CALENDAR_PRIMARY)
                    ?.expiresAt != null,
            )
        }

    @Test
    fun revertingAfterAnUncertainWriteStillSubmitsFollowUpToConverge() =
        withOptions { fixture, options ->
            val key = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            val firstStarted = CountDownLatch(1)
            val firstGate = CountDownLatch(1)
            fixture.losePolicyReply = true
            fixture.onPolicyWriteReply = {
                firstStarted.countDown()
                firstGate.await()
            }
            try {
                options.openCalendar()
                options.awaitCalendar { it.policies.confirmedAt != null }

                options.savePolicy(
                    ComposerTarget(),
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                withContext(Dispatchers.IO) { assertTrue(firstStarted.await(10, TimeUnit.SECONDS)) }

                // User reverts back to ALLOW_ALWAYS while DENY gets a 503 after committing.
                options.savePolicy(
                    ComposerTarget(),
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.ALLOW_ALWAYS,
                )
                fixture.losePolicyReply = false
                fixture.onPolicyWriteReply = null
            } finally {
                firstGate.countDown()
            }
            withTimeout(10.seconds) { options.state.first { key !in it.pendingPolicies } }
            assertEquals(
                listOf(
                    CONNECTOR_CALENDAR_PRIMARY to "deny",
                    CONNECTOR_CALENDAR_PRIMARY to "allow-always",
                ),
                fixture.policyWriteChoices.toList(),
            )
            assertTrue(options.state.value.policyFailures.isEmpty())
            assertEquals(
                true,
                options.state.value.details[CONNECTOR_CALENDAR]
                    ?.policies
                    ?.data
                    ?.get(CONNECTOR_CALENDAR_PRIMARY)
                    ?.enabled,
            )
        }

    @Test
    fun distinctAccountsSaveConcurrentlyWithoutBlockingEachOther() =
        withOptions(onError = { throw AssertionError(it) }) { fixture, options ->
            fixture.connectCalendarSecondary()
            val primaryKey = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            val secondaryKey = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_SECONDARY)
            val primaryStarted = CountDownLatch(1)
            val primaryGate = CountDownLatch(1)
            fixture.onPolicyWriteReply = { id ->
                if (id == CONNECTOR_CALENDAR_PRIMARY) {
                    primaryStarted.countDown()
                    primaryGate.await()
                }
            }
            try {
                options.openCalendar()
                options.awaitCalendar { it.policies.confirmedAt != null }

                options.savePolicy(
                    ComposerTarget(),
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                withContext(Dispatchers.IO) {
                    assertTrue(primaryStarted.await(10, TimeUnit.SECONDS))
                }

                // Secondary account finishes while primary is still blocked in flight.
                options.savePolicy(
                    ComposerTarget(),
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_SECONDARY,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                withTimeout(10.seconds) {
                    options.state.first { secondaryKey !in it.pendingPolicies }
                }
                assertTrue(primaryKey in options.state.value.pendingPolicies)
                assertEquals(
                    false,
                    options.state.value.details[CONNECTOR_CALENDAR]
                        ?.policies
                        ?.data
                        ?.get(CONNECTOR_CALENDAR_SECONDARY)
                        ?.enabled,
                )
            } finally {
                primaryGate.countDown()
            }
            withTimeout(10.seconds) { options.state.first { primaryKey !in it.pendingPolicies } }
        }

    @Test
    fun repeatedCurrentPermanentSelectionIsANoOp() =
        withOptions(onError = { throw AssertionError(it) }) { fixture, options ->
            options.openCalendar()
            options.awaitCalendar { it.policies.confirmedAt != null }
            options.savePolicy(
                ComposerTarget(),
                CONNECTOR_CALENDAR,
                CONNECTOR_CALENDAR_PRIMARY,
                ConnectorAccountPolicyRequestPolicy.ALLOW_ALWAYS,
            )
            assertTrue(options.state.value.pendingPolicies.isEmpty())
            assertTrue(fixture.policyWriteChoices.isEmpty())
        }

    @Test
    fun handingOffComposerOriginRoutesPendingAndQueuedFailuresToCreatedChat() =
        withOptions { fixture, options ->
            val key = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            val gate = CountDownLatch(1)
            fixture.rejectPolicyWrite = 400
            fixture.policyWriteReplyGate = gate
            try {
                options.openCalendar()
                options.awaitCalendar { it.policies.confirmedAt != null }
                val draftKey = ComposerTarget().key
                val createdKey = ComposerTarget(threadId = "t-created").key
                options.savePolicy(
                    ComposerTarget(),
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                withContext(Dispatchers.IO) {
                    assertTrue(fixture.policyWriteReplyStarted.await(10, TimeUnit.SECONDS))
                }
                options.handOffPolicyOrigin(draftKey, createdKey)
                assertEquals(
                    ConnectorPolicyOrigin.Composer(createdKey),
                    options.state.value.pendingPolicies[key]?.origin,
                )
            } finally {
                gate.countDown()
            }
            val failure =
                withTimeout(10.seconds) {
                    options.state
                        .first { key !in it.pendingPolicies && it.policyFailures.isNotEmpty() }
                        .policyFailures
                        .single()
                }
            val createdKey = ComposerTarget(threadId = "t-created").key
            assertEquals(ConnectorPolicyOrigin.Composer(createdKey), failure.value.origin)
            options.handOffPolicyOrigin(createdKey, ComposerTarget(threadId = "t-next").key)
            val moved = options.state.value.policyFailures.single()
            assertEquals(
                ConnectorPolicyOrigin.Composer(ComposerTarget(threadId = "t-next").key),
                moved.value.origin,
            )
        }

    @Test
    fun reselectingPendingChoiceFromAnotherSurfaceUpdatesFailureOriginWithoutDuplicateRequest() =
        withOptions { fixture, options ->
            val key = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            val gate = CountDownLatch(1)
            fixture.rejectPolicyWrite = 400
            fixture.policyWriteReplyGate = gate
            try {
                options.openCalendar()
                options.awaitCalendar { it.policies.confirmedAt != null }
                options.savePolicy(
                    ComposerTarget(threadId = "chat-a"),
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                withContext(Dispatchers.IO) {
                    assertTrue(fixture.policyWriteReplyStarted.await(10, TimeUnit.SECONDS))
                }
                options.saveDirectoryPolicy(
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                assertEquals(
                    ConnectorPolicyOrigin.Directory(CONNECTOR_CALENDAR),
                    options.state.value.pendingPolicies[key]?.origin,
                )
            } finally {
                gate.countDown()
            }
            val failure =
                withTimeout(10.seconds) {
                    options.state
                        .first { key !in it.pendingPolicies && it.policyFailures.isNotEmpty() }
                        .policyFailures
                        .single()
                }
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
            val primaryKey = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            val secondaryKey = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_SECONDARY)
            options.openCalendar()
            options.awaitCalendar { it.policies.confirmedAt != null }
            fixture.rejectPolicyWrite = 400
            options.saveDirectoryPolicy(
                CONNECTOR_CALENDAR,
                CONNECTOR_CALENDAR_PRIMARY,
                ConnectorAccountPolicyRequestPolicy.DENY,
            )
            withTimeout(10.seconds) {
                options.state.first {
                    primaryKey !in it.pendingPolicies && it.policyFailures.size == 1
                }
            }
            options.invalidate(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            assertTrue(options.state.value.policyFailures.isEmpty())

            // Queue a long retry wait, then invalidate the account (as on disconnect).
            fixture.rejectPolicyWrite = 429
            fixture.policyWriteRetryAfterSeconds = 60
            val retryQueued = CountDownLatch(1)
            fixture.onPolicyWriteReply = { retryQueued.countDown() }
            options.saveDirectoryPolicy(
                CONNECTOR_CALENDAR,
                CONNECTOR_CALENDAR_PRIMARY,
                ConnectorAccountPolicyRequestPolicy.DENY,
                ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = null),
            )
            withContext(Dispatchers.IO) { assertTrue(retryQueued.await(10, TimeUnit.SECONDS)) }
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
            options.saveDirectoryPolicy(
                CONNECTOR_CALENDAR,
                CONNECTOR_CALENDAR_PRIMARY,
                ConnectorAccountPolicyRequestPolicy.DENY,
                ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = null),
            )
            options.saveDirectoryPolicy(
                CONNECTOR_CALENDAR,
                CONNECTOR_CALENDAR_SECONDARY,
                ConnectorAccountPolicyRequestPolicy.DENY,
                ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = null),
            )
            withContext(Dispatchers.IO) {
                assertTrue(secondaryRetryQueued.await(10, TimeUnit.SECONDS))
            }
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
            val primaryKey = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            val secondaryKey = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_SECONDARY)
            val gate = CountDownLatch(1)
            try {
                options.openCalendar()
                options.awaitCalendar { it.policies.confirmedAt != null }
                fixture.rejectPolicyWrite = 400
                options.savePolicy(
                    ComposerTarget(),
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                options.savePolicy(
                    ComposerTarget(),
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_SECONDARY,
                    ConnectorAccountPolicyRequestPolicy.ALLOW_1H,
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
                    withTimeout(10.seconds) {
                        options.state
                            .first {
                                it.details[CONNECTOR_CALENDAR]?.accounts?.failureRound != null
                            }
                            .details[CONNECTOR_CALENDAR]
                            ?.accounts
                            ?.failureRound
                    }
                assertTrue(checkNotNull(accountFailureRound) > secondaryFailure.order)

                fixture.failAccountReads = false
                options.showAccounts(CONNECTOR_CALENDAR, opening = true)
                options.awaitCalendar {
                    it.accounts.data != null && it.policies.confirmedAt != null
                }
                fixture.rejectPolicyWrite = null
                fixture.policyWriteReplyGate = gate
                options.savePolicy(
                    ComposerTarget(),
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.ALLOW_1H,
                )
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

    private suspend fun ChatConnectorOptions.openCalendar() {
        showOverview(opening = true)
        withTimeout(10.seconds) { state.first { it.overview.data != null } }
        showAccounts(CONNECTOR_CALENDAR, opening = true)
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
