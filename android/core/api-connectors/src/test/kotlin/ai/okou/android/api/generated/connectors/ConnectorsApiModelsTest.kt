package ai.okou.android.api.generated.connectors

import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.CanonicalTrue
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorsApiModelsTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun connectorAccountInspectionDecodesSharedCanonicalTrueMarker() {
        val payload =
            """
            {
              "results": [
                {
                  "kind": "available",
                  "connectionId": "10000000-0000-4000-8000-000000000001",
                  "target": {
                    "kind": "builtin",
                    "connectorSlug": "google-calendar"
                  },
                  "authMethod": "oauth",
                  "displayName": "Work calendar",
                  "externalId": null,
                  "externalUsername": null,
                  "externalEmail": "team@example.com",
                  "connectionStatus": "reconnect-required",
                  "reconnectReason": "authorization_expired_or_revoked",
                  "supportsReconnectCard": true,
                  "missingRequiredFields": [],
                  "configuredFieldKeys": []
                }
              ]
            }
            """
                .trimIndent()
        val decoded = json.decodeFromString<ConnectorAccountInspection>(payload)
        val available = decoded.results.single() as ConnectorAccountInspectionResultsItemVariant1
        assertEquals("10000000-0000-4000-8000-000000000001", available.connectionId)
        assertEquals(
            "google-calendar",
            (available.target as ConnectorAccountInspectionResultsItemVariant1TargetVariant1)
                .connectorSlug,
        )
        assertEquals(
            ConnectorAccountInspectionResultsItemVariant1ConnectionStatus.RECONNECT_REQUIRED,
            available.connectionStatus,
        )
        assertEquals(CanonicalTrue, available.supportsReconnectCard)
    }

    @Test
    fun customConnectorOauthStartDecodesAuthorizationAndConnectedVariants() {
        val authorizationPayload =
            """
            {
              "result": "authorization",
              "authorizationUrl": "https://provider.example/authorize?state=1",
              "oauthAttemptId": "20000000-0000-4000-8000-000000000001"
            }
            """
                .trimIndent()
        val auth = json.decodeFromString<CustomConnectorOauthStart>(authorizationPayload)
        assertEquals(
            "20000000-0000-4000-8000-000000000001",
            (auth as CustomConnectorOauthStartVariant1).oauthAttemptId,
        )

        val connectedPayload =
            """
            {
              "result": "connected",
              "connectionId": "30000000-0000-4000-8000-000000000001",
              "connector": {
                "id": "40000000-0000-4000-8000-000000000001",
                "updatedAt": "2026-12-14T00:00:00.000Z",
                "slug": "_crm",
                "displayName": "Internal CRM",
                "kind": "mcp",
                "endpoint": "https://mcp.example.com/sse",
                "prefixTemplates": [],
                "access": { "mode": "private", "owner": true },
                "iconDataUrl": null,
                "authMode": "automatic",
                "fields": [],
                "headerInjections": [],
                "queryInjections": []
              }
            }
            """
                .trimIndent()
        val connected = json.decodeFromString<CustomConnectorOauthStart>(connectedPayload)
        val connectedVariant = connected as CustomConnectorOauthStartVariant2
        assertEquals("30000000-0000-4000-8000-000000000001", connectedVariant.connectionId)
        assertEquals(CustomConnectorAuthMode.AUTOMATIC, connectedVariant.connector.authMode)
    }

    @Test
    fun connectorQueryHelpersEncodeBuiltinAndCustomParameters() {
        val builtinQuery =
            ConnectorAccountsQueryVariant1(
                kind = ConnectorAccountsQueryVariant1Kind.BUILTIN,
                connectorSlug = "gmail",
                includeScopeMismatch = ConnectorAccountsQueryVariant1IncludeScopeMismatch.TRUE,
                limit = 100,
            )
        assertEquals(
            mapOf(
                "kind" to "builtin",
                "connectorSlug" to "gmail",
                "includeScopeMismatch" to "true",
                "limit" to "100",
            ),
            builtinQuery.toQueryParameters(),
        )

        val customPolicyQuery =
            ConnectorAccountPoliciesQueryVariant2(
                kind = ConnectorAccountPoliciesQueryVariant2Kind.CUSTOM,
                customConnectorId = "40000000-0000-4000-8000-000000000001",
            )
        assertEquals(
            mapOf(
                "kind" to "custom",
                "customConnectorId" to "40000000-0000-4000-8000-000000000001",
            ),
            customPolicyQuery.toQueryParameters(),
        )
    }

    @Test
    fun connectorAccountsValidateSearchLengthInCodePoints() {
        fun queries(search: String) =
            listOf(
                ConnectorAccountsQueryVariant1(
                    kind = ConnectorAccountsQueryVariant1Kind.BUILTIN,
                    connectorSlug = "gmail",
                    limit = 50,
                    search = search,
                ),
                ConnectorAccountsQueryVariant2(
                    kind = ConnectorAccountsQueryVariant2Kind.CUSTOM,
                    customConnectorId = "40000000-0000-4000-8000-000000000001",
                    limit = 50,
                    search = search,
                ),
            )

        val atLimit = listOf("a".repeat(255), "a".repeat(254) + "🚀", "a".repeat(253) + "e\u0301")
        val valid = listOf("a", "🚀", "e\u0301") + atLimit.map { it.drop(1) } + atLimit
        for (search in valid) {
            for (query in queries(search)) {
                assertEquals(search, query.toQueryParameters()["search"])
            }
        }
        for (search in listOf("") + atLimit.map { it + "a" }) {
            for (query in queries(search)) {
                assertThrows(IllegalArgumentException::class.java) { query.toQueryParameters() }
            }
        }
    }

    @Test
    fun customConnectorCreateAndUpdateRequestsEncodeHttpMcpAndOptionalNullIcon() {
        val createHttp: CustomConnectorCreateRequest =
            CustomConnectorCreateRequestVariant2(
                displayName = "Acme API",
                fields =
                    listOf(
                        CustomConnectorFieldInput(
                            key = "secret",
                            label = "Secret",
                            kind = CustomConnectorFieldInputKind.SECRET,
                            required = true,
                            description = "API credential",
                        ),
                    ),
                headerInjections =
                    listOf(
                        CustomConnectorHeaderInjectionInput(
                            name = "Authorization",
                            valueTemplate = "Bearer {{secrets.secret}}",
                        ),
                    ),
                queryInjections = emptyList(),
                authMode = CustomConnectorAuthModeInput.MANUAL,
                storageVersion = 1L,
                prefixTemplates = listOf("https://api.acme.com/v1/"),
            )
        val encodedCreate =
            json.encodeToString(CustomConnectorCreateRequest.serializer(), createHttp)
        assertTrue(encodedCreate.contains(""""displayName":"Acme API""""))
        assertTrue(encodedCreate.contains(""""prefixTemplates":["https://api.acme.com/v1/"]"""))
        assertFalse(encodedCreate.contains(""""iconDataUrl""""))
        assertFalse(encodedCreate.contains(""""endpoint""""))

        val updateMcpRemoveIcon: CustomConnectorUpdateRequest =
            CustomConnectorUpdateRequestVariant1(
                iconDataUrl = CanonicalOptional.Present(null),
                displayName = "Acme MCP",
                fields = emptyList(),
                headerInjections = emptyList(),
                queryInjections = emptyList(),
                authMode = CustomConnectorAuthModeInput.AUTOMATIC,
                kind = CustomConnectorUpdateRequestVariant1Kind.MCP,
                endpoint = "https://mcp.acme.com/server",
                transport = CustomConnectorUpdateRequestVariant1Transport.STREAMABLE_HTTP,
            )
        val encodedUpdate =
            json.encodeToString(CustomConnectorUpdateRequest.serializer(), updateMcpRemoveIcon)
        assertTrue(encodedUpdate.contains(""""iconDataUrl":null"""))
        assertTrue(encodedUpdate.contains(""""kind":"mcp""""))
        assertTrue(encodedUpdate.contains(""""transport":"streamable-http""""))
        assertFalse(encodedUpdate.contains(""""skillMarkdown""""))
        assertFalse(encodedUpdate.contains(""""prefixTemplates""""))
    }
}
