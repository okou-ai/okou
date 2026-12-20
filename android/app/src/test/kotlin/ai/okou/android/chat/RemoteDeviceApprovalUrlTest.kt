package ai.okou.android.chat

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.CustomNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteDeviceApprovalUrlTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val otherThreadId = "01a24a49-3810-796a-a869-67ff8a19c3ff"
    private val deviceId = "11111111-1111-4111-8111-111111111111"
    private val actionId = "22222222-2222-4222-8222-222222222222"
    private val context = ConversationActionContext(threadId, orgId = "org_1", userId = "user_1")

    @Test
    fun batchBindsBothServicesToThisThreadAndRejectsDuplicateOrWidenedScopes() {
        val control =
            """{"deviceId":"$deviceId","service":"control","reason":"Build","operations":["exec"]}"""
        val network =
            """{"deviceId":"$deviceId","service":"network","reason":"Preview","operations":["forward"]}"""
        fun url(items: String, thread: String = threadId) =
            "https://app.okou.ai/remote/permissions/batch"
                .toHttpUrl()
                .newBuilder()
                .addQueryParameter("threadId", thread)
                .addQueryParameter("actionId", actionId)
                .addQueryParameter("callbackPrompt", "Resume")
                .addQueryParameter("items", items)
                .build()
                .toString()
        val link = url("[$control,$network]")
        val card =
            classifyConversationActionUrl(link, context) as ConversationActionBlock.RemoteDevice
        assertEquals(listOf("Build", "Preview"), card.request.batch?.items?.map { it.reason })
        for (invalid in
            listOf(
                url("[$control,$control]"),
                url("[$network]", otherThreadId),
                url("[$network]".replace("forward", "exec")),
            )) {
            assertEquals(
                ConversationActionBlock.Unavailable(invalid),
                classifyConversationActionUrl(invalid, context),
            )
        }
    }

    @Test
    fun connectionApprovalSupportsScopedAndLegacyServicesAndNormalizesIds() {
        val cases =
            listOf(
                "control" to RemoteDeviceService.CONTROL,
                "network" to RemoteDeviceService.NETWORK,
                "exec" to RemoteDeviceService.EXEC,
                "fs" to RemoteDeviceService.FS,
                "forward" to RemoteDeviceService.FORWARD,
                "desktop" to RemoteDeviceService.DESKTOP,
                "resources" to RemoteDeviceService.RESOURCES,
            )
        for ((param, expected) in cases) {
            val url =
                "https://app.okou.ai/chats/${threadId.uppercase()}?remoteConnectionApproval=${deviceId.uppercase()}&remoteService=$param&actionId=${actionId.uppercase()}&reason=Check+logs&threadId=$threadId&callbackPrompt=Resume+%2B+report"
            assertEquals(
                ConversationActionBlock.RemoteDevice(
                    url,
                    RemoteDeviceRequest(
                        threadId = threadId,
                        deviceId = deviceId,
                        actionId = actionId,
                        reason = "Check logs",
                        callbackPrompt = "Resume + report",
                        service = expected,
                    ),
                ),
                classifyConversationActionUrl(url, context),
            )
            assertTrue(conversationLink(url) is ConversationLink.Web)
        }
    }

    @Test
    fun invalidRemoteServiceValuesAreRejectedAsUnavailable() {
        val base =
            "/chats/$threadId?remoteConnectionApproval=$deviceId&actionId=$actionId&reason=Build"
        for (invalid in
            listOf(
                "$base&remoteService=",
                "$base&remoteService",
                "$base&remoteService=ssh",
                "$base&remoteService=vnc",
                "$base&remoteService=mac",
                "$base&remoteService=EXEC",
                "$base&remoteService=+exec",
                "$base&remoteService=exec&remoteService=fs",
            )) {
            assertEquals(
                "Expected unavailable for: $invalid",
                ConversationActionBlock.Unavailable(invalid),
                classifyConversationActionUrl(invalid, context),
            )
        }
    }

    @Test
    fun historicalRemoteDeviceApprovalLinksAreUnavailableAndNeverPlainChatJumps() {
        val legacy =
            "/chats/$threadId?remoteDeviceApproval=$deviceId&actionId=$actionId&reason=Build"
        val legacyWithCallback = "$legacy&threadId=$threadId&callbackPrompt=Continue"
        val mixed =
            "/chats/$threadId?remoteConnectionApproval=$deviceId&remoteDeviceApproval=$deviceId&actionId=$actionId&reason=Build"
        for (url in listOf(legacy, legacyWithCallback, mixed)) {
            assertEquals(
                ConversationActionBlock.Unavailable(url),
                classifyConversationActionUrl(url, context),
            )
            assertTrue(isRemoteDeviceApprovalUrl("https://app.okou.ai$url".toHttpUrl()))
            assertTrue(conversationLink(url) is ConversationLink.Web)
        }
        assertFalse(isRemoteDeviceApprovalUrl("https://app.okou.ai/chats/$threadId".toHttpUrl()))
    }

    @Test
    fun malformedParametersAndCrossChatClaimsBecomeUnavailable() {
        val overlongReason = "a".repeat(501)
        for (invalid in
            listOf(
                "/chats/$threadId?remoteConnectionApproval=not-a-uuid&actionId=$actionId&reason=Build",
                "/chats/$threadId?remoteConnectionApproval=$deviceId&actionId=not-a-uuid&reason=Build",
                "/chats/$threadId?remoteConnectionApproval=$deviceId&reason=Build",
                "/chats/$threadId?remoteConnectionApproval=$deviceId&actionId=$actionId&reason=$overlongReason",
                "/chats/$otherThreadId?remoteConnectionApproval=$deviceId&remoteService=exec&actionId=$actionId&reason=Build",
                "/chats/$threadId?remoteConnectionApproval=$deviceId&remoteService=fs&actionId=$actionId&reason=Build&threadId=$otherThreadId&callbackPrompt=Continue",
                "/chats/$threadId?remoteConnectionApproval=$deviceId&remoteConnectionApproval=$deviceId&actionId=$actionId&reason=Build",
            )) {
            assertEquals(
                "Expected unavailable for: $invalid",
                ConversationActionBlock.Unavailable(invalid),
                classifyConversationActionUrl(invalid, context),
            )
        }
    }

    @Test
    fun untrustedOriginsAreNotClassifiedAsRemoteDeviceCards() {
        val url =
            "https://evil.example.org/chats/$threadId?remoteConnectionApproval=$deviceId&remoteService=exec&actionId=$actionId&reason=Build"
        assertNull(classifyConversationActionUrl(url, context))
    }

    @Test
    fun bareRelativeRemoteBatchUrlsAreHintedScannedAndPromoted() {
        val control =
            """{"deviceId":"$deviceId","service":"control","reason":"Build","operations":["exec"]}"""
        val absolute =
            "https://app.okou.ai/remote/permissions/batch"
                .toHttpUrl()
                .newBuilder()
                .addQueryParameter("threadId", threadId)
                .addQueryParameter("actionId", actionId)
                .addQueryParameter("callbackPrompt", "Resume")
                .addQueryParameter("items", "[$control]")
                .build()
        val relative = "${absolute.encodedPath}?${absolute.encodedQuery}"
        assertTrue(TrustedPlatformUrls.isTrustedPlatformRelativePath(relative))
        assertTrue(mayContainUrlCandidate("Approve $relative"))

        val bareLinks = buildList {
            parseConversationMarkdownWithLinks("Approve $relative ")
                .accept(
                    object : AbstractVisitor() {
                        override fun visit(customNode: CustomNode) {
                            if (customNode is BareConversationLink) add(customNode)
                            visitChildren(customNode)
                        }
                    },
                )
        }
        assertEquals(listOf(relative), bareLinks.map { it.destination })
        val card =
            classifyConversationActionUrl(relative, context) as ConversationActionBlock.RemoteDevice
        assertEquals(listOf("Build"), card.request.batch?.items?.map { it.reason })
        assertEquals(
            ConversationActionBlock.Unavailable("/remote/permissions/batch"),
            classifyConversationActionUrl("/remote/permissions/batch", context),
        )
    }
}
