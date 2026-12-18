package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.state.ConnectorDirectoryScope
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConnectorReadTimingAndCacheTest : ConnectorModelTestFixture() {
    private suspend fun CountDownLatch.awaitAssert() {
        assertTrue(withContext(Dispatchers.IO) { await(10, TimeUnit.SECONDS) })
    }

    private fun assertModelSnapshotsCleared(model: ConnectorModel) {
        assertNull(model.uiState.value.browse.data)
        assertNull(model.uiState.value.connected.data)
        assertNull(model.uiState.value.detail.data)
        assertNull(model.uiState.value.accounts.data)
    }

    private suspend fun withCustomMainModel(
        main: CoroutineDispatcher,
        clock: TestTimeSource = TestTimeSource(),
        isAuthorized: () -> Boolean,
        onSessionFailure: (Exception) -> Unit,
        block: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        ConnectorApiFixture().use { fixture ->
            Dispatchers.setMain(main)
            try {
                withContext(main) {
                    val store = ViewModelStore()
                    val model =
                        ViewModelProvider.create(
                                store,
                                viewModelFactory {
                                    initializer {
                                        ConnectorModel(
                                            fixture.service,
                                            isAuthorized,
                                            clock = clock,
                                            snapshotClock = clock,
                                            sessionFailure = onSessionFailure,
                                        )
                                    }
                                },
                            )[ConnectorModel::class]
                    val modelJob = model.viewModelScope.coroutineContext.job
                    try {
                        block(fixture, model)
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

    @Test
    fun directoryPolicyDenialKeepsReadableAccounts() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val ids = checkNotNull(model.uiState.value.selectedAccountContent).map { it.id }
            assertTrue(CONNECTOR_CALENDAR_PRIMARY in ids)
            fixture.denyPolicyReads = true
            model.pause()
            model.resume()
            val settled = model.await { state ->
                state.accounts.failure == ConnectorReadFailure.Unavailable ||
                    state.accounts.data?.all { it.policy == null } == true
            }
            assertEquals(ids, settled.selectedAccountContent?.map { it.id })

            fixture.denyPolicyReads = false
            model.pause()
            model.resume()
            model.await { state ->
                state.accounts.data?.any { it.policy != null } == true
            }
        }

    @Test
    fun anOlderDirectoryOverviewCannotRestoreDeniedServiceAccounts() =
        withModel("slack") { fixture, model ->
            val calendarTarget = ConnectorTarget.Builtin(CONNECTOR_CALENDAR)
            model.await { it.connected.data?.containsKey(calendarTarget) == true }
            val captured = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                fixture.overviewReplyStarted = captured
                fixture.overviewReplyGate = release
                model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
                captured.awaitAssert()
                fixture.denyAccountReads = true
                model.select(calendarTarget)
                model.await {
                    it.slug == CONNECTOR_CALENDAR &&
                        it.accounts.failure == ConnectorReadFailure.Unavailable
                }
                assertNull(model.uiState.value.connected.data?.get(calendarTarget))
                release.countDown()
                val overview = model.await { it.connected.startedAt == null }.connected.data
                assertNull(overview?.get(calendarTarget))
                assertNotNull(overview?.get(ConnectorTarget.Builtin("slack")))
            } finally {
                release.countDown()
            }
        }

    @Test
    fun overviewDenialEvictsCachedServiceAccountsInsteadOfResurfacingStaleCache() {
        val clock = TestTimeSource()
        withModel(CONNECTOR_CALENDAR, clock = clock) { fixture, model ->
            val calendarTarget = ConnectorTarget.Builtin(CONNECTOR_CALENDAR)
            val slackTarget = ConnectorTarget.Builtin("slack")
            assertEquals(2, model.uiState.value.selectedAccountContent?.size)
            val policies = model.memberPolicies

            // Populate recentServices[CONNECTOR_CALENDAR] by switching to slack.
            model.select(slackTarget)
            model.await { it.detail.data?.entry?.slug == "slack" && it.accounts.data != null }

            // Revoke overview access (403) while holding individual account reads and an in-flight
            // policy write behind gates.
            val accountsGate = CountDownLatch(1)
            val policyGate = CountDownLatch(1)
            try {
                fixture.policyWriteReplyGate = policyGate
                policies.savePolicy(
                    calendarTarget,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyChoice.Deny,
                )
                fixture.policyWriteReplyStarted.awaitAssert()
                assertFalse(policies.state.value.pendingPolicies.isEmpty())

                fixture.rejectOverviewStatus = 403
                fixture.accountsReplyGate = accountsGate
                model.pause()
                model.resume()
                model.await { it.connected.failure == ConnectorReadFailure.Unavailable }

                // Directory overview 403 cancels pending policy writes and clears failures.
                assertTrue(policies.state.value.pendingPolicies.isEmpty())
                assertTrue(policies.state.value.policyFailures.isEmpty())

                // Re-selecting calendar must not surface revoked cachedAccounts while reloading.
                model.select(calendarTarget)
                assertNull(model.uiState.value.selectedAccountContent)
                assertNull(model.uiState.value.cachedAccounts)

                // Recovering overview access must not leave a sticky accounts Unavailable cache.
                model.select(slackTarget)
                fixture.rejectOverviewStatus = null
                model.pause()
                model.resume()
                model.await { it.connected.data?.get(calendarTarget)?.accounts?.size == 2 }
                model.select(calendarTarget)
                assertEquals(2, model.uiState.value.selectedAccountContent?.size)
            } finally {
                fixture.policyWriteReplyGate = null
                policyGate.countDown()
                accountsGate.countDown()
            }
            model.await { it.accounts.data?.size == 2 }
        }
    }

    @Test
    fun unauthorizedReadsEvictConnectorAndPolicySnapshots() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            val clock = TestTimeSource()
            var isAuthorized = true
            val firstSessionFailure = CompletableDeferred<Exception>()
            withCustomMainModel(
                main = main,
                clock = clock,
                isAuthorized = { isAuthorized },
                onSessionFailure = {
                    isAuthorized = false
                    firstSessionFailure.complete(it)
                },
            ) { fixture, model ->
                val calendarTarget = ConnectorTarget.Builtin(CONNECTOR_CALENDAR)
                model.setOpen(true)
                model.select(calendarTarget)
                model.setFilter(ConnectorBrowseFilter(null, "email"))
                model.await {
                    it.browse.data != null &&
                        it.connected.data != null &&
                        it.detail.data != null &&
                        it.accounts.data != null &&
                        it.matches?.entries?.data != null
                }
                model.select(ConnectorTarget.Builtin("slack"))
                model.await { it.detail.data?.entry?.slug == "slack" }

                val policies = model.memberPolicies

                // 401 on overview immediately evicts open ConnectorModel snapshots and clears
                // startedAt marks without requiring page close.
                fixture.rejectOverviewStatus = 401
                model.pause()
                model.resume()
                val observedFailure = withTimeout(10.seconds) { firstSessionFailure.await() }
                assertEquals(401, (observedFailure as? ApiFailure.Http)?.status)
                withTimeout(10.seconds) {
                    model.uiState.first {
                        it.connected.startedAt == null && it.browse.startedAt == null
                    }
                }
                assertModelSnapshotsCleared(model)
                assertNull(model.uiState.value.cachedAccounts)
                assertNull(model.uiState.value.matches?.entries?.data)

                model.pause()
                model.setOpen(false)
                fixture.rejectOverviewStatus = null
                isAuthorized = true
                model.setOpen(true)
                model.select(calendarTarget)
                assertNull(model.uiState.value.detail.data)
                model.resume()
                model.await {
                    it.detail.data?.entry?.slug == CONNECTOR_CALENDAR && it.accounts.data != null
                }

                // An unauthenticated account action clears action busy/state and cancels sibling
                // in-flight policy writes instead of stranding busy == true.
                val policyGate = CountDownLatch(1)
                try {
                    fixture.policyWriteReplyGate = policyGate
                    policies.savePolicy(
                        calendarTarget,
                        CONNECTOR_CALENDAR_PRIMARY,
                        ConnectorAccountPolicyChoice.Deny,
                    )
                    fixture.policyWriteReplyStarted.awaitAssert()
                    assertFalse(policies.state.value.pendingPolicies.isEmpty())
                    fixture.unauthenticated = true
                    assertTrue(model.rename(CONNECTOR_CALENDAR_PRIMARY, "Unauthorized rename"))
                    withTimeout(10.seconds) {
                        model.uiState.first { !isAuthorized && it.action == null }
                    }
                    assertNull(model.uiState.value.action)
                    assertNull(model.uiState.value.accounts.data)
                    assertTrue(policies.state.value.pendingPolicies.isEmpty())
                } finally {
                    fixture.unauthenticated = false
                    fixture.policyWriteReplyGate = null
                    policyGate.countDown()
                }
            }
        }
    }

    @Test
    fun immediateMainUnauthenticatedActionAndReadsEvictCleanly(): Unit = runBlocking {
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
        try {
            var isAuthorized = true
            var sessionFailures = 0
            val firstFailure = CompletableDeferred<Exception>()
            val secondFailure = CompletableDeferred<Exception>()
            withCustomMainModel(
                main = immediateMain,
                isAuthorized = { isAuthorized },
                onSessionFailure = { error ->
                    sessionFailures++
                    isAuthorized = false
                    if (!firstFailure.complete(error)) {
                        secondFailure.complete(error)
                    }
                },
            ) { fixture, model ->
                model.setOpen(true)
                model.select(ConnectorTarget.Builtin(CONNECTOR_CALENDAR))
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
                assertTrue(model.rename(CONNECTOR_CALENDAR_PRIMARY, "Immediate unauthenticated"))
                assertTrue(
                    withTimeout(10.seconds) { firstFailure.await() } is ApiFailure.Unauthenticated,
                )
                withTimeout(10.seconds) { model.uiState.first { it.action == null } }
                assertFalse(isAuthorized)
                assertEquals(1, sessionFailures)
                assertNull(model.uiState.value.action)
                assertModelSnapshotsCleared(model)

                // Unauthenticated directory refresh on an immediate Main dispatcher clears
                // startedAt marks instead of leaving stale handles or loading indicators.
                model.pause()
                isAuthorized = true
                model.resume()
                assertTrue(
                    withTimeout(10.seconds) { secondFailure.await() } is ApiFailure.Unauthenticated,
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
            }
        } finally {
            executor.shutdown()
        }
    }
}
