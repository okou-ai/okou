package ai.okou.android.settings

import ai.okou.android.api.ApiTransport
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ModelAccountAccessTest {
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

    private fun withAccess(block: suspend TestScope.(MockWebServer, ModelAccountAccess) -> Unit) =
        runTest {
            MockWebServer().use { server ->
                server.start()
                val origin = server.url("/")
                ApiTransport(
                        origin,
                        { "workspace-token" },
                        version = "0.134.1",
                        allowLoopbackCleartext = true,
                    )
                    .use { transport ->
                        CanonicalWorkspaceSettingsService(transport, origin).use { service ->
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
        }

    private fun MockWebServer.expectPost(path: String, body: String) {
        val request = requireRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/model-providers/$path", request.path)
        assertEquals("Bearer workspace-token", request.getHeader("Authorization"))
        assertEquals(
            Json.parseToJsonElement(body),
            Json.parseToJsonElement(request.body.readUtf8()),
        )
    }

    private suspend fun ModelAccountAccess.awaitLink(phase: LinkPhase) =
        prompt.first { it is AccountPrompt.Link && it.phase == phase } as AccountPrompt.Link

    private fun chatGptSession() =
        jsonResponse(
            """{"sessionToken":"first","type":"codex","scope":"personal","status":"pending","verificationCode":"ABCD-EFGH","interval":4,"expiresIn":60,"browserUrl":"https://auth.example/device"}""",
        )

    @Test
    fun chatGptWaitsForThePollIntervalAndRequiresACompletionReceipt() =
        withAccess { server, access ->
            server.enqueue(chatGptSession())
            server.enqueue(jsonResponse("""{"status":"pending","errorMessage":null}"""))
            server.enqueue(jsonResponse("""{"status":"complete","created":true}"""))
            access.connect(ModelAccountProvider.ChatGPT, null)
            val session = checkNotNull(access.awaitLink(LinkPhase.Waiting).session)
            assertEquals("ABCD-EFGH", session.verificationCode)
            server.expectPost("codex/device-auth/sessions", """{"mode":"add","scope":"personal"}""")
            advanceTimeBy(3999)
            assertEquals(1, server.requestCount)
            access.prompt.first { it == null }
            assertTrue(testScheduler.currentTime >= 8000L)
            repeat(2) {
                server.expectPost(
                    "codex/device-auth/sessions/complete",
                    """{"sessionToken":"first"}""",
                )
            }
            assertEquals(listOf<String?>(null), changes)
        }

    @Test
    fun supersededChatGptSessionStopsPollingAndClearsTheCode() = withAccess { server, access ->
        server.enqueue(chatGptSession())
        server.enqueue(
            jsonResponse(
                """{"status":"pending","errorMessage":"Codex device auth session was superseded"}""",
            ),
        )
        server.enqueue(jsonResponse("""{"status":"cancelled"}"""))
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

    private fun googleSession() =
        jsonResponse(
            """{"sessionToken":"g","type":"antigravity","status":"pending","expiresIn":60,"browserUrl":"https://accounts.example/start"}""",
        )

    @Test
    fun restrictedGoogleCanRepairItsOwnIdAndCorrectTheRedirectWithoutRestarting() =
        withAccess { server, access ->
            access.connect(ModelAccountProvider.GoogleAi, null)
            assertNull(access.prompt.value)
            server.enqueue(googleSession())
            server.enqueue(
                jsonResponse("""{"error":{"code":"BAD_REQUEST","message":"Invalid redirect"}}""")
                    .setResponseCode(400),
            )
            server.enqueue(jsonResponse("""{"status":"complete","created":false}"""))
            access.connect(ModelAccountProvider.GoogleAi, google.id)
            access.awaitLink(LinkPhase.Waiting)
            server.expectPost(
                "antigravity/device-auth/sessions",
                """{"mode":"reconnect","modelProviderId":"${google.id}"}""",
            )
            access.submit("  wrong  ")
            access.awaitLink(LinkPhase.InvalidCode)
            assertTrue(changes.isEmpty())
            val redirect = "http://localhost:1234/callback?code=example&state=test"
            access.submit(redirect)
            access.prompt.first { it == null }
            for (code in listOf("wrong", redirect)) {
                server.expectPost(
                    "antigravity/device-auth/sessions/complete",
                    """{"sessionToken":"g","authorizationCode":"$code"}""",
                )
            }
            assertEquals(listOf<String?>(null), changes)
        }

    @Test
    fun cancellingAndRestartingDiscardThePreviousAuthorization() = withAccess { server, access ->
        val session =
            """{"sessionToken":"old","type":"claude-code","scope":"personal","status":"pending","expiresIn":5,"browserUrl":"https://claude.example/authorize"}"""
        server.enqueue(jsonResponse(session))
        server.enqueue(jsonResponse("""{"status":"cancelled"}"""))
        access.connect(ModelAccountProvider.Claude, null)
        access.awaitLink(LinkPhase.Waiting)
        server.expectPost(
            "claude-code/device-auth/sessions",
            """{"mode":"add","scope":"personal"}""",
        )
        advanceTimeBy(5000)
        runCurrent()
        assertNull(access.awaitLink(LinkPhase.Expired).session)
        server.expectPost("claude-code/device-auth/sessions/cancel", """{"sessionToken":"old"}""")
        server.enqueue(jsonResponse(session.replace("old", "new")))
        server.enqueue(jsonResponse("""{"status":"cancelled"}"""))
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
        server.enqueue(jsonResponse("""{"status":"cancelled"}"""))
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
    fun disconnectWaitsForConfirmationAndOnlyRemovesAfterSuccess() = withAccess { server, access ->
        access.requestDisconnect(google.id)
        access.dismiss()
        assertEquals(0, server.requestCount)
        server.enqueue(
            jsonResponse("""{"error":{"message":"Try again","code":"CONFLICT"}}""")
                .setResponseCode(409),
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
            val request = server.requireRequest()
            assertEquals("DELETE", request.method)
            assertEquals("/api/me/model-provider-accounts/${google.id}", request.path)
        }
    }
}
