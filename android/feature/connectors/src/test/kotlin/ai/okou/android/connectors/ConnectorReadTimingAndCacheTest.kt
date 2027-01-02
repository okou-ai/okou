package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ReadRetryPause
import ai.okou.android.api.httpError
import ai.okou.android.connectors.ConnectorAccountPolicyChoice as PolicyChoice
import ai.okou.android.connectors.ConnectorTarget as Target
import ai.okou.android.state.ConnectorDirectoryScope
import java.util.concurrent.*
import kotlin.coroutines.CoroutineContext
import kotlin.time.*
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConnectorReadTimingAndCacheTest : ConnectorModelTestFixture() {
    private fun ConnectorUiState.hasSnapshots() =
        browse.data != null &&
            accountDirectory.complete &&
            detail.data != null &&
            accounts.data != null

    private fun assertModelSnapshotsCleared(model: ConnectorModel) {
        assertAllNull(model.uiState.value.browse.data, model.uiState.value.connected.data)
        assertAllNull(model.uiState.value.detail.data, model.uiState.value.accounts.data)
    }

    @Test
    fun visibleReadsKeepTheirRetryAfterDeadlineAndBudgetAcrossPause() {
        ReadRetryPause.cases.forEach(::checkVisibleReadsAcrossPause)
    }

    private fun checkVisibleReadsAcrossPause(case: ReadRetryPause) = runTest {
        val changes = MutableSharedFlow<Unit>()
        val main = StandardTestDispatcher(testScheduler)
        withMainModel(
            main = main,
            transportDispatcher = main,
            permissionInvalidations = changes,
        ) { fixture, model ->
            model.setOpen(true)
            model.select(calendarTarget)
            model.uiState.first { it.hasSnapshots() && it.customConnectors.data != null }

            val attempts = mutableListOf<Long>()
            fixture.onToken = {
                attempts += currentTime
                throw httpError(429, retryAfter = ReadRetryPause.retryAfterSeconds)
            }
            model.pauseAndResume()
            model.setFilter(ConnectorBrowseFilter(null, "email"))
            model.showPermissions()
            model.prepareDisconnect(CONNECTOR_CALENDAR_PRIMARY)
            advanceTimeBy(case.pauseAtMillis)
            model.pause()
            val beforePause = attempts.toList()
            // A confirmed write can arrive while both permission reads are waiting in background.
            changes.emit(Unit)
            advanceTimeBy(case.resumeAtMillis - case.pauseAtMillis)
            assertEquals(beforePause, attempts)
            model.resume()
            advanceUntilIdle()

            val state = model.uiState.value
            val reads =
                listOf(
                    state.browse,
                    state.customConnectors,
                    state.connected,
                    checkNotNull(state.matches).entries,
                    state.detail,
                    state.accounts,
                    state.permissions,
                    state.permissionGrants,
                )
            val expected =
                case.expectedAttemptsMillis.flatMap { time -> List(reads.size + 1) { time } }
            assertEquals(expected, attempts)
            for (read in reads) {
                assertEquals(ConnectorReadFailure.Sustained, read.failure)
                assertNull(read.startedAt)
            }
            assertEquals(
                ConnectorImpact.Failed(CONNECTOR_CALENDAR_PRIMARY, ConnectorReadFailure.Sustained),
                state.impact,
            )
            assertTrue(state.hasSnapshots())
        }
    }

    @Test
    fun changingFilterAndServiceWhilePausedStartsOnlyTheNewReadsOnReturn() =
        withThrottledOverview { model, attempts ->
            model.select(calendarTarget)
            model.setFilter(ConnectorBrowseFilter(null, "email"))
            advanceTimeBy(1_000)
            model.pause()
            model.select(slackTarget)
            val filter = ConnectorBrowseFilter(null, "communication")
            model.setFilter(filter)
            advanceTimeBy(1_000)
            model.resume()
            model.invalidateRealtime(emptySet(), accountAccessChanged = false, resync = true)
            runCurrent()

            // Only search, detail and accounts changed. The overview is still waiting.
            assertEquals(listOf(2_000L, 2_000L, 2_000L), attempts.filter { it > 0 })
            advanceUntilIdle()
            val state = model.uiState.value
            assertEquals(slackTarget, state.target)
            assertEquals(filter, state.matches?.filter)
            assertEquals(ConnectorReadFailure.Sustained, state.matches?.entries?.failure)
            assertEquals(ConnectorReadFailure.Sustained, state.detail.failure)
            assertEquals(ConnectorReadFailure.Sustained, state.accounts.failure)
            assertEquals(ConnectorReadFailure.Sustained, state.connected.failure)
        }

    @Test
    fun losingAccessWhilePausedRetiresTheReadOnReturn() {
        var authorized = true
        withThrottledOverview({ authorized }) { model, attempts ->
            advanceTimeBy(1_000)
            model.pause()
            authorized = false
            model.resume()
            advanceUntilIdle()
            assertEquals(listOf(0L), attempts)
            assertNull(model.uiState.value.connected.startedAt)
        }
    }

    private fun withThrottledOverview(
        authorized: () -> Boolean = { true },
        check: TestScope.(ConnectorModel, List<Long>) -> Unit,
    ) = runTest {
        val main = StandardTestDispatcher(testScheduler)
        withMainModel(main, transportDispatcher = main, isAuthorized = authorized) { fixture, model
            ->
            val attempts = mutableListOf<Long>()
            fixture.onToken = {
                attempts += currentTime
                throw httpError(429, retryAfter = ReadRetryPause.retryAfterSeconds)
            }
            model.setOpen(true, loadBrowse = false)
            check(model, attempts)
        }
    }

    @Test
    fun closingRetiresAnOverdueRetryAndReopeningGetsAFreshBudget() =
        withThrottledOverview { model, attempts ->
            advanceTimeBy(1_000)
            model.pause()
            advanceTimeBy(9_000)
            assertEquals(listOf(0L), attempts)
            assertNotNull(model.uiState.value.connected.startedAt)
            model.setOpen(false)
            assertNull(model.uiState.value.connected.startedAt)
            advanceTimeBy(1_000)
            model.setOpen(true, loadBrowse = false)
            model.resume()
            advanceUntilIdle()
            assertEquals(listOf(0L, 11_000L, 20_000L, 29_000L), attempts)
        }

    @Test
    fun resyncDuringLastFailureWaitsForANewEventToRecover() =
        resyncDuringLastOverviewAttempt(fails = true)

    @Test
    fun resyncDuringLastSuccessStillRefreshesTheOverviewOnce() =
        resyncDuringLastOverviewAttempt(fails = false)

    private fun resyncDuringLastOverviewAttempt(fails: Boolean) = runTest {
        val main = StandardTestDispatcher(testScheduler)
        withMainModel(main, transportDispatcher = main) { fixture, model ->
            val attempts = mutableListOf<Long>()
            val last = CompletableDeferred<Unit>()
            fixture.onToken = {
                attempts += currentTime
                if (currentTime < 18_000L) throw httpError(429, retryAfter = 9)
                last.await()
            }
            model.setOpen(true, loadBrowse = false)
            advanceTimeBy(18_000)
            runCurrent()
            assertEquals(listOf(0L, 9_000L, 18_000L), attempts)
            model.invalidateRealtime(emptySet(), accountAccessChanged = false, resync = true)
            fixture.onToken = null
            if (fails) {
                last.completeExceptionally(httpError(429, retryAfter = 9))
                runCurrent()
                val settled = model.uiState.value.connected
                assertEquals(ConnectorReadFailure.Sustained, settled.failure)
                assertNull(settled.startedAt)

                advanceTimeBy(1_000)
                model.invalidateRealtime(emptySet(), accountAccessChanged = false, resync = true)
            } else {
                last.complete(Unit)
            }
            val recovered = model.uiState.first { it.connected.data != null }
            assertNull(recovered.connected.failure)
            assertEquals(if (fails) 1 else 2, fixture.overviewRequests.get())
        }
    }

    @Test
    fun overviewDenialEvictsCachedServiceAccountsInsteadOfResurfacingStaleCache() {
        val clock = TestTimeSource()
        withModel(CONNECTOR_CALENDAR, clock = clock) { fixture, model ->
            val calendarTarget = Target.Builtin(CONNECTOR_CALENDAR)
            val slackTarget = Target.Builtin("slack")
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
                policies.savePolicy(calendarTarget, CONNECTOR_CALENDAR_PRIMARY, PolicyChoice.Deny)
                fixture.policyWriteReplyStarted.awaitReady()
                assertFalse(policies.state.value.pendingPolicies.isEmpty())

                fixture.rejectOverviewStatus = 403
                fixture.accountsReplyGate = accountsGate
                model.pauseAndResume()
                val denied = model.await {
                    it.connected.failure == ConnectorReadFailure.Unavailable
                }
                assertNull(denied.selectedAccountContent)
                assertNull(denied.directoryAccounts(slackTarget))
                assertTrue(denied.accountsFor(slackTarget).isEmpty())
                assertFalse(denied.canChangeAccounts)
                assertEquals(ConnectorPermissionAccess.Pending, denied.permissionAccess)

                // Directory overview 403 cancels pending policy writes and clears failures.
                assertTrue(policies.state.value.pendingPolicies.isEmpty())
                assertTrue(policies.state.value.policyFailures.isEmpty())

                // Re-selecting calendar must not surface revoked accounts while reloading.
                model.select(calendarTarget)
                assertNull(model.uiState.value.selectedAccountContent)
                assertNull(model.uiState.value.directoryAccounts(calendarTarget))

                // Recovering overview access must not leave a sticky accounts Unavailable cache.
                model.select(slackTarget)
                fixture.rejectOverviewStatus = null
                model.pauseAndResume()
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
            withMainModel(
                main = main,
                clock = clock,
                isAuthorized = { isAuthorized },
                onSessionFailure = {
                    isAuthorized = false
                    firstSessionFailure.complete(it)
                },
            ) { fixture, model ->
                val calendarTarget = Target.Builtin(CONNECTOR_CALENDAR)
                model.setOpen(true)
                model.select(calendarTarget)
                model.setFilter(ConnectorBrowseFilter(null, "email"))
                model.await {
                    it.hasSnapshots() && it.matches?.entries?.data != null
                }
                model.select(Target.Builtin("slack"))
                model.await { it.detail.data?.entry?.slug == "slack" }

                val policies = model.memberPolicies

                // 401 on overview immediately evicts open ConnectorModel snapshots and clears
                // startedAt marks without requiring page close.
                fixture.rejectOverviewStatus = 401
                model.pauseAndResume()
                val observedFailure = withTimeout(10.seconds) { firstSessionFailure.await() }
                assertEquals(401, (observedFailure as? ApiFailure.Http)?.status)
                model.await { it.connected.startedAt == null && it.browse.startedAt == null }
                assertModelSnapshotsCleared(model)
                assertTrue(model.uiState.value.accountDirectory.services.isEmpty())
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
                        PolicyChoice.Deny,
                    )
                    fixture.policyWriteReplyStarted.awaitReady()
                    assertFalse(policies.state.value.pendingPolicies.isEmpty())
                    fixture.unauthenticated = true
                    assertTrue(model.rename(CONNECTOR_CALENDAR_PRIMARY, "Unauthorized rename"))
                    model.await { !isAuthorized && it.action == null }
                    assertAllNull(model.uiState.value.action, model.uiState.value.accounts.data)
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

                override fun dispatch(context: CoroutineContext, block: Runnable) =
                    executor.execute(block)
            }
        try {
            var isAuthorized = true
            var sessionFailures = 0
            val firstFailure = CompletableDeferred<Exception>()
            val secondFailure = CompletableDeferred<Exception>()
            withMainModel(
                main = immediateMain,
                clock = TestTimeSource(),
                isAuthorized = { isAuthorized },
                onSessionFailure = { error ->
                    sessionFailures++
                    isAuthorized = false
                    if (!firstFailure.complete(error)) secondFailure.complete(error)
                },
            ) { fixture, model ->
                model.setOpen(true)
                model.select(Target.Builtin(CONNECTOR_CALENDAR))
                // The overview arrives before account inspection. With Calendar selected,
                // only inspection can set Slack's status. Let it finish so the rename
                // triggers the first session failure.
                model.await {
                    it.hasSnapshots() &&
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
                model.await { it.action == null }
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
                model.await {
                    it.browse.startedAt == null &&
                        it.connected.startedAt == null &&
                        it.detail.startedAt == null &&
                        it.accounts.startedAt == null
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
                    it.hasSnapshots()
                }
            }
        } finally {
            executor.shutdown()
        }
    }

    @Test
    fun automaticBrowserReceiptCheckHonorsThrottlingAcrossForegroundReturn() {
        val clock = TestTimeSource()
        withModel("gmail", clock = clock) { fixture, model ->
            model.startBrowserAuth(open = true)
            fixture.nextOauthCompletionRetryAfter.set(30)
            model.resume()
            model.awaitProblem(ConnectorProblem.VerificationPending)
            fixture.authorizeGmail()

            model.pause()
            clock += 20.seconds
            model.resume()
            assertFalse(checkNotNull(model.uiState.value.action).busy)
            model.pause()

            fixture.nextOauthCompletionRetryAfter.set(0)
            clock += 10.seconds
            model.resume()
            val confirmed = model.awaitAuthorized()
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, confirmed.action?.target?.connectionId)
        }
    }

    @Test
    fun accountListDenialDuringVerificationClearsDirectoryAfterExit() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.prepareCalendarRepair(fixture)
            fixture.denyAccountReads = true
            model.checkAuthorization()
            model.setOpen(false)

            val settled = model.awaitProblem(ConnectorProblem.Failed)
            assertNull(settled.selectedAccountContent)
            assertNull(settled.connected.data?.get(Target.Builtin(CONNECTOR_CALENDAR)))
            assertNotNull(settled.connected.data?.get(Target.Builtin("slack")))
        }

    @Test
    fun olderReceiptKeepsThePolicyJustSaved() = withHeldAccountList { fixture, model, release ->
        val id = CONNECTOR_CALENDAR_PRIMARY
        model.memberPolicies.savePolicy(Target.Builtin(CONNECTOR_CALENDAR), id, PolicyChoice.Deny)
        model.await { it.selectedPolicy(id)?.enabled == false }
        release()

        val settled = model.await { it.action?.busy == false }
        assertEquals(ConnectorResult.Authorized, settled.action?.result)
        assertEquals(false, settled.selectedPolicy(id)?.enabled)
        assertEquals(listOf(id to "deny"), fixture.policyWriteChoices)
    }

    @Test
    fun uncertainPolicyWriteDuringVerificationRechecksCommittedPolicyAgainstOriginalReceipt() =
        withHeldAccountList { fixture, model, release ->
            val id = CONNECTOR_CALENDAR_PRIMARY
            val calendarTarget = Target.Builtin(CONNECTOR_CALENDAR)
            val key = ConnectorAccountKey(calendarTarget, id)
            val releaseReplacement = CountDownLatch(1)
            fixture.accountsReplyGate = releaseReplacement
            try {
                fixture.losePolicyReply = true
                model.memberPolicies.savePolicy(calendarTarget, id, PolicyChoice.Deny)
                withTimeout(10.seconds) {
                    model.memberPolicies.state.first { key !in it.pendingPolicies }
                }
                val actual =
                    model.uiState.value.connected.data
                        ?.get(calendarTarget)
                        ?.accounts
                        ?.single { it.id == id }
                        ?.policy
                assertNull(actual)
                fixture.losePolicyReply = false
                assertTrue(model.uiState.value.action?.busy == true)
            } finally {
                fixture.accountsReplyGate = null
                release()
                releaseReplacement.countDown()
            }

            val settled = model.await { it.action?.busy == false }
            assertEquals(ConnectorResult.Authorized, settled.action?.result)
            assertEquals(CONNECTOR_CALENDAR_SECONDARY, settled.action?.target?.connectionId)
            assertEquals(false, settled.selectedPolicy(id)?.enabled)
        }

    @Test
    fun policyWriteDenialClearsAccountPolicyTimestampWithoutAbortingInFlightDetailRead() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val policies = model.memberPolicies
            assertNotNull(model.uiState.value.accounts.confirmedAt)

            fixture.rejectPolicyWrite = 403
            model.setMemberPolicy(CONNECTOR_CALENDAR_PRIMARY, PolicyChoice.Deny)
            policies.awaitPolicyFailure()
            assertNull(
                model.uiState.value.account(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY).policy,
            )
            val actual =
                model.uiState.value.account(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_SECONDARY).policy
            assertNotNull(actual)
            assertNull(model.uiState.value.accounts.confirmedAt)

            // Hold slack detail and account reads in flight while a policy write returns 403:
            // the detail read must complete uninterrupted and the account read must restart.
            val detailGate = CountDownLatch(1)
            val firstAccountsStarted = CompletableDeferred<Unit>()
            val firstAccountsGate = CountDownLatch(1)
            val restartedSyncGate = CountDownLatch(1)
            fixture.detailReplyGate = detailGate
            fixture.onAccountListReply = {
                firstAccountsStarted.signalAndAwait { firstAccountsGate.await() }
            }
            val syncReadsBefore: Int
            try {
                model.select(Target.Builtin("slack"))
                withTimeout(10.seconds) { firstAccountsStarted.await() }
                model.await { it.detail.startedAt != null && it.accounts.startedAt != null }
                syncReadsBefore = fixture.syncReads.size
                fixture.onAccountListReply = null
                fixture.syncReplyGate = restartedSyncGate
                val builtin = Target.Builtin("slack")
                policies.savePolicy(builtin, CONNECTOR_SLACK_ACCOUNT, PolicyChoice.AllowHour)
                policies.awaitPolicyFailure()
            } finally {
                fixture.detailReplyGate = null
                fixture.onAccountListReply = null
                fixture.syncReplyGate = null
                restartedSyncGate.countDown()
                detailGate.countDown()
                firstAccountsGate.countDown()
            }
            val loaded = model.await {
                it.detail.data?.entry?.slug == "slack" && it.accounts.data != null
            }
            assertNotNull(loaded.accounts.data?.singleOrNull { it.id == CONNECTOR_SLACK_ACCOUNT })
            assertTrue(fixture.syncReads.size > syncReadsBefore)
        }

    private fun ConnectorUiState.selectedPolicy(id: String) =
        selectedAccountContent?.single { it.id == id }?.policy

    private suspend fun ConnectorModel.prepareCalendarRepair(fixture: ConnectorApiFixture) {
        await { it.connected.data?.get(Target.Builtin("slack")) != null }
        startBrowserAuth(CONNECTOR_CALENDAR_SECONDARY, open = true)
        fixture.reauthorizeCalendar()
    }

    private fun withHeldAccountList(
        exercise: suspend (ConnectorApiFixture, ConnectorModel, release: () -> Unit) -> Unit,
    ) =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.prepareCalendarRepair(fixture)
            val captured = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            fixture.onAccountListReply = {
                captured.signalAndAwait { release.await() }
            }
            try {
                model.checkAuthorization()
                withTimeout(10.seconds) { captured.await() }
                fixture.onAccountListReply = null
                model.setOpen(false)
                exercise(fixture, model, release::countDown)
            } finally {
                fixture.onAccountListReply = null
                release.countDown()
            }
        }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConnectorPermissionReadTest : ConnectorModelTestFixture() {
    private suspend fun ConnectorModel.openCalendarPermissions() {
        setOpen(true, loadBrowse = false)
        select(calendarTarget)
        uiState.first {
            it.accountDirectory.complete && it.detail.data != null && it.accounts.data != null
        }
        showPermissions()
        uiState.first {
            it.permissions.confirmedAt != null && it.permissionGrants.confirmedAt != null
        }
    }

    @Test
    fun failedCatalogAndGrantsWaitForANewEventAfterTheLastAttempt() =
        refreshDuringLastPermissionAttempt(fails = true)

    @Test
    fun queuedChangesRefreshCatalogAndGrantsOnceAfterTheLastAttemptSucceeds() =
        refreshDuringLastPermissionAttempt(fails = false)

    private fun refreshDuringLastPermissionAttempt(fails: Boolean) = runTest {
        val changes = MutableSharedFlow<Unit>()
        val main = StandardTestDispatcher(testScheduler)
        withMainModel(
            main = main,
            transportDispatcher = main,
            permissionInvalidations = changes,
        ) { fixture, model ->
            model.openCalendarPermissions()
            val syncBefore = fixture.syncReads.size
            // Both reads share the test clock. Hold them before either final request reaches HTTP.
            val attempts = mutableListOf<Long>()
            val lastAttempt = CompletableDeferred<Unit>()
            fixture.onToken = {
                attempts += currentTime
                if (currentTime < 18_000L) throw httpError(429, retryAfter = 9)
                lastAttempt.await()
            }
            model.showPermissions()
            advanceTimeBy(1_000)
            changes.emit(Unit)
            advanceTimeBy(17_000)
            runCurrent()
            val budget = listOf(0L, 0L, 9_000L, 9_000L, 18_000L, 18_000L)
            assertEquals(budget, attempts)
            repeat(2) { changes.emit(Unit) }
            runCurrent()

            fixture.onToken = { attempts += currentTime }
            if (fails) {
                lastAttempt.completeExceptionally(httpError(429, retryAfter = 9))
                runCurrent()
                val settled = model.uiState.value
                assertEquals(ConnectorReadFailure.Sustained, settled.permissions.failure)
                assertEquals(ConnectorReadFailure.Sustained, settled.permissionGrants.failure)
                assertAllNull(settled.permissions.startedAt, settled.permissionGrants.startedAt)
                assertEquals(budget, attempts)

                advanceTimeBy(1_000)
                changes.emit(Unit)
            } else {
                lastAttempt.complete(Unit)
            }

            val recovered =
                model.uiState.first {
                    it.permissions.confirmedAt != null && it.permissionGrants.confirmedAt != null
                }
            assertAllNull(recovered.permissions.failure, recovered.permissionGrants.failure)
            val next = if (fails) 19_000L else 18_000L
            assertEquals(budget + listOf(next, next), attempts)
            // Grants reach HTTP on a successful third attempt and on the fresh read via
            // connector-sync.
            assertEquals(syncBefore + if (fails) 1 else 2, fixture.syncReads.size)
            assertTrue(fixture.firewallReads.isEmpty())
        }
    }

    @Test
    fun lateAccountRepliesFromTheSameResyncDoNotRetryFailedGrants() = runTest {
        val changes = MutableSharedFlow<Unit>()
        val main = StandardTestDispatcher(testScheduler)
        withMainModel(
            main = main,
            transportDispatcher = main,
            permissionInvalidations = changes,
        ) { fixture, model ->
            model.openCalendarPermissions()
            // A workspace resync refreshes both accounts and permissions. Hold the account reads.
            val accounts = CompletableDeferred<Unit>()
            fixture.onToken = { accounts.await() }
            model.invalidateRealtime(emptySet(), accountAccessChanged = false, resync = true)
            runCurrent()
            fixture.onToken = null
            val syncBefore = fixture.syncReads.size
            fixture.firewallGrantReadStatus = 503
            // Queue a change while the third grants failure is still on the wire.
            val lastAttempt = RequestBarrier()
            fixture.onPermissionReadReply = {
                if (fixture.syncReads.size == syncBefore + 3) lastAttempt.hold()
            }
            lastAttempt.run {
                changes.emit(Unit)
                lastAttempt.await()
                fixture.onPermissionReadReply = null
                changes.emit(Unit)
                runCurrent()
            }
            val failed = model.uiState.first { it.permissionGrants.failure != null }
            assertNotNull(failed.connected.startedAt)
            assertNotNull(failed.accounts.startedAt)
            assertEquals(syncBefore + 3, fixture.syncReads.size) // Three failed attempts.

            fixture.firewallGrantReadStatus = null
            accounts.complete(Unit)
            model.uiState.first { it.connected.startedAt == null && it.accounts.startedAt == null }
            runCurrent()
            val settled = model.uiState.first { it.permissionGrants.startedAt == null }
            assertAllNull(settled.connected.failure, settled.accounts.failure)
            assertTrue(settled.canEditPermissions)
            assertEquals(ConnectorReadFailure.Sustained, settled.permissionGrants.failure)
            val syncAfterSettled = fixture.syncReads.size

            changes.emit(Unit)
            model.uiState.first { it.permissionGrants.confirmedAt != null }
            assertEquals(syncAfterSettled + 1, fixture.syncReads.size)
            assertTrue(fixture.firewallReads.isEmpty())
        }
    }

    @Test
    fun lateAccountListDoesNotRetryGrantsDeniedWithTheSameOverviewAccounts() {
        val changes = MutableSharedFlow<Unit>()
        withSingleThreadMainModel(permissionInvalidations = changes) { fixture, model ->
            model.setOpen(true, loadBrowse = false)
            model.await { it.connected.data?.get(calendarTarget) != null }
            val accountReply = RequestBarrier()
            var syncBefore = 0
            fixture.onAccountListReply = accountReply::hold
            try {
                model.select(calendarTarget)
                // Account inspection follows its own connector-sync, which must succeed before 403.
                withTimeout(10.seconds) {
                    accountReply.await()
                    model.uiState.first { it.detail.data?.hasPermissions == true }
                }
                syncBefore = fixture.syncReads.size
                fixture.firewallGrantReadStatus = 403
                model.showPermissions()
                val denied = model.await {
                    it.permissionGrants.failure == ConnectorReadFailure.Unavailable
                }
                assertNotNull(denied.accounts.startedAt)
                assertNull(denied.accounts.data)
                assertEquals(syncBefore + 1, fixture.syncReads.size)
                fixture.firewallGrantReadStatus = null
            } finally {
                fixture.onAccountListReply = null
                accountReply.release()
            }

            val settled = model.await { it.accounts.data != null }
            assertEquals(ConnectorPermissionAccess.Denied, settled.permissionAccess)
            assertNull(settled.permissionGrants.data)
            assertEquals(syncBefore + 1, fixture.syncReads.size)

            changes.emit(Unit)
            val recovered = model.await { it.permissionGrants.data != null }
            assertTrue(recovered.canEditPermissions)
            assertEquals(syncBefore + 2, fixture.syncReads.size)
            assertTrue(fixture.firewallReads.isEmpty())
        }
    }

    @Test
    fun reauthorizationRechecksDeniedGrantsWhenOverviewArrivesFirst() =
        checkExternalReauthorization(overviewFirst = true)

    @Test
    fun reauthorizationRechecksDeniedGrantsWhenAccountsArriveFirst() =
        checkExternalReauthorization(overviewFirst = false)

    private fun checkExternalReauthorization(overviewFirst: Boolean) =
        withDeniedCalendarGrants { fixture, model ->
            val syncBefore = fixture.syncReads.size
            val grants = LatchGate()
            fixture.onPermissionReadReply = {
                if (model.uiState.value.permissionGrants.startedAt != null) grants.hold()
            }
            withLatch({ gate ->
                if (overviewFirst) fixture.accountsReplyGate = gate
                else fixture.overviewReplyGate = gate
            }) {
                releaseLatches(grants.release) {
                    fixture.reauthorizeCalendar()
                    model.invalidateExternalChange(calendarTarget, CONNECTOR_CALENDAR_SECONDARY)
                    grants.started.awaitReady()
                    val pending = model.uiState.value
                    assertNotNull(pending.permissionGrants.startedAt)
                    assertEquals(ConnectorPermissionAccess.Denied, pending.permissionAccess)
                }
                val recovered = model.await { it.permissionGrants.data != null }
                assertTrue(recovered.canEditPermissions)
            }
            model.await { it.connected.startedAt == null && it.accounts.startedAt == null }
            assertTrue(fixture.syncReads.size > syncBefore)
            assertTrue(fixture.firewallReads.isEmpty())
        }

    @Test
    fun lateDetailDenialCannotClearReauthorizedGrants() =
        withModel(CONNECTOR_CALENDAR, awaitOverviewFirst = true) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            val detail = LatchGate()
            fixture.detailReplyStarted = detail.started
            fixture.detailReplyGate = detail.release
            releaseLatches(detail.release) {
                fixture.unavailableCatalogSlugs = setOf(CONNECTOR_CALENDAR)
                model.invalidateTarget(calendarTarget)
                detail.started.awaitReady()
                fixture.detailReplyGate = null
                fixture.unavailableCatalogSlugs = emptySet()
                fixture.reauthorizeCalendar()
                fixture.setFirewallGrant(CONNECTOR_CALENDAR, OTHER_CONNECTOR_ENDPOINTS, "deny")
                model.invalidateExternalChange(calendarTarget, CONNECTOR_CALENDAR_SECONDARY)
                model.await {
                    it.permissionGrants.data?.containsKey(OTHER_CONNECTOR_ENDPOINTS) == true
                }
            }
            val settled = model.await { it.detail.startedAt == null }
            assertTrue(settled.canEditPermissions)
            assertNotNull(settled.permissionGrants.data)
        }

    @Test
    fun reauthorizationRestoresPermissionsAfterDetailDenial() =
        withModel(CONNECTOR_CALENDAR, awaitOverviewFirst = true) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            fixture.unavailableCatalogSlugs = setOf(CONNECTOR_CALENDAR)
            model.invalidateTarget(calendarTarget)
            val denied = model.await { it.detail.failure == ConnectorReadFailure.Unavailable }
            assertAllNull(denied.permissions.data, denied.permissionGrants.data)

            val syncBefore = fixture.syncReads.size
            fixture.unavailableCatalogSlugs = emptySet()
            fixture.reauthorizeCalendar()
            model.invalidateExternalChange(calendarTarget, CONNECTOR_CALENDAR_SECONDARY)
            val recovered = model.await {
                it.detail.data != null &&
                    it.permissions.data != null &&
                    it.permissionGrants.data != null
            }
            assertTrue(recovered.canEditPermissions)
            assertTrue(fixture.syncReads.size > syncBefore)
            assertTrue(fixture.firewallReads.isEmpty())
        }

    @Test
    fun reauthorizationUnblocksGrantsAfterCatalogDenial() =
        withModel(CONNECTOR_CALENDAR, awaitOverviewFirst = true) { fixture, model ->
            fixture.denyPermissionReads = true
            model.showPermissions()
            model.await { it.permissions.failure == ConnectorReadFailure.Unavailable }

            fixture.denyPermissionReads = false
            fixture.reauthorizeCalendar()
            model.invalidateExternalChange(calendarTarget, CONNECTOR_CALENDAR_SECONDARY)
            val recovered = model.await {
                it.permissions.data != null && it.permissionGrants.data != null
            }
            assertTrue(recovered.canEditPermissions)
        }

    @Test
    fun confirmedAuthorizationInTheSameModelRechecksDeniedGrants() =
        withDeniedCalendarGrants { fixture, model ->
            val syncBefore = fixture.syncReads.size
            model.startBrowserAuth(CONNECTOR_CALENDAR_SECONDARY, open = true)
            fixture.reauthorizeCalendar()
            model.checkAuthorization()
            model.awaitAuthorized()
            val recovered = model.await { it.permissionGrants.data != null }
            assertTrue(recovered.canEditPermissions)
            assertTrue(fixture.syncReads.size > syncBefore)
            assertTrue(fixture.firewallReads.isEmpty())
        }

    private fun withDeniedCalendarGrants(
        exercise: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        withModel(CONNECTOR_CALENDAR, awaitOverviewFirst = true) { fixture, model ->
            fixture.firewallGrantReadStatus = 403
            model.showPermissions()
            model.await {
                it.permissions.data != null &&
                    it.permissionGrants.failure == ConnectorReadFailure.Unavailable
            }
            fixture.firewallGrantReadStatus = null
            exercise(fixture, model)
        }

    @Test
    fun firewallGrants403ClearsTheDraftAndRecoversOnResume() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            model.editPermissions(listOf("创建和更新日程"), ConnectorFirewallChoice.Deny)
            assertFalse(model.uiState.value.permissionDraft.edits.isEmpty())

            // Sync 403 clears grants and draft while keeping the catalog readable.
            fixture.firewallGrantReadStatus = 403
            model.pauseAndResume()
            val grantsDenied = model.await {
                it.permissionAccess == ConnectorPermissionAccess.Denied &&
                    it.permissionGrants.startedAt == null &&
                    it.accounts.startedAt == null
            }
            assertNull(grantsDenied.permissionGrants.data)
            assertTrue(grantsDenied.permissionDraft.edits.isEmpty())
            assertNotNull(grantsDenied.permissions.data)

            fixture.firewallGrantReadStatus = null
            model.pauseAndResume()
            model.await { it.permissionGrants.data != null }
        }

    @Test
    fun catalog403ClearsGrantsAndTheNextPermissionChangeReportsAGrantsFailure() {
        val changes = MutableSharedFlow<Unit>()
        withModel(
            CONNECTOR_CALENDAR,
            permissionInvalidations = changes,
            awaitOverviewFirst = true,
        ) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            model.editPermissions(listOf("创建和更新日程"), ConnectorFirewallChoice.Deny)
            assertFalse(model.uiState.value.permissionDraft.edits.isEmpty())

            fixture.denyPermissionReads = true
            changes.emit(Unit)
            val catalogDenied = model.await {
                it.permissions.failure == ConnectorReadFailure.Unavailable &&
                    it.permissions.startedAt == null &&
                    it.permissionGrants.startedAt == null
            }
            assertAllNull(catalogDenied.permissions.data, catalogDenied.permissionGrants.data)
            assertTrue(catalogDenied.permissionDraft.edits.isEmpty())

            fixture.denyPermissionReads = false
            fixture.firewallGrantReadStatus = 400
            changes.emit(Unit)
            val failed = model.await {
                it.permissions.data != null && it.permissionGrants.failure != null
            }
            assertEquals(ConnectorReadFailure.Sustained, failed.permissionGrants.failure)
            assertAllNull(failed.permissionGrants.data, failed.permissionGrants.startedAt)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConnectorOverviewReadTest : ConnectorModelTestFixture() {
    @Test
    fun anOlderAccountReplyCannotRestoreAnAccountRemovedByANewerOverview() =
        withModel(CONNECTOR_CALENDAR, awaitOverviewFirst = true) { fixture, model ->
            val original = model.uiState.value.connected.confirmedAt
            val accounts = RequestBarrier()
            accounts.run {
                fixture.onAccountListReply = accounts::hold
                model.pauseAndResume()
                withTimeout(10.seconds) { accounts.await() }
                model.await { it.connected.confirmedAt != original }
                fixture.onAccountListReply = null
                fixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
                model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
                val refreshed = model.await {
                    it.connected.data?.get(calendarTarget)?.accounts?.size == 1
                }
                assertEquals(
                    CONNECTOR_CALENDAR_PRIMARY,
                    refreshed.selectedAccountContent?.single()?.id,
                )
                assertNull(refreshed.currentAccount(CONNECTOR_CALENDAR_SECONDARY))
            }
            val settled = model.await { it.canChangeAccounts && it.accounts.startedAt == null }
            assertEquals(CONNECTOR_CALENDAR_PRIMARY, settled.accounts.data?.single()?.id)
        }

    @Test
    fun firstAccountReplyCannotRestoreMembershipRemovedByANewerOverview() =
        checkFirstAccountReply(denied = false)

    @Test
    fun firstAccountReplyCannotRestoreMembershipAfterANewerOverviewDenial() =
        checkFirstAccountReply(denied = true)

    private fun checkFirstAccountReply(denied: Boolean) =
        withSingleThreadMainModel { fixture, model ->
            model.setOpen(true)
            model.await { it.connected.data?.get(calendarTarget)?.accounts?.size == 2 }
            val accounts = RequestBarrier()
            accounts.run {
                fixture.onAccountListReply = accounts::hold
                model.select(calendarTarget)
                withTimeout(10.seconds) { accounts.await() }
                fixture.onAccountListReply = null
                assertNull(model.uiState.value.accounts.data)
                if (denied) {
                    fixture.rejectOverviewStatus = 403
                    fixture.denyAccountReads = true
                } else fixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
                model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
                val refreshed = model.await {
                    if (denied) it.connected.failure == ConnectorReadFailure.Unavailable
                    else it.connected.data?.get(calendarTarget)?.accounts?.size == 1
                }
                assertFalse(refreshed.canChangeAccounts)
            }

            val settled = model.await { it.accounts.startedAt == null }
            if (denied) {
                assertEquals(ConnectorReadFailure.Unavailable, settled.accounts.failure)
                assertNull(settled.selectedAccountContent)
                assertFalse(settled.canChangeAccounts)
                assertEquals(ConnectorPermissionAccess.Denied, settled.permissionAccess)
            } else {
                assertTrue(settled.canChangeAccounts)
                assertEquals(CONNECTOR_CALENDAR_PRIMARY, settled.accounts.data?.single()?.id)
            }
        }

    @Test
    fun overviewDenialWithdrawsTheOpenAccountListUntilMembershipIsConfirmedAgain() =
        withModel(CONNECTOR_CALENDAR, awaitOverviewFirst = true) { fixture, model ->
            assertEquals(2, model.uiState.value.selectedAccountContent?.size)
            model.openRename(CONNECTOR_CALENDAR_PRIMARY, "Calendar")
            assertNotNull(model.renameEditor)
            fixture.rejectOverviewStatus = 403
            model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
            val denied = model.await { it.connected.failure == ConnectorReadFailure.Unavailable }
            assertNull(denied.selectedAccountContent)
            assertNull(denied.directoryAccounts(calendarTarget))
            assertEquals(ConnectorPermissionAccess.Denied, denied.permissionAccess)
            assertFalse(denied.canChangeAccounts)
            assertNull(model.renameEditor)

            fixture.rejectOverviewStatus = null
            fixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
            model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
            val fresh = model.await { it.connected.data != null }
            assertEquals(
                listOf(CONNECTOR_CALENDAR_PRIMARY),
                fresh.directoryAccounts(calendarTarget)?.map { it.id },
            )
            assertNull(fresh.selectedAccountFailure)
            assertFalse(fresh.canChangeAccounts)
            model.pauseAndResume()
            model.await { it.canChangeAccounts }
        }

    @Test
    fun lateOverviewDenialPreservesANewerServiceConfirmation() =
        withSingleThreadMainModel { fixture, model ->
            val overview = LatchGate()
            releaseLatches(overview.release) {
                fixture.rejectOverviewStatus = 403
                fixture.overviewReplyStarted = overview.started
                fixture.overviewReplyGate = overview.release
                model.setOpen(true)
                overview.started.awaitReady()
                model.select(calendarTarget)
                val query = "工作日历"
                val filter = checkNotNull(ConnectorBrowseFilter.of(query, null))
                model.setFilter(filter)
                val verified = model.await {
                    it.accounts.data != null &&
                        it.browse.data != null &&
                        it.customConnectors.data != null &&
                        it.matches?.entries?.data != null
                }
                assertEquals(2, verified.selectedAccountContent?.size)
                overview.release.countDown()
                val settled = model.await {
                    it.connected.failure == ConnectorReadFailure.Unavailable
                }
                assertEquals(
                    verified.selectedAccountContent,
                    settled.directoryAccounts(calendarTarget),
                )
                assertTrue(settled.canChangeAccounts)
                for (state in listOf(verified, settled)) {
                    val connected =
                        state.connectorCatalog(ConnectorDirectoryScope.Connected, null, "")
                    assertEquals(
                        listOf(calendarTarget),
                        connected.sections?.connected?.map { it.target },
                    )
                    val matches = state.connectorCatalog(ConnectorDirectoryScope.All, filter, query)
                    assertEquals(calendarTarget, matches.sections?.connected?.single()?.target)
                    assertNull(state.directoryAccounts(slackTarget))
                    assertNull(
                        state
                            .connectorCatalog(ConnectorDirectoryScope.Connected, null, "slack")
                            .sections,
                    )
                }
            }
        }

    @Test
    fun syncDenialSupersedesTheFirstOverviewWhileBrandingIsPending() =
        withSingleThreadMainModel { fixture, model ->
            val overview = LatchGate()
            releaseLatches(overview.release) {
                fixture.overviewReplyStarted = overview.started
                fixture.overviewReplyGate = overview.release
                model.setOpen(true)
                overview.started.awaitReady()
                assertNull(model.uiState.value.connected.data)

                fixture.denyAccountReads = true
                fixture.service.directory.install(null)
                model.directoryChanged()
                overview.release.countDown()

                val settled = model.await { it.connected.isConfirmed }
                assertEquals(ConnectorReadFailure.Unavailable, settled.connected.failure)
                assertNull(settled.directoryAccounts(calendarTarget))
            }
        }

    @Test
    fun lateOverviewDenialKeepsOnlyTheServiceVerifiedBeforeReturningToTheList() =
        withModel("slack", awaitOverviewFirst = true) { fixture, model ->
            val overview = LatchGate()
            releaseLatches(overview.release) {
                fixture.rejectOverviewStatus = 403
                fixture.overviewReplyStarted = overview.started
                fixture.overviewReplyGate = overview.release
                model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
                overview.started.awaitReady()
                model.select(calendarTarget)
                val verified = model.await { it.accounts.data != null }
                val accounts = checkNotNull(verified.accounts.data)
                assertEquals(2, accounts.size)
                model.select(null)
                overview.release.countDown()

                val settled = model.await {
                    it.connected.failure == ConnectorReadFailure.Unavailable
                }
                val catalog = settled.connectorCatalog(ConnectorDirectoryScope.Connected, null, "")
                assertEquals(calendarTarget, catalog.sections?.connected?.single()?.target)
                assertEquals(accounts, settled.directoryAccounts(calendarTarget))
                assertNull(settled.directoryAccounts(slackTarget))

                // Reenter without a network read. The newer list is a preview only.
                model.pause()
                model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
                model.select(calendarTarget)
                assertEquals(accounts, model.uiState.value.selectedAccountContent)
                assertFalse(model.uiState.value.canChangeAccounts)
                model.select(slackTarget)
                assertNull(model.uiState.value.selectedAccountContent)

                // A subsequent workspace sync denial withdraws even the newer preview.
                fixture.service.directory.install(null)
                model.directoryChanged()
                model.select(calendarTarget)
                assertNull(model.uiState.value.selectedAccountContent)
            }
        }

    private fun withCalendarOverviewInFlight(
        exercise: suspend (ConnectorApiFixture, ConnectorModel, CountDownLatch) -> Unit,
    ) = withSingleThreadMainModel { fixture, model ->
        model.setOpen(true)
        val initial = model.await { it.connected.data != null }
        assertEquals(2, initial.visibleConnected?.get(calendarTarget)?.accounts?.size)
        fixture.icons = mapOf("slack" to FixtureConnectorIcon("slack-v2"))
        val captured = CountDownLatch(1)
        fixture.overviewReplyStarted = captured
        withLatch({ fixture.overviewReplyGate = it }) { release ->
            model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
            captured.awaitReady()
            exercise(fixture, model, release)
        }
    }

    @Test
    fun anOlderDirectoryOverviewCannotRestoreDeniedServiceAccounts() =
        withCalendarOverviewInFlight { fixture, model, release ->
            fixture.denyAccountReads = true
            model.select(calendarTarget)
            model.await {
                it.slug == CONNECTOR_CALENDAR &&
                    it.accounts.failure == ConnectorReadFailure.Unavailable
            }
            assertNull(model.uiState.value.connected.data?.get(calendarTarget))
            assertNull(model.uiState.value.directoryAccounts(calendarTarget))
            model.select(null)
            assertNull(model.uiState.value.directoryAccounts(calendarTarget))
            release.countDown()
            val settled = model.await { it.connected.startedAt == null }
            assertNull(settled.connected.data?.get(calendarTarget))
            assertNull(settled.directoryAccounts(calendarTarget))
            assertNotNull(settled.connected.data?.get(slackTarget))

            fixture.denyAccountReads = false
            fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
            fixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
            model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
            val fresh = model.await { it.connected.confirmedAt != settled.connected.confirmedAt }
            assertEquals(
                emptyList<ConnectorSavedAccount>(),
                fresh.directoryAccounts(calendarTarget),
            )
        }

    @Test
    fun anOverviewDuringPolicyLoadingCannotRestoreRemovedAccounts() =
        withSingleThreadMainModel { fixture, model ->
            model.setOpen(true)
            model.await { it.connected.data != null }
            val policies = CountDownLatch(1)
            val syncStarted = CountDownLatch(1)
            val overview = LatchGate()
            releaseLatches(policies, overview.release) {
                fixture.syncReplyStarted = syncStarted
                fixture.syncReplyGate = policies
                model.select(calendarTarget)
                syncStarted.awaitReady()
                fixture.syncReplyGate = null
                fixture.syncReplyStarted = null
                model.await { it.accounts.startedAt != null }

                fixture.overviewReplyStarted = overview.started
                fixture.overviewReplyGate = overview.release
                model.invalidateTarget(slackTarget)
                overview.started.awaitReady()

                fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
                fixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
                policies.countDown()
                model.await { it.accounts.data?.isEmpty() == true }
                overview.release.countDown()
                val connected = model.await { it.connected.startedAt == null }.visibleConnected
                assertNull(connected?.get(calendarTarget))
                assertNotNull(connected?.get(slackTarget))
            }
        }
}
