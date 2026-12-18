package ai.okou.android.api.generated.connectors

import ai.okou.android.api.generated.CanonicalTrue
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorsApiModelsTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
        encodeDefaults = false
    }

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
        assertTrue(auth is CustomConnectorOauthStartVariant1)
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
                "slug": "_crm",
                "displayName": "Internal CRM",
                "kind": "mcp",
                "endpoint": "https://mcp.example.com/sse",
                "prefixTemplates": [],
                "access": { "mode": "private", "owner": true },
                "iconDataUrl": null,
                "authMode": "automatic",
                "fields": [],
                "headerInjections": []
              }
            }
            """
                .trimIndent()
        val connected = json.decodeFromString<CustomConnectorOauthStart>(connectedPayload)
        assertTrue(connected is CustomConnectorOauthStartVariant2)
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
    fun customConnectorShareRequestEncodesAllAccessModes() {
        assertEquals(
            """{"mode":"private"}""",
            json.encodeToString(
                CustomConnectorShareRequest.serializer(),
                CustomConnectorShareRequest(CustomConnectorShareRequestMode.PRIVATE),
            ),
        )
        assertEquals(
            """{"mode":"viewer"}""",
            json.encodeToString(
                CustomConnectorShareRequest.serializer(),
                CustomConnectorShareRequest(CustomConnectorShareRequestMode.VIEWER),
            ),
        )
        assertEquals(
            """{"mode":"editor"}""",
            json.encodeToString(
                CustomConnectorShareRequest.serializer(),
                CustomConnectorShareRequest(CustomConnectorShareRequestMode.EDITOR),
            ),
        )
    }
}
