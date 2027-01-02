package ai.okou.android.api

import ai.okou.android.*
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class HttpTransportTest {
    @Test
    fun retryAfterDoesNotRoundDownAValidServerDate() {
        val date = "Tue, 15 Nov 1994 08:12:31 GMT"
        val deadline = 784_887_151_000L

        assertEquals(1L, retryAfter(date, nowMillis = deadline - 500))
        assertEquals(2L, retryAfter(date, nowMillis = deadline - 1_500))
        assertEquals(1L, retryAfter(date, nowMillis = deadline - 1_000))
        assertEquals(0L, retryAfter(date, nowMillis = deadline + 500))
    }

    @Test
    fun retryAfterRequiresACompleteDelayOrDate() {
        assertEquals(0L, retryAfter("0"))
        assertEquals(1L, retryAfter("1"))
        assertEquals(1L, retryAfter(" 1\t"))
        assertNull(retryAfter("+1"))
        assertNull(retryAfter("-1"))
        assertNull(retryAfter("Tue, 15 Nov 1994 08:12:31 GMT, 7"))
    }

    @Test
    fun closeShutsDownTheDispatcherBeforeIdleTlsEvictionCompletes(): Unit =
        FixtureHttpsServer().use { fixture ->
            fixture.server.enqueueBody("ok")
            fixture.server.start()
            val executor = Executors.newSingleThreadExecutor()
            val client = httpClient().dispatcher(okhttp3.Dispatcher(executor)).build()
            val allowEviction = CountDownLatch(1)
            try {
                val request = Request.Builder().url(fixture.server.url("/")).build()
                client.newCall(request).execute().use { assertEquals("ok", it.body.string()) }
                assertEquals(1, client.connectionPool.idleConnectionCount())

                executor.execute { allowEviction.await(10, TimeUnit.SECONDS) }
                client.closeTransport()
                assertTrue(executor.isShutdown)
                assertEquals(1, client.connectionPool.idleConnectionCount())

                allowEviction.countDown()
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
                assertEquals(0, client.connectionPool.connectionCount())
            } finally {
                allowEviction.countDown()
                executor.shutdown()
                client.connectionPool.evictAll()
            }
        }

    @Test
    fun cancellingAnArchiveWhileItsBodyIsIncompleteClosesTheStreamingRead() = runTest {
        val entered = CompletableDeferred<Unit>()
        val exited = CompletableDeferred<Unit>()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("x").setHeader("Content-Length", "1024"))
            server.start()
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                val request = async {
                    transfers.downloadArchive(server.url("/archive").toString()) { stream ->
                        assertEquals('x'.code, stream.read())
                        entered.complete(Unit)
                        try {
                            stream.readBytes()
                        } finally {
                            exited.complete(Unit)
                        }
                    }
                }
                try {
                    entered.await()
                    request.cancelAndJoin()
                    exited.await()
                    assertTrue(request.isCancelled)
                } finally {
                    withContext(NonCancellable) { request.cancelAndJoin() }
                }
            }
        }
    }
}
