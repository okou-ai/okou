package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_IN_PROJECT
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.CustomNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationLinksTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val otherThreadId = "01a24a49-3810-796a-a869-67ff8a19c3ff"
    private val deviceId = "11111111-1111-4111-8111-111111111111"
    private val actionId = "22222222-2222-4222-8222-222222222222"
    private val actionContext =
        ConversationActionContext(threadId, orgId = "org_1", userId = "user_1")

    @Test
    fun canonicalConversationUrlsKeepTheirReadingTarget() {
        assertEquals(
            ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor("event+target", false)),
            conversationLink("/chats/$CHAT_IN_PROJECT?from=chat#event-event%2Btarget"),
        )
        assertEquals(
            ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor("run-id", true)),
            conversationLink("https://app.okou.ai/chats/$CHAT_IN_PROJECT/#run-run-id"),
        )
        assertEquals(
            ConversationLink.Chat(
                "abcdef01-2345-4abc-8def-abcdef012345",
                MessageLinkAnchor("MixedCase", false),
            ),
            conversationLink(
                "https://app.okou.ai/chats/ABCDEF01-2345-4ABC-8DEF-ABCDEF012345/#event-MixedCase",
            ),
        )
    }

    @Test
    fun onlyTrustedExactRoutesOpenInsideTheApp() {
        for (value in
            listOf(
                "https://app.okou.ai.example.org/chats/$CHAT_IN_PROJECT",
                "http://app.okou.ai/chats/$CHAT_IN_PROJECT",
                "https://app.okou.ai:8443/chats/$CHAT_IN_PROJECT",
                "https://app.okou.ai/chats/$CHAT_IN_PROJECT/settings",
            )) {
            assertEquals(ConversationLink.Web(value.toHttpUrl()), conversationLink(value))
        }
        for (value in
            listOf(
                "https://app.okou.ai/attachments/../chats/$CHAT_IN_PROJECT",
                "https://app.okou.ai/attachments/%2E./chats/$CHAT_IN_PROJECT",
                "https://app.okou.ai/parent/../artifacts/j0cekeay38.png",
                "https://app.okou.ai/parent/%2e%2E/api/web/file-url?file_id=file-1",
            )) {
            assertEquals(
                ConversationLink.Web(value.toHttpUrl(), hasParentTraversal = true),
                conversationLink(value),
            )
        }
        for (value in
            listOf(
                "//app.okou.ai/chats/$CHAT_IN_PROJECT",
                "https://user@app.okou.ai/chats/$CHAT_IN_PROJECT",
                "https://@app.okou.ai/chats/$CHAT_IN_PROJECT",
                "file:///sdcard/report.html",
                "intent://app.okou.ai",
                "https:app.okou.ai",
                "https://app.okou.ai/chats/invalid path",
                "https://app.okou.ai\\chats/$CHAT_IN_PROJECT",
            )) {
            assertNull(value, conversationLink(value))
        }
    }

    @Test
    fun previewPlatformChatLinksAndTrustedRelativeActionRoutesResolveCleanly() {
        for (origin in listOf("https://www.okou.ai", "https://pr-42-platform.vm6.ai")) {
            assertEquals(
                ConversationLink.Chat(CHAT_IN_PROJECT, null),
                conversationLink(
                    "$origin/chats/$CHAT_IN_PROJECT",
                    "https://app.okou.ai",
                    "https://api.okou.ai",
                ),
            )
        }
        val external = "https://example.org/a/../file?to=user@example.org#part"
        assertEquals(
            ConversationLink.Web(external.toHttpUrl(), hasParentTraversal = true),
            conversationLink(external),
        )
        assertEquals(
            ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor("run-1", true)),
            conversationLink("https://pr-42-app.vm7.ai/chats/$CHAT_IN_PROJECT#run-run-1"),
        )
        assertEquals(
            ConversationLink.Web("${BuildConfig.WEB_ORIGIN}/connectors/github/connect".toHttpUrl()),
            conversationLink("/connectors/github/connect"),
        )
        assertEquals(
            ConversationLink.Web(
                "${BuildConfig.WEB_ORIGIN}/?settings=billing&billingView=plans".toHttpUrl(),
            ),
            conversationLink("/?settings=billing&billingView=plans"),
        )
        assertNull(conversationLink("/etc/passwd"))
        assertNull(conversationLink("/connectors/../etc/passwd"))
        assertNull(conversationLink("/connectors/%2e%2E/etc/passwd"))
        assertNull(conversationLink("/artifacts/.%2e/j0cekeay38.png"))
    }

    @Test
    fun historicalRemoteAuthorizationRequestsStayUnavailableOnlyOnTrustedOrigins() {
        val shellPath = "/computer-use/shell/authorize/75000000-0000-4000-8000-000000000001"
        val computerUsePath =
            "/computer-use/authorize/vm0_computer_use_authorization_request_${"A".repeat(43)}"
        val callback = "?threadId=$CHAT_IN_PROJECT&callbackPrompt=Resume+%2B+check"
        val context = ConversationActionContext(CHAT_IN_PROJECT)
        for (path in listOf(shellPath, computerUsePath)) {
            for (value in
                listOf(
                    path,
                    "https://app.okou.ai$path$callback",
                    "https://pr-42-app.vm7.ai$path/$callback",
                    "$path?callbackPrompt=Continue",
                )) {
                assertEquals(
                    ConversationActionBlock.Unavailable(value, retiredRemoteAccess = true),
                    classifyConversationActionUrl(value, context),
                )
                assertNull(value, conversationLink(value))
            }
            val external = "https://app.okou.ai.example.org$path$callback"
            assertNull(classifyConversationActionUrl(external, context))
            assertEquals(ConversationLink.Web(external.toHttpUrl()), conversationLink(external))
        }
        val malformed = "/computer-use/authorize/invalid-authorization"
        assertEquals(
            ConversationActionBlock.Unavailable(malformed, retiredRemoteAccess = true),
            classifyConversationActionUrl(malformed, context),
        )
        assertNull(conversationLink(malformed))
        assertNull(conversationLink("/computer-use/authorize/../etc/passwd"))
        val traversed = "https://app.okou.ai/foo/../computer-use/authorize/token"
        assertNull(classifyConversationActionUrl(traversed, context))
        assertNull(conversationLink(traversed))
    }

    @Test
    fun remoteDeviceApprovalChatUrlDoesNotMisrouteAsPlainChatJump() {
        val queries =
            listOf(
                "remoteConnectionApproval=$deviceId&actionId=$actionId&reason=Build",
                "remoteConnectionApproval=$deviceId&remoteService=exec&actionId=$actionId&reason=Build",
                "remoteDeviceApproval=$deviceId&actionId=$actionId&reason=Build",
            )
        for (query in queries) {
            for (slash in listOf("", "/")) {
                val approval = "/chats/$CHAT_IN_PROJECT$slash?$query"
                assertEquals(
                    ConversationLink.Web("${BuildConfig.WEB_ORIGIN}$approval".toHttpUrl()),
                    conversationLink(approval),
                )
            }
        }
        assertNull(
            ChatResourceOrigin.External("slack", "/connectors/github/connect", null).sourceLink(),
        )
        assertNull(
            ChatResourceOrigin.External("slack", "/artifacts/artifacts2.md", null).sourceLink(),
        )
        assertEquals(
            ConversationLink.Web("https://slack.com/archives/C1/p1".toHttpUrl()),
            ChatResourceOrigin.External("slack", "https://slack.com/archives/C1/p1", null)
                .sourceLink(),
        )
    }

    @Test
    fun gmailAttachmentChatUrlDoesNotMisrouteAsPlainChatJump() {
        for (value in
            listOf(
                "/chats/$CHAT_IN_PROJECT#gmail-attachment",
                "https://app.okou.ai/chats/$CHAT_IN_PROJECT#gmail-attachment",
                "https://pr-42-app.vm7.ai/chats/$CHAT_IN_PROJECT#gmail-attachment",
                "/chats/$CHAT_IN_PROJECT/#gmail-attachment",
                "/chats/$CHAT_IN_PROJECT?from=chat#gmail-attachment",
            )) {
            val expected = if (value.startsWith("/")) "${BuildConfig.WEB_ORIGIN}$value" else value
            assertEquals(value, ConversationLink.Web(expected.toHttpUrl()), conversationLink(value))
        }
        assertEquals(
            ConversationLink.Chat(CHAT_IN_PROJECT, null),
            conversationLink("/chats/$CHAT_IN_PROJECT"),
        )
        assertEquals(
            ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor("evt-1", false)),
            conversationLink("/chats/$CHAT_IN_PROJECT#event-evt-1"),
        )
        assertEquals(
            ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor("run-1", true)),
            conversationLink("/chats/$CHAT_IN_PROJECT#run-run-1"),
        )
    }

    @Test
    fun onlyTrustedCurrentThreadBrowserPathsBecomeCards() {
        val context = ConversationActionContext(threadId)
        for (value in
            listOf(
                "/browsers/$threadId",
                "/browsers/${threadId.uppercase()}/",
                "https://app.okou.ai/browsers/$threadId?mode=view#screen",
            )) {
            assertEquals(
                ConversationActionBlock.BrowserSession(value, threadId),
                classifyConversationActionUrl(value, context),
            )
        }
        for (value in
            listOf(
                "/browsers/not-a-chat",
                "/browsers/$otherThreadId",
                "/browsers/$threadId/extra",
                "https://example.org/browsers/$threadId",
                "https://app.okou.ai.evil.test/browsers/$threadId",
            )) {
            assertNull(value, classifyConversationActionUrl(value, context))
        }
    }

    @Test
    fun browserSessionChangesMergeAcrossThreads() {
        assertEquals(
            setOf(threadId, deviceId),
            (ChatChanges(browserSessionThreads = setOf(threadId)) +
                    ChatChanges(browserSessionThreads = setOf(deviceId)))
                .browserSessionThreads,
        )
    }

    @Test
    fun existingConnectorLinksKeepTheirOriginalFollowupIds() {
        val connectorId = "33333333-3333-4333-8333-333333333333"
        val requestId = "44444444-4444-4444-8444-444444444444"

        fun id(url: String): String {
            val block =
                classifyConversationActionUrl(url, actionContext)
                    as ConversationActionBlock.Connector
            return connectorConversationId(block, "assistant-message")
        }

        assertEquals(
            "b55ed52e-15cf-3949-b883-dc14c793a6c6",
            id("/connectors/github/connect?threadId=$threadId&callbackPrompt=Continue"),
        )
        assertEquals(
            "9c9f3d0d-d017-3a59-b1b1-09c2cff8185a",
            id("/connectors/_my-conn/connect?threadId=$threadId"),
        )
        assertEquals(
            "245855f0-622f-3aa3-8637-40c88bf352e6",
            id("/connectors/custom:$connectorId/reconnect/$deviceId?threadId=$threadId"),
        )
        assertEquals(
            requestId,
            id(
                "/connectors/accounts/$deviceId/member-approval?kind=builtin&connectorSlug=github&requestId=$requestId&threadId=$threadId&callbackPrompt=Continue",
            ),
        )
        assertEquals(
            "50544bfd-b483-3557-97cc-55759d0e2654",
            id(
                "/connectors/permissions?ref=github&permission=read&orgId=org_1&userId=user_1&threadId=$threadId&callbackPrompt=Check+tax+%2B+fees&method=GET&path=%2Ffiles&reason=Review",
            ),
        )
        assertEquals(
            "00a20389-7e1d-3100-ae91-07b6c7629195",
            id(
                "/connectors/permissions/batch?items=%5B%7B%22connectorSlug%22:%22github%22,+%22permission%22:%22repo:read%22%7D%5D&action=allow&orgId=org_1&userId=user_1",
            ),
        )
    }

    @Test
    fun currentChatRequestsPreservePurposeAndStableDistinctIds() {
        val context = ConversationActionContext(bankingRequest.threadId)
        assertEquals(bankingBlock, classifyConversationActionUrl(bankingBlock.originalUrl, context))
        val key = BankingCardKey.forCard(bankingRequest, "message", bankingBlock.originalUrl)
        assertEquals(
            key,
            BankingCardKey.forCard(bankingRequest, "message", bankingBlock.originalUrl),
        )
        assertNotEquals(key.clientEventId, key.sortEventId)
        assertNotEquals(
            key,
            BankingCardKey.forCard(bankingRequest, "other-message", bankingBlock.originalUrl),
        )
        assertEquals(3, UUID.fromString(key.clientEventId).version())
        assertEquals(
            bankingBlock,
            classifyConversationActionUrl(
                bankingBlock.originalUrl,
                ConversationActionContext(bankingRequest.threadId.uppercase()),
            ),
        )
        assertEquals(ChatChanges(bankingAccess = true), chatChanges("bankingAccessChanged"))
        assertTrue((ChatChanges(bankingAccess = true) + ChatChanges(list = true)).bankingAccess)
    }

    @Test
    fun streamingPartialBankingLinksWaitForATerminatingBoundary() {
        val url = bankingBlock.originalUrl
        fun bareLinks(source: String): List<BareConversationLink> = buildList {
            parseConversationMarkdownWithLinks(source)
                .accept(
                    object : AbstractVisitor() {
                        override fun visit(customNode: CustomNode) {
                            if (customNode is BareConversationLink) add(customNode)
                            visitChildren(customNode)
                        }
                    },
                )
        }
        assertFalse(bareLinks("Approve at $url").single().terminated)
        assertTrue(bareLinks("Approve at $url ").single().terminated)
        assertTrue(bareLinks("| Action |\n| --- |\n| $url |").single().terminated)
    }

    @Test
    fun ambiguousAndCrossThreadClaimsAreUnavailable() {
        val url = bankingBlock.originalUrl
        val context = ConversationActionContext(bankingRequest.threadId)
        for (invalid in
            listOf(
                "$url&reason=other",
                "$url&threadId=${bankingRequest.threadId}",
                "$url&callbackPrompt=Other",
                "$url#fragment",
                "$url&reason=%ZZ",
                url.replace(bankingRequest.threadId, BANK_ACCOUNT),
            )) {
            assertTrue(
                invalid,
                classifyConversationActionUrl(invalid, context)
                    is ConversationActionBlock.Unavailable,
            )
        }
    }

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
            classifyConversationActionUrl(link, actionContext)
                as ConversationActionBlock.RemoteDevice
        assertEquals(listOf("Build", "Preview"), card.request.batch?.items?.map { it.reason })
        for (invalid in
            listOf(
                url("[$control,$control]"),
                url("[$network]", otherThreadId),
                url("[$network]".replace("forward", "exec")),
            )) {
            assertEquals(
                ConversationActionBlock.Unavailable(invalid),
                classifyConversationActionUrl(invalid, actionContext),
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
                classifyConversationActionUrl(url, actionContext),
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
                classifyConversationActionUrl(invalid, actionContext),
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
                classifyConversationActionUrl(url, actionContext),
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
                classifyConversationActionUrl(invalid, actionContext),
            )
        }
    }

    @Test
    fun untrustedOriginsAreNotClassifiedAsRemoteDeviceCards() {
        val url =
            "https://evil.example.org/chats/$threadId?remoteConnectionApproval=$deviceId&remoteService=exec&actionId=$actionId&reason=Build"
        assertNull(classifyConversationActionUrl(url, actionContext))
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
            classifyConversationActionUrl(relative, actionContext)
                as ConversationActionBlock.RemoteDevice
        assertEquals(listOf("Build"), card.request.batch?.items?.map { it.reason })
        assertEquals(
            ConversationActionBlock.Unavailable("/remote/permissions/batch"),
            classifyConversationActionUrl("/remote/permissions/batch", actionContext),
        )
    }
}
