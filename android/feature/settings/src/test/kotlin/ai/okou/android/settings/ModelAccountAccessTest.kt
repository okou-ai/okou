@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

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

private fun googleSession(token: String = "g", expiresIn: Int = 60) =
    """{"sessionToken":"$token","type":"antigravity","status":"pending","expiresIn":$expiresIn,"browserUrl":"https://accounts.example/start"}"""
        .toJsonResponse()

private fun grokSession() =
    """{"sessionToken":"grok-session","expiresIn":60,"interval":2,"verificationCode":"TEST-CODE","browserUrl":"https://accounts.example/grok"}"""
        .toJsonResponse()

internal suspend fun ModelAccountAccess.awaitLink(phase: LinkPhase) =
    prompt.first { it is AccountPrompt.Link && it.phase == phase } as AccountPrompt.Link

private fun ModelAccountAccess.reviewDisconnect(id: String = google.id): AccountPrompt.Disconnect {
    requestDisconnect(id)
    return prompt.value as AccountPrompt.Disconnect
}

class ModelAccountAccessTest {
    private val other = google.copy(id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
    private val eligible =
        other.copy(
            type = ModelAccountType.CODEX_OAUTH_TOKEN,
            needsReconnect = false,
            subscriptionResetSupported = true,
            subscriptionResetCredits = 1,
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

    @Test
    fun grokApprovesAfterTheServerExtendsThePollInterval() = withAccess { server, access ->
        access.connect(ModelAccountProvider.Grok, null)
        assertNull(access.prompt.value)
        state =
            state.copy(
                conversationOptions = SettingsRead(ConversationSwitches(grokSubscription = true)),
            )
        server.enqueue(grokSession())
        server.enqueueJson("""{"status":"pending","interval":7}""", """{"status":"complete"}""")
        access.connect(ModelAccountProvider.Grok, null)
        val session = checkNotNull(access.awaitLink(LinkPhase.Waiting).session)
        assertEquals("https://accounts.example/grok", session.browserUrl.toString())
        assertEquals("TEST-CODE", session.verificationCode)
        access.prompt.first { it == null }
        assertEquals(9_000L, testScheduler.currentTime)
        server.expectPost("grok/device-auth/sessions", """{"scope":"personal","mode":"add"}""")
        repeat(2) {
            server.expectPost(
                "grok/device-auth/sessions/complete",
                """{"sessionToken":"grok-session"}""",
            )
        }
        assertEquals(listOf<String?>(null), changes)
    }

    @Test
    fun grokReconnectAndCancelTargetTheLinkedAccountWithAddDisabled() =
        withAccess { server, access ->
            val account =
                google.copy(type = ModelAccountType.GROK, framework = ModelAccountFramework.GROK)
            access.refreshAccounts(google.copy(id = "other"), account)
            server.enqueue(grokSession())
            server.enqueueJson("""{"status":"cancelled"}""")
            access.connect(ModelAccountProvider.Grok, account.id)
            val starting = access.prompt.value as AccountPrompt.Link
            access.awaitLink(LinkPhase.Waiting)
            access.dismissLink(starting)
            runCurrent()
            server.expectPost(
                "grok/device-auth/sessions",
                """{"scope":"personal","mode":"reconnect","modelProviderId":"${account.id}"}""",
            )
            server.expectPost(
                "grok/device-auth/sessions/cancel",
                """{"sessionToken":"grok-session"}""",
            )
            advanceUntilIdle()
            assertEquals(2, server.requestCount)
            assertNull(access.prompt.value)
            assertTrue(changes.isEmpty())
        }

    @Test
    fun grokExpiredAndDeniedApprovalsRetireTheCodeWithoutConnecting() =
        withAccess { server, access ->
            state =
                state.copy(
                    conversationOptions =
                        SettingsRead(ConversationSwitches(grokSubscription = true)),
                )
            for ((code, phase) in
                listOf(
                    "GROK_SIGN_IN_EXPIRED" to LinkPhase.Expired,
                    "GROK_SIGN_IN_DENIED" to LinkPhase.Failed,
                )) {
                server.enqueue(grokSession())
                server.enqueue(
                    """{"error":{"code":"$code","message":"Sign-in ended"}}""".toJsonResponse(400),
                )
                server.enqueueJson("""{"status":"cancelled"}""")
                access.connect(ModelAccountProvider.Grok, null)
                assertNull(access.awaitLink(phase).session)
                runCurrent()
                server.requireRequest("POST", "/api/model-providers/grok/device-auth/sessions")
                server.requireRequest(
                    "POST",
                    "/api/model-providers/grok/device-auth/sessions/complete",
                )
                server.expectPost(
                    "grok/device-auth/sessions/cancel",
                    """{"sessionToken":"grok-session"}""",
                )
                access.dismiss()
            }
            assertTrue(changes.isEmpty())
        }

    @Test
    fun codexRegionRestrictionExplainsWhySignInStopped() = withAccess { server, access ->
        server.enqueue(
            """{"error":{"code":"CODEX_UNSUPPORTED_REGION","message":"Region unsupported"}}"""
                .toJsonResponse(400),
        )
        access.connect(ModelAccountProvider.ChatGPT, null)
        val result =
            access.prompt.first { it is AccountPrompt.Link && it.phase != LinkPhase.Starting }
                as AccountPrompt.Link
        assertEquals(LinkPhase.UnsupportedRegion, result.phase)
        assertEquals(ModelAccountProvider.ChatGPT, result.provider)
        assertNull(result.account)
        assertNull(result.session)
    }

    @Test
    fun retiredSignInCannotSubmitToOrCancelAnotherAccount() = withAccess { server, access ->
        access.refreshAccounts(google, other)
        server.enqueue(googleSession("first"))
        server.enqueueJson("""{"status":"cancelled"}""")
        access.connect(ModelAccountProvider.GoogleAi, google.id)
        val old = access.awaitLink(LinkPhase.Waiting)
        access.dismissLink(old)
        runCurrent()
        server.requireRequest("POST", "/api/model-providers/antigravity/device-auth/sessions")
        server.expectPost("antigravity/device-auth/sessions/cancel", """{"sessionToken":"first"}""")

        val disconnect = access.reviewDisconnect(other.id)
        access.dismissLink(old)
        assertSame(disconnect, access.prompt.value)
        access.dismissDisconnect(disconnect)

        server.enqueue(googleSession("second"))
        access.connect(ModelAccountProvider.GoogleAi, other.id)
        val current = access.awaitLink(LinkPhase.Waiting)
        access.submit(old, "obsolete")
        access.dismissLink(old)
        runCurrent()
        assertSame(current, access.prompt.value)
        server.expectPost(
            "antigravity/device-auth/sessions",
            """{"mode":"reconnect","modelProviderId":"${other.id}"}""",
        )

        server.enqueueJson("""{"status":"complete","created":false}""")
        access.submit(current, " valid ")
        access.prompt.first { it == null }
        server.expectPost(
            "antigravity/device-auth/sessions/complete",
            """{"sessionToken":"second","authorizationCode":"valid"}""",
        )
        assertEquals(4, server.requestCount)
        assertEquals(listOf<String?>(null), changes)
    }

    @Test
    fun closingAnOldSheetLeavesTheResetConfirmationIntact() = withAccess { server, access ->
        access.refreshAccounts(google, eligible)
        access.connect(ModelAccountProvider.GoogleAi, google.id)
        val old = access.prompt.value as AccountPrompt.Link
        access.dismissLink(old)
        access.requestReset(eligible.id)
        val reset = access.prompt.value as AccountPrompt.Reset
        access.dismissLink(old)
        assertTrue(access.dismissReset(reset))
        runCurrent()
        assertEquals(0, server.requestCount)
    }

    @Test
    fun retryRequiresTheCurrentAttemptEvenWhenBothStartsFailForTheSameAccount() =
        withAccess { server, access ->
            repeat(2) { server.enqueue(errorResponse("INVALID_REQUEST", "Rejected", 400)) }
            access.connect(ModelAccountProvider.GoogleAi, google.id)
            val old = access.awaitLink(LinkPhase.Failed)
            access.restart(old)
            val current = access.awaitLink(LinkPhase.Failed)
            assertNotEquals(old, current)
            access.restart(old)
            access.dismissLink(old)
            assertSame(current, access.prompt.value)

            server.enqueue(googleSession())
            access.restart(current)
            val waiting = access.awaitLink(LinkPhase.Waiting)
            access.restart(waiting)
            access.submit(waiting, "  ")
            runCurrent()
            assertSame(waiting, access.prompt.value)
            assertEquals(3, server.requestCount)

            server.enqueue(errorResponse("INVALID_CODE", "Rejected", 400))
            access.submit(waiting, "rejected")
            val invalid = access.awaitLink(LinkPhase.InvalidCode)
            assertSame(waiting.session, invalid.session)
            access.restart(invalid)
            assertSame(invalid, access.prompt.value)

            server.enqueueJson("""{"status":"complete","created":false}""")
            access.submit(invalid, "corrected")
            access.prompt.first { it == null }
            assertEquals(5, server.requestCount)
            assertEquals(listOf<String?>(null), changes)
        }

    @Test
    fun tokenResolvedAfterExpiryCannotSubmitTheCode() = withAccess { server, access ->
        server.enqueue(googleSession(expiresIn = 5))
        server.enqueueJson("""{"status":"cancelled"}""")
        access.connect(ModelAccountProvider.GoogleAi, google.id)
        val link = access.awaitLink(LinkPhase.Waiting)
        server.requireRequest()
        val token = CompletableDeferred<Unit>()
        tokenSteps.add { token.await() }
        access.submit(link, "old")
        access.awaitLink(LinkPhase.Submitting)
        advanceTimeBy(5_000)
        token.complete(Unit)
        val expired = access.prompt.first { it !is AccountPrompt.Link || it.session == null }
        assertEquals(link.copy(phase = LinkPhase.Expired, session = null), expired)
        runCurrent()
        server.expectPost("antigravity/device-auth/sessions/cancel", """{"sessionToken":"g"}""")
        assertTrue(changes.isEmpty())
    }

    @Test
    fun retrySentBeforeExpiryCanStillConfirmAfterExpiry() = withAccess { server, access ->
        server.enqueue(googleSession(expiresIn = 5))
        access.connect(ModelAccountProvider.GoogleAi, google.id)
        val link = access.awaitLink(LinkPhase.Waiting)
        server.requireRequest()
        val retry = CompletableDeferred<Unit>()
        tokenSteps.add { throw ApiFailure.Network(ConnectException()) }
        tokenSteps.add { retry.complete(Unit) }
        access.submit(link, "valid")
        retry.await()
        val submitting = access.awaitLink(LinkPhase.Submitting)
        access.dismissLink(link)
        access.dismissLink(submitting)
        access.restart(submitting)
        assertSame(submitting, access.prompt.value)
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

    private fun ModelAccountAccess.refreshAccounts(vararg accounts: ModelAccountSubscription) {
        state = state.copy(accounts = SettingsRead(accounts.toList()))
        reconcileAccounts()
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
        refreshAccounts(google.copy(accountEmail = "replacement@example.com"))
        token.complete(Unit)
        assertNull(prompt.value)
        assertTrue(changes.isEmpty())
    }

    @Test
    fun removedAccountCannotDisconnectAnotherAccount() =
        assertFreshDisconnectRequired(other) { refreshAccounts(other) }

    @Test
    fun changedIdentityRequiresFreshDisconnectEvenWithTheSameId() {
        val replacement = google.copy(accountEmail = "replacement@example.com")
        assertFreshDisconnectRequired(replacement) { refreshAccounts(replacement) }
    }

    @Test
    fun restoredAccountRequiresFreshDisconnectEvenBeforeTheNextFrame() =
        assertFreshDisconnectRequired(google) {
            refreshAccounts()
            refreshAccounts(google)
        }

    private fun assertFreshDisconnectRequired(
        target: ModelAccountSubscription,
        refresh: ModelAccountAccess.() -> Unit,
    ) = withAccess { server, access ->
        access.refreshAccounts(google, other)
        val old = access.reviewDisconnect()
        var displayed: AccountPrompt? = null
        backgroundScope.launch { access.prompt.collect { displayed = it } }
        runCurrent()
        assertSame(old, displayed)

        access.refresh()
        assertNull(access.prompt.value)
        access.disconnect(old)
        access.dismissDisconnect(old)
        val fresh = access.reviewDisconnect(target.id)
        // The collector skips the closed state between reviews.
        runCurrent()
        assertSame(fresh, displayed)
        access.disconnect(old)
        access.dismissDisconnect(old)
        runCurrent()
        assertSame(fresh, access.prompt.value)
        assertEquals(0, server.requestCount)

        server.enqueue(MockResponse().setResponseCode(204))
        access.disconnect(fresh)
        access.prompt.first { it == null }
        server.requireRequest("DELETE", "/api/me/model-provider-accounts/${target.id}")
        assertEquals(1, server.requestCount)
        assertEquals(listOf(target.id), changes)
    }

    @Test
    fun disconnectRechecksTheDisplayedIdentityAtConfirmation() = withAccess { server, access ->
        val reviewed = access.reviewDisconnect()
        val changed = google.copy(accountEmail = "changed@example.com")
        state = state.copy(accounts = SettingsRead(listOf(changed)))
        access.disconnect(reviewed)
        assertNull(access.prompt.value)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun retiredDisconnectCannotDismissResetOrCancelSignIn() = withAccess { server, access ->
        val old = access.reviewDisconnect()
        access.dismissDisconnect(old)
        access.refreshAccounts(google, eligible)
        access.requestReset(eligible.id)
        val reset = access.prompt.value as AccountPrompt.Reset
        access.disconnect(old)
        access.dismissDisconnect(old)
        assertTrue(access.dismissReset(reset))

        server.enqueue(googleSession())
        server.enqueueJson("""{"status":"complete","created":false}""")
        access.connect(ModelAccountProvider.GoogleAi, google.id)
        val link = access.awaitLink(LinkPhase.Waiting)
        access.disconnect(old)
        access.dismissDisconnect(old)
        assertSame(link, access.prompt.value)
        access.submit(link, "valid")
        access.prompt.first { it == null }
        assertEquals(listOf<String?>(null), changes)
    }

    @Test
    fun disconnectDuringTokenLookupRequiresFreshConfirmationForTheReplacement() =
        withAccess { server, access ->
            val reviewed = access.reviewDisconnect()
            access.replaceDuringTokenLookup { access.disconnect(reviewed) }
            assertEquals(0, server.requestCount)

            server.enqueue(MockResponse().setResponseCode(204))
            access.disconnect(access.reviewDisconnect())
            access.prompt.first { it == null }
            server.requireRequest("DELETE", "/api/me/model-provider-accounts/${google.id}")
            assertEquals(1, server.requestCount)
            assertEquals(listOf(google.id), changes)
        }

    @Test
    fun disconnectWaitsForConfirmationAndOnlyRemovesAfterSuccess() = withAccess { server, access ->
        val cancelled = access.reviewDisconnect()
        access.dismissDisconnect(cancelled)
        assertNull(access.prompt.value)
        assertEquals(0, server.requestCount)
        server.enqueue(
            """{"error":{"message":"Try again","code":"CONFLICT"}}""".toJsonResponse(409),
        )
        server.enqueue(MockResponse().setResponseCode(204))
        val reviewed = access.reviewDisconnect()
        access.disconnect(reviewed)
        val pending = access.prompt.value as AccountPrompt.Disconnect
        assertTrue(pending.pending)
        access.disconnect(reviewed)
        access.disconnect(pending)
        access.dismissDisconnect(pending)
        assertSame(pending, access.prompt.value)
        val failed = access.prompt.first { it is AccountPrompt.Disconnect && it.failed }
        assertTrue(changes.isEmpty())
        access.disconnect(reviewed)
        assertSame(failed, access.prompt.value)
        access.disconnect(failed as AccountPrompt.Disconnect)
        access.prompt.first { it == null }
        assertEquals(listOf(google.id), changes)
        assertEquals(2, server.requestCount)
        repeat(2) {
            server.requireRequest("DELETE", "/api/me/model-provider-accounts/${google.id}")
        }
    }
}

internal class ModelAccountRefreshTest {
    @get:Rule val temporary = TemporaryFolder()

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
            access.disconnect(access.reviewDisconnect())
            access.prompt.first { it == null }
        }
    }

    private suspend fun TestCoroutineScheduler.reconnect(access: ModelAccountAccess) {
        withContext(Dispatchers.Main + this) {
            access.connect(ModelAccountProvider.GoogleAi, google.id)
            access.submit(access.awaitLink(LinkPhase.Waiting), "code")
            access.prompt.first { it == null }
        }
    }

    private fun accountReply(request: RecordedRequest) =
        when (request.path) {
            "/api/feature-switches/enabled" -> """{"enabled":[]}""".toJsonResponse()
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
}
