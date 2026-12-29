package ai.okou.android.connectors

import ai.okou.android.*
import ai.okou.android.connectors.CustomConnectorHeaderInjection as HeaderInjection
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import java.nio.ByteBuffer
import java.util.Base64
import kotlin.time.Instant
import org.junit.Assert.*
import org.junit.Test

internal class CustomConnectorEditorSessionTest {
    private fun oauthConnector() =
        CustomConnectorDefinition(
            id = "22222222-2222-4222-8222-222222222222",
            slug = "_oauth_api",
            displayName = "OAuth API",
            prefixTemplates = listOf("https://oauth.example.com/api"),
            authMode = CustomConnectorAuthMode.OAuth,
            integrationManaged = false,
            managedStatus = null,
            updatedAt = Instant.parse("2026-12-14T00:00:00Z"),
            iconDataUrl = null,
            access = CustomConnectorAccess(CustomConnectorAccessMode.Editor, owner = false),
            fields = emptyList(),
            headerInjections =
                listOf(
                    HeaderInjection(
                        name = "Authorization",
                        valueTemplate = "Bearer {{oauth.access_token}}",
                    ),
                ),
            oauthConfig =
                CustomConnectorOAuthConfig(
                    clientId = "client-123",
                    authorizationUrl = "https://auth.example.com/authorize",
                    tokenUrl = "https://auth.example.com/token",
                    tokenEndpointAuthMethod =
                        CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretPost,
                    pkceMethod = CustomConnectorOAuthPkceMethod.S256,
                    scopes = listOf("read", "write"),
                    authorizationParams =
                        mapOf("resource" to "https://api.example.com", "custom_flag" to "yes"),
                ),
        )

    @Test
    fun createKindTransitionsDefaultAndClearAutomaticAuthMode() {
        val session = CustomConnectorEditorSession.forCreate()
        assertEquals(CustomConnectorKind.Http, session.kind)
        assertNull(session.authMode)
        assertAllFalse(session.isDirty, session.canSubmit)

        session.selectKind(CustomConnectorKind.Mcp)
        assertEquals(CustomConnectorKind.Mcp, session.kind)
        assertEquals(CustomConnectorAuthMode.Automatic, session.authMode)
        assertTrue(session.isDirty)

        session.displayName.setTextAndPlaceCursorAtEnd("Docs MCP")
        session.mcpEndpoint.setTextAndPlaceCursorAtEnd("https://mcp.example.com/mcp")
        assertTrue(session.canSubmit)

        session.selectKind(CustomConnectorKind.Http)
        assertEquals(CustomConnectorKind.Http, session.kind)
        assertNull(session.authMode)
        assertFalse(session.canSubmit)
    }

