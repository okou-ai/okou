package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.httpError
import ai.okou.android.connectors.ConnectorAccountPolicyChoice as PolicyChoice
import ai.okou.android.connectors.ConnectorTarget as Target
import ai.okou.android.state.ConnectorDirectoryScope
import androidx.lifecycle.viewModelScope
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
            connected.data != null &&
            detail.data != null &&
            accounts.data != null

    private fun assertModelSnapshotsCleared(model: ConnectorModel) {
        assertAllNull(model.uiState.value.browse.data, model.uiState.value.connected.data)
        assertAllNull(model.uiState.value.detail.data, model.uiState.value.accounts.data)
    }

    @Test
    fun directoryPolicyDenialKeepsReadableAccounts() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val ids = checkNotNull(model.uiState.value.selectedAccountContent).map { it.id }
            assertTrue(CONNECTOR_CALENDAR_PRIMARY in ids)
            fixture.denyPolicyReads = true
            model.pauseAndResume()
            val settled = model.await { state ->
                state.accounts.failure == ConnectorReadFailure.Unavailable ||
                    state.accounts.data?.all { it.policy == null } == true
            }
            assertEquals(ids, settled.selectedAccountContent?.map { it.id })

            fixture.denyPolicyReads = false
            model.pauseAndResume()
            model.await { state -> state.accounts.data?.any { it.policy != null } == true }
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
    fun receiptInvalidatesClosedDirectoryWhenAccountsArriveFirst() =
        verifyReceiptAfterAuthorizationHostDisposes(accountsFirst = true)

    @Test
    fun receiptInvalidatesClosedDirectoryWhenDetailArrivesFirst() =
        verifyReceiptAfterAuthorizationHostDisposes(accountsFirst = false)

    private fun verifyReceiptAfterAuthorizationHostDisposes(accountsFirst: Boolean) =
        withModel(CONNECTOR_CALENDAR) { fixture, directory ->
            val calendarTarget = Target.Builtin(CONNECTOR_CALENDAR)
            val slackTarget = Target.Builtin("slack")
            directory.await { it.connected.data?.get(slackTarget) != null }
            val changes = mutableListOf<Pair<Target, String?>>()
            val authorization =
                ConnectorModel(
                    fixture.service,
                    authorized = { true },
                    snapshotClock = TimeSource.Monotonic,
                    onAccountChanged = { target, id ->
                        changes += target to id
                        directory.invalidateExternalChange(target, id)
                    },
                    sessionFailure = { throw it },
                )
            val authJob = authorization.viewModelScope.coroutineContext.job
            val releaseSecondReply = CountDownLatch(1)
            val releaseReceipt = CountDownLatch(1)
            try {
                if (accountsFirst) fixture.detailReplyGate = releaseSecondReply
                else fixture.accountsReplyGate = releaseSecondReply
                authorization.setOpen(true, loadBrowse = false)
                authorization.select(calendarTarget)
                if (accountsFirst)
                    assertNull(authorization.await { it.accounts.data != null }.detail.data)
                else assertNull(authorization.await { it.detail.data != null }.accounts.data)
                releaseSecondReply.countDown()
                authorization.await { it.detail.data != null && it.accounts.data != null }
                authorization.startAuthorization(CONNECTOR_CALENDAR_SECONDARY, "oauth", emptyMap())
                authorization.await {
                    it.action?.busy == false &&
                        it.action.authorization is ConnectorAuthorization.Browser
                }
                authorization.openBrowser { true }
                fixture.reauthorizeCalendar()
                fixture.calendarReadbackReplyGate = releaseReceipt
                authorization.checkAuthorization()
                withContext(Dispatchers.IO) {
                    assertTrue(fixture.calendarReadbackStarted.await(10, TimeUnit.SECONDS))
                }
                authorization.dismissAction()
                authorization.setOpen(false)
                directory.setOpen(false)
                releaseReceipt.countDown()
                authorization.await { it.action?.result == ConnectorResult.Authorized }

                assertEquals(1, fixture.oauthStartRequests.get())
                assertEquals(listOf(calendarTarget to CONNECTOR_CALENDAR_SECONDARY), changes)
                assertNull(directory.uiState.value.selectedAccountContent)
                assertNull(directory.uiState.value.connected.data?.get(calendarTarget))
                assertNotNull(directory.uiState.value.connected.data?.get(slackTarget))

                directory.setOpen(true)
                val refreshed = directory.await {
                    it.selectedAccountContent?.any { account ->
                        account.id == CONNECTOR_CALENDAR_SECONDARY &&
                            account.status == ConnectorAccountStatus.Connected
                    } == true
                }
                assertNotNull(refreshed.selectedAccountContent)
            } finally {
                releaseSecondReply.countDown()
                releaseReceipt.countDown()
                authorization.viewModelScope.cancel()
                withContext(NonCancellable) { authJob.join() }
            }
        }

    @Test
    fun visibleExternalChangeSupersedesAnInFlightOverview() =
        withModel(CONNECTOR_CALENDAR) { fixture, directory ->
            val calendarTarget = Target.Builtin(CONNECTOR_CALENDAR)
            val slackTarget = Target.Builtin("slack")
            directory.await { it.connected.data?.get(calendarTarget) != null }
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.overviewReplyStarted = started
            fixture.overviewReplyGate = release
            releaseLatches(release) {
                directory.resume()
                withContext(Dispatchers.IO) { assertTrue(started.await(10, TimeUnit.SECONDS)) }
                fixture.reauthorizeCalendar()
                directory.invalidateExternalChange(calendarTarget, CONNECTOR_CALENDAR_SECONDARY)
            }
            directory.await {
                it.connected.data?.get(calendarTarget)?.accounts?.any { account ->
                    account.id == CONNECTOR_CALENDAR_SECONDARY &&
                        account.status == ConnectorAccountStatus.Connected
                } == true
            }
            assertNotNull(directory.uiState.value.connected.data?.get(slackTarget))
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
            val restartedPolicyGate = CountDownLatch(1)
            fixture.detailReplyGate = detailGate
            fixture.onAccountListReply = {
                firstAccountsStarted.signalAndAwait { firstAccountsGate.await() }
            }
            try {
                model.select(Target.Builtin("slack"))
                withTimeout(10.seconds) { firstAccountsStarted.await() }
                model.await { it.detail.startedAt != null && it.accounts.startedAt != null }
                fixture.onAccountListReply = null
                fixture.denyPolicyReads = true
                fixture.policyReadReplyGate = restartedPolicyGate
                val builtin = Target.Builtin("slack")
                policies.savePolicy(builtin, CONNECTOR_SLACK_ACCOUNT, PolicyChoice.AllowHour)
                policies.awaitPolicyFailure()
            } finally {
                fixture.detailReplyGate = null
                fixture.onAccountListReply = null
                fixture.policyReadReplyGate = null
                restartedPolicyGate.countDown()
                detailGate.countDown()
                firstAccountsGate.countDown()
            }
            val loaded = model.await {
                it.detail.data?.entry?.slug == "slack" && it.accounts.data != null
            }
            assertNull(loaded.accounts.data?.single { it.id == CONNECTOR_SLACK_ACCOUNT }?.policy)
        }

    @Test
    fun keywordMatchesTrailingRefreshStartsWithoutDebounceAnd404StopsQueuedRerun() =
        runTest(timeout = 15.seconds) {
            withMainModel(
                main = StandardTestDispatcher(testScheduler),
                clock = testTimeSource,
                snapshotClock = testTimeSource,
            ) { fixture, model ->
                model.setOpen(true)
                model.select(Target.Builtin(CONNECTOR_CALENDAR))
                model.uiState.first {
                    it.hasSnapshots()
                }
                runCurrent()
                val query = ConnectorBrowseFilter("calendar", null)
                val firstMatch = CountDownLatch(1)
                val firstGate = CountDownLatch(1)
                val secondMatch = CountDownLatch(1)
                val secondGate = CountDownLatch(1)
                fixture.keywordDiscoveryRequested = firstMatch
                fixture.keywordDiscoveryGate = firstGate
                try {
                    // Interactive keyword edit waits out 250ms debounce before marking startedAt.
                    model.setFilter(query)
                    runCurrent()
                    assertNull(model.uiState.value.matches?.entries?.startedAt)
                    assertEquals(0, fixture.keywordDiscoveryRequests.get())

                    advanceTimeBy(249)
                    runCurrent()
                    assertNull(model.uiState.value.matches?.entries?.startedAt)
                    assertEquals(0, fixture.keywordDiscoveryRequests.get())

                    advanceTimeBy(1)
                    runCurrent()
                    firstMatch.awaitReady()
                    assertNotNull(model.uiState.value.matches?.entries?.startedAt)
                    assertEquals(1, fixture.keywordDiscoveryRequests.get())

                    // Overlapping tab refresh queues a trailing read that starts without
                    // re-debouncing (zero virtual time advance required after request #1 replies).
                    model.enterDirectoryTab(ConnectorDirectoryScope.All)
                    fixture.keywordDiscoveryRequested = secondMatch
                    fixture.keywordDiscoveryGate = secondGate
                    val beforeTrailingTime = testScheduler.currentTime
                    firstGate.countDown()

                    model.uiState.first {
                        it.matches?.entries?.data != null && it.matches.entries.startedAt != null
                    }
                    assertEquals(beforeTrailingTime, testScheduler.currentTime)
                    secondMatch.awaitReady()
                    assertEquals(2, fixture.keywordDiscoveryRequests.get())

                    // Queue another trailing refresh while the 404 attempt is in flight; 404 must
                    // stop the queued rerun cleanly.
                    fixture.discoveryStatusForKeyword = { keyword ->
                        if (keyword == query.keyword) 404 else null
                    }
                    model.enterDirectoryTab(ConnectorDirectoryScope.All)
                    fixture.keywordDiscoveryGate = null
                    secondGate.countDown()

                    val unavailable =
                        model.uiState.first {
                            it.matches?.entries?.failure == ConnectorReadFailure.Unavailable &&
                                it.matches.entries.startedAt == null
                        }
                    runCurrent()
                    assertNull(unavailable.matches?.entries?.data)
                    assertEquals(2, fixture.keywordDiscoveryRequests.get())
                } finally {
                    fixture.keywordDiscoveryRequested = null
                    fixture.keywordDiscoveryGate = null
                    fixture.discoveryStatusForKeyword = null
                    firstGate.countDown()
                    secondGate.countDown()
                }
            }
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
            it.connected.data != null && it.detail.data != null && it.accounts.data != null
        }
        showPermissions()
        uiState.first {
            it.permissions.confirmedAt != null && it.permissionGrants.confirmedAt != null
        }
    }

    @Test
    fun cardReceiptInvalidatesBothSnapshotsWithoutRestartingPermissionRetries() = runTest {
        val changes = MutableSharedFlow<ConnectorPermissionInvalidation>()
        val main = StandardTestDispatcher(testScheduler)
        withMainModel(
            main = main,
            transportDispatcher = main,
            permissionInvalidations = changes,
        ) { fixture, model ->
            model.openCalendarPermissions()

            // Only the catalog and grants refresh here. Fail both before leaving the test clock.
            val attempts = mutableListOf<Long>()
            fixture.onToken = {
                attempts += currentTime
                throw httpError(429, retryAfter = 9)
            }
            suspend fun applyDuringBackoff() {
                model.showPermissions()
                advanceTimeBy(1_000)
                changes.emit(ConnectorPermissionInvalidation.CardApplied("calendar"))
                runCurrent()
            }

            applyDuringBackoff()
            val invalidated = model.uiState.value
            assertAllNull(
                invalidated.permissions.confirmedAt,
                invalidated.permissionGrants.confirmedAt,
            )
            advanceUntilIdle()
            assertEquals(listOf(0L, 0L, 9_000L, 9_000L, 18_000L, 18_000L), attempts)
            val settled = model.uiState.value
            assertEquals(ConnectorReadFailure.Sustained, settled.permissions.failure)
            assertEquals(ConnectorReadFailure.Sustained, settled.permissionGrants.failure)

            attempts.clear()
            applyDuringBackoff()
            model.select(null)
            advanceUntilIdle()
            assertEquals(2, attempts.size)
            val cleared = model.uiState.value
            assertAllNull(cleared.permissions.data, cleared.permissionGrants.data)
        }
    }

    @Test
    fun failedCatalogAndGrantsWaitForANewEventAfterTheLastAttempt() =
        refreshDuringLastPermissionAttempt(fails = true)

    @Test
    fun queuedChangesRefreshCatalogAndGrantsOnceAfterTheLastAttemptSucceeds() =
        refreshDuringLastPermissionAttempt(fails = false)

    private fun refreshDuringLastPermissionAttempt(fails: Boolean) = runTest {
        val changes = MutableSharedFlow<ConnectorPermissionInvalidation>()
        val main = StandardTestDispatcher(testScheduler)
        withMainModel(
            main = main,
            transportDispatcher = main,
            permissionInvalidations = changes,
        ) { fixture, model ->
            model.openCalendarPermissions()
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
            changes.emit(ConnectorPermissionInvalidation.Refresh)
            advanceTimeBy(17_000)
            runCurrent()
            val budget = listOf(0L, 0L, 9_000L, 9_000L, 18_000L, 18_000L)
            assertEquals(budget, attempts)
            repeat(2) { changes.emit(ConnectorPermissionInvalidation.Refresh) }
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
                changes.emit(ConnectorPermissionInvalidation.Refresh)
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
            // Grants reach HTTP at warm-up, on a successful third attempt and on the fresh read.
            assertEquals(if (fails) 2 else 3, fixture.firewallReads.size)
        }
    }

    @Test
    fun lateAccountRepliesFromTheSameResyncDoNotRetryFailedGrants() = runTest {
        val changes = MutableSharedFlow<ConnectorPermissionInvalidation>()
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
            fixture.firewallGrantReadStatus = 503
            // Queue a change while the third grants failure is still on the wire.
            val lastAttempt = RequestBarrier()
            fixture.onPermissionReadReply = {
                if (fixture.firewallReads.size == 4) lastAttempt.hold()
            }
            lastAttempt.run {
                changes.emit(ConnectorPermissionInvalidation.Refresh)
                lastAttempt.await()
                fixture.onPermissionReadReply = null
                changes.emit(ConnectorPermissionInvalidation.Refresh)
                runCurrent()
            }
            val failed = model.uiState.first { it.permissionGrants.failure != null }
            assertNotNull(failed.connected.startedAt)
            assertNotNull(failed.accounts.startedAt)
            assertEquals(4, fixture.firewallReads.size) // Warm-up and three failed attempts.

            fixture.firewallGrantReadStatus = null
            accounts.complete(Unit)
            model.uiState.first { it.connected.startedAt == null && it.accounts.startedAt == null }
            runCurrent()
            val settled = model.uiState.first { it.permissionGrants.startedAt == null }
            assertAllNull(settled.connected.failure, settled.accounts.failure)
            assertTrue(settled.canEditPermissions)
            assertEquals(ConnectorReadFailure.Sustained, settled.permissionGrants.failure)
            assertEquals(4, fixture.firewallReads.size)

            changes.emit(ConnectorPermissionInvalidation.Refresh)
            model.uiState.first { it.permissionGrants.confirmedAt != null }
            assertEquals(5, fixture.firewallReads.size)
        }
    }

    @Test
    fun lateAccountListDoesNotRetryGrantsDeniedWithTheSameOverviewAccounts() {
        val changes = MutableSharedFlow<ConnectorPermissionInvalidation>()
        withSingleThreadMainModel(permissionInvalidations = changes) { fixture, model ->
            model.setOpen(true, loadBrowse = false)
            model.await { it.connected.data?.get(calendarTarget) != null }
            withLatch({ fixture.accountsReplyGate = it }) {
                model.select(calendarTarget)
                model.await { it.detail.data?.hasPermissions == true }
                fixture.firewallGrantReadStatus = 403
                model.showPermissions()
                val denied = model.await {
                    it.permissionGrants.failure == ConnectorReadFailure.Unavailable
                }
                assertNotNull(denied.accounts.startedAt)
                assertNull(denied.accounts.data)
                assertEquals(1, fixture.firewallReads.size)
                fixture.firewallGrantReadStatus = null
            }

            val settled = model.await { it.accounts.data != null }
            assertEquals(ConnectorPermissionAccess.Denied, settled.permissionAccess)
            assertNull(settled.permissionGrants.data)
            assertEquals(1, fixture.firewallReads.size)

            changes.emit(ConnectorPermissionInvalidation.Refresh)
            val recovered = model.await { it.permissionGrants.data != null }
            assertTrue(recovered.canEditPermissions)
            assertEquals(2, fixture.firewallReads.size)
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
            val grants = LatchGate()
            fixture.onPermissionReadReply = grants::hold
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
            assertEquals(2, fixture.firewallReads.size)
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

            fixture.unavailableCatalogSlugs = emptySet()
            fixture.reauthorizeCalendar()
            model.invalidateExternalChange(calendarTarget, CONNECTOR_CALENDAR_SECONDARY)
            val recovered = model.await {
                it.detail.data != null &&
                    it.permissions.data != null &&
                    it.permissionGrants.data != null
            }
            assertTrue(recovered.canEditPermissions)
            assertEquals(2, fixture.firewallReads.size)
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
            model.startBrowserAuth(CONNECTOR_CALENDAR_SECONDARY, open = true)
            fixture.reauthorizeCalendar()
            model.checkAuthorization()
            model.awaitAuthorized()
            val recovered = model.await { it.permissionGrants.data != null }
            assertTrue(recovered.canEditPermissions)
            assertEquals(2, fixture.firewallReads.size)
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
    fun successfulResetKeepsTheCatalogDeadlineAndConfirmedGrants() =
        resetDuringCatalogBackoff(rejected = false)

    @Test
    fun rejectedResetKeepsTheCatalogDeadlineAndDraft() = resetDuringCatalogBackoff(rejected = true)

    @Test
    fun switchingServicesAfterResetStartsAnIndependentCatalogRetry() =
        resetDuringCatalogBackoff(rejected = false, switchService = true)

    private fun resetDuringCatalogBackoff(rejected: Boolean, switchService: Boolean = false) =
        runTest {
            // Waiting for the HTTP write must not advance the model's retry clock.
            val clock = TestCoroutineScheduler()
            val transport = StandardTestDispatcher(testScheduler)
            withMainModel(
                main = UnconfinedTestDispatcher(clock),
                transportDispatcher = transport,
            ) { fixture, model ->
                withContext(transport) {
                    fixture.setFirewallGrant(CONNECTOR_CALENDAR, OTHER_CONNECTOR_ENDPOINTS, "deny")
                    model.openCalendarPermissions()

                    val attempts = mutableListOf<Long>()
                    val throttle: suspend () -> Unit = {
                        attempts += clock.currentTime
                        throw httpError(429, retryAfter = 9)
                    }
                    fixture.onToken = throttle
                    model.showPermissions()
                    runCurrent()
                    // Both reads are waiting. Saving cancels the grants read. Allow one write.
                    clock.advanceTimeBy(1_000)
                    fixture.onToken = { fixture.onToken = throttle }
                    if (rejected) fixture.firewallWriteStatus = 400
                    model.resetPermissions()
                    model.savePermissions()
                    val result =
                        model.uiState.first { it.permissionSave != ConnectorPermissionSave.Saving }
                    runCurrent()
                    assertEquals(listOf(0L, 0L), attempts)
                    if (rejected) {
                        assertEquals(ConnectorPermissionSave.CatalogChanged, result.permissionSave)
                        assertTrue(result.permissionDraft.resetPending)
                    } else {
                        assertEquals(ConnectorPermissionSave.Idle, result.permissionSave)
                        assertTrue(result.confirmedPermissionGrants?.isEmpty() == true)
                    }

                    if (switchService) {
                        // Gmail has no accounts, so only its catalog should be retried.
                        fixture.onToken = null
                        model.select(Target.Builtin("gmail"))
                        model.uiState.first { it.detail.data != null && it.accounts.data != null }
                        fixture.onToken = throttle
                        model.showPermissions()
                        runCurrent()
                    }
                    repeat(2) {
                        clock.advanceUntilIdle()
                        runCurrent()
                    }
                    val expected =
                        if (switchService) listOf(0L, 0L, 1_000L, 10_000L, 19_000L)
                        else listOf(0L, 0L, 9_000L, 18_000L)
                    assertEquals(expected, attempts)
                    assertEquals(1, fixture.firewallWrites.size)
                    val settled = model.uiState.value
                    assertEquals(ConnectorReadFailure.Sustained, settled.permissions.failure)
                    if (!switchService) {
                        assertEquals(result.permissionSave, settled.permissionSave)
                        assertEquals(
                            result.confirmedPermissionGrants,
                            settled.confirmedPermissionGrants,
                        )
                    }
                }
            }
        }

    @Test
    fun firewallGrants403ClearsTheDraftAndRecoversOnResume() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.showPermissions()
            model.await { it.permissions.data != null && it.permissionGrants.data != null }
            model.editPermissions(listOf("创建和更新日程"), ConnectorFirewallChoice.Deny)
            assertFalse(model.uiState.value.permissionDraft.edits.isEmpty())

            // Direct grants 403 clears grants and draft while keeping the catalog readable.
            fixture.firewallGrantReadStatus = 403
            model.pauseAndResume()
            val grantsDenied = model.await {
                it.permissionGrants.failure == ConnectorReadFailure.Unavailable &&
                    it.permissionGrants.startedAt == null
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
        val changes = MutableSharedFlow<ConnectorPermissionInvalidation>()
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
            changes.emit(ConnectorPermissionInvalidation.Refresh)
            val catalogDenied = model.await {
                it.permissions.failure == ConnectorReadFailure.Unavailable &&
                    it.permissions.startedAt == null &&
                    it.permissionGrants.startedAt == null
            }
            assertAllNull(catalogDenied.permissions.data, catalogDenied.permissionGrants.data)
            assertTrue(catalogDenied.permissionDraft.edits.isEmpty())

            fixture.denyPermissionReads = false
            fixture.firewallGrantReadStatus = 400
            changes.emit(ConnectorPermissionInvalidation.Refresh)
            val failed = model.await {
                it.permissions.data != null && it.permissionGrants.failure != null
            }
            assertEquals(ConnectorReadFailure.Sustained, failed.permissionGrants.failure)
            assertAllNull(failed.permissionGrants.data, failed.permissionGrants.startedAt)
        }
    }

    @Test
    fun onePermissionChangeRestoresEmptyGrantsAfterCatalog404() {
        val changes = MutableSharedFlow<ConnectorPermissionInvalidation>()
        withModel(
            CONNECTOR_CALENDAR,
            permissionInvalidations = changes,
            awaitOverviewFirst = true,
        ) { fixture, model ->
            fixture.unavailableCatalogSlugs = setOf(CONNECTOR_CALENDAR)
            withLatch({ fixture.firewallCatalogGate = it }) {
                model.showPermissions()
                model.await { it.permissionGrants.data != null }
            }
            val denied = model.await { it.permissions.failure == ConnectorReadFailure.Unavailable }
            assertNull(denied.permissionGrants.data)

            fixture.unavailableCatalogSlugs = emptySet()
            changes.emit(ConnectorPermissionInvalidation.Refresh)
            val restored = model.await {
                it.permissions.data != null && it.permissionGrants.data != null
            }
            assertTrue(restored.canEditPermissions)
            assertTrue(restored.permissionGrants.data?.isEmpty() == true)
            assertEquals(2, fixture.firewallReads.size)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConnectorOverviewReadTest : ConnectorModelTestFixture() {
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
            release.countDown()
            val overview = model.await { it.connected.startedAt == null }.connected.data
            assertNull(overview?.get(calendarTarget))
            assertNotNull(overview?.get(slackTarget))
        }

    @Test
    fun removedAccountsStayAbsentOnReentryUntilAFreshOverviewConfirmsReconnection() =
        withCalendarOverviewInFlight { fixture, model, release ->
            fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
            fixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
            model.select(calendarTarget)
            val empty = model.await { it.accounts.data?.isEmpty() == true }
            assertNull(empty.visibleConnected?.get(calendarTarget))

            release.countDown()
            val overview = model.await { it.connected.startedAt == null }.visibleConnected
            assertNull(overview?.get(calendarTarget))
            val slack = checkNotNull(overview?.get(slackTarget))
            assertEquals("slack-v2.svg", slack.entry.icon?.url?.pathSegments?.last())

            model.select(null)
            withLatch({ fixture.accountsReplyGate = it }) {
                model.select(calendarTarget)
                val reloading = model.await { it.accounts.startedAt != null }
                assertTrue(reloading.selectedAccountContent?.isEmpty() == true)
                assertFalse(reloading.canChangeAccounts)

                fixture.connectCalendarSecondary()
                model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
                val fresh = model.await { it.visibleConnected?.get(calendarTarget) != null }
                assertEquals(
                    CONNECTOR_CALENDAR_SECONDARY,
                    fresh.selectedAccountContent?.single()?.id,
                )
            }
        }

    @Test
    fun anOverviewDuringPolicyLoadingCannotRestoreRemovedAccounts() =
        withSingleThreadMainModel { fixture, model ->
            model.setOpen(true)
            model.await { it.connected.data != null }
            val policies = CountDownLatch(1)
            val overview = LatchGate()
            releaseLatches(policies, overview.release) {
                fixture.policyReadReplyGate = policies
                model.select(calendarTarget)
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

    @Test
    fun aNewerOverviewCanRemoveAccountsWhileAnOlderDetailReadFinishes() =
        withSingleThreadMainModel { fixture, model ->
            model.setOpen(true)
            model.await { it.connected.data != null }
            val accounts = LatchGate()
            val overview = LatchGate()
            releaseLatches(accounts.release, overview.release) {
                fixture.onAccountListReply = accounts::hold
                model.select(calendarTarget)
                accounts.started.awaitReady()

                fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
                fixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
                fixture.overviewReplyStarted = overview.started
                fixture.overviewReplyGate = overview.release
                model.invalidateTarget(slackTarget)
                overview.started.awaitReady()

                accounts.release.countDown()
                model.await { it.accounts.data?.size == 2 }
                model.select(null)
                overview.release.countDown()
                val connected = model.await { it.connected.startedAt == null }.visibleConnected
                assertNull(connected?.get(calendarTarget))
                assertNotNull(connected?.get(slackTarget))
            }
        }

    private fun withOverviewAndDetailPending(
        loadBrowse: Boolean,
        exercise: suspend (ConnectorApiFixture, ConnectorModel, CountDownLatch) -> Unit,
    ) = withSingleThreadMainModel { fixture, model ->
        val overview = LatchGate()
        val detail = CountDownLatch(1)
        releaseLatches(overview.release, detail) {
            fixture.overviewReplyStarted = overview.started
            fixture.overviewReplyGate = overview.release
            fixture.detailReplyGate = detail
            model.setOpen(true, loadBrowse = loadBrowse)
            overview.started.awaitReady()
            fixture.authorizeGmail()
            exercise(fixture, model, overview.release)
        }
    }

    @Test
    fun firstOverviewKeepsReopenedAccountsWhileServiceDetailIsPending() =
        withOverviewAndDetailPending(loadBrowse = true) { fixture, model, release ->
            val catalog = checkNotNull(model.await { it.browse.data != null }.browse.data)
            val gmail = catalog.entries.single { it.slug == "gmail" }
            model.select(gmail.target)
            model.await { it.accounts.data?.singleOrNull()?.id == CONNECTOR_GMAIL_ACCOUNT }

            model.select(null)
            withLatch({ fixture.accountsReplyGate = it }) {
                model.select(gmail.target)
                val pending = model.await { it.accounts.startedAt != null }
                assertEquals(CONNECTOR_GMAIL_ACCOUNT, pending.selectedAccountContent?.single()?.id)

                release.countDown()
                val settled = model.await { it.connected.startedAt == null }
                assertEquals(CONNECTOR_GMAIL_ACCOUNT, settled.selectedAccountContent?.single()?.id)
                assertFalse(settled.canChangeAccounts)
            }
        }

    @Test
    fun firstOverviewKeepsSearchAccountAfterQueryChangesBeforeDetailLoads() =
        withOverviewAndDetailPending(loadBrowse = false) { _, model, release ->
            model.setFilter(ConnectorBrowseFilter("gmail", null))
            val found = model.await { it.matches?.entries?.data != null }
            val gmail =
                checkNotNull(found.matches?.entries?.data).entries.single { it.slug == "gmail" }
            model.select(gmail.target, gmail)
            model.await { it.accounts.data?.singleOrNull()?.id == CONNECTOR_GMAIL_ACCOUNT }

            model.select(null)
            model.setFilter(ConnectorBrowseFilter("slack", null))
            release.countDown()
            val connected = model.await { it.connected.startedAt == null }.visibleConnected
            assertEquals(
                CONNECTOR_GMAIL_ACCOUNT,
                connected?.get(gmail.target)?.accounts?.single()?.id,
            )
        }

    @Test
    fun firstOverviewSuppliesArtworkAndKeepsNewerAccountsAcrossServiceSwitches() =
        withSingleThreadMainModel { fixture, model ->
            fixture.removeAccount(CONNECTOR_SLACK_ACCOUNT)
            val captured = CountDownLatch(1)
            fixture.overviewReplyStarted = captured
            fixture.icons = mapOf(CONNECTOR_CALENDAR to FixtureConnectorIcon("calendar-v2"))
            withLatch({ fixture.overviewReplyGate = it }) { release ->
                model.setOpen(true)
                captured.awaitReady()

                model.await { it.browse.data != null }
                fixture.addAccount("slack", CONNECTOR_SLACK_ACCOUNT)
                fixture.icons = mapOf("slack" to FixtureConnectorIcon("slack-v2"))
                model.select(slackTarget)
                model.await { it.detail.data != null && it.accounts.data?.size == 1 }

                fixture.icons = emptyMap()
                fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
                model.select(calendarTarget)
                model.await { it.detail.data != null && it.accounts.data?.size == 1 }

                release.countDown()
                val overview =
                    checkNotNull(model.await { it.connected.startedAt == null }.visibleConnected)
                val slack = overview.getValue(slackTarget)
                assertEquals(CONNECTOR_SLACK_ACCOUNT, slack.accounts.single().id)
                assertEquals("slack-v2.svg", slack.entry.icon?.url?.pathSegments?.last())
                val calendar = overview.getValue(calendarTarget)
                assertEquals(CONNECTOR_CALENDAR_SECONDARY, calendar.accounts.single().id)
                assertEquals("calendar-v2.svg", calendar.entry.icon?.url?.pathSegments?.last())
            }
        }
}
