package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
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
import kotlinx.coroutines.cancelAndJoin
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

    private abstract inner class Upload(val file: File) : Dispatcher() {
        lateinit var baseUrl: String
        val completeCalls = AtomicInteger()
        val progress = CopyOnWriteArrayList<Int>()

        suspend fun withClient(block: suspend Client.() -> Unit) =
            withMockApiTransport(dispatcher = this) { server, transport ->
                baseUrl = server.url("/").toString().trimEnd('/')
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    val service =
                        CanonicalChatComposerService(
                            ApiClient(transport),
                            transfers,
                            allowLoopbackCleartext = true,
                            onUploaded = { _, _ -> },
                        )
                    Client(service).block()
                }
            }

        inner class Client(private val service: ChatAttachmentService) {
            suspend fun send(
                size: Long = file.length(),
                onProgress: (Int) -> Unit = {},
            ): ChatAttachmentReference =
                service.uploadChatAttachment(
                    file,
                    DraftChatAttachment(
                        file.name,
                        file.name,
                        "application/octet-stream",
                        size,
                        staged = true,
                    ),
                ) { percent ->
                    progress += percent
                    onProgress(percent)
                }
        }

        fun assertProgress() {
            assertEquals(0, progress.first())
            assertEquals(100, progress.last())
            assertEquals(progress.sorted(), progress.toList())
        }
    }

    private inner class SingleUpload(file: File) : Upload(file) {
        val prepareCalls = AtomicInteger()
        val putCalls = AtomicInteger()
        val completions = CopyOnWriteArrayList<String>()
        var prepare: (Int) -> MockResponse = { prepared() }
        var put: (Int) -> MockResponse = { okPut() }
        var complete: (Int) -> MockResponse = { completed() }

        fun prepared(size: Long = file.length()) =
            prepareSingleJson(baseUrl, file.name, size).toJsonResponse()

        fun completed() = completeSingleJson(file.name, file.length()).toJsonResponse()

        override fun dispatch(request: RecordedRequest): MockResponse =
            when (request.requestUrl!!.encodedPath) {
                "/api/uploads/prepare" -> prepare(prepareCalls.incrementAndGet())
                "/put/file" -> put(putCalls.incrementAndGet())
                "/put/restarted" -> {
                    putCalls.incrementAndGet()
                    okPut()
                }
                "/api/uploads/complete" -> {
                    completions += request.body.readUtf8()
                    complete(completeCalls.incrementAndGet())
                }
                else -> error("Unexpected path ${request.path}")
            }

        fun assertCalls(prepare: Int, put: Int, complete: Int) {
            assertEquals("prepare", prepare, prepareCalls.get())
            assertEquals("put", put, putCalls.get())
            assertEquals("complete", complete, completeCalls.get())
        }
    }

    private fun okPut() = MockResponse().setResponseCode(204)

    private fun retry(code: Int = 503) =
        MockResponse().setResponseCode(code).setHeader("Retry-After", "0")

    @Test
    fun finalPutUsesANewUploadAndOnlyConfirmsItsFile() = runTest {
        val file = folder.newFile("photo.bin").apply { writeBytes(ByteArray(32) { it.toByte() }) }
        val upload = SingleUpload(file)
        upload.prepare = { attempt ->
            if (attempt == 1) upload.prepared()
            else
                prepareSingleJson(upload.baseUrl, file.name, file.length(), NEW_ID).toJsonResponse()
        }
        upload.complete = {
            completeSingleJson(file.name, file.length(), NEW_ID).toJsonResponse()
        }
        upload.put = { attempt ->
            when (attempt) {
                1 -> retry()
                2 -> MockResponse().setResponseCode(425)
                3,
                4 -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                else -> retry(429)
            }
        }
        upload.withClient {
            val result = send()
            assertEquals(NEW_ID, result.id)
            assertEquals(file.length(), result.size)
        }
        upload.assertCalls(2, 5, 1)
        assertTrue(upload.completions.single().contains(NEW_ID))
        assertFalse(upload.completions.single().contains(UPLOAD_ID))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun permanentTransferAndLocalStagingFailuresFailImmediatelyWithoutRetry() = runTest {
        val file = folder.newFile("forbidden.bin").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val upload = SingleUpload(file)
        upload.prepare = { upload.prepared(if (it == 1) 4L else 16L) }
        upload.put = { MockResponse().setResponseCode(403) }

        upload.withClient {
            val forbidden = expectFailure<SignedTransferHttpException> { send(4L) }
            assertEquals(403, forbidden.status)
            upload.assertCalls(1, 1, 0)

            val truncated = expectFailure<IOException> { send(16L) }
            assertTrue(truncated.message.orEmpty().contains("staging ended early"))
            assertEquals(2, upload.prepareCalls.get())
            assertEquals(0, upload.completeCalls.get())
            assertEquals(0L, testScheduler.currentTime)
        }
    }

    @Test
    fun prepareAndCompleteRetryTransientApiAnd425ErrorsWithoutRepeatingUpload() = runTest {
        val file = folder.newFile("complete.bin").apply { writeBytes(byteArrayOf(7, 8, 9)) }
        val upload = SingleUpload(file)
        upload.prepare = { if (it == 1) retry() else upload.prepared() }
        upload.complete = {
            when (it) {
                1 -> retry(425)
                2 -> retry()
                else -> upload.completed()
            }
        }
        upload.withClient { assertEquals(UPLOAD_ID, send().id) }
        upload.assertCalls(2, 1, 3)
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
            val upload = SingleUpload(file)
            upload.put = {
                putEntered.complete(Unit)
                check(putRelease.await(5, TimeUnit.SECONDS))
                okPut()
            }
            upload.complete = {
                completeEntered.complete(Unit)
                check(completeRelease.await(5, TimeUnit.SECONDS))
                upload.completed()
            }
            upload.withClient {
                releaseLatches(putRelease, completeRelease) {
                    val job =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            send {
                                if (it == expectedInFlightPercent) reachedExpected.complete(Unit)
                            }
                        }
                    putEntered.await()
                    reachedExpected.await()
                    assertEquals(expectedInFlightPercent, upload.progress.last())
                    assertFalse(100 in upload.progress)
                    putRelease.countDown()

                    completeEntered.await()
                    assertEquals(100, upload.progress.last())
                    completeRelease.countDown()

                    assertEquals(UPLOAD_ID, job.await().id)
                    upload.assertProgress()
                }
            }
        }

        verifyProgressPhase(payload, expectedInFlightPercent = 99)
        verifyProgressPhase(empty, expectedInFlightPercent = 0)
    }

    private inner class Multipart(name: String) : Upload(folder.newFile(name)) {
        private val chunk = 5L * 1024 * 1024
        val size = chunk + 16L
        val prepareCalls = AtomicInteger()
        val part1Calls = AtomicInteger()
        val part2Calls = AtomicInteger()
        private val id: String
            get() = if (prepareCalls.get() == 1) UPLOAD_ID else NEW_ID

        var part1: (Int) -> MockResponse = { retry() }
        var part2: () -> MockResponse = { okPut() }

        init {
            RandomAccessFile(file, "rw").use { it.setLength(size) }
        }

        override fun dispatch(request: RecordedRequest): MockResponse =
            when (request.requestUrl!!.encodedPath) {
                "/api/uploads/prepare" -> {
                    prepareCalls.incrementAndGet()
                    prepareMultipartJson(baseUrl, file.name, size, chunk, id).toJsonResponse()
                }
                "/put/$id/part1" -> part1(part1Calls.incrementAndGet())
                "/put/$id/part2" -> {
                    part2Calls.incrementAndGet()
                    part2()
                }
                "/api/uploads/multipart/complete" -> {
                    completeCalls.incrementAndGet()
                    check(request.body.readUtf8().contains("upload-$id"))
                    """{"id":"$id","url":"$ARTIFACT_URL"}""".toJsonResponse()
                }
                else -> error("Unexpected path ${request.path}")
            }
    }

    @Test
    fun multipartUploadsRunPartsConcurrentlyAndRetryFailedPart() = runTest {
        val upload = Multipart("large.bin")
        val part1Arrived = CountDownLatch(1)
        val part2Arrived = CountDownLatch(1)
        upload.part1 = { attempt ->
            if (attempt == 1) {
                part1Arrived.countDown()
                check(part2Arrived.await(5, TimeUnit.SECONDS))
                retry()
            } else okPut()
        }
        upload.part2 = {
            part2Arrived.countDown()
            check(part1Arrived.await(5, TimeUnit.SECONDS))
            okPut()
        }
        upload.withClient {
            releaseLatches(part1Arrived, part2Arrived) {
                val result = send(upload.size)
                assertEquals(UPLOAD_ID, result.id)
                assertEquals(upload.size, result.size)
            }
        }
        assertEquals(2, upload.part1Calls.get())
        assertEquals(1, upload.part2Calls.get())
        assertEquals(1, upload.prepareCalls.get())
        assertEquals(1, upload.completeCalls.get())
        upload.assertProgress()
    }

    @Test
    fun cancellingInFlightPartsSkipsCompletionAndRestart() = runTest {
        val upload = Multipart("cancel.bin")
        val first = RequestBarrier()
        val second = RequestBarrier()
        upload.part1 = {
            first.hold()
            retry()
        }
        upload.part2 = {
            second.hold()
            okPut()
        }
        upload.withClient {
            releaseLatches(first.latch, second.latch) {
                val job = async { send() }
                first.await()
                second.await()
                job.cancelAndJoin()
            }
        }
        assertEquals(1, upload.prepareCalls.get())
        assertEquals(1, upload.part1Calls.get())
        assertEquals(1, upload.part2Calls.get())
        assertEquals(0, upload.completeCalls.get())
        assertFalse(100 in upload.progress)
    }

    @Test
    fun freshMultipartSessionResendsTheSuccessfulPartsToo() = runTest {
        val upload = Multipart("restart.bin")
        val part2Arrived = CountDownLatch(1)
        upload.part2 = {
            part2Arrived.countDown()
            okPut()
        }
        upload.part1 = {
            check(part2Arrived.await(5, TimeUnit.SECONDS))
            if (upload.prepareCalls.get() == 1) retry() else okPut()
        }
        upload.withClient {
            releaseLatches(part2Arrived) { assertEquals(NEW_ID, send().id) }
        }
        assertEquals(5, upload.part1Calls.get())
        assertEquals(2, upload.part2Calls.get())
        assertEquals(2, upload.prepareCalls.get())
        assertEquals(1, upload.completeCalls.get())
    }

    @Test
    fun multipartUploadReportsTheStorageErrorAfterOneRestart() = runTest {
        val upload = Multipart("exhaust.bin")
        upload.withClient {
            val error = expectFailure<SignedTransferHttpException> { send(upload.size) }
            assertEquals(503, error.status)
        }
        assertEquals(5, upload.part1Calls.get())
        assertEquals(2, upload.prepareCalls.get())
        assertEquals(0, upload.completeCalls.get())
        assertFalse(100 in upload.progress)
    }

    private fun prepareSingleJson(
        baseUrl: String,
        filename: String,
        size: Long,
        id: String = UPLOAD_ID,
    ): String =
        """{"id":"$id","filename":"$filename","contentType":"application/octet-stream","size":$size,"url":"$ARTIFACT_URL","uploadUrl":"$baseUrl/put/${if (id == NEW_ID) "restarted" else "file"}","uploadHeaders":{"x-amz-meta-test":"1"}}"""

    private fun completeSingleJson(filename: String, size: Long, id: String = UPLOAD_ID): String =
        """{"id":"$id","filename":"$filename","contentType":"application/octet-stream","size":$size,"url":"$ARTIFACT_URL"}"""

    private fun prepareMultipartJson(
        baseUrl: String,
        filename: String,
        size: Long,
        partSize: Long,
        id: String,
    ): String =
        """{"id":"$id","filename":"$filename","contentType":"application/octet-stream","size":$size,"url":"$ARTIFACT_URL","multipart":{"uploadId":"upload-$id","partSize":$partSize,"parts":[{"partNumber":1,"uploadUrl":"$baseUrl/put/$id/part1"},{"partNumber":2,"uploadUrl":"$baseUrl/put/$id/part2"}]}}"""

    private companion object {
        const val NEW_ID = "6ab23456-2345-4abc-8000-1234567890ab"
        const val UPLOAD_ID = "12345678-1234-4234-8234-123456789abc"
        const val ARTIFACT_URL = "/artifacts/de14229e13894503b4f8bb96d59656d6.bin"
    }
}
