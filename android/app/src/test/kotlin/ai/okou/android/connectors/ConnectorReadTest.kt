package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import ai.okou.android.chat.ComposerTarget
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
    fun reopeningReusesMemberReadsAndAPolicyReceiptKeepsSiblingExpiry() = runBlocking {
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
                    throw AssertionError(it)
                }
            val chat = ComposerTarget(threadId = "30000000-0000-4000-8000-000000000001")
            val firstRead = CountDownLatch(1)
            val writeReply = CountDownLatch(1)
            val readReply = CountDownLatch(1)
            val policyRead = "/api/connector-account-access/policies" to CONNECTOR_CALENDAR
            try {
                fixture.policyReadReplyGate = firstRead
                options.openCalendar()
                withContext(Dispatchers.IO) {
                    assertTrue(fixture.policyReadReplyStarted.await(10, TimeUnit.SECONDS))
                }
                options.openCalendar()
                options.awaitCalendar { it.accounts.data != null }
                firstRead.countDown()
                val before = options.awaitCalendar { it.policies.confirmedAt != null }
                assertEquals(1, fixture.chatConnectorReads.count { it == policyRead })
                assertTrue(before.policies.data?.get(CONNECTOR_CALENDAR_PRIMARY)?.enabled == true)

                clock += 5.minutes
                fixture.policyWriteReplyGate = writeReply
                options.savePolicy(
                    chat,
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                withContext(Dispatchers.IO) {
                    assertTrue(fixture.policyWriteReplyStarted.await(10, TimeUnit.SECONDS))
                }
                options.openCalendar()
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
                withTimeout(10.seconds) { options.state.first { key !in it.pendingPolicies } }
                options.openCalendar()
                val reused = options.awaitCalendar {
                    it.accounts.data != null && it.policies.confirmedAt != null
                }
                assertEquals(false, reused.policies.data?.get(CONNECTOR_CALENDAR_PRIMARY)?.enabled)
                assertEquals(
                    before.policies.data?.get(CONNECTOR_CALENDAR_SECONDARY),
                    reused.policies.data?.get(CONNECTOR_CALENDAR_SECONDARY),
                )
                assertEquals(1, fixture.chatConnectorReads.count { it == policyRead })
                assertEquals(
                    listOf<String?>(null),
                    fixture.chatConnectorReads
                        .filter { it.first == "/api/connector-account-access" }
                        .map { it.second },
                )
                assertEquals(
                    1,
                    fixture.chatConnectorReads.count {
                        it == ("/api/connector-accounts/connections" to CONNECTOR_CALENDAR)
                    },
                )

                clock += 5.minutes
                fixture.policyReadReplyGate = readReply
                options.openCalendar()
                val partial = options.awaitCalendar { it.accounts.data != null }
                assertEquals(setOf(CONNECTOR_CALENDAR_PRIMARY), partial.policies.data?.keys)
                assertNull(partial.policies.confirmedAt)
                options.showAccounts(CONNECTOR_CALENDAR, opening = true)
                readReply.countDown()
                val refreshed = options.awaitCalendar { it.policies.confirmedAt != null }
                assertEquals(2, refreshed.policies.data?.size)
                assertEquals(2, fixture.chatConnectorReads.count { it == policyRead })
            } finally {
                firstRead.countDown()
                writeReply.countDown()
                readReply.countDown()
                owner.cancelAndJoin()
            }
        }
    }

    @Test
    fun connectingAnAccountReplacesThePendingPolicyRead() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            fixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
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
            val staleReply = CountDownLatch(1)
            fixture.policyReadReplyGate = staleReply
            val ids = setOf(CONNECTOR_CALENDAR_PRIMARY, CONNECTOR_CALENDAR_SECONDARY)
            val policyRead = "/api/connector-account-access/policies" to CONNECTOR_CALENDAR
            try {
                options.openCalendar()
                withContext(Dispatchers.IO) {
                    assertTrue(fixture.policyReadReplyStarted.await(10, TimeUnit.SECONDS))
                }
                fixture.connectCalendarSecondary()
                options.invalidate(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_SECONDARY)
                fixture.policyReadReplyGate = null
                options.openCalendar()
                val accounts = options.awaitCalendar { it.accounts.data != null }.accounts.data
                assertEquals(ids, accounts?.map { it.id }?.toSet())

                staleReply.countDown()
                val policies = options.awaitCalendar { it.policies.confirmedAt != null }.policies
                assertEquals(ids, policies.data?.keys)
                assertEquals(2, fixture.chatConnectorReads.count { it == policyRead })
            } finally {
                staleReply.countDown()
                owner.cancelAndJoin()
            }
        }
    }

    @Test
    fun aRejectedPolicyWriteKeepsTheConfirmedValueAndAccessDenialClearsOnlyTheAffectedPolicy() =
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
                val draft = ComposerTarget()
                val policyRead = "/api/connector-account-access/policies" to CONNECTOR_CALENDAR
                try {
                    options.openCalendar()
                    val original =
                        options.awaitCalendar { it.policies.confirmedAt != null }.policies
                    fixture.rejectPolicyWrite = 400
                    options.savePolicy(
                        draft,
                        CONNECTOR_CALENDAR,
                        CONNECTOR_CALENDAR_PRIMARY,
                        ConnectorAccountPolicyRequestPolicy.DENY,
                    )
                    val firstFailure =
                        withTimeout(10.seconds) {
                            options.state
                                .first { it.policyFailures.isNotEmpty() }
                                .policyFailures
                                .single()
                        }
                    assertEquals(
                        ConnectorPolicyOrigin.Composer(draft.key),
                        firstFailure.value.origin,
                    )
                    assertTrue(options.state.value.pendingPolicies.isEmpty())
                    assertEquals(
                        original,
                        options.state.value.details[CONNECTOR_CALENDAR]?.policies,
                    )
                    options.dismissPolicyFailure(firstFailure)

                    options.openCalendar()
                    val restored = options.awaitCalendar { it.policies.confirmedAt != null }
                    assertEquals(original.data, restored.policies.data)
                    assertEquals(1, fixture.chatConnectorReads.count { it == policyRead })
                    fixture.rejectPolicyWrite = 403
                    options.savePolicy(
                        draft,
                        CONNECTOR_CALENDAR,
                        CONNECTOR_CALENDAR_PRIMARY,
                        ConnectorAccountPolicyRequestPolicy.DENY,
                    )
                    val denied = options.awaitCalendar {
                        it.policies.data?.containsKey(CONNECTOR_CALENDAR_PRIMARY) == false
                    }
                    assertEquals(setOf(CONNECTOR_CALENDAR_SECONDARY), denied.policies.data?.keys)
                    withTimeout(10.seconds) {
                        options.state.first {
                            it.policyFailures.isNotEmpty() && it.pendingPolicies.isEmpty()
                        }
                    }
                    Unit
                } finally {
                    owner.cancelAndJoin()
                }
            }
        }

    @Test
    fun aLostPolicyResponseRechecksOnlyPoliciesOnReentry() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val options = ChatConnectorOptions(fixture.service, this, { true }, TestTimeSource()) {}
            val id = CONNECTOR_CALENDAR_PRIMARY
            options.openCalendar()
            val original = options.awaitCalendar { it.policies.confirmedAt != null }
            val initialReads = fixture.chatConnectorReads.toList()
            fixture.losePolicyReply = true

            options.savePolicy(
                ComposerTarget(),
                CONNECTOR_CALENDAR,
                id,
                ConnectorAccountPolicyRequestPolicy.DENY,
            )
            withTimeout(10.seconds) {
                options.state.first {
                    it.policyFailures.isNotEmpty() && it.pendingPolicies.isEmpty()
                }
            }
            val invalidated = checkNotNull(options.state.value.details[CONNECTOR_CALENDAR])
            assertEquals(original.accounts, invalidated.accounts)
            assertNull(invalidated.policies.confirmedAt)
            assertEquals(original.policies.data?.minus(id), invalidated.policies.data)
            assertEquals(initialReads, fixture.chatConnectorReads.toList())
            options.openCalendar()
            val refreshed = options.awaitCalendar { it.policies.confirmedAt != null }
            assertEquals(false, refreshed.policies.data?.get(id)?.enabled)
            assertEquals(
                initialReads + ("/api/connector-account-access/policies" to CONNECTOR_CALENDAR),
                fixture.chatConnectorReads.toList(),
            )
        }
    }

    @Test
    fun aMissingAccountOnPolicySaveIsRemovedOnReentry() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val options = ChatConnectorOptions(fixture.service, this, { true }, TestTimeSource()) {}
            options.openCalendar()
            options.awaitCalendar { it.policies.confirmedAt != null }
            fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)

            options.savePolicy(
                ComposerTarget(),
                CONNECTOR_CALENDAR,
                CONNECTOR_CALENDAR_PRIMARY,
                ConnectorAccountPolicyRequestPolicy.DENY,
            )
            withTimeout(10.seconds) {
                options.state.first {
                    it.policyFailures.isNotEmpty() && it.pendingPolicies.isEmpty()
                }
            }
            options.openCalendar()
            val detail = options.awaitCalendar {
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
    }

    @Test
    fun openingAccountsWaitsForAnInvalidatedOverview() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val options = ChatConnectorOptions(fixture.service, this, { true }, TestTimeSource()) {}
            val slug = CONNECTOR_CALENDAR
            val accountRead = "/api/connector-accounts/connections" to slug
            options.openCalendar()
            options.awaitCalendar { it.policies.confirmedAt != null }
            val initialReads = fixture.chatConnectorReads.count { it == accountRead }
            val overviewStarted = CountDownLatch(1)
            val reply = CountDownLatch(1)
            fixture.overviewReplyStarted = overviewStarted
            fixture.overviewReplyGate = reply
            fixture.accountsReplyGate = reply
            try {
                fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
                options.invalidate(slug, CONNECTOR_CALENDAR_PRIMARY)
                options.showOverview(opening = false)
                withContext(Dispatchers.IO) {
                    assertTrue(overviewStarted.await(10, TimeUnit.SECONDS))
                }
                options.showAccounts(slug, opening = true)
                yield()
                assertNull(options.state.value.details[slug]?.accounts?.startedAt)
                assertEquals(initialReads, fixture.chatConnectorReads.count { it == accountRead })

                reply.countDown()
                withTimeout(10.seconds) { options.state.first { it.overview.confirmedAt != null } }
                options.showAccounts(slug, opening = false)
                val updated = options.awaitCalendar { it.accounts.data != null }
                assertEquals(
                    listOf(CONNECTOR_CALENDAR_SECONDARY),
                    updated.accounts.data?.map { it.id },
                )
                assertEquals(
                    initialReads + 1,
                    fixture.chatConnectorReads.count { it == accountRead },
                )
            } finally {
                reply.countDown()
            }
        }
    }

    @Test
    fun anUpdatedOverviewRechecksAConflictingCachedPolicy() = runBlocking {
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
                    throw AssertionError(it)
                }
            try {
                options.showOverview(opening = true)
                withTimeout(10.seconds) { options.state.first { it.overview.data != null } }
                clock += 5.minutes
                options.showAccounts(CONNECTOR_CALENDAR, opening = true)
                val id = CONNECTOR_CALENDAR_PRIMARY
                options.awaitCalendar { it.policies.data?.get(id)?.enabled == true }
                fixture.service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    id,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )

                clock += 5.minutes
                options.openCalendar()
                options.awaitCalendar { it.policies.data?.get(id)?.enabled == false }
                assertEquals(2, fixture.chatConnectorReads.count { it.first.endsWith("/policies") })
                assertEquals(
                    1,
                    fixture.chatConnectorReads.count { it.first.endsWith("/connections") },
                )
            } finally {
                owner.cancelAndJoin()
            }
        }
    }

    @Test
    fun anOlderOverviewCannotUndoAConfirmedDirectoryPolicyChange() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val options =
                ChatConnectorOptions(fixture.service, this, { true }, TestTimeSource()) {
                    throw AssertionError(it)
                }
            val started = CountDownLatch(1)
            val reply = CountDownLatch(1)
            val id = CONNECTOR_CALENDAR_PRIMARY
            try {
                fixture.overviewReplyStarted = started
                fixture.overviewReplyGate = reply
                options.showOverview(opening = true)
                withContext(Dispatchers.IO) { assertTrue(started.await(10, TimeUnit.SECONDS)) }
                fixture.overviewReplyGate = null
                options.saveDirectoryPolicy(
                    CONNECTOR_CALENDAR,
                    id,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                val key = ConnectorAccountKey(CONNECTOR_CALENDAR, id)
                withTimeout(10.seconds) { options.state.first { key !in it.pendingPolicies } }
                reply.countDown()
                val services =
                    withTimeout(10.seconds) {
                        options.state.first { it.overview.data != null }.overview.data
                    }
                val calendar = checkNotNull(services).single { it.entry.slug == CONNECTOR_CALENDAR }
                assertFalse(calendar.accounts.single { it.connectionId == id }.enabled)
            } finally {
                reply.countDown()
            }
        }
    }

    @Test
    fun reopeningAfterCacheExpiryReusesThePendingOverviewReadClock() = runBlocking {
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
                    throw AssertionError(it)
                }
            val reply = CountDownLatch(1)
            try {
                options.showOverview(opening = true)
                val confirmed =
                    withTimeout(10.seconds) {
                        options.state.first { it.overview.data != null }.overview
                    }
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
                val renewed =
                    withTimeout(10.seconds) {
                        options.state.first { it.overview.data != null }.overview
                    }
                assertNull(renewed.startedAt)
                assertEquals(2, fixture.chatConnectorReads.size)
            } finally {
                reply.countDown()
                owner.cancelAndJoin()
            }
        }
    }

    @Test
    fun openingAServiceChecksAccountAndPolicyExpiryIndependently() = runBlocking {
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
                    throw AssertionError(it)
                }
            val slug = CONNECTOR_CALENDAR
            // StateFlow can skip startedAt when the response completes before collection resumes.
            val overviewReply = CountDownLatch(1)
            val firstAccountReply = CountDownLatch(1)
            val firstPolicyReply = CountDownLatch(1)
            val secondPolicyReply = CountDownLatch(1)
            fixture.overviewReplyGate = overviewReply
            fixture.accountsReplyGate = firstAccountReply
            fixture.policyReadReplyGate = firstPolicyReply
            val accountRead = "/api/connector-accounts/connections" to slug
            val policyRead = "/api/connector-account-access/policies" to slug

            try {
                options.showOverview(opening = true)
                val pendingOverview =
                    withTimeout(10.seconds) {
                        options.state.first { it.overview.startedAt != null }
                    }
                assertNull(pendingOverview.overview.data)
                overviewReply.countDown()
                withTimeout(10.seconds) { options.state.first { it.overview.data != null } }
                assertNull(options.state.value.overview.startedAt)
                options.showAccounts(slug, opening = true)
                val pendingAccounts = options.awaitCalendar { it.accounts.startedAt != null }
                assertNull(pendingAccounts.accounts.data)
                firstAccountReply.countDown()
                val accountSnapshot = options.awaitCalendar { it.accounts.data != null }.accounts
                assertNull(accountSnapshot.startedAt)
                clock += 1.minutes
                firstPolicyReply.countDown()
                val policySnapshot = options.awaitCalendar { it.policies.data != null }.policies

                clock += 9.minutes
                assertEquals(accountSnapshot, options.state.value.details[slug]?.accounts)
                options.showAccounts(slug, opening = true)
                val refreshingAccounts = options.awaitCalendar { it.accounts.data == null }
                assertEquals(policySnapshot, refreshingAccounts.policies)
                val renewed = options.awaitCalendar { it.accounts.data != null }
                assertEquals(2, fixture.chatConnectorReads.count { it == accountRead })
                assertEquals(1, fixture.chatConnectorReads.count { it == policyRead })

                clock += 1.minutes
                fixture.policyReadReplyGate = secondPolicyReply
                options.showAccounts(slug, opening = true)
                val refreshingPolicies = options.awaitCalendar { it.policies.data == null }
                assertEquals(renewed.accounts, refreshingPolicies.accounts)

                clock += 9.minutes
                options.showAccounts(slug, opening = true)
                assertNull(options.state.value.details[slug]?.accounts?.data)
                options.awaitCalendar { it.accounts.data != null }
                secondPolicyReply.countDown()
                val final = options.awaitCalendar { it.policies.data != null }
                assertNotNull(final.policies.confirmedAt)
                assertTrue(final.policies != policySnapshot)
                assertEquals(3, fixture.chatConnectorReads.count { it == accountRead })
                assertEquals(2, fixture.chatConnectorReads.count { it == policyRead })
            } finally {
                overviewReply.countDown()
                firstAccountReply.countDown()
                firstPolicyReply.countDown()
                secondPolicyReply.countDown()
                owner.cancelAndJoin()
            }
        }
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
    fun serverDelayCanBeLongerOrShorterThanTheDefault() = runTest {
        val attempts = mutableListOf<Long>()
        var result: ConnectorRead<String>? = null
        val read = launch {
            retryConnectorRead(
                read = {
                    attempts += testScheduler.currentTime
                    when (attempts.size) {
                        1 -> throw ApiFailure.Http(429, null, null, 8)
                        2 -> throw ApiFailure.Http(408, null, null, 1)
                        else -> "ready"
                    }
                },
                canRead = { true },
                onError = {},
                publish = { result = it },
            )
        }

        advanceTimeBy(7_999)
        runCurrent()
        assertEquals(listOf(0L), attempts)
        advanceTimeBy(1_001)
        runCurrent()
        read.join()
        assertEquals(listOf(0L, 8_000L, 9_000L), attempts)
        assertEquals(ConnectorRead("ready"), result)
    }

    @Test
    fun cancellingTheRetryWaitStopsAttemptsAndPublication() = runTest {
        var attempts = 0
        var result: ConnectorRead<String>? = null
        val read = launch {
            retryConnectorRead<String>(
                read = {
                    attempts++
                    throw unavailable()
                },
                canRead = { true },
                onError = {},
                publish = { result = it },
            )
        }

        runCurrent()
        read.cancelAndJoin()
        advanceTimeBy(30_000)
        assertEquals(1, attempts)
        assertNull(result)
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

    @Test
    fun retiringTheReadScopeStopsRetriesAndPublication() = runTest {
        var current = true
        var attempts = 0
        var result: ConnectorRead<String>? = null
        val read = launch {
            retryConnectorRead<String>(
                read = {
                    attempts++
                    throw unavailable()
                },
                canRead = { current },
                onError = {},
                publish = { result = it },
            )
        }
        runCurrent()
        current = false
        advanceTimeBy(3_000)
        read.join()
        assertEquals(1, attempts)
        assertNull(result)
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

    private fun unavailable() = ApiFailure.Http(503, null, null, null)
}
