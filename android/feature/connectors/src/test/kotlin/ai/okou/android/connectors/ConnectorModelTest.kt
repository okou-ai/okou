package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_AUTHORIZATION_URL
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_DEVICE_ACCOUNT
import ai.okou.android.CONNECTOR_DEVICE_EXAMPLE
import ai.okou.android.CONNECTOR_EXAMPLE_DEVICE_CODE
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.CONNECTOR_MANUAL_EXAMPLE
import ai.okou.android.CONNECTOR_OAUTH_ATTEMPT
import ai.okou.android.CONNECTOR_SLACK_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.FixtureConnectorIcon
import ai.okou.android.state.ConnectorDirectoryScope
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class ConnectorModelTestFixture {
    protected suspend fun withMainModel(
        main: CoroutineDispatcher,
        configure: (ConnectorApiFixture) -> Unit = {},
        includeGrantExamples: Boolean = false,
        includeStravaExample: Boolean = false,
        clock: TimeSource = TimeSource.Monotonic,
        snapshotClock: TimeSource = clock,
        wallClock: Clock = Clock.System,
        isAuthorized: () -> Boolean = { true },
        permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
        realtimeInvalidations: Flow<ConnectorRealtimeInvalidation> = emptyFlow(),
        onAccountChanged: ((ConnectorTarget, String?) -> Unit)? = null,
        onPermissionsSaved: () -> Unit = {},
        onSessionFailure: (Exception) -> Unit = {
            throw AssertionError("Unexpected session failure", it)
        },
        exercise: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        ConnectorApiFixture(includeGrantExamples, includeStravaExample = includeStravaExample)
            .use { fixture ->
                configure(fixture)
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
                                                snapshotClock = snapshotClock,
                                                wallClock = wallClock,
                                                permissionInvalidations = permissionInvalidations,
                                                realtimeInvalidations = realtimeInvalidations,
                                                onAccountChanged = onAccountChanged,
                                                onPermissionsSaved = onPermissionsSaved,
                                                sessionFailure = onSessionFailure,
                                            )
                                        }
                                    },
                                )[ConnectorModel::class]
                        val modelJob = model.viewModelScope.coroutineContext.job
                        try {
                            exercise(fixture, model)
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

    protected fun withModel(
        slug: String,
        configure: (ConnectorApiFixture) -> Unit = {},
        includeGrantExamples: Boolean = false,
        includeStravaExample: Boolean = false,
        clock: TimeSource = TimeSource.Monotonic,
        permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
        onPermissionsSaved: () -> Unit = {},
        awaitOverviewFirst: Boolean = false,
        exercise: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            withMainModel(
                main = main,
                configure = configure,
                includeGrantExamples = includeGrantExamples,
                includeStravaExample = includeStravaExample,
                clock = clock,
                permissionInvalidations = permissionInvalidations,
                onPermissionsSaved = onPermissionsSaved,
            ) { fixture, model ->
                model.setOpen(true)
                if (awaitOverviewFirst) model.await { it.connected.data != null }
                model.select(ConnectorTarget.Builtin(slug))
                model.await { it.detail.data != null && it.accounts.data != null }
                exercise(fixture, model)
            }
        }
    }

    protected suspend fun ConnectorModel.await(predicate: (ConnectorUiState) -> Boolean) =
        withTimeout(10.seconds) { uiState.first(predicate) }

    protected suspend fun ConnectorMemberPolicyStore.awaitPolicyFailure() =
        withTimeout(10.seconds) {
            state
                .first { it.policyFailures.isNotEmpty() && it.pendingPolicies.isEmpty() }
                .policyFailures
                .single()
        }

    protected suspend fun CountDownLatch.awaitReady() {
        withContext(Dispatchers.IO) { assertTrue(await(10, TimeUnit.SECONDS)) }
    }

    protected suspend fun <T> withLatch(
        attach: (CountDownLatch) -> Unit,
        block: suspend (CountDownLatch) -> T,
    ): T {
        val latch = CountDownLatch(1)
        attach(latch)
        return try {
            block(latch)
        } finally {
            latch.countDown()
        }
    }

    protected fun ConnectorModel.pauseAndResume() {
        pause()
        resume()
    }

    protected fun ConnectorModel.reopen() {
        setOpen(false)
        setOpen(true)
    }

    protected suspend fun ConnectorModel.awaitProblem(problem: ConnectorProblem) = await {
        it.action?.problem == problem && !it.action.busy
    }

    protected suspend fun ConnectorModel.awaitAuthorized() = await {
        it.action?.result == ConnectorResult.Authorized
    }

    protected suspend fun ConnectorModel.startBrowserAuth(
        accountId: String? = null,
        open: Boolean = false,
        verifyUrl: Boolean = false,
    ) {
        startAuthorization(accountId, "oauth", emptyMap())
        await {
            it.action?.busy == false && it.action.authorization is ConnectorAuthorization.Browser
        }
        if (open) {
            openBrowser { url ->
                if (verifyUrl) assertEquals(CONNECTOR_AUTHORIZATION_URL, url.toString())
                true
            }
        }
    }

    protected suspend fun ConnectorModel.startDeviceAuth(
        open: Boolean = false,
    ): ConnectorAuthorization.Device {
        startAuthorization(null, "device-auth", emptyMap())
        val ready = await {
            it.action?.busy == false && it.action.authorization is ConnectorAuthorization.Device
        }
        if (open) openBrowser { true }
        return ready.action?.authorization as ConnectorAuthorization.Device
    }

    protected fun ConnectorUiState.account(slug: String, id: String) =
        accountsFor(slug).single { it.id == id }

    protected fun ConnectorApiFixture.scopedAccountReads(slug: String = CONNECTOR_CALENDAR) =
        chatConnectorReads.count {
            it == "/api/connector-accounts/connections" to slug
        }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConnectorModelTest : ConnectorModelTestFixture() {
    @Test
    fun leavingConnectorBrowseCancelsItsPendingDefaultDiscovery() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val catalog = model.await { it.browse.data != null }.browse.data
            model.pause()
            withLatch({ fixture.discoveryGate = it }) {
                model.resume()
                model.await { it.browse.startedAt != null }

                model.setOpen(true, loadBrowse = false)

                assertNull(model.uiState.value.browse.startedAt)
                assertEquals(catalog, model.uiState.value.browse.data)
            }
        }

    @Test
    fun discoveryDispatchTimeSurvivesRetryAndEndsWithItsQuery() {
        val clock = TestTimeSource()
        withModel(CONNECTOR_CALENDAR, clock = clock) { fixture, model ->
            model.await { it.browse.data != null && it.connected.data != null }
            val query = ConnectorBrowseFilter("calendar", null)
            val next = ConnectorBrowseFilter("no matching service", null)
            val initial = CountDownLatch(1)
            val initialReply = CountDownLatch(1)
            val retry = CountDownLatch(1)
            val retryReply = CountDownLatch(1)
            val attempts = AtomicInteger()
            fixture.discoveryRetryAfterSeconds = 0
            fixture.failDiscoveryForKeyword = { keyword ->
                when {
                    keyword != query.keyword -> false
                    attempts.incrementAndGet() == 1 -> {
                        initial.countDown()
                        initialReply.await()
                        true
                    }
                    else -> {
                        retry.countDown()
                        retryReply.await()
                        false
                    }
                }
            }
            try {
                model.setFilter(query)
                assertNull(model.uiState.value.matches?.entries?.startedAt)
                clock += 1.seconds
                initial.awaitReady()
                val dispatch = checkNotNull(model.uiState.value.matches?.entries?.startedAt)
                assertEquals(Duration.ZERO, dispatch.elapsedNow())

                clock += 1.seconds
                initialReply.countDown()
                retry.awaitReady()
                assertEquals(dispatch, model.uiState.value.matches?.entries?.startedAt)
                assertEquals(1.seconds, dispatch.elapsedNow())

                model.setFilter(next)
                assertEquals(next, model.uiState.value.matches?.filter)
                assertNull(model.uiState.value.matches?.entries?.startedAt)
                retryReply.countDown()
                val result = model.await { it.matches?.entries?.data != null }.matches
                assertEquals(next, result?.filter)
                assertTrue(result?.entries?.data?.entries?.isEmpty() == true)
                assertNull(result?.entries?.startedAt)
                assertEquals(2, attempts.get())
            } finally {
                initialReply.countDown()
                retryReply.countDown()
            }
        }
    }

    @Test
    fun catalogDenialClearsTheVisibleCategoryAndReportsUnavailable() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val email = ConnectorBrowseFilter(null, "email")
            model.setFilter(email)
            model.await { it.browse.data != null && it.matches?.entries?.data != null }

            fixture.denyDefaultDiscovery = true
            model.resume()
            val unavailable = model.await { it.browse.failure == ConnectorReadFailure.Unavailable }
            assertEquals(email, unavailable.matches?.filter)
            assertNull(unavailable.matches?.entries?.data)
            assertEquals(ConnectorReadFailure.Unavailable, unavailable.matches?.entries?.failure)
        }

    @Test
    fun openContentSurvivesExpiryButReentryWithholdsExpiredScopes() {
        val clock = TestTimeSource()
        withModel(CONNECTOR_CALENDAR, clock = clock) { _, model ->
            model.showPermissions()
            model.await {
                it.browse.data != null &&
                    it.permissions.data != null &&
                    it.connected.data != null &&
                    it.permissionGrants.data != null
            }

            model.pause()
            clock += 9.minutes
            model.reopen()
            model.showPermissions()
            val restored = model.uiState.value
            assertEquals(CONNECTOR_CALENDAR, restored.detail.data?.entry?.slug)
            assertTrue(restored.accountsFor(CONNECTOR_CALENDAR).isNotEmpty())
            assertFalse(restored.canChangeAccounts)
            assertTrue(restored.permissions.data?.permissions?.isNotEmpty() == true)
            assertTrue(restored.permissionGrants.data != null)

            clock += 1.minutes
            assertEquals(restored, model.uiState.value)

            model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
            assertNull(model.uiState.value.connected.data)
            assertEquals(restored.browse, model.uiState.value.browse)
            assertEquals(restored.detail, model.uiState.value.detail)

            model.enterDirectoryTab(ConnectorDirectoryScope.All)
            assertNull(model.uiState.value.browse.data)
            assertNull(model.uiState.value.connected.data)
            assertEquals(restored.detail, model.uiState.value.detail)

            model.hidePermissions()
            model.showPermissions()
            assertNull(model.uiState.value.permissions.data)
            assertNull(model.uiState.value.permissionGrants.data)
            model.reopen()
            val expired = model.uiState.value
            assertNull(expired.browse.data)
            assertNull(expired.connected.data)
            assertNull(expired.detail.data)
            assertTrue(expired.accountsFor(CONNECTOR_CALENDAR).isEmpty())

            model.resume()
            model.await {
                it.detail.data?.entry?.slug == CONNECTOR_CALENDAR && it.canChangeAccounts
            }
        }
    }

    @Test
    fun returningToDirectoryScopesRestoresResultsIncludingConfirmedEmpty() {
        val clock = TestTimeSource()
        withModel(CONNECTOR_CALENDAR, clock = clock) { _, model ->
            val email = ConnectorBrowseFilter(null, "email")
            val missing = ConnectorBrowseFilter("no matching service", null)
            model.setFilter(email)
            val emailResult = model.await { it.matches?.entries?.data != null }.matches
            model.setFilter(missing)
            model.await { it.matches?.filter == missing && it.matches.entries.data != null }

            model.pause()
            model.setFilter(email)
            assertEquals(emailResult, model.uiState.value.matches)
            model.setFilter(missing)
            assertEquals(
                emptyList<ConnectorEntry>(),
                model.uiState.value.matches?.entries?.data?.entries,
            )

            clock += 10.minutes
            assertEquals(
                emptyList<ConnectorEntry>(),
                model.uiState.value.matches?.entries?.data?.entries,
            )
            model.setFilter(email)
            assertNull(model.uiState.value.matches?.entries?.data)
            model.setFilter(missing)
            assertNull(model.uiState.value.matches?.entries?.data)
        }
    }

    @Test
    fun returningToAFreshFilterShowsItsMatchesWhileRevalidating() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val email = ConnectorBrowseFilter(null, "email")
            model.setFilter(email)
            val cached = checkNotNull(model.await { it.matches?.entries?.data != null }.matches)
            val entries = checkNotNull(cached.entries.data).entries
            assertTrue(entries.isNotEmpty())
            model.setFilter(null)
            fixture.unavailableCatalogSlugs = entries.map { it.slug }.toSet()

            model.setFilter(email)
            assertEquals(cached, model.uiState.value.matches)
            val updated = model.await { it.matches?.entries?.data?.entries?.isEmpty() == true }
            assertEquals(email, updated.matches?.filter)
        }

    @Test
    fun returningToServiceKeepsPermissionsAndUsesTheLatestAccountOverview() =
        withModel(CONNECTOR_CALENDAR, awaitOverviewFirst = true) { fixture, model ->
            val calendarTarget = ConnectorTarget.Builtin(CONNECTOR_CALENDAR)
            model.showPermissions()
            val first = model.await { it.permissions.data != null }
            model.select(ConnectorTarget.Builtin("slack"))
            model.await { it.detail.data?.entry?.slug == "slack" }
            fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
            model.resume()
            model.await { it.connected.data?.get(calendarTarget)?.accounts?.size == 1 }

            fixture.failAccountReads = true
            fixture.accountRetryAfterSeconds = 0
            model.select(calendarTarget)
            val revisited = model.uiState.value
            assertEquals(first.detail.data, revisited.detail.data)
            assertEquals(first.permissions.data, revisited.permissions.data)
            assertNull(revisited.accounts.data)
            assertFalse(
                revisited.accountsFor(CONNECTOR_CALENDAR).any {
                    it.id == CONNECTOR_CALENDAR_PRIMARY
                },
            )
            assertEquals(1, revisited.accountsFor(CONNECTOR_CALENDAR).size)

            val refreshing = model.await { it.accounts.failureRound != null }
            assertEquals(first.permissions.data, refreshing.permissions.data)
            model.startAuthorization(null, "oauth", emptyMap())
            assertNull(model.uiState.value.action)

            fixture.failAccountReads = false
            model.resume()
            val retrying = model.uiState.value
            assertEquals(refreshing.accounts.failureRound, retrying.accounts.failureRound)
            assertEquals(refreshing.selectedAccountContent, retrying.selectedAccountContent)
            assertFalse(retrying.canChangeAccounts)
            val confirmed = model.await { it.canChangeAccounts }
            assertNull(confirmed.accounts.failureRound)
            assertEquals(1, confirmed.selectedAccountContent?.size)
        }

    @Test
    fun coldDetailReadClockEndsWhenSelectionIsRetired() {
        val clock = TestTimeSource()
        withModel(CONNECTOR_CALENDAR, clock = clock) { fixture, model ->
            withLatch({ fixture.detailReplyGate = it }) { reply ->
                model.select(ConnectorTarget.Builtin("slack"))
                val pending = model.await {
                    it.detail.startedAt != null && it.accounts.data != null
                }
                assertNull(pending.detail.data)
                assertEquals(0.seconds, pending.detail.startedAt?.elapsedNow())

                model.select(null)
                assertNull(model.uiState.value.detail.startedAt)
                model.pause()
                model.select(ConnectorTarget.Builtin("slack"))
                assertNull(model.uiState.value.detail.startedAt)
                model.resume()
                val replacement = model.await { it.detail.startedAt != null }
                assertTrue(pending.detail.startedAt !== replacement.detail.startedAt)
                reply.countDown()
                val loaded = model.await { it.detail.data?.entry?.slug == "slack" }
                assertNull(loaded.detail.startedAt)
            }
        }
    }

    @Test
    fun unavailableCatalogDetailDiscardsRetainedMetadataAndPermissions() =
        withModel("gmail") { fixture, model ->
            val gmailTarget = ConnectorTarget.Builtin("gmail")
            val slackTarget = ConnectorTarget.Builtin("slack")
            model.showPermissions()
            model.await { it.permissions.data != null }
            model.select(slackTarget)
            model.await { it.detail.data?.entry?.slug == "slack" }
            fixture.unavailableCatalogSlugs = setOf("gmail")

            model.select(gmailTarget)
            assertEquals("gmail", model.uiState.value.detail.data?.entry?.slug)
            val unavailable = model.await { it.detail.failure != null }
            assertNull(unavailable.detail.data)
            assertNull(unavailable.permissions.data)

            model.select(slackTarget)
            model.pause()
            model.select(gmailTarget)
            assertNull(model.uiState.value.detail.data)
            assertNull(model.uiState.value.permissions.data)
            assertEquals(ConnectorReadFailure.Unavailable, model.uiState.value.detail.failure)
            assertEquals(ConnectorReadFailure.Unavailable, model.uiState.value.permissions.failure)
        }

    @Test
    fun aFailedRenameLeavesAnInFlightDirectoryLoadRunning() {
        val releaseDiscovery = CountDownLatch(1)
        withModel(CONNECTOR_CALENDAR, configure = { it.discoveryGate = releaseDiscovery }) {
            fixture,
            model ->
            model.await { it.connected.data != null }
            fixture.loseRenameReply = true
            model.rename(CONNECTOR_CALENDAR_PRIMARY, "Meeting calendar")
            model.awaitProblem(ConnectorProblem.Failed)
            releaseDiscovery.countDown()

            val directory = model.await { it.browse.data != null }
            assertEquals(
                "工作日历",
                directory.account(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY).displayName,
            )

            model.resume()
            val refreshed = model.await {
                it.accountsFor(CONNECTOR_CALENDAR).any { account ->
                    account.id == CONNECTOR_CALENDAR_PRIMARY &&
                        account.displayName == "Meeting calendar"
                }
            }
            assertEquals(
                "Meeting calendar",
                refreshed.account(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY).displayName,
            )
            assertEquals(1, fixture.renameRequests.get())
        }
    }

    @Test
    fun disconnectingTheLastAccountKeepsTheSelectedService() =
        withModel("slack") { _, model ->
            val slackTarget = ConnectorTarget.Builtin("slack")
            model.await { it.connected.data?.containsKey(slackTarget) == true }
            model.prepareDisconnect(CONNECTOR_SLACK_ACCOUNT)
            model.await { it.impact?.read?.data != null }

            model.disconnect(CONNECTOR_SLACK_ACCOUNT)

            val disconnected = model.await { it.action?.result == ConnectorResult.Disconnected }
            assertEquals("slack", disconnected.detail.data?.entry?.slug)
            assertEquals(emptyList<ConnectorSavedAccount>(), disconnected.accountsFor("slack"))
            assertFalse(requireNotNull(disconnected.connected.data).containsKey(slackTarget))
        }

    @Test
    fun policyReceiptsUpdateDirectoryOptimisticallyAndConfirm() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val policies = model.memberPolicies
            val calendarTarget = ConnectorTarget.Builtin(CONNECTOR_CALENDAR)
            val id = CONNECTOR_CALENDAR_PRIMARY
            fun directoryPolicy() = model.uiState.value.account(CONNECTOR_CALENDAR, id).policy
            fun displayedDirectoryEnabled() =
                policies.state.value.displayedPolicy(calendarTarget, id, directoryPolicy())?.enabled

            withLatch({ fixture.policyWriteReplyGate = it }) {
                model.setMemberPolicy(id, ConnectorAccountPolicyChoice.Deny)
                assertNull(model.uiState.value.action)
                assertTrue(model.uiState.value.canChangeAccounts)
                assertEquals(false, displayedDirectoryEnabled())
            }
            fixture.policyWriteReplyGate = null
            model.await { it.account(CONNECTOR_CALENDAR, id).policy?.enabled == false }
            assertEquals(false, displayedDirectoryEnabled())
        }

    @Test
    fun directoryPolicyErrorsInvalidateMissingAndForbiddenAccountsWithoutLocking() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val calendarTarget = ConnectorTarget.Builtin(CONNECTOR_CALENDAR)
            val id = CONNECTOR_CALENDAR_PRIMARY
            fixture.rejectPolicyWrite = 403
            model.setMemberPolicy(id, ConnectorAccountPolicyChoice.Deny)
            val forbidden = model.memberPolicies.awaitPolicyFailure()
            assertEquals(calendarTarget, forbidden.value.target)
            assertNull(model.uiState.value.action)
            assertNull(model.uiState.value.account(CONNECTOR_CALENDAR, id).policy)
            model.memberPolicies.dismissPolicyFailure(forbidden)

            fixture.rejectPolicyWrite = null
            model.pauseAndResume()
            model.await { it.account(CONNECTOR_CALENDAR, id).policy?.enabled == true }

            fixture.removeAccount(id)
            model.setMemberPolicy(id, ConnectorAccountPolicyChoice.Deny)
            val missing = model.memberPolicies.awaitPolicyFailure()
            assertEquals(calendarTarget, missing.value.target)
            model.await { it.accountsFor(CONNECTOR_CALENDAR).none { account -> account.id == id } }
        }

    @Test
    fun leavingServiceDetailSuppressesLateDirectoryPolicyFailures() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val id = CONNECTOR_CALENDAR_PRIMARY
            fixture.rejectPolicyWrite = 400
            withLatch({ fixture.policyWriteReplyGate = it }) {
                model.setMemberPolicy(id, ConnectorAccountPolicyChoice.Deny)
                fixture.policyWriteReplyStarted.awaitReady()
                model.select(null)
            }
            withTimeout(10.seconds) {
                model.memberPolicies.state.first { it.pendingPolicies.isEmpty() }
            }
            assertTrue(model.memberPolicies.state.value.policyFailures.isEmpty())
        }

    @Test
    fun connectedAccountsRefreshWhileDiscoveryIsRetrying() =
        withModel(CONNECTOR_CALENDAR, configure = { it.failDiscovery = true }) { fixture, model ->
            model.await {
                it.browse.data == null &&
                    it.accountsFor("slack").singleOrNull()?.status ==
                        ConnectorAccountStatus.Reauthorize
            }

            assertNull(model.uiState.value.browse.failure)
            fixture.removeAccount(CONNECTOR_SLACK_ACCOUNT)
            model.resume()

            val refreshed = model.await {
                it.connected.data?.containsKey(ConnectorTarget.Builtin("slack")) == false
            }
            assertEquals(2, refreshed.accountsFor(CONNECTOR_CALENDAR).size)
        }

    @Test
    fun accountReadKeepsNewArtworkFromTheConnectedOverview() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val calendarTarget = ConnectorTarget.Builtin(CONNECTOR_CALENDAR)
            val current = model.await { it.connected.data?.containsKey(calendarTarget) == true }
            val previousIcon = checkNotNull(current.detail.data?.entry?.icon)
            val updatedAsset = "calendar-v2"
            fixture.icons = mapOf(CONNECTOR_CALENDAR to FixtureConnectorIcon(updatedAsset))
            model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
            val updated = model.await {
                it.connected.data?.get(calendarTarget)?.entry?.icon?.url?.pathSegments?.last() ==
                    "$updatedAsset.svg"
            }
            val updatedIcon = checkNotNull(updated.connected.data?.get(calendarTarget)?.entry?.icon)

            withLatch({ fixture.detailReplyGate = it }) {
                model.select(null)
                model.select(calendarTarget)
                val readback = model.await { it.accounts.data != null }
                assertEquals(previousIcon, readback.detail.data?.entry?.icon)
                assertEquals(
                    updatedIcon,
                    readback.connected.data?.get(calendarTarget)?.entry?.icon,
                )
            }
            model.await { it.detail.data?.entry?.icon == updatedIcon }
        }

    @Test
    fun refreshKeepsTheLastResultsAndClearsTheErrorWhenItSucceeds() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val cached = model.await { it.browse.data != null }.browse.data
            fixture.discoveryRetryAfterSeconds = 0
            fixture.failDiscovery = true
            model.pauseAndResume()
            val first = model.await { it.browse.failureRound != null }.browse
            model.pauseAndResume()
            val second = model.await { it.browse.failureRound != first.failureRound }.browse
            assertEquals(first.failure, second.failure)
            assertTrue(checkNotNull(second.failureRound) > checkNotNull(first.failureRound))
            assertEquals(cached, second.data)
            model.pause()

            val requested = CountDownLatch(1)
            fixture.discoveryRequested = requested
            fixture.failDiscovery = false
            withLatch({ fixture.discoveryGate = it }) {
                model.resume()
                requested.awaitReady()
                val refreshing = model.uiState.value
                assertEquals(cached, refreshing.browse.data)
                assertEquals(second.failureRound, refreshing.browse.failureRound)
            }
            assertEquals(cached, model.await { it.browse.failureRound == null }.browse.data)
        }

    @Test
    fun aNewColdReadClearsThePreviousFailureWhileItsResponseIsPending() =
        withModel(
            CONNECTOR_CALENDAR,
            configure = {
                it.discoveryRetryAfterSeconds = 0
                it.failDiscovery = true
            },
        ) { fixture, model ->
            assertNull(model.await { it.browse.failureRound != null }.browse.data)
            model.pause()
            val requested = CountDownLatch(1)
            fixture.discoveryRequested = requested
            fixture.failDiscovery = false
            withLatch({ fixture.discoveryGate = it }) {
                model.resume()
                requested.awaitReady()
                val pending = model.uiState.value.browse
                assertNull(pending.failure)
                assertNull(pending.data)
            }
            assertNull(model.await { it.browse.data != null }.browse.failureRound)
        }

    @Test
    fun overlappingDirectoryRefreshQueuesTrailingReadForBrowseConnectedAndCustom() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            withMainModel(main = main) { fixture, model ->
                val firstBrowse = CountDownLatch(1)
                val firstOverview = CountDownLatch(1)
                val firstCustom = CountDownLatch(1)
                fixture.discoveryRequested = firstBrowse
                fixture.overviewReplyStarted = firstOverview
                fixture.customConnectorsRequested = firstCustom
                val browseGate = CountDownLatch(1)
                val connectedGate = CountDownLatch(1)
                val customGate = CountDownLatch(1)
                fixture.discoveryGate = browseGate
                fixture.overviewReplyGate = connectedGate
                fixture.customConnectorsReplyGate = customGate
                try {
                    model.setOpen(true)
                    model.await {
                        it.browse.startedAt != null &&
                            it.connected.startedAt != null &&
                            it.customConnectors.startedAt != null
                    }
                    firstBrowse.awaitReady()
                    firstOverview.awaitReady()
                    firstCustom.awaitReady()

                    // Trigger an overlapping refresh while all three reads are active.
                    model.enterDirectoryTab(ConnectorDirectoryScope.All)

                    val secondBrowse = CountDownLatch(1)
                    val secondOverview = CountDownLatch(1)
                    val secondCustom = CountDownLatch(1)
                    fixture.discoveryRequested = secondBrowse
                    fixture.overviewReplyStarted = secondOverview
                    fixture.customConnectorsRequested = secondCustom
                    fixture.discoveryGate = null
                    fixture.overviewReplyGate = null
                    fixture.customConnectorsReplyGate = null
                    browseGate.countDown()
                    connectedGate.countDown()
                    customGate.countDown()

                    secondBrowse.awaitReady()
                    secondOverview.awaitReady()
                    secondCustom.awaitReady()
                    model.await {
                        it.browse.startedAt == null &&
                            it.connected.startedAt == null &&
                            it.customConnectors.startedAt == null
                    }
                    yield()
                    val settled = model.uiState.value
                    assertNull(settled.browse.startedAt)
                    assertNull(settled.connected.startedAt)
                    assertNull(settled.customConnectors.startedAt)
                    assertEquals(2, fixture.overviewRequests.get())
                    assertEquals(2, fixture.customConnectorRequests.get())
                } finally {
                    fixture.overviewReplyStarted = null
                    fixture.customConnectorsRequested = null
                    fixture.discoveryGate = null
                    fixture.overviewReplyGate = null
                    fixture.customConnectorsReplyGate = null
                    browseGate.countDown()
                    connectedGate.countDown()
                    customGate.countDown()
                }
            }
        }
    }

    @Test
    fun overlappingDetailAccountsMatchesAndPermissionCatalogCoalesceAndStopOn403() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val email = ConnectorBrowseFilter(null, "email")
            model.setFilter(email)
            model.await { it.matches?.entries?.data != null }
            model.showPermissions()
            model.await { it.permissions.data != null }

            val detailBefore = fixture.detailRequests.get()
            val accountsBefore = fixture.scopedAccountReads()
            val matchesBefore = fixture.filteredDiscoveryRequests.get()
            val catalogBefore = fixture.firewallCatalogRequests.get()

            val detailStarted = CountDownLatch(1)
            val accountsStarted = CountDownLatch(1)
            val matchesStarted = CountDownLatch(1)
            val catalogStarted = CountDownLatch(1)
            val detailGate = CountDownLatch(1)
            val accountsGate = CountDownLatch(1)
            val discoveryGate = CountDownLatch(1)
            val catalogGate = CountDownLatch(1)
            fixture.detailRequested = detailStarted
            fixture.accountsRequested = accountsStarted
            fixture.filteredDiscoveryRequested = matchesStarted
            fixture.firewallCatalogStarted = catalogStarted
            fixture.detailReplyGate = detailGate
            fixture.accountsReplyGate = accountsGate
            fixture.filteredDiscoveryGate = discoveryGate
            fixture.firewallCatalogGate = catalogGate
            try {
                // Start one active refresh across all four read slots.
                model.resume()
                detailStarted.awaitReady()
                accountsStarted.awaitReady()
                matchesStarted.awaitReady()
                catalogStarted.awaitReady()

                // Trigger overlapping refreshes while all four reads are active.
                model.resume()
                model.resume()

                val detailSecond = CountDownLatch(1)
                val accountsSecond = CountDownLatch(1)
                val matchesSecond = CountDownLatch(1)
                val catalogSecond = CountDownLatch(1)
                fixture.detailRequested = detailSecond
                fixture.accountsRequested = accountsSecond
                fixture.filteredDiscoveryRequested = matchesSecond
                fixture.firewallCatalogStarted = catalogSecond
                fixture.detailReplyGate = null
                fixture.accountsReplyGate = null
                fixture.filteredDiscoveryGate = null
                fixture.firewallCatalogGate = null
                detailGate.countDown()
                accountsGate.countDown()
                discoveryGate.countDown()
                catalogGate.countDown()

                detailSecond.awaitReady()
                accountsSecond.awaitReady()
                matchesSecond.awaitReady()
                catalogSecond.awaitReady()
                model.await {
                    it.detail.startedAt == null &&
                        it.accounts.startedAt == null &&
                        it.matches?.entries?.startedAt == null &&
                        it.permissions.startedAt == null
                }
                yield()
                val settled = model.uiState.value
                assertNull(settled.detail.startedAt)
                assertNull(settled.accounts.startedAt)
                assertNull(settled.matches?.entries?.startedAt)
                assertNull(settled.permissions.startedAt)
                assertEquals(detailBefore + 2, fixture.detailRequests.get())
                assertEquals(accountsBefore + 2, fixture.scopedAccountReads())
                assertEquals(matchesBefore + 2, fixture.filteredDiscoveryRequests.get())
                assertEquals(catalogBefore + 2, fixture.firewallCatalogRequests.get())
            } finally {
                fixture.detailRequested = null
                fixture.accountsRequested = null
                fixture.filteredDiscoveryRequested = null
                fixture.firewallCatalogStarted = null
                fixture.detailReplyGate = null
                fixture.accountsReplyGate = null
                fixture.filteredDiscoveryGate = null
                fixture.firewallCatalogGate = null
                detailGate.countDown()
                accountsGate.countDown()
                discoveryGate.countDown()
                catalogGate.countDown()
            }

            // 403 on detail stops any queued coalesced detail rerun.
            val deniedStart = CountDownLatch(1)
            val deniedGate = CountDownLatch(1)
            val detailBefore403 = fixture.detailRequests.get()
            fixture.denyCatalogDetail = true
            fixture.detailRequested = deniedStart
            fixture.detailReplyGate = deniedGate
            try {
                model.resume()
                deniedStart.awaitReady()
                model.resume()
                fixture.detailReplyGate = null
                deniedGate.countDown()
                model.await {
                    it.detail.failure == ConnectorReadFailure.Unavailable &&
                        it.detail.startedAt == null
                }
                yield()
                assertNull(model.uiState.value.detail.startedAt)
                assertEquals(detailBefore403 + 1, fixture.detailRequests.get())
            } finally {
                fixture.denyCatalogDetail = false
                fixture.detailRequested = null
                fixture.detailReplyGate = null
                deniedGate.countDown()
            }
        }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConnectorAccountModelTest : ConnectorModelTestFixture() {
    @Test
    fun cancellingAuthorizationResumesDirectoryAndReopenedDetailReads() {
        val reply = CountDownLatch(1)
        withModel(CONNECTOR_CALENDAR, configure = { it.overviewReplyGate = reply }) { _, model ->
            val calendarTarget = ConnectorTarget.Builtin(CONNECTOR_CALENDAR)
            try {
                model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
                model.await { it.connected.startedAt != null }
                model.startBrowserAuth(CONNECTOR_CALENDAR_SECONDARY)
                model.reopen()
                assertNull(model.uiState.value.accounts.data)
                model.dismissAction()
            } finally {
                reply.countDown()
            }
            val loaded = model.await {
                it.connected.data?.containsKey(calendarTarget) == true &&
                    it.accounts.data?.any { account ->
                        account.id == CONNECTOR_CALENDAR_SECONDARY
                    } == true
            }
            assertNull(loaded.action)
            assertTrue(loaded.canChangeAccounts)
        }
    }

    @Test
    fun incompleteReceiptKeepsTheConfirmedAccountInDetailAndDirectory() =
        withModel(
            CONNECTOR_CALENDAR,
            configure = { it.inspectionReplyGate = CountDownLatch(1) },
            // With inspection held, Calendar can publish its status only into an existing overview.
            awaitOverviewFirst = true,
        ) { fixture, model ->
            val calendarTarget = ConnectorTarget.Builtin(CONNECTOR_CALENDAR)
            val target = CONNECTOR_CALENDAR_SECONDARY
            val before = model.await { state ->
                state.connected.data?.get(calendarTarget)?.accounts?.any {
                    it.id == target && it.status == ConnectorAccountStatus.UpdatePermissions
                } == true
            }
            assertEquals(
                ConnectorAccountStatus.Unknown,
                before.accountsFor("slack").single().status,
            )
            requireNotNull(fixture.inspectionReplyGate).countDown()
            model.await {
                it.accountsFor("slack").singleOrNull()?.status == ConnectorAccountStatus.Reauthorize
            }

            model.startBrowserAuth(target, open = true)
            fixture.expiredExactAccountId = target
            fixture.reauthorizeCalendar()
            model.pauseAndResume()
            val incomplete = model.awaitProblem(ConnectorProblem.AuthorizationIncomplete)
            assertNull(incomplete.action?.result)
            assertEquals(before.accounts.data, incomplete.accounts.data)
            assertEquals(
                before.connected.data?.get(calendarTarget)?.accounts,
                incomplete.connected.data?.get(calendarTarget)?.accounts,
            )

            fixture.expiredExactAccountId = null
            model.startBrowserAuth(target, open = true)
            model.checkAuthorization()
            val confirmed = model.awaitAuthorized()
            assertEquals(target, confirmed.action?.target?.connectionId)
            val accounts = confirmed.accountsFor(CONNECTOR_CALENDAR)
            assertEquals(before.accounts.data?.map { it.id }, accounts.map { it.id })
            assertEquals(
                ConnectorAccountStatus.Connected,
                accounts.single { it.id == target }.status,
            )
        }

    @Test
    fun browserReturnPublishesOnlyTheConfirmedAccount() =
        withModel("gmail") { fixture, model ->
            model.startBrowserAuth(open = true, verifyUrl = true)
            model.resume()
            val pending = model.await {
                it.action?.problem == ConnectorProblem.AuthorizationIncomplete
            }
            assertNull(pending.action?.result)
            assertFalse(pending.accountsFor("gmail").any { it.id == CONNECTOR_GMAIL_ACCOUNT })

            fixture.authorizeGmail()
            model.resume()
            val connected = model.awaitAuthorized()
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, connected.action?.target?.connectionId)
            assertEquals(
                ConnectorAccountStatus.Connected,
                connected.accountsFor("gmail").single().status,
            )
        }

    @Test
    fun aTemporaryBrowserReceiptReadFailureRetriesTheSameAuthorization() =
        withModel("gmail") { fixture, model ->
            model.startBrowserAuth(open = true)
            fixture.failOauthCompletion = true
            model.resume()
            model.awaitProblem(ConnectorProblem.VerificationPending)

            fixture.authorizeGmail()
            fixture.failOauthCompletion = false
            val connected = model.awaitAuthorized()
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, connected.action?.target?.connectionId)
        }

    @Test
    fun browserStartLaunchAndReceiptCheckUseTheOriginalAttempt() =
        withModel("gmail") { fixture, model ->
            model.startBrowserAuth(open = true, verifyUrl = true)
            assertTrue(requireNotNull(model.uiState.value.action).browserOpened)

            fixture.authorizeGmail()
            model.checkAuthorization()
            val confirmed = model.awaitAuthorized()
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, confirmed.action?.target?.connectionId)
        }

    @Test
    fun aDeviceCodeCanRetryAFailedLaunchButOnlyOpensTheProviderOnce() =
        withModel(CONNECTOR_DEVICE_EXAMPLE, includeGrantExamples = true) { _, model ->
            val attempt = model.startDeviceAuth()
            assertEquals(CONNECTOR_EXAMPLE_DEVICE_CODE, attempt.code)

            model.pauseAndResume()
            model.openBrowser { false }
            val failed = requireNotNull(model.uiState.value.action)
            assertEquals(ConnectorProblem.BrowserUnavailable, failed.problem)
            assertFalse(failed.browserOpened)
            assertEquals(attempt, failed.authorization)

            model.openBrowser { url ->
                assertEquals(CONNECTOR_AUTHORIZATION_URL, url.toString())
                true
            }
            val opened = requireNotNull(model.uiState.value.action)
            assertTrue(opened.browserOpened)
            assertNull(opened.problem)
            assertEquals(attempt, opened.authorization)
            model.openBrowser { error("The same device attempt must not reopen its provider") }
        }

    @Test
    fun deviceDenialEndsTheAttemptAndRequiresAnExplicitRestart() =
        expectTerminalDeviceResult("denied", ConnectorProblem.DeviceAuthorizationDenied) {
            fixture,
            model ->
            model.startDeviceAuth()
            assertEquals(2, fixture.deviceStartRequests.get())
            assertEquals(1, fixture.devicePollRequests.get())
        }

    @Test
    fun providerDeviceExpiryEndsTheAttemptWithAnExpiredCode() =
        expectTerminalDeviceResult("expired", ConnectorProblem.DeviceCodeExpired) { _, _ -> }

    @Test
    fun providerDeviceFailureEndsTheAttemptWithFailure() =
        expectTerminalDeviceResult("error", ConnectorProblem.DeviceAuthorizationFailed) { _, _ -> }

    private fun expectTerminalDeviceResult(
        status: String,
        expected: ConnectorProblem,
        afterResult: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        withModel(
            CONNECTOR_DEVICE_EXAMPLE,
            configure = {
                it.devicePollStatus = status
                it.devicePollInterval = 1
            },
            includeGrantExamples = true,
        ) { fixture, model ->
            model.startDeviceAuth(open = true)

            val action = requireNotNull(model.await { it.action?.problem == expected }.action)
            assertNull(action.authorization)
            assertFalse(action.browserOpened)
            assertEquals(1, fixture.deviceStartRequests.get())
            assertEquals(1, fixture.devicePollRequests.get())
            afterResult(fixture, model)
        }

    @Test
    fun localDeviceDeadlineEndsWaitingBeforeTheNextPoll() =
        withModel(
            CONNECTOR_DEVICE_EXAMPLE,
            configure = {
                it.deviceExpiresIn = 2
                it.devicePollInterval = 30
            },
            includeGrantExamples = true,
        ) { fixture, model ->
            model.startDeviceAuth(open = true)
            assertTrue(model.uiState.value.action?.browserOpened == true)

            val action =
                requireNotNull(
                    model.await { it.action?.problem == ConnectorProblem.DeviceCodeExpired }.action,
                )
            assertNull(action.authorization)
            assertEquals(0, fixture.devicePollRequests.get())
        }

    @Test
    fun unusedDeviceCodeExpiresWithoutOpeningOrPollingTheProvider() =
        withModel(
            CONNECTOR_DEVICE_EXAMPLE,
            configure = { it.deviceExpiresIn = 2 },
            includeGrantExamples = true,
        ) { fixture, model ->
            model.startDeviceAuth()

            val action =
                requireNotNull(
                    model.await { it.action?.problem == ConnectorProblem.DeviceCodeExpired }.action,
                )
            assertNull(action.authorization)
            model.openBrowser { error("An expired device code cannot open its provider") }
            assertEquals(ConnectorProblem.DeviceCodeExpired, model.uiState.value.action?.problem)
            assertEquals(0, fixture.devicePollRequests.get())
        }

    @Test
    fun foregroundReturnKeepsAnInFlightDeviceCompletionScopedAtTheDeadline() {
        val clock = TestTimeSource()
        val reply = CountDownLatch(1)
        withModel(
            CONNECTOR_DEVICE_EXAMPLE,
            configure = {
                it.devicePollInterval = 1
                it.deviceExpiresIn = 30
                it.devicePollStatus = "complete"
                it.devicePollReplyGate = reply
            },
            includeGrantExamples = true,
            clock = clock,
        ) { fixture, model ->
            try {
                model.await { it.connected.isConfirmed }
                model.startDeviceAuth(open = true)
                model.pause()
                fixture.devicePollReplyStarted.awaitReady()

                val before = model.uiState.value
                clock += 30.seconds
                model.resume()
                val waiting = model.await { it.detail.confirmedAt != before.detail.confirmedAt }
                assertEquals(before.connected, waiting.connected)
                assertEquals(before.accounts, waiting.accounts)
                model.openBrowser { error("An expired device code must not reopen the provider") }
                assertNull(model.uiState.value.action?.problem)
            } finally {
                reply.countDown()
            }

            val result = model.awaitAuthorized()
            assertEquals(CONNECTOR_DEVICE_ACCOUNT, result.action?.target?.connectionId)
            assertEquals(ConnectorAccountStatus.Connected, result.accounts.data?.single()?.status)
            assertEquals(1, fixture.deviceStartRequests.get())
            assertEquals(1, fixture.devicePollRequests.get())
        }
    }

    @Test
    fun lostDeviceCompletionIsReadBackOnTheOriginalSessionAfterExpiry() =
        withLostPollAtDeadline("complete") { fixture, model ->
            val result = model.awaitAuthorized()
            assertEquals(CONNECTOR_DEVICE_ACCOUNT, result.action?.target?.connectionId)
            assertEquals(ConnectorAccountStatus.Connected, result.accounts.data?.single()?.status)
            assertEquals(1, fixture.deviceStartRequests.get())
            assertEquals(2, fixture.devicePollRequests.get())
        }

    @Test
    fun unconfirmedDeviceCheckRetainsTheAttemptUntilAnExplicitTerminalResult() =
        withLostPollAtDeadline("pending") { fixture, model ->
            val verifying = model.await {
                it.action?.authorization is ConnectorAuthorization.DeviceVerification &&
                    it.action.problem == ConnectorProblem.VerificationPending &&
                    !it.action.busy &&
                    fixture.devicePollRequests.get() == 2
            }
            assertFalse(verifying.canChangeAccounts)
            model.openBrowser { error("An expired device code must not reopen the provider") }
            model.startAuthorization(null, "device-auth", emptyMap())
            assertEquals(1, fixture.deviceStartRequests.get())
            fixture.devicePollStatus = "denied"
            model.checkAuthorization()
            val ended = model.awaitProblem(ConnectorProblem.DeviceAuthorizationDenied)
            assertNull(ended.action?.authorization)
            assertTrue(ended.canChangeAccounts)
            assertEquals(3, fixture.devicePollRequests.get())
        }

    private fun withLostPollAtDeadline(
        status: String,
        verify: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        val clock = TestTimeSource()
        val reply = CountDownLatch(1)
        withModel(
            CONNECTOR_DEVICE_EXAMPLE,
            configure = {
                it.devicePollInterval = 1
                it.deviceExpiresIn = 30
                it.devicePollStatus = status
                it.loseFirstDevicePollReply = true
                it.devicePollReplyGate = reply
            },
            includeGrantExamples = true,
            clock = clock,
        ) { fixture, model ->
            try {
                model.startDeviceAuth(open = true)
                fixture.devicePollReplyStarted.awaitReady()
                clock += 30.seconds
            } finally {
                reply.countDown()
            }
            verify(fixture, model)
        }
    }

    @Test
    fun anUnsentRenameRemainsEditableAndRefreshingDoesNotSendIt() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            fixture.rejectConnection = true
            model.rename(CONNECTOR_CALENDAR_PRIMARY, "Meeting calendar")
            val failed = model.awaitProblem(ConnectorProblem.Network)
            assertTrue(failed.canChangeAccounts)
            assertEquals(0, fixture.renameRequests.get())

            fixture.rejectConnection = false
            model.resume()
            assertEquals(0, fixture.renameRequests.get())
            model.rename(CONNECTOR_CALENDAR_PRIMARY, "Meeting calendar")
            model.await { it.action?.result == ConnectorResult.Renamed }
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun directAuthorizationKeepsThePreviousAccountsUntilItsReceiptIsConfirmed() {
        val clock = TestTimeSource()
        val overviewReply = CountDownLatch(1)
        val manualReply = CountDownLatch(1)
        withModel(CONNECTOR_MANUAL_EXAMPLE, includeGrantExamples = true, clock = clock) {
            fixture,
            model ->
            model.await { it.connected.isConfirmed }
            fixture.overviewReplyGate = overviewReply
            fixture.manualReplyGate = manualReply
            try {
                model.resume()
                model.await { it.connected.startedAt != null }
                model.startAuthorization(null, "manual", mapOf("workspace" to "example"))
                fixture.manualReplyStarted.awaitReady()

                overviewReply.countDown()
                val pending = model.await {
                    it.connected.startedAt == null && it.accounts.startedAt == null
                }
                assertNull(
                    pending.connected.data?.get(ConnectorTarget.Builtin(CONNECTOR_MANUAL_EXAMPLE)),
                )
                assertTrue(pending.accountsFor(CONNECTOR_MANUAL_EXAMPLE).isEmpty())
                assertNull(pending.action?.result)

                model.pause()
                clock += 1.seconds
                model.resume()
                val foreground = model.await { it.detail.confirmedAt != pending.detail.confirmedAt }
                assertEquals(pending.connected, foreground.connected)
                assertEquals(pending.accounts, foreground.accounts)
            } finally {
                overviewReply.countDown()
                manualReply.countDown()
            }

            val confirmed = model.awaitAuthorized()
            val account = confirmed.accountsFor(CONNECTOR_MANUAL_EXAMPLE).single()
            assertEquals(account.id, confirmed.action?.target?.connectionId)
            assertEquals(ConnectorAccountStatus.Connected, account.status)
        }
    }

    @Test
    fun aDirectAuthorizationWithoutAReceiptRequiresAFreshAccountReadBeforeAnotherAttempt() =
        withModel(CONNECTOR_MANUAL_EXAMPLE, includeGrantExamples = true) { fixture, model ->
            fixture.failAccountReads = true
            fixture.loseManualReply = true
            val values = mapOf("workspace" to "example")
            model.startAuthorization(null, "manual", values)
            val pending = model.awaitProblem(ConnectorProblem.AuthorizationUnconfirmed)
            assertNull(pending.action?.result)
            assertFalse(pending.canChangeAccounts)
            model.startAuthorization(null, "manual", values)
            model.dismissAction()
            model.startAuthorization(null, "manual", values)
            assertNull(model.uiState.value.action)
            assertEquals(1, fixture.manualRequests.get())

            fixture.failAccountReads = false
            model.resume()
            val refreshed = model.await { it.accounts.data?.isNotEmpty() == true }
            assertEquals(
                "Example workspace",
                refreshed.accountsFor(CONNECTOR_MANUAL_EXAMPLE).single().displayName,
            )
            assertNull(refreshed.action?.result)
            assertEquals(1, fixture.manualRequests.get())
        }

    @Test
    fun aDelayedRenameUsesNormalSyncAfterFailure() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val initialReads = fixture.scopedAccountReads()
            val initial = model.uiState.value.accounts.data
            fixture.deferRenameCommit = true
            model.rename(CONNECTOR_CALENDAR_PRIMARY, "Meeting calendar")
            val failed = model.awaitProblem(ConnectorProblem.Failed)
            assertTrue(failed.canChangeAccounts)
            assertEquals(initial, failed.accounts.data)
            assertNull(failed.action?.result)
            assertEquals(initialReads, fixture.scopedAccountReads())
            assertEquals(1, fixture.renameRequests.get())

            fixture.commitDeferredRename()
            model.resume()
            val refreshed = model.await {
                it.accounts.data?.any { account ->
                    account.id == CONNECTOR_CALENDAR_PRIMARY &&
                        account.displayName == "Meeting calendar"
                } == true
            }
            assertEquals(ConnectorProblem.Failed, refreshed.action?.problem)
            assertNull(refreshed.action?.result)
            assertEquals(1, fixture.renameRequests.get())
        }

    @Test
    fun aLostDisconnectResponseKeepsTheAccountUntilNormalSync() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val initialReads = fixture.scopedAccountReads()
            fixture.loseDisconnectReply = true
            model.prepareDisconnect(CONNECTOR_CALENDAR_PRIMARY)
            model.await { it.impact?.read?.data != null }
            model.disconnect(CONNECTOR_CALENDAR_PRIMARY)
            val failed = model.awaitProblem(ConnectorProblem.Failed)
            assertTrue(failed.canChangeAccounts)
            assertTrue(
                failed.accountsFor(CONNECTOR_CALENDAR).any { it.id == CONNECTOR_CALENDAR_PRIMARY },
            )
            assertEquals(initialReads, fixture.scopedAccountReads())

            model.resume()
            val refreshed = model.await {
                it.accounts.data?.map { account -> account.id } ==
                    listOf(CONNECTOR_CALENDAR_SECONDARY)
            }
            assertNull(refreshed.action?.result)
            assertEquals(CONNECTOR_CALENDAR, refreshed.slug)
            assertEquals(1, fixture.disconnectRequests.get())
        }

    @Test
    fun renameReplyDoesNotPromoteTheOverviewToAnExactAccountReadAfterReselection() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.await { it.connected.data != null }
            withLatch({ fixture.renameReplyGate = it }) {
                model.rename(CONNECTOR_CALENDAR_PRIMARY, "Meeting calendar")
                fixture.failAccountReads = true
                fixture.accountRetryAfterSeconds = 0
                model.select(ConnectorTarget.Builtin("slack"))
                model.select(ConnectorTarget.Builtin(CONNECTOR_CALENDAR))
                model.await { it.accounts.failure != null }
            }
            val renamed = model.await { it.action?.result == ConnectorResult.Renamed }
            assertNull(renamed.accounts.data)
            assertEquals(
                "Meeting calendar",
                renamed.account(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_PRIMARY).displayName,
            )
        }
}

