package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.connectors.ConnectorAccountStatus as AccountStatus
import ai.okou.android.connectors.ConnectorAuthorization as Authorization
import ai.okou.android.connectors.ConnectorProblem as Problem
import ai.okou.android.connectors.ConnectorTarget as Target
import ai.okou.android.state.ConnectorDirectoryScope
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import java.util.concurrent.*
import kotlin.time.*
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class ConnectorModelTestFixture {
    protected val calendarTarget = Target.Builtin(CONNECTOR_CALENDAR)
    protected val slackTarget = Target.Builtin("slack")

    protected suspend fun withMainModel(
        main: CoroutineDispatcher,
        transportDispatcher: CoroutineDispatcher = Dispatchers.IO,
        configure: (ConnectorApiFixture) -> Unit = {},
        includeGrantExamples: Boolean = false,
        includeStravaExample: Boolean = false,
        clock: TimeSource = TimeSource.Monotonic,
        snapshotClock: TimeSource = clock,
        wallClock: Clock = Clock.System,
        isAuthorized: () -> Boolean = { true },
        permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
        realtimeInvalidations: Flow<ConnectorRealtimeInvalidation> = emptyFlow(),
        onAccountChanged: ((Target, String?) -> Unit)? = null,
        onSessionFailure: (Exception) -> Unit = {
            throw AssertionError("Unexpected session failure", it)
        },
        exercise: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ): Unit =
        ConnectorApiFixture(
                includeGrantExamples,
                includeStravaExample = includeStravaExample,
                transportDispatcher = transportDispatcher,
            )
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

    protected fun withSingleThreadMainModel(
        configure: (ConnectorApiFixture) -> Unit = {},
        includeGrantExamples: Boolean = false,
        includeStravaExample: Boolean = false,
        clock: TimeSource = TimeSource.Monotonic,
        permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
        realtimeInvalidations: Flow<ConnectorRealtimeInvalidation> = emptyFlow(),
        onAccountChanged: ((Target, String?) -> Unit)? = null,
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
                realtimeInvalidations = realtimeInvalidations,
                onAccountChanged = onAccountChanged,
                exercise = exercise,
            )
        }
    }

    protected fun withModel(
        slug: String,
        configure: (ConnectorApiFixture) -> Unit = {},
        includeGrantExamples: Boolean = false,
        includeStravaExample: Boolean = false,
        clock: TimeSource = TimeSource.Monotonic,
        permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
        awaitOverviewFirst: Boolean = false,
        exercise: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        withSingleThreadMainModel(
            configure = configure,
            includeGrantExamples = includeGrantExamples,
            includeStravaExample = includeStravaExample,
            clock = clock,
            permissionInvalidations = permissionInvalidations,
        ) { fixture, model ->
            model.setOpen(true)
            if (awaitOverviewFirst) model.await { it.connected.data != null }
            model.select(Target.Builtin(slug))
            model.await { it.detail.data != null && it.accounts.data != null }
            exercise(fixture, model)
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

    protected fun ConnectorModel.invalidateTarget(
        target: Target,
        accountAccessChanged: Boolean = false,
    ) = invalidateRealtime(setOf(target), accountAccessChanged, resync = false)

    protected suspend fun ConnectorModel.awaitProblem(problem: Problem) = await {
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
        await { it.action?.busy == false && it.action.authorization is Authorization.Browser }
        if (open)
            openBrowser { url ->
                if (verifyUrl) assertEquals(CONNECTOR_AUTHORIZATION_URL, url.toString())
                true
            }
    }

    protected suspend fun ConnectorModel.startDeviceAuth(
        open: Boolean = false,
    ): Authorization.Device {
        startAuthorization(null, "device-auth", emptyMap())
        val ready = await {
            it.action?.busy == false && it.action.authorization is Authorization.Device
        }
        if (open) openBrowser { true }
        return ready.action?.authorization as Authorization.Device
    }

    protected suspend fun ConnectorModel.awaitImpact(): ConnectorImpact.Confirmed =
        await { it.impact is ConnectorImpact.Confirmed }.impact as ConnectorImpact.Confirmed

    protected suspend fun ConnectorModel.prepareAndDisconnect(connectionId: String) {
        prepareDisconnect(connectionId)
        disconnect(awaitImpact())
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
    fun unavailableCatalogDetailDiscardsRetainedMetadataAndPermissions() =
        withModel("gmail") { fixture, model ->
            val gmailTarget = Target.Builtin("gmail")
            model.showPermissions()
            model.await { it.permissions.data != null }
            model.select(slackTarget)
            model.await { it.detail.data?.entry?.slug == "slack" }
            fixture.unavailableCatalogSlugs = setOf("gmail")

            model.select(gmailTarget)
            assertEquals("gmail", model.uiState.value.detail.data?.entry?.slug)
            val unavailable = model.await { it.detail.failure != null }
            assertAllNull(unavailable.detail.data, unavailable.permissions.data)

            model.select(slackTarget)
            model.pause()
            model.select(gmailTarget)
            assertAllNull(model.uiState.value.detail.data, model.uiState.value.permissions.data)
            assertEquals(ConnectorReadFailure.Unavailable, model.uiState.value.detail.failure)
            assertEquals(ConnectorReadFailure.Unavailable, model.uiState.value.permissions.failure)
        }

    @Test
    fun disconnectingTheLastAccountKeepsTheSelectedService() =
        withModel("slack") { _, model ->
            model.await { it.connected.data?.containsKey(slackTarget) == true }
            model.prepareAndDisconnect(CONNECTOR_SLACK_ACCOUNT)

            val disconnected = model.await { it.action?.result == ConnectorResult.Disconnected }
            assertEquals("slack", disconnected.detail.data?.entry?.slug)
            assertEquals(emptyList<ConnectorSavedAccount>(), disconnected.accountsFor("slack"))
            assertFalse(requireNotNull(disconnected.connected.data).containsKey(slackTarget))
        }

    @Test
    fun policyReceiptsUpdateDirectoryOptimisticallyAndConfirm() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val policies = model.memberPolicies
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
            assertEquals(calendarTarget, model.memberPolicies.awaitPolicyFailure().value.target)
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
                    it.accountsFor("slack").singleOrNull()?.status == AccountStatus.Reauthorize
            }

            assertNull(model.uiState.value.browse.failure)
            fixture.removeAccount(CONNECTOR_SLACK_ACCOUNT)
            model.resume()

            val refreshed = model.await { it.connected.data?.containsKey(slackTarget) == false }
            assertEquals(2, refreshed.accountsFor(CONNECTOR_CALENDAR).size)
        }

    @Test
    fun deniedDirectoryRefreshStopsQueuedTrailingRerunsForBrowseConnectedAndCustom() =
        withGatedDirectoryReads(
            configure = {
                it.denyDefaultDiscovery = true
                it.rejectOverviewStatus = 403
                it.rejectCustomConnectorsStatus = 403
            },
        ) { fixture, model, releaseGates ->
            // Resync must preserve all three in-flight denials and stop their queued reads.
            model.enterDirectoryTab(ConnectorDirectoryScope.All)
            model.invalidateRealtime(emptySet(), accountAccessChanged = false, resync = true)
            releaseGates()

            val settled = model.await {
                it.browse.failure == ConnectorReadFailure.Unavailable &&
                    it.connected.failure == ConnectorReadFailure.Unavailable &&
                    it.customConnectors.failure == ConnectorReadFailure.Unavailable &&
                    it.browse.startedAt == null &&
                    it.connected.startedAt == null &&
                    it.customConnectors.startedAt == null
            }
            assertAllNull(settled.browse.data, settled.connected.data)
            assertNull(settled.customConnectors.data)
            assertEquals(1, fixture.defaultDiscoveryRequests.get())
            assertEquals(1, fixture.overviewRequests.get())
            assertEquals(1, fixture.customConnectorRequests.get())
        }

    private fun withGatedDirectoryReads(
        configure: (ConnectorApiFixture) -> Unit = {},
        exercise: suspend (ConnectorApiFixture, ConnectorModel, () -> Unit) -> Unit,
    ) = withSingleThreadMainModel { fixture, model ->
        val first = List(3) { CountDownLatch(1) }
        fixture.discoveryRequested = first[0]
        fixture.overviewReplyStarted = first[1]
        fixture.customConnectorsReplyStarted = first[2]
        configure(fixture)
        val gates = List(3) { CountDownLatch(1) }
        fixture.discoveryGate = gates[0]
        fixture.overviewReplyGate = gates[1]
        fixture.customConnectorsReplyGate = gates[2]
        fun releaseGates() {
            fixture.discoveryGate = null
            fixture.overviewReplyGate = null
            fixture.customConnectorsReplyGate = null
            gates.forEach(CountDownLatch::countDown)
        }
        try {
            model.setOpen(true)
            first.forEach { it.awaitReady() }
            exercise(fixture, model, ::releaseGates)
        } finally {
            releaseGates()
        }
    }
}

