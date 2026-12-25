package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_IN_PROJECT
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

internal class ConversationLinksTest : ConversationLinkFixture() {
    private val control =
        """{"deviceId":"$deviceId","service":"control","reason":"Build","operations":["exec"]}"""

    private fun assertChat(url: String, anchor: MessageLinkAnchor? = null) =
        assertEquals(url, ConversationLink.Chat(CHAT_IN_PROJECT, anchor), conversationLink(url))

    private fun assertWebPath(path: String) {
        val target = "${BuildConfig.WEB_ORIGIN}$path".toHttpUrl()
        assertEquals(path, ConversationLink.Web(target), conversationLink(path))
    }

    private fun remoteBatchUrl(
        items: String,
        thread: String = threadId,
        callbackPrompt: String = "Resume",
    ) =
        "https://app.okou.ai/remote/permissions/batch"
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("threadId", thread)
            .addQueryParameter("actionId", actionId)
            .addQueryParameter("callbackPrompt", callbackPrompt)
            .addQueryParameter("items", items)
            .build()

    private fun remoteApprovalUrl(
        reason: String,
        service: String = "control",
        pathThread: String = threadId,
        callbackThread: String = threadId,
        callbackPrompt: String = "Continue",
    ): String =
        "https://app.okou.ai/chats/$pathThread"
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("remoteConnectionApproval", deviceId)
            .addQueryParameter("remoteService", service)
            .addQueryParameter("actionId", actionId)
            .addQueryParameter("reason", reason)
            .addQueryParameter("threadId", callbackThread)
            .addQueryParameter("callbackPrompt", callbackPrompt)
            .build()
            .toString()

    private fun batchItem(service: String, reason: String, ops: String) =
        """{"deviceId":"$deviceId","service":"$service","reason":"$reason","operations":[$ops]}"""