    @Test
    fun manualInjectionsSupportTargetDefaultsPlaceholderExpansionAndDuplicateValidation() {
        val session = CustomConnectorEditorSession.forCreate()
        session.displayName.setTextAndPlaceCursorAtEnd("Billing")
        session.prefixesRaw.setTextAndPlaceCursorAtEnd(
            "https://billing.example.com/v1\n\nhttps://billing.example.com/v2",
        )
        session.selectAuthMode(CustomConnectorAuthMode.Manual)

        val first = session.injections.single()
        assertEquals(CustomConnectorInjectionTarget.Header, first.target)
        assertEquals("Authorization", first.nameState.text.toString())
        assertEquals("Bearer {{secret}}", first.valueTemplateState.text.toString())
        assertTrue(session.canSubmit)

        // Swapping untouched default header switches cleanly to default query pair and back.
        session.setInjectionTarget(first.id, CustomConnectorInjectionTarget.Query)
        assertEquals("api_key", first.nameState.text.toString())
        assertEquals("{{secret}}", first.valueTemplateState.text.toString())
        session.setInjectionTarget(first.id, CustomConnectorInjectionTarget.Header)
        assertEquals("Authorization", first.nameState.text.toString())
        assertEquals("Bearer {{secret}}", first.valueTemplateState.text.toString())

        // Duplicate headers are case-insensitive; duplicate queries are case-sensitive.
        session.addInjection()
        val second = session.injections[1]
        second.nameState.setTextAndPlaceCursorAtEnd("authorization")
        second.valueTemplateState.setTextAndPlaceCursorAtEnd("extra")
        assertTrue(session.hasDuplicateInjections)
        assertFalse(session.canSubmit)

        session.setInjectionTarget(second.id, CustomConnectorInjectionTarget.Query)
        second.nameState.setTextAndPlaceCursorAtEnd("tenant")
        second.valueTemplateState.setTextAndPlaceCursorAtEnd("acme")
        assertFalse(session.hasDuplicateInjections)
        assertTrue(session.canSubmit)

        session.addInjection()
        val third = session.injections[2]
        session.setInjectionTarget(third.id, CustomConnectorInjectionTarget.Query)
        third.nameState.setTextAndPlaceCursorAtEnd("Tenant")
        third.valueTemplateState.setTextAndPlaceCursorAtEnd("ACME")
        assertFalse(session.hasDuplicateInjections)

        third.nameState.setTextAndPlaceCursorAtEnd("tenant")
        assertTrue(session.hasDuplicateInjections)
        session.removeInjection(third.id)
        assertFalse(session.hasDuplicateInjections)

        val payload = session.buildWriteInput()
        val expected = listOf("https://billing.example.com/v1", "https://billing.example.com/v2")
        assertEquals(expected, payload.prefixTemplates)
        val expectedList = listOf(HeaderInjection("Authorization", "Bearer {{secrets.secret}}"))
        assertEquals(expectedList, payload.headerInjections)
        val expectedValue = listOf(CustomConnectorQueryInjection("tenant", "acme"))
        assertEquals(expectedValue, payload.queryInjections)
        assertEquals("secret", payload.fields.single().key)
    }

    @Test
    fun oauthSessionTracksStoredSecretRetentionUnknownParamsPublicPkceAndBreakingEdits() {
        val session = CustomConnectorEditorSession.forEdit(oauthConnector())
        assertTrue(session.canKeepStoredClientSecret)
        assertAllFalse(session.requiresClientSecretReentry, session.isDirty, session.canSubmit)

        // Duplicate scopes deduplicate in order and match canonical baseline cleanly.
        session.oauthScopesRaw.setTextAndPlaceCursorAtEnd("read write read\nwrite")
        assertFalse(session.isDirty)
        assertEquals(listOf("read", "write"), session.buildWriteInput().oauthConfig?.scopes)

        // Display name edit preserves stored secret, unknown params, and does NOT disconnect OAuth.
        session.displayName.setTextAndPlaceCursorAtEnd("OAuth API v2")
        assertTrue(session.canSubmit)
        val nonBreaking = session.buildWriteInput()
        assertNull(nonBreaking.oauthConfig?.clientSecret)
        val expectedMap = mapOf("custom_flag" to "yes", "resource" to "https://api.example.com")
        assertEquals(expectedMap, nonBreaking.oauthConfig?.authorizationParams)
        assertFalse(session.disconnectsOAuthConnections(nonBreaking))

        // Overlong authorization parameter blocks submission.
        session.oauthResource.setTextAndPlaceCursorAtEnd(
            "https://api.example.com/" + "a".repeat(CUSTOM_CONNECTOR_OAUTH_PARAM_LIMIT),
        )
        assertFalse(session.canSubmit)
        session.oauthResource.setTextAndPlaceCursorAtEnd("https://api.example.com")
        assertTrue(session.canSubmit)

        // Changing clientId invalidates stored secret retention until a new secret is entered.
        session.oauthClientId.setTextAndPlaceCursorAtEnd("client-456")
        assertFalse(session.canKeepStoredClientSecret)
        assertTrue(session.requiresClientSecretReentry)
        assertFalse(session.canSubmit)
        session.oauthClientSecret.setTextAndPlaceCursorAtEnd("new-secret")
        assertFalse(session.requiresClientSecretReentry)
        session.clearSensitiveInput()
        assertTrue(session.requiresClientSecretReentry)
        session.oauthClientSecret.setTextAndPlaceCursorAtEnd("new-secret")
        assertTrue(session.canSubmit)
        val breaking = session.buildWriteInput()
        assertEquals("new-secret", breaking.oauthConfig?.clientSecret)
        assertTrue(session.disconnectsOAuthConnections(breaking))

        // Switching to public client locks PKCE to S256 and clears client secret.
        session.selectOAuthClientAuth(CustomConnectorOAuthTokenEndpointAuthMethod.None)
        assertEquals("", session.oauthClientSecret.text.toString())
        assertFalse(session.requiresClientSecretReentry)
        assertEquals(CustomConnectorOAuthPkceMethod.S256, session.oauthPkce)
        session.selectOAuthPkce(CustomConnectorOAuthPkceMethod.None)
        assertEquals(CustomConnectorOAuthPkceMethod.S256, session.oauthPkce)
        assertTrue(session.canSubmit)
        val publicWrite = session.buildWriteInput()
        assertNull(publicWrite.oauthConfig?.clientSecret)
        assertEquals(CustomConnectorOAuthPkceMethod.S256, publicWrite.oauthConfig?.pkceMethod)
        assertTrue(session.disconnectsOAuthConnections(publicWrite))

        session.selectOAuthClientAuth(CustomConnectorOAuthTokenEndpointAuthMethod.ClientSecretPost)
        session.oauthClientId.setTextAndPlaceCursorAtEnd("client-123")
        assertTrue(session.canKeepStoredClientSecret)
        assertFalse(session.requiresClientSecretReentry)
    }