internal class ConnectorNativeAuthorizationReturnTest : ConnectorModelTestFixture() {
    @Test
    fun nativeAuthorizationReturnWakesImmediateReceiptCheckOnlyForMatchingAttempt() =
        withModel("gmail") { fixture, model ->
            model.startBrowserAuth(open = true, verifyUrl = true)
            assertFalse(model.onNativeAuthorizationReturn("99999999-9999-4999-8999-999999999999"))
            assertNull(model.uiState.value.action?.result)

            fixture.authorizeGmail()
            assertTrue(model.onNativeAuthorizationReturn(CONNECTOR_OAUTH_ATTEMPT.uppercase()))
            val confirmed = model.awaitAuthorized()
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, confirmed.action?.target?.connectionId)
        }

    @Test
    fun nativeAuthorizationReturnDuringInFlight404CheckTriggersImmediateFollowupCheck() =
        withModel("gmail") { fixture, model ->
            model.startBrowserAuth(open = true, verifyUrl = true)
            val secondCheckStarted = CountDownLatch(2)
            fixture.oauthCompletionReplyStarted = secondCheckStarted
            fixture.oauthCompletionReplyGateAttempt = 2
            withLatch({ fixture.oauthCompletionReplyGate = it }) { gate ->
                model.checkAuthorization()
                secondCheckStarted.awaitReady()
                assertTrue(model.uiState.value.action?.busy == true)

                fixture.authorizeGmail()
                assertTrue(model.onNativeAuthorizationReturn(CONNECTOR_OAUTH_ATTEMPT))
                fixture.oauthCompletionReplyGate = null
                gate.countDown()
            }

            val confirmed = model.awaitAuthorized()
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, confirmed.action?.target?.connectionId)
            assertEquals(3, fixture.oauthCompletionRequests.get())
        }
}