    @Test
    fun canonicalConversationUrlsKeepTheirReadingTarget() {
        assertChat(
            "/chats/$CHAT_IN_PROJECT?from=chat#event-event%2Btarget",
            MessageLinkAnchor("event+target", false),
        )
        assertChat(
            "https://app.okou.ai/chats/$CHAT_IN_PROJECT/#run-run-id",
            MessageLinkAnchor("run-id", true),
        )
        val messageLinkAnchor = MessageLinkAnchor("MixedCase", false)
        assertEquals(
            ConversationLink.Chat("abcdef01-2345-4abc-8def-abcdef012345", messageLinkAnchor),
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
            val expectedWeb = ConversationLink.Web(value.toHttpUrl(), hasParentTraversal = true)
            assertEquals(expectedWeb, conversationLink(value))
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
        for (origin in listOf("https://www.okou.ai", "https://pr-42-platform.vm7.ai")) {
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
        val expectedWeb = ConversationLink.Web(external.toHttpUrl(), hasParentTraversal = true)
        assertEquals(expectedWeb, conversationLink(external))
        assertChat(
            "https://pr-42-app.vm7.ai/chats/$CHAT_IN_PROJECT#run-run-1",
            MessageLinkAnchor("run-1", true),
        )
        assertWebPath("/connectors/github/connect")
        assertWebPath("/?settings=billing&billingView=plans")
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
        fun assertRetired(url: String) {
            val retired = ConversationActionBlock.Unavailable(url, retiredRemoteAccess = true)
            assertEquals(retired, classifyConversationActionUrl(url, context))
        }
        for (path in listOf(shellPath, computerUsePath)) {
            for (value in
                listOf(
                    path,
                    "https://app.okou.ai$path$callback",
                    "https://pr-42-app.vm7.ai$path/$callback",
                    "$path?threadId=$otherThreadId&callbackPrompt=Resume",
                    "$path?callbackPrompt=Continue",
                )) {
                assertRetired(value)
                assertNull(value, conversationLink(value))
            }
            val external = "https://app.okou.ai.example.org$path$callback"
            assertNull(classifyConversationActionUrl(external, context))
            assertEquals(ConversationLink.Web(external.toHttpUrl()), conversationLink(external))
        }
        val malformed = "/computer-use/authorize/invalid-authorization"
        assertRetired(malformed)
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
            for (slash in listOf("", "/")) assertWebPath("/chats/$CHAT_IN_PROJECT$slash?$query")
        }
        for (path in listOf("/connectors/github/connect", "/artifacts/artifacts2.md")) {
            assertNull(path, ChatResourceOrigin.External("slack", path, null).sourceLink())
        }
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
        assertChat("/chats/$CHAT_IN_PROJECT")
        assertChat("/chats/$CHAT_IN_PROJECT#event-evt-1", MessageLinkAnchor("evt-1", false))
        assertChat("/chats/$CHAT_IN_PROJECT#run-run-1", MessageLinkAnchor("run-1", true))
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
            val expectedBrowserSession = ConversationActionBlock.BrowserSession(value, threadId)
            assertEquals(expectedBrowserSession, classifyConversationActionUrl(value, context))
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
    fun existingConnectorLinksKeepTheirOriginalFollowupIds() {
        fun check(expected: String, url: String) {
            val block = action(url) as ConversationActionBlock.Connector
            assertEquals(url, expected, connectorConversationId(block, "assistant-message"))
        }
        check("b55ed52e-15cf-3949-b883-dc14c793a6c6", authorizeUrl)
        check("9c9f3d0d-d017-3a59-b1b1-09c2cff8185a", customConnectUrl)
        check("245855f0-622f-3aa3-8637-40c88bf352e6", reconnectUrl)
        check(
            requestId,
            "/connectors/accounts/$deviceId/member-approval?kind=builtin&connectorSlug=github&requestId=$requestId&threadId=$threadId&callbackPrompt=Continue",
        )
        check("50544bfd-b483-3557-97cc-55759d0e2654", permissionsUrl)
        check(
            "00a20389-7e1d-3100-ae91-07b6c7629195",
            "/connectors/permissions/batch?items=%5B%7B%22connectorSlug%22:%22github%22,+%22permission%22:%22repo:read%22%7D%5D&action=allow&orgId=org_1&userId=user_1",
        )
    }

    @Test
    fun currentChatRequestsPreservePurposeAndStableDistinctIds() {
        val context = ConversationActionContext(bankingRequest.threadId)
        assertEquals(bankingBlock, classifyConversationActionUrl(bankingBlock.originalUrl, context))
        val key = BankingCardKey.forCard(bankingRequest, "message", bankingBlock.originalUrl)
        val actual = BankingCardKey.forCard(bankingRequest, "message", bankingBlock.originalUrl)
        assertEquals(key, actual)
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
    }

    @Test
    fun streamingPartialBankingLinksWaitForATerminatingBoundary() {
        val url = bankingBlock.originalUrl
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
        val network =
            """{"deviceId":"$deviceId","service":"network","reason":"Preview","operations":["forward"]}"""
        val link = remoteBatchUrl("[$control,$network]").toString()
        val card = action(link) as ConversationActionBlock.RemoteDevice
        assertEquals(listOf("Build", "Preview"), card.request.batch?.items?.map { it.reason })
        for (invalid in
            listOf(
                remoteBatchUrl("[$control,$control]").toString(),
                remoteBatchUrl("[$network]", otherThreadId).toString(),
                remoteBatchUrl("[$network]".replace("forward", "exec")).toString(),
            )) {
            assertUnavailable(invalid)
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
            assertRemoteRequest(
                url,
                RemoteDeviceRequest(
                    threadId,
                    deviceId,
                    actionId,
                    "Check logs",
                    "Resume + report",
                    expected,
                ),
            )
            assertTrue(conversationLink(url) is ConversationLink.Web)
        }
    }

    @Test
    fun invalidRemoteServicesHistoricalApprovalsAndMalformedClaimsBecomeUnavailable() {
        val base =
            "/chats/$threadId?remoteConnectionApproval=$deviceId&actionId=$actionId&reason=Build"
        val legacy =
            "/chats/$threadId?remoteDeviceApproval=$deviceId&actionId=$actionId&reason=Build"
        val legacyWithCallback = "$legacy&threadId=$threadId&callbackPrompt=Continue"
        val mixed =
            "/chats/$threadId?remoteConnectionApproval=$deviceId&remoteDeviceApproval=$deviceId&actionId=$actionId&reason=Build"
        for (url in listOf(legacy, legacyWithCallback, mixed)) {
            assertUnavailable(url)
            assertTrue(isRemoteDeviceApprovalUrl("https://app.okou.ai$url".toHttpUrl()))
            assertTrue(conversationLink(url) is ConversationLink.Web)
        }
        assertFalse(isRemoteDeviceApprovalUrl("https://app.okou.ai/chats/$threadId".toHttpUrl()))

        val overlongReason = "a".repeat(501)
        for (invalid in
            listOf(
                "$base&remoteService=",
                "$base&remoteService",
                "$base&remoteService=vnc",
                "$base&remoteService=mac",
                "$base&remoteService=EXEC",
                "$base&remoteService=+exec",
                "$base&remoteService=exec&remoteService=fs",
                "/chats/$threadId?remoteConnectionApproval=not-a-uuid&actionId=$actionId&reason=Build",
                "/chats/$threadId?remoteConnectionApproval=$deviceId&actionId=not-a-uuid&reason=Build",
                "/chats/$threadId?remoteConnectionApproval=$deviceId&reason=Build",
                "/chats/$threadId?remoteConnectionApproval=$deviceId&actionId=$actionId&reason=$overlongReason",
                "/chats/$otherThreadId?remoteConnectionApproval=$deviceId&remoteService=exec&actionId=$actionId&reason=Build",
                "/chats/$threadId?remoteConnectionApproval=$deviceId&remoteService=fs&actionId=$actionId&reason=Build&threadId=$otherThreadId&callbackPrompt=Continue",
                "/chats/$threadId?remoteConnectionApproval=$deviceId&remoteConnectionApproval=$deviceId&actionId=$actionId&reason=Build",
            )) {
            assertUnavailable(invalid)
        }
    }

    @Test
    fun bareRelativeRemoteBatchUrlsAreHintedScannedAndPromoted() {
        val absolute = remoteBatchUrl("[$control]")
        val relative = "${absolute.encodedPath}?${absolute.encodedQuery}"
        assertTrue(TrustedPlatformUrls.isTrustedPlatformRelativePath(relative))
        assertTrue(mayContainUrlCandidate("Approve $relative"))

        assertEquals(listOf(relative), bareLinks("Approve $relative ").map { it.destination })
        val card = action(relative) as ConversationActionBlock.RemoteDevice
        assertEquals(listOf("Build"), card.request.batch?.items?.map { it.reason })
        assertUnavailable("/remote/permissions/batch")
    }

    @Test
    fun singleRemoteApprovalCountsReasonsInUnicodeCodePoints() {
        val exactAscii = "a".repeat(500)
        val exactSupplementary = "a".repeat(499) + "🚀"
        val overLimit = "a".repeat(500) + "🚀"
        assertEquals(501, exactSupplementary.length)
        assertEquals(500, exactSupplementary.codePointCount(0, exactSupplementary.length))

        for ((rawReason, expectedReason) in
            listOf(
                exactAscii to exactAscii,
                exactSupplementary to exactSupplementary,
                " $exactSupplementary " to exactSupplementary,
            )) {
            val url = remoteApprovalUrl(rawReason)
            assertRemoteRequest(
                url,
                RemoteDeviceRequest(
                    threadId,
                    deviceId,
                    actionId,
                    expectedReason,
                    "Continue",
                    RemoteDeviceService.CONTROL,
                ),
            )
        }

        assertUnavailable(
            listOf(
                remoteApprovalUrl(overLimit),
                remoteApprovalUrl(""),
                remoteApprovalUrl("   "),
                remoteApprovalUrl(exactSupplementary, pathThread = otherThreadId),
                remoteApprovalUrl(exactSupplementary, callbackThread = otherThreadId),
                remoteApprovalUrl(exactSupplementary, callbackPrompt = "   "),
                remoteApprovalUrl(exactSupplementary, service = "invalid"),
            ),
        )
    }

    @Test
    fun batchRemoteApprovalCountsReasonsInUnicodeCodePointsWithinUrlByteLimit() {
        val exactAscii = "a".repeat(500)
        val exactSupplementary = "a".repeat(499) + "🚀"
        val overLimit = "a".repeat(500) + "🚀"
        val network = batchItem("network", "Preview", "\"forward\"")
        val supplementaryControl = batchItem("control", exactSupplementary, "\"exec\",\"fs\"")
        val supplementaryEncoded = "[$supplementaryControl,$network]"
        val supplementaryUrl =
            remoteBatchUrl(supplementaryEncoded, callbackPrompt = "Continue").toString()
        assertTrue(supplementaryUrl.toByteArray().size <= 8192)
        assertRemoteRequest(
            supplementaryUrl,
            RemoteDeviceRequest(
                threadId,
                deviceId,
                actionId,
                exactSupplementary,
                "Continue",
                RemoteDeviceService.CONTROL,
                RemoteBatch(
                    supplementaryEncoded,
                    listOf(
                        RemoteBatchItem(
                            deviceId,
                            RemoteDeviceService.CONTROL,
                            exactSupplementary,
                            listOf(RemoteDeviceService.EXEC, RemoteDeviceService.FS),
                        ),
                        RemoteBatchItem(
                            deviceId,
                            RemoteDeviceService.NETWORK,
                            "Preview",
                            listOf(RemoteDeviceService.FORWARD),
                        ),
                    ),
                ),
            ),
        )

        val asciiControl = batchItem("control", exactAscii, "\"exec\"")
        val asciiEncoded = "[$asciiControl,$network]"
        val asciiUrl = remoteBatchUrl(asciiEncoded, callbackPrompt = "Continue").toString()
        val asciiCard = action(asciiUrl) as ConversationActionBlock.RemoteDevice
        assertEquals(exactAscii, asciiCard.request.reason)
        assertEquals(asciiEncoded, asciiCard.request.batch?.encoded)
        assertEquals(
            listOf(exactAscii, "Preview"),
            asciiCard.request.batch?.items?.map { it.reason },
        )

        val emojiReason = "🚀".repeat(500)
        val emojiControl = batchItem("control", emojiReason, "\"exec\"")
        val emojiNetwork = batchItem("network", emojiReason, "\"forward\"")
        val singleEmojiEncoded = "[$emojiControl]"
        val singleEmojiUrl =
            remoteBatchUrl(singleEmojiEncoded, callbackPrompt = "Continue").toString()
        assertTrue(singleEmojiUrl.toByteArray().size <= 8192)
        val singleEmojiCard = action(singleEmojiUrl) as ConversationActionBlock.RemoteDevice
        assertEquals(emojiReason, singleEmojiCard.request.reason)
        assertEquals(singleEmojiEncoded, singleEmojiCard.request.batch?.encoded)

        val oversizedEncoded = "[$emojiControl,$emojiNetwork]"
        val oversizedUrl = remoteBatchUrl(oversizedEncoded, callbackPrompt = "Continue").toString()
        assertTrue(oversizedUrl.toByteArray().size > 8192)

        val overLimitControl = batchItem("control", overLimit, "\"exec\"")
        val overLimitNetwork = batchItem("network", overLimit, "\"forward\"")
        val emptyControl = batchItem("control", "", "\"exec\"")
        val blankControl = batchItem("control", "   ", "\"exec\"")
        val badScopeControl = batchItem("control", exactSupplementary, "\"forward\"")
        assertUnavailable(
            listOf(
                remoteBatchUrl("[$overLimitControl,$network]").toString(),
                remoteBatchUrl("[$control,$overLimitNetwork]").toString(),
                remoteBatchUrl("[$emptyControl,$network]").toString(),
                remoteBatchUrl("[$blankControl,$network]").toString(),
                remoteBatchUrl("[$badScopeControl,$network]").toString(),
                remoteBatchUrl(supplementaryEncoded, thread = otherThreadId).toString(),
                remoteBatchUrl(supplementaryEncoded, callbackPrompt = "   ").toString(),
                oversizedUrl,
            ),
        )
    }
}
