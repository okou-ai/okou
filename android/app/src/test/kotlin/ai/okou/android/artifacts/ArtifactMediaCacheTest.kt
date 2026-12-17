package ai.okou.android.artifacts

import ai.okou.android.FixtureHttpsServer
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.imageVersion
import ai.okou.android.testImageContext
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
@Config(sdk = [35], application = TestOkouApplication::class)
class ArtifactMediaCacheTest {
    @get:Rule val temporary = TemporaryFolder()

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

            val firstCache = ArtifactMediaCache(testImageContext(), cacheDir)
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

            val reopened = ArtifactMediaCache(testImageContext(), cacheDir)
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
                testImageContext(),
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
            val cache = ArtifactMediaCache(testImageContext(), cacheDir)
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

    @Test
    fun fragmentBoundaryReadsSplitSpansAtTwoMegabytesAndPreserveBytes() {
        val payload = ByteArray(3 * 1024 * 1024) { ((it * 13 + 3) and 0xFF).toByte() }
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val cacheDir = temporary.newFolder("media-boundary")
        FixtureHttpsServer().use { https ->
            https.server.dispatcher = rangeDispatcher(payload, requests)
            val url = https.server.url("/media/boundary.mp4")
            val key = imageVersion("boundary-1", url)
            val cache = ArtifactMediaCache(testImageContext(), cacheDir)
            try {
                val offset = MEDIA_CACHE_FRAGMENT_BYTES - 4096
                val length = 8192
                val slice = readRange(cache, Uri.parse(url.toString()), key, offset, length)
                assertArrayEquals(
                    payload.copyOfRange(offset.toInt(), offset.toInt() + length),
                    slice,
                )
                val cachedAgain = readRange(cache, Uri.parse(url.toString()), key, offset, length)
                assertArrayEquals(slice, cachedAgain)
                assertEquals(1, requests.size)
            } finally {
                cache.release()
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