    @Test
    fun redirectUrlBuildsCanonicalCallbackPath() {
        val actual = customConnectorOAuthRedirectUrl("https://app.okou.ai")
        assertEquals("https://app.okou.ai/connectors/custom/callback", actual)
        val actualValue =
            customConnectorOAuthRedirectUrl("https://staging.vm0.ai/some/path?foo=bar")
        assertEquals("https://staging.vm0.ai/connectors/custom/callback", actualValue)
    }

    @Test
    fun clearSensitiveInputAndAuthModeExitClearOAuthClientSecret() {
        val session = CustomConnectorEditorSession.forCreate()
        session.selectAuthMode(CustomConnectorAuthMode.OAuth)
        session.oauthClientSecret.setTextAndPlaceCursorAtEnd("secret-1")
        assertEquals("secret-1", session.oauthClientSecret.text.toString())

        session.selectAuthMode(CustomConnectorAuthMode.None)
        assertEquals("", session.oauthClientSecret.text.toString())

        session.selectAuthMode(CustomConnectorAuthMode.OAuth)
        session.oauthClientSecret.setTextAndPlaceCursorAtEnd("secret-2")
        session.clearSensitiveInput()
        assertEquals("", session.oauthClientSecret.text.toString())
    }

    @Test
    fun basicAuthSecretKeysDetectsCaseInsensitiveBasicHeaderTemplatesOnly() {
        val connector =
            CustomConnectorDefinition(
                id = "custom-1",
                slug = "_billing",
                displayName = "Billing API",
                iconDataUrl = null,
                authMode = CustomConnectorAuthMode.Manual,
                fields = emptyList(),
                integrationManaged = false,
                managedStatus = null,
                updatedAt = Instant.parse("2026-12-14T00:00:00Z"),
                headerInjections =
                    listOf(
                        HeaderInjection("Authorization", "Basic {{secrets.api_auth}}"),
                        HeaderInjection("X-Alt", "  basic   {{ secrets.token_1 }} "),
                        HeaderInjection("X-Bearer", "Bearer {{secrets.bearer_key}}"),
                        HeaderInjection("X-Var", "Basic {{variables.user_pair}}"),
                        HeaderInjection("X-Invalid", "Basic {{secrets.1invalid}}"),
                    ),
            )
        assertEquals(setOf("api_auth", "token_1"), basicAuthSecretKeys(connector))
    }

