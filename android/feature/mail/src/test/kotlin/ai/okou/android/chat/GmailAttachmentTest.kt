package ai.okou.android.chat

import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import ai.okou.android.withMockApiTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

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

    @Test
    fun disabledDoesNothingAndCancelDoesNotStartOAuth() =
        withMockApiTransport { server, transport ->
            runTest {
                var enabled = false
                val model =
                    GmailAttachmentModel(
                        GmailAttachmentService(transport),
                        this,
                        { enabled },
                        { error("Unexpected connection") },
                        { error("Unexpected run") },
                        { throw it },
                    )
                model.check(card)
                model.approve(card)
                enabled = true
                server.enqueue(jsonResponse(add))
                model.check(card)
                model.waitForReview()
                model.cancel(card)
                model.approve(card)
                model.check(card, refresh = true)
                assertEquals(GmailAttachmentState.Closed, model.states.value[card])
                server.expect("GET")
                assertEquals(1, server.requestCount)
            }
        }

    @Test
    fun readyDoubleTapAndResumeOnlySubmitOnce() = withMockApiTransport { server, transport ->
        runTest {
            val accepted = mutableListOf<String>()
            val model =
                GmailAttachmentModel(
                    GmailAttachmentService(transport),
                    this,
                    { true },
                    { error("Unexpected connection") },
                    { accepted.add(it) },
                    { throw it },
                )
            server.enqueue(jsonResponse(ready))
            server.enqueue(jsonResponse(ready))
            server.enqueue(jsonResponse(receipt).setResponseCode(201))
            model.check(card)
            model.waitForReview()
            model.approve(card)
            model.approve(card)
            model.check(card, refresh = true)
            model.waitFor(GmailAttachmentState.Submitted)
            model.approve(card)
            model.check(card, refresh = true)
            server.expect("GET")
            server.expect("GET")
            server.expect("POST")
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
                    GmailAttachmentModel(
                        GmailAttachmentService(transport),
                        this,
                        { true },
                        {
                            check(opened.complete(it))
                            oauth.await()
                        },
                        { assertEquals(thread, it) },
                        { throw it },
                    )
                server.enqueue(jsonResponse(initial))
                server.enqueue(jsonResponse(initial))
                if (initial == ready) server.enqueue(jsonResponse(reconnect))
                server.enqueue(jsonResponse(receipt).setResponseCode(201))
                model.check(card)
                model.waitForReview()
                model.approve(card)
                val intent = opened.await()
                assertEquals(if (initial == ready) gmail else null, intent.reconnectId)
                model.approve(card)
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
                val model =
                    GmailAttachmentModel(
                        GmailAttachmentService(transport),
                        this,
                        { true },
                        { id },
                        { error("Unexpected run") },
                        { throw it },
                    )
                repeat(2) { server.enqueue(jsonResponse(reconnect)) }
                model.check(card)
                model.waitForReview()
                model.approve(card)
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
                    GmailAttachmentModel(
                        GmailAttachmentService(transport),
                        this,
                        { enabled },
                        {
                            opened.complete(Unit)
                            receipt.await()
                        },
                        { error("Unexpected run") },
                        { throw it },
                    )
                repeat(2) { server.enqueue(jsonResponse(add)) }
                model.check(card)
                model.waitForReview()
                model.approve(card)
                opened.await()
                if (exit) model.clear() else enabled = false
                receipt.complete(gmail)
                testScheduler.advanceUntilIdle()
                server.expect("GET")
                server.expect("GET")
                assertEquals(2, server.requestCount)
                model.clear()
                assertEquals(
                    emptyMap<GmailAttachmentRequest, GmailAttachmentState>(),
                    model.states.value,
                )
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
                    GmailAttachmentModel(
                        GmailAttachmentService(transport),
                        this,
                        { true },
                        {
                            opened.complete(Unit)
                            result.await()
                        },
                        { error("Unexpected local submission") },
                        { throw it },
                        recorded = { receipt },
                    )
                repeat(2) { server.enqueue(jsonResponse(add)) }
                model.check(card)
                model.waitForReview()
                model.approve(card)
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
                val model =
                    GmailAttachmentModel(
                        GmailAttachmentService(transport),
                        this,
                        { true },
                        { error("Unexpected connection") },
                        { error("Unexpected local submission") },
                        { throw it },
                        recorded = { FollowupDelivery.Rejected },
                    )
                model.check(card)
                model.check(card, refresh = true)
                model.approve(card)
                testScheduler.advanceUntilIdle()
                assertEquals(GmailAttachmentState.Closed, model.states.value[card])
                assertEquals(0, server.requestCount)
            }
        }

    @Test
    fun changedAccessRequiresFreshReviewAndAnotherDevicesSubmissionCannotRepeat() =
        withMockApiTransport { server, transport ->
            runTest {
                val model =
                    GmailAttachmentModel(
                        GmailAttachmentService(transport),
                        this,
                        { true },
                        { error("Unexpected OAuth") },
                        { error("Unexpected run") },
                        { throw it },
                    )
                server.enqueue(jsonResponse(ready))
                server.enqueue(jsonResponse(add))
                server.enqueue(jsonResponse("""{"kind":"submitted"}"""))
                model.check(card)
                model.waitForReview()
                model.approve(card)
                model.waitFor(
                    GmailAttachmentState.Review(GmailAccess.Connect("me@example.org", null)),
                )
                model.approve(card)
                model.waitFor(GmailAttachmentState.Submitted)
                model.approve(card)
                repeat(3) { server.expect("GET") }
                assertEquals(3, server.requestCount)
            }
        }

    @Test
    fun rejectedExpiredOrUnverifiedGrantCannotStartAnotherOAuth() {
        for (code in listOf(403, 409, 410, 200, 201)) withMockApiTransport { server, transport ->
            runTest {
                val model =
                    GmailAttachmentModel(
                        GmailAttachmentService(transport),
                        this,
                        { true },
                        { gmail },
                        { error("Unexpected run") },
                        {},
                    )
                repeat(2) { server.enqueue(jsonResponse(add)) }
                val body = if (code == 201) receipt.replace(thread, event) else reconnect
                server.enqueue(jsonResponse(body).setResponseCode(code))
                model.check(card)
                model.waitForReview()
                model.approve(card)
                model.waitFor(
                    if (code >= 400) GmailAttachmentState.Unavailable
                    else GmailAttachmentState.Unconfirmed,
                )
                model.approve(card)
                assertEquals(3, server.requestCount)
            }
        }
    }

    @Test
    fun failedRevalidationCannotOpenOAuthOrImplyThatFilesWereSubmitted() =
        withMockApiTransport { server, transport ->
            runTest {
                val model =
                    GmailAttachmentModel(
                        GmailAttachmentService(transport),
                        this,
                        { true },
                        { error("Unexpected OAuth") },
                        { error("Unexpected run") },
                        {},
                    )
                server.enqueue(jsonResponse(add))
                server.enqueue(jsonResponse("{}").setResponseCode(503))
                model.check(card)
                model.waitForReview()
                model.approve(card)
                model.waitFor(GmailAttachmentState.Unavailable)
                model.approve(card)
                repeat(2) { server.expect("GET") }
                assertEquals(2, server.requestCount)
            }
        }

    @Test
    fun unknownWriteOnlyReadsBackOnExplicitCheck() = withMockApiTransport { server, transport ->
        runTest {
            val model =
                GmailAttachmentModel(
                    GmailAttachmentService(transport),
                    this,
                    { true },
                    { error("Unexpected connection") },
                    { error("Unexpected local send") },
                    {},
                )
            repeat(2) { server.enqueue(jsonResponse(ready)) }
            server.enqueue(jsonResponse("{}").setResponseCode(503))
            server.enqueue(jsonResponse("""{"kind":"submitted"}"""))
            model.check(card)
            model.waitForReview()
            model.approve(card)
            model.waitFor(GmailAttachmentState.Unconfirmed)
            model.approve(card)
            model.check(card, refresh = true)
            model.waitFor(GmailAttachmentState.Submitted)
            server.expect("GET")
            server.expect("GET")
            server.expect("POST")
            server.expect("GET")
            assertEquals(4, server.requestCount)
        }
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
