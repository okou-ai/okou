package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectorReadTest {
    @Test
    fun reopeningReusesMemberReadsAndAPolicyReceiptKeepsSiblingExpiry() = withConnectorOptions {
        val chat = "thread:30000000-0000-4000-8000-000000000001"
        val firstRead = latch()
        val writeReply = latch()
        val readReply = latch()
        fixture.policyReadReplyGate = firstRead
        openCalendar()
        awaitLatch(fixture.policyReadReplyStarted)
        openCalendar()
        awaitCalendar { it.accounts.data != null }
        firstRead.countDown()
        val before = awaitCalendar { it.policies.confirmedAt != null }
        assertEquals(1, readCount(POLICY_READ))
        assertTrue(before.policies.data?.get(CONNECTOR_CALENDAR_PRIMARY)?.enabled == true)

        clock += 5.minutes
        fixture.policyWriteReplyGate = writeReply
        denyPrimary(chat)
        awaitLatch(fixture.policyWriteReplyStarted)
        openCalendar()
        val key = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
        assertEquals(
            ConnectorAccountPolicyRequestPolicy.DENY,
            options.state.value.pendingPolicies[key]?.choice,
        )
        assertEquals(
            false,
            options.state.value
                .displayedPolicy(
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    before.policies.data?.get(CONNECTOR_CALENDAR_PRIMARY),
                )
                ?.enabled,
        )
        writeReply.countDown()
        awaitPendingCleared(key)
        openCalendar()
        val reused = awaitCalendar { it.accounts.data != null && it.policies.confirmedAt != null }
        assertEquals(false, reused.policies.data?.get(CONNECTOR_CALENDAR_PRIMARY)?.enabled)
        assertEquals(
            before.policies.data?.get(CONNECTOR_CALENDAR_SECONDARY),
            reused.policies.data?.get(CONNECTOR_CALENDAR_SECONDARY),
        )
        assertEquals(1, readCount(POLICY_READ))
        assertEquals(
            listOf<String?>(null),
            fixture.chatConnectorReads
                .filter { it.first == "/api/connector-account-access" }
                .map { it.second },
        )
        assertEquals(1, readCount(ACCOUNT_READ))

        clock += 5.minutes
        fixture.policyReadReplyGate = readReply
        openCalendar()
        val partial = awaitCalendar { it.accounts.data != null }
        assertEquals(setOf(CONNECTOR_CALENDAR_PRIMARY), partial.policies.data?.keys)
        assertNull(partial.policies.confirmedAt)
        options.showAccounts(CONNECTOR_CALENDAR, opening = true)
        readReply.countDown()
        val refreshed = awaitCalendar { it.policies.confirmedAt != null }
        assertEquals(2, refreshed.policies.data?.size)
        assertEquals(2, readCount(POLICY_READ))
    }

    @Test
    fun connectingAnAccountReplacesThePendingPolicyRead() = withConnectorOptions {
        fixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
        val staleReply = latch()
        fixture.policyReadReplyGate = staleReply
        val ids = setOf(CONNECTOR_CALENDAR_PRIMARY, CONNECTOR_CALENDAR_SECONDARY)
        openCalendar()
        awaitLatch(fixture.policyReadReplyStarted)
        fixture.connectCalendarSecondary()
        options.invalidate(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_SECONDARY)
        fixture.policyReadReplyGate = null
        openCalendar()
        val accounts = awaitCalendar { it.accounts.data != null }.accounts.data
        assertEquals(ids, accounts?.map { it.id }?.toSet())

        staleReply.countDown()
        val policies = awaitCalendar { it.policies.confirmedAt != null }.policies
        assertEquals(ids, policies.data?.keys)
        assertEquals(2, readCount(POLICY_READ))
    }

    @Test
    fun aRejectedPolicyWriteKeepsTheConfirmedValueAndAccessDenialClearsOnlyTheAffectedPolicy() =
        withConnectorOptions(onError = {}) {
            val draft = "draft"
            openCalendar()
            val original = awaitCalendar { it.policies.confirmedAt != null }.policies
            fixture.rejectPolicyWrite = 400
            denyPrimary(draft)
            val firstFailure =
                withTimeout(10.seconds) {
                    options.state.first { it.policyFailures.isNotEmpty() }.policyFailures.single()
                }
            assertEquals(ConnectorPolicyOrigin.Composer(draft), firstFailure.value.origin)
            assertTrue(options.state.value.pendingPolicies.isEmpty())
            assertEquals(original, options.state.value.details[CONNECTOR_CALENDAR]?.policies)
            options.dismissPolicyFailure(firstFailure)

            openCalendar()
            val restored = awaitCalendar { it.policies.confirmedAt != null }
            assertEquals(original.data, restored.policies.data)
            assertEquals(1, readCount(POLICY_READ))
            fixture.rejectPolicyWrite = 403
            denyPrimary(draft)
            val denied = awaitCalendar {
                it.policies.data?.containsKey(CONNECTOR_CALENDAR_PRIMARY) == false
            }
            assertEquals(setOf(CONNECTOR_CALENDAR_SECONDARY), denied.policies.data?.keys)
            awaitPolicyFailureSettled()
        }

    @Test
    fun aLostPolicyResponseRechecksOnlyPoliciesOnReentry() =
        withConnectorOptions(onError = {}) {
            val id = CONNECTOR_CALENDAR_PRIMARY
            openCalendar()
            val original = awaitCalendar { it.policies.confirmedAt != null }
            val initialReads = fixture.chatConnectorReads.toList()
            fixture.losePolicyReply = true

            denyPrimary("draft")
            awaitPolicyFailureSettled()
            val invalidated = checkNotNull(options.state.value.details[CONNECTOR_CALENDAR])
            assertEquals(original.accounts, invalidated.accounts)
            assertNull(invalidated.policies.confirmedAt)
            assertEquals(original.policies.data?.minus(id), invalidated.policies.data)
            assertEquals(initialReads, fixture.chatConnectorReads.toList())
            openCalendar()
            val refreshed = awaitCalendar { it.policies.confirmedAt != null }
            assertEquals(false, refreshed.policies.data?.get(id)?.enabled)
            assertEquals(initialReads + POLICY_READ, fixture.chatConnectorReads.toList())
        }

    @Test
    fun aMissingAccountOnPolicySaveIsRemovedOnReentry() =
        withConnectorOptions(onError = {}) {
            openCalendar()
            awaitCalendar { it.policies.confirmedAt != null }
            fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)

            denyPrimary("draft")
            awaitPolicyFailureSettled()
            openCalendar()
            val detail = awaitCalendar {
                it.accounts.data != null && it.policies.confirmedAt != null
            }
            val summary =
                checkNotNull(options.state.value.overview.data).single {
                    it.entry.slug == CONNECTOR_CALENDAR
                }
            assertEquals(
                listOf(CONNECTOR_CALENDAR_SECONDARY),
                summary.accounts.map { it.connectionId },
            )
            assertEquals(listOf(CONNECTOR_CALENDAR_SECONDARY), detail.accounts.data?.map { it.id })
            assertEquals(setOf(CONNECTOR_CALENDAR_SECONDARY), detail.policies.data?.keys)
        }

    @Test
    fun openingAccountsWaitsForAnInvalidatedOverview() =
        withConnectorOptions(onError = {}) {
            val slug = CONNECTOR_CALENDAR
            openCalendar()
            awaitCalendar { it.policies.confirmedAt != null }
            val initialReads = readCount(ACCOUNT_READ)
            val overviewStarted = latch()
            val reply = latch()
            fixture.overviewReplyStarted = overviewStarted
            fixture.overviewReplyGate = reply
            fixture.accountsReplyGate = reply
            fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
            options.invalidate(slug, CONNECTOR_CALENDAR_PRIMARY)
            options.showOverview(opening = false)
            awaitLatch(overviewStarted)
            options.showAccounts(slug, opening = true)
            yield()
            assertNull(options.state.value.details[slug]?.accounts?.startedAt)
            assertEquals(initialReads, readCount(ACCOUNT_READ))

            reply.countDown()
            withTimeout(10.seconds) { options.state.first { it.overview.confirmedAt != null } }
            options.showAccounts(slug, opening = false)
            val updated = awaitCalendar { it.accounts.data != null }
            assertEquals(listOf(CONNECTOR_CALENDAR_SECONDARY), updated.accounts.data?.map { it.id })
            assertEquals(initialReads + 1, readCount(ACCOUNT_READ))
        }

    @Test
    fun anUpdatedOverviewRechecksAConflictingCachedPolicy() = withConnectorOptions {
        options.showOverview(opening = true)
        awaitOverviewData()
        clock += 5.minutes
        options.showAccounts(CONNECTOR_CALENDAR, opening = true)
        val id = CONNECTOR_CALENDAR_PRIMARY
        awaitCalendar { it.policies.data?.get(id)?.enabled == true }
        fixture.service.setAccountPolicy(
            CONNECTOR_CALENDAR,
            id,
            ConnectorAccountPolicyRequestPolicy.DENY,
        )

        clock += 5.minutes
        openCalendar()
        awaitCalendar { it.policies.data?.get(id)?.enabled == false }
        assertEquals(2, fixture.chatConnectorReads.count { it.first.endsWith("/policies") })
        assertEquals(1, fixture.chatConnectorReads.count { it.first.endsWith("/connections") })
    }

    @Test
    fun anOlderOverviewCannotUndoAConfirmedDirectoryPolicyChange() = withConnectorOptions {
        val started = latch()
        val reply = latch()
        val id = CONNECTOR_CALENDAR_PRIMARY
        fixture.overviewReplyStarted = started
        fixture.overviewReplyGate = reply
        options.showOverview(opening = true)
        awaitLatch(started)
        fixture.overviewReplyGate = null
        options.saveDirectoryPolicy(
            CONNECTOR_CALENDAR,
            id,
            ConnectorAccountPolicyRequestPolicy.DENY,
        )
        awaitPendingCleared(ConnectorAccountKey(CONNECTOR_CALENDAR, id))
        reply.countDown()
        val services = awaitOverviewData().data
        val calendar = checkNotNull(services).single { it.entry.slug == CONNECTOR_CALENDAR }
        assertFalse(calendar.accounts.single { it.connectionId == id }.enabled)
    }

    @Test
    fun reopeningAfterCacheExpiryReusesThePendingOverviewReadClock() = withConnectorOptions {
        val reply = latch()
        options.showOverview(opening = true)
        val confirmed = awaitOverviewData()
        clock += 9.minutes
        fixture.overviewReplyGate = reply
        options.showOverview(opening = true)
        assertEquals(confirmed, options.state.value.overview)

        clock += 1.minutes
        options.showOverview(opening = true)
        val pending =
            withTimeout(10.seconds) {
                options.state.first { it.overview.startedAt != null }.overview
            }
        assertNull(pending.data)
        clock += 1.minutes
        options.showOverview(opening = true)
        assertEquals(pending, options.state.value.overview)
        assertEquals(1.minutes, pending.startedAt?.elapsedNow())
        reply.countDown()
        val renewed = awaitOverviewData()
        assertNull(renewed.startedAt)
        assertEquals(2, fixture.chatConnectorReads.size)
    }

    @Test
    fun openingAServiceChecksAccountAndPolicyExpiryIndependently() = withConnectorOptions {
        val slug = CONNECTOR_CALENDAR
        // StateFlow can skip startedAt when the response completes before collection resumes.
        val overviewReply = latch()
        val firstAccountReply = latch()
        val firstPolicyReply = latch()
        val secondPolicyReply = latch()
        fixture.overviewReplyGate = overviewReply
        fixture.accountsReplyGate = firstAccountReply
        fixture.policyReadReplyGate = firstPolicyReply

        options.showOverview(opening = true)
        val pendingOverview =
            withTimeout(10.seconds) { options.state.first { it.overview.startedAt != null } }
        assertNull(pendingOverview.overview.data)
        overviewReply.countDown()
        awaitOverviewData()
        assertNull(options.state.value.overview.startedAt)
        options.showAccounts(slug, opening = true)
        val pendingAccounts = awaitCalendar { it.accounts.startedAt != null }
        assertNull(pendingAccounts.accounts.data)
        firstAccountReply.countDown()
        val accountSnapshot = awaitCalendar { it.accounts.data != null }.accounts
        assertNull(accountSnapshot.startedAt)
        clock += 1.minutes
        firstPolicyReply.countDown()
        val policySnapshot = awaitCalendar { it.policies.data != null }.policies

        clock += 9.minutes
        assertEquals(accountSnapshot, options.state.value.details[slug]?.accounts)
        options.showAccounts(slug, opening = true)
        val refreshingAccounts = awaitCalendar { it.accounts.data == null }
        assertEquals(policySnapshot, refreshingAccounts.policies)
        val renewed = awaitCalendar { it.accounts.data != null }
        assertEquals(2, readCount(ACCOUNT_READ))
        assertEquals(1, readCount(POLICY_READ))

        clock += 1.minutes
        fixture.policyReadReplyGate = secondPolicyReply
        options.showAccounts(slug, opening = true)
        val refreshingPolicies = awaitCalendar { it.policies.data == null }
        assertEquals(renewed.accounts, refreshingPolicies.accounts)

        clock += 9.minutes
        options.showAccounts(slug, opening = true)
        assertNull(options.state.value.details[slug]?.accounts?.data)
        awaitCalendar { it.accounts.data != null }
        secondPolicyReply.countDown()
        val final = awaitCalendar { it.policies.data != null }
        assertNotNull(final.policies.confirmedAt)
        assertTrue(final.policies != policySnapshot)
        assertEquals(3, readCount(ACCOUNT_READ))
        assertEquals(2, readCount(POLICY_READ))
    }

    @Test
    fun theThirdFailureEndsTheReadAndKeepsConfirmedEmptyContent() = runTest {
        var attempts = 0
        var state = ConnectorRead(emptyList<String>())
        val read = launch {
            retryConnectorRead<List<String>>(
                read = {
                    attempts++
                    throw unavailable()
                },
                canRead = { true },
                onError = {},
                publish = { state = it.retaining(state) },
            )
        }

        runCurrent()
        assertEquals(1, attempts)
        advanceTimeBy(2_999)
        runCurrent()
        assertEquals(1, attempts)
        assertNull(state.failure)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, attempts)
        assertNull(state.failure)
        advanceTimeBy(3_000)
        runCurrent()
        read.join()
        assertEquals(3, attempts)
        assertEquals(ConnectorRead(emptyList<String>(), ConnectorReadFailure.Sustained), state)
        advanceTimeBy(60_000)
        assertEquals(3, attempts)
    }

    @Test
    fun connectionFailureAndResponseTimeoutShowDifferentFeedback() = runTest {
        val cases =
            listOf(
                ConnectException() to ConnectorReadFailure.Network,
                SocketTimeoutException() to ConnectorReadFailure.Sustained,
            )
        for ((cause, expected) in cases) {
            val failure = ApiFailure.Network(cause)
            val published = mutableListOf<ConnectorRead<String>>()
            retryConnectorRead<String>(
                read = { throw failure },
                canRead = { true },
                onError = {},
                publish = { published += it },
            )
            assertEquals(listOf(ConnectorRead<String>(failure = expected)), published)
        }
    }

    @Test
    fun aPendingThirdReadDoesNotCountAsAFailure() = runTest {
        val thirdRead = CompletableDeferred<Unit>()
        var attempts = 0
        var state = ConnectorRead<List<String>>()
        val read = launch {
            withConnectorReadClock(TestTimeSource(), update = { state = it(state) }) {
                retryConnectorRead<List<String>>(
                    read = {
                        if (++attempts == 3) thirdRead.await()
                        throw unavailable()
                    },
                    canRead = { true },
                    onError = {},
                    publish = { state = it },
                )
            }
        }
        runCurrent()
        val startedAt = checkNotNull(state.startedAt)
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(3, attempts)
        assertNull(state.failure)
        assertTrue(state.startedAt === startedAt)

        thirdRead.complete(Unit)
        runCurrent()
        assertEquals(ConnectorReadFailure.Sustained, state.failure)
        assertNull(state.startedAt)
        read.join()
        advanceTimeBy(60_000)
        assertEquals(3, attempts)
    }

    @Test
    fun authorizationAndIncompatibleResponsesAreTerminal() = runTest {
        val failures =
            listOf(
                ApiFailure.Http(401, null, null, 8) to ConnectorReadFailure.Sustained,
                ApiFailure.Http(403, null, null, 8) to ConnectorReadFailure.Unavailable,
                ApiFailure.Http(404, null, null, 8) to ConnectorReadFailure.Unavailable,
                ApiFailure.IncompatibleResponse() to ConnectorReadFailure.Sustained,
            )
        for ((failure, expected) in failures) {
            val startedAt = testScheduler.currentTime
            val reported = mutableListOf<Exception>()
            val published = mutableListOf<ConnectorRead<String>>()
            retryConnectorRead<String>(
                read = { throw failure },
                canRead = { true },
                onError = { reported += it },
                publish = { published += it },
            )
            assertEquals(listOf(failure), reported)
            assertEquals(listOf(ConnectorRead<String>(failure = expected)), published)
            assertEquals(startedAt, testScheduler.currentTime)
        }
    }

    private fun withConnectorOptions(
        onError: (Exception) -> Unit = { throw AssertionError(it) },
        block: suspend ConnectorHarness.() -> Unit,
    ) = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val clock = TestTimeSource()
            val owner = SupervisorJob(coroutineContext.job)
            val options =
                ChatConnectorOptions(
                    fixture.service,
                    CoroutineScope(coroutineContext + owner),
                    { true },
                    clock,
                ) {
                    onError(it)
                }
            val harness = ConnectorHarness(fixture, options, clock)
            try {
                harness.block()
            } finally {
                harness.releaseLatches()
                owner.cancelAndJoin()
            }
        }
    }

    private class ConnectorHarness(
        val fixture: ConnectorApiFixture,
        val options: ChatConnectorOptions,
        val clock: TestTimeSource,
    ) {
        private val latches = mutableListOf<CountDownLatch>()

        fun latch(): CountDownLatch = CountDownLatch(1).also { latches += it }

        fun releaseLatches() {
            latches.forEach(CountDownLatch::countDown)
        }

        suspend fun awaitLatch(latch: CountDownLatch) {
            withContext(Dispatchers.IO) { assertTrue(latch.await(10, TimeUnit.SECONDS)) }
        }

        suspend fun openCalendar() {
            options.showOverview(opening = true)
            awaitOverviewData()
            options.showAccounts(CONNECTOR_CALENDAR, opening = true)
        }

        suspend fun awaitOverviewData() =
            withTimeout(10.seconds) { options.state.first { it.overview.data != null }.overview }

        suspend fun awaitPendingCleared(key: ConnectorAccountKey) {
            withTimeout(10.seconds) { options.state.first { key !in it.pendingPolicies } }
        }

        suspend fun awaitPolicyFailureSettled() {
            withTimeout(10.seconds) {
                options.state.first {
                    it.policyFailures.isNotEmpty() && it.pendingPolicies.isEmpty()
                }
            }
        }

        suspend fun awaitCalendar(
            predicate: (ChatConnectorDetails) -> Boolean,
        ): ChatConnectorDetails =
            withTimeout(10.seconds) {
                options.state
                    .first { it.details[CONNECTOR_CALENDAR]?.let(predicate) == true }
                    .details
                    .getValue(CONNECTOR_CALENDAR)
            }

        fun denyPrimary(origin: String) {
            options.savePolicy(
                origin,
                CONNECTOR_CALENDAR,
                CONNECTOR_CALENDAR_PRIMARY,
                ConnectorAccountPolicyRequestPolicy.DENY,
            )
        }

        fun readCount(read: Pair<String, String>) = fixture.chatConnectorReads.count { it == read }
    }

    private fun unavailable() = ApiFailure.Http(503, null, null, null)

    private companion object {
        val ACCOUNT_READ = "/api/connector-accounts/connections" to CONNECTOR_CALENDAR
        val POLICY_READ = "/api/connector-account-access/policies" to CONNECTOR_CALENDAR
    }
}