    @Test
    fun encodeBasicAuthCredentialsEncodesUtf8AndRejectsColonOrEmpty() {
        assertEquals("YWxpY2U6czNjcjpldA==", encodeBasicAuthCredentials("alice", "s3cr:et"))
        assertEquals("OnBhc3M=", encodeBasicAuthCredentials("", "pass"))
        assertEquals("YWxpY2U6", encodeBasicAuthCredentials("alice", ""))
        assertNull(encodeBasicAuthCredentials("alice:bob", "pass"))
        assertNull(encodeBasicAuthCredentials("", ""))
    }

    @Test
    fun decodeCustomConnectorIconPngAcceptsValidAndBoundaryInputs() {
        val decoded = decodeCustomConnectorIconPng(VALID_CUSTOM_CONNECTOR_PNG_DATA_URL)
        val expected =
            Base64.getDecoder()
                .decode(VALID_CUSTOM_CONNECTOR_PNG_DATA_URL.removePrefix("data:image/png;base64,"))
        assertArrayEquals(expected, decoded)

        assertNotNull(decodeCustomConnectorIconPng(pngDataUrl(minimalPngBytes(1, 1))))
        assertNotNull(decodeCustomConnectorIconPng(pngDataUrl(minimalPngBytes(2048, 2048))))
        val exactLimit = minimalPngBytes(64, 64, totalLength = MAX_CUSTOM_CONNECTOR_ICON_BYTES)
        assertNotNull(decodeCustomConnectorIconPng(pngDataUrl(exactLimit)))
    }

    @Test
    fun decodeCustomConnectorIconPngRejectsInvalidUrlsHeadersDimensionsAndSize() {
        val badSignature = minimalPngBytes(16, 16).apply { this[0] = 0x00 }
        val shortHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0)
        val invalid =
            listOf(
                null,
                "",
                "   ",
                "https://example.test/icon.png",
                "data:image/jpeg;base64,/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAA==",
                "data:image/svg+xml;base64,PHN2Zy8+",
                "DATA:image/png;base64,iVBORw0KGgo=",
                "data:image/png;base64,",
                "data:image/png;base64,!!!not-base64!!!",
                pngDataUrl(shortHeader),
                pngDataUrl(badSignature),
                pngDataUrl(minimalPngBytes(16, 16, ihdrLength = 12)),
                pngDataUrl(minimalPngBytes(16, 16, chunkType = "tEXt")),
                pngDataUrl(minimalPngBytes(0, 16)),
                pngDataUrl(minimalPngBytes(16, 0)),
                pngDataUrl(minimalPngBytes(-1, 16)),
                pngDataUrl(minimalPngBytes(2049, 16)),
                pngDataUrl(minimalPngBytes(16, 2049)),
                pngDataUrl(
                    minimalPngBytes(64, 64, totalLength = MAX_CUSTOM_CONNECTOR_ICON_BYTES + 1),
                ),
            )
        for (candidate in invalid) {
            assertNull("Expected rejection for $candidate", decodeCustomConnectorIconPng(candidate))
        }
    }

    private fun pngDataUrl(bytes: ByteArray): String =
        "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes)

    private fun minimalPngBytes(
        width: Int,
        height: Int,
        ihdrLength: Int = 13,
        chunkType: String = "IHDR",
        totalLength: Int = 33,
    ): ByteArray {
        val bytes = ByteArray(totalLength)
        val buffer = ByteBuffer.wrap(bytes)
        buffer.put(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        buffer.putInt(ihdrLength)
        buffer.put(chunkType.toByteArray(Charsets.US_ASCII))
        buffer.putInt(width)
        buffer.putInt(height)
        return bytes
    }
}
