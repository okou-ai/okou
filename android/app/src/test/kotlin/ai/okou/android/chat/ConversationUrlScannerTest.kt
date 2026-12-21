package ai.okou.android.chat

import ai.okou.android.connectors.PermissionDuration
import java.util.Locale
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.node.StrongEmphasis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationUrlScannerTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val otherThreadId = "01a24a49-3810-796a-a869-67ff8a19c3ff"
    private val deviceId = "11111111-1111-4111-8111-111111111111"
    private val actionId = "22222222-2222-4222-8222-222222222222"
    private val accountId = "33333333-3333-4333-8333-333333333333"
    private val requestId = "44444444-4444-4444-8444-444444444444"
    private val context = ConversationActionContext(threadId, orgId = "org_1", userId = "user_1")

    private fun markdownNodes(source: String): List<Node> {
        fun descend(parent: Node): Sequence<Node> =
            sequenceOf(parent) + generateSequence(parent.firstChild) { it.next }.flatMap(::descend)
        return descend(parseConversationMarkdownWithLinks(source)).toList()
    }

    private fun bareLinks(source: String): List<BareConversationLink> =
        markdownNodes(source).filterIsInstance<BareConversationLink>()

    private fun assertUnavailable(urls: List<String>, webOrigin: String? = null) {
        for (url in urls) {
            val actual =
                if (webOrigin == null) classifyConversationActionUrl(url, context)
                else classifyConversationActionUrl(url, context, webOrigin = webOrigin)
            assertEquals(
                "Expected unavailable action card for: $url",
                ConversationActionBlock.Unavailable(url),
                actual,
            )
        }
    }

    @Test
    fun elicitationAndOptionsLinksKeepPayloadsAndWaitForTheStreamingBoundary() {
        val elicitation = elicitationFixtureLink(thread = threadId)
        assertEquals(elicitation, bareLinks(elicitation).single().destination)
        assertFalse(bareLinks(elicitation).single().terminated)
        assertTrue(bareLinks("$elicitation ").single().terminated)
        assertTrue(
            classifyConversationActionUrl(elicitation, context)
                is ConversationActionBlock.Elicitation,
        )
        assertTrue(
            classifyConversationActionUrl(elicitationFixtureLink(thread = otherThreadId), context)
                is ConversationActionBlock.Unavailable,
        )

        val options = optionsFixtureLink(thread = threadId)
        assertEquals(options, bareLinks(options).single().destination)
        assertFalse(bareLinks(options).single().terminated)
        assertTrue(bareLinks("$options ").single().terminated)
        assertTrue(
            classifyConversationActionUrl(options, context) is ConversationActionBlock.Options,
        )
        assertTrue(
            classifyConversationActionUrl(optionsFixtureLink(thread = otherThreadId), context)
                is ConversationActionBlock.Unavailable,
        )
    }

    @Test
    fun inlineParserKeepsUrlTokensAndExplicitMarkdownBoundaries() {
        val destination = "https://example.com/a*b*c?name=_value_&page=2"
        val source =
            """
            $destination **after**

            [Read $destination][ref]

            `$destination`

            | Link |
            | --- |
            | escaped \| pipe $destination |

            [ref]: https://example.org/reference
            """
                .trimIndent()
        val nodes = markdownNodes(source)
        val bareLinks = nodes.filterIsInstance<BareConversationLink>()
        assertEquals(List(3) { destination }, bareLinks.map { it.destination })
        assertEquals(
            "https://example.org/reference",
            nodes.filterIsInstance<Link>().single().destination,
        )
        assertEquals(1, nodes.filterIsInstance<StrongEmphasis>().size)
        val span = bareLinks.first().sourceSpans.single()
        assertEquals(destination, source.substring(span.inputIndex, span.inputIndex + span.length))
    }

    @Test
    fun streamingTableLinkRecognizesAClosingSpaceAfterAnEscapedPipe() {
        val source = "| Link |\n| --- |\n| A \\| B https://example.com/file"
        assertFalse(bareLinks(source).single().terminated)
        assertTrue(bareLinks("$source ").single().terminated)

        val adjacent = "$source。https://example.org/next"
        assertEquals(listOf(false, false), bareLinks(adjacent).map { it.terminated })
        assertEquals(listOf(false, true), bareLinks("$adjacent ").map { it.terminated })
        assertEquals(listOf(false, true), bareLinks("$adjacent|").map { it.terminated })
    }

    @Test
    fun bareUrlKeepsLiteralMarkdownCharactersInItsDestination() {
        for (url in
            listOf(
                "https://example.com/archive.zip_backup/part",
                "https://example.com/report.md_2026",
                "https://example.com/report.md*production",
                "https://example.com/report.md*production*",
                "https://example.com/report.md*production*version",
                "https://example.com/site/~",
                "https://example.com/path_(section)/photo.jpg",
                "https://example.com/files/Quarterly_(2026).pdf",
                "/connectors/github/connect?threadId=$threadId&callbackPrompt=Confirm_file_",
            )) {
            val source = "Open ($url) next."
            val link = bareLinks(source).single()
            assertEquals(url, link.destination)
            assertTrue(url, link.terminated)
            val span = link.sourceSpans.single()
            assertEquals(url, source.substring(span.inputIndex, span.inputIndex + span.length))
        }
    }

    @Test
    fun enclosingMarkdownEmphasisLeavesLiteralUrlSuffixesIntact() {
        val url = "https://example.com/report.md_"
        val source = "**Read $url**\n\n| Link |\n| --- |\n| A \\| B **$url**|"
        val nodes = markdownNodes(source)
        assertEquals(
            listOf(url, url),
            nodes.filterIsInstance<BareConversationLink>().map { it.destination },
        )
        assertEquals(2, nodes.filterIsInstance<StrongEmphasis>().size)
    }

    @Test
    fun adjacentWrappedUrlsKeepInternalBracketsAndIndependentBoundaries() {
        val url = "https://[2001:db8::1]/report.md?filter=items[0]"
        val inputs = listOf("[$url]", "{$url}", "【$url】", "「$url」", "[**$url**]")
        val source = inputs.joinToString("").repeat(32)
        val destinations = bareLinks(source)
        assertEquals(List(160) { url }, destinations.map { it.destination })
        assertTrue(destinations.all { it.terminated })
    }

    @Test
    fun incompleteInlineHtmlKeepsQuotedValuesLiteralAcrossSoftBreaks() {
        val visible = "https://example.com/visible"
        for (source in
            listOf(
                """
                Example <a title="https://example.com/title >
                /artifacts/inside.png" href='/artifacts/second.png'
                After $visible
                """
                    .trimIndent(),
                "Compare <10, then $visible",
                "Write `<a title=\"https://example.com/example` before $visible",
                "Write \\<a title=\"text before $visible",
            )) {
            assertEquals(listOf(visible), bareLinks(source).map { it.destination })
        }
    }

    @Test
    fun trustedPlatformOriginsMatchConfiguredVariantsAndPreviewHosts() {
        val web = "https://staging-app.example.test"
        val api = "https://staging-api.example.test"
        for (url in
            listOf(
                "https://staging-app.example.test/connectors/github/connect",
                "https://staging-api.example.test/connectors/github/connect",
                "https://staging-platform.example.test/connectors/github/connect",
                "https://staging-www.example.test/connectors/github/connect",
                "https://app.okou.ai/connectors/github/connect",
                "https://pr-42-app.vm7.ai/connectors/github/connect",
                "https://pr-42-platform.vm6.ai/connectors/github/connect",
                "/connectors/github/connect",
            )) {
            assertNotNull(url, TrustedPlatformUrls.parseTrustedPlatformUrl(url, web, api))
        }
        for (url in
            listOf(
                "https://app.okou.ai.evil.com/connectors/github/connect",
                "https://evil.vm7.ai/connectors/github/connect",
                "http://app.okou.ai/connectors/github/connect",
                "https://app.okou.ai:8443/connectors/github/connect",
                "http://pr-42-app.vm7.ai/connectors/github/connect",
                "/foo/../connectors/github/connect",
                "https://user@app.okou.ai/connectors/github/connect",
                "https://@app.okou.ai/connectors/github/connect",
                "https://app.okou.ai/foo/../connectors/github/connect",
                "https://app.okou.ai/foo/%2e%2E/connectors/github/connect",
                "/foo/.%2e/connectors/github/connect",
                "https://app.okou.ai/connectors/github/con nect",
                "https://app.okou.ai\\connectors/github/connect",
                "//app.okou.ai/connectors/github/connect",
                "javascript:alert(1)",
            )) {
            assertNull(url, TrustedPlatformUrls.parseTrustedPlatformUrl(url, web, api))
        }

        val upgrade = "/?settings=billing&billingView=plans"
        for (origin in listOf("https://platform.okou.ai", "https://pr-42-platform.vm7.ai")) {
            val url = "$origin$upgrade"
            assertEquals(
                ConversationActionBlock.Handoff(url, ConversationHandoff.Plan(url)),
                classifyConversationActionUrl(
                    url,
                    context,
                    "https://app.okou.ai",
                    "https://api.okou.ai",
                ),
            )
            for (runId in listOf(threadId, threadId.uppercase(Locale.ROOT))) {
                val paywallUrl = "$url&presentationPaywallRun=$runId"
                assertEquals(
                    ConversationActionBlock.Handoff(
                        paywallUrl,
                        ConversationHandoff.Plan(paywallUrl, presentationPaywall = true),
                    ),
                    classifyConversationActionUrl(
                        paywallUrl,
                        context,
                        "https://app.okou.ai",
                        "https://api.okou.ai",
                    ),
                )
            }
        }
        assertNull(
            classifyConversationActionUrl("https://platform.okou.ai.example.org$upgrade", context),
        )
        assertNull(
            classifyConversationActionUrl(
                "https://platform.okou.ai.example.org$upgrade&presentationPaywallRun=$threadId",
                context,
            ),
        )
        for (malformed in
            listOf(
                "https://pr-42-platform.vm7.ai$upgrade&presentationPaywallRun=not-a-uuid",
                "https://pr-42-platform.vm7.ai$upgrade&presentationPaywallRun=",
                "https://pr-42-platform.vm7.ai$upgrade&presentationPaywallRun=$threadId&presentationPaywallRun=$actionId",
            )) {
            assertEquals(
                malformed,
                ConversationActionBlock.Handoff(
                    malformed,
                    ConversationHandoff.Plan(malformed, presentationPaywall = false),
                ),
                classifyConversationActionUrl(
                    malformed,
                    context,
                    "https://app.okou.ai",
                    "https://api.okou.ai",
                ),
            )
        }
        val relativePaywall = "$upgrade&presentationPaywallRun=$threadId"
        assertEquals(listOf(relativePaywall), bareLinks(relativePaywall).map { it.destination })
    }

    @Test
    fun bareUrlBoundariesAcceptUnicodeDelimitersAndRejectEmbeddedPrefixes() {
        val url = "https://a.okou.io/abc1234567.png"
        val flag = "\uD83C\uDFF4\uDB40\uDC67\uDB40\uDC62\uDB40\uDC7F"
        for (source in
            listOf(
                "链接：$url。",
                "1\uFE0F\u20E3$url",
                "❤️$url",
                "$flag$url",
                "```kotlin\nif (a <b) return\n```\n\n$url",
                "For <p90: $url",
                "When a <b and $url",
                "When a <b then \"$url\"",
            )) {
            assertEquals(source, listOf(url), bareLinks(source).map { it.destination })
        }
        assertEquals(url, markdownNodes("<$url>").filterIsInstance<Link>().single().destination)
        assertEquals(
            "/artifacts/abc1234567.png",
            bareLinks("「/artifacts/abc1234567.png」").single().destination,
        )
        val permission = "/connectors/permissions?permission=read&orgId=org_1&userId=user_1"
        assertEquals(permission, bareLinks("Latency (<p90)\n\n$permission").single().destination)

        for (embedded in
            listOf(
                "prefix$url",
                "foo/artifacts/abc1234567.png",
                "url=$url",
                "foo_$url",
                "e\u0301$url",
                "<a href=\"$url\"",
                "<iframe title=\"a>b\" src='/artifacts/abc1234567.png'",
            )) {
            assertTrue(embedded, bareLinks(embedded).isEmpty())
        }
    }

    @Test
    fun bareUrlDestinationsStripProsePunctuationWhilePreservingWalletSignatures() {
        fun destination(value: String) = bareLinks(value).single().destination

        assertEquals(
            "https://a.okou.io/abc1234567.png",
            destination("https://a.okou.io/abc1234567.png。**"),
        )
        assertEquals(
            "https://app.okou.ai/connectors/github/connect?threadId=$threadId",
            destination("https://app.okou.ai/connectors/github/connect?threadId=$threadId),"),
        )
        val wallet = "https://login.link.com/auth?scope=payment_methods.agentic&state=sig_abc_123_"
        assertEquals(wallet, destination("$wallet."))
        assertEquals(wallet, destination("$wallet）"))
        val multiScopeWallet =
            "https://login.link.com/auth?scope=userinfo%3Aread+payment_methods.agentic&state=sig_abc_123_"
        assertEquals(multiScopeWallet, destination("$multiScopeWallet."))

        val storedBatch = "/mail/drafts/batch?batch=$actionId"
        assertEquals(storedBatch, destination("$storedBatch."))
        assertEquals(storedBatch, destination("$storedBatch）"))
    }

    @Test
    fun mailReviewUsesTrustedStoredBatchIdsAndSingleDraftPaths() {
        val shortLink = "/mail/drafts/batch?batch=$actionId"
        assertEquals(MailReviewLink.Batch(actionId), mailReviewLink(shortLink))
        assertNull(mailReviewLink("$shortLink&batch=$actionId"))
        assertNull(mailReviewLink("$shortLink&title=Other"))
        assertNull(mailReviewLink("$shortLink#frag"))
        assertNull(mailReviewLink("/mail/drafts/batch?batch=not-a-uuid"))
        assertNull(mailReviewLink("https://example.com$shortLink"))
        assertNull(mailReviewLink("https://example.com/mail/drafts/$actionId"))
        assertEquals(
            MailReviewLink.Single(actionId),
            mailReviewLink("/mail/drafts/$actionId/"),
        )
    }

    @Test
    fun streamingUrlBoundaryHoldsUnterminatedTailUntilWhitespaceOrClosingWrapper() {
        val raw = "Open https://a.okou.io/abc1234567.png"
        assertFalse(hasStreamingUrlBoundary(raw, raw.length))
        assertFalse(hasStreamingUrlBoundary("$raw.", raw.length))
        assertTrue(hasStreamingUrlBoundary("$raw ", raw.length))
        assertTrue(hasStreamingUrlBoundary("$raw\n", raw.length))
        assertTrue(hasStreamingUrlBoundary("$raw)", raw.length))
        assertTrue(hasStreamingUrlBoundary("$raw）", raw.length))
        assertTrue(hasStreamingUrlBoundary("$raw】", raw.length))
        assertTrue(hasStreamingUrlBoundary("$raw. Next", raw.length))
        assertTrue(hasStreamingUrlBoundary("$raw。 ", raw.length))

        val first = "https://[2001:db8::1]/images?size[]=small"
        val second = "https://example.com/?filter=items[0]"
        val wrapped = "[$first]{$second}Next"
        assertEquals(
            listOf(first, second),
            bareLinks(wrapped).map { it.destination },
        )
    }

    @Test
    fun connectorActionsKeepTheirValidatedTargetsAndOptions() {
        val validBatchItems =
            """
            [
              {"connectorSlug":"slack","permission":"repo:read"},
              {"connectorSlug":"github","permission":"repo:write"},
              {"connectorSlug":"github","permission":"repo:read"},
              {"connectorSlug":"github","permission":"repo:write"}
            ]
            """
                .trimIndent()
        fun classify(url: String) =
            (classifyConversationActionUrl(url, context) as ConversationActionBlock.Connector)
                .also {
                    assertEquals(url, it.originalUrl)
                    assertEquals(threadId, it.request.threadId)
                }
                .request
        assertEquals(
            ConnectorConversationRequest(
                threadId,
                "Continue",
                ConnectorConversationAction.Authorize("github", null),
            ),
            classify("/connectors/github/connect?threadId=$threadId&callbackPrompt=Continue"),
        )
        assertEquals(
            ConnectorConversationAction.CustomConnect("_my-conn"),
            classify("/connectors/_my-conn/connect?threadId=$threadId").action,
        )
        assertEquals(
            ConnectorConversationAction.CustomReconnect(accountId, deviceId),
            classify("/connectors/custom:$accountId/reconnect/$deviceId?threadId=$threadId").action,
        )
        assertEquals(
            ConnectorConversationAction.MemberApproval("github", false, accountId, requestId),
            classify(
                    "/connectors/accounts/$accountId/member-approval?kind=builtin&connectorSlug=github&requestId=$requestId&threadId=$threadId&callbackPrompt=Continue",
                )
                .action,
        )
        val single =
            classify(
                "/connectors/permissions?ref=github&permission=read&orgId=org_1&userId=user_1&threadId=$threadId&callbackPrompt=Check+tax+%2B+fees&method=GET&path=%2Ffiles&reason=Review",
            )
        assertEquals("Check tax + fees", single.prompt)
        assertEquals(
            ConnectorConversationAction.Permissions(
                listOf(Permission("github", "read")),
                true,
                PermissionDuration.Hour,
                false,
                "GET",
                "/files",
                "Review",
            ),
            single.action,
        )
        val batch =
            "/connectors/permissions/batch?items=${java.net.URLEncoder.encode(validBatchItems, "UTF-8")}&action=allow&expiresIn=24h&orgId=org_1&userId=user_1&threadId=$threadId&callbackPrompt=Continue"
        assertEquals(
            ConnectorConversationAction.Permissions(
                listOf(
                    Permission("github", "repo:read"),
                    Permission("github", "repo:write"),
                    Permission("slack", "repo:read"),
                ),
                true,
                PermissionDuration.Day,
                true,
            ),
            classify(batch).action,
        )
        assertEquals(
            ConnectorConversationAction.Permissions(
                listOf(Permission("github", "repo:read")),
                true,
                PermissionDuration.Hour,
                true,
            ),
            classify(
                    "/connectors/permissions/batch?items=%5B%7B%22connectorSlug%22:%22github%22,+%22permission%22:%22repo:read%22%7D%5D&action=allow&orgId=org_1&userId=user_1",
                )
                .action,
        )
    }

    @Test
    fun browserInputPromotesOnlyTheExactCurrentThreadRequest() {
        val validToken = "vm0_browser_user_action_${"A".repeat(43)}"
        val url = "/browser/actions/$validToken?threadId=$threadId&callbackPrompt=Continue+task"
        assertEquals(
            ConversationActionBlock.BrowserUserAction(
                url,
                BrowserUserActionRequest(validToken, threadId, "Continue task"),
            ),
            classifyConversationActionUrl(url, context),
        )
        assertUnavailable(
            listOf(
                url.replace(threadId, otherThreadId),
                "$url#fragment",
                "$url&threadId=$threadId",
                "/browser/actions/$validToken?threadId=$threadId&callbackPrompt=Bad%ZZ",
                "/browser/actions/$validToken?threadId=$threadId&callbackPrompt=Bad%FF",
            ),
        )
        val validUrls =
            listOf(
                // Non-app service origins stay ordinary links on /connectors/:slug/connect
                "https://api.okou.ai/connectors/github/connect",
                "https://www.okou.ai/connectors/github/connect",
            )
        for (url in validUrls) {
            assertNull(
                "Expected valid action URL to stay clickable: $url",
                classifyConversationActionUrl(url, context),
            )
        }
        assertTrue(bareLinks("Path /banking/access-denied").isEmpty())
        assertEquals("/banking/access", bareLinks("Go to /banking/access.").single().destination)
    }

    @Test
    fun browserAndCodexLinksKeepTheServerRequestAndExplicitContinuationScope() {
        val token = "vm0_browser_authorization_request_${"A".repeat(43)}"
        val authorization = "/browser/authorize/$token"
        val callback =
            "https://app.okou.ai$authorization?threadId=$threadId&callbackPrompt=Check+A+%2B+B"
        val reset = "/subscriptions/$accountId/reset?idempotencyKey=$requestId"

        assertEquals(
            ConversationActionBlock.BrowserAuthorization(
                authorization,
                BrowserAuthorizationTarget(token, threadId, null),
            ),
            classifyConversationActionUrl(authorization, context),
        )
        assertEquals(
            ConversationActionBlock.BrowserAuthorization(
                callback,
                BrowserAuthorizationTarget(token, threadId, "Check A + B"),
            ),
            classifyConversationActionUrl(callback, context),
        )
        assertEquals(
            ConversationActionBlock.WorkspaceAction(
                reset,
                ConversationWorkspaceRequest.Reset(accountId, requestId),
            ),
            classifyConversationActionUrl(reset, context),
        )
        assertUnavailable(
            listOf(
                "/browser/authorize/not-a-request-token",
                "$authorization?threadId=$otherThreadId&callbackPrompt=Continue",
                "$authorization?threadId=$threadId",
                "$callback&threadId=$threadId",
                "$authorization#stale",
                "$reset&idempotencyKey=$deviceId",
                "$reset&callbackPrompt=Continue",
            ),
        )
        assertNull(classifyConversationActionUrl("https://other.example$authorization", context))
        assertNull(classifyConversationActionUrl(reset, null))
    }

    @Test
    fun remoteDeviceApprovalCarriesOnlyTheValidatedSameChatRequest() {
        val query = "remoteConnectionApproval=$deviceId&actionId=$actionId&reason=Diagnose+build"
        val callback = "$query&threadId=$threadId&callbackPrompt=Use+build+%2B+logs"
        for (slash in listOf("", "/")) {
            val source = "/chats/$threadId$slash?$callback"
            assertEquals(
                ConversationActionBlock.RemoteDevice(
                    source,
                    RemoteDeviceRequest(
                        threadId,
                        deviceId,
                        actionId,
                        "Diagnose build",
                        "Use build + logs",
                    ),
                ),
                classifyConversationActionUrl(source, context),
            )
        }
        val serviceSource = "/chats/$threadId?$query&remoteService=exec"
        assertEquals(
            ConversationActionBlock.RemoteDevice(
                serviceSource,
                RemoteDeviceRequest(
                    threadId,
                    deviceId,
                    actionId,
                    "Diagnose build",
                    null,
                    RemoteDeviceService.EXEC,
                ),
            ),
            classifyConversationActionUrl(serviceSource, context),
        )
        val source = "/chats/$threadId?$callback"
        val withoutCallback = "/chats/$threadId?$query"
        assertEquals(
            ConversationActionBlock.RemoteDevice(
                withoutCallback,
                RemoteDeviceRequest(threadId, deviceId, actionId, "Diagnose build", null),
            ),
            classifyConversationActionUrl(withoutCallback, context),
        )
        assertTrue(conversationLink(source) is ConversationLink.Web)
        assertNull(classifyConversationActionUrl("https://example.org$source", context))
        assertUnavailable(
            listOf(
                "$source&actionId=$requestId",
                "$source&%74hreadId=$threadId",
                "$withoutCallback&callbackPrompt",
                "$withoutCallback&callbackPrompt=Continue",
                "$withoutCallback&threadId=$otherThreadId&callbackPrompt=Continue",
                "/chats/$otherThreadId?$query",
                "$withoutCallback&remoteService=ssh",
                "/chats/$threadId?remoteDeviceApproval=$deviceId&actionId=$actionId&reason=Diagnose+build",
            ),
        )
    }

    @Test
    fun retiredComputerUseAuthorizationRoutesBecomeUnavailableWithRemoteGuidance() {
        val token = "vm0_computer_use_authorization_request_${"A".repeat(43)}"
        val path = "/computer-use/authorize/$token"
        val retiredUrls =
            listOf(
                path,
                "https://app.okou.ai$path?threadId=$threadId&callbackPrompt=Resume+%2B+check",
                "https://pr-42-app.vm7.ai$path/?callbackPrompt=Resume",
                "$path?threadId=$otherThreadId&callbackPrompt=Resume",
                "/computer-use/authorize/invalid-authorization",
            )
        for (source in retiredUrls) {
            assertEquals(
                ConversationActionBlock.Unavailable(source, retiredRemoteAccess = true),
                classifyConversationActionUrl(source, context),
            )
            assertNull(source, conversationLink(source))
        }
        val external = "https://example.org$path"
        assertNull(classifyConversationActionUrl(external, context))
        assertTrue(conversationLink(external) is ConversationLink.Web)
    }

    @Test
    fun retiredCrossChatCrossMemberAndMalformedActionUrlsBecomeUnavailable() {
        val validToken = "vm0_browser_user_action_${"A".repeat(43)}"
        val invalidUrls =
            listOf(
                // Retired connector account select
                "/connectors/accounts/$accountId/select?kind=builtin&connectorSlug=github",
                // Cross-chat member-approval
                "/connectors/accounts/$accountId/member-approval?kind=builtin&connectorSlug=github&requestId=$requestId&threadId=$otherThreadId&callbackPrompt=Continue",
                // Missing required threadId or duplicate query keys on connector connect
                "/connectors/github/connect",
                "/connectors/github/connect?threadId=$threadId&threadId=$threadId",
                "/connectors/accounts/$accountId/member-approval?kind=builtin&connectorSlug=github&connectorSlug=slack&requestId=$requestId&threadId=$threadId&callbackPrompt=Continue",
                // Cross-member single permission
                "/connectors/permissions?connectorSlug=github&permission=read&orgId=org_other&userId=user_1",
                "/connectors/permissions?connectorSlug=github&permission=read&orgId=org_1&userId=user_other",
                // Malformed single permission action, slug, expiry, or duplicate query keys
                "/connectors/permissions?connectorSlug=github&permission=read&orgId=org_1&userId=user_1&action=grant",
                "/connectors/permissions?connectorSlug=Bad_Slug&permission=read&orgId=org_1&userId=user_1",
                "/connectors/permissions?connectorSlug=github&permission=read&orgId=org_1&userId=user_1&action=deny&expiresIn=1h",
                "/connectors/permissions?connectorSlug=github&permission=read&orgId=org_1&userId=user_1&expiresIn=30d",
                "/connectors/permissions?connectorSlug=github&connectorSlug=slack&permission=read&orgId=org_1&userId=user_1",
                "/connectors/permissions?permission=read&orgId=org_1&userId=user_1",
                // Cross-chat and legacy remote device approval
                "/chats/$otherThreadId?remoteConnectionApproval=$deviceId&actionId=$actionId&reason=build",
                "/chats/$threadId?remoteDeviceApproval=$deviceId&actionId=$actionId&reason=build",
                // Missing idempotencyKey on subscription reset
                "/subscriptions/$accountId/reset",
                // Blank reason or form-encoded '+' whitespace on banking, callback, or member owner
                "/banking/access?reason=%20%20&threadId=$threadId&callbackPrompt=Continue",
                "/banking/access?reason=+++&threadId=$threadId&callbackPrompt=Continue",
                "/banking/access?reason=Check&threadId=$threadId&callbackPrompt=+",
                "/connectors/github/connect?threadId=$threadId&callbackPrompt=++",
                "/connectors/permissions?connectorSlug=github&permission=read&orgId=+org_1&userId=user_1",
                "/chats/$threadId?remoteConnectionApproval=$deviceId&actionId=$actionId&reason=+",
                "/browser/actions/$validToken?threadId=$threadId&callbackPrompt=+",
                // Extra query param or bad token on browser user action
                "/browser/actions/bad-token?threadId=$threadId&callbackPrompt=Continue",
                "/browser/actions/$validToken?threadId=$threadId&callbackPrompt=Continue&extra=1",
                "/browser/actions/$validToken/nested?threadId=$threadId&callbackPrompt=Continue",
            )
        assertUnavailable(invalidUrls)
    }

    @Test
    fun permissionBatchValidatesUrlBytesUtf8QueryAndOriginalRows() {
        val origin = "https://app.okou.ai"
        val base =
            "/connectors/permissions/batch?action=allow&orgId=org_1&userId=user_1&threadId=$threadId"
        val item = """{"connectorSlug":"github","permission":"read"}"""
        fun batch(items: String) =
            "$base&items=${java.net.URLEncoder.encode(items, "UTF-8")}&callbackPrompt=Go"
        val valid = batch("[$item]")
        fun classify(url: String) = classifyConversationActionUrl(url, context, webOrigin = origin)
        fun assertBatch(url: String): ConnectorConversationRequest {
            val request = (classify(url) as ConversationActionBlock.Connector).request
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
            assertTrue(classify(overLimit) is ConversationActionBlock.Unavailable)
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
        assertUnavailable(invalidBatchUrls, webOrigin = origin)
    }

    @Test
    fun gmailAttachmentLinkPromotesOnlyExactTrustedCurrentThreadUrlWithoutQuery() {
        val relative = "/chats/$threadId#gmail-attachment"
        val bare = bareLinks(relative).single()
        assertEquals(relative, bare.destination)
        assertFalse(bare.terminated)
        assertTrue(bareLinks("$relative ").single().terminated)

        for (valid in
            listOf(
                relative,
                "/chats/${threadId.uppercase()}#gmail-attachment",
                "https://app.okou.ai$relative",
                "https://pr-42-app.vm7.ai$relative",
            )) {
            assertEquals(
                ConversationActionBlock.GmailAttachment(valid),
                classifyConversationActionUrl(valid, context),
            )
        }

        for (ignored in
            listOf(
                "/chats/$otherThreadId#gmail-attachment",
                "/chats/not-a-uuid#gmail-attachment",
                "/chats/$threadId/#gmail-attachment",
                "/chats/$threadId?foo=1#gmail-attachment",
                "/chats/$threadId?#gmail-attachment",
                "/chats/$threadId#gmail%2Dattachment",
                "/chats/$threadId#GMAIL-ATTACHMENT",
                "/chats/$threadId#gmail-other",
                "/chats/$threadId#event-123",
                "/chats/$threadId#run-456",
                "/chats/$threadId",
                "https://example.org$relative",
                "/foo/../chats/$threadId#gmail-attachment",
            )) {
            assertNull(ignored, classifyConversationActionUrl(ignored, context))
        }
        assertNull(classifyConversationActionUrl(relative, null))
        assertEquals(
            ConversationActionBlock.Unavailable(
                "/subscriptions/$accountId/reset?idempotencyKey=$requestId#gmail-attachment",
            ),
            classifyConversationActionUrl(
                "/subscriptions/$accountId/reset?idempotencyKey=$requestId#gmail-attachment",
                context,
            ),
        )
    }
}
