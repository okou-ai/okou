package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import ai.okou.android.chat.ComposerTarget
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectorPolicySaveTest {
    @Test
    fun timedChoicesProjectWallClockExpiryAndAdoptServerConfirmation() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val fixedNow = Instant.parse("2026-12-05T10:00:00Z")
            val serverExpiresAt = Instant.parse("2026-12-05T11:05:00Z")
            val wallClock =
                object : Clock {
                    override fun now(): Instant = fixedNow
                }
            val owner = SupervisorJob(coroutineContext.job)
            val options =
                ChatConnectorOptions(
                    fixture.service,
                    CoroutineScope(coroutineContext + owner),
                    { true },
                    TestTimeSource(),
                    wallClock = wallClock,
                ) {
                    throw AssertionError(it)
                }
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
            owner.cancelAndJoin()
        }
    }

    @Test
    fun consecutiveSameAccountSelectionsCoalesceAndSkipIntermediateWrites() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val owner = SupervisorJob(coroutineContext.job)
            val options =
                ChatConnectorOptions(
                    fixture.service,
                    CoroutineScope(coroutineContext + owner),
                    { true },
                    TestTimeSource(),
                ) {
                    throw AssertionError(it)
                }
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
            owner.cancelAndJoin()
        }
    }

    @Test
    fun revertingAfterAnUncertainWriteStillSubmitsFollowUpToConverge() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val owner = SupervisorJob(coroutineContext.job)
            val options =
                ChatConnectorOptions(
                    fixture.service,
                    CoroutineScope(coroutineContext + owner),
                    { true },
                    TestTimeSource(),
                ) {}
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
            owner.cancelAndJoin()
        }
    }

    @Test
    fun safeRetryHonorsRetryAfterAndSettlesAfterThreeAttempts() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val owner = SupervisorJob(coroutineContext.job)
            val options =
                ChatConnectorOptions(
                    fixture.service,
                    CoroutineScope(coroutineContext + owner),
                    { true },
                    TestTimeSource(),
                ) {}
            val key = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            val attempts = AtomicInteger()
            fixture.policyWriteHandler = { _, _ ->
                if (attempts.incrementAndGet() <= 2) {
                    MockResponse().setResponseCode(429).setHeader("Retry-After", "0")
                } else null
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
                withTimeout(10.seconds) { options.state.first { key !in it.pendingPolicies } }
                assertEquals(3, attempts.get())
                assertTrue(options.state.value.policyFailures.isEmpty())
                assertEquals(
                    false,
                    options.state.value.details[CONNECTOR_CALENDAR]
                        ?.policies
                        ?.data
                        ?.get(CONNECTOR_CALENDAR_PRIMARY)
                        ?.enabled,
                )

                // Exhaust all 3 attempts on 429 and verify rollback + single failure receipt.
                fixture.policyWriteHandler = null
                fixture.rejectPolicyWrite = 429
                fixture.policyWriteRetryAfterSeconds = 0
                fixture.policyWriteChoices.clear()
                options.savePolicy(
                    ComposerTarget(threadId = "t-1"),
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.ALLOW_ALWAYS,
                )
                val failure =
                    withTimeout(10.seconds) {
                        options.state
                            .first { key !in it.pendingPolicies && it.policyFailures.isNotEmpty() }
                            .policyFailures
                            .single()
                    }
                assertEquals(3, fixture.policyWriteChoices.size)
                assertEquals(
                    ConnectorPolicyOrigin.Composer("thread:t-1"),
                    failure.value.origin,
                )
                assertEquals(
                    false,
                    options.state.value.details[CONNECTOR_CALENDAR]
                        ?.policies
                        ?.data
                        ?.get(CONNECTOR_CALENDAR_PRIMARY)
                        ?.enabled,
                )
            } finally {
                owner.cancelAndJoin()
            }
        }
    }

    @Test
    fun newerSelectionWakesUpARetryWaitAndSkipsObsoleteRetry() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val owner = SupervisorJob(coroutineContext.job)
            val options =
                ChatConnectorOptions(
                    fixture.service,
                    CoroutineScope(coroutineContext + owner),
                    { true },
                    TestTimeSource(),
                ) {}
            val key = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            val firstRejected = CountDownLatch(1)
            fixture.policyWriteHandler = { _, choice ->
                if (choice == "deny") {
                    firstRejected.countDown()
                    MockResponse().setResponseCode(429).setHeader("Retry-After", "60")
                } else null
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
                    assertTrue(firstRejected.await(10, TimeUnit.SECONDS))
                }
                // Choosing ALLOW_ALWAYS wakes up the 60s retry delay immediately and settles
                // cleanly
                // without sending a redundant request because ALLOW_ALWAYS is already confirmed.
                options.savePolicy(
                    ComposerTarget(),
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.ALLOW_ALWAYS,
                )
                withTimeout(5.seconds) { options.state.first { key !in it.pendingPolicies } }
                assertEquals(
                    listOf(CONNECTOR_CALENDAR_PRIMARY to "deny"),
                    fixture.policyWriteChoices.toList(),
                )
                assertTrue(options.state.value.policyFailures.isEmpty())
            } finally {
                owner.cancelAndJoin()
            }
        }
    }

    @Test
    fun distinctAccountsSaveConcurrentlyWithoutBlockingEachOther() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            fixture.connectCalendarSecondary()
            val owner = SupervisorJob(coroutineContext.job)
            val options =
                ChatConnectorOptions(
                    fixture.service,
                    CoroutineScope(coroutineContext + owner),
                    { true },
                    TestTimeSource(),
                ) {
                    throw AssertionError(it)
                }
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
            owner.cancelAndJoin()
        }
    }

    @Test
    fun connectionFailureRetriesThreeTimesWithDefaultDelayBeforeRollingBack() = runTest {
        ConnectorApiFixture().use { fixture ->
            val owner = SupervisorJob(coroutineContext.job)
            val failures = Channel<Exception>(Channel.UNLIMITED)
            val options =
                ChatConnectorOptions(
                    fixture.service,
                    CoroutineScope(coroutineContext + owner),
                    { true },
                    TestTimeSource(),
                ) {
                    failures.trySend(it)
                }
            val key = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            try {
                val confirmed =
                    ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = null)
                fixture.rejectConnection = true
                options.saveDirectoryPolicy(
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                    confirmed,
                )
                failures.receive()
                assertTrue(key in options.state.value.pendingPolicies)
                assertTrue(options.state.value.policyFailures.isEmpty())

                advanceTimeBy(2_999)
                runCurrent()
                assertTrue(failures.tryReceive().isFailure)

                advanceTimeBy(1)
                runCurrent()
                failures.receive()
                assertTrue(key in options.state.value.pendingPolicies)

                advanceTimeBy(3_000)
                runCurrent()
                failures.receive()
                options.state.first { key !in it.pendingPolicies }
                val failure = options.state.value.policyFailures.single()
                assertEquals(
                    ConnectorPolicyOrigin.Directory(CONNECTOR_CALENDAR),
                    failure.value.origin,
                )
            } finally {
                owner.cancelAndJoin()
            }
        }
    }

    @Test
    fun repeatedCurrentPermanentSelectionIsANoOp() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val owner = SupervisorJob(coroutineContext.job)
            val options =
                ChatConnectorOptions(
                    fixture.service,
                    CoroutineScope(coroutineContext + owner),
                    { true },
                    TestTimeSource(),
                ) {
                    throw AssertionError(it)
                }
            try {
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
            } finally {
                owner.cancelAndJoin()
            }
        }
    }

    @Test
    fun handingOffComposerOriginRoutesPendingAndQueuedFailuresToCreatedChat() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val owner = SupervisorJob(coroutineContext.job)
            val options =
                ChatConnectorOptions(
                    fixture.service,
                    CoroutineScope(coroutineContext + owner),
                    { true },
                    TestTimeSource(),
                ) {}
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
            owner.cancelAndJoin()
        }
    }

    @Test
    fun reselectingPendingChoiceFromAnotherSurfaceUpdatesFailureOriginWithoutDuplicateRequest() =
        runBlocking {
            ConnectorApiFixture().use { fixture ->
                val owner = SupervisorJob(coroutineContext.job)
                val options =
                    ChatConnectorOptions(
                        fixture.service,
                        CoroutineScope(coroutineContext + owner),
                        { true },
                        TestTimeSource(),
                    ) {}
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
                assertEquals(
                    ConnectorPolicyOrigin.Directory(CONNECTOR_CALENDAR),
                    failure.value.origin,
                )
                assertEquals(
                    listOf(CONNECTOR_CALENDAR_PRIMARY to "deny"),
                    fixture.policyWriteChoices.toList(),
                )
                owner.cancelAndJoin()
            }
        }

    @Test
    fun invalidatingAccountOrDiscardingServiceCancelsPendingWritesAndClearsStaleFailures() =
        runBlocking {
            ConnectorApiFixture().use { fixture ->
                fixture.connectCalendarSecondary()
                val owner = SupervisorJob(coroutineContext.job)
                val options =
                    ChatConnectorOptions(
                        fixture.service,
                        CoroutineScope(coroutineContext + owner),
                        { true },
                        TestTimeSource(),
                    ) {}
                val primaryKey = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
                val secondaryKey =
                    ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_SECONDARY)
                try {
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
                    withContext(Dispatchers.IO) {
                        assertTrue(retryQueued.await(10, TimeUnit.SECONDS))
                    }
                    assertTrue(primaryKey in options.state.value.pendingPolicies)

                    options.invalidate(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
                    assertTrue(options.state.value.pendingPolicies.isEmpty())

                    // Service-wide discard cancels pending writes and purges service failures.
                    val secondaryRetryQueued = CountDownLatch(1)
                    fixture.onPolicyWriteReply = { id ->
                        if (id == CONNECTOR_CALENDAR_SECONDARY) secondaryRetryQueued.countDown()
                    }
                    fixture.policyWriteHandler = { id, _ ->
                        if (id == CONNECTOR_CALENDAR_PRIMARY) MockResponse().setResponseCode(400)
                        else null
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
                } finally {
                    owner.cancelAndJoin()
                }
            }
        }

    @Test
    fun newSelectionClearsStaleFailureForSameAccountAndOrdersLaterReadFailuresAfterIt() =
        runBlocking {
            ConnectorApiFixture().use { fixture ->
                fixture.connectCalendarSecondary()
                val owner = SupervisorJob(coroutineContext.job)
                val options =
                    ChatConnectorOptions(
                        fixture.service,
                        CoroutineScope(coroutineContext + owner),
                        { true },
                        TestTimeSource(),
                    ) {}
                val primaryKey = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
                val secondaryKey =
                    ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_SECONDARY)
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
