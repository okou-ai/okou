package ai.okou.android.artifacts

import ai.okou.android.FixtureHttpsServer
import ai.okou.android.api.ResponseLimitExceeded
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.imageVersion
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import coil3.disk.DiskCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MediaTestApplication::class)
class ArtifactPdfFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun freshDiskCacheReopensPdfBytesAcrossSignatureRotationAndMissesNewRevisions() = runBlocking {
        val directory = temporary.newFolder("pdf-reopen").toOkioPath()
        val workingDir = temporary.newFolder("pdf-reads")
        fun newCache() = DiskCache.Builder().directory(directory).maxSizeBytes(1024L * 1024).build()
        fun newReadFile() = File.createTempFile("read-", ".pdf", workingDir)

        var cache = newCache()
        try {
            withPdfServer { server, transfers ->
                server.enqueue(MockResponse().setBody("%PDF-1.7 first"))
                server.enqueue(MockResponse().setBody("%PDF-1.7 second"))
                val first = server.url("/doc.pdf?X-Amz-Signature=sig1")
                val rotated =
                    first.newBuilder().setQueryParameter("X-Amz-Signature", "sig2").build()
                ArtifactPdfFiles({ cache }, ::newReadFile, transfers).use { files ->
                    assertEquals(
                        "%PDF-1.7 first",
                        files.withFile(first, imageVersion("pdf-1", first)) { it.file.readText() },
                    )
                    val firstRequest = server.takeRequest(5, TimeUnit.SECONDS)
                    assertNotNull(firstRequest)
                    assertNull(firstRequest?.getHeader("Authorization"))
                    assertNull(firstRequest?.getHeader("Cookie"))
                }
                cache.shutdown()
                cache = newCache()
                ArtifactPdfFiles({ cache }, ::newReadFile, transfers).use { files ->
                    assertEquals(
                        "%PDF-1.7 first",
                        files.withFile(rotated, imageVersion("pdf-1", rotated), cachedOnly = true) {
                            it.file.readText()
                        },
                    )
                    assertEquals(1, server.requestCount)
                    val revision = imageVersion("pdf-2", rotated)
                    assertNull(files.withFile(rotated, revision, cachedOnly = true) { it.file })
                    assertEquals(
                        "%PDF-1.7 second",
                        files.withFile(rotated, revision) { it.file.readText() },
                    )
                    assertEquals(2, server.requestCount)
                }
            }
        } finally {
            cache.shutdown()
        }
    }

    @Test
    fun pinnedUnreadableBytesDoNotBlockFreshReads() = runBlocking {
        withPdfFiles { server, files ->
            server.enqueue(MockResponse().setBody("corrupt-pdf"))
            server.enqueue(MockResponse().setBody("%PDF-healthy"))
            val url = server.url("/doc.pdf")
            val version = imageVersion("pdf-corrupt", url)
            files.withFile(url, version) { old ->
                val pin = checkNotNull(old.pin())
                try {
                    old.discardUnreadable()
                    assertNull(old.pin())
                    files.withFile(url, version) { fresh ->
                        // A late discard on the old handle must not evict the fresh copy.
                        old.discardUnreadable()
                        checkNotNull(fresh.pin()).use {
                            assertEquals("%PDF-healthy", fresh.file.readText())
                        }
                    }
                    assertEquals("corrupt-pdf", old.file.readText())
                } finally {
                    pin.close()
                }
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun rejectsFilesExceedingMaxFileBytesWithoutPublishingToCache() = runBlocking {
        val cacheDir = temporary.newFolder("pdf-limit-cache").toOkioPath()
        val workingDir = temporary.newFolder("pdf-limit-reads")
        val cache = DiskCache.Builder().directory(cacheDir).maxSizeBytes(1024L * 1024).build()
        try {
            withPdfFiles(
                diskCache = { cache },
                createReadFile = { File.createTempFile("read-", ".pdf", workingDir) },
                maxFileBytes = 32L,
            ) { server, files ->
                server.enqueue(MockResponse().setBody("X".repeat(64)))
                val url = server.url("/huge.pdf")
                try {
                    files.withFile(url, "huge-key") { fail("Oversized PDF should fail") }
                    fail("Expected ResponseLimitExceeded")
                } catch (_: ResponseLimitExceeded) {}
                assertNull(files.withFile(url, "huge-key", cachedOnly = true) { it.file })
                assertTrue(workingDir.listFiles().orEmpty().isEmpty())
            }
        } finally {
            cache.shutdown()
        }
    }

    @Test
    fun cancelledTransferRetriesAndAnotherSessionReusesCompletedBytes() = runBlocking {
        withPdfServer { server, transfers ->
            val url = server.url("/shared-workspace.pdf")
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(MockResponse().setBody("%PDF-workspace-1"))
            ArtifactPdfFiles(::mediaTestContext, transfers).use { files ->
                val abandoned =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        files.withFile(url, imageVersion("v1", url)) {
                            fail("Cancelled file published")
                        }
                    }
                assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                abandoned.cancelAndJoin()
                assertEquals(
                    "%PDF-workspace-1",
                    files.withFile(url, imageVersion("v1", url)) { it.file.readText() },
                )
            }
            ArtifactPdfFiles(::mediaTestContext, transfers).use { other ->
                assertEquals(
                    "%PDF-workspace-1",
                    other.withFile(url, imageVersion("v1", url), cachedOnly = true) {
                        it.file.readText()
                    },
                )
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun concurrentConsumersShareInFlightTransferWhenFirstLeaves() = runBlocking {
        withPdfFiles { server, files ->
            val release = CountDownLatch(1)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        check(release.await(10, TimeUnit.SECONDS))
                        return MockResponse().setBody("%PDF-shared")
                    }
                }
            val url = server.url("/shared.pdf")
            try {
                val first =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        files.withFile(url, imageVersion("shared-v1", url)) { it.file.readText() }
                    }
                assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                val second =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        files.withFile(url, imageVersion("shared-v1", url)) { it.file.readText() }
                    }
                first.cancelAndJoin()
                release.countDown()
                assertEquals("%PDF-shared", second.await())
                assertEquals(1, server.requestCount)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun closeCancelsInFlightTransfersWhilePreservingDiskBytesForNextSession() = runBlocking {
        withPdfServer { server, transfers ->
            server.enqueue(MockResponse().setBody("%PDF-cached"))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val urlCached = server.url("/cached.pdf")
            val urlSlow = server.url("/slow.pdf")
            val cachedVersion = imageVersion("c1", urlCached)
            val files = ArtifactPdfFiles(::mediaTestContext, transfers)
            assertEquals(
                "%PDF-cached",
                files.withFile(urlCached, cachedVersion) { it.file.readText() },
            )

            val slow =
                async(start = CoroutineStart.UNDISPATCHED) {
                    files.withFile(urlSlow, imageVersion("c2", urlSlow)) { it.file.readText() }
                }
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))

            files.close()
            try {
                slow.await()
                fail("Expected CancellationException after close")
            } catch (_: CancellationException) {}
            try {
                files.withFile(urlCached, cachedVersion) {
                    fail("Closed owner should reject reads")
                }
                fail("Expected CancellationException on closed owner")
            } catch (_: CancellationException) {}

            ArtifactPdfFiles(::mediaTestContext, transfers).use { nextSession ->
                assertEquals(
                    "%PDF-cached",
                    nextSession.withFile(urlCached, cachedVersion, cachedOnly = true) {
                        it.file.readText()
                    },
                )
            }
        }
    }

    @Test
    fun partialTransfersAreDiscardedAndEvictedOrOsPurgedFilesAreReadAgain() = runBlocking {
        val pdfDiskCache = (mediaTestContext().applicationContext as ArtifactMediaHost).pdfDiskCache
        withPdfFiles { server, files ->
            val url = server.url("/partial.pdf")
            server.enqueue(
                MockResponse()
                    .setBody("%PDF-partial")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            for (body in listOf("%PDF-complete", "%PDF-after-eviction", "%PDF-after-os-purge")) {
                server.enqueue(MockResponse().setBody(body))
            }
            val v1 = imageVersion("p1", url)
            try {
                files.withFile(url, v1) { fail("Partial transfer published") }
                fail("Expected IOException")
            } catch (_: IOException) {}
            assertNull(files.withFile(url, v1, cachedOnly = true) { it.file })

            assertEquals("%PDF-complete", files.withFile(url, v1) { it.file.readText() })
            assertTrue(mediaTestContext().cacheDir.resolve("pdf_reads").delete())

            // Active reader stays readable even if the cache entry is removed mid-read.
            assertEquals(
                "%PDF-complete",
                files.withFile(url, v1, cachedOnly = true) {
                    assertTrue(pdfDiskCache.remove(it.cacheKey))
                    it.file.readText()
                },
            )
            val evictedFile =
                checkNotNull(
                    files.withFile(url, v1) {
                        assertEquals("%PDF-after-eviction", it.file.readText())
                        it.file
                    },
                )

            // Simulate Android OS purging the backing file behind DiskCache's journal.
            assertTrue(evictedFile.delete())
            assertNull(files.withFile(url, v1, cachedOnly = true) { it.file })
            assertEquals("%PDF-after-os-purge", files.withFile(url, v1) { it.file.readText() })
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun diskCacheIoFailuresFallBackToWorkingFileAndDetachUnreadableReads() = runBlocking {
        val workingDir = temporary.newFolder("pdf-io-fallback-reads")
        val brokenDir = temporary.newFolder("pdf-io-broken-cache").toOkioPath()
        val brokenCache =
            object : DiskCache {
                override val size: Long = 0L
                override val maxSize: Long = 1024L * 1024
                override val directory: Path = brokenDir
                override val fileSystem: FileSystem = FileSystem.SYSTEM

                override fun openSnapshot(key: String): DiskCache.Snapshot? =
                    throw IOException("snapshot failed")

                override fun openEditor(key: String): DiskCache.Editor? =
                    throw IOException("editor failed")

                override fun remove(key: String): Boolean = throw IOException("remove failed")

                override fun clear() {}

                override fun shutdown() {}
            }

        withPdfFiles(
            diskCache = { brokenCache },
            createReadFile = { File.createTempFile("read-", ".pdf", workingDir) },
        ) { server, files ->
            server.enqueue(MockResponse().setBody("%PDF-corrupt"))
            server.enqueue(MockResponse().setBody("%PDF-recovered"))
            val url = server.url("/fallback.pdf")
            val version = imageVersion("fallback-v1", url)
            assertNull(files.withFile(url, version, cachedOnly = true) { it.file })
            assertEquals(0, server.requestCount)

            files.withFile(url, version) { old ->
                assertEquals("%PDF-corrupt", old.file.readText())
                val pin = checkNotNull(old.pin())
                try {
                    old.discardUnreadable()
                    assertNull(old.pin())
                    assertEquals(
                        "%PDF-recovered",
                        files.withFile(url, version) { it.file.readText() },
                    )
                    assertEquals("%PDF-corrupt", old.file.readText())
                } finally {
                    pin.close()
                }
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun onReleaseFiresOnceWhenLastReaderLeavesOrOwnerCloses() = runBlocking {
        withPdfServer { server, transfers ->
            server.enqueue(MockResponse().setBody("%PDF-release"))
            val url = server.url("/release.pdf")
            val version = imageVersion("rel-1", url)
            ArtifactPdfFiles(::mediaTestContext, transfers).use { files ->
                var releaseCount = 0
                lateinit var heldPin: java.io.Closeable
                lateinit var captured: ArtifactPdfFile
                files.withFile(url, version) { file ->
                    captured = file
                    file.onRelease { releaseCount++ }
                    heldPin = checkNotNull(file.pin())
                }
                // Still pinned by heldPin, so onRelease has not fired yet.
                assertEquals(0, releaseCount)
                heldPin.close()
                assertEquals(1, releaseCount)
                assertNull(captured.pin())

                // Registering a listener after release fires immediately.
                var lateCount = 0
                captured.onRelease { lateCount++ }
                assertEquals(1, lateCount)
            }

            // Closing the owner fires onRelease even while a reader still holds a pin.
            val owner = ArtifactPdfFiles(::mediaTestContext, transfers)
            var closeReleaseCount = 0
            lateinit var closePin: java.io.Closeable
            lateinit var closeFile: ArtifactPdfFile
            owner.withFile(url, version, cachedOnly = true) { file ->
                closeFile = file
                file.onRelease { closeReleaseCount++ }
                closePin = checkNotNull(file.pin())
            }
            assertEquals(0, closeReleaseCount)
            owner.close()
            assertEquals(1, closeReleaseCount)
            assertNull(closeFile.pin())
            closePin.close()
            assertEquals(1, closeReleaseCount)
        }
    }

    @Test
    fun artifactZipFilesDelegatesToZipDiskCache() = runBlocking {
        withPdfServer { server, transfers ->
            server.enqueue(MockResponse().setBody("PK-v1"))
            val url = server.url("/bundle.zip")
            val version = imageVersion("zip-1", url)
            ArtifactZipFiles(::mediaTestContext, transfers).use { files ->
                assertEquals("PK-v1", files.withFile(url, version) { it.file.readText() })
                assertEquals(
                    "PK-v1",
                    files.withFile(url, version, cachedOnly = true) { it.file.readText() },
                )
            }
            ArtifactPdfFiles(::mediaTestContext, transfers).use { pdfFiles ->
                assertNull(
                    pdfFiles.withFile(url, version, cachedOnly = true) { it.file.readText() },
                )
            }
            assertEquals(1, server.requestCount)
        }
    }

    private suspend fun withPdfServer(
        block: suspend (MockWebServer, SignedTransferClient) -> Unit,
    ) {
        MockWebServer().use { server ->
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                block(server, transfers)
            }
        }
    }

    private suspend fun withPdfFiles(
        diskCache: (() -> DiskCache)? = null,
        createReadFile: (() -> File)? = null,
        maxFileBytes: Long = MAX_PDF_BYTES,
        block: suspend (MockWebServer, ArtifactPdfFiles) -> Unit,
    ) = withPdfServer { server, transfers ->
        val files =
            if (diskCache != null && createReadFile != null) {
                ArtifactPdfFiles(diskCache, createReadFile, transfers, maxFileBytes)
            } else {
                ArtifactPdfFiles(::mediaTestContext, transfers, maxFileBytes)
            }
        files.use { block(server, it) }
    }

    @Test
    fun byteRangesReuseDiskCacheAcrossSignatureRotationAndCacheRestart() {
        val payload = ByteArray(5 * 1024 * 1024) { ((it * 31 + 7) and 0xFF).toByte() }
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val mainThread = Looper.getMainLooper().thread
        assertSame(mainThread, Thread.currentThread())
        val mkdirThreads = CopyOnWriteArrayList<Thread>()
        val cacheDir =
            object : File(temporary.root, "media-cache") {
                override fun mkdirs(): Boolean {
                    mkdirThreads.add(Thread.currentThread())
                    return super.mkdirs()
                }
            }

        FixtureHttpsServer().use { https ->
            https.server.dispatcher = rangeDispatcher(payload, requests)
            val firstUrl = https.server.url("/media/walkthrough.mp4?X-Amz-Signature=first")
            val rotatedUrl =
                firstUrl.newBuilder().setQueryParameter("X-Amz-Signature", "renewed").build()
            val firstKey = imageVersion("video-1", firstUrl)
            val rotatedKey = imageVersion("video-1", rotatedUrl)
            assertEquals(firstKey, rotatedKey)

            val firstCache = ArtifactMediaCache(mediaTestContext(), cacheDir)
            try {
                val head =
                    readRange(firstCache, Uri.parse(firstUrl.toString()), firstKey, 0, 512 * 1024)
                assertArrayEquals(payload.copyOfRange(0, 512 * 1024), head)
                assertTrue(mkdirThreads.isNotEmpty())
                assertFalse(mainThread in mkdirThreads)
                assertEquals(1, requests.size)
                assertTrue(
                    firstCache.cache.getCachedBytes(firstKey, 0, payload.size.toLong()) >=
                        512 * 1024,
                )
            } finally {
                firstCache.release()
            }

            val reopened = ArtifactMediaCache(mediaTestContext(), cacheDir)
            try {
                val cachedHead =
                    readRange(reopened, Uri.parse(rotatedUrl.toString()), rotatedKey, 0, 512 * 1024)
                assertArrayEquals(payload.copyOfRange(0, 512 * 1024), cachedHead)
                assertEquals(1, requests.size)

                val seekOffset = 3L * 1024 * 1024
                val seekLength = 64 * 1024
                val tail =
                    readRange(
                        reopened,
                        Uri.parse(rotatedUrl.toString()),
                        rotatedKey,
                        seekOffset,
                        seekLength,
                    )
                assertArrayEquals(
                    payload.copyOfRange(seekOffset.toInt(), seekOffset.toInt() + seekLength),
                    tail,
                )
                assertEquals(2, requests.size)

                val cachedTail =
                    readRange(
                        reopened,
                        Uri.parse(rotatedUrl.toString()),
                        rotatedKey,
                        seekOffset,
                        seekLength,
                    )
                assertArrayEquals(tail, cachedTail)
                assertEquals(2, requests.size)

                val spans = reopened.cache.getCachedSpans(rotatedKey)
                assertTrue(spans.isNotEmpty())
                assertTrue(spans.all { it.length <= MEDIA_CACHE_FRAGMENT_BYTES })
            } finally {
                reopened.release()
            }
        }
    }

    @Test
    fun localFileUriBypassesSimpleCacheAndNetwork() {
        val localFile = temporary.newFile("sent-clip.mp4")
        val bytes = ByteArray(16 * 1024) { (it and 0xFF).toByte() }
        localFile.writeBytes(bytes)

        val http =
            mediaHttpClient()
                .newBuilder()
                .addInterceptor { error("Unexpected HTTP request") }
                .build()
        val cache =
            ArtifactMediaCache(
                mediaTestContext(),
                temporary.root.resolve("media-local"),
                http = http,
            )
        try {
            val read = readRange(cache, Uri.fromFile(localFile), cacheKey = null, 0, bytes.size)
            assertArrayEquals(bytes, read)
            assertTrue(cache.cache.keys.isEmpty())
        } finally {
            cache.release()
        }
    }

    @Test
    fun httpAuthErrorsPropagateAsInvalidResponseCodeExceptionWithoutCaching() {
        val status = AtomicInteger(403)
        val cacheDir = temporary.newFolder("media-auth-errors")
        FixtureHttpsServer().use { https ->
            https.server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        MockResponse().setResponseCode(status.get())
                }
            val cache = ArtifactMediaCache(mediaTestContext(), cacheDir)
            try {
                for (code in listOf(403, 401)) {
                    status.set(code)
                    val url = https.server.url("/media/expired-$code.mp4")
                    val key = imageVersion("expired-$code", url)
                    try {
                        readRange(cache, Uri.parse(url.toString()), key, 0, 1024)
                        fail("Expected HTTP $code to fail")
                    } catch (error: HttpDataSource.InvalidResponseCodeException) {
                        assertEquals(code, error.responseCode)
                    }
                    assertEquals(0L, cache.cache.getCachedBytes(key, 0, 1024))
                }
            } finally {
                cache.release()
            }
        }
    }

    @Test
    fun mediaHttpClientStripsSensitiveHeadersAndRejectsCleartextHttp() {
        val recorded = CopyOnWriteArrayList<RecordedRequest>()
        FixtureHttpsServer().use { https ->
            https.server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        recorded.add(request)
                        return MockResponse().setBody("ok")
                    }
                }
            val client = mediaHttpClient()
            try {
                val request =
                    Request.Builder()
                        .url(https.server.url("/media/clean.mp4"))
                        .header("Authorization", "Bearer secret-token")
                        .header("Proxy-Authorization", "Basic secret")
                        .header("Cookie", "session=secret")
                        .header("X-Client-Platform", "android")
                        .build()
                client.newCall(request).execute().use { response ->
                    assertEquals(200, response.code)
                }
                val sent = recorded.single()
                assertNull(sent.getHeader("Authorization"))
                assertNull(sent.getHeader("Proxy-Authorization"))
                assertNull(sent.getHeader("Cookie"))
                assertNull(sent.getHeader("X-Client-Platform"))

                val cleartext = Request.Builder().url("http://example.com/clip.mp4").build()
                try {
                    client.newCall(cleartext).execute().close()
                    fail("Expected cleartext HTTP media URL to be rejected")
                } catch (_: IllegalArgumentException) {}
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    private fun readRange(
        cache: ArtifactMediaCache,
        uri: Uri,
        cacheKey: String?,
        position: Long,
        length: Int,
    ): ByteArray {
        val source = cache.dataSourceFactory.createDataSource()
        val spec =
            DataSpec.Builder()
                .setUri(uri)
                .setPosition(position)
                .setLength(length.toLong())
                .apply { if (cacheKey != null) setKey(cacheKey) }
                .build()
        val output = ByteArrayOutputStream(length)
        val buffer = ByteArray(8192)
        try {
            source.open(spec)
            while (output.size() < length) {
                val read = source.read(buffer, 0, minOf(buffer.size, length - output.size()))
                if (read == C.RESULT_END_OF_INPUT) break
                output.write(buffer, 0, read)
            }
        } finally {
            source.close()
        }
        return output.toByteArray()
    }

    private fun rangeDispatcher(
        payload: ByteArray,
        requests: CopyOnWriteArrayList<RecordedRequest>,
    ): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(request)
                assertNull(request.getHeader("Authorization"))
                assertNull(request.getHeader("Cookie"))
                val range = request.getHeader("Range")
                if (range != null && range.startsWith("bytes=")) {
                    val spec = range.removePrefix("bytes=")
                    val parts = spec.split('-', limit = 2)
                    val start = parts[0].toInt()
                    val end =
                        parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toInt()
                            ?: (payload.size - 1)
                    val clampedEnd = end.coerceAtMost(payload.size - 1)
                    val slice = payload.copyOfRange(start, clampedEnd + 1)
                    return MockResponse()
                        .setResponseCode(206)
                        .setHeader("Accept-Ranges", "bytes")
                        .setHeader("Content-Range", "bytes $start-$clampedEnd/${payload.size}")
                        .setHeader("Content-Length", slice.size)
                        .setBody(Buffer().write(slice))
                }
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Accept-Ranges", "bytes")
                    .setHeader("Content-Length", payload.size)
                    .setBody(Buffer().write(payload))
            }
        }
}
