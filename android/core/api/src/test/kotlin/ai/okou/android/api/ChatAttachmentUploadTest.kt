package ai.okou.android.api

import ai.okou.android.*
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChatAttachmentUploadTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun singlePutRetriesReusePreparedUrlWithoutRepeatingPrepare() = runTest {
        val file = folder.newFile("photo.bin").apply { writeBytes(ByteArray(32) { it.toByte() }) }
        val prepareCalls = AtomicInteger(0)
        val putCalls = AtomicInteger(0)
        val completeCalls = AtomicInteger(0)
        lateinit var baseUrl: String
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (request.requestUrl!!.encodedPath) {
                        "/api/uploads/prepare" -> {
                            prepareCalls.incrementAndGet()
                            prepareSingleJson(baseUrl, file.name, file.length()).toJsonResponse()
                        }
                        "/put/file" ->
                            when (putCalls.incrementAndGet()) {
                                1 ->
                                    MockResponse()
                                        .setResponseCode(503)
                                        .setHeader("Retry-After", "0")
                                2 -> MockResponse().setResponseCode(425)
                                3,
                                4 ->
                                    MockResponse()
                                        .setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                                else -> MockResponse().setResponseCode(204)
                            }
                        "/api/uploads/complete" -> {
                            completeCalls.incrementAndGet()
                            completeSingleJson(file.name, file.length()).toJsonResponse()
                        }
                        else -> error("Unexpected path ${request.path}")
                    }
            }
        withMockApiTransport(dispatcher = dispatcher) { server, transport ->
            baseUrl = server.url("/").toString().trimEnd('/')
            val api = ApiClient(transport)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                val result =
                    uploadChatAttachment(
                        api,
                        transfers,
                        file,
                        file.name,
                        "application/octet-stream",
                        file.length(),
                    ) {}
                assertEquals(UPLOAD_ID, result.id)
                assertEquals(file.length(), result.size)
            }
        }
        assertEquals(1, prepareCalls.get())
        assertEquals(5, putCalls.get())
        assertEquals(1, completeCalls.get())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun permanentTransferAndLocalStagingFailuresFailImmediatelyWithoutRetry() = runTest {
        val file = folder.newFile("forbidden.bin").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val prepareCalls = AtomicInteger(0)
        val putCalls = AtomicInteger(0)
        val completeCalls = AtomicInteger(0)
        lateinit var baseUrl: String
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (request.requestUrl!!.encodedPath) {
                        "/api/uploads/prepare" -> {
                            prepareCalls.incrementAndGet()
                            val size = if (prepareCalls.get() == 1) 4L else 16L
                            prepareSingleJson(baseUrl, file.name, size).toJsonResponse()
                        }
                        "/put/file" -> {
                            putCalls.incrementAndGet()
                            MockResponse().setResponseCode(403)
                        }
                        "/api/uploads/complete" -> {
                            completeCalls.incrementAndGet()
                            completeSingleJson(file.name, 4L).toJsonResponse()
                        }
                        else -> error("Unexpected path ${request.path}")
                    }
            }
        withMockApiTransport(dispatcher = dispatcher) { server, transport ->
            baseUrl = server.url("/").toString().trimEnd('/')
            val api = ApiClient(transport)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                val forbidden =
                    expectFailure<SignedTransferHttpException> {
                        uploadChatAttachment(
                            api,
                            transfers,
                            file,
                            file.name,
                            "application/octet-stream",
                            4L,
                        ) {}
                    }
                assertEquals(403, forbidden.status)
                assertEquals(1, prepareCalls.get())
                assertEquals(1, putCalls.get())
                assertEquals(0, completeCalls.get())

                val truncated =
                    expectFailure<IOException> {
                        uploadChatAttachment(
                            api,
                            transfers,
                            file,
                            file.name,
                            "application/octet-stream",
                            16L,
                        ) {}
                    }
                assertTrue(truncated.message.orEmpty().contains("staging ended early"))
                assertEquals(2, prepareCalls.get())
                assertEquals(0, completeCalls.get())
                assertEquals(0L, testScheduler.currentTime)
            }
        }
    }

    @Test
    fun prepareAndCompleteRetryTransientApiAnd425ErrorsWithoutRepeatingUpload() = runTest {
        val file = folder.newFile("complete.bin").apply { writeBytes(byteArrayOf(7, 8, 9)) }
        val prepareCalls = AtomicInteger(0)
        val putCalls = AtomicInteger(0)
        val completeCalls = AtomicInteger(0)
        lateinit var baseUrl: String
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (request.requestUrl!!.encodedPath) {
                        "/api/uploads/prepare" ->
                            if (prepareCalls.incrementAndGet() == 1) {
                                MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
                            } else {
                                prepareSingleJson(baseUrl, file.name, file.length())
                                    .toJsonResponse()
                            }
                        "/put/file" -> {
                            putCalls.incrementAndGet()
                            MockResponse().setResponseCode(204)
                        }
                        "/api/uploads/complete" ->
                            when (completeCalls.incrementAndGet()) {
                                1 ->
                                    MockResponse()
                                        .setResponseCode(425)
                                        .setHeader("Retry-After", "0")
                                2 ->
                                    MockResponse()
                                        .setResponseCode(503)
                                        .setHeader("Retry-After", "0")
                                else ->
                                    completeSingleJson(file.name, file.length()).toJsonResponse()
                            }
                        else -> error("Unexpected path ${request.path}")
                    }
            }
        withMockApiTransport(dispatcher = dispatcher) { server, transport ->
            baseUrl = server.url("/").toString().trimEnd('/')
            val api = ApiClient(transport)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                val result =
                    uploadChatAttachment(
                        api,
                        transfers,
                        file,
                        file.name,
                        "application/octet-stream",
                        file.length(),
                    ) {}
                assertEquals(UPLOAD_ID, result.id)
            }
        }
        assertEquals(2, prepareCalls.get())
        assertEquals(1, putCalls.get())
        assertEquals(3, completeCalls.get())
    }

    @Test
    fun progressCapsAt99DuringPutAndReaches100OnlyBeforeComplete() = runTest {
        val payload = folder.newFile("payload.bin").apply { writeBytes(ByteArray(64 * 1024) { 1 }) }
        val empty = folder.newFile("empty.bin")

        suspend fun verifyProgressPhase(file: File, expectedInFlightPercent: Int) {
            val putEntered = CompletableDeferred<Unit>()
            val reachedExpected = CompletableDeferred<Unit>()
            val putRelease = CountDownLatch(1)
            val completeEntered = CompletableDeferred<Unit>()
            val completeRelease = CountDownLatch(1)
            val progressEvents = CopyOnWriteArrayList<Int>()
            lateinit var baseUrl: String
            val dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        when (request.requestUrl!!.encodedPath) {
                            "/api/uploads/prepare" ->
                                prepareSingleJson(baseUrl, file.name, file.length())
                                    .toJsonResponse()
                            "/put/file" -> {
                                putEntered.complete(Unit)
                                check(putRelease.await(5, TimeUnit.SECONDS))
                                MockResponse().setResponseCode(204)
                            }
                            "/api/uploads/complete" -> {
                                completeEntered.complete(Unit)
                                check(completeRelease.await(5, TimeUnit.SECONDS))
                                completeSingleJson(file.name, file.length()).toJsonResponse()
                            }
                            else -> error("Unexpected path ${request.path}")
                        }
                }
            withMockApiTransport(dispatcher = dispatcher) { server, transport ->
                baseUrl = server.url("/").toString().trimEnd('/')
                val api = ApiClient(transport)
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    releaseLatches(putRelease, completeRelease) {
                        val job =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                uploadChatAttachment(
                                    api,
                                    transfers,
                                    file,
                                    file.name,
                                    "application/octet-stream",
                                    file.length(),
                                ) { percent ->
                                    progressEvents += percent
                                    if (percent == expectedInFlightPercent) {
                                        reachedExpected.complete(Unit)
                                    }
                                }
                            }
                        putEntered.await()
                        reachedExpected.await()
                        assertEquals(expectedInFlightPercent, progressEvents.last())
                        assertFalse(100 in progressEvents)
                        putRelease.countDown()

                        completeEntered.await()
                        assertEquals(100, progressEvents.last())
                        completeRelease.countDown()

                        assertEquals(UPLOAD_ID, job.await().id)
                        assertEquals(0, progressEvents.first())
                        assertEquals(progressEvents.sorted(), progressEvents.toList())
                    }
                }
            }
        }

        verifyProgressPhase(payload, expectedInFlightPercent = 99)
        verifyProgressPhase(empty, expectedInFlightPercent = 0)
    }

    @Test
    fun multipartUploadsRunPartsConcurrentlyAndRetryFailedPartWithoutAbort() = runTest {
        val chunk = 5L * 1024 * 1024
        val size = chunk + 16L
        val file = folder.newFile("large.bin")
        RandomAccessFile(file, "rw").use { it.setLength(size) }

        val part1Arrived = CountDownLatch(1)
        val part2Arrived = CountDownLatch(1)
        val part1Calls = AtomicInteger(0)
        val part2Calls = AtomicInteger(0)
        val abortCalls = AtomicInteger(0)
        val completeCalls = AtomicInteger(0)
        val progressEvents = CopyOnWriteArrayList<Int>()
        lateinit var baseUrl: String
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (request.requestUrl!!.encodedPath) {
                        "/api/uploads/prepare" ->
                            prepareMultipartJson(baseUrl, file.name, size, chunk).toJsonResponse()
                        "/put/part1" ->
                            if (part1Calls.incrementAndGet() == 1) {
                                part1Arrived.countDown()
                                check(part2Arrived.await(5, TimeUnit.SECONDS))
                                MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
                            } else {
                                MockResponse().setResponseCode(204)
                            }
                        "/put/part2" -> {
                            part2Calls.incrementAndGet()
                            part2Arrived.countDown()
                            check(part1Arrived.await(5, TimeUnit.SECONDS))
                            MockResponse().setResponseCode(204)
                        }
                        "/api/uploads/multipart/complete" -> {
                            completeCalls.incrementAndGet()
                            """{"id":"$UPLOAD_ID","url":"$ARTIFACT_URL"}""".toJsonResponse()
                        }
                        "/api/uploads/multipart/abort" -> {
                            abortCalls.incrementAndGet()
                            """{"id":"$UPLOAD_ID"}""".toJsonResponse()
                        }
                        else -> error("Unexpected path ${request.path}")
                    }
            }
        withMockApiTransport(dispatcher = dispatcher) { server, transport ->
            baseUrl = server.url("/").toString().trimEnd('/')
            val api = ApiClient(transport)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                releaseLatches(part1Arrived, part2Arrived) {
                    val result =
                        uploadChatAttachment(
                            api,
                            transfers,
                            file,
                            file.name,
                            "application/octet-stream",
                            size,
                        ) { percent ->
                            progressEvents += percent
                        }
                    assertEquals(UPLOAD_ID, result.id)
                    assertEquals(size, result.size)
                }
            }
        }
        assertEquals(2, part1Calls.get())
        assertEquals(1, part2Calls.get())
        assertEquals(0, abortCalls.get())
        assertEquals(1, completeCalls.get())
        assertEquals(0, progressEvents.first())
        assertEquals(100, progressEvents.last())
        assertEquals(progressEvents.sorted(), progressEvents.toList())
    }

    @Test
    fun multipartUploadAbortsWhenPartRetriesExhaust() = runTest {
        val chunk = 5L * 1024 * 1024
        val size = chunk + 16L
        val file = folder.newFile("exhaust.bin")
        RandomAccessFile(file, "rw").use { it.setLength(size) }

        val part1Calls = AtomicInteger(0)
        val abortCalls = AtomicInteger(0)
        val completeCalls = AtomicInteger(0)
        val progressEvents = CopyOnWriteArrayList<Int>()
        lateinit var baseUrl: String
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (request.requestUrl!!.encodedPath) {
                        "/api/uploads/prepare" ->
                            prepareMultipartJson(baseUrl, file.name, size, chunk).toJsonResponse()
                        "/put/part1" -> {
                            part1Calls.incrementAndGet()
                            MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
                        }
                        "/put/part2" -> MockResponse().setResponseCode(204)
                        "/api/uploads/multipart/complete" -> {
                            completeCalls.incrementAndGet()
                            """{"id":"$UPLOAD_ID","url":"$ARTIFACT_URL"}""".toJsonResponse()
                        }
                        "/api/uploads/multipart/abort" -> {
                            abortCalls.incrementAndGet()
                            """{"id":"$UPLOAD_ID"}""".toJsonResponse()
                        }
                        else -> error("Unexpected path ${request.path}")
                    }
            }
        withMockApiTransport(dispatcher = dispatcher) { server, transport ->
            baseUrl = server.url("/").toString().trimEnd('/')
            val api = ApiClient(transport)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                val error =
                    expectFailure<SignedTransferHttpException> {
                        uploadChatAttachment(
                            api,
                            transfers,
                            file,
                            file.name,
                            "application/octet-stream",
                            size,
                        ) { percent ->
                            progressEvents += percent
                        }
                    }
                assertEquals(503, error.status)
            }
        }
        assertEquals(5, part1Calls.get())
        assertEquals(1, abortCalls.get())
        assertEquals(0, completeCalls.get())
        assertFalse(100 in progressEvents)
    }

    private fun prepareSingleJson(baseUrl: String, filename: String, size: Long): String =
        """{"id":"$UPLOAD_ID","filename":"$filename","contentType":"application/octet-stream","size":$size,"url":"$ARTIFACT_URL","uploadUrl":"$baseUrl/put/file","uploadHeaders":{"x-amz-meta-test":"1"}}"""

    private fun completeSingleJson(filename: String, size: Long): String =
        """{"id":"$UPLOAD_ID","filename":"$filename","contentType":"application/octet-stream","size":$size,"url":"$ARTIFACT_URL"}"""

    private fun prepareMultipartJson(
        baseUrl: String,
        filename: String,
        size: Long,
        partSize: Long,
    ): String =
        """{"id":"$UPLOAD_ID","filename":"$filename","contentType":"application/octet-stream","size":$size,"url":"$ARTIFACT_URL","multipart":{"uploadId":"upload-1","partSize":$partSize,"parts":[{"partNumber":1,"uploadUrl":"$baseUrl/put/part1"},{"partNumber":2,"uploadUrl":"$baseUrl/put/part2"}]}}"""

    private companion object {
        const val UPLOAD_ID = "12345678-1234-4234-8234-123456789abc"
        const val ARTIFACT_URL = "/artifacts/de14229e13894503b4f8bb96d59656d6.bin"
    }
}
