package ai.okou.android.artifacts

import ai.okou.android.api.SignedTransferClient
import ai.okou.android.testImageContext
import android.app.Application
import android.content.Context
import android.util.Base64
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.imageDecoderEnabled
import coil3.imageLoader
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactImageFilesApplication::class)
class ArtifactImageFilesTest {
    @Test
    fun signaturesRotateIndependentlyOfContentAndTransformParameters() {
        val first =
            "https://storage.test/file?versionId=one&width=120&X-Amz-Date=first&X-Amz-Signature=first"
                .toHttpUrl()
        val renewed =
            first
                .newBuilder()
                .setQueryParameter("X-Amz-Signature", "renewed")
                .setQueryParameter("X-Amz-Date", "later")
                .build()
        val version = imageVersion("file", first)
        assertEquals(version, imageVersion("file", renewed))
        assertNotEquals(
            version,
            imageVersion(
                "file",
                renewed.newBuilder().setQueryParameter("versionId", "two").build(),
            ),
        )
        assertNotEquals(
            version,
            imageVersion("file", renewed.newBuilder().setQueryParameter("width", "480").build()),
        )
        assertNotEquals(version, imageVersion("other-file", first))
    }

    @Test
    fun aCancelledLastReaderAndAnotherWorkspaceBothRequireAFreshTransfer() = runBlocking {
        MockWebServer().use { server ->
            val url = server.url("/image")
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(MockResponse().setBody("first workspace"))
            server.enqueue(MockResponse().setBody("second workspace"))
            SignedTransferClient().use { transfers ->
                ArtifactImageFiles(::testImageContext, transfers).use { files ->
                    val abandoned =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            files.withFile(url, "v1") { fail("Cancelled file published") }
                        }
                    assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                    abandoned.cancelAndJoin()
                    assertEquals(
                        "first workspace",
                        files.withFile(url, "v1") { it.file.readText() },
                    )
                    ArtifactImageFiles(::testImageContext, transfers).use { other ->
                        assertNull(other.withFile(url, "v1", cachedOnly = true) { it.file })
                        assertEquals(
                            "second workspace",
                            other.withFile(url, "v1") { it.file.readText() },
                        )
                    }
                    assertEquals(
                        "first workspace",
                        files.withFile(url, "v1", cachedOnly = true) { it.file.readText() },
                    )
                }
                assertEquals(3, server.requestCount)
            }
        }
    }

    @Test
    fun concurrentConsumersShareTheTransferWhenOneLeaves() = runBlocking {
        MockWebServer().use { server ->
            val release = CountDownLatch(1)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        check(release.await(10, TimeUnit.SECONDS))
                        return MockResponse().setBody("original")
                    }
                }
            SignedTransferClient().use { transfers ->
                ArtifactImageFiles(::testImageContext, transfers).use { files ->
                    val url = server.url("/image")
                    try {
                        val first =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                files.withFile(url, "v1") { it.file.readText() }
                            }
                        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                        val second =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                files.withFile(url, "v1") { it.file.readText() }
                            }
                        first.cancelAndJoin()
                        release.countDown()
                        assertEquals("original", second.await())
                        assertEquals(1, server.requestCount)
                    } finally {
                        release.countDown()
                    }
                }
            }
        }
    }

    @Test
    fun decodedThumbnailSurvivesSourceEvictionUntilItsVersionIsRetired() = runBlocking {
        val png =
            Base64.decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
                Base64.DEFAULT,
            )
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(MockResponse().setBody(Buffer().write(png))) }
            val url = server.url("/image")
            SignedTransferClient().use { transfers ->
                ArtifactImageFiles(::testImageContext, transfers).use { files ->
                    val first = checkNotNull(files.bitmap(url, "v1", 120))
                    val key =
                        checkNotNull(
                            files.withFile(url, "v1", cachedOnly = true) { it.cacheKey },
                        )
                    assertTrue(checkNotNull(testImageContext().imageLoader.diskCache).remove(key))
                    assertNull(files.withFile(url, "v1", cachedOnly = true) { it.file })

                    assertSame(first, files.bitmap(url, "v1", 120))
                    assertEquals(1, server.requestCount)

                    files.invalidate("v1")
                    assertNotSame(first, checkNotNull(files.bitmap(url, "v1", 120)))
                    assertEquals(2, server.requestCount)
                }
            }
        }
    }

    @Test
    fun partialTransfersAreDiscardedAndEvictedOrRevokedFilesAreReadAgain() = runBlocking {
        MockWebServer().use { server ->
            val url = server.url("/image")
            server.enqueue(
                MockResponse()
                    .setBody("incomplete")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            for (body in listOf("complete", "after eviction", "after denial")) server.enqueue(
                MockResponse().setBody(body),
            )
            SignedTransferClient().use { transfers ->
                ArtifactImageFiles(::testImageContext, transfers).use { files ->
                    try {
                        files.withFile(url, "v1") { fail("Partial file published") }
                        fail("Interrupted transfer succeeded")
                    } catch (_: IOException) {}
                    assertNull(files.withFile(url, "v1", cachedOnly = true) { it.file })
                    assertEquals("complete", files.withFile(url, "v1") { it.file.readText() })
                    files.withFile(url, "v1", cachedOnly = true) {
                        assertTrue(
                            checkNotNull(testImageContext().imageLoader.diskCache)
                                .remove(it.cacheKey),
                        )
                        assertEquals("complete", it.file.readText())
                    }
                    assertEquals("after eviction", files.withFile(url, "v1") { it.file.readText() })
                    files.invalidate("v1")
                    assertNull(files.withFile(url, "v1", cachedOnly = true) { it.file })
                    assertEquals("after denial", files.withFile(url, "v1") { it.file.readText() })
                    assertEquals(4, server.requestCount)
                }
            }
        }
    }
}

class ArtifactImageFilesApplication : Application(), SingletonImageLoader.Factory {
    override fun newImageLoader(context: Context): ImageLoader =
        ImageLoader.Builder(context).imageDecoderEnabled(false).build()
}
