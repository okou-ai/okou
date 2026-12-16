package ai.okou.android.connectors

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.requireRequest
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorConversationServiceTest {
    private val id = "33333333-3333-4333-8333-333333333333"
    private val customId = "44444444-4444-4444-8444-444444444444"

    @Test
    fun customAccountReviewAndApprovalUseTheExactAccountAndTarget() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(json(account(customId)))
            server.enqueue(
                json(
                    """[{"connectionId":"$id","allowed":false,"enabled":false,"expiresAt":null}]""",
                ),
            )
            server.enqueue(
                json(
                    """{"connectionId":"$id","allowed":true,"enabled":true,"expiresAt":"2099-01-01T00:00:00Z"}""",
                ),
            )
            val api =
                ApiClient(
                    server.url("/"),
                    { "workspace-token" },
                    version = "1.0.0",
                    allowLoopbackCleartext = true,
                )
            api.use {
                val service = ConnectorService(api).conversation
                val request = ConnectorMemberApprovalTarget(customId, custom = true, id)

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
                assertEquals("/api/connector-accounts/$id", accountRead.requestUrl?.encodedPath)
                assertEquals(customId, accountRead.requestUrl?.queryParameter("customConnectorId"))
                val policyRead = server.requireRequest()
                assertEquals(
                    "/api/connector-account-access/policies",
                    policyRead.requestUrl?.encodedPath,
                )
                assertEquals(customId, policyRead.requestUrl?.queryParameter("customConnectorId"))
                val write = server.requireRequest()
                assertEquals("POST", write.method)
                assertEquals(
                    "/api/connector-account-access/$id/approve",
                    write.requestUrl?.encodedPath,
                )
                assertEquals(
                    Json.parseToJsonElement(
                        """{"target":{"kind":"custom","customConnectorId":"$customId"}}""",
                    ),
                    Json.parseToJsonElement(write.body.readUtf8()),
                )
            }
        }
    }

    @Test
    fun accountFromAnotherConnectorIsRejectedBeforePolicyReview() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(json(account("55555555-5555-4555-8555-555555555555")))
            val api =
                ApiClient(
                    server.url("/"),
                    { "workspace-token" },
                    version = "1.0.0",
                    allowLoopbackCleartext = true,
                )
            api.use {
                val result = runCatching {
                    ConnectorService(api)
                        .conversation
                        .memberApproval(ConnectorMemberApprovalTarget(customId, true, id))
                }
                assertTrue(result.exceptionOrNull() is ApiFailure.IncompatibleResponse)
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test
    fun denyPatchesOnlyTheRequestedRuleAndOmitsExpiry() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                json(
                    """{"target":{"kind":"builtin","connectorSlug":"github"},"grants":[{"permission":"repo:write","action":"deny","expiresAt":null}]}""",
                ),
            )
            val api =
                ApiClient(
                    server.url("/"),
                    { "workspace-token" },
                    version = "1.0.0",
                    allowLoopbackCleartext = true,
                )
            api.use {
                assertEquals(
                    mapOf(
                        "repo:write" to
                            ConnectorPermissionGrant(ConnectorFirewallPolicy.Deny, null),
                    ),
                    ConnectorService(api)
                        .conversation
                        .patch(
                            ConnectorPermissionTarget("github", ConnectorPermissionScope.Http),
                            listOf("repo:write"),
                            false,
                            PermissionDuration.Day,
                        ),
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
        }
    }

    @Test
    fun permissionReadsAndWritesUseTheServersActiveGrants() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            // The server clock is behind the device and the server still reports an active grant.
            val active =
                """{"target":{"kind":"builtin","connectorSlug":"github"},"grants":[{"permission":"repo:read","action":"allow","expiresAt":"2000-01-01T01:00:00Z"}]}"""
            server.enqueue(json(active))
            server.enqueue(json(active))
            val api =
                ApiClient(
                    server.url("/"),
                    { "workspace-token" },
                    version = "1.0.0",
                    allowLoopbackCleartext = true,
                )
            api.use {
                val service = ConnectorService(api).conversation
                val observed = service.grants("github")
                val saved =
                    service.patch(
                        ConnectorPermissionTarget("github", ConnectorPermissionScope.Http),
                        listOf("repo:read"),
                        true,
                        PermissionDuration.Hour,
                    )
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
    }

    private fun account(targetId: String) =
        """{"missingRequiredFields":[],"configuredFieldKeys":[],"id":"$id","target":{"kind":"custom","customConnectorId":"$targetId"},"authMethod":"manual","displayName":"Shared calendar","isDefault":false,"externalId":null,"externalUsername":"shared-calendar","externalEmail":null,"oauthScopes":null,"connectionStatus":"reconnect-required","reconnectReason":"authorization_expired_or_revoked","tokenExpiresAt":null,"createdAt":"2026-12-08T00:00:00Z","updatedAt":"2026-12-08T00:00:00Z"}"""

    private fun json(body: String) =
        MockResponse().setHeader("Content-Type", "application/json").setBody(body)
}
