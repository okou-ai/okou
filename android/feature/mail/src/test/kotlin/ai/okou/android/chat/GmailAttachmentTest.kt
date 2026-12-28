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
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class GmailAttachmentTest {
    private val thread = "9dbdd2ce-c64a-49c9-af4a-5719b34001ec"
    private val event = "bcb59c72-c6c0-4bf9-91cb-7497cfaa1968"
    private val mcp = "76c95621-2609-4026-881a-e9cafe5d234f"
    private val url =
        "/chats/$thread#gmail-attachment?connectionId=$mcp&messageId=ab01&from=a%2Bb%40example.org&file=a+b.pdf&file=%E5%9B%BE%2B.png"
    private val card = checkNotNull(GmailAttachmentRequest.parse(thread, event, "[Review]($url)"))
    private val path = "/api/web/chats/$thread/gmail-attachments/$event"
    private val ready = """{"kind":"ready"}"""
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

    @OptIn(ExperimentalCoroutinesApi::class)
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
            server.enqueue("{}".toJsonResponse(409))
            model.onChatChanges(ChatChanges(connectorAccountAccess = true))
            model.waitFor(GmailAttachmentState.Unavailable)
            model.approve(card, GmailAttachmentState.Review(GmailAccess.Ready))
            assertEquals(GmailAttachmentState.Unavailable, model.states.value[card])
            server.enqueueJson("""{"kind":"submitted"}""")
            model.onChatChanges(ChatChanges(mailConnectorSlugs = setOf("google-gmail-mcp")))
            model.waitFor(GmailAttachmentState.Submitted)
            model.onChatChanges(ChatChanges(resync = true))
            runCurrent()
            assertEquals(6, server.requestCount)
            repeat(6) { server.expect("GET") }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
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
    fun disabledDoesNothingAndCancelClosesReview() = withMockApiTransport { server, transport ->
        runTest {
            var enabled = false
            val model = attachmentModel(transport, enabled = { enabled })
            model.check(card)
            model.approveShownReview()
            enabled = true
            server.enqueueJson(ready)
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
    fun aRestoredRejectionClosesTheCardWithoutAnAccessRequest() =
        withMockApiTransport { server, transport ->
            runTest {
                val model =
                    GmailAttachmentModel(
                        GmailAttachmentService(transport),
                        this,
                        { true },
                        { error("Unexpected local submission") },
                        { throw it },
                        recorded = { FollowupDelivery.Rejected },
                    )
                model.check(card)
                model.check(card, refresh = true)
                model.approveShownReview()
                testScheduler.advanceUntilIdle()
                assertEquals(GmailAttachmentState.Closed, model.states.value[card])
                assertEquals(0, server.requestCount)
            }
        }

    @Test
    fun anotherDevicesSubmissionCannotRepeat() = withMockApiTransport { server, transport ->
        runTest {
            val model = attachmentModel(transport)
            server.enqueueJson(ready)
            server.enqueueJson("""{"kind":"submitted"}""")
            model.approveAfterReview()
            model.waitFor(GmailAttachmentState.Submitted)
            model.approveShownReview()
            repeat(2) { server.expect("GET") }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun aMismatchedReceiptCannotConfirmSubmission() = withMockApiTransport { server, transport ->
        runTest {
            val model = attachmentModel(transport, onSessionFailure = {})
            repeat(2) { server.enqueueJson(ready) }
            server.enqueue(receipt.replace(thread, event).toJsonResponse(201))
            model.approveAfterReview()
            model.waitFor(GmailAttachmentState.Unconfirmed)
            model.approveShownReview()
            repeat(2) { server.expect("GET") }
            server.expect("POST")
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun failedRevalidationCannotImplyThatFilesWereSubmitted() =
        withMockApiTransport { server, transport ->
            runTest {
                val model = attachmentModel(transport, onSessionFailure = {})
                server.enqueueJson(ready)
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
            repeat(2) { server.enqueueJson(ready) }
            server.enqueue("{}".toJsonResponse(503))
            server.enqueueJson("""{"kind":"submitted"}""")
            model.approveAfterReview()
            model.waitFor(GmailAttachmentState.Unconfirmed)
            model.approveShownReview()
            model.activate(card)
            model.onConversationReopened(thread)
            model.onChatChanges(ChatChanges(resync = true))
            testScheduler.runCurrent()
            assertEquals(GmailAttachmentState.Unconfirmed, model.states.value[card])
            assertEquals(3, server.requestCount)
            model.check(card, refresh = true)
            model.waitFor(GmailAttachmentState.Submitted)
            server.expect("GET")
            server.expect("GET")
            server.expect("POST")
            server.expect("GET")
            assertEquals(4, server.requestCount)
        }
    }

    private fun TestScope.attachmentModel(
        transport: ApiTransport,
        enabled: () -> Boolean = { true },
        onAccepted: (String) -> Unit = { error("Unexpected run") },
        onSessionFailure: (ApiFailure) -> Unit = { throw it },
    ) =
        GmailAttachmentModel(
            GmailAttachmentService(transport),
            this,
            enabled,
            onAccepted,
            onSessionFailure,
        )

    private fun GmailAttachmentModel.approveShownReview() = approve(card, states.value[card])

    private suspend fun GmailAttachmentModel.approveAfterReview() {
        check(card)
        waitForReview()
        approveShownReview()
    }

    private suspend fun GmailAttachmentModel.waitForReview() {
        states.first { it[card] is GmailAttachmentState.Review }
    }

    private suspend fun GmailAttachmentModel.waitFor(expected: GmailAttachmentState) {
        states.first { it[card] == expected }
    }

    private fun MockWebServer.expect(method: String) {
        val request = requireRequest()
        assertEquals(method, request.method)
        assertEquals(path, request.path)
        if (method == "POST") {
            val expected = buildJsonObject {
                put("decision", "allow_once")
                put("sourceUrl", url)
            }
            assertEquals(expected, Json.parseToJsonElement(request.body.readUtf8()))
        }
    }
}
