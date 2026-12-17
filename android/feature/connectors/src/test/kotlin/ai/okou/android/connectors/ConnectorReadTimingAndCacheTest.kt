package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_SLACK_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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
internal class ConnectorReadTimingAndCacheTest : ConnectorModelTestFixture() {
    @Test
    fun directoryPolicyDenialKeepsReadableAccountsInBothSurfaces() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val picker = model.chatOptions
            picker.openOverview()
            picker.showAccounts(CONNECTOR_CALENDAR, opening = true)
            val pickerAccounts =
                withTimeout(10.seconds) {
                    picker.state
                        .first {
                            it.details[CONNECTOR_CALENDAR]?.policies?.confirmedAt != null
                        }
                        .details
                        .getValue(CONNECTOR_CALENDAR)
                        .accounts
                }
            val ids = checkNotNull(pickerAccounts.data).map { it.id }
            assertTrue(CONNECTOR_CALENDAR_PRIMARY in ids)
            fixture.denyPolicyReads = true
            model.pause()
            model.resume()
            val settled = model.await { state ->
                state.accounts.failure == ConnectorReadFailure.Unavailable ||
                    state.accounts.data?.all { it.policy == null } == true
            }
            assertEquals(ids, settled.selectedAccountContent?.map { it.id })
            val pickerDetail = checkNotNull(picker.state.value.details[CONNECTOR_CALENDAR])
            assertEquals(pickerAccounts, pickerDetail.accounts)
            assertNull(pickerDetail.policies.data)
            assertEquals(ConnectorReadFailure.Unavailable, pickerDetail.policies.failure)

