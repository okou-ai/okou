package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.ConnectorApiFixture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConnectorReadTimingAndCacheTest : ConnectorModelTestFixture() {
    @Test
    fun sameTickConnectorModelReadsProduceDistinctStartedAtMarks() {
        val clock = TestTimeSource()
        withModel(CONNECTOR_CALENDAR, clock = clock) { fixture, model ->
            model.await { it.browse.data != null && it.connected.data != null }

            val firstDiscoveryGate = CountDownLatch(1)
            val firstOverviewGate = CountDownLatch(1)
            val secondDiscoveryGate = CountDownLatch(1)
            val secondOverviewGate = CountDownLatch(1)
            try {
                fixture.discoveryGate = firstDiscoveryGate
                fixture.overviewReplyGate = firstOverviewGate
                model.setOpen(false)
                model.setOpen(true)
                val first = model.await {
                    it.browse.startedAt != null && it.connected.startedAt != null
                }
                val firstBrowse = checkNotNull(first.browse.startedAt)
                val firstConnected = checkNotNull(first.connected.startedAt)

                fixture.discoveryGate = secondDiscoveryGate
                fixture.overviewReplyGate = secondOverviewGate
                model.setOpen(false)
                firstDiscoveryGate.countDown()
                firstOverviewGate.countDown()
                model.setOpen(true)
                val second = model.await {
                    it.browse.startedAt != null &&
                        it.browse.startedAt !== firstBrowse &&
                        it.connected.startedAt != null &&
                        it.connected.startedAt !== firstConnected
                }
                val secondBrowse = checkNotNull(second.browse.startedAt)
                val secondConnected = checkNotNull(second.connected.startedAt)
                assertNotSame(firstBrowse, secondBrowse)
                assertNotEquals(firstBrowse, secondBrowse)
                assertNotSame(firstConnected, secondConnected)
                assertNotEquals(firstConnected, secondConnected)

                val emailFilter = ConnectorBrowseFilter(null, "email")
                model.setFilter(emailFilter)
                val firstMatch =
                    checkNotNull(
                        model
                            .await { it.matches?.entries?.startedAt != null }
                            .matches
                            ?.entries
                            ?.startedAt,
                    )
                model.setFilter(null)
                model.setFilter(emailFilter)
                val secondMatch =
                    checkNotNull(
                        model
                            .await {
                                val mark = it.matches?.entries?.startedAt
                                mark != null && mark !== firstMatch
                            }
                            .matches
                            ?.entries
                            ?.startedAt,
                    )
                assertNotSame(firstMatch, secondMatch)
                assertNotEquals(firstMatch, secondMatch)
            } finally {
                firstDiscoveryGate.countDown()
                firstOverviewGate.countDown()
                secondDiscoveryGate.countDown()
                secondOverviewGate.countDown()
            }
        }
    }

    @Test
    fun chatConnectorPolicyReadRecordsUniqueStartedAtAcrossSameTickReentry() = runBlocking {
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
            val firstGate = CountDownLatch(1)
            val secondGate = CountDownLatch(1)
            try {
                fixture.policyReadReplyGate = firstGate
                options.openOverview()
                options.showAccounts(CONNECTOR_CALENDAR, opening = true)
                val firstStarted =
                    withTimeout(10.seconds) {
                        checkNotNull(
                            options.state
                                .first {
                                    it.details[CONNECTOR_CALENDAR]?.policies?.startedAt != null
                                }
                                .details[CONNECTOR_CALENDAR]
                                ?.policies
                                ?.startedAt,
                        )
                    }
                withContext(Dispatchers.IO) {
                    assertTrue(fixture.policyReadReplyStarted.await(10, TimeUnit.SECONDS))
                }

                fixture.policyReadReplyGate = secondGate
                options.invalidate(CONNECTOR_CALENDAR)
                firstGate.countDown()
                options.openOverview()
                options.showAccounts(CONNECTOR_CALENDAR, opening = true)
                val secondStarted =
                    withTimeout(10.seconds) {
                        checkNotNull(
                            options.state
                                .first {
                                    val mark = it.details[CONNECTOR_CALENDAR]?.policies?.startedAt
                                    mark != null && mark !== firstStarted
                                }
                                .details[CONNECTOR_CALENDAR]
                                ?.policies
                                ?.startedAt,
                        )
                    }
                assertNotSame(firstStarted, secondStarted)
                assertNotEquals(firstStarted, secondStarted)

                secondGate.countDown()
                val settled =
                    withTimeout(10.seconds) {
                        checkNotNull(
                            options.state
                                .first {
                                    val policies = it.details[CONNECTOR_CALENDAR]?.policies
                                    policies?.confirmedAt != null && policies.startedAt == null
                                }
                                .details[CONNECTOR_CALENDAR]
                                ?.policies,
                        )
                    }
                assertNotNull(settled.data?.get(CONNECTOR_CALENDAR_PRIMARY))
                assertNull(settled.startedAt)
            } finally {
                firstGate.countDown()
                secondGate.countDown()
                owner.cancel()
            }
        }
    }

    @Test
    fun chatConnectorRecentPoliciesEnforcesLruCapacityOnInjectedClock() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val extraSlugs =
                listOf(
                    "gmail",
                    "google-drive",
                    "meetings-scheduling-0",
                    "meetings-scheduling-1",
                    "meetings-scheduling-2",
                    "email-0",
                    "email-1",
                )
            extraSlugs.forEachIndexed { index, slug ->
                fixture.addAccount(slug, "90000000-0000-4000-8000-00000000000$index")
            }
            val slugs = listOf(CONNECTOR_CALENDAR, "slack") + extraSlugs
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
            fun policyReads(slug: String) =
                fixture.chatConnectorReads.count {
                    it == ("/api/connector-account-access/policies" to slug)
                }
            suspend fun loadPolicies(slug: String) {
                options.openOverview()
                options.showAccounts(slug, opening = true)
                withTimeout(10.seconds) {
                    options.state.first { it.details[slug]?.policies?.confirmedAt != null }
                }
            }
            try {
                // Fill the 8-entry LRU cache with slugs[0..7].
                for (slug in slugs.take(8)) {
                    loadPolicies(slug)
                    assertEquals(1, policyReads(slug))
                }

                // Touch slugs[0] via cache hit so slugs[1] ("slack") becomes the oldest entry.
                options.invalidate(slugs[0])
                loadPolicies(slugs[0])
                assertEquals(1, policyReads(slugs[0]))

                // Inserting the 9th slug evicts slugs[1] while retaining slugs[0].
                loadPolicies(slugs[8])
                assertEquals(1, policyReads(slugs[8]))

                options.invalidate(slugs[0])
                loadPolicies(slugs[0])
                assertEquals(1, policyReads(slugs[0]))

                options.invalidate(slugs[1])
                loadPolicies(slugs[1])
                assertEquals(2, policyReads(slugs[1]))

                // Advancing past 10 minutes expires cached entries on the injected clock.
                clock += 10.minutes
                options.invalidate(slugs[0])
                loadPolicies(slugs[0])
                assertEquals(2, policyReads(slugs[0]))
            } finally {
                owner.cancel()
            }
        }
    }
}
