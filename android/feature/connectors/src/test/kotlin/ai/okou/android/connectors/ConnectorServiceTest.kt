package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_AUTHORIZATION_URL
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.CONNECTOR_OAUTH_ATTEMPT
import ai.okou.android.CONNECTOR_SLACK_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.FixtureConnectorIcon
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import ai.okou.android.withMockApiTransport
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorServiceTest {
    @Test
    fun memberPolicyPersistsAcrossServiceAccountsAndPolicies() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val service = fixture.service
            val saved =
                service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_SECONDARY,
                    ConnectorAccountPolicyChoice.AllowDay,
                )
            assertTrue(saved.enabled)
            assertTrue(saved.expiresAt != null)

            val accounts = service.accounts(CONNECTOR_CALENDAR)
            assertEquals(saved, accounts.first { it.id == CONNECTOR_CALENDAR_SECONDARY }.policy)
            assertEquals(
                saved,
                service
                    .accountPolicies(ConnectorTarget.Builtin(CONNECTOR_CALENDAR))[
                        CONNECTOR_CALENDAR_SECONDARY,
                    ],
            )
        }
    }

    @Test
    fun recommendationsAndCategoryBrowsesUseTheCanonicalDirectory() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val service = fixture.service
            val initial = service.discover(null, null)
            assertEquals(
                listOf(CONNECTOR_CALENDAR, "gmail", "slack"),
                recommendedConnectors(initial.entries).map { it.slug },
            )
            assertTrue("docs-files-knowledge" in initial.categories)
            assertEquals("google-drive", service.discover("Drive", null).entries.single().slug)
            assertEquals(
                listOf("google-drive"),
                service.discover(null, "docs-files-knowledge").entries.map { it.slug },
            )
            val inspection = service.inspect(service.connected())
            assertEquals(ConnectorAccountStatus.Reauthorize, inspection[CONNECTOR_SLACK_ACCOUNT])
        }
    }

    @Test
    fun discoveryOverviewAndDetailCarryTheCurrentCatalogArtwork() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val service = fixture.service
            fixture.omittedFromDefaultBrowse = setOf("slack")
            val artwork = FixtureConnectorIcon("slack-v1", invertInDarkMode = true, scale = 2.2)
            fixture.icons = mapOf("slack" to artwork)

            assertFalse(service.discover(null, null).entries.any { it.slug == "slack" })
            val connected =
                checkNotNull(
                    service.connected().getValue(ConnectorTarget.Builtin("slack")).entry.icon,
                )
            assertEquals("slack-v1.svg", connected.url.pathSegments.last())
            assertTrue(connected.invertInDarkMode)
            assertEquals(2.2f, connected.scale, 0f)
            assertEquals(connected, service.discover("slack", null).entries.single().icon)
            assertEquals(connected, service.detail("slack").entry.icon)

            fixture.icons = mapOf("slack" to artwork.copy(asset = "slack-v2", scale = null))
            val updated = checkNotNull(service.detail("slack").entry.icon)
            assertEquals("slack-v2.svg", updated.url.pathSegments.last())
            assertEquals(1f, updated.scale, 0f)
            assertEquals(
                updated,
                service.connected().getValue(ConnectorTarget.Builtin("slack")).entry.icon,
            )
        }
    }

    @Test
    fun accountWritesKeepTheExactConnectorAndDoNotChangeOtherAccounts() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val service = fixture.service
            val before = service.accounts(CONNECTOR_CALENDAR)
            assertEquals(
                ConnectorAccountStatus.UpdatePermissions,
                before.first { it.id == CONNECTOR_CALENDAR_SECONDARY }.status,
            )
            assertTrue(before.first { it.id == CONNECTOR_CALENDAR_PRIMARY }.policy?.enabled == true)
            assertFalse(
                service
                    .setAccountPolicy(
                        CONNECTOR_CALENDAR,
                        CONNECTOR_CALENDAR_PRIMARY,
                        ConnectorAccountPolicyChoice.Deny,
                    )
                    .enabled,
            )
            val calendarTarget = ConnectorTarget.Builtin(CONNECTOR_CALENDAR)
            assertEquals(
                "Renamed",
                service.rename(calendarTarget, CONNECTOR_CALENDAR_PRIMARY, "Renamed"),
            )
            val after = service.accounts(CONNECTOR_CALENDAR)
            assertEquals("Renamed", after.first { it.id == CONNECTOR_CALENDAR_PRIMARY }.displayName)
            assertEquals(before[1], after[1])
            assertEquals(2L, service.impact(calendarTarget, CONNECTOR_CALENDAR_PRIMARY))
            service.disconnect(calendarTarget, CONNECTOR_CALENDAR_PRIMARY)
            assertEquals(
                listOf(CONNECTOR_CALENDAR_SECONDARY),
                service.accounts(CONNECTOR_CALENDAR).map { it.id },
            )
            assertTrue(ConnectorTarget.Builtin("slack") in service.connected())
        }
    }

    @Test
    fun oauthReceiptIsBoundToTheAttemptAndConnector() = runBlocking {
        ConnectorApiFixture().use { fixture ->
            val service = fixture.service
            val method = service.detail("gmail").methods.single()
            val pending =
                service.start(
                    ConnectorAccountTarget(ConnectorTarget.Builtin("gmail"), null),
                    method,
                    emptyMap(),
                ) as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_AUTHORIZATION_URL, pending.url.toString())
            assertEquals(CONNECTOR_OAUTH_ATTEMPT, pending.attemptId)
            assertNull(service.oauthCompletion("gmail", pending.attemptId))
            fixture.authorizeGmail()
            assertNull(service.oauthCompletion(CONNECTOR_CALENDAR, pending.attemptId))
            val result = service.oauthCompletion("gmail", pending.attemptId)
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, result)
            assertTrue(service.accountIsConnected("gmail", requireNotNull(result)))
        }
    }

    @Test
    fun externalLaunchAcceptsOnlyHttpsWithoutUserInfo() {
        listOf("myapp://secret", "http://provider.example/path", "https://user@provider.example")
            .forEach {
                assertThrows(ApiFailure.IncompatibleResponse::class.java) { authorizationUrl(it) }
            }
    }

    @Test
    fun declinedReverificationStopsSensitiveWritesWhileDenySkipsReverify() = runBlocking {
        var reverifyCalls = 0
        withMockApiTransport(tokens = { "workspace-token" }, version = "1.0.0") { server, transport
            ->
            server.enqueue(
                jsonResponse(
                    """{"connectionId":"$CONNECTOR_CALENDAR_PRIMARY","allowed":false,"enabled":false,"expiresAt":null}""",
                ),
            )
            server.enqueue(
                jsonResponse(
                    """{"target":{"kind":"builtin","connectorSlug":"$CONNECTOR_CALENDAR"},"grants":[{"permission":"calendar:write","action":"deny","expiresAt":null}]}""",
                ),
            )
            val service =
                ConnectorService(transport) {
                    reverifyCalls++
                    throw IllegalArgumentException("cancelled")
                }
            val method =
                ConnectorAuthMethod(
                    id = "oauth",
                    label = "OAuth",
                    grantKind = ConnectorAuthGrantKind.AuthCode,
                )
            val customId = "44444444-4444-4444-8444-444444444444"
            val blockedResults =
                listOf(
                    runCatching {
                        service.setAccountPolicy(
                            CONNECTOR_CALENDAR,
                            CONNECTOR_CALENDAR_PRIMARY,
                            ConnectorAccountPolicyChoice.AllowAlways,
                        )
                    },
                    runCatching {
                        service.start(
                            ConnectorAccountTarget(
                                ConnectorTarget.Builtin(CONNECTOR_CALENDAR),
                                null,
                            ),
                            method,
                            emptyMap(),
                        )
                    },
                    runCatching { service.startCustomOAuth(customId, null) },
                    runCatching {
                        service.setCustomValues(
                            customId,
                            null,
                            listOf(
                                CustomConnectorFieldValue(
                                    key = "api_key",
                                    kind = CustomConnectorFieldKind.Secret,
                                    value = "secret-value",
                                ),
                            ),
                        )
                    },
                    runCatching {
                        service.conversation.approve(
                            ConnectorMemberApprovalTarget(
                                CONNECTOR_CALENDAR,
                                custom = false,
                                CONNECTOR_CALENDAR_PRIMARY,
                            ),
                        )
                    },
                    runCatching {
                        service.firewall.save(
                            CONNECTOR_CALENDAR,
                            ConnectorFirewallSavePlan(
                                replace = true,
                                grants = mapOf("calendar:write" to ConnectorFirewallChoice.Deny),
                            ),
                        )
                    },
                    runCatching {
                        service.firewall.save(
                            CONNECTOR_CALENDAR,
                            ConnectorFirewallSavePlan(
                                replace = false,
                                grants =
                                    mapOf(
                                        "calendar:write" to ConnectorFirewallChoice.AllowHour,
                                    ),
                            ),
                        )
                    },
                )
            for (result in blockedResults) {
                assertEquals("cancelled", result.exceptionOrNull()?.message)
            }
            assertEquals(7, reverifyCalls)
            assertEquals(0, server.requestCount)

            val deniedPolicy =
                service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyChoice.Deny,
                )
            assertFalse(deniedPolicy.enabled)
            val deniedGrants =
                service.firewall.save(
                    CONNECTOR_CALENDAR,
                    ConnectorFirewallSavePlan(
                        replace = false,
                        grants = mapOf("calendar:write" to ConnectorFirewallChoice.Deny),
                    ),
                )
            assertEquals(ConnectorFirewallPolicy.Deny, deniedGrants["calendar:write"]?.policy)
            assertEquals(7, reverifyCalls)
            assertEquals(
                "/api/connector-account-access/$CONNECTOR_CALENDAR_PRIMARY/policy",
                server.requireRequest().requestUrl?.encodedPath,
            )
            assertEquals(
                "/api/connector-permissions",
                server.requireRequest().requestUrl?.encodedPath,
            )
        }
    }

    @Test
    fun customAccountReviewAndApprovalUseTheExactAccountAndTarget() =
        withConversation(
            conversationAccount(conversationCustomId),
            """[{"connectionId":"$conversationId","allowed":false,"enabled":false,"expiresAt":null}]""",
            """{"connectionId":"$conversationId","allowed":true,"enabled":true,"expiresAt":"2099-01-01T00:00:00Z"}""",
        ) { server, service ->
            val request =
                ConnectorMemberApprovalTarget(conversationCustomId, custom = true, conversationId)

            assertEquals(
                MemberApprovalReview(
                    "Shared calendar",
                    identity = "shared-calendar",
                    reconnectRequired = true,
                    enabled = false,
                ),
                service.memberApproval(request),
            )
            service.approve(request)

            val accountRead = server.requireRequest()
            assertEquals(
                "/api/connector-accounts/$conversationId",
                accountRead.requestUrl?.encodedPath,
            )
            assertEquals(
                conversationCustomId,
                accountRead.requestUrl?.queryParameter("customConnectorId"),
            )
            val policyRead = server.requireRequest()
            assertEquals(
                "/api/connector-account-access/policies",
                policyRead.requestUrl?.encodedPath,
            )
            assertEquals(
                conversationCustomId,
                policyRead.requestUrl?.queryParameter("customConnectorId"),
            )
            val write = server.requireRequest()
            assertEquals("POST", write.method)
            assertEquals(
                "/api/connector-account-access/$conversationId/approve",
                write.requestUrl?.encodedPath,
            )
            assertEquals(
                Json.parseToJsonElement(
                    """{"target":{"kind":"custom","customConnectorId":"$conversationCustomId"}}""",
                ),
                Json.parseToJsonElement(write.body.readUtf8()),
            )
        }

    @Test
    fun accountFromAnotherConnectorIsRejectedBeforePolicyReview() =
        withConversation(conversationAccount("55555555-5555-4555-8555-555555555555")) {
            server,
            service ->
            val result = runCatching {
                service.memberApproval(
                    ConnectorMemberApprovalTarget(conversationCustomId, true, conversationId),
                )
            }
            assertTrue(result.exceptionOrNull() is ApiFailure.IncompatibleResponse)
            assertEquals(1, server.requestCount)
        }

    @Test
    fun denyPatchesOnlyTheRequestedRuleAndOmitsExpiry() =
        withConversation(
            """{"target":{"kind":"builtin","connectorSlug":"github"},"grants":[{"permission":"repo:write","action":"deny","expiresAt":null}]}""",
        ) { server, service ->
            assertEquals(
                mapOf(
                    "repo:write" to ConnectorPermissionGrant(ConnectorFirewallPolicy.Deny, null),
                ),
                service.patch("github", listOf("repo:write"), false, PermissionDuration.Day),
            )
            val request = server.requireRequest()
            assertEquals("PUT", request.method)
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            assertEquals("patch", body.getValue("mode").jsonPrimitive.content)
            assertEquals(
                Json.parseToJsonElement("""{"permission":"repo:write","action":"deny"}"""),
                body.getValue("grants").jsonArray.single(),
            )
        }

    @Test
    fun permissionReadsAndWritesUseTheServersActiveGrants() {
        // The server clock is behind the device and the server still reports an active grant.
        val active =
            """{"target":{"kind":"builtin","connectorSlug":"github"},"grants":[{"permission":"repo:read","action":"allow","expiresAt":"2000-01-01T01:00:00Z"}]}"""
        withConversation(active, active) { _, service ->
            val observed = service.grants("github")
            val saved = service.patch("github", listOf("repo:read"), true, PermissionDuration.Hour)
            val expected =
                mapOf(
                    "repo:read" to
                        ConnectorPermissionGrant(
                            ConnectorFirewallPolicy.Allow,
                            Instant.parse("2000-01-01T01:00:00Z"),
                        ),
                )
            assertEquals(listOf(expected, expected), listOf(observed, saved))
        }
    }

    @Test
    fun unauthorizedFormReadCanRenewButAnAnswerIsNeverReplayed() = runTest {
        val tokens =
            object : WorkspaceTokenProvider {
                private var session = "session"

                override suspend fun token() = session

                override suspend fun renew(rejectedToken: String) =
                    "renewed-$rejectedToken".also { session = it }
            }
        val unauthorized = """{"error":{"code":"UNAUTHORIZED","message":"Unauthorized"}}"""
        withMockApiTransport(tokens = tokens, version = "1.0.0") { server, transport ->
            server.enqueue(jsonResponse(unauthorized).setResponseCode(401))
            server.enqueue(
                jsonResponse(
                    """{"payload":$providerPayload,"source":"provider","token":"$confirmationToken"}""",
                ),
            )
            server.enqueue(jsonResponse(unauthorized).setResponseCode(401))
            server.enqueue(jsonResponse("""{"message":"Unexpected replay","refused":true}"""))

            val service = ConnectorService(transport) {}.memberConfirmations
            val form =
                service.readForm(threadId, requestId) { it.getValue("message") }
                    as MemberConfirmationForm.Pending
            assertEquals(MemberConfirmationSource.Provider, form.source)
            assertEquals(confirmationToken, form.token)
            assertEquals(JsonPrimitive("private prompt"), form.payload)
            assertFalse(form.toString().contains("private prompt"))
            assertFalse(form.toString().contains(confirmationToken))
            assertEquals("Bearer session", server.requireRequest().getHeader("Authorization"))
            assertEquals(
                "Bearer renewed-session",
                server.requireRequest().getHeader("Authorization"),
            )

            val failure = runCatching {
                service.answerForm(
                    threadId,
                    requestId,
                    form.token,
                    MemberConfirmationAnswer.Cancel,
                )
            }
                .exceptionOrNull()
            assertEquals(401, (failure as? ApiFailure.Http)?.status)
            val post = server.requireRequest()
            assertEquals("POST", post.method)
            assertEquals("Bearer renewed-session", post.getHeader("Authorization"))
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun blankTokenOrCallbackMessageIsIncompatible() = runTest {
        withMockApiTransport(tokens = { "session" }, version = "1.0.0") { server, transport ->
            server.enqueue(
                jsonResponse("""{"payload":$providerPayload,"source":"provider","token":" "}"""),
            )
            server.enqueue(
                jsonResponse(
                    """{"payload":$providerPayload,"callback":{"message":" ","refused":true}}""",
                ),
            )
            val service = ConnectorService(transport) {}.memberConfirmations
            repeat(2) {
                val failure = runCatching {
                    service.readForm(threadId, requestId) { Unit }
                }
                    .exceptionOrNull()
                assertTrue(failure is ApiFailure.IncompatibleResponse)
            }
        }
    }

    @Test
    fun connectorUnavailableAndFailureMappingDistinguish403_404_NetworkAndSustained() {
        val clock = TestTimeSource()
        val forbidden = ApiFailure.Http(403, null, null, 8)
        val missing = ApiFailure.Http(404, null, null, 8)
        val offline = ApiFailure.Network(ConnectException())
        val timeout = ApiFailure.Network(SocketTimeoutException())
        val unauthenticated = ApiFailure.Http(401, null, null, 8)
        val incompatible = ApiFailure.IncompatibleResponse()

        assertTrue(forbidden.isConnectorUnavailable())
        assertTrue(missing.isConnectorUnavailable())
        assertFalse(unauthenticated.isConnectorUnavailable())
        assertFalse(offline.isConnectorUnavailable())

        assertEquals(ConnectorReadFailure.Unavailable, forbidden.toConnectorReadFailure())
        assertEquals(ConnectorReadFailure.Unavailable, missing.toConnectorReadFailure())
        assertEquals(ConnectorReadFailure.Network, offline.toConnectorReadFailure())
        assertEquals(ConnectorReadFailure.Sustained, timeout.toConnectorReadFailure())
        assertEquals(ConnectorReadFailure.Sustained, unauthenticated.toConnectorReadFailure())
        assertEquals(ConnectorReadFailure.Sustained, incompatible.toConnectorReadFailure())

        val deniedRead = forbidden.toConnectorRead<List<String>>(clock)
        assertEquals(ConnectorReadFailure.Unavailable, deniedRead.failure)
        assertNotNull(deniedRead.confirmedAt)
        assertNull(deniedRead.failureRound)
        assertTrue(deniedRead.isConfirmed)

        val previousEmpty = ConnectorRead(emptyList<String>(), confirmedAt = clock.markNow())
        val transientRead = timeout.toConnectorRead<List<String>>(clock).retaining(previousEmpty)
        assertEquals(emptyList<String>(), transientRead.data)
        assertEquals(ConnectorReadFailure.Sustained, transientRead.failure)
        assertEquals(previousEmpty.confirmedAt, transientRead.confirmedAt)
        assertNotNull(transientRead.failureRound)

        val evictedByDenied = deniedRead.retaining(previousEmpty)
        assertNull(evictedByDenied.data)
        assertEquals(ConnectorReadFailure.Unavailable, evictedByDenied.failure)
    }

    @Test
    fun startingClearsColdTransientFailureWhileKeepingCachedDataAndUnavailable() {
        val clock = TestTimeSource()
        val mark = clock.markNow()

        val coldTransient =
            ConnectorRead<String>(failure = ConnectorReadFailure.Network, failureRound = 7L)
        val startedCold = coldTransient.starting(mark)
        assertNull(startedCold.failure)
        assertNull(startedCold.failureRound)
        assertEquals(mark, startedCold.startedAt)

        val warmTransient =
            ConnectorRead(
                data = "cached",
                failure = ConnectorReadFailure.Sustained,
                confirmedAt = mark,
                failureRound = 9L,
            )
        val startedWarm = warmTransient.starting(mark)
        assertEquals("cached", startedWarm.data)
        assertEquals(ConnectorReadFailure.Sustained, startedWarm.failure)
        assertEquals(9L, startedWarm.failureRound)
        assertEquals(mark, startedWarm.startedAt)

        val unavailable =
            ConnectorRead<String>(failure = ConnectorReadFailure.Unavailable, confirmedAt = mark)
        val startedUnavailable = unavailable.starting(mark)
        assertEquals(ConnectorReadFailure.Unavailable, startedUnavailable.failure)
        assertEquals(mark, startedUnavailable.startedAt)
    }

    @Test
    fun hasUncertainResponseMatchesWriteDidNotExecuteOnApiFailures() {
        assertTrue(ApiFailure.Network(SocketTimeoutException()).hasUncertainResponse())
        assertTrue(ApiFailure.IncompatibleResponse().hasUncertainResponse())
        assertTrue(ApiFailure.Http(408, null, null, null).hasUncertainResponse())
        assertTrue(ApiFailure.Http(409, null, null, null).hasUncertainResponse())
        assertTrue(ApiFailure.Http(503, null, null, null).hasUncertainResponse())

        assertFalse(ApiFailure.Network(ConnectException()).hasUncertainResponse())
        assertFalse(ApiFailure.Http(429, null, null, 5).hasUncertainResponse())
        assertFalse(ApiFailure.Http(400, null, null, null).hasUncertainResponse())
        assertFalse(ApiFailure.Http(401, null, null, null).hasUncertainResponse())
        assertFalse(ApiFailure.Http(403, null, null, null).hasUncertainResponse())
        assertFalse(ApiFailure.Http(404, null, null, null).hasUncertainResponse())
        assertFalse(ApiFailure.Unauthenticated().hasUncertainResponse())
        assertFalse(ApiFailure.UpdateRequired(RequiredUpdate("1.0.0")).hasUncertainResponse())
        assertFalse(IllegalStateException("local").hasUncertainResponse())
    }

    @Test
    fun definitiveAuthorizationFailureCoversClientAuthVersionConflictAndIncompatible() {
        assertTrue(ApiFailure.Unauthenticated().isDefinitiveAuthorizationFailure())
        assertTrue(
            ApiFailure.UpdateRequired(RequiredUpdate("1.0.0")).isDefinitiveAuthorizationFailure(),
        )
        assertTrue(ApiFailure.IncompatibleResponse().isDefinitiveAuthorizationFailure())
        assertTrue(ApiFailure.Http(400, null, null, null).isDefinitiveAuthorizationFailure())
        assertTrue(ApiFailure.Http(401, null, null, null).isDefinitiveAuthorizationFailure())
        assertTrue(ApiFailure.Http(403, null, null, null).isDefinitiveAuthorizationFailure())
        assertTrue(ApiFailure.Http(404, null, null, null).isDefinitiveAuthorizationFailure())
        assertTrue(ApiFailure.Http(409, null, null, null).isDefinitiveAuthorizationFailure())

        assertFalse(ApiFailure.Http(408, null, null, null).isDefinitiveAuthorizationFailure())
        assertFalse(ApiFailure.Http(429, null, null, 5).isDefinitiveAuthorizationFailure())
        assertFalse(ApiFailure.Http(503, null, null, null).isDefinitiveAuthorizationFailure())
        assertFalse(ApiFailure.Network(ConnectException()).isDefinitiveAuthorizationFailure())
        assertFalse(ApiFailure.Network(SocketTimeoutException()).isDefinitiveAuthorizationFailure())
    }

    private fun withConversation(
        vararg bodies: String,
        block: suspend (MockWebServer, ConnectorConversationService) -> Unit,
    ) = runBlocking {
        withMockApiTransport(tokens = { "workspace-token" }, version = "1.0.0") { server, transport
            ->
            bodies.forEach { server.enqueue(jsonResponse(it)) }
            block(server, ConnectorService(transport) {}.conversation)
        }
    }

    private fun conversationAccount(targetId: String) =
        """{"missingRequiredFields":[],"configuredFieldKeys":[],"id":"$conversationId","target":{"kind":"custom","customConnectorId":"$targetId"},"authMethod":"manual","displayName":"Shared calendar","isDefault":false,"externalId":null,"externalUsername":"shared-calendar","externalEmail":null,"oauthScopes":null,"connectionStatus":"reconnect-required","reconnectReason":"authorization_expired_or_revoked","tokenExpiresAt":null,"createdAt":"2026-12-08T00:00:00Z","updatedAt":"2026-12-08T00:00:00Z"}"""

    private val conversationId = "33333333-3333-4333-8333-333333333333"
    private val conversationCustomId = "44444444-4444-4444-8444-444444444444"
    private val threadId = "11111111-1111-4111-8111-111111111111"
    private val requestId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val confirmationToken = "11111111-2222-4333-8444-555555555555"
    private val providerPayload =
        """
        {
          "v": 1,
          "source": "google-drive",
          "toolContext": "google-drive · share · drive · user@example.com",
          "message": "private prompt",
          "requestedSchema": {"type": "object", "properties": {}}
        }
        """
            .trimIndent()
}
