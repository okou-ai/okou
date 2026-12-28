package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.httpError
import ai.okou.android.state.SettingsDestination
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import java.net.ConnectException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ModelAccountAccessTest {
    @get:Rule val temporary = TemporaryFolder()

    private val google =
        ModelAccountSubscription(
            id = "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
            type = ModelAccountType.ANTIGRAVITY,
            framework = ModelAccountFramework.CODEX,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = "2026-01-01T00:00:00Z",
            needsReconnect = true,
            lastRefreshErrorCode = null,
        )

    private var state = WorkspaceSettingsState(accounts = SettingsRead(listOf(google)))
    private val changes = mutableListOf<String?>()
    private val tokenSteps = ConcurrentLinkedQueue<suspend () -> Unit>()

    private fun withAccess(block: suspend TestScope.(MockWebServer, ModelAccountAccess) -> Unit) =
        runTest {
            withMockApiTransport(
                tokens = {
                    tokenSteps.poll()?.invoke()
                    "workspace-token"
                },
                version = "0.134.1",
            ) { server, transport ->
                CanonicalWorkspaceSettingsService(transport, server.url("/")).use { service ->
                    val access =
                        ModelAccountAccess(
                            this,
                            service.modelAccountService,
                            { state },
                            { true },
                            { testScheduler.currentTime },
                            {},
                            { changes.add(it) },
                        )
                    try {
                        block(server, access)
                    } finally {
                        access.dismiss()
                    }
                }
            }
        }

    private fun MockWebServer.expectPost(path: String, body: String) {
        val request = requireRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/model-providers/$path", request.path)
        assertEquals("Bearer workspace-token", request.getHeader("Authorization"))
        val expected = Json.parseToJsonElement(body)
        assertEquals(expected, Json.parseToJsonElement(request.body.readUtf8()))
    }

    private suspend fun ModelAccountAccess.awaitLink(phase: LinkPhase) =
        prompt.first { it is AccountPrompt.Link && it.phase == phase } as AccountPrompt.Link

    private fun chatGptSession(token: String = "first", expiresIn: Int = 60) =
        """{"sessionToken":"$token","type":"codex","scope":"personal","status":"pending","verificationCode":"ABCD-EFGH","interval":4,"expiresIn":$expiresIn,"browserUrl":"https://auth.example/device"}"""
            .toJsonResponse()

    @Test
    fun chatGptWaitsForThePollIntervalAndRequiresACompletionReceipt() =
        withAccess { server, access ->
            server.enqueue(chatGptSession())
            val jsonText = """{"status":"pending","errorMessage":null}"""
            server.enqueueJson(jsonText, """{"status":"complete","created":true}""")
            access.connect(ModelAccountProvider.ChatGPT, null)
            val session = checkNotNull(access.awaitLink(LinkPhase.Waiting).session)
            assertEquals("ABCD-EFGH", session.verificationCode)
            server.expectPost("codex/device-auth/sessions", """{"mode":"add","scope":"personal"}""")
            advanceTimeBy(3999)
            assertEquals(1, server.requestCount)
            access.prompt.first { it == null }
            assertTrue(testScheduler.currentTime >= 8000L)
            repeat(2) {
                val payload = """{"sessionToken":"first"}"""
                server.expectPost("codex/device-auth/sessions/complete", payload)
            }
            assertEquals(listOf<String?>(null), changes)
        }

    @Test
    fun supersededChatGptSessionStopsPollingAndClearsTheCode() = withAccess { server, access ->
        server.enqueue(chatGptSession())
        val jsonText =
            """{"status":"pending","errorMessage":"Codex device auth session was superseded"}"""
        server.enqueueJson(jsonText, """{"status":"cancelled"}""")
        access.connect(ModelAccountProvider.ChatGPT, null)
        access.awaitLink(LinkPhase.Waiting)
        server.requireRequest()
        assertNull(access.awaitLink(LinkPhase.Failed).session)
        assertTrue(changes.isEmpty())
        runCurrent()
        val token = """{"sessionToken":"first"}"""
        server.expectPost("codex/device-auth/sessions/complete", token)
        server.expectPost("codex/device-auth/sessions/cancel", token)
    }

    private fun googleSession(token: String = "g", expiresIn: Int = 60) =
        """{"sessionToken":"$token","type":"antigravity","status":"pending","expiresIn":$expiresIn,"browserUrl":"https://accounts.example/start"}"""
            .toJsonResponse()

    private fun retryCrossesExpiry(provider: ModelAccountProvider, retryAfter: Int? = null) =
        withAccess { server, access ->
            val polling = provider == ModelAccountProvider.ChatGPT
            val path =
                if (polling) "codex/device-auth/sessions" else "antigravity/device-auth/sessions"
            val token = if (polling) "first" else "g"
            val account = if (polling) null else google
            // At 4s the default 3s delay crosses 5s, but only Retry-After reaches 9s.
            val expiry = if (retryAfter == null) 5 else 9
            fun session(token: String, expiresIn: Int) =
                if (polling) chatGptSession(token, expiresIn) else googleSession(token, expiresIn)
            server.enqueue(session(token, expiry))
            access.connect(provider, account?.id)
            access.awaitLink(LinkPhase.Waiting)
            server.requireRequest()
            if (retryAfter != null) {
                server.enqueue(
                    errorResponse("RATE_LIMITED", "Wait", 429).setHeader("Retry-After", retryAfter),
                )
            } else {
                tokenSteps.add { throw ApiFailure.Network(ConnectException()) }
            }
            server.enqueueJson("""{"status":"cancelled"}""")
            advanceTimeBy(4_000)
            if (!polling) access.submit("original")

            val expired = access.prompt.first { it !is AccountPrompt.Link || it.session == null }
            assertEquals(expiry * 1_000L, testScheduler.currentTime)
            assertEquals(AccountPrompt.Link(provider, account, LinkPhase.Expired), expired)
            assertTrue(changes.isEmpty())
            runCurrent()
            if (retryAfter != null)
                server.requireRequest("POST", "/api/model-providers/$path/complete")
            server.expectPost("$path/cancel", """{"sessionToken":"$token"}""")

            server.enqueue(session("new", 60))
            access.restart()
            access.awaitLink(LinkPhase.Waiting)
            server.requireRequest("POST", "/api/model-providers/$path")
            server.enqueueJson("""{"status":"complete","created":true}""")
            advanceTimeBy(4_000)
            if (!polling) access.submit("fresh")
            access.prompt.first { it == null }
            val payload =
                if (polling) """{"sessionToken":"new"}"""
                else """{"sessionToken":"new","authorizationCode":"fresh"}"""
            server.expectPost("$path/complete", payload)
            assertEquals(listOf<String?>(null), changes)
        }

    @Test
    fun chatGptExpiresDuringConnectionBackoff() = retryCrossesExpiry(ModelAccountProvider.ChatGPT)

    @Test
    fun chatGptExpiresDuringRetryAfter() =
        retryCrossesExpiry(ModelAccountProvider.ChatGPT, retryAfter = 7)

    @Test
    fun submittedCodeExpiresDuringConnectionBackoff() =
        retryCrossesExpiry(ModelAccountProvider.GoogleAi)

    @Test
    fun submittedCodeExpiresDuringRetryAfter() =
        retryCrossesExpiry(ModelAccountProvider.GoogleAi, retryAfter = 7)

    @Test
    fun retryAtTheDeadlineDoesNotPollAgain() =
        retryCrossesExpiry(ModelAccountProvider.ChatGPT, retryAfter = 5)

    @Test
    fun tokenResolvedAfterExpiryCannotSubmitTheCode() = withAccess { server, access ->
        server.enqueue(googleSession(expiresIn = 5))
        server.enqueueJson("""{"status":"cancelled"}""")
        access.connect(ModelAccountProvider.GoogleAi, google.id)
        access.awaitLink(LinkPhase.Waiting)
        server.requireRequest()
        val token = CompletableDeferred<Unit>()
        tokenSteps.add { token.await() }
        access.submit("old")
        access.awaitLink(LinkPhase.Submitting)
        advanceTimeBy(5_000)
        token.complete(Unit)
        val expired = access.prompt.first { it !is AccountPrompt.Link || it.session == null }
        assertEquals(
            AccountPrompt.Link(ModelAccountProvider.GoogleAi, google, LinkPhase.Expired),
            expired,
        )
        runCurrent()
        server.expectPost("antigravity/device-auth/sessions/cancel", """{"sessionToken":"g"}""")
        assertTrue(changes.isEmpty())
    }

    @Test
    fun retrySentBeforeExpiryCanStillConfirmAfterExpiry() = withAccess { server, access ->
        server.enqueue(googleSession(expiresIn = 5))
        access.connect(ModelAccountProvider.GoogleAi, google.id)
        access.awaitLink(LinkPhase.Waiting)
        server.requireRequest()
        val retry = CompletableDeferred<Unit>()
        tokenSteps.add { throw ApiFailure.Network(ConnectException()) }
        tokenSteps.add { retry.complete(Unit) }
        access.submit("valid")
        retry.await()
        assertEquals(3_000L, testScheduler.currentTime)
        server.expectPost(
            "antigravity/device-auth/sessions/complete",
            """{"sessionToken":"g","authorizationCode":"valid"}""",
        )
        advanceTimeBy(3_000)
        server.enqueueJson("""{"status":"complete","created":false}""")
        access.prompt.first { it == null }
        assertEquals(listOf<String?>(null), changes)
    }

    @Test
    fun restrictedGoogleCanRepairItsOwnIdAndCorrectTheRedirectWithoutRestarting() =
        withAccess { server, access ->
            access.connect(ModelAccountProvider.GoogleAi, null)
            assertNull(access.prompt.value)
            server.enqueue(googleSession())
            server.enqueue(errorResponse("BAD_REQUEST", "Invalid redirect", 400))
            server.enqueueJson("""{"status":"complete","created":false}""")
            access.connect(ModelAccountProvider.GoogleAi, google.id)
            access.awaitLink(LinkPhase.Waiting)
            val jsonText = """{"mode":"reconnect","modelProviderId":"${google.id}"}"""
            server.expectPost("antigravity/device-auth/sessions", jsonText)
            access.submit("  wrong  ")
            access.awaitLink(LinkPhase.InvalidCode)
            assertTrue(changes.isEmpty())
            val redirect = "http://localhost:1234/callback?code=example&state=test"
            access.submit(redirect)
            access.prompt.first { it == null }
            for (code in listOf("wrong", redirect)) {
                val payload = """{"sessionToken":"g","authorizationCode":"$code"}"""
                server.expectPost("antigravity/device-auth/sessions/complete", payload)
            }
            assertEquals(listOf<String?>(null), changes)
        }

    @Test
    fun cancellingAndRestartingDiscardThePreviousAuthorization() = withAccess { server, access ->
        val session =
            """{"sessionToken":"old","type":"claude-code","scope":"personal","status":"pending","expiresIn":5,"browserUrl":"https://claude.example/authorize"}"""
        server.enqueueJson(session)
        server.enqueueJson("""{"status":"cancelled"}""")
        access.connect(ModelAccountProvider.Claude, null)
        access.awaitLink(LinkPhase.Waiting)
        val jsonText = """{"mode":"add","scope":"personal"}"""
        server.expectPost("claude-code/device-auth/sessions", jsonText)
        advanceTimeBy(5000)
        runCurrent()
        assertNull(access.awaitLink(LinkPhase.Expired).session)
        server.expectPost("claude-code/device-auth/sessions/cancel", """{"sessionToken":"old"}""")
        server.enqueueJson(session.replace("old", "new"))
        server.enqueueJson("""{"status":"cancelled"}""")
        access.restart()
        access.awaitLink(LinkPhase.Waiting)
        server.requireRequest()
        access.dismiss()
        access.submit("ignored")
        runCurrent()
        server.expectPost("claude-code/device-auth/sessions/cancel", """{"sessionToken":"new"}""")
        assertTrue(changes.isEmpty())
        assertNull(access.prompt.value)
    }

    @Test
    fun refreshRetiresOnlyTheRemovedReconnectTarget() = withAccess { server, access ->
        server.enqueue(googleSession())
        server.enqueueJson("""{"status":"cancelled"}""")
        access.connect(ModelAccountProvider.GoogleAi, google.id)
        val waiting = access.awaitLink(LinkPhase.Waiting)
        server.requireRequest()
        access.reconcileAccounts()
        assertEquals(waiting, access.prompt.value)

        state = state.copy(accounts = SettingsRead(emptyList()))
        access.reconcileAccounts()
        access.submit("stale")
        runCurrent()
        assertNull(access.prompt.value)
        server.expectPost("antigravity/device-auth/sessions/cancel", """{"sessionToken":"g"}""")
        assertTrue(changes.isEmpty())
    }

    @Test
    fun disconnectRequiresTheReviewedIdentityEvenBeforeReconciliation() =
        withAccess { server, access ->
            val original = google.copy(accountEmail = "first@example.com")
            val replacement = google.copy(accountEmail = "second@example.com")
            state = state.copy(accounts = SettingsRead(listOf(original)))
            access.requestDisconnect(original.id)
            state =
                state.copy(accounts = SettingsRead(listOf(original.copy(needsReconnect = false))))
            access.reconcileAccounts()
            assertEquals(AccountPrompt.Disconnect(original), access.prompt.value)

            state = state.copy(accounts = SettingsRead(listOf(replacement)))
            access.reconcileAccounts()
            assertNull(access.prompt.value)

            access.requestDisconnect(replacement.id)
            state = state.copy(accounts = SettingsRead(listOf(original)))
            access.disconnect()
            runCurrent()
            assertNull(access.prompt.value)
            assertEquals(0, server.requestCount)
            assertTrue(changes.isEmpty())
        }

    private suspend fun ModelAccountAccess.replaceDuringTokenLookup(submit: () -> Unit) {
        val resolving = CompletableDeferred<Unit>()
        val token = CompletableDeferred<Unit>()
        tokenSteps.add {
            resolving.complete(Unit)
            token.await()
        }
        submit()
        resolving.await()
        val replacement = google.copy(accountEmail = "replacement@example.com")
        state = state.copy(accounts = SettingsRead(listOf(replacement)))
        reconcileAccounts()
        token.complete(Unit)
        assertNull(prompt.value)
        assertTrue(changes.isEmpty())
    }

    @Test
    fun disconnectDuringTokenLookupRequiresFreshConfirmationForTheReplacement() =
        withAccess { server, access ->
            access.requestDisconnect(google.id)
            access.replaceDuringTokenLookup { access.disconnect() }
            assertEquals(0, server.requestCount)

            server.enqueue(MockResponse().setResponseCode(204))
            access.requestDisconnect(google.id)
            access.disconnect()
            access.prompt.first { it == null }
            server.requireRequest("DELETE", "/api/me/model-provider-accounts/${google.id}")
            assertEquals(1, server.requestCount)
            assertEquals(listOf(google.id), changes)
        }

    @Test
    fun reconnectDuringTokenLookupCancelsTheOldSessionWithoutSubmittingTheCode() =
        withAccess { server, access ->
            server.enqueue(googleSession())
            server.enqueueJson("""{"status":"cancelled"}""")
            access.connect(ModelAccountProvider.GoogleAi, google.id)
            access.awaitLink(LinkPhase.Waiting)
            server.requireRequest()
            access.replaceDuringTokenLookup { access.submit("old") }
            // Let the owner finish cancellation and launch session cleanup while we wait.
            withContext(Dispatchers.IO) {
                server.expectPost(
                    "antigravity/device-auth/sessions/cancel",
                    """{"sessionToken":"g"}""",
                )
            }
            assertEquals(2, server.requestCount)
        }

    private fun refreshDuringDisconnect(status: Int, expectedChanges: List<String?>) =
        withAccess { server, access ->
            access.requestDisconnect(google.id)
            access.disconnect()
            runCurrent()
            assertEquals("DELETE", server.requireRequest().method)
            state = state.copy(accounts = SettingsRead(emptyList()))
            access.reconcileAccounts()
            assertEquals(AccountPrompt.Disconnect(google, pending = true), access.prompt.value)
            assertTrue(changes.isEmpty())
            server.enqueue(MockResponse().setResponseCode(status))
            access.prompt.first { it == null }
            assertEquals(expectedChanges, changes)
        }

    @Test
    fun refreshDuringDisconnectStillPublishesTheReceipt() =
        refreshDuringDisconnect(204, listOf(google.id))

    @Test
    fun failedDisconnectAfterRemovalDoesNotOfferAStaleRetry() =
        refreshDuringDisconnect(404, emptyList())

    @Test
    fun disconnectDuringBackoffRemovesImmediatelyAndKeepsTheRemainingAttempts() =
        withThrottledAccounts { model, attempts ->
            disconnect(model.accountAccess)
            assertTrue(checkNotNull(model.uiState.value.accounts.value).isEmpty())
            advanceUntilIdle()
            assertEquals(listOf(0L, 9_000L, 18_000L), attempts)
            val settled = model.uiState.value.accounts
            assertTrue(checkNotNull(settled.value).isEmpty())
            assertNotNull(settled.refreshFailure)
        }

    @Test
    fun reconnectDuringBackoffKeepsTheRetryOnlyWhileAccountsAreVisible() =
        withThrottledAccounts { model, attempts ->
            reconnect(model.accountAccess)
            advanceTimeBy(9_000)
            assertEquals(listOf(0L, 9_000L), attempts)
            model.leaveSettings()
            advanceUntilIdle()
            assertEquals(listOf(0L, 9_000L), attempts)
        }

    private fun withThrottledAccounts(
        block: suspend TestCoroutineScheduler.(WorkspaceSettingsModel, List<Long>) -> Unit,
    ) {
        val attempts = mutableListOf<Long>()
        withRefreshingAccounts(
            read = {
                attempts += currentTime
                throw httpError(429, retryAfter = 9)
            },
        ) { model ->
            advanceTimeBy(1_000)
            block(model, attempts)
        }
    }

    @Test
    fun disconnectReplacesAnEarlierReadAndItsLateResultCannotRestoreTheAccount() =
        assertReplacedRead(google.copy(id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")) {
            disconnect(it)
        }

    @Test
    fun reconnectReplacesAnEarlierReadAndItsLateResultCannotUndoAuthorization() =
        assertReplacedRead(google.copy(needsReconnect = false)) { reconnect(it) }

    private fun assertReplacedRead(
        fresh: ModelAccountSubscription,
        change: suspend TestCoroutineScheduler.(ModelAccountAccess) -> Unit,
    ) {
        val old = SuspendGate()
        withRefreshingAccounts(
            read = {
                if (!old.started.isCompleted) {
                    withContext(NonCancellable) { old.hold() }
                    ModelAccountSubscriptions(listOf(google))
                } else ModelAccountSubscriptions(listOf(fresh))
            },
        ) { model ->
            completeOnExit(old.release) {
                old.started.await()
                change(model.accountAccess)
                model.uiState.first { it.accounts.value == listOf(fresh) }
            }
            assertEquals(listOf(fresh), model.uiState.value.accounts.value)
        }
    }

    private suspend fun TestCoroutineScheduler.disconnect(access: ModelAccountAccess) {
        withContext(Dispatchers.Main + this) {
            access.requestDisconnect(google.id)
            access.disconnect()
            access.prompt.first { it == null }
        }
    }

    private suspend fun TestCoroutineScheduler.reconnect(access: ModelAccountAccess) {
        withContext(Dispatchers.Main + this) {
            access.connect(ModelAccountProvider.GoogleAi, google.id)
            access.awaitLink(LinkPhase.Waiting)
            access.submit("code")
            access.prompt.first { it == null }
        }
    }

    private fun accountReply(request: RecordedRequest) =
        when (request.path) {
            "/api/me/model-provider-accounts/${google.id}" -> MockResponse().setResponseCode(204)
            "/api/model-providers/antigravity/device-auth/sessions" -> googleSession()
            "/api/model-providers/antigravity/device-auth/sessions/complete" ->
                """{"status":"complete","created":false}""".toJsonResponse()
            else -> null
        }

    private fun withRefreshingAccounts(
        read: suspend TestCoroutineScheduler.() -> ModelAccountSubscriptions,
        block: suspend TestCoroutineScheduler.(WorkspaceSettingsModel) -> Unit,
    ) =
        runSettingsApiTest(::accountReply) { api ->
            // Drive retries manually so waiting for the HTTP receipt cannot advance the list clock.
            val clock = TestCoroutineScheduler()
            val service =
                object : WorkspaceSettingsService by api.service {
                    private var initial = true

                    override suspend fun recoverySubscriptions(): ModelAccountSubscriptions {
                        if (!initial) return clock.read()
                        initial = false
                        return ModelAccountSubscriptions(listOf(google))
                    }
                }
            val prefs =
                PreferenceDataStoreFactory.create(scope = backgroundScope) {
                    temporary.root.resolve("defaults.preferences_pb")
                }
            Dispatchers.setMain(UnconfinedTestDispatcher(clock))
            try {
                val model =
                    WorkspaceSettingsModel(
                        service,
                        api.identity,
                        DefaultModelStore(prefs, backgroundScope),
                        initialWorkspaceAdmin = false,
                        readWorkspaceAdmin = { false },
                        authorized = { true },
                        onSessionFailure = { throw it },
                        monotonicMillis = { clock.currentTime },
                    )
                try {
                    model.visible(SettingsDestination.ModelAccounts)
                    model.visible(null)
                    model.visible(SettingsDestination.ModelAccounts)
                    clock.block(model)
                } finally {
                    cancelAndJoinFixtureJobs(listOf(model.viewModelScope.coroutineContext.job))
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @Test
    fun disconnectWaitsForConfirmationAndOnlyRemovesAfterSuccess() = withAccess { server, access ->
        access.requestDisconnect(google.id)
        access.dismiss()
        assertEquals(0, server.requestCount)
        server.enqueue(
            """{"error":{"message":"Try again","code":"CONFLICT"}}""".toJsonResponse(409),
        )
        server.enqueue(MockResponse().setResponseCode(204))
        access.requestDisconnect(google.id)
        access.disconnect()
        access.disconnect()
        access.prompt.first { it is AccountPrompt.Disconnect && it.failed }
        assertTrue(changes.isEmpty())
        access.disconnect()
        access.prompt.first { it == null }
        assertEquals(listOf(google.id), changes)
        repeat(2) {
            server.requireRequest("DELETE", "/api/me/model-provider-accounts/${google.id}")
        }
    }
}
