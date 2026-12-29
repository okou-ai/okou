package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.connectors.ConnectorMemberApprovalTarget as ApprovalTarget
import ai.okou.android.connectors.ConnectorTarget as Target
import java.net.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class ConnectorServiceTest {
    private fun withConnectorService(
        block: suspend (ConnectorApiFixture, ConnectorService) -> Unit,
    ) = runBlocking { ConnectorApiFixture().use { block(it, it.service) } }

    @Test
    fun scopeReviewUsesTheSelectedAccountAndDoesNotStartAuthorization() =
        withConnectorService { fixture, service ->
            val selected =
                service.accounts(CONNECTOR_CALENDAR).single {
                    it.id == CONNECTOR_CALENDAR_SECONDARY
                }
            assertTrue(selected.scopeMismatch)
            val changes = service.scopeChanges(CONNECTOR_CALENDAR, selected.id)
            assertEquals(listOf("calendar.events"), changes.added)
            assertEquals(listOf("calendar.readonly"), changes.removed)
            assertTrue(fixture.oauthStartNativeAuthorizations.isEmpty())
        }

    @Test
    fun memberPolicyPersistsAcrossServiceAccountsAndPolicies() =
        withConnectorService { _, service ->
            val saved =
                service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_SECONDARY,
                    ConnectorAccountPolicyChoice.AllowDay,
                )
            assertAllTrue(saved.enabled, saved.expiresAt != null)

            val accounts = service.accounts(CONNECTOR_CALENDAR)
            assertEquals(saved, accounts.first { it.id == CONNECTOR_CALENDAR_SECONDARY }.policy)
            val actual =
                service
                    .accountPolicies(Target.Builtin(CONNECTOR_CALENDAR))[
                        CONNECTOR_CALENDAR_SECONDARY,
                    ]
            assertEquals(saved, actual)
        }

    @Test
    fun recommendationsAndCategoryBrowsesUseTheCanonicalDirectory() =
        withConnectorService { _, service ->
            val initial = service.discover(null, null)
            val expectedList = listOf(CONNECTOR_CALENDAR, "gmail", "slack")
            assertEquals(expectedList, recommendedConnectors(initial.entries).map { it.slug })
            assertTrue("docs-files-knowledge" in initial.categories)
            assertEquals("google-drive", service.discover("Drive", null).entries.single().slug)
            assertEquals(
                listOf("google-drive"),
                service.discover(null, "docs-files-knowledge").entries.map { it.slug },
            )
            val inspection = service.inspect(service.connected())
            assertEquals(ConnectorAccountStatus.Reauthorize, inspection[CONNECTOR_SLACK_ACCOUNT])
        }

    @Test
    fun discoveryOverviewAndDetailCarryTheCurrentCatalogArtwork() =
        withConnectorService { fixture, service ->
            fixture.omittedFromDefaultBrowse = setOf("slack")
            val artwork = FixtureConnectorIcon("slack-v1", invertInDarkMode = true, scale = 2.2)
            fixture.icons = mapOf("slack" to artwork)

            assertFalse(service.discover(null, null).entries.any { it.slug == "slack" })
            suspend fun connectedIcon() =
                service.connected().getValue(Target.Builtin("slack")).entry.icon
            val connected = checkNotNull(connectedIcon())
            assertEquals("slack-v1.svg", connected.url.pathSegments.last())
            assertTrue(connected.invertInDarkMode)
            assertEquals(2.2f, connected.scale, 0f)
            assertEquals(connected, service.discover("slack", null).entries.single().icon)
            assertEquals(connected, service.detail("slack").entry.icon)

            fixture.icons = mapOf("slack" to artwork.copy(asset = "slack-v2", scale = null))
            val updated = checkNotNull(service.detail("slack").entry.icon)
            assertEquals("slack-v2.svg", updated.url.pathSegments.last())
            assertEquals(1f, updated.scale, 0f)
            assertEquals(updated, connectedIcon())
        }

    @Test
    fun accountWritesKeepTheExactConnectorAndDoNotChangeOtherAccounts() =
        withConnectorService { _, service ->
            val before = service.accounts(CONNECTOR_CALENDAR)
            val actualStatus = before.first { it.id == CONNECTOR_CALENDAR_SECONDARY }.status
            assertEquals(ConnectorAccountStatus.UpdatePermissions, actualStatus)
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
            val calendarTarget = Target.Builtin(CONNECTOR_CALENDAR)
            val actual = service.rename(calendarTarget, CONNECTOR_CALENDAR_PRIMARY, "Renamed") {}
            assertEquals("Renamed", actual)
            val after = service.accounts(CONNECTOR_CALENDAR)
            assertEquals("Renamed", after.first { it.id == CONNECTOR_CALENDAR_PRIMARY }.displayName)
            assertEquals(before[1], after[1])
            assertEquals(2L, service.impact(calendarTarget, CONNECTOR_CALENDAR_PRIMARY))
            service.disconnect(calendarTarget, CONNECTOR_CALENDAR_PRIMARY)
            val expectedList = listOf(CONNECTOR_CALENDAR_SECONDARY)
            assertEquals(expectedList, service.accounts(CONNECTOR_CALENDAR).map { it.id })
            assertTrue(Target.Builtin("slack") in service.connected())
        }

    @Test
    fun oauthReceiptIsBoundToTheAttemptAndConnector() = withConnectorService { fixture, service ->
        val method = service.detail("gmail").methods.single()
        val target = ConnectorAccountTarget(Target.Builtin("gmail"), null)
        val pending =
            service.start(target, method, emptyMap(), ConnectorOAuthProof())
                as ConnectorAuthorization.Browser
        assertEquals(CONNECTOR_AUTHORIZATION_URL, pending.url.toString())
        assertEquals(CONNECTOR_OAUTH_ATTEMPT, pending.attemptId)
        assertNull(service.oauthCompletion("gmail", pending.attemptId))
        fixture.authorizeGmail()
        assertNull(service.oauthCompletion(CONNECTOR_CALENDAR, pending.attemptId))
        val result = service.oauthCompletion("gmail", pending.attemptId)
        assertEquals(CONNECTOR_GMAIL_ACCOUNT, result)
        assertTrue(service.accountIsConnected("gmail", requireNotNull(result)))
    }

    @Test
    fun postmasterRequestsNativeGoogleConsentWithTheServerScopes() = runBlocking {
        withMockApiTransport { server, transport ->
            val traffic = "https://www.googleapis.com/auth/postmaster.traffic.readonly"
            val email = "https://www.googleapis.com/auth/userinfo.email"
            server.enqueueJson(
                """{"authorizationUrl":"$CONNECTOR_AUTHORIZATION_URL","oauthAttemptId":"$CONNECTOR_OAUTH_ATTEMPT",
                    "nativeAppAuthorization":{"provider":"google","serverClientId":"$CONNECTOR_GOOGLE_NATIVE_SERVER_CLIENT_ID",
                    "scopes":["$traffic","$email"],"state":"$CONNECTOR_GOOGLE_NATIVE_STATE"}}""",
            )
            val service = ConnectorService(transport) {}
            val step =
                service.start(
                    ConnectorAccountTarget(Target.Builtin("google-postmaster"), null),
                    ConnectorAuthMethod(
                        "oauth",
                        "OAuth",
                        grantKind = ConnectorAuthGrantKind.AuthCode,
                    ),
                    emptyMap(),
                    ConnectorOAuthProof(),
                )
            val request =
                server.requireRequest("POST", "/api/connectors/google-postmaster/oauth/start")
            assertEquals("android", request.jsonBody().str("nativeAppAuthorization"))
            assertEquals(
                listOf(traffic, email),
                (step as ConnectorAuthorization.GoogleNative).scopes,
            )
        }
    }

    @Test
    fun externalLaunchAcceptsOnlyHttpsWithoutUserInfo() =
        listOf("myapp://secret", "http://provider.example/path", "https://user@provider.example")
            .forEach {
                assertThrows(ApiFailure.IncompatibleResponse::class.java) { authorizationUrl(it) }
            }

    @Test
    fun declinedReverificationStopsSensitiveWritesWhileDenySkipsReverify() = runBlocking {
        var reverifyCalls = 0
        withMockApiTransport(tokens = { "workspace-token" }, version = "1.0.0") { server, transport
            ->
            server.enqueueJson(
                """{"connectionId":"$CONNECTOR_CALENDAR_PRIMARY","allowed":false,"enabled":false,"expiresAt":null}""",
                """{"target":{"kind":"builtin","connectorSlug":"$CONNECTOR_CALENDAR"},"grants":[{"permission":"calendar:write","action":"deny","expiresAt":null}]}""",
            )
            val service =
                ConnectorService(transport) {
                    reverifyCalls++
                    throw IllegalArgumentException("cancelled")
                }
            val method =
                ConnectorAuthMethod("oauth", "OAuth", grantKind = ConnectorAuthGrantKind.AuthCode)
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
                        val connectorAccountTarget =
                            ConnectorAccountTarget(Target.Builtin(CONNECTOR_CALENDAR), null)
                        service.start(
                            connectorAccountTarget,
                            method,
                            emptyMap(),
                            ConnectorOAuthProof(),
                        )
                    },
                    runCatching { service.startCustomOAuth(customId, null, ConnectorOAuthProof()) },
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
                            ApprovalTarget(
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
                                    mapOf("calendar:write" to ConnectorFirewallChoice.AllowHour),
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
            val expectedText = "/api/connector-account-access/$CONNECTOR_CALENDAR_PRIMARY/policy"
            assertEquals(expectedText, server.requireRequest().requestUrl?.encodedPath)
            val actual = server.requireRequest().requestUrl?.encodedPath
            assertEquals("/api/connector-permissions", actual)
        }
    }

    @Test
    fun customAccountReviewAndApprovalUseTheExactAccountAndTarget() =
        withConversation(
            conversationAccount(conversationCustomId),
            """[{"connectionId":"$conversationId","allowed":false,"enabled":false,"expiresAt":null}]""",
            """{"connectionId":"$conversationId","allowed":true,"enabled":true,"expiresAt":"2099-01-01T00:00:00Z"}""",
        ) { server, service ->
            val request = ApprovalTarget(conversationCustomId, custom = true, conversationId)

            val expected =
                MemberApprovalReview(
                    "Shared calendar",
                    identity = "shared-calendar",
                    reconnectRequired = true,
                    enabled = false,
                )
            assertEquals(expected, service.memberApproval(request))
            service.approve(request)

            fun assertRead(path: String) {
                val url = checkNotNull(server.requireRequest().requestUrl)
                assertEquals(path, url.encodedPath)
                assertEquals(conversationCustomId, url.queryParameter("customConnectorId"))
            }
            assertRead("/api/connector-accounts/$conversationId")
            assertRead("/api/connector-account-access/policies")
            val write = server.requireRequest()
            assertEquals("POST", write.method)
            val expectedText = "/api/connector-account-access/$conversationId/approve"
            assertEquals(expectedText, write.requestUrl?.encodedPath)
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
                service.memberApproval(ApprovalTarget(conversationCustomId, true, conversationId))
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
                mapOf("repo:write" to ConnectorPermissionGrant(ConnectorFirewallPolicy.Deny, null)),
                service.patch("github", listOf("repo:write"), false, PermissionDuration.Day),
            )
            val request = server.requireRequest()
            assertEquals("PUT", request.method)
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            assertEquals("patch", body.getValue("mode").jsonPrimitive.content)
            val expected =
                Json.parseToJsonElement("""{"permission":"repo:write","action":"deny"}""")
            assertEquals(expected, body.getValue("grants").jsonArray.single())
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
            server.enqueue(unauthorized.toJsonResponse(401))
            server.enqueueJson(
                """{"payload":$providerPayload,"source":"provider","token":"$confirmationToken"}""",
            )
            server.enqueue(unauthorized.toJsonResponse(401))
            server.enqueueJson("""{"message":"Unexpected replay","refused":true}""")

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
            val actual = server.requireRequest().getHeader("Authorization")
            assertEquals("Bearer renewed-session", actual)

            val failure = runCatching {
                service.answerForm(threadId, requestId, form.token, MemberConfirmationAnswer.Cancel)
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
            server.enqueueJson(
                """{"payload":$providerPayload,"source":"provider","token":" "}""",
                """{"payload":$providerPayload,"callback":{"message":" ","refused":true}}""",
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
        val forbidden = httpError(403, retryAfter = 8)
        val missing = httpError(404, retryAfter = 8)
        val offline = ApiFailure.Network(ConnectException())
        val timeout = ApiFailure.Network(SocketTimeoutException())
        val unauthenticated = httpError(401, retryAfter = 8)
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

        assertTrue(timeout.hasUncertainResponse())
        assertFalse(IllegalStateException("local").hasUncertainResponse())
        assertTrue(incompatible.isDefinitiveAuthorizationFailure())
        assertTrue(httpError(409).isDefinitiveAuthorizationFailure())
    }

    @Test
    fun customConnectorIdLookupsUseScopedGetValidateIdAndKeepListUntouched() = runBlocking {
        val managedId = "44444444-4444-4444-8444-44444444444a"
        val managedIdUpper = "44444444-4444-4444-8444-44444444444A"
        val missingId = "55555555-5555-4555-8555-555555555555"
        val accountId = "33333333-3333-4333-8333-333333333333"
        val listCalls = AtomicInteger()
        val allowList = AtomicBoolean(false)
        val getPaths = CopyOnWriteArrayList<String>()
        val getStatus = AtomicReference<Int?>(null)
        val returnedId = AtomicReference(managedIdUpper)

        fun managedJson(id: String) =
            """{"id":"$id","updatedAt":"2026-12-14T00:00:00.000Z","slug":"_feishu","displayName":"Feishu","kind":"http","prefixTemplates":["https://open.feishu.cn"],"iconDataUrl":"$VALID_CUSTOM_CONNECTOR_PNG_DATA_URL","authMode":"oauth","oauthConfig":{"providerAdapter":"feishu","clientId":"client-id","authorizationUrl":"https://provider.example/auth","tokenUrl":"https://provider.example/token","tokenEndpointAuthMethod":"client_secret_post","pkceMethod":"S256","scopes":["read"],"authorizationParams":{}},"fields":[],"headerInjections":[],"queryInjections":[],"connected":true,"connectedAccountId":"$accountId","missingRequiredFields":[],"configuredFieldKeys":[]}"""

        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (val path = request.requestUrl?.encodedPath) {
                        "/api/custom-connectors" -> {
                            listCalls.incrementAndGet()
                            if (allowList.get()) {
                                """{"connectors":[${managedJson(managedId)}]}""".toJsonResponse()
                            } else {
                                """{"connectors":[{"id":"malformed"}]}""".toJsonResponse()
                            }
                        }
                        "/api/custom-connectors/$managedId" -> {
                            getPaths += path
                            getStatus.get()?.let { MockResponse().setResponseCode(it) }
                                ?: managedJson(returnedId.get()).toJsonResponse()
                        }
                        "/api/custom-connectors/$missingId" -> {
                            getPaths += path
                            MockResponse().setResponseCode(404)
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
            }
        withMockApiTransport(
            tokens = { "workspace-token" },
            version = "1.0.0",
            dispatcher = dispatcher,
        ) { _, transport ->
            val service = ConnectorService(transport) {}

            suspend fun failureOf(block: suspend () -> Any?): Throwable? = runCatching {
                block()
            }
                .exceptionOrNull()

            // Case-insensitive ID match preserves integration-managed status for chat lookups.
            val definition = checkNotNull(service.customConnectorById(managedId))
            assertTrue(definition.integrationManaged)
            assertEquals(accountId, definition.managedStatus?.connectedAccountId)

            val branding = checkNotNull(service.conversation.customConnectorBranding(managedId))
            assertEquals("Feishu", branding.displayName)
            assertEquals(VALID_CUSTOM_CONNECTOR_PNG_DATA_URL, branding.iconDataUrl)

            // Directory customDetail keeps its integration-managed 404 exclusion local.
            val detailError = failureOf { service.customDetail(managedId) }
            assertEquals(404, (detailError as? ApiFailure.Http)?.status)

            // 404 maps to null for chat ID lookups while 403 and 401 propagate.
            assertNull(service.customConnectorById(missingId))
            assertNull(service.conversation.customConnectorBranding(missingId))
            for (status in listOf(403, 401)) {
                getStatus.set(status)
                val byIdError = failureOf { service.customConnectorById(managedId) }
                val brandingError = failureOf {
                    service.conversation.customConnectorBranding(managedId)
                }
                assertEquals(status, (byIdError as? ApiFailure.Http)?.status)
                assertEquals(status, (brandingError as? ApiFailure.Http)?.status)
            }

            // Mismatched returned ID is rejected as IncompatibleResponse.
            getStatus.set(null)
            returnedId.set(missingId)
            val mismatchById = failureOf { service.customConnectorById(managedId) }
            val mismatchBranding = failureOf {
                service.conversation.customConnectorBranding(managedId)
            }
            assertTrue(mismatchById is ApiFailure.IncompatibleResponse)
            assertTrue(mismatchBranding is ApiFailure.IncompatibleResponse)
            assertEquals(0, listCalls.get())
            assertTrue(getPaths.isNotEmpty())

            // Slug-only lookup still uses the list endpoint.
            allowList.set(true)
            assertEquals(managedId, service.customConnectorBySlug("_feishu")?.id)
            assertEquals(1, listCalls.get())
        }
    }

    private fun withConversation(
        vararg bodies: String,
        block: suspend (MockWebServer, ConnectorConversationService) -> Unit,
    ) = runBlocking {
        withMockApiTransport(tokens = { "workspace-token" }, version = "1.0.0") { server, transport
            ->
            bodies.forEach { server.enqueueJson(it) }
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
