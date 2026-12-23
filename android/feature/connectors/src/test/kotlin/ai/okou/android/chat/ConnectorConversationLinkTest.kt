package ai.okou.android.chat

import ai.okou.android.connectors.PermissionDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorConversationLinkTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"

    @Test
    fun permissionBatchValidatesUrlBytesUtf8QueryAndOriginalRows() {
        val origin = "https://app.okou.ai"
        val base =
            "/connectors/permissions/batch?action=allow&orgId=org_1&userId=user_1&threadId=$threadId"
        val item = """{"connectorSlug":"github","permission":"read"}"""
        fun batch(items: String) =
            "$base&items=${java.net.URLEncoder.encode(items, "UTF-8")}&callbackPrompt=Go"
        val valid = batch("[$item]")
        fun classify(url: String): ConnectorConversationLink? =
            classifyConnectorConversationLink(
                url,
                checkNotNull(TrustedPlatformUrls.parseTrustedPlatformUrl(url, webOrigin = origin)),
                origin,
                threadId,
                orgId = "org_1",
                userId = "user_1",
            )
        fun assertBatch(url: String): ConnectorConversationRequest {
            val request = classify(url) as ConnectorConversationRequest
            assertEquals(
                ConnectorConversationAction.Permissions(
                    listOf(Permission("github", "read")),
                    allow = true,
                    duration = PermissionDuration.Hour,
                    batch = true,
                ),
                request.action,
            )
            return request
        }

        fun assertByteLimit(atLimit: String, prefix: String = "") {
            val overLimit = "${atLimit}a"
            assertEquals(8192, "$prefix$atLimit".encodeToByteArray().size)
            assertEquals(8193, "$prefix$overLimit".encodeToByteArray().size)
            assertBatch(atLimit)
            assertTrue(classify(overLimit) is ConnectorConversationLink.Unavailable)
        }

        // The default port disappears on resolution, so only the raw URL exceeds the limit.
        assertByteLimit("$origin:443$valid".padEnd(8192, 'a'))
        // Only the resolved URL includes the origin.
        assertByteLimit(valid.padEnd(8192 - origin.length, 'a'), prefix = origin)

        assertEquals("Go✓", assertBatch("$valid%E2%9C%93").prompt)
        val malformedDuplicate = """{"connectorSlug":"github","permission":"read","extra":1}"""
        val invalidBatchUrls =
            listOf(
                "$valid%E2%9C%FF",
                "$valid&foo=bar",
                // Validate the original rows and count before deduplicating.
                batch("[$item,$malformedDuplicate]"),
                batch(List(21) { item }.joinToString(",", "[", "]")),
                "$valid&expiresIn=30d",
                "$valid#frag",
            )
        for (url in invalidBatchUrls) assertEquals(
            url,
            ConnectorConversationLink.Unavailable,
            classify(url),
        )
    }
}
