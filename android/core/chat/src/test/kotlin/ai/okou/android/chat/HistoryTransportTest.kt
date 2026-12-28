package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class HistoryTransportTest {
    private fun MockWebServer.historyTransport(readTimeout: Duration? = null) =
        ApiTransport(
            url("/"),
            WorkspaceTokenProvider { "fixture-token" },
            version = "0.1.0",
            callTimeout = 1.seconds,
            allowLoopbackCleartext = true,
            readTimeout = readTimeout,
        )

    @Test
    fun progressingHistoryAndArchiveReadsOutliveTheOrdinaryControlBudget() = runTest {
        val payload = """{"content":"${"x".repeat(1_600)}","error":"retained diagnostic"}"""
        val wire = historyEventWire(type = "run.failed", payload = payload)
        // The content alone spans at least 24 intervals (1.2 s), exceeding the one-second budget.
        fun progressingBody(body: String) =
            MockResponse().setBody(body).throttleBody(64, 50, TimeUnit.MILLISECONDS)

        MockWebServer().use { server ->
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        when (request.requestUrl!!.encodedPath) {
                            "/api/chat/events/catch-up" ->
                                progressingBody(
                                    """{"events":{"$CHAT_PERSONAL":[$wire]},"notFoundThreads":[]}""",
                                )
                            "/archive" -> progressingBody("$wire\n")
                            else -> MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                        }
                }
            server.start()
            server.historyTransport().use { transport ->
                val api = ApiClient(transport)
                SignedTransferClient(callTimeout = 1.seconds, allowLoopbackCleartext = true).use {
                    transfers ->
                    val history = async {
                        api.historyCatchUp(mapOf(CHAT_PERSONAL to HistoryCursor()))
                    }
                    val archive = async {
                        transfers.download(server.url("/archive"), ::readHistoryNdjson)
                    }
                    val control = expectFailure<ApiFailure.Network> { api.markAllRead() }
                    assertTrue(control.cause is InterruptedIOException)
                    val event =
                        history.await().toHistoryBatch().events.getValue(CHAT_PERSONAL).single()
                    assertEquals("run.failed", event.type)
                    assertEquals(HistoryEvent.decode(wire), event)
                    assertEquals(HistoryEvent.decode(wire), archive.await().single())
                    assertEquals(3, server.requestCount)
                }
            }
        }
    }

    @Test
    fun stalledSuccessfulReadsRetainTheSocketReadIdleTimeout() = runTest {
        MockWebServer().use { server ->
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest) =
                        MockResponse().setBody("").setHeader("Content-Length", "1")
                }
            server.start()
            val idleTimeout = 500.milliseconds
            server.historyTransport(idleTimeout).use { transport ->
                val api = ApiClient(transport)
                val client =
                    SignedTransferClient(
                        callTimeout = 1.seconds,
                        allowLoopbackCleartext = true,
                        readTimeout = idleTimeout,
                    )
                client.use { transfers ->
                    val history = async {
                        expectFailure<ApiFailure.Network> {
                            api.historyCatchUp(mapOf(CHAT_PERSONAL to HistoryCursor()))
                        }
                    }
                    val archive = async {
                        expectFailure<SocketTimeoutException> {
                            transfers.download(server.url("/archive"), ::readHistoryNdjson)
                        }
                    }
                    assertTrue(history.await().cause is SocketTimeoutException)
                    archive.await()
                    assertEquals(2, server.requestCount)
                }
            }
        }
    }
}
