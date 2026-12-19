package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_DEVICE_ACCOUNT
import ai.okou.android.CONNECTOR_DEVICE_EXAMPLE
import ai.okou.android.CONNECTOR_EXAMPLE_EXTERNAL_CODE
import ai.okou.android.CONNECTOR_EXTERNAL_EXAMPLE
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.CONNECTOR_MANUAL_EXAMPLE
import ai.okou.android.ConnectorApiFixture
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
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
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

    private class PollResponseDispatcher : CoroutineDispatcher() {
        private val armed = AtomicBoolean(false)
        val responseFinished = Channel<Unit>(Channel.UNLIMITED)

        fun armForNextResponse() {
            armed.set(true)
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val track = armed.compareAndSet(true, false)
            Dispatchers.IO.dispatch(context) {
                try {
                    block.run()
                } finally {
                    if (track) responseFinished.trySend(Unit)
                }
            }
        }
    }

    private suspend fun TestScope.withVirtualModel(
        slug: String,
        includeGrantExamples: Boolean = false,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        loadBrowse: Boolean = true,
        wallClock: Clock = Clock.System,
        authorized: () -> Boolean = { true },
        configure: (ConnectorApiFixture) -> Unit = {},
        block: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            ConnectorApiFixture(
                    includeGrantExamples = includeGrantExamples,
                    dispatcher = dispatcher,
                )
                .use { fixture ->
                    configure(fixture)
                    val model =
                        ViewModelProvider.create(
                                store,
                                viewModelFactory {
                                    initializer {
                                        ConnectorModel(
                                            fixture.service,
                                            authorized = authorized,
                                            clock = testTimeSource,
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
                        model.setOpen(true, loadBrowse = loadBrowse)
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
                model.startAuthorization(null, "oauth", emptyMap())
                model.uiState.first {
                    it.action?.busy == false &&
                        it.action.authorization is ConnectorAuthorization.Browser
                }
                model.openBrowser { true }
                model.checkAuthorization()
                model.uiState.first {
                    attempts.get() == 1 &&
                        it.action?.busy == false &&
                        it.action.problem == ConnectorProblem.VerificationPending
                }
                runCurrent()

                // Retry-After: 10s must govern the first retry without advancing the backoff index.
                advanceTimeBy(9_999)
                runCurrent()
                assertEquals(1, attempts.get())
                advanceTimeBy(1)
                runCurrent()
                model.uiState.first { attempts.get() == 2 && it.action?.busy == false }
                runCurrent()

                // Subsequent retries without Retry-After follow continuousRetryDelays (3s, 3s, 6s).
                for ((expectedAttempt, waitMillis) in listOf(3 to 3_000L, 4 to 3_000L)) {
                    advanceTimeBy(waitMillis - 1)
                    runCurrent()
                    assertEquals(expectedAttempt - 1, attempts.get())
                    advanceTimeBy(1)
                    runCurrent()
                    model.uiState.first {
                        attempts.get() == expectedAttempt && it.action?.busy == false
                    }
                    runCurrent()
                }

                advanceTimeBy(5_999)
                runCurrent()
                assertEquals(4, attempts.get())
                advanceTimeBy(1)
                runCurrent()
                val authorized =
                    model.uiState.first { it.action?.result == ConnectorResult.Authorized }
                assertEquals(CONNECTOR_GMAIL_ACCOUNT, authorized.action?.target?.connectionId)
                assertEquals(5, attempts.get())
            }
        }

    @Test
    fun devicePollHonorsRetryAfterOn429And503WithoutOverwritingSteadyInterval() =
        runTest(timeout = 15.seconds) {
            val io = PollResponseDispatcher()
            val pollTimes = Channel<Long>(Channel.UNLIMITED)
            try {
                withVirtualModel(
                    CONNECTOR_DEVICE_EXAMPLE,
                    includeGrantExamples = true,
                    dispatcher = io,
                    loadBrowse = false,
                    configure = {
                        it.devicePollInterval = 2
                        it.deviceExpiresIn = 60
                        it.devicePollStatus = "complete"
                    },
                ) { fixture, model ->
                    // Let initial overview + inspection reads settle so only device polls use io.
                    model.uiState.first {
                        it.connected.data != null &&
                            it.connected.startedAt == null &&
                            it.accountsFor("slack").singleOrNull()?.status ==
                                ConnectorAccountStatus.Reauthorize
                    }
                    runCurrent()
                    fixture.devicePollHandler = { attempt ->
                        if (attempt <= 3) io.armForNextResponse()
                        pollTimes.trySend(testScheduler.currentTime)
                        when (attempt) {
                            1 -> MockResponse().setResponseCode(429).setHeader("Retry-After", 9)
                            2 -> jsonResponse("""{"status":"pending","interval":2}""")
                            3 -> MockResponse().setResponseCode(503).setHeader("Retry-After", 7)
                            else -> null
                        }
                    }
                    model.startAuthorization(null, "device-auth", emptyMap())
                    model.uiState.first {
                        it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.Device
                    }
                    model.openBrowser { true }
                    runCurrent()

                    suspend fun expectPollAfter(waitMillis: Long, expectedTime: Long) {
                        advanceTimeBy(waitMillis - 1)
                        runCurrent()
                        assertNull(pollTimes.tryReceive().getOrNull())
                        advanceTimeBy(1)
                        runCurrent()
                        assertEquals(expectedTime, pollTimes.receive())
                        io.responseFinished.receive()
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
                io.responseFinished.close()
            }
        }

    @Test
    fun builtInReceiptReadbackIncompatibleResponseClearsReconcilingWithoutLooping() =
        runTest(timeout = 15.seconds) {
            withVirtualModel("gmail") { fixture, model ->
                model.startAuthorization(null, "oauth", emptyMap())
                model.uiState.first {
                    it.action?.busy == false &&
                        it.action.authorization is ConnectorAuthorization.Browser
                }
                model.openBrowser { true }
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
                val settled =
                    model.uiState.first {
                        accountReads.get() == 1 &&
                            it.action?.busy == false &&
                            it.action.problem != null
                    }
                assertNull(settled.action?.authorization)
                assertEquals(ConnectorProblem.AuthorizationUnconfirmed, settled.action?.problem)

                advanceTimeBy(60_000)
                runCurrent()
                assertEquals(1, accountReads.get())
            }
        }

    @Test
    fun customAuthorizationUsesContinuousRetryDelaysAndHonorsRetryAfter() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                val completionAttempts = AtomicInteger()
                MockWebServer().use { server ->
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse {
                                val path = checkNotNull(request.requestUrl).encodedPath
                                return when {
                                    path == "/api/custom-connectors/$customId/oauth2/start" ->
                                        jsonResponse(
                                            """{"result":"authorization","authorizationUrl":"https://provider.example/auth","oauthAttemptId":"attempt-1"}""",
                                        )
                                    path == "/api/connector-accounts/oauth-completions/attempt-1" ->
                                        when (completionAttempts.incrementAndGet()) {
                                            1 ->
                                                MockResponse()
                                                    .setResponseCode(429)
                                                    .setHeader("Retry-After", 10)
                                            2,
                                            3,
                                            4 -> MockResponse().setResponseCode(503)
                                            else ->
                                                jsonResponse(
                                                    """{"connectionId":"$customConnectionId"}""",
                                                )
                                        }
                                    path == "/api/connector-accounts/$customConnectionId" ->
                                        jsonResponse(customAccountJson())
                                    else -> MockResponse().setResponseCode(404)
                                }
                            }
                        }
                    server.start()
                    ApiTransport(
                            server.url("/"),
                            { "fixture-token" },
                            version = "1.0.0",
                            allowLoopbackCleartext = true,
                        )
                        .use { transport ->
                            val auth =
                                CustomConnectorAuthorization(
                                    ConnectorService(transport) {},
                                    backgroundScope,
                                    onSessionFailure = { throw AssertionError(it) },
                                    clock = testTimeSource,
                                )
                            auth.open(customConnector(CustomConnectorAuthMode.OAuth), null, null)
                            auth.startOAuth()
                            auth.state.first {
                                it?.busy == false &&
                                    it.step is CustomConnectorAuthorizationStep.Browser
                            }
                            auth.openBrowser { true }
                            auth.checkAuthorization()
                            auth.state.first {
                                completionAttempts.get() == 1 &&
                                    it?.busy == false &&
                                    it.problem == ConnectorProblem.VerificationPending
                            }
                            runCurrent()

                            advanceTimeBy(9_999)
                            runCurrent()
                            assertEquals(1, completionAttempts.get())
                            advanceTimeBy(1)
                            runCurrent()
                            auth.state.first {
                                completionAttempts.get() == 2 && it?.busy == false
                            }
                            runCurrent()

                            for ((expected, waitMillis) in listOf(3 to 3_000L, 4 to 3_000L)) {
                                advanceTimeBy(waitMillis - 1)
                                runCurrent()
                                assertEquals(expected - 1, completionAttempts.get())
                                advanceTimeBy(1)
                                runCurrent()
                                auth.state.first {
                                    completionAttempts.get() == expected && it?.busy == false
                                }
                                runCurrent()
                            }

                            advanceTimeBy(5_999)
                            runCurrent()
                            assertEquals(4, completionAttempts.get())
                            advanceTimeBy(1)
                            runCurrent()
                            val confirmed = auth.state.first { it?.authorizedConnectionId != null }
                            assertEquals(customConnectionId, confirmed?.authorizedConnectionId)
                            assertEquals(5, completionAttempts.get())
                        }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @Test
    fun customAuthorizationFencesUnauthorizedAndWorkspaceSessionFailures() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                val readbackStatus = AtomicInteger(401)
                val readbackCount = AtomicInteger()
                val fencedCompletionCount = AtomicInteger()
                MockWebServer().use { server ->
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse {
                                val path = checkNotNull(request.requestUrl).encodedPath
                                return when (path) {
                                    "/api/custom-connectors/$customId/oauth2/start" ->
                                        jsonResponse(
                                            """{"result":"authorization","authorizationUrl":"https://provider.example/auth","oauthAttemptId":"attempt-fenced"}""",
                                        )
                                    "/api/connector-accounts/oauth-completions/attempt-fenced" -> {
                                        fencedCompletionCount.incrementAndGet()
                                        MockResponse().setResponseCode(404)
                                    }
                                    "/api/custom-connectors/$customId/values" ->
                                        jsonResponse(
                                            """{"id":"$customId","slug":"_crm","displayName":"CRM","kind":"http","prefixTemplates":[],"iconDataUrl":null,"authMode":"manual","oauthConfig":null,"fields":[{"key":"api_token","label":"API Token","kind":"secret","required":true}],"headerInjections":[],"connectionId":"$customConnectionId"}""",
                                        )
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
                            }
                        }
                    server.start()
                    val manual = customConnector(CustomConnectorAuthMode.Manual)
                    val values = mapOf("api_token" to "secret-value")

                    // 1. Unauthorized session prevents opening and clears on 401 session failure.
                    ApiTransport(
                            server.url("/"),
                            { "fixture-token" },
                            version = "1.0.0",
                            allowLoopbackCleartext = true,
                        )
                        .use { transport ->
                            var authorized = false
                            val sessionFailures = mutableListOf<ApiFailure>()
                            val auth =
                                CustomConnectorAuthorization(
                                    ConnectorService(transport) {},
                                    backgroundScope,
                                    onSessionFailure = {
                                        sessionFailures += it
                                        authorized = false
                                    },
                                    clock = testTimeSource,
                                    authorized = { authorized },
                                )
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
                    ApiTransport(
                            server.url("/"),
                            { "fixture-token" },
                            version = "1.0.0",
                            allowLoopbackCleartext = true,
                        )
                        .use { transport ->
                            val sessionFailures = mutableListOf<ApiFailure>()
                            val auth =
                                CustomConnectorAuthorization(
                                    ConnectorService(transport) {},
                                    backgroundScope,
                                    onSessionFailure = { sessionFailures += it },
                                    clock = testTimeSource,
                                    authorized = { true },
                                )
                            auth.open(manual, null, null)
                            auth.submitValues(values)
                            val settled =
                                auth.state.first {
                                    it != null && !it.busy && it.problem != null
                                }
                            assertTrue(sessionFailures.single() is ApiFailure.UpdateRequired)
                            assertNull(settled?.step)
                            assertFalse(settled?.reconciling == true)
                            assertEquals(ConnectorProblem.Failed, settled?.problem)

                            advanceTimeBy(60_000)
                            runCurrent()
                            assertEquals(1, readbackCount.get())
                        }

                    // 3. Native OAuth return clears state and skips completion when unauthorized.
                    ApiTransport(
                            server.url("/"),
                            { "fixture-token" },
                            version = "1.0.0",
                            allowLoopbackCleartext = true,
                        )
                        .use { transport ->
                            var authorized = true
                            val auth =
                                CustomConnectorAuthorization(
                                    ConnectorService(transport) {},
                                    backgroundScope,
                                    onSessionFailure = { throw AssertionError(it) },
                                    clock = testTimeSource,
                                    authorized = { authorized },
                                )
                            auth.open(customConnector(CustomConnectorAuthMode.OAuth), null, null)
                            auth.startOAuth()
                            auth.state.first {
                                it?.busy == false &&
                                    it.step is CustomConnectorAuthorizationStep.Browser
                            }
                            auth.openBrowser { true }

                            authorized = false
                            assertFalse(auth.onNativeAuthorizationReturn("attempt-fenced"))
                            assertNull(auth.state.value)
                            runCurrent()
                            assertEquals(0, fencedCompletionCount.get())
                        }
                }
            } finally {
                Dispatchers.resetMain()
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
                model.startAuthorization(null, "oauth", emptyMap())
                val pending =
                    model.uiState.first {
                        it.action?.busy == false &&
                            it.action.authorization is ConnectorAuthorization.Browser
                    }
                val browser = pending.action?.authorization as ConnectorAuthorization.Browser
                model.openBrowser { true }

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

            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val valuesStarted = CountDownLatch(1)
            val valuesGate = CountDownLatch(1)
            val customReadbackCount = AtomicInteger()
            try {
                MockWebServer().use { server ->
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse {
                                val path = checkNotNull(request.requestUrl).encodedPath
                                return when (path) {
                                    "/api/custom-connectors/$customId/values" -> {
                                        valuesStarted.countDown()
                                        valuesGate.await()
                                        jsonResponse(
                                            """{"id":"$customId","slug":"_crm","displayName":"CRM","kind":"http","prefixTemplates":[],"iconDataUrl":null,"authMode":"manual","oauthConfig":null,"fields":[{"key":"api_token","label":"API Token","kind":"secret","required":true}],"headerInjections":[],"connectionId":"$customConnectionId"}""",
                                        )
                                    }
                                    "/api/connector-accounts/$customConnectionId" -> {
                                        customReadbackCount.incrementAndGet()
                                        jsonResponse(customAccountJson())
                                    }
                                    else -> MockResponse().setResponseCode(404)
                                }
                            }
                        }
                    server.start()
                    ApiTransport(
                            server.url("/"),
                            { "fixture-token" },
                            version = "1.0.0",
                            allowLoopbackCleartext = true,
                        )
                        .use { transport ->
                            var customAuthorized = true
                            val auth =
                                CustomConnectorAuthorization(
                                    ConnectorService(transport) {},
                                    backgroundScope,
                                    onSessionFailure = { throw AssertionError(it) },
                                    clock = testTimeSource,
                                    authorized = { customAuthorized },
                                )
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
                        }
                }
            } finally {
                valuesGate.countDown()
                Dispatchers.resetMain()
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
                model.startAuthorization(null, "device-auth", emptyMap())
                model.uiState.first {
                    it.action?.busy == false &&
                        it.action.authorization is ConnectorAuthorization.Device
                }
                model.openBrowser { true }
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

    private fun customAccountJson(): String =
        """{"id":"$customConnectionId","target":{"kind":"custom","customConnectorId":"$customId"},"authMethod":"oauth","displayName":"CRM","isDefault":true,"externalId":null,"externalUsername":null,"externalEmail":null,"oauthScopes":null,"connectionStatus":"connected","reconnectReason":null,"tokenExpiresAt":null,"createdAt":"2026-12-08T00:00:00Z","updatedAt":"2026-12-08T00:00:00Z","missingRequiredFields":[],"configuredFieldKeys":[]}"""
}
