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
    private fun simpleHttpConnector(iconDataUrl: String? = null): CustomConnectorDefinition =
        CustomConnectorDefinition(
            id = "11111111-1111-4111-8111-111111111111",
            slug = "_billing",
            displayName = "Billing API",
            prefixTemplates = listOf("https://billing.example.com/v1"),
            authMode = CustomConnectorAuthMode.Manual,
            integrationManaged = false,
            managedStatus = null,
            updatedAt = Instant.parse("2026-12-14T00:00:00Z"),
            iconDataUrl = iconDataUrl,
            access = CustomConnectorAccess(CustomConnectorAccessMode.Private, owner = true),
            fields =
                listOf(
                    CustomConnectorField(
                        key = "secret",
                        label = "Secret",
                        kind = CustomConnectorFieldKind.Secret,
                        required = true,
                        description = "API credential",
                    ),
                ),
            headerInjections =
                listOf(
                    HeaderInjection(
                        name = "Authorization",
                        valueTemplate = "Bearer {{secrets.secret}}",
                    ),
                ),
        )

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
    fun advancedManualDefinitionIsPreservedLosslesslyUntilAuthModeChanges() {
        val advanced =
            simpleHttpConnector()
                .copy(
                    fields =
                        listOf(
                            CustomConnectorField(
                                "api_key",
                                "API Key",
                                CustomConnectorFieldKind.Secret,
                                true,
                                null,
                            ),
                            CustomConnectorField(
                                "tenant",
                                "Tenant",
                                CustomConnectorFieldKind.Variable,
                                false,
                                null,
                            ),
                        ),
                    headerInjections = listOf(HeaderInjection("X-Api-Key", "{{secrets.api_key}}")),
                    queryInjections =
                        listOf(CustomConnectorQueryInjection("tenant", "{{vars.tenant}}")),
                )
        assertTrue(advanced.hasAdvancedApiDefinition)

        val session = CustomConnectorEditorSession.forEdit(advanced)
        assertTrue(session.advancedApiPreserved)
        assertAllFalse(session.isDirty, session.canSubmit)

        session.displayName.setTextAndPlaceCursorAtEnd("Billing Renamed")
        assertAllTrue(session.isDirty, session.canSubmit)

        val preserved = session.buildWriteInput()
        assertEquals(advanced.fields, preserved.fields)
        assertEquals(advanced.headerInjections, preserved.headerInjections)
        assertEquals(advanced.queryInjections, preserved.queryInjections)

        session.selectAuthMode(CustomConnectorAuthMode.None)
        assertFalse(session.advancedApiPreserved)
        val switched = session.buildWriteInput()
        assertAllTrue(switched.fields.isEmpty(), switched.headerInjections.isEmpty())
        assertTrue(switched.queryInjections.isEmpty())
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
    fun oauthEditsValidateDistinctScopesAndRestoreTheConfirmedLists() {
        val original = oauthConnector()
        val session = CustomConnectorEditorSession.forEdit(original)
        assertFalse(session.isDirty)

        val scopes = List(100) { "reports.read.$it" }
        val latest =
            original.copy(
                prefixTemplates = listOf("https://reports.example.com"),
                oauthConfig = checkNotNull(original.oauthConfig).copy(scopes = scopes),
            )
        session.receiveConfirmed(latest)
        assertAllFalse(session.isDirty, session.canSubmit)

        val raw = scopes.joinToString("\t") + "  ${scopes.first()}"
        session.oauthScopesRaw.setTextAndPlaceCursorAtEnd("$raw extra")
        assertTrue(session.isDirty)
        assertFalse(session.canSubmit)
        session.oauthScopesRaw.setTextAndPlaceCursorAtEnd(raw)
        assertFalse(session.isDirty)

        // Formatting-only edits still protect the draft when the baseline changes.
        session.receiveConfirmed(original)
        assertEquals(raw, session.oauthScopesRaw.text.toString())
        assertTrue(session.canSubmit)

        session.prefixesRaw.setTextAndPlaceCursorAtEnd("  \n")
        assertFalse(session.canSubmit)
        session.prefixesRaw.setTextAndPlaceCursorAtEnd("https://other.example.com")
        assertTrue(session.canSubmit)
        session.oauthScopesRaw.setTextAndPlaceCursorAtEnd("x".repeat(257))
        assertFalse(session.canSubmit)
        session.oauthScopesRaw.setTextAndPlaceCursorAtEnd("read write")
        assertTrue(session.canSubmit)
        session.prefixesRaw.setTextAndPlaceCursorAtEnd(original.prefixTemplates.single())
        assertAllFalse(session.isDirty, session.canSubmit)
    }

    @Test
    fun iconUpdatesDistinguishUnchangedRemoveAndSetAndAdoptUntouchedConcurrentReadbacks() {
        val original = simpleHttpConnector(iconDataUrl = VALID_CUSTOM_CONNECTOR_PNG_DATA_URL)
        val session = CustomConnectorEditorSession.forEdit(original)
        assertEquals(CustomConnectorIconUpdate.Unchanged, session.buildWriteInput().iconUpdate)
        val initialRow = session.injections.single()

        // Identical refresh is a no-op and preserves live injection row / TextFieldState instances.
        assertTrue(session.receiveConfirmed(original))
        assertTrue(session.injections.single() === initialRow)

        // Untouched edit adopts newer confirmed baseline while preserving unchanged injection rows.
        val serverUpdated = original.copy(displayName = "Billing API Server")
        assertTrue(session.receiveConfirmed(serverUpdated))
        assertEquals("Billing API Server", session.displayName.text.toString())
        assertTrue(session.injections.single() === initialRow)
        assertFalse(session.isDirty)

        // Updating header injections on the server replaces untouched rows cleanly.
        val newHeaderInjections =
            listOf(
                HeaderInjection(name = "X-Api-Key", valueTemplate = "{{secrets.secret}}"),
            )
        val injectionsUpdated = serverUpdated.copy(headerInjections = newHeaderInjections)
        assertTrue(session.receiveConfirmed(injectionsUpdated))
        assertEquals("X-Api-Key", session.injections.single().nameState.text.toString())
        assertFalse(session.isDirty)

        // Dirty edit keeps user input while updating baseline comparison.
        session.setIcon(null)
        assertTrue(session.isDirty)
        assertEquals(CustomConnectorIconUpdate.Remove, session.buildWriteInput().iconUpdate)

        val concurrentRename = injectionsUpdated.copy(displayName = "Billing API Concurrent")
        assertTrue(session.receiveConfirmed(concurrentRename))
        assertEquals("Billing API Server", session.displayName.text.toString())
        assertNull(session.iconDataUrl)
        assertEquals("Billing API Concurrent", session.baseline?.displayName)

        session.setIcon(VALID_CUSTOM_CONNECTOR_PNG_DATA_URL)
        assertEquals(CustomConnectorIconUpdate.Unchanged, session.buildWriteInput().iconUpdate)
        session.setIcon("data:image/png;base64,other")
        val expectedSet = CustomConnectorIconUpdate.Set("data:image/png;base64,other")
        assertEquals(expectedSet, session.buildWriteInput().iconUpdate)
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

    @Test
    fun customConnectorMonogramMapsGoldenFnv1aBucketsAndFirstUnicodeLetter() {
        val vectors =
            listOf(
                "" to 1,
                "44444444-4444-4444-8444-444444444444" to 3,
                "internal-crm" to 5,
                "_example" to 0,
                "飞书自定义连接器" to 1,
                "a" to 0,
            )
        for ((id, expectedBucket) in vectors) {
            for (dark in listOf(false, true)) {
                val scheme = resolvePalette(OkouColorPalette.DEFAULT, dark = dark)
                assertEquals(
                    CustomConnectorMonogramColors(
                        container = OkouCategoricalPalette.colorForIndex(expectedBucket, dark),
                        content = OkouCategoricalPalette.foregroundColor(dark, scheme),
                    ),
                    customConnectorMonogramColors(id, dark = dark, colorScheme = scheme),
                )
            }
        }
        assertEquals("A", customConnectorMonogram("acme"))
        assertEquals("B", customConnectorMonogram("  _123 beta"))
        assertEquals("飞", customConnectorMonogram("飞书集成"))
        assertEquals("O", customConnectorMonogram("🚀 okou"))
        assertEquals("ß", customConnectorMonogram("ßeta"))
        assertEquals("E\u0301", customConnectorMonogram("1 e\u0301clair"))
        assertEquals("👩‍💻", customConnectorMonogram("👩‍💻🚀"))
        assertEquals("1", customConnectorMonogram("123-456"))
        assertEquals("?", customConnectorMonogram(""))
        assertEquals("?", customConnectorMonogram("   \t\n "))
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
