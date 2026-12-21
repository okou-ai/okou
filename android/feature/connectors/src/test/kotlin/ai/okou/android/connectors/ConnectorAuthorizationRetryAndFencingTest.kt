package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_DEVICE_ACCOUNT
import ai.okou.android.CONNECTOR_DEVICE_EXAMPLE
import ai.okou.android.CONNECTOR_EXAMPLE_EXTERNAL_CODE
import ai.okou.android.CONNECTOR_EXTERNAL_EXAMPLE
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.CONNECTOR_MANUAL_EXAMPLE
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.FixtureCustomConnector
import ai.okou.android.FixtureCustomField
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.jsonResponse
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.testTimeSource
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConnectorAuthorizationRetryAndFencingTest {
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
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            ConnectorApiFixture(includeGrantExamples = includeGrantExamples).use { fixture ->
                configure(fixture)
                val model =
                    ViewModelProvider.create(
                            store,
                            viewModelFactory {
                                initializer {
                                    ConnectorModel(
                                        fixture.service,
                                        authorized = authorized,
                                        clock = clock,
                                        snapshotClock = testTimeSource,
                                        wallClock = wallClock,
                                    ) {
                                        throw AssertionError("Unexpected session failure", it)
                                    }
                                }
                            },
                        )[ConnectorModel::class]
                val modelJob = model.viewModelScope.coroutineContext.job
                try {
                    model.setOpen(true)
                    model.select(ConnectorTarget.Builtin(slug))
                    model.uiState.first {
                        it.slug == slug && it.detail.data != null && it.accounts.data != null
                    }
                    runCurrent()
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

    private suspend fun TestScope.withMockServer(
        dispatch: (String) -> MockResponse,
        block: suspend (MockWebServer) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            MockWebServer().use { server ->
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            dispatch(checkNotNull(request.requestUrl).encodedPath)
                    }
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
    ) {
        ApiTransport(
                server.url("/"),
                { "fixture-token" },
                version = "1.0.0",
                allowLoopbackCleartext = true,
            )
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
        open(customConnector(CustomConnectorAuthMode.OAuth), null, null)
        startOAuth()
        state.first {
            it?.busy == false && it.step is CustomConnectorAuthorizationStep.Browser
        }
        openBrowser { true }
    }

    private suspend fun <T> TestScope.awaitRetryAfterDelay(
        waitMillis: Long,
        attempts: AtomicInteger,
        expectedAttempt: Int,
        awaitSettled: suspend () -> T,
    ): T {
        advanceTimeBy(waitMillis - 1)
        runCurrent()
        assertEquals(expectedAttempt - 1, attempts.get())
        advanceTimeBy(1)
        runCurrent()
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
                        else -> {
                            fixture.authorizeGmail()
                            null
                        }
                    }
                }
                model.startAndOpenBrowser<ConnectorAuthorization.Browser>("oauth")
                model.checkAuthorization()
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
                                if (awaitingNextSchedule.compareAndSet(true, false)) {
                                    nextWaitScheduled.trySend(Unit)
                                }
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
                            2 -> jsonResponse("""{"status":"pending","interval":2}""")
                            3 -> MockResponse().setResponseCode(503).setHeader("Retry-After", 7)
                            else -> null
                        }
                    }
                    model.startAndOpenBrowser<ConnectorAuthorization.Device>("device-auth")
                    runCurrent()

                    suspend fun expectPollAfter(waitMillis: Long, expectedTime: Long) {
                        advanceTimeBy(waitMillis - 1)
                        runCurrent()
                        assertNull(pollTimes.tryReceive().getOrNull())
                        advanceTimeBy(1)
                        runCurrent()
                        assertEquals(expectedTime, pollTimes.receive())
                        nextWaitScheduled.receive()
                        runCurrent()
                    }

                    expectPollAfter(2_000L, 2_000L)
                    expectPollAfter(9_000L, 11_000L)
                    expectPollAfter(2_000L, 13_000L)

                    advanceTimeBy(6_999)
                    runCurrent()
                    assertNull(pollTimes.tryReceive().getOrNull())
                    advanceTimeBy(1)
                    runCurrent()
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
    fun builtInReceiptReadbackIncompatibleResponseClearsReconcilingWithoutLooping() =
        runTest(timeout = 15.seconds) {
            withVirtualModel("gmail") { fixture, model ->
                model.startAndOpenBrowser<ConnectorAuthorization.Browser>("oauth")
                fixture.authorizeGmail()
                val accountReads = AtomicInteger()
                fixture.accountListHandler = {
                    accountReads.incrementAndGet()
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("not-json")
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

                advanceTimeBy(60_000)
                runCurrent()
                assertEquals(1, fixture.oauthCompletionRequests.get())
                assertEquals(2, accountReads.get())
            }
        }

    @Test
    fun customAuthorizationUsesContinuousRetryDelaysAndHonorsRetryAfter() =
        runTest(timeout = 15.seconds) {
            val completionAttempts = AtomicInteger()
            withTransportAuthorization(
                dispatch = { path ->
                    when (path) {
                        "/api/custom-connectors/$customId/oauth2/start" ->
                            jsonResponse(
                                """{"result":"authorization","authorizationUrl":"https://provider.example/auth","oauthAttemptId":"attempt-1"}""",
                            )
                        "/api/connector-accounts/oauth-completions/attempt-1" ->
                            when (completionAttempts.incrementAndGet()) {
                                1 ->
                                    MockResponse().setResponseCode(429).setHeader("Retry-After", 10)
                                2,
                                3,
                                4 -> MockResponse().setResponseCode(503)
                                else -> jsonResponse("""{"connectionId":"$customConnectionId"}""")
                            }
                        "/api/connector-accounts/$customConnectionId" ->
                            jsonResponse(customAccountJson())
                        else -> MockResponse().setResponseCode(404)
                    }
                },
            ) { _, auth ->
                auth.startOAuthAndOpenBrowser()
                auth.checkAuthorization()
                auth.state.first {
                    completionAttempts.get() == 1 &&
                        it?.busy == false &&
                        it.problem == ConnectorProblem.VerificationPending
                }
                runCurrent()

                for ((expected, waitMillis) in listOf(2 to 10_000L, 3 to 3_000L, 4 to 3_000L)) {
                    awaitRetryAfterDelay(waitMillis, completionAttempts, expected) {
                        auth.state.first {
                            completionAttempts.get() == expected && it?.busy == false
                        }
                    }
                }
                val confirmed =
                    awaitRetryAfterDelay(6_000L, completionAttempts, 5) {
                        auth.state.first { it?.authorizedConnectionId != null }
                    }
                assertEquals(customConnectionId, confirmed?.authorizedConnectionId)
                assertEquals(5, completionAttempts.get())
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
                            jsonResponse(
                                """{"result":"authorization","authorizationUrl":"https://provider.example/auth","oauthAttemptId":"attempt-fenced"}""",
                            )
                        "/api/connector-accounts/oauth-completions/attempt-fenced" -> {
                            fencedCompletionCount.incrementAndGet()
                            MockResponse().setResponseCode(404)
                        }
                        "/api/custom-connectors/$customId/values" ->
                            jsonResponse(customValuesJson())
                        "/api/connector-accounts/$customConnectionId" -> {
                            readbackCount.incrementAndGet()
                            when (val code = readbackStatus.get()) {
                                426 ->
                                    MockResponse()
                                        .setResponseCode(426)
                                        .setHeader("Content-Type", "application/json")
                                        .setBody(
                                            """{"error":{"code":"upgrade_required","minimumSupportedVersion":"9.9.9"}}""",
                                        )
                                else -> MockResponse().setResponseCode(code)
                            }
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                },
            ) { server ->
                val manual = customConnector(CustomConnectorAuthMode.Manual)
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
                    advanceTimeBy(60_000)
                    runCurrent()
                    assertEquals(1, readbackCount.get())
                }

                // 2. UpdateRequired (426) is definitive even if onSessionFailure does not
                // cancel scope or revoke authorized().
                readbackStatus.set(426)
                readbackCount.set(0)
                val updateFailures = mutableListOf<ApiFailure>()
                withTransportAuthorization(
                    server,
                    onSessionFailure = { updateFailures += it },
                ) { _, auth ->
                    auth.open(manual, null, null)
                    auth.submitValues(values)
                    val settled = auth.state.first { it != null && !it.busy && it.problem != null }
                    assertTrue(updateFailures.single() is ApiFailure.UpdateRequired)
                    assertNull(settled?.step)
                    assertFalse(settled?.reconciling == true)
                    assertEquals(ConnectorProblem.Failed, settled?.problem)

                    advanceTimeBy(60_000)
                    runCurrent()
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

                model.customAuthorization.open(
                    customConnector(CustomConnectorAuthMode.Manual),
                    null,
                    null,
                )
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
                try {
                    model.startAuthorization(null, "manual", mapOf("workspace" to "example"))
                    runCurrent()
                    withContext(Dispatchers.IO) {
                        assertTrue(fixture.manualReplyStarted.await(10, TimeUnit.SECONDS))
                    }
                    builtinAuthorized = false
                } finally {
                    manualGate.countDown()
                }
                model.uiState.first { it.action == null }
                advanceTimeBy(60_000)
                runCurrent()
                assertEquals(1L, fixture.manualAccountReadStarted.count)
                assertNull(model.uiState.value.action)
            }

            val valuesStarted = CountDownLatch(1)
            val valuesGate = CountDownLatch(1)
            val customReadbackCount = AtomicInteger()
            var customAuthorized = true
            try {
                withTransportAuthorization(
                    dispatch = { path ->
                        when (path) {
                            "/api/custom-connectors/$customId/values" -> {
                                valuesStarted.countDown()
                                valuesGate.await()
                                jsonResponse(customValuesJson())
                            }
                            "/api/connector-accounts/$customConnectionId" -> {
                                customReadbackCount.incrementAndGet()
                                jsonResponse(customAccountJson())
                            }
                            else -> MockResponse().setResponseCode(404)
                        }
                    },
                    authorized = { customAuthorized },
                ) { service, auth ->
                    auth.open(customConnector(CustomConnectorAuthMode.Manual), null, null)
                    try {
                        auth.submitValues(mapOf("api_token" to "secret-value"))
                        runCurrent()
                        withContext(Dispatchers.IO) {
                            assertTrue(valuesStarted.await(10, TimeUnit.SECONDS))
                        }
                        customAuthorized = false
                    } finally {
                        valuesGate.countDown()
                    }
                    auth.state.first { it == null }
                    advanceTimeBy(60_000)
                    runCurrent()
                    assertEquals(0, customReadbackCount.get())
                    assertNull(auth.state.value)
                    assertEquals(
                        customConnectionId,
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
                        ),
                    )
                }
            } finally {
                valuesGate.countDown()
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
                        1 ->
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "application/json")
                                .setBody("not-json")
                        2 -> jsonResponse("""{"status":"pending","interval":2}""")
                        else -> null
                    }
                }
                model.startAndOpenBrowser<ConnectorAuthorization.Device>("device-auth")
                runCurrent()

                advanceTimeBy(2_000)
                runCurrent()
                val verifying =
                    model.uiState.first {
                        fixture.devicePollRequests.get() == 2 &&
                            it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.DeviceVerification
                    }
                assertEquals(ConnectorProblem.VerificationPending, verifying.action?.problem)

                advanceTimeBy(30_000)
                runCurrent()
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
                fixture.externalCodeHandler = {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("not-json")
                }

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

    private fun customConnector(mode: CustomConnectorAuthMode) =
        CustomConnectorDefinition(
            id = customId,
            slug = "_crm",
            displayName = "CRM",
            iconDataUrl = null,
            authMode = mode,
            fields =
                if (mode == CustomConnectorAuthMode.Manual) {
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
        )

    private fun customValuesJson(): String =
        FixtureCustomConnector(
                id = customId,
                slug = "_crm",
                displayName = "CRM",
                authMode = "manual",
                fields = listOf(FixtureCustomField("api_token", "API Token")),
            )
            .toJson(mapOf("connectionId" to JsonPrimitive(customConnectionId)))
            .toString()

    private fun customAccountJson(): String =
        """{"id":"$customConnectionId","target":{"kind":"custom","customConnectorId":"$customId"},"authMethod":"oauth","displayName":"CRM","isDefault":true,"externalId":null,"externalUsername":null,"externalEmail":null,"oauthScopes":null,"connectionStatus":"connected","reconnectReason":null,"tokenExpiresAt":null,"createdAt":"2026-12-08T00:00:00Z","updatedAt":"2026-12-08T00:00:00Z","missingRequiredFields":[],"configuredFieldKeys":[]}"""
}