internal class ConnectorDisconnectImpactTest : ConnectorModelTestFixture() {
    @Test
    fun failedInitialImpactRecoversOnlyAfterTheQueuedRefreshSettles() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val id = CONNECTOR_CALENDAR_PRIMARY
            fixture.failImpactReads = true
            model.prepareDisconnect(id)
            val failed = model.await { it.impact is ConnectorImpact.Failed }
            assertEquals(ConnectorImpact.Failed(id, ConnectorReadFailure.Sustained), failed.impact)

            val first = LatchGate()
            val latest = LatchGate()
            releaseLatches(first.release, latest.release) {
                fixture.failImpactReads = false
                fixture.onImpactReply = first::hold
                model.invalidateTarget(calendarTarget)
                first.started.awaitReady()
                fixture.impactCount = 4
                fixture.onImpactReply = latest::hold
                model.invalidateRealtime(emptySet(), accountAccessChanged = false, resync = true)
                first.release.countDown()
                latest.started.awaitReady()
                assertEquals(ConnectorImpact.Checking(id), model.uiState.value.impact)
            }
            assertEquals(4L, model.awaitImpact().count)
        }

    @Test
    fun replacingTheAccountDuringAnImpactReadRetiresItsConfirmation() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            model.prepareDisconnect(CONNECTOR_CALENDAR_PRIMARY)
            val previous = model.awaitImpact()
            val pending = LatchGate()
            releaseLatches(pending.release) {
                fixture.onImpactReply = pending::hold
                model.invalidateTarget(calendarTarget)
                pending.started.awaitReady()
                model.disconnect(previous)
                assertNull(model.uiState.value.action)

                fixture.onImpactReply = null
                model.prepareDisconnect(CONNECTOR_CALENDAR_SECONDARY)
                assertEquals(
                    ConnectorImpact.Checking(CONNECTOR_CALENDAR_SECONDARY),
                    model.uiState.value.impact,
                )
            }
            val replacement = model.awaitImpact()
            assertEquals(CONNECTOR_CALENDAR_SECONDARY, replacement.accountId)
            model.disconnect(previous)
            assertNull(model.uiState.value.action)
            model.clearImpact()
            model.disconnect(replacement)
            assertNull(model.uiState.value.action)
            assertEquals(0, fixture.disconnectRequests.get())
        }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConnectorAccountModelTest : ConnectorModelTestFixture() {
    @Test
    fun cancellingAuthorizationAfterAnotherServiceChangesOnlyRefreshesTheOverview() =
        withModel(CONNECTOR_CALENDAR, awaitOverviewFirst = true) { fixture, model ->
            model.await {
                it.accountsFor(slackTarget).singleOrNull()?.status == AccountStatus.Reauthorize
            }
            model.startBrowserAuth(CONNECTOR_CALENDAR_SECONDARY)
            fixture.removeAccount(CONNECTOR_SLACK_ACCOUNT)
            model.invalidateTarget(slackTarget)
            model.dismissAction()

            val updated = model.await { it.connected.data?.containsKey(slackTarget) == false }
            assertEquals(2, updated.accountsFor(calendarTarget).size)
            assertEquals(1, fixture.scopedAccountReads())
            assertEquals(2, fixture.overviewRequests.get())
        }

    @Test
    fun switchingServicesDuringAuthorizationRefreshesTheOverviewWithoutReopeningTheOldList() =
        withModel(CONNECTOR_CALENDAR, awaitOverviewFirst = true) { fixture, model ->
            model.startBrowserAuth(CONNECTOR_CALENDAR_SECONDARY)
            fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
            model.invalidateTarget(calendarTarget)
            model.select(slackTarget)

            val updated = model.await {
                it.accounts.data?.singleOrNull()?.id == CONNECTOR_SLACK_ACCOUNT &&
                    it.connected.data?.get(calendarTarget)?.accounts?.size == 1
            }
            assertEquals(slackTarget, updated.target)
            assertNull(updated.action)
            assertEachCount(1, fixture.scopedAccountReads(), fixture.scopedAccountReads("slack"))
            assertEquals(2, fixture.overviewRequests.get())
        }

    @Test
    fun cancellingAuthorizationResumesDirectoryAndReopenedDetailReads() {
        val reply = CountDownLatch(1)
        withModel(CONNECTOR_CALENDAR, configure = { it.overviewReplyGate = reply }) { _, model ->
            releaseLatches(reply) {
                model.enterDirectoryTab(ConnectorDirectoryScope.Connected)
                model.await { it.connected.startedAt != null }
                model.startBrowserAuth(CONNECTOR_CALENDAR_SECONDARY)
                model.reopen()
                assertNull(model.uiState.value.accounts.data)
                model.dismissAction()
            }
            val loaded = model.await {
                it.connected.data?.containsKey(calendarTarget) == true &&
                    it.accounts.data?.any { it.id == CONNECTOR_CALENDAR_SECONDARY } == true
            }
            assertNull(loaded.action)
            assertTrue(loaded.canChangeAccounts)
        }
    }

    @Test
    fun browserReturnPublishesOnlyTheConfirmedAccount() =
        withModel("gmail") { fixture, model ->
            model.startBrowserAuth(open = true, verifyUrl = true)
            model.resume()
            val pending = model.await { it.action?.problem == Problem.AuthorizationIncomplete }
            assertNull(pending.action?.result)
            assertFalse(pending.accountsFor("gmail").any { it.id == CONNECTOR_GMAIL_ACCOUNT })

            fixture.authorizeGmail()
            model.resume()
            val connected = model.awaitAuthorized()
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, connected.action?.target?.connectionId)
            assertEquals(AccountStatus.Connected, connected.accountsFor("gmail").single().status)
        }

    @Test
    fun aTemporaryBrowserReceiptReadFailureRetriesTheSameAuthorization() =
        withModel("gmail") { fixture, model ->
            model.startBrowserAuth(open = true)
            fixture.failOauthCompletion = true
            model.resume()
            model.awaitProblem(Problem.VerificationPending)

            fixture.authorizeGmail()
            fixture.failOauthCompletion = false
            val connected = model.awaitAuthorized()
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, connected.action?.target?.connectionId)
        }

    @Test
    fun deviceDenialEndsTheAttemptAndRequiresAnExplicitRestart() =
        withModel(
            CONNECTOR_DEVICE_EXAMPLE,
            configure = { it.devicePollInterval = 1 },
            includeGrantExamples = true,
        ) { fixture, model ->
            val cases =
                listOf(
                    "denied" to Problem.DeviceAuthorizationDenied,
                    "expired" to Problem.DeviceCodeExpired,
                    "error" to Problem.DeviceAuthorizationFailed,
                )
            for ((index, entry) in cases.withIndex()) {
                val (status, expected) = entry
                fixture.devicePollStatus = status
                model.startDeviceAuth(open = true)
                val action = requireNotNull(model.await { it.action?.problem == expected }.action)
                assertNull(action.authorization)
                assertFalse(action.browserOpened)
                assertEquals(index + 1, fixture.deviceStartRequests.get())
                assertEquals(index + 1, fixture.devicePollRequests.get())
            }
            model.startDeviceAuth()
            assertEquals(4, fixture.deviceStartRequests.get())
            assertEquals(3, fixture.devicePollRequests.get())
        }

    @Test
    fun lostDeviceCompletionIsReadBackOnTheOriginalSessionAfterExpiry() =
        withGatedDevicePollAtDeadline("complete") { fixture, model ->
            assertDeviceAuthorized(fixture, model, pollRequests = 2)
        }

    @Test
    fun unconfirmedDeviceCheckRetainsTheAttemptUntilAnExplicitTerminalResult() =
        withGatedDevicePollAtDeadline("pending") { fixture, model ->
            val verifying = model.await {
                it.action?.authorization is Authorization.DeviceVerification &&
                    it.action.problem == Problem.VerificationPending &&
                    !it.action.busy &&
                    fixture.devicePollRequests.get() == 2
            }
            assertFalse(verifying.canChangeAccounts)
            model.openBrowser { error("An expired device code must not reopen the provider") }
            model.startAuthorization(null, "device-auth", emptyMap())
            assertEquals(1, fixture.deviceStartRequests.get())
            fixture.devicePollStatus = "denied"
            model.checkAuthorization()
            val ended = model.awaitProblem(Problem.DeviceAuthorizationDenied)
            assertNull(ended.action?.authorization)
            assertTrue(ended.canChangeAccounts)
            assertEquals(3, fixture.devicePollRequests.get())
        }

    private fun withGatedDevicePollAtDeadline(
        status: String,
        loseFirstReply: Boolean = true,
        pauseBeforePoll: Boolean = false,
        beforeStart: suspend (ConnectorModel) -> Unit = {},
        atDeadline: suspend (ConnectorModel, ConnectorUiState) -> Unit = { _, _ -> },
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
                it.loseFirstDevicePollReply = loseFirstReply
                it.devicePollReplyGate = reply
            },
            includeGrantExamples = true,
            clock = clock,
        ) { fixture, model ->
            releaseLatches(reply) {
                beforeStart(model)
                model.startDeviceAuth(open = true)
                if (pauseBeforePoll) model.pause()
                fixture.devicePollReplyStarted.awaitReady()
                val before = model.uiState.value
                clock += 30.seconds
                atDeadline(model, before)
            }
            verify(fixture, model)
        }
    }

    private suspend fun assertDeviceAuthorized(
        fixture: ConnectorApiFixture,
        model: ConnectorModel,
        pollRequests: Int,
    ) {
        val result = model.awaitAuthorized()
        assertEquals(CONNECTOR_DEVICE_ACCOUNT, result.action?.target?.connectionId)
        assertEquals(AccountStatus.Connected, result.accounts.data?.single()?.status)
        assertEquals(1, fixture.deviceStartRequests.get())
        assertEquals(pollRequests, fixture.devicePollRequests.get())
    }

    @Test
    fun aDirectAuthorizationWithoutAReceiptRequiresAFreshAccountReadBeforeAnotherAttempt() =
        withModel(CONNECTOR_MANUAL_EXAMPLE, includeGrantExamples = true) { fixture, model ->
            fixture.failAccountReads = true
            fixture.loseManualReply = true
            val values = mapOf("workspace" to "example")
            model.startAuthorization(null, "manual", values)
            val pending = model.awaitProblem(Problem.AuthorizationUnconfirmed)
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
            val actual = refreshed.accountsFor(CONNECTOR_MANUAL_EXAMPLE).single().displayName
            assertEquals("Example workspace", actual)
            assertNull(refreshed.action?.result)
            assertEquals(1, fixture.manualRequests.get())
        }

    @Test
    fun aLostDisconnectResponseKeepsTheAccountUntilNormalSync() =
        withModel(CONNECTOR_CALENDAR) { fixture, model ->
            val initialReads = fixture.scopedAccountReads()
            fixture.loseDisconnectReply = true
            model.prepareAndDisconnect(CONNECTOR_CALENDAR_PRIMARY)
            val failed = model.awaitProblem(Problem.Failed)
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
}