            fixture.denyPolicyReads = false
            picker.showAccounts(CONNECTOR_CALENDAR, opening = true)
            withTimeout(10.seconds) {
                picker.state.first { it.details[CONNECTOR_CALENDAR]?.policies?.confirmedAt != null }
            }
        }

    @Test
    fun anOlderDirectoryOverviewCannotRestoreDeniedServiceAccounts() =
        withModel("slack") { fixture, model ->
            val picker = model.chatOptions
            picker.openOverview()
            model.await { it.connected.data?.containsKey(CONNECTOR_CALENDAR) == true }
            val captured = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                fixture.overviewReplyStarted = captured
                fixture.overviewReplyGate = release
                model.enterDirectoryTab(connected = true)
                assertTrue(withContext(Dispatchers.IO) { captured.await(10, TimeUnit.SECONDS) })
                fixture.denyAccountReads = true
                picker.showAccounts(CONNECTOR_CALENDAR, opening = true)
                withTimeout(10.seconds) {
                    picker.state.first {
                        it.details[CONNECTOR_CALENDAR]?.accounts?.failure ==
                            ConnectorReadFailure.Unavailable
                    }
                }
                assertNull(model.uiState.value.connected.data?.get(CONNECTOR_CALENDAR))
                release.countDown()
                val overview = model.await { it.connected.startedAt == null }.connected.data
                assertNull(overview?.get(CONNECTOR_CALENDAR))
                assertNotNull(overview?.get("slack"))
            } finally {
                release.countDown()
            }
        }

    @Test
    fun overviewDenialEvictsCachedServiceAccountsInsteadOfResurfacingStaleCache() {
        val clock = TestTimeSource()
        withModel(CONNECTOR_CALENDAR, clock = clock) { fixture, model ->
            assertEquals(2, model.uiState.value.selectedAccountContent?.size)
            val picker = model.chatOptions
            picker.openOverview()
            picker.showAccounts(CONNECTOR_CALENDAR, opening = true)
            withTimeout(10.seconds) {
                picker.state.first {
                    it.details[CONNECTOR_CALENDAR]?.policies?.confirmedAt != null
                }
            }

            // Populate recentServices[CONNECTOR_CALENDAR] by switching to slack.
            model.select("slack")
            model.await { it.detail.data?.entry?.slug == "slack" && it.accounts.data != null }

            // Revoke overview access (403) while holding individual account reads and an in-flight
            // picker policy write behind gates.
            val accountsGate = CountDownLatch(1)
            val policyGate = CountDownLatch(1)
            try {
                fixture.policyWriteReplyGate = policyGate
                picker.saveDirectoryPolicy(
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                assertTrue(
                    withContext(Dispatchers.IO) {
                        fixture.policyWriteReplyStarted.await(10, TimeUnit.SECONDS)
                    },
                )
                assertFalse(picker.state.value.pendingPolicies.isEmpty())
                val revisionBefore403 = picker.state.value.revision

                fixture.rejectOverviewStatus = 403
                fixture.accountsReplyGate = accountsGate
                model.pause()
                model.resume()
                model.await { it.connected.failure == ConnectorReadFailure.Unavailable }

                // Directory overview 403 also evicts shared picker overview, accounts, policies,
                // and cancels pending policy writes without bumping revision into a 403 re-poll.
                assertNull(picker.state.value.overview.data)
                assertEquals(ConnectorReadFailure.Unavailable, picker.state.value.overview.failure)
                assertTrue(picker.state.value.details.isEmpty())
                assertTrue(picker.state.value.pendingPolicies.isEmpty())
                assertTrue(picker.state.value.policyFailures.isEmpty())
                assertEquals(revisionBefore403, picker.state.value.revision)

                // Re-selecting calendar must not surface revoked cachedAccounts while reloading.
                model.select(CONNECTOR_CALENDAR)
                assertNull(model.uiState.value.selectedAccountContent)
                assertNull(model.uiState.value.cachedAccounts)

                // Recovering overview access must not leave a sticky accounts Unavailable cache.
                model.select("slack")
                fixture.rejectOverviewStatus = null
                model.pause()
                model.resume()
                model.await { it.connected.data?.get(CONNECTOR_CALENDAR)?.accounts?.size == 2 }
                model.select(CONNECTOR_CALENDAR)
                assertEquals(2, model.uiState.value.selectedAccountContent?.size)
            } finally {
                fixture.policyWriteReplyGate = null
                policyGate.countDown()
                accountsGate.countDown()
            }
            model.await { it.accounts.data?.size == 2 }

            // Conversely, a 403 observed from the chat picker evicts ConnectorModel caches too,
            // and cancels an already-started ConnectorModel accounts read that fetched policies
            // before revocation.
            model.select("slack")
            model.await { it.detail.data?.entry?.slug == "slack" && it.accounts.data != null }
            picker.openOverview()
            picker.showAccounts("slack", opening = true)
            withTimeout(10.seconds) {
                picker.state.first {
                    it.details["slack"]?.accounts?.confirmedAt != null &&
                        it.details["slack"]?.policies?.confirmedAt != null
                }
            }
            val slackAccountsGate = CountDownLatch(1)
            try {
                fixture.accountsReplyGate = slackAccountsGate
                model.pause()
                model.resume()
                withTimeout(10.seconds) {
                    model.uiState.first { it.accounts.startedAt != null }
                }
                // Release the accounts gate for subsequent picker reads after ConnectorModel's
                // in-flight accounts read has started, then trigger a 403 on picker policies.
                model.setOpen(false)
                fixture.accountsReplyGate = null
                slackAccountsGate.countDown()
                fixture.denyPolicyReads = true
                clock += 10.minutes
                picker.showAccounts("slack", opening = false)
                withTimeout(10.seconds) {
                    picker.state.first {
                        it.details["slack"]?.policies?.failure == ConnectorReadFailure.Unavailable
                    }
                }
            } finally {
                fixture.accountsReplyGate = null
                slackAccountsGate.countDown()
            }
            assertTrue(
                model.uiState.value.accountsFor("slack").all { account -> account.policy == null },
            )
            assertNull(model.uiState.value.accounts.confirmedAt)
            fixture.denyPolicyReads = false

            fixture.denyAccountReads = true
            picker.showAccounts(CONNECTOR_CALENDAR, opening = true)
            withTimeout(10.seconds) {
                picker.state.first {
                    it.details[CONNECTOR_CALENDAR]?.accounts?.failure ==
                        ConnectorReadFailure.Unavailable
                }
            }
            assertNull(model.uiState.value.connected.data?.get(CONNECTOR_CALENDAR))

            fixture.denyAccountReads = false
            fixture.rejectOverviewStatus = 403
            clock += 10.minutes
            picker.showOverview(opening = false)
            withTimeout(10.seconds) {
                picker.state.first { it.overview.failure == ConnectorReadFailure.Unavailable }
            }
            assertNull(model.uiState.value.connected.data)
            assertEquals(
                ConnectorReadFailure.Unavailable,
                model.uiState.value.connected.failure,
            )
            assertNull(model.uiState.value.cachedAccounts)
        }
    }

    @Test
    fun unauthorizedReadsEvictConnectorAndPolicySnapshots() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
                Dispatchers.setMain(main)
                try {
                    withContext(main) {
                        val clock = TestTimeSource()
                        val store = ViewModelStore()
                        var isAuthorized = true
                        val firstSessionFailure = CompletableDeferred<Exception>()
                        val model =
                            ViewModelProvider.create(
                                    store,
                                    viewModelFactory {
                                        initializer {
                                            ConnectorModel(
                                                fixture.service,
                                                { isAuthorized },
                                                clock = clock,
                                                snapshotClock = clock,
                                            ) {
                                                isAuthorized = false
                                                firstSessionFailure.complete(it)
                                            }
                                        }
                                    },
                                )[ConnectorModel::class]
                        val modelJob = model.viewModelScope.coroutineContext.job
                        try {
                            model.setOpen(true)
                            model.select(CONNECTOR_CALENDAR)
                            val emailFilter = ConnectorBrowseFilter(null, "email")
                            model.setFilter(emailFilter)
                            model.await {
                                it.browse.data != null &&
                                    it.connected.data != null &&
                                    it.detail.data != null &&
                                    it.accounts.data != null &&
                                    it.matches?.entries?.data != null
                            }
                            model.select("slack")
                            model.await { it.detail.data?.entry?.slug == "slack" }

                            val picker = model.chatOptions
                            picker.openOverview()
                            picker.showAccounts(CONNECTOR_CALENDAR, opening = true)
                            withTimeout(10.seconds) {
                                picker.state.first {
                                    it.details[CONNECTOR_CALENDAR]?.policies?.confirmedAt != null
                                }
                            }

                            // 401 on overview immediately evicts open ConnectorModel and picker
                            // snapshots and clears startedAt marks without requiring page close.
                            fixture.rejectOverviewStatus = 401
                            model.pause()
                            model.resume()
                            val observedFailure =
                                withTimeout(10.seconds) { firstSessionFailure.await() }
                            assertEquals(401, (observedFailure as? ApiFailure.Http)?.status)
                            withTimeout(10.seconds) {
                                model.uiState.first {
                                    it.connected.startedAt == null && it.browse.startedAt == null
                                }
                            }
                            assertNull(model.uiState.value.browse.data)
                            assertNull(model.uiState.value.connected.data)
                            assertNull(model.uiState.value.detail.data)
                            assertNull(model.uiState.value.accounts.data)
                            assertNull(model.uiState.value.cachedAccounts)
                            assertNull(model.uiState.value.matches?.entries?.data)
                            assertNull(picker.state.value.overview.data)
                            assertNull(
                                picker.state.value.details[CONNECTOR_CALENDAR]?.accounts?.data,
                            )
                            assertNull(
                                picker.state.value.details[CONNECTOR_CALENDAR]?.policies?.data,
                            )

                            model.pause()
                            model.setOpen(false)
                            fixture.rejectOverviewStatus = null
                            isAuthorized = true
                            model.setOpen(true)
                            model.select(CONNECTOR_CALENDAR)
                            assertNull(model.uiState.value.detail.data)
                            model.resume()
                            model.await {
                                it.detail.data?.entry?.slug == CONNECTOR_CALENDAR &&
                                    it.accounts.data != null
                            }

                            // An unauthenticated account action clears action busy/state and
                            // cancels sibling in-flight picker policy writes instead of stranding
                            // busy == true.
                            val policyGate = CountDownLatch(1)
                            try {
                                fixture.policyWriteReplyGate = policyGate
                                picker.saveDirectoryPolicy(
                                    CONNECTOR_CALENDAR,
                                    CONNECTOR_CALENDAR_PRIMARY,
                                    ConnectorAccountPolicyRequestPolicy.DENY,
                                )
                                assertTrue(
                                    withContext(Dispatchers.IO) {
                                        fixture.policyWriteReplyStarted.await(10, TimeUnit.SECONDS)
                                    },
                                )
                                assertFalse(picker.state.value.pendingPolicies.isEmpty())
                                fixture.unauthenticated = true
                                assertTrue(
                                    model.rename(CONNECTOR_CALENDAR_PRIMARY, "Unauthorized rename"),
                                )
                                withTimeout(10.seconds) {
                                    model.uiState.first { !isAuthorized && it.action == null }
                                }
                                assertNull(model.uiState.value.action)
                                assertNull(model.uiState.value.accounts.data)
                                assertTrue(picker.state.value.pendingPolicies.isEmpty())
                            } finally {
                                fixture.unauthenticated = false
                                fixture.policyWriteReplyGate = null
                                policyGate.countDown()
                            }

                            // Standalone ChatConnectorOptions also evicts recentPolicies on
                            // 401 and Unauthenticated.
                            fixture.rejectOverviewStatus = null
                            val standaloneFailures = mutableListOf<Exception>()
                            val standalone =
                                ChatConnectorOptions(
                                    fixture.service,
                                    model.viewModelScope,
                                    { true },
                                    clock,
                                ) {
                                    standaloneFailures += it
                                }
                            standalone.openOverview()
                            standalone.showAccounts(CONNECTOR_CALENDAR, opening = true)
                            withTimeout(10.seconds) {
                                standalone.state.first {
                                    it.details[CONNECTOR_CALENDAR]?.policies?.confirmedAt != null
                                }
                            }
                            val readsBefore401 =
                                fixture.chatConnectorReads.count {
                                    it ==
                                        ("/api/connector-account-access/policies" to
                                            CONNECTOR_CALENDAR)
                                }
                            fixture.rejectPolicyReadStatus = 401
                            standalone.invalidate(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
                            standalone.openOverview()
                            standalone.showAccounts(CONNECTOR_CALENDAR, opening = true)
                            withTimeout(10.seconds) {
                                standalone.state.first {
                                    it.details[CONNECTOR_CALENDAR]?.policies?.failure ==
                                        ConnectorReadFailure.Sustained
                                }
                            }
                            assertEquals(1, standaloneFailures.size)
                            assertNull(standalone.state.value.overview.data)
                            assertNull(
                                standalone.state.value.details[CONNECTOR_CALENDAR]?.accounts?.data,
                            )
                            assertNull(
                                standalone.state.value.details[CONNECTOR_CALENDAR]?.policies?.data,
                            )

                            fixture.rejectPolicyReadStatus = null
                            standalone.showOverview(opening = true)
                            withTimeout(10.seconds) {
                                standalone.state.first { it.overview.confirmedAt != null }
                            }
                            standalone.showAccounts(CONNECTOR_CALENDAR, opening = true)
                            withTimeout(10.seconds) {
                                standalone.state.first {
                                    it.details[CONNECTOR_CALENDAR]?.policies?.confirmedAt != null
                                }
                            }
                            val readsAfter401 =
                                fixture.chatConnectorReads.count {
                                    it ==
                                        ("/api/connector-account-access/policies" to
                                            CONNECTOR_CALENDAR)
                                }
                            assertEquals(readsBefore401 + 2, readsAfter401)

                            val accountReadsAfter401 =
                                fixture.chatConnectorReads.count {
                                    it ==
                                        ("/api/connector-accounts/connections" to
                                            CONNECTOR_CALENDAR)
                                }
                            clock += 10.minutes
                            fixture.unauthenticated = true
                            standalone.showOverview(opening = false)
                            withTimeout(10.seconds) {
                                standalone.state.first {
                                    it.overview.failure == ConnectorReadFailure.Sustained
                                }
                            }
                            assertTrue(standaloneFailures.last() is ApiFailure.Unauthenticated)
                            assertNull(standalone.state.value.overview.data)
                            assertNull(
                                standalone.state.value.details[CONNECTOR_CALENDAR]?.accounts?.data,
                            )
                            assertNull(
                                standalone.state.value.details[CONNECTOR_CALENDAR]?.policies?.data,
                            )

                            // Recovering while staying on the open accounts subpage refreshes
                            // evicted accounts and policies via showAccounts(opening = false).
                            fixture.unauthenticated = false
                            standalone.showOverview(opening = false)
                            withTimeout(10.seconds) {
                                standalone.state.first { it.overview.confirmedAt != null }
                            }
                            standalone.showAccounts(CONNECTOR_CALENDAR, opening = false)
                            withTimeout(10.seconds) {
                                standalone.state.first {
                                    it.details[CONNECTOR_CALENDAR]?.accounts?.confirmedAt != null &&
                                        it.details[CONNECTOR_CALENDAR]?.policies?.confirmedAt !=
                                            null
                                }
                            }
                            val accountReadsAfterUnauthenticated =
                                fixture.chatConnectorReads.count {
                                    it ==
                                        ("/api/connector-accounts/connections" to
                                            CONNECTOR_CALENDAR)
                                }
                            val readsAfterUnauthenticated =
                                fixture.chatConnectorReads.count {
                                    it ==
                                        ("/api/connector-account-access/policies" to
                                            CONNECTOR_CALENDAR)
                                }
                            assertEquals(accountReadsAfter401 + 1, accountReadsAfterUnauthenticated)
                            assertEquals(readsAfter401 + 1, readsAfterUnauthenticated)

                            // After 10 minutes, showAccounts(opening = false) also refreshes stale
                            // accounts and policies without requiring page re-entry.
                            clock += 10.minutes
                            standalone.showAccounts(CONNECTOR_CALENDAR, opening = false)
                            withTimeout(10.seconds) {
                                standalone.state.first {
                                    it.details[CONNECTOR_CALENDAR]
                                        ?.accounts
                                        ?.confirmedAt
                                        ?.elapsedNow() == 0.seconds &&
                                        it.details[CONNECTOR_CALENDAR]
                                            ?.policies
                                            ?.confirmedAt
                                            ?.elapsedNow() == 0.seconds
                                }
                            }
                            assertEquals(
                                accountReadsAfterUnauthenticated + 1,
                                fixture.chatConnectorReads.count {
                                    it ==
                                        ("/api/connector-accounts/connections" to
                                            CONNECTOR_CALENDAR)
                                },
                            )
                            assertEquals(
                                readsAfterUnauthenticated + 1,
                                fixture.chatConnectorReads.count {
                                    it ==
                                        ("/api/connector-account-access/policies" to
                                            CONNECTOR_CALENDAR)
                                },
                            )
                        } finally {
                            store.clear()
                            withContext(NonCancellable) { modelJob.join() }
                        }
                    }
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }
    }

    @Test
    fun immediateMainUnauthenticatedActionAndReadsEvictCleanly(): Unit = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val executor = Executors.newSingleThreadExecutor()
            val mainThread = executor.submit<Thread> { Thread.currentThread() }.get()
            val immediateMain =
                object : MainCoroutineDispatcher() {
                    override val immediate: MainCoroutineDispatcher = this

                    override fun isDispatchNeeded(context: CoroutineContext): Boolean =
                        Thread.currentThread() !== mainThread

                    override fun dispatch(context: CoroutineContext, block: Runnable) {
                        executor.execute(block)
                    }
                }
            Dispatchers.setMain(immediateMain)
            try {
                withContext(immediateMain) {
                    val clock = TestTimeSource()
                    val store = ViewModelStore()
                    var isAuthorized = true
                    var sessionFailures = 0
                    val firstFailure = CompletableDeferred<Exception>()
                    val secondFailure = CompletableDeferred<Exception>()
                    val model =
                        ViewModelProvider.create(
                                store,
                                viewModelFactory {
                                    initializer {
                                        ConnectorModel(
                                            fixture.service,
                                            { isAuthorized },
                                            clock = clock,
                                            snapshotClock = clock,
                                        ) { error ->
                                            sessionFailures++
                                            isAuthorized = false
                                            if (!firstFailure.complete(error)) {
                                                secondFailure.complete(error)
                                            }
                                        }
                                    }
                                },
                            )[ConnectorModel::class]
                    val modelJob = model.viewModelScope.coroutineContext.job
                    try {
                        model.setOpen(true)
                        model.select(CONNECTOR_CALENDAR)
                        // The overview arrives before account inspection. With Calendar selected,
                        // only inspection can set Slack's status. Let it finish so the rename
                        // triggers the first session failure.
                        model.await {
                            it.browse.data != null &&
                                it.connected.data != null &&
                                it.detail.data != null &&
                                it.accounts.data != null &&
                                it.accountsFor("slack").singleOrNull()?.status ==
                                    ConnectorAccountStatus.Reauthorize
                        }

                        // Unauthenticated action on an immediate Main dispatcher assigns
                        // actionJob before starting and clears action + snapshots cleanly.
                        fixture.unauthenticated = true
                        assertTrue(
                            model.rename(CONNECTOR_CALENDAR_PRIMARY, "Immediate unauthenticated"),
                        )
                        assertTrue(
                            withTimeout(10.seconds) { firstFailure.await() }
                                is ApiFailure.Unauthenticated,
                        )
                        withTimeout(10.seconds) { model.uiState.first { it.action == null } }
                        assertFalse(isAuthorized)
                        assertEquals(1, sessionFailures)
                        assertNull(model.uiState.value.action)
                        assertNull(model.uiState.value.browse.data)
                        assertNull(model.uiState.value.connected.data)
                        assertNull(model.uiState.value.detail.data)
                        assertNull(model.uiState.value.accounts.data)

                        // Unauthenticated directory refresh on an immediate Main dispatcher clears
                        // startedAt marks instead of leaving stale handles or loading indicators.
                        model.pause()
                        isAuthorized = true
                        model.resume()
                        assertTrue(
                            withTimeout(10.seconds) { secondFailure.await() }
                                is ApiFailure.Unauthenticated,
                        )
                        withTimeout(10.seconds) {
                            model.uiState.first {
                                it.browse.startedAt == null &&
                                    it.connected.startedAt == null &&
                                    it.detail.startedAt == null &&
                                    it.accounts.startedAt == null
                            }
                        }
                        assertFalse(isAuthorized)
                        assertTrue(sessionFailures >= 2)
                        assertNull(model.uiState.value.browse.startedAt)
                        assertNull(model.uiState.value.connected.startedAt)

                        fixture.unauthenticated = false
                        model.pause()
                        isAuthorized = true
                        model.resume()
                        model.await {
                            it.browse.data != null &&
                                it.connected.data != null &&
                                it.detail.data != null &&
                                it.accounts.data != null
                        }
                    } finally {
                        store.clear()
                        withContext(NonCancellable) { modelJob.join() }
                    }
                }
            } finally {
                Dispatchers.resetMain()
                executor.shutdown()
            }
        }
    }

    @Test
    fun picker403ReadsCancelInFlightPolicyWritesAndClearPendingState(): Unit = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val clock = TestTimeSource()
            val owner = SupervisorJob(coroutineContext.job)
            val options =
                ChatConnectorOptions(
                    fixture.service,
                    CoroutineScope(coroutineContext + owner),
                    { true },
                    clock,
                ) {}
            val calendarKey = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            val slackKey = ConnectorAccountKey("slack", CONNECTOR_SLACK_ACCOUNT)
            try {
                options.openOverview()
                options.showAccounts(CONNECTOR_CALENDAR, opening = true)
                options.showAccounts("slack", opening = true)
                withTimeout(10.seconds) {
                    options.state.first {
                        it.details[CONNECTOR_CALENDAR]?.policies?.confirmedAt != null &&
                            it.details["slack"]?.policies?.confirmedAt != null
                    }
                }

                // Queue retrying policy writes for both calendar and slack.
                val initialReplies = CountDownLatch(2)
                fixture.rejectPolicyWrite = 429
                fixture.policyWriteRetryAfterSeconds = 60
                fixture.onPolicyWriteReply = { initialReplies.countDown() }
                options.savePolicy(
                    "draft",
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                options.savePolicy(
                    "draft",
                    "slack",
                    CONNECTOR_SLACK_ACCOUNT,
                    ConnectorAccountPolicyRequestPolicy.ALLOW_1H,
                )
                assertTrue(
                    withContext(Dispatchers.IO) { initialReplies.await(10, TimeUnit.SECONDS) },
                )
                assertTrue(calendarKey in options.state.value.pendingPolicies)
                assertTrue(slackKey in options.state.value.pendingPolicies)

                // A picker 403 on calendar policies cancels calendar's pending policy write while
                // leaving slack's unrelated pending write intact.
                fixture.denyPolicyReads = true
                clock += 10.minutes
                options.showAccounts(CONNECTOR_CALENDAR, opening = false)
                withTimeout(10.seconds) {
                    options.state.first {
                        it.details[CONNECTOR_CALENDAR]?.policies?.failure ==
                            ConnectorReadFailure.Unavailable
                    }
                }
                assertFalse(calendarKey in options.state.value.pendingPolicies)
                assertTrue(slackKey in options.state.value.pendingPolicies)

                // A picker 403 on slack accounts cancels slack's pending policy write.
                fixture.denyPolicyReads = false
                fixture.denyAccountReads = true
                options.showAccounts("slack", opening = false)
                withTimeout(10.seconds) {
                    options.state.first {
                        it.details["slack"]?.accounts?.failure == ConnectorReadFailure.Unavailable
                    }
                }
                assertTrue(options.state.value.pendingPolicies.isEmpty())

                // A picker 403 on overview cancels all pending policy writes without bumping
                // revision into a 403 re-poll loop.
                fixture.denyAccountReads = false
                val overviewWriteReply = CountDownLatch(1)
                fixture.onPolicyWriteReply = { overviewWriteReply.countDown() }
                options.saveDirectoryPolicy(
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                assertTrue(
                    withContext(Dispatchers.IO) { overviewWriteReply.await(10, TimeUnit.SECONDS) },
                )
                assertTrue(calendarKey in options.state.value.pendingPolicies)
                val revisionBefore403 = options.state.value.revision

                fixture.rejectOverviewStatus = 403
                clock += 10.minutes
                options.showOverview(opening = false)
                withTimeout(10.seconds) {
                    options.state.first { it.overview.failure == ConnectorReadFailure.Unavailable }
                }
                assertTrue(options.state.value.details.isEmpty())
                assertTrue(options.state.value.pendingPolicies.isEmpty())
                assertTrue(options.state.value.policyFailures.isEmpty())
                assertEquals(revisionBefore403, options.state.value.revision)
            } finally {
                fixture.onPolicyWriteReply = null
                owner.cancel()
            }
        }
    }

    @Test
    fun deniedPoliciesSkipResumedReReadAndRecoverOnRecheck(): Unit = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val clock = TestTimeSource()
            val owner = SupervisorJob(coroutineContext.job)
            var authorized = true
            val options =
                ChatConnectorOptions(
                    fixture.service,
                    CoroutineScope(coroutineContext + owner),
                    { authorized },
                    clock,
                ) {}
            val policyRead = "/api/connector-account-access/policies" to CONNECTOR_CALENDAR
            val activeGate = CountDownLatch(1)
            fun policyReads() = fixture.chatConnectorReads.filter { it.first.endsWith("/policies") }
            try {
                options.openOverview()
                fixture.denyPolicyReads = true

                // Schedule A: resumed refresh runs while the 403 policy read is active.
                fixture.policyReadReplyGate = activeGate
                options.showAccounts(CONNECTOR_CALENDAR, opening = true)
                assertTrue(
                    withContext(Dispatchers.IO) {
                        fixture.policyReadReplyStarted.await(10, TimeUnit.SECONDS)
                    },
                )
                options.showAccounts(CONNECTOR_CALENDAR, opening = false)
                fixture.policyReadReplyGate = null
                activeGate.countDown()
                val denied =
                    withTimeout(10.seconds) {
                        options.state
                            .first { state ->
                                val policies = state.details[CONNECTOR_CALENDAR]?.policies
                                policies?.failure == ConnectorReadFailure.Unavailable &&
                                    policies.startedAt == null
                            }
                            .details
                            .getValue(CONNECTOR_CALENDAR)
                    }
                val accountIds = checkNotNull(denied.accounts.data).map { it.id }
                assertTrue(CONNECTOR_CALENDAR_PRIMARY in accountIds)
                assertNull(denied.policies.data)
                assertEquals(listOf(policyRead), policyReads())

                // Schedule B: resumed refresh runs after the 403 policy read has settled.
                options.showAccounts(CONNECTOR_CALENDAR, opening = false)
                yield()
                val afterResumed = checkNotNull(options.state.value.details[CONNECTOR_CALENDAR])
                assertEquals(ConnectorReadFailure.Unavailable, afterResumed.policies.failure)
                assertNull(afterResumed.policies.startedAt)
                assertEquals(listOf(policyRead), policyReads())

                // Invalidation clears the settled denial so a resumed refresh recovers.
                fixture.denyPolicyReads = false
                options.invalidate(CONNECTOR_CALENDAR)
                options.showOverview(opening = false)
                withTimeout(10.seconds) { options.state.first { it.overview.confirmedAt != null } }
                options.showAccounts(CONNECTOR_CALENDAR, opening = false)
                val afterInvalidate =
                    withTimeout(10.seconds) {
                        options.state
                            .first { it.details[CONNECTOR_CALENDAR]?.policies?.confirmedAt != null }
                            .details
                            .getValue(CONNECTOR_CALENDAR)
                    }
                assertNotNull(afterInvalidate.policies.data?.get(CONNECTOR_CALENDAR_PRIMARY))
                assertEquals(2, policyReads().size)

                // Subsequent visit (opening = true) rechecks policies without advancing clock.
                clock += 10.minutes
                fixture.denyPolicyReads = true
                options.showAccounts(CONNECTOR_CALENDAR, opening = true)
                withTimeout(10.seconds) {
                    options.state.first { state ->
                        val policies = state.details[CONNECTOR_CALENDAR]?.policies
                        policies?.failure == ConnectorReadFailure.Unavailable &&
                            policies.startedAt == null
                    }
                }
                assertEquals(3, policyReads().size)
                options.showAccounts(CONNECTOR_CALENDAR, opening = false)
                yield()
                assertNull(options.state.value.details[CONNECTOR_CALENDAR]?.policies?.startedAt)
                assertEquals(3, policyReads().size)

                fixture.denyPolicyReads = false
                options.showAccounts(CONNECTOR_CALENDAR, opening = true)
                val recoveredOnRevisit =
                    withTimeout(10.seconds) {
                        options.state
                            .first { it.details[CONNECTOR_CALENDAR]?.policies?.confirmedAt != null }
                            .details
                            .getValue(CONNECTOR_CALENDAR)
                    }
                assertNotNull(recoveredOnRevisit.policies.data?.get(CONNECTOR_CALENDAR_PRIMARY))
                assertEquals(4, policyReads().size)

                // 10-minute expiry refreshes accounts and rechecks denied policies on resume.
                clock += 10.minutes
                fixture.denyPolicyReads = true
                options.showAccounts(CONNECTOR_CALENDAR, opening = true)
                withTimeout(10.seconds) {
                    options.state.first { state ->
                        val policies = state.details[CONNECTOR_CALENDAR]?.policies
                        policies?.failure == ConnectorReadFailure.Unavailable &&
                            policies.startedAt == null
                    }
                }
                assertEquals(5, policyReads().size)
                options.showAccounts(CONNECTOR_CALENDAR, opening = false)
                yield()
                assertNull(options.state.value.details[CONNECTOR_CALENDAR]?.policies?.startedAt)
                assertEquals(5, policyReads().size)

                fixture.denyPolicyReads = false
                clock += 10.minutes
                options.showAccounts(CONNECTOR_CALENDAR, opening = false)
                withTimeout(10.seconds) {
                    options.state.first {
                        it.details[CONNECTOR_CALENDAR]?.policies?.confirmedAt != null
                    }
                }
                assertEquals(6, policyReads().size)

                // Authorization guard blocks policy reads on both opening and resumed calls.
                authorized = false
                clock += 10.minutes
                options.showAccounts(CONNECTOR_CALENDAR, opening = true)
                options.showAccounts(CONNECTOR_CALENDAR, opening = false)
                yield()
                assertEquals(6, policyReads().size)
            } finally {
                fixture.policyReadReplyGate = null
                activeGate.countDown()
                owner.cancel()
            }
        }
    }

    @Test
    fun directoryPolicyWriteAfterSettledDenialAllowsResumedRecheck(): Unit = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val clock = TestTimeSource()
            val owner = SupervisorJob(coroutineContext.job)
            val options =
                ChatConnectorOptions(
                    fixture.service,
                    CoroutineScope(coroutineContext + owner),
                    { true },
                    clock,
                ) {}
            fun policyReads() = fixture.chatConnectorReads.filter { it.first.endsWith("/policies") }
            val primaryKey = ConnectorAccountKey(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY)
            try {
                options.openOverview()
                fixture.denyPolicyReads = true
                options.showAccounts(CONNECTOR_CALENDAR, opening = true)
                withTimeout(10.seconds) {
                    options.state.first { state ->
                        val policies = state.details[CONNECTOR_CALENDAR]?.policies
                        policies?.failure == ConnectorReadFailure.Unavailable &&
                            policies.startedAt == null
                    }
                }
                assertEquals(1, policyReads().size)

                // A 403 write failure keeps Unavailable so resume still skips re-reading policies.
                fixture.rejectPolicyWrite = 403
                options.saveDirectoryPolicy(
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                withTimeout(10.seconds) {
                    options.state.first {
                        primaryKey !in it.pendingPolicies && it.policyFailures.isNotEmpty()
                    }
                }
                fixture.rejectPolicyWrite = null
                assertEquals(
                    ConnectorReadFailure.Unavailable,
                    options.state.value.details[CONNECTOR_CALENDAR]?.policies?.failure,
                )
                options.showAccounts(CONNECTOR_CALENDAR, opening = false)
                yield()
                assertEquals(1, policyReads().size)

                // A confirmed directory policy write clears Unavailable so resume can re-read.
                fixture.denyPolicyReads = false
                options.saveDirectoryPolicy(
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.DENY,
                )
                withTimeout(10.seconds) {
                    options.state.first { state ->
                        primaryKey !in state.pendingPolicies &&
                            state.details[CONNECTOR_CALENDAR]
                                ?.policies
                                ?.data
                                ?.get(CONNECTOR_CALENDAR_PRIMARY)
                                ?.enabled == false
                    }
                }
                assertNull(options.state.value.details[CONNECTOR_CALENDAR]?.policies?.failure)
                options.showAccounts(CONNECTOR_CALENDAR, opening = false)
                withTimeout(10.seconds) {
                    options.state.first {
                        it.details[CONNECTOR_CALENDAR]?.policies?.confirmedAt != null
                    }
                }
                assertEquals(2, policyReads().size)

                // An uncertain directory policy write bumps revision and clears Unavailable too.
                clock += 10.minutes
                fixture.denyPolicyReads = true
                options.showAccounts(CONNECTOR_CALENDAR, opening = true)
                withTimeout(10.seconds) {
                    options.state.first { state ->
                        val policies = state.details[CONNECTOR_CALENDAR]?.policies
                        policies?.failure == ConnectorReadFailure.Unavailable &&
                            policies.startedAt == null
                    }
                }
                assertEquals(3, policyReads().size)
                val revisionBeforeWrite = options.state.value.revision
                fixture.denyPolicyReads = false
                fixture.losePolicyReply = true
                options.saveDirectoryPolicy(
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyRequestPolicy.ALLOW_ALWAYS,
                )
                withTimeout(10.seconds) {
                    options.state.first {
                        primaryKey !in it.pendingPolicies && it.revision > revisionBeforeWrite
                    }
                }
                fixture.losePolicyReply = false
                assertNull(options.state.value.details[CONNECTOR_CALENDAR]?.policies?.failure)
                options.showAccounts(CONNECTOR_CALENDAR, opening = false)
                val recovered =
                    withTimeout(10.seconds) {
                        options.state
                            .first { it.details[CONNECTOR_CALENDAR]?.policies?.confirmedAt != null }
                            .details
                            .getValue(CONNECTOR_CALENDAR)
                    }
                assertEquals(
                    true,
                    recovered.policies.data?.get(CONNECTOR_CALENDAR_PRIMARY)?.enabled,
                )
                assertEquals(4, policyReads().size)
            } finally {
                fixture.rejectPolicyWrite = null
                fixture.losePolicyReply = false
                owner.cancel()
            }
        }
    }
}
