package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.connectors.CustomConnectorAuthMode as AuthMode
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.time.*
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConnectorAuthorizationRetryAndFencingTest : ConnectorModelTestFixture() {
    private val customId = "44444444-4444-4444-8444-444444444444"
    private val customConnectionId = "55555555-5555-4555-8555-555555555555"

    private suspend fun TestScope.withVirtualModel(
        slug: String,
        includeGrantExamples: Boolean = false,
        clock: TimeSource = testTimeSource,
        wallClock: Clock = Clock.System,
        authorized: () -> Boolean = { true },
        configure: (ConnectorApiFixture) -> Unit = {},
        block: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        withMainModel(
            main = StandardTestDispatcher(testScheduler),
            configure = configure,
            includeGrantExamples = includeGrantExamples,
            clock = clock,
            snapshotClock = testTimeSource,
            wallClock = wallClock,
            isAuthorized = authorized,
        ) { fixture, model ->
            model.setOpen(true)
            model.select(ConnectorTarget.Builtin(slug))
            model.uiState.first {
                it.slug == slug && it.detail.data != null && it.accounts.data != null
            }
            runCurrent()
            block(fixture, model)
        }

    private fun pathDispatcher(dispatch: (String) -> MockResponse): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                dispatch(checkNotNull(request.requestUrl).encodedPath)
        }

    private suspend fun TestScope.withMockServer(
        dispatch: (String) -> MockResponse,
        block: suspend (MockWebServer) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            MockWebServer().use { server ->
                server.dispatcher = pathDispatcher(dispatch)
                server.start()
                block(server)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private suspend fun TestScope.withTransportAuthorization(
        server: MockWebServer,
        onSessionFailure: (ApiFailure) -> Unit = { throw AssertionError(it) },
        authorized: () -> Boolean = { true },
        block: suspend (ConnectorService, CustomConnectorAuthorization) -> Unit,
    ): Unit =
        server
            .testApiTransport("1.0.0") { "fixture-token" }
            .use { transport ->
                val service = ConnectorService(transport) {}
                val auth =
                    CustomConnectorAuthorization(
                        service,
                        backgroundScope,
                        onSessionFailure = onSessionFailure,
                        clock = testTimeSource,
                        authorized = authorized,
                    )
                block(service, auth)
            }

    private suspend fun TestScope.withTransportAuthorization(
        dispatch: (String) -> MockResponse,
        onSessionFailure: (ApiFailure) -> Unit = { throw AssertionError(it) },
        authorized: () -> Boolean = { true },
        block: suspend (ConnectorService, CustomConnectorAuthorization) -> Unit,
    ) =
        withMockServer(dispatch) { server ->
            withTransportAuthorization(server, onSessionFailure, authorized, block)
        }

    private suspend inline fun <reified T : ConnectorAuthorization> ConnectorModel
        .startAndOpenBrowser(method: String): T {
        startAuthorization(null, method, emptyMap())
        val state = uiState.first { it.action?.busy == false && it.action.authorization is T }
        openBrowser { true }
        return state.action?.authorization as T
    }

    private suspend fun CustomConnectorAuthorization.startOAuthAndOpenBrowser() {
        open(customConnector(AuthMode.OAuth), null, null)
        startOAuth()
        state.first { it?.busy == false && it.step is CustomConnectorAuthorizationStep.Browser }
        openBrowser { true }
    }

    private fun TestScope.advanceAndRun(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
    }

    private suspend fun <T> TestScope.awaitRetryAfterDelay(
        waitMillis: Long,
        attempts: AtomicInteger,
        expectedAttempt: Int,
        awaitSettled: suspend () -> T,
    ): T {
        advanceAndRun(waitMillis - 1)
        assertEquals(expectedAttempt - 1, attempts.get())
        advanceAndRun(1)
        return awaitSettled().also { runCurrent() }
    }

    @Test
    fun builtInVerificationUsesContinuousRetryDelaysAndHonorsRetryAfterWithoutAdvancingIndex() =
        runTest(timeout = 15.seconds) {
            withVirtualModel("gmail") { fixture, model ->
                val attempts = AtomicInteger()
                fixture.oauthCompletionHandler = {
                    when (attempts.incrementAndGet()) {
                        1 -> MockResponse().setResponseCode(429).setHeader("Retry-After", 10)
                        2,
                        3,
                        4 -> MockResponse().setResponseCode(503)
                        else -> null
                    }
                }
                val browser = model.startAndOpenBrowser<ConnectorAuthorization.Browser>("oauth")
                // Complete the grant before testing receipt backoff. Until the ticket arrives
                // the proof expiry timer can advance virtual time during the HTTP read.
                val ticket = "r".repeat(43)
                assertTrue(model.onNativeAuthorizationReturn(browser.attemptId, ticket))
                model.uiState.first {
                    attempts.get() == 1 &&
                        it.action?.busy == false &&
                        it.action.problem == ConnectorProblem.VerificationPending
                }
                runCurrent()

                // Retry-After: 10s governs the first retry without advancing the backoff index;
                // subsequent retries without Retry-After follow continuousRetryDelays (3s, 3s, 6s).
                for ((expected, waitMillis) in listOf(2 to 10_000L, 3 to 3_000L, 4 to 3_000L)) {
                    awaitRetryAfterDelay(waitMillis, attempts, expected) {
                        model.uiState.first {
                            attempts.get() == expected && it.action?.busy == false
                        }
                    }
                }
                val authorized =
                    awaitRetryAfterDelay(6_000L, attempts, 5) {
                        model.uiState.first { it.action?.result == ConnectorResult.Authorized }
                    }
                assertEquals(CONNECTOR_GMAIL_ACCOUNT, authorized.action?.target?.connectionId)
                assertEquals(5, attempts.get())
                assertEquals(listOf(ticket), fixture.oauthReturnTickets.toList())
            }
        }

    @Test
    fun anExpiredBrowserReturnCanOnlyReadTheReceipt() =
        runTest(timeout = 15.seconds) {
            withVirtualModel("gmail") { fixture, model ->
                val browser = model.startAndOpenBrowser<ConnectorAuthorization.Browser>("oauth")
                advanceAndRun(OAUTH_AUTHORIZATION_WINDOW.inWholeMilliseconds)
                assertTrue(model.onNativeAuthorizationReturn(browser.attemptId, "t".repeat(43)))
                val expired =
                    model.uiState.first {
                        it.action?.busy == false &&
                            it.action.problem == ConnectorProblem.AuthorizationIncomplete
                    }
                assertNull(expired.action?.authorization)
                assertTrue(fixture.oauthReturnTickets.isEmpty())
                assertTrue(fixture.oauthCompletionRequests.get() > 0)
            }
        }

    @Test
    fun devicePollHonorsRetryAfterOn429And503WithoutOverwritingSteadyInterval() =
        runTest(timeout = 15.seconds) {
            val awaitingNextSchedule = AtomicBoolean(false)
            val nextWaitScheduled = Channel<Unit>(Channel.UNLIMITED)
            val pollTimes = Channel<Long>(Channel.UNLIMITED)
            val observableClock =
                object : TimeSource {
                    override fun markNow(): TimeMark {
                        val base = testTimeSource.markNow()
                        return object : TimeMark {
                            override fun elapsedNow(): Duration {
                                if (awaitingNextSchedule.compareAndSet(true, false))
                                    nextWaitScheduled.trySend(Unit)
                                return base.elapsedNow()
                            }
                        }
                    }
                }
            try {
                withVirtualModel(
                    CONNECTOR_DEVICE_EXAMPLE,
                    includeGrantExamples = true,
                    clock = observableClock,
                    configure = {
                        it.devicePollInterval = 2
                        it.deviceExpiresIn = 60
                        it.devicePollStatus = "complete"
                    },
                ) { fixture, model ->
                    fixture.devicePollHandler = { attempt ->
                        if (attempt <= 3) awaitingNextSchedule.set(true)
                        pollTimes.trySend(testScheduler.currentTime)
                        when (attempt) {
                            1 -> MockResponse().setResponseCode(429).setHeader("Retry-After", 9)
                            2 -> """{"status":"pending","interval":2}""".toJsonResponse()
                            3 -> MockResponse().setResponseCode(503).setHeader("Retry-After", 7)
                            else -> null
                        }
                    }
                    model.startAndOpenBrowser<ConnectorAuthorization.Device>("device-auth")
                    runCurrent()

                    suspend fun expectPollAfter(waitMillis: Long, expectedTime: Long) {
                        advanceAndRun(waitMillis - 1)
                        assertNull(pollTimes.tryReceive().getOrNull())
                        advanceAndRun(1)
                        assertEquals(expectedTime, pollTimes.receive())
                        nextWaitScheduled.receive()
                        runCurrent()
                    }

                    expectPollAfter(2_000L, 2_000L)
                    expectPollAfter(9_000L, 11_000L)
                    expectPollAfter(2_000L, 13_000L)

                    advanceAndRun(6_999)
                    assertNull(pollTimes.tryReceive().getOrNull())
                    advanceAndRun(1)
                    assertEquals(20_000L, pollTimes.receive())
                    val authorized =
                        model.uiState.first { it.action?.result == ConnectorResult.Authorized }
                    assertEquals(CONNECTOR_DEVICE_ACCOUNT, authorized.action?.target?.connectionId)
                }
            } finally {
                pollTimes.close()
                nextWaitScheduled.close()
            }
        }

    @Test
    fun deviceVerificationWaitsForRetryAfterBeyondCodeExpiry() =
        runTest(timeout = 15.seconds) {
            withDeviceExpiringDuringRetryAfter(expectedPollTimes = listOf(2_000L, 11_000L)) {
                model,
                attempt ->
                val verifying = ConnectorAuthorization.DeviceVerification(attempt)
                assertEquals(verifying, model.uiState.value.action?.authorization)
                assertEquals(false, model.uiState.value.action?.busy)

                advanceAndRun(4_999)
                assertEquals(verifying, model.uiState.value.action?.authorization)
                assertEquals(false, model.uiState.value.action?.busy)
                advanceAndRun(1)
                val result = model.uiState.first { it.action?.result == ConnectorResult.Authorized }
                assertEquals(CONNECTOR_DEVICE_ACCOUNT, result.action?.target?.connectionId)
            }
        }

    @Test
    fun resumingDeviceVerificationHonorsEachServerDeadline() =
        runTest(timeout = 15.seconds) {
            withDeviceExpiringDuringRetryAfter(
                retryAfterSeconds = listOf(9, 7),
                expectedPollTimes = listOf(2_000L, 11_000L, 18_000L),
            ) { model, _ ->
                model.pause()
                advanceAndRun(2_000)
                model.resume()
                model.uiState.first { it.action?.busy == true }
                model.uiState.first {
                    it.action?.problem == ConnectorProblem.VerificationPending && !it.action.busy
                }

                advanceAndRun(2_000)
                model.pauseAndResume()
                model.uiState.first { it.action?.result == ConnectorResult.Authorized }
            }
        }

    @Test
    fun dismissingDeviceVerificationCancelsTheDeferredCheck() =
        runTest(timeout = 15.seconds) {
            withDeviceExpiringDuringRetryAfter { model, _ ->
                model.dismissAction()
                advanceAndRun(5_000)
                assertNull(model.uiState.value.action)
            }
        }

    @Test
    fun losingAuthorizationWhileWaitingForDeviceVerificationClearsTheAttempt() =
        runTest(timeout = 15.seconds) {
            var authorized = true
            withDeviceExpiringDuringRetryAfter(authorized = { authorized }) { model, _ ->
                authorized = false
                advanceAndRun(5_000)
                assertNull(model.uiState.value.action)
            }
        }

    @Test
    fun rateLimitedDeviceCodeExpiresWithoutVerification() =
        runTest(timeout = 15.seconds) {
            withDeviceExpiringDuringRetryAfter(status = 429) { model, _ ->
                assertEquals(
                    ConnectorProblem.DeviceCodeExpired,
                    model.uiState.value.action?.problem,
                )
                assertNull(model.uiState.value.action?.authorization)
                advanceAndRun(5_000)
            }
        }

    private suspend fun TestScope.withDeviceExpiringDuringRetryAfter(
        status: Int = 503,
        retryAfterSeconds: List<Int> = listOf(9),
        authorized: () -> Boolean = { true },
        expectedPollTimes: List<Long> = listOf(2_000L),
        block: suspend (ConnectorModel, ConnectorAuthorization.Device) -> Unit,
    ) {
        val pollTimes = ConcurrentLinkedQueue<Long>()
        withVirtualModel(
            CONNECTOR_DEVICE_EXAMPLE,
            includeGrantExamples = true,
            authorized = authorized,
            configure = {
                it.devicePollInterval = 2
                it.deviceExpiresIn = 6
                it.devicePollStatus = "complete"
            },
        ) { fixture, model ->
            fixture.devicePollHandler = { attempt ->
                pollTimes.add(testScheduler.currentTime)
                retryAfterSeconds.getOrNull(attempt - 1)?.let {
                    MockResponse().setResponseCode(status).setHeader("Retry-After", it)
                }
            }
            val device = model.startAndOpenBrowser<ConnectorAuthorization.Device>("device-auth")
            model.uiState.first { it.action?.authorization !is ConnectorAuthorization.Device }
            assertEquals(6_000L, currentTime)
            block(model, device)
            assertEquals(expectedPollTimes, pollTimes.toList())
            assertEquals(1, fixture.deviceStartRequests.get())
        }
    }

    @Test
    fun builtInReceiptReadbackIncompatibleResponseClearsReconcilingWithoutLooping() =
        runTest(timeout = 15.seconds) {
            withVirtualModel("gmail") { fixture, model ->
                model.startAndOpenBrowser<ConnectorAuthorization.Browser>("oauth")
                fixture.authorizeGmail()
                val accountReads = AtomicInteger()
                fixture.accountListHandler = {
                    accountReads.incrementAndGet()
                    "not-json".toJsonResponse()
                }

                model.checkAuthorization()
                // AuthorizationUnconfirmed clears reconciling and triggers one non-retrying
                // detail account refresh while open and foregrounded.
                val settled =
                    model.uiState.first {
                        it.action?.busy == false &&
                            it.action.problem != null &&
                            it.accounts.failure != null &&
                            it.accounts.startedAt == null
                    }
                runCurrent()
                assertNull(settled.action?.authorization)
                assertEquals(ConnectorProblem.AuthorizationUnconfirmed, settled.action?.problem)
                assertEquals(ConnectorReadFailure.Sustained, settled.accounts.failure)
                assertEquals(1, fixture.oauthCompletionRequests.get())
                assertEquals(2, accountReads.get())

                advanceAndRun(60_000)
                assertEquals(1, fixture.oauthCompletionRequests.get())
                assertEquals(2, accountReads.get())
            }
        }

    @Test
    fun customAuthorizationFencesUnauthorizedAndWorkspaceSessionFailures() =
        runTest(timeout = 15.seconds) {
            val readbackStatus = AtomicInteger(401)
            val readbackCount = AtomicInteger()
            val fencedCompletionCount = AtomicInteger()
            withMockServer(
                dispatch = { path ->
                    when (path) {
                        "/api/custom-connectors/$customId/oauth2/start" ->
                            """{"result":"authorization","authorizationUrl":"https://provider.example/auth","oauthAttemptId":"attempt-fenced"}"""
                                .toJsonResponse()
                        "/api/connector-accounts/oauth-completions/attempt-fenced" -> {
                            fencedCompletionCount.incrementAndGet()
                            MockResponse().setResponseCode(404)
                        }
                        "/api/custom-connectors/$customId/values" ->
                            customValuesJson().toJsonResponse()
                        "/api/connector-accounts/$customConnectionId" -> {
                            readbackCount.incrementAndGet()
                            when (val code = readbackStatus.get()) {
                                426 ->
                                    """{"error":{"code":"upgrade_required","minimumSupportedVersion":"9.9.9"}}"""
                                        .toJsonResponse(426)
                                else -> MockResponse().setResponseCode(code)
                            }
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                },
            ) { server ->
                val manual = customConnector(AuthMode.Manual)
                val values = mapOf("api_token" to "secret-value")

                // 1. Unauthorized session prevents opening and clears on 401 session failure.
                var authorized = false
                val sessionFailures = mutableListOf<ApiFailure>()
                withTransportAuthorization(
                    server,
                    onSessionFailure = {
                        sessionFailures += it
                        authorized = false
                    },
                    authorized = { authorized },
                ) { _, auth ->
                    auth.open(manual, null, null)
                    assertNull(auth.state.value)

                    authorized = true
                    auth.open(manual, null, null)
                    auth.submitValues(values)
                    auth.state.first { it == null }
                    assertEquals(1, sessionFailures.size)
                    advanceAndRun(60_000)
                    assertEquals(1, readbackCount.get())
                }

                // 2. UpdateRequired (426) is definitive even if onSessionFailure does not
                // cancel scope or revoke authorized().
                readbackStatus.set(426)
                readbackCount.set(0)
                val updateFailures = mutableListOf<ApiFailure>()
                withTransportAuthorization(server, { updateFailures += it }) { _, auth ->
                    auth.open(manual, null, null)
                    auth.submitValues(values)
                    val settled = auth.state.first { it != null && !it.busy && it.problem != null }
                    assertTrue(updateFailures.single() is ApiFailure.UpdateRequired)
                    assertNull(settled?.step)
                    assertFalse(settled?.reconciling == true)
                    assertEquals(ConnectorProblem.Failed, settled?.problem)

                    advanceAndRun(60_000)
                    assertEquals(1, readbackCount.get())
                }

                // 3. Native OAuth return clears state and skips completion when unauthorized.
                var oauthAuthorized = true
                withTransportAuthorization(server, authorized = { oauthAuthorized }) { _, auth ->
                    auth.startOAuthAndOpenBrowser()
                    oauthAuthorized = false
                    assertFalse(auth.onNativeAuthorizationReturn("attempt-fenced"))
                    assertNull(auth.state.value)
                    runCurrent()
                    assertEquals(0, fencedCompletionCount.get())
                }
            }
        }

    @Test
    fun connectorModelWallClockControlsPermissionsAndHasPendingPermissionChanges() =
        runTest(timeout = 15.seconds) {
            val permission = OTHER_CONNECTOR_ENDPOINTS
            val base = Clock.System.now() + 10.days
            var fakeNow = base
            val wallClock =
                object : Clock {
                    override fun now(): Instant = fakeNow
                }
            withVirtualModel(
                CONNECTOR_CALENDAR,
                wallClock = wallClock,
                configure = {
                    it.setFirewallGrant(CONNECTOR_CALENDAR, permission, "allow", base + 1.hours)
                },
            ) { _, model ->
                model.showPermissions()
                model.uiState.first {
                    it.slug == CONNECTOR_CALENDAR &&
                        it.permissions.data != null &&
                        it.permissionGrants.data != null
                }
                model.editPermissions(listOf(permission), ConnectorFirewallChoice.Deny)
                assertTrue(model.hasPendingPermissionChanges())

                // Advancing the injected wallClock past the grant expiry causes the grant to
                // fall back to the Deny default even though Clock.System.now() is 10 days earlier.
                fakeNow = base + 2.hours
                assertFalse(model.hasPendingPermissionChanges())
                model.editPermissions(listOf(permission), ConnectorFirewallChoice.Deny)
                assertTrue(model.uiState.value.permissionDraft.edits.isEmpty())
            }
        }

    @Test
    fun nativeReturnAndDirectoryCustomAuthorizationHonorAuthorizedGate() =
        runTest(timeout = 15.seconds) {
            var authorized = true
            withVirtualModel("gmail", authorized = { authorized }) { fixture, model ->
                val browser = model.startAndOpenBrowser<ConnectorAuthorization.Browser>("oauth")

                assertTrue(model.isSessionAuthorized)
                authorized = false
                assertFalse(model.isSessionAuthorized)
                assertFalse(model.onNativeAuthorizationReturn(browser.attemptId))
                runCurrent()
                assertNull(model.uiState.value.action)
                assertEquals(0, fixture.oauthCompletionRequests.get())

                model.customAuthorization.open(customConnector(AuthMode.Manual), null, null)
                assertNull(model.customAuthorization.state.value)
            }
        }

    @Test
    fun midFlightSessionRevocationSkipsReceiptReadbackAndClearsBothBuiltInAndCustom() =
        runTest(timeout = 15.seconds) {
            var builtinAuthorized = true
            val manualGate = CountDownLatch(1)
            withVirtualModel(
                CONNECTOR_MANUAL_EXAMPLE,
                includeGrantExamples = true,
                authorized = { builtinAuthorized },
                configure = { it.manualReplyGate = manualGate },
            ) { fixture, model ->
                releaseLatches(manualGate) {
                    model.startAuthorization(null, "manual", mapOf("workspace" to "example"))
                    runCurrent()
                    withContext(Dispatchers.IO) {
                        assertTrue(fixture.manualReplyStarted.await(10, TimeUnit.SECONDS))
                    }
                    builtinAuthorized = false
                }
                model.uiState.first { it.action == null }
                advanceAndRun(60_000)
                assertEquals(1L, fixture.manualAccountReadStarted.count)
                assertNull(model.uiState.value.action)
            }

            val valuesBarrier = LatchGate()
            val customReadbackCount = AtomicInteger()
            var customAuthorized = true
            releaseLatches(valuesBarrier.release) {
                withTransportAuthorization(
                    dispatch = { path ->
                        when (path) {
                            "/api/custom-connectors/$customId/values" -> {
                                valuesBarrier.hold()
                                customValuesJson().toJsonResponse()
                            }
                            "/api/connector-accounts/$customConnectionId" -> {
                                customReadbackCount.incrementAndGet()
                                customAccountJson().toJsonResponse()
                            }
                            else -> MockResponse().setResponseCode(404)
                        }
                    },
                    authorized = { customAuthorized },
                ) { service, auth ->
                    auth.open(customConnector(AuthMode.Manual), null, null)
                    releaseLatches(valuesBarrier.release) {
                        auth.submitValues(mapOf("api_token" to "secret-value"))
                        runCurrent()
                        withContext(Dispatchers.IO) {
                            assertTrue(valuesBarrier.started.await(10, TimeUnit.SECONDS))
                        }
                        customAuthorized = false
                    }
                    auth.state.first { it == null }
                    advanceAndRun(60_000)
                    assertEquals(0, customReadbackCount.get())
                    assertNull(auth.state.value)
                    val actual =
                        service.setCustomValues(
                            customId,
                            null,
                            listOf(
                                CustomConnectorFieldValue(
                                    "api_token",
                                    CustomConnectorFieldKind.Secret,
                                    "secret-value",
                                ),
                            ),
                        )
                    assertEquals(customConnectionId, actual)
                }
            }
        }

    @Test
    fun devicePollIncompatibleResponseTransitionsToDeviceVerificationInsteadOfFailing() =
        runTest(timeout = 15.seconds) {
            withVirtualModel(
                CONNECTOR_DEVICE_EXAMPLE,
                includeGrantExamples = true,
                configure = {
                    it.devicePollInterval = 2
                    it.deviceExpiresIn = 60
                    it.devicePollStatus = "complete"
                },
            ) { fixture, model ->
                fixture.devicePollHandler = { attempt ->
                    when (attempt) {
                        1 -> "not-json".toJsonResponse()
                        2 -> """{"status":"pending","interval":2}""".toJsonResponse()
                        else -> null
                    }
                }
                model.startAndOpenBrowser<ConnectorAuthorization.Device>("device-auth")
                runCurrent()

                advanceAndRun(2_000)
                val verifying =
                    model.uiState.first {
                        fixture.devicePollRequests.get() == 2 &&
                            it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.DeviceVerification
                    }
                assertEquals(ConnectorProblem.VerificationPending, verifying.action?.problem)

                advanceAndRun(30_000)
                assertEquals(2, fixture.devicePollRequests.get())

                model.checkAuthorization()
                val authorized =
                    model.uiState.first { it.action?.result == ConnectorResult.Authorized }
                assertEquals(CONNECTOR_DEVICE_ACCOUNT, authorized.action?.target?.connectionId)
                assertEquals(3, fixture.devicePollRequests.get())
            }
        }

    @Test
    fun externalCodeIncompatibleResponseSetsAuthorizationUnconfirmedAndClearsStep() =
        runTest(timeout = 15.seconds) {
            withVirtualModel(CONNECTOR_EXTERNAL_EXAMPLE, includeGrantExamples = true) {
                fixture,
                model ->
                model.startAuthorization(null, "external-code", emptyMap())
                model.uiState.first {
                    it.action?.busy == false &&
                        it.action.authorization is ConnectorAuthorization.External
                }
                fixture.failAccountReads = true
                fixture.externalCodeHandler = { "not-json".toJsonResponse() }

                model.completeExternal(CONNECTOR_EXAMPLE_EXTERNAL_CODE)
                val settled =
                    model.uiState.first {
                        fixture.externalCodeRequests.get() == 1 &&
                            it.action?.busy == false &&
                            it.action.problem != null
                    }
                assertNull(settled.action?.authorization)
                assertEquals(ConnectorProblem.AuthorizationUnconfirmed, settled.action?.problem)
                assertNull(settled.accounts.data)
                assertFalse(settled.canChangeAccounts)

                model.completeExternal(CONNECTOR_EXAMPLE_EXTERNAL_CODE)
                model.checkExternalAuthorization()
                runCurrent()
                assertEquals(1, fixture.externalCodeRequests.get())
            }
        }

    @Test
    fun switchingOrClearingConnectorSelectionDismissesBuiltInAuthorization() =
        runTest(timeout = 15.seconds) {
            withVirtualModel("gmail") { _, model ->
                model.startAndOpenBrowser<ConnectorAuthorization.Browser>("oauth")
                assertFalse(model.uiState.value.canChangeDefinition)

                model.select(ConnectorTarget.Builtin("slack"))
                val slack =
                    model.uiState.first {
                        it.slug == "slack" && it.detail.data != null && it.accounts.data != null
                    }
                runCurrent()
                assertNull(slack.action)
                assertTrue(slack.canChangeDefinition)
                assertTrue(slack.canChangeAccounts)

                model.startAndOpenBrowser<ConnectorAuthorization.Browser>("oauth")
                assertNotNull(model.uiState.value.action)
                model.select(null)
                runCurrent()
                assertNull(model.uiState.value.action)
                assertTrue(model.uiState.value.canChangeDefinition)
            }
        }

    @Test
    fun busyBuiltInAuthorizationSelfClearsWhenSettlingAfterConnectorDeselection() =
        runTest(timeout = 15.seconds) {
            val manualGate = CountDownLatch(1)
            withVirtualModel(
                CONNECTOR_MANUAL_EXAMPLE,
                includeGrantExamples = true,
                configure = {
                    it.manualReplyGate = manualGate
                    it.loseManualReply = true
                },
            ) { fixture, model ->
                releaseLatches(manualGate) {
                    model.startAuthorization(null, "manual", mapOf("workspace" to "example"))
                    runCurrent()
                    withContext(Dispatchers.IO) {
                        assertTrue(fixture.manualReplyStarted.await(10, TimeUnit.SECONDS))
                    }
                    assertTrue(model.uiState.value.action?.busy == true)

                    // Deselecting while busy cannot drop the in-flight request mid-call, but once
                    // the non-reconciling failure settles it must clear without leaking.
                    model.select(null)
                    runCurrent()
                }
                val cleared = model.uiState.first { it.action == null }
                assertNull(cleared.target)
                assertTrue(cleared.canChangeDefinition)

                model.select(ConnectorTarget.Builtin("gmail"))
                val gmail =
                    model.uiState.first {
                        it.slug == "gmail" && it.detail.data != null && it.accounts.data != null
                    }
                assertNull(gmail.action)
                assertTrue(gmail.canChangeAccounts)
            }
        }

    private fun customConnector(mode: AuthMode) =
        CustomConnectorDefinition(
            id = customId,
            slug = "_crm",
            displayName = "CRM",
            iconDataUrl = null,
            authMode = mode,
            fields =
                if (mode == AuthMode.Manual) {
                    listOf(
                        CustomConnectorField(
                            key = "api_token",
                            label = "API Token",
                            kind = CustomConnectorFieldKind.Secret,
                            required = true,
                        ),
                    )
                } else {
                    emptyList()
                },
            integrationManaged = false,
            managedStatus = null,
            updatedAt = Instant.parse("2026-12-14T00:00:00Z"),
        )

    private fun customValuesJson(): String =
        FixtureCustomConnector(
                id = customId,
                slug = "_crm",
                displayName = "CRM",
                fields = listOf(FixtureCustomField("api_token", "API Token")),
            )
            .toJson(mapOf("connectionId" to JsonPrimitive(customConnectionId)))
            .toString()

    private fun customAccountJson(): String =
        """{"id":"$customConnectionId","target":{"kind":"custom","customConnectorId":"$customId"},"authMethod":"oauth","displayName":"CRM","isDefault":true,"externalId":null,"externalUsername":null,"externalEmail":null,"oauthScopes":null,"connectionStatus":"connected","reconnectReason":null,"tokenExpiresAt":null,"createdAt":"2026-12-08T00:00:00Z","updatedAt":"2026-12-08T00:00:00Z","missingRequiredFields":[],"configuredFieldKeys":[]}"""
}
