package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.api.*
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.*
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.Request
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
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
    fun localFileUriBypassesSimpleCacheAndNetwork() {
        val localFile = temporary.newFile("sent-clip.mp4")
        val bytes = ByteArray(16 * 1024) { (it and 0xFF).toByte() }
        localFile.writeBytes(bytes)

        val http =
            mediaHttpClient()
                .newBuilder()
                .addInterceptor { error("Unexpected HTTP request") }
                .build()
        val context = mediaTestContext()
        val cache = ArtifactMediaCache(context, temporary.root.resolve("media-local"), http = http)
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
                client.newCall(request).execute().use { assertEquals(200, it.code) }
                val sent = recorded.single()
                assertNull(sent.getHeader("Authorization"))
                assertNull(sent.getHeader("Proxy-Authorization"))
                assertNull(sent.getHeader("Cookie"))
                assertNull(sent.getHeader("X-Client-Platform"))

                val cleartext = Request.Builder().url("http://example.com/clip.mp4").build()
                val message = "Expected cleartext HTTP media URL to be rejected"
                expectFailure<IllegalArgumentException>(message) {
                    client.newCall(cleartext).execute().close()
                }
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
}
