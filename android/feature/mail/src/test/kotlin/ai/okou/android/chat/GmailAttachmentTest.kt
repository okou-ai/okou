package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GmailAttachmentTest {
    private val thread = "9dbdd2ce-c64a-49c9-af4a-5719b34001ec"
    private val event = "bcb59c72-c6c0-4bf9-91cb-7497cfaa1968"
    private val mcp = "76c95621-2609-4026-881a-e9cafe5d234f"
    private val gmail = "db4ed18e-0102-4fc8-934c-a02b0bdb63b7"
    private val url =
        "/chats/$thread#gmail-attachment?connectionId=$mcp&messageId=ab01&from=a%2Bb%40example.org&file=a+b.pdf&file=%E5%9B%BE%2B.png"
    private val card = checkNotNull(GmailAttachmentRequest.parse(thread, event, "[Review]($url)"))
    private val path = "/api/web/chats/$thread/gmail-attachments/$event"
    private val ready = """{"kind":"ready"}"""
    private val add = """{"kind":"connect","email":"me@example.org","account":{"intent":"add"}}"""
    private val reconnect =
        """{"kind":"connect","email":"me@example.org","account":{"intent":"reconnect","connectionId":"$gmail"}}"""
    private val receipt = """{"threadId":"$thread"}"""

    @Test
    fun onlyOneExactMessageWithSafeUniqueFilenames() {
        assertEquals("a+b@example.org", card.sender)
        assertEquals(listOf("a b.pdf", "图+.png"), card.filenames)
        assertEquals(url, card.sourceUrl)
        assertEquals(card, GmailAttachmentRequest.parse(thread, event, "Question\n$url\n"))
        for (bad in
            listOf(
                "https://wrong.invalid$url",
                url.replace(thread, event),
                "$url\n$url",
                "text $url",
                "$url&file=a%20b.pdf",
                "$url&file=%E2%80%AEtxt",
                "$url&file=..%2Fsecret",
                "$url&file=%00",
                "$url&messageId=a",
                "$url&from=a@b.co",
                "$url&extra=x",
                url.replace("ab01", "invalid"),
                url.replace(mcp, "12345678-1234-0000-1234-123456789012"),
                url.substringBefore("&file"),
                "$url&file=%ZZ",
                "$url&file=",
                "$url&file=" + "x".repeat(256),
                url + (1..9).joinToString("") { "&file=$it" },
            )) assertNull(bad, GmailAttachmentRequest.parse(thread, event, bad))
    }

    private fun TestScope.rateLimitedTransport(attempts: MutableList<Long>) =
        ApiTransport(
            "https://api.example/".toHttpUrl(),
            tokens = {
                attempts += testScheduler.currentTime
                throw ApiFailure.Http(429, null, null, 8)
            },
            version = "0.1.0",
            dispatcher = StandardTestDispatcher(testScheduler),
        )

    @Test
    fun lastMountResumeKeepsTheDeadlineAndRemainingAttempts() = runTest {
        val attempts = mutableListOf<Long>()
        rateLimitedTransport(attempts).use { transport ->
            val model = attachmentModel(transport, onSessionFailure = {})
            model.activate(card)
            advanceTimeBy(500)
            model.deactivate(card)
            advanceTimeBy(500)
            model.activate(card)
            advanceTimeBy(17_000)
            assertEquals(listOf(0L, 8_000L, 16_000L), attempts)
            assertEquals(GmailAttachmentState.Unavailable, model.states.value[card])
        }
    }

    @Test
    fun hiddenDeadlineWaitsForResumeAndLeavingTheChatRetiresTheNextRetry() = runTest {
        val attempts = mutableListOf<Long>()
        rateLimitedTransport(attempts).use { transport ->
            val model = attachmentModel(transport)
            model.activate(card)
            advanceTimeBy(500)
            model.deactivate(card)
            advanceTimeBy(8_500)
            assertEquals(listOf(0L), attempts)
            model.activate(card)
            runCurrent()
            assertEquals(listOf(0L, 9_000L), attempts)

            model.onConversationChanged(null)
            advanceTimeBy(9_000)
            assertNull(model.states.value[card])
            assertEquals(2, attempts.size)
        }
    }

    @Test
    fun visibleChecksCoalesceThroughRetriesAndRecoverAfterResume() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withMockApiTransport(
            tokens = {
                if (started.complete(Unit)) release.await()
                "token"
            },
        ) { server, transport ->
            val model = attachmentModel(transport, onSessionFailure = {})
            server.enqueue("{}".toJsonResponse(429).setHeader("Retry-After", "7"))
            repeat(2) { server.enqueue("{}".toJsonResponse(503)) }
            model.activate(card)
            model.activate(card)
            started.await()
            model.deactivate(card)
            repeat(3) { model.onChatChanges(ChatChanges(mailConnectorSlugs = setOf("gmail"))) }
            release.complete(Unit)
            model.waitFor(GmailAttachmentState.Unavailable)
            assertEquals(10_000L, testScheduler.currentTime)
            assertEquals(3, server.requestCount)
            model.deactivate(card)
            model.onChatChanges(ChatChanges(resync = true))
            runCurrent()
            assertEquals(GmailAttachmentState.Unavailable, model.states.value[card])
            server.enqueueJson(ready)
            model.activate(card)
            model.waitForReview()
            model.onChatChanges(
                ChatChanges(connectorSlugs = setOf("gmail"), mailConnectorSlugs = setOf("outlook")),
            )
            runCurrent()
            server.enqueueJson(add)
            model.onChatChanges(ChatChanges(connectorAccountAccess = true))
            model.waitFor(GmailAttachmentState.Review(GmailAccess.Connect("me@example.org", null)))
            model.approve(card, GmailAttachmentState.Review(GmailAccess.Ready))
            assertTrue(model.states.value[card] is GmailAttachmentState.Review)
            server.enqueueJson("""{"kind":"submitted"}""")
            model.onChatChanges(ChatChanges(mailConnectorSlugs = setOf("gmail")))
            model.waitFor(GmailAttachmentState.Submitted)
            model.onChatChanges(ChatChanges(resync = true))
            runCurrent()
            assertEquals(6, server.requestCount)
            repeat(6) { server.expect("GET") }
        }
    }

    @Test
    fun reopeningDuringBackoffKeepsTheScheduledCheck() = runTest {
        val attempts = mutableListOf<Long>()
        MockWebServer().use { server ->
            server.start()
            server.enqueueJson(ready)
            ApiTransport(
                    server.url("/"),
                    tokens = {
                        attempts += testScheduler.currentTime
                        if (attempts.size == 1) throw ApiFailure.Http(429, null, null, 7)
                        "token"
                    },
                    version = "0.1.0",
                    dispatcher = StandardTestDispatcher(testScheduler),
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    val model = attachmentModel(transport)
                    model.activate(card)
                    testScheduler.advanceTimeBy(1_000)
                    model.onConversationReopened(thread)
                    model.waitForReview()
                    assertEquals(listOf(0L, 7_000L), attempts)
                    server.expect("GET")
                }
        }
    }

    @Test
    fun disabledDoesNothingAndCancelDoesNotStartOAuth() =
        withMockApiTransport { server, transport ->
            runTest {
                var enabled = false
                val model = attachmentModel(transport, enabled = { enabled })
                model.activate(card)
                model.approveShownReview()
                enabled = true
                server.enqueueJson(add)
                model.check(card)
                model.waitForReview()
                model.cancel(card)
                model.approveShownReview()
                model.check(card, refresh = true)
                assertEquals(GmailAttachmentState.Closed, model.states.value[card])
                server.expect("GET")
                assertEquals(1, server.requestCount)
            }
        }

    @Test
    fun doubleTapAndReopenOnlySubmitOnce() = withMockApiTransport { server, transport ->
        runTest {
            val accepted = mutableListOf<String>()
            val model = attachmentModel(transport, onAccepted = { accepted.add(it) })
            server.enqueueJson(ready)
            server.enqueueJson(ready)
            model.activate(card)
            model.waitForReview()
            val reviewed = model.states.value[card]
            model.approve(card, reviewed)
            model.approve(card, reviewed)
            withContext(Dispatchers.IO) {
                server.expect("GET")
                server.expect("GET")
                server.expect("POST")
            }
            model.onConversationReopened(thread)
            model.deactivate(card)
            model.activate(card)
            model.check(card, refresh = true)
            assertEquals(GmailAttachmentState.Working, model.states.value[card])
            server.enqueue(receipt.toJsonResponse(201))
            model.waitFor(GmailAttachmentState.Submitted)
            model.approveShownReview()
            model.check(card, refresh = true)
            assertEquals(listOf(thread), accepted)
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun addAndStaleGrantUseOnlyVerifiedReceiptOnce() {
        for (initial in listOf(add, ready)) withMockApiTransport { server, transport ->
            runTest {
                val oauth = CompletableDeferred<String>()
                val opened = CompletableDeferred<GmailAccess.Connect>()
                val model =
                    attachmentModel(
                        transport,
                        authorize = {
                            check(opened.complete(it))
                            oauth.await()
                        },
                        onAccepted = { assertEquals(thread, it) },
                    )
                server.enqueueJson(initial)
                server.enqueueJson(initial)
                if (initial == ready) server.enqueueJson(reconnect)
                server.enqueue(receipt.toJsonResponse(201))
                model.approveAfterReview()
                val intent = opened.await()
                assertEquals(if (initial == ready) gmail else null, intent.reconnectId)
                model.deactivate(card)
                model.activate(card)
                model.onConversationChanged(thread)
                model.onConversationReopened(thread)
                model.approveShownReview()
                model.check(card, refresh = true)
                oauth.complete(gmail)
                model.waitFor(GmailAttachmentState.Submitted)
                server.expect("GET")
                server.expect("GET")
                if (initial == ready) server.expect("POST")
                server.expect("POST", gmail)
                assertEquals(if (initial == ready) 4 else 3, server.requestCount)
            }
        }
    }

    @Test
    fun cancelledOrMismatchedReconnectCannotSubmit() {
        for (id in listOf(null, mcp)) withMockApiTransport { server, transport ->
            runTest {
                val model = attachmentModel(transport, authorize = { id })
                repeat(2) { server.enqueueJson(reconnect) }
                model.approveAfterReview()
                if (id == null) model.waitForReview()
                else model.waitFor(GmailAttachmentState.Unavailable)
                assertEquals(2, server.requestCount)
            }
        }
    }

    @Test
    fun leavingChatOrDisablingDuringOAuthStopsContinuation() {
        for (exit in listOf(true, false)) withMockApiTransport { server, transport ->
            runTest {
                var enabled = true
                val opened = CompletableDeferred<Unit>()
                val receipt = CompletableDeferred<String>()
                val model =
                    attachmentModel(
                        transport,
                        enabled = { enabled },
                        authorize = {
                            opened.signalAndAwait { receipt.await() }
                        },
                    )
                repeat(2) { server.enqueueJson(add) }
                model.approveAfterReview()
                opened.await()
                if (exit) model.onConversationChanged(null) else enabled = false
                receipt.complete(gmail)
                testScheduler.advanceUntilIdle()
                server.expect("GET")
                server.expect("GET")
                assertEquals(2, server.requestCount)
                model.clear()
                val expected = emptyMap<GmailAttachmentRequest, GmailAttachmentState>()
                assertEquals(expected, model.states.value)
            }
        }
    }

    @Test
    fun approvalElsewhereDuringOAuthPreventsTheLocalContinuation() {
        for (notifyBeforeReturn in listOf(true, false)) withMockApiTransport { server, transport ->
            runTest {
                val opened = CompletableDeferred<Unit>()
                val result = CompletableDeferred<String>()
                var receipt: FollowupDelivery? = null
                val model =
                    attachmentModel(
                        transport,
                        authorize = { opened.signalAndAwait { result.await() } },
                        recorded = { receipt },
                    )
                repeat(2) { server.enqueueJson(add) }
                model.activate(card)
                model.waitForReview()
                model.approveShownReview()
                opened.await()
                receipt = FollowupDelivery.Sent
                // The OAuth result can resume before the history collector runs.
                if (notifyBeforeReturn) model.onHistoryChanged()
                result.complete(gmail)
                testScheduler.advanceUntilIdle()
                assertEquals(GmailAttachmentState.Submitted, model.states.value[card])
                server.expect("GET")
                server.expect("GET")
                assertEquals(2, server.requestCount)
            }
        }
    }

    @Test
    fun aRestoredRejectionClosesTheCardWithoutAnAccessRequest() =
        withMockApiTransport { server, transport ->
            runTest {
                val model = attachmentModel(transport, recorded = { FollowupDelivery.Rejected })
                model.activate(card)
                model.check(card, refresh = true)
                model.approveShownReview()
                testScheduler.advanceUntilIdle()
                assertEquals(GmailAttachmentState.Closed, model.states.value[card])
                assertEquals(0, server.requestCount)
            }
        }

    @Test
    fun changedAccessRequiresFreshReviewAndAnotherDevicesSubmissionCannotRepeat() =
        withMockApiTransport { server, transport ->
            runTest {
                val model = attachmentModel(transport)
                server.enqueueJson(ready)
                server.enqueueJson(add)
                server.enqueueJson("""{"kind":"submitted"}""")
                model.approveAfterReview()
                model.waitFor(
                    GmailAttachmentState.Review(GmailAccess.Connect("me@example.org", null)),
                )
                model.approveShownReview()
                model.waitFor(GmailAttachmentState.Submitted)
                model.approveShownReview()
                repeat(3) { server.expect("GET") }
                assertEquals(3, server.requestCount)
            }
        }

    @Test
    fun rejectedExpiredOrUnverifiedGrantCannotStartAnotherOAuth() {
        for (code in listOf(403, 409, 410, 200, 201)) withMockApiTransport { server, transport ->
            runTest {
                val model = attachmentModel(transport, authorize = { gmail }, onSessionFailure = {})
                repeat(2) { server.enqueueJson(add) }
                val body = if (code == 201) receipt.replace(thread, event) else reconnect
                server.enqueue(body.toJsonResponse(code))
                model.approveAfterReview()
                model.waitFor(
                    if (code >= 400) GmailAttachmentState.Unavailable
                    else GmailAttachmentState.Unconfirmed,
                )
                model.approveShownReview()
                assertEquals(3, server.requestCount)
            }
        }
    }

    @Test
    fun failedRevalidationCannotOpenOAuthOrImplyThatFilesWereSubmitted() =
        withMockApiTransport { server, transport ->
            runTest {
                val model = attachmentModel(transport, onSessionFailure = {})
                server.enqueueJson(add)
                server.enqueue("{}".toJsonResponse(503))
                model.approveAfterReview()
                model.waitFor(GmailAttachmentState.Unavailable)
                model.approveShownReview()
                repeat(2) { server.expect("GET") }
                assertEquals(2, server.requestCount)
            }
        }

    @Test
    fun unknownWriteOnlyReadsBackOnExplicitCheck() = withMockApiTransport { server, transport ->
        runTest {
            val model = attachmentModel(transport, onSessionFailure = {})
            model.submitWithUnknownOutcome(server, 503)
            server.enqueueJson("""{"kind":"submitted"}""")
            model.approveShownReview()
            model.deactivate(card)
            model.check(card, refresh = true)
            model.activate(card)
            model.onConversationReopened(thread)
            model.onChatChanges(ChatChanges(resync = true))
            testScheduler.runCurrent()
            assertEquals(GmailAttachmentState.Unconfirmed, model.states.value[card])
            assertEquals(3, server.requestCount)

            model.deactivate(card)
            model.onConversationChanged(gmail)
            assertTrue(model.states.value.isEmpty())
            model.onConversationChanged(thread)
            model.activate(card)
            model.onConversationReopened(thread)
            model.onChatChanges(ChatChanges(resync = true))
            runCurrent()
            assertEquals(GmailAttachmentState.Unconfirmed, model.states.value[card])
            assertEquals(3, server.requestCount)
            model.check(card, refresh = true)
            model.waitFor(GmailAttachmentState.Submitted)
            server.expect("GET")
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun timedOutSubmissionStaysPendingThroughResyncAndFailedCheck() =
        withMockApiTransport { server, transport ->
            runTest {
                val model = attachmentModel(transport, onSessionFailure = {})
                model.submitWithUnknownOutcome(server, 408)
                model.onChatChanges(ChatChanges(resync = true))
                runCurrent()
                assertEquals(GmailAttachmentState.Unconfirmed, model.states.value[card])
                assertEquals(3, server.requestCount)

                model.check(card, refresh = true)
                withContext(Dispatchers.IO) { server.expect("GET") }
                model.onConversationReopened(thread)
                model.onChatChanges(ChatChanges(resync = true))
                server.enqueue("{}".toJsonResponse(409))
                model.waitFor(GmailAttachmentState.Unconfirmed)
                model.onChatChanges(ChatChanges(resync = true))
                model.approve(card, GmailAttachmentState.Review(GmailAccess.Ready))
                runCurrent()
                assertEquals(GmailAttachmentState.Unconfirmed, model.states.value[card])
                assertEquals(4, server.requestCount)

                server.enqueueJson(ready)
                model.check(card, refresh = true)
                model.waitForReview()
                server.expect("GET")
                assertEquals(5, server.requestCount)
            }
        }

    @Test
    fun historySettlesPendingSubmissionsBeforeOrAfterTheCardReturns() {
        for (delivery in FollowupDelivery.entries) withMockApiTransport { server, transport ->
            runTest {
                var recorded: FollowupDelivery? = null
                val model =
                    attachmentModel(transport, onSessionFailure = {}, recorded = { recorded })
                model.submitWithUnknownOutcome(server, 503)
                model.deactivate(card)
                model.onConversationChanged(null)
                model.onConversationChanged(thread)
                if (delivery == FollowupDelivery.Sent) recorded = delivery
                model.activate(card)
                if (recorded == null) {
                    assertEquals(GmailAttachmentState.Unconfirmed, model.states.value[card])
                    model.check(card, refresh = true)
                    withContext(Dispatchers.IO) { server.expect("GET") }
                    recorded = delivery
                    model.onHistoryChanged()
                    server.enqueueJson(ready)
                }
                model.onChatChanges(ChatChanges(resync = true))
                runCurrent()
                assertEquals(
                    if (delivery == FollowupDelivery.Sent) GmailAttachmentState.Submitted
                    else GmailAttachmentState.Closed,
                    model.states.value[card],
                )
                assertEquals(if (delivery == FollowupDelivery.Sent) 3 else 4, server.requestCount)
            }
        }
    }

    @Test
    fun onlyTheOriginalInputStaysPendingUntilWorkspaceClear() =
        withMockApiTransport { server, transport ->
            runTest {
                val model = attachmentModel(transport, onSessionFailure = {})
                val other = checkNotNull(GmailAttachmentRequest.parse(thread, mcp, url))
                model.submitWithUnknownOutcome(server, 503)
                model.deactivate(card)
                model.onConversationChanged(null)
                model.onConversationChanged(thread)
                val restored =
                    checkNotNull(
                        GmailAttachmentRequest.parse(thread, event, "https://app.okou.ai$url"),
                    )
                model.activate(restored)
                assertEquals(GmailAttachmentState.Unconfirmed, model.states.value[restored])
                server.enqueueJson(ready)
                model.activate(other)
                model.states.first { it[other] is GmailAttachmentState.Review }
                assertEquals(GmailAttachmentState.Unconfirmed, model.states.value[restored])
                model.deactivate(other)
                model.deactivate(restored)
                model.clear()
                assertTrue(model.states.value.isEmpty())
                server.enqueueJson(ready)
                model.activate(card)
                model.waitForReview()
                assertEquals(5, server.requestCount)
            }
        }

    @Test
    fun leavingDuringSubmissionKeepsTheInputPending() = withMockApiTransport { server, transport ->
        runTest {
            val model = attachmentModel(transport)
            server.enqueueJson(ready, ready)
            model.approveAfterReview()
            withContext(Dispatchers.IO) {
                server.expect("GET")
                server.expect("GET")
                server.expect("POST")
            }
            model.deactivate(card)
            model.onConversationChanged(null)
            server.enqueue(receipt.toJsonResponse(201))
            model.onConversationChanged(thread)
            model.activate(card)
            runCurrent()
            assertEquals(GmailAttachmentState.Unconfirmed, model.states.value[card])
            assertEquals(3, server.requestCount)
        }
    }

    private fun TestScope.attachmentModel(
        transport: ApiTransport,
        enabled: () -> Boolean = { true },
        authorize: suspend (GmailAccess.Connect) -> String? = { error("Unexpected connection") },
        onAccepted: (String) -> Unit = { error("Unexpected run") },
        onSessionFailure: (ApiFailure) -> Unit = { throw it },
        recorded: (GmailAttachmentRequest) -> FollowupDelivery? = { null },
    ) =
        GmailAttachmentModel(
            GmailAttachmentService(transport),
            this,
            enabled,
            authorize,
            onAccepted,
            onSessionFailure,
            recorded,
        )

    private fun GmailAttachmentModel.approveShownReview() = approve(card, states.value[card])

    private suspend fun GmailAttachmentModel.submitWithUnknownOutcome(
        server: MockWebServer,
        status: Int,
    ) {
        server.enqueueJson(ready, ready)
        server.enqueue("{}".toJsonResponse(status))
        approveAfterReview()
        val result = states.first { it[card] != GmailAttachmentState.Working }
        assertEquals(GmailAttachmentState.Unconfirmed, result[card])
        server.expect("GET")
        server.expect("GET")
        server.expect("POST")
        assertEquals(3, server.requestCount)
    }

    private suspend fun GmailAttachmentModel.approveAfterReview() {
        activate(card)
        waitForReview()
        approveShownReview()
    }

    private suspend fun GmailAttachmentModel.waitForReview() {
        states.first { it[card] is GmailAttachmentState.Review }
    }

    private suspend fun GmailAttachmentModel.waitFor(expected: GmailAttachmentState) {
        states.first { it[card] == expected }
    }

    private fun MockWebServer.expect(method: String, authorized: String? = null) {
        val request = requireRequest()
        assertEquals(method, request.method)
        assertEquals(path, request.path)
        if (method == "POST") {
            val expected = buildJsonObject {
                put("decision", "allow_once")
                put("sourceUrl", url)
                if (authorized != null) put("authorizedConnectionId", authorized)
            }
            assertEquals(expected, Json.parseToJsonElement(request.body.readUtf8()))
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class GmailAttachmentRetryBudgetTest {
    private val thread = "9dbdd2ce-c64a-49c9-af4a-5719b34001ec"
    private val event = "bcb59c72-c6c0-4bf9-91cb-7497cfaa1968"
    private val otherEvent = "76c95621-2609-4026-881a-e9cafe5d234f"
    private val url =
        "/chats/$thread#gmail-attachment?connectionId=$otherEvent&messageId=ab01&from=a%2Bb%40example.org&file=a+b.pdf"
    private val card = checkNotNull(GmailAttachmentRequest.parse(thread, event, "[Review]($url)"))
    private val otherCard =
        checkNotNull(GmailAttachmentRequest.parse(thread, otherEvent, "[Review]($url)"))
    private val ready = """{"kind":"ready"}"""
    private val add = """{"kind":"connect","email":"me@example.org","account":{"intent":"add"}}"""

    private fun TestScope.attachmentModel(
        transport: ApiTransport,
        onSessionFailure: (ApiFailure) -> Unit = {},
        recorded: (GmailAttachmentRequest) -> FollowupDelivery? = { null },
    ) =
        GmailAttachmentModel(
            GmailAttachmentService(transport),
            this,
            enabled = { true },
            authorize = { error("Unexpected connection") },
            onAccepted = { error("Unexpected run") },
            onSessionFailure = onSessionFailure,
            recorded = recorded,
        )

    @Test
    fun resyncDuringLastAttemptSettlesWithoutAnotherBudgetAndFollowsSuccess() {
        for (succeeds in listOf(false, true)) runTest {
            val attempts = mutableListOf<Long>()
            val last = SuspendGate()
            MockWebServer().use { server ->
                server.start()
                if (succeeds) {
                    server.enqueueJson(ready, add)
                } else {
                    server.enqueueJson(ready, ready)
                }
                ApiTransport(
                        server.url("/"),
                        tokens = {
                            attempts += testScheduler.currentTime
                            if (attempts.size == 3) last.hold()
                            if (attempts.size < 3 || attempts.size == 3 && !succeeds) {
                                throw ApiFailure.Http(429, null, null, 9)
                            }
                            "token"
                        },
                        version = "0.1.0",
                        dispatcher = StandardTestDispatcher(testScheduler),
                        allowLoopbackCleartext = true,
                    )
                    .use { transport ->
                        val model = attachmentModel(transport)
                        completeOnExit(last.release) {
                            model.activate(card)
                            advanceTimeBy(18_000)
                            runCurrent()
                            assertTrue(last.started.isCompleted)
                            assertEquals(listOf(0L, 9_000L, 18_000L), attempts)
                            advanceTimeBy(1)
                            model.onChatChanges(ChatChanges(resync = true))
                            last.release.complete(Unit)
                            if (succeeds) {
                                val expected =
                                    GmailAttachmentState.Review(
                                        GmailAccess.Connect("me@example.org", null),
                                    )
                                model.states.first { it[card] == expected }
                            } else {
                                advanceUntilIdle()
                            }
                        }
                        if (succeeds) {
                            assertEquals(listOf(0L, 9_000L, 18_000L, 18_001L), attempts)
                            assertEquals(2, server.requestCount)
                        } else {
                            assertEquals(listOf(0L, 9_000L, 18_000L), attempts)
                            assertEquals(GmailAttachmentState.Unavailable, model.states.value[card])
                            assertEquals(0, server.requestCount)

                            model.activate(otherCard)
                            model.states.first { it[otherCard] is GmailAttachmentState.Review }
                            model.check(card, refresh = true)
                            model.states.first { it[card] is GmailAttachmentState.Review }
                            assertEquals(2, server.requestCount)
                        }
                    }
            }
        }
    }

    @Test
    fun unconfirmedSubmissionExplicitCheckBoundsRetriesWithoutEnablingAutoChecks() = runTest {
        val checkAttempts = mutableListOf<Long>()
        val last = SuspendGate()
        var rateLimitChecks = false
        MockWebServer().use { server ->
            server.start()
            server.enqueueJson(ready, ready)
            server.enqueue("{}".toJsonResponse(503))
            ApiTransport(
                    server.url("/"),
                    tokens = {
                        if (!rateLimitChecks) return@ApiTransport "token"
                        checkAttempts += testScheduler.currentTime
                        if (checkAttempts.size == 3) last.hold()
                        throw ApiFailure.Http(429, null, null, 9)
                    },
                    version = "0.1.0",
                    dispatcher = StandardTestDispatcher(testScheduler),
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    val model = attachmentModel(transport)
                    model.activate(card)
                    model.states.first { it[card] is GmailAttachmentState.Review }
                    model.approve(card, model.states.value[card])
                    model.states.first { it[card] == GmailAttachmentState.Unconfirmed }
                    runCurrent()
                    assertEquals(3, server.requestCount)

                    rateLimitChecks = true
                    completeOnExit(last.release) {
                        model.check(card, refresh = true)
                        advanceTimeBy(18_000)
                        runCurrent()
                        assertTrue(last.started.isCompleted)
                        assertEquals(listOf(0L, 9_000L, 18_000L), checkAttempts)
                        advanceTimeBy(1)
                        model.onChatChanges(ChatChanges(resync = true))
                        model.check(card, refresh = true)
                        last.release.complete(Unit)
                        advanceUntilIdle()
                    }
                    assertEquals(listOf(0L, 9_000L, 18_000L), checkAttempts)
                    assertEquals(GmailAttachmentState.Unconfirmed, model.states.value[card])

                    model.onChatChanges(ChatChanges(resync = true))
                    model.onConversationReopened(thread)
                    model.deactivate(card)
                    model.activate(card)
                    model.approve(card, GmailAttachmentState.Review(GmailAccess.Ready))
                    advanceUntilIdle()
                    assertEquals(listOf(0L, 9_000L, 18_000L), checkAttempts)
                    assertEquals(GmailAttachmentState.Unconfirmed, model.states.value[card])
                    assertEquals(3, server.requestCount)

                    rateLimitChecks = false
                    server.enqueueJson(ready)
                    model.check(card, refresh = true)
                    model.states.first { it[card] is GmailAttachmentState.Review }
                    assertEquals(4, server.requestCount)
                }
        }
    }

    @Test
    fun pausedAttachmentRetryRetiresOnReceiptOrClearAndNewCardStartsIndependently() {
        runTest {
            val attempts = mutableListOf<Long>()
            var recorded: FollowupDelivery? = null
            ApiTransport(
                    "https://api.example/".toHttpUrl(),
                    tokens = {
                        attempts += testScheduler.currentTime
                        throw ApiFailure.Http(429, null, null, 9)
                    },
                    version = "0.1.0",
                    dispatcher = StandardTestDispatcher(testScheduler),
                )
                .use { transport ->
                    val model = attachmentModel(transport, recorded = { recorded })
                    model.activate(card)
                    advanceTimeBy(1_000)
                    model.deactivate(card)
                    recorded = FollowupDelivery.Revoked
                    model.onHistoryChanged()
                    advanceTimeBy(1_000)
                    model.activate(card)
                    advanceTimeBy(20_000)
                    runCurrent()

                    assertEquals(listOf(0L), attempts)
                    assertEquals(GmailAttachmentState.Closed, model.states.value[card])
                }
        }
        runTest {
            val attempts = mutableListOf<Long>()
            ApiTransport(
                    "https://api.example/".toHttpUrl(),
                    tokens = {
                        attempts += testScheduler.currentTime
                        throw ApiFailure.Http(429, null, null, 9)
                    },
                    version = "0.1.0",
                    dispatcher = StandardTestDispatcher(testScheduler),
                )
                .use { transport ->
                    val model = attachmentModel(transport)
                    model.activate(card)
                    advanceTimeBy(1_000)
                    model.deactivate(card)
                    model.activate(otherCard)
                    runCurrent()
                    assertEquals(listOf(0L, 1_000L), attempts)

                    model.clear()
                    advanceTimeBy(20_000)
                    runCurrent()
                    assertEquals(listOf(0L, 1_000L), attempts)
                    assertTrue(model.states.value.isEmpty())
                }
        }
    }
}