internal class ConnectorNativeAuthorizationReturnTest : ConnectorModelTestFixture() {
    @Test
    fun onlyTheMatchingLinkSubmitsTheProofAndDuplicateLinksOnlyCheckTheReceipt() =
        withModel("gmail") { fixture, model ->
            model.startBrowserAuth(open = true, verifyUrl = true)
            val ticket = "t".repeat(43)
            assertFalse(
                model.onNativeAuthorizationReturn("99999999-9999-4999-8999-999999999999", ticket),
            )
            assertTrue(model.onNativeAuthorizationReturn(CONNECTOR_OAUTH_ATTEMPT, ticket))
            model.onNativeAuthorizationReturn(CONNECTOR_OAUTH_ATTEMPT, ticket)
            assertEquals(
                CONNECTOR_GMAIL_ACCOUNT,
                model.awaitAuthorized().action?.target?.connectionId,
            )
            assertEquals(listOf(ticket), fixture.oauthReturnTickets.toList())
            assertTrue(fixture.oauthCompletionRequests.get() >= 1)
        }

    @Test
    fun aDeniedBrowserReturnAllowsANewStartInsteadOfVerifyingAnImpossibleReceipt() =
        withModel("gmail") { fixture, model ->
            fixture.denyBrowserReturn = true
            model.startBrowserAuth(open = true)
            val ticket = "t".repeat(43)
            assertTrue(model.onNativeAuthorizationReturn(CONNECTOR_OAUTH_ATTEMPT, ticket))
            val failed = model.awaitProblem(Problem.Failed)
            assertNull(failed.action?.authorization)
            assertFalse(model.onNativeAuthorizationReturn(CONNECTOR_OAUTH_ATTEMPT, ticket))
            assertEquals(listOf(ticket), fixture.oauthReturnTickets.toList())
            assertEquals(0, fixture.oauthCompletionRequests.get())
        }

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
