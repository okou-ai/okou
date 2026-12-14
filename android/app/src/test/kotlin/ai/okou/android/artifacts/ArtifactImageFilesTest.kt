package ai.okou.android.artifacts

import ai.okou.android.TestOkouApplication
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.testImageContext
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.disk.DiskCache
import coil3.imageLoader
import java.io.ByteArrayOutputStream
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
import okio.Path.Companion.toOkioPath
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ArtifactImageFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    @OptIn(DelicateCoilApi::class)
    @Test
    fun freshLoadersReopenRawDiskBytesAcrossSignatureRotationAndMissNewRevisions() = runBlocking {
        val context = testImageContext()
        val originalLoader = context.imageLoader
        val directory = temporary.newFolder().toOkioPath()
        fun newLoader() =
            originalLoader
                .newBuilder()
                .memoryCache(null)
                .diskCache {
                    DiskCache.Builder().directory(directory).maxSizeBytes(1024 * 1024).build()
                }
                .build()
        var loader = newLoader()
        SingletonImageLoader.setUnsafe(loader)
        try {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setBody("original compressed bytes"))
                server.enqueue(MockResponse().setBody("replacement bytes"))
                val first = server.url("/image?X-Amz-Signature=first")
                val rotated =
                    first.newBuilder().setQueryParameter("X-Amz-Signature", "renewed").build()
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    ArtifactImageFiles(::testImageContext, transfers).use { files ->
                        assertEquals(
                            "original compressed bytes",
                            files.withFile(first, imageVersion("file-1", first)) {
                                it.file.readText()
                            },
                        )
                    }
                }
                loader.shutdown()
                checkNotNull(loader.diskCache).shutdown()
                loader = newLoader()
                SingletonImageLoader.setUnsafe(loader)
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    ArtifactImageFiles(::testImageContext, transfers).use { files ->
                        assertEquals(
                            "original compressed bytes",
                            files.withFile(
                                rotated,
                                imageVersion("file-1", rotated),
                                cachedOnly = true,
                            ) {
                                it.file.readText()
                            },
                        )
                        assertEquals(1, server.requestCount)
                        val revision = imageVersion("file-2", rotated)
                        assertNull(files.withFile(rotated, revision, cachedOnly = true) { it.file })
                        assertEquals(
                            "replacement bytes",
                            files.withFile(rotated, revision) { it.file.readText() },
                        )
                        assertEquals(2, server.requestCount)
                    }
                }
            }
        } finally {
            loader.shutdown()
            loader.diskCache?.shutdown()
            SingletonImageLoader.setUnsafe(originalLoader)
        }
    }

    @Test
    fun pinnedUnreadableBytesDoNotBlockFreshReads() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("corrupt"))
            server.enqueue(MockResponse().setBody("healthy"))
            val url = server.url("/image")
            val version = imageVersion("file", url)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactImageFiles(::testImageContext, transfers).use { files ->
                    files.withFile(url, version) { old ->
                        val pin = checkNotNull(old.pin())
                        try {
                            old.discardUnreadable()
                            files.withFile(url, version) { fresh ->
                                old.discardUnreadable()
                                checkNotNull(fresh.pin()).use {
                                    assertEquals("healthy", fresh.file.readText())
                                }
                            }
                            assertEquals("corrupt", old.file.readText())
                        } finally {
                            pin.close()
                        }
                    }
                    assertEquals(2, server.requestCount)
                }
            }
        }
    }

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
        val transformed =
            "https://cdn.test/cdn-cgi/image/width=120/https://storage.test/file?X-Amz-Signature=first"
                .toHttpUrl()
        assertEquals(
            imageVersion("file", transformed),
            imageVersion(
                "file",
                transformed.newBuilder().setQueryParameter("X-Amz-Signature", "renewed").build(),
            ),
        )
        assertNotEquals(
            imageVersion("file", transformed),
            imageVersion(
                "file",
                transformed
                    .newBuilder()
                    .encodedPath(transformed.encodedPath.replace("width=120", "width=480"))
                    .build(),
            ),
        )
    }

    @Test
    fun aCancelledTransferRetriesAndAnotherWorkspaceReusesCompletedBytes() = runBlocking {
        MockWebServer().use { server ->
            val url = server.url("/image")
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(MockResponse().setBody("first workspace"))
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactImageFiles(::testImageContext, transfers).use { files ->
                    val abandoned =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            files.withFile(url, imageVersion("v1", url)) {
                                fail("Cancelled file published")
                            }
                        }
                    assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                    abandoned.cancelAndJoin()
                    assertEquals(
                        "first workspace",
                        files.withFile(url, imageVersion("v1", url)) { it.file.readText() },
                    )
                    ArtifactImageFiles(::testImageContext, transfers).use { other ->
                        assertEquals(
                            "first workspace",
                            other.withFile(url, imageVersion("v1", url), cachedOnly = true) {
                                it.file.readText()
                            },
                        )
                    }
                    assertEquals(
                        "first workspace",
                        files.withFile(url, imageVersion("v1", url), cachedOnly = true) {
                            it.file.readText()
                        },
                    )
                }
                assertEquals(2, server.requestCount)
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
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactImageFiles(::testImageContext, transfers).use { files ->
                    val url = server.url("/image")
                    try {
                        val first =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                files.withFile(url, imageVersion("v1", url)) { it.file.readText() }
                            }
                        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                        val second =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                files.withFile(url, imageVersion("v1", url)) { it.file.readText() }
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
    fun decodedThumbnailSurvivesSourceEvictionAndNewVersionsMiss() = runBlocking {
        val png =
            Base64.decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
                Base64.DEFAULT,
            )
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(MockResponse().setBody(Buffer().write(png))) }
            val url = server.url("/image")
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactImageFiles(::testImageContext, transfers).use { files ->
                    val first = checkNotNull(files.bitmap(url, imageVersion("v1", url), 120))
                    val key =
                        checkNotNull(
                            files.withFile(url, imageVersion("v1", url), cachedOnly = true) {
                                it.cacheKey
                            },
                        )
                    assertTrue(checkNotNull(testImageContext().imageLoader.diskCache).remove(key))
                    assertNull(
                        files.withFile(url, imageVersion("v1", url), cachedOnly = true) { it.file },
                    )

                    assertSame(first, files.bitmap(url, imageVersion("v1", url), 120))
                    assertEquals(1, server.requestCount)

                    assertNotSame(
                        first,
                        checkNotNull(files.bitmap(url, imageVersion("v2", url), 120)),
                    )
                    assertEquals(2, server.requestCount)
                }
            }
        }
    }

    @Test
    fun partialTransfersAreDiscardedAndEvictedOrReplacedFilesAreReadAgain() = runBlocking {
        MockWebServer().use { server ->
            val url = server.url("/image")
            server.enqueue(
                MockResponse()
                    .setBody("incomplete")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            for (body in listOf("complete", "after eviction", "new revision")) server.enqueue(
                MockResponse().setBody(body),
            )
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactImageFiles(::testImageContext, transfers).use { files ->
                    try {
                        files.withFile(url, imageVersion("v1", url)) {
                            fail("Partial file published")
                        }
                        fail("Interrupted transfer succeeded")
                    } catch (_: IOException) {}
                    assertNull(
                        files.withFile(url, imageVersion("v1", url), cachedOnly = true) { it.file },
                    )
                    assertEquals(
                        "complete",
                        files.withFile(url, imageVersion("v1", url)) { it.file.readText() },
                    )
                    assertTrue(testImageContext().cacheDir.resolve("image_reads").delete())
                    assertEquals(
                        "complete",
                        files.withFile(url, imageVersion("v1", url), cachedOnly = true) {
                            assertTrue(
                                checkNotNull(testImageContext().imageLoader.diskCache)
                                    .remove(it.cacheKey),
                            )
                            it.file.readText()
                        },
                    )
                    assertEquals(
                        "after eviction",
                        files.withFile(url, imageVersion("v1", url)) { it.file.readText() },
                    )
                    assertNull(
                        files.withFile(url, imageVersion("v2", url), cachedOnly = true) { it.file },
                    )
                    assertEquals(
                        "new revision",
                        files.withFile(url, imageVersion("v2", url)) { it.file.readText() },
                    )
                    assertEquals(4, server.requestCount)
                }
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun retainedUploadedImageBytesServeThumbnailsAndOriginalsWithoutDownloading() = runBlocking {
        // 4x2 landscape PNG so Scale.FIT decoding preserves the 2:1 aspect ratio.
        val png =
            ByteArrayOutputStream()
                .apply {
                    val source = Bitmap.createBitmap(4, 2, Bitmap.Config.ARGB_8888)
                    source.eraseColor(Color.RED)
                    assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, this))
                }
                .toByteArray()
        val local = temporary.newFile("uploaded.png").apply { writeBytes(png) }
        val uploadedKey = uploadedAttachmentImageKey("file-uploaded-1")
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(png)))
            val originalUrl = server.url("/signed/uploaded.png?X-Amz-Signature=sig1")
            val resizedUrl = server.url("/cdn-cgi/image/width=240/signed/uploaded.png")
            val version = imageVersion("file-uploaded-1", originalUrl)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactImageFiles(::testImageContext, transfers).use { files ->
                    assertTrue(files.retainLocalFile(uploadedKey, local))
                    assertTrue(local.delete())
                    assertNotNull(files.cachedBitmap(files.uploadedPreviewKey(uploadedKey)))

                    val thumb =
                        checkNotNull(
                            files.bitmap(
                                resizedUrl,
                                "$version/thumb/240",
                                240,
                                fallbackCacheKey = uploadedKey,
                            ),
                        )
                    assertTrue(thumb.width in 1..240)
                    assertTrue(thumb.height in 1..240)
                    assertTrue(thumb.width > thumb.height)
                    assertEquals(0, server.requestCount)

                    assertArrayEquals(
                        png,
                        files.withFile(
                            originalUrl,
                            version,
                            cachedOnly = true,
                            fallbackCacheKey = uploadedKey,
                        ) {
                            it.file.readBytes()
                        },
                    )
                    assertEquals(0, server.requestCount)

                    // Evicting the disk fallback falls back cleanly to the network.
                    assertTrue(
                        checkNotNull(testImageContext().imageLoader.diskCache).remove(uploadedKey),
                    )
                    assertNull(
                        files.withFile(
                            originalUrl,
                            version,
                            cachedOnly = true,
                            fallbackCacheKey = uploadedKey,
                        ) {
                            it.file
                        },
                    )
                    assertArrayEquals(
                        png,
                        files.withFile(originalUrl, version, fallbackCacheKey = uploadedKey) {
                            it.file.readBytes()
                        },
                    )
                    assertEquals(1, server.requestCount)
                }
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun unreadableRetainedUploadedBytesEvictFallbackAndRecoverFromNetwork() = runBlocking {
        val png =
            Base64.decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
                Base64.DEFAULT,
            )
        val corrupt = temporary.newFile("corrupt.png").apply { writeText("not a png") }
        val uploadedKey = uploadedAttachmentImageKey("file-corrupt-1")
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(png)))
            val url = server.url("/signed/healthy.png")
            val version = imageVersion("file-corrupt-1", url)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactImageFiles(::testImageContext, transfers).use { files ->
                    assertTrue(files.retainLocalFile(uploadedKey, corrupt))
                    assertNull(
                        files.bitmap(url, version, 120, fallbackCacheKey = uploadedKey),
                    )
                    assertEquals(0, server.requestCount)
                    assertNull(
                        files.withFile(
                            url,
                            version,
                            cachedOnly = true,
                            fallbackCacheKey = uploadedKey,
                        ) {
                            it.file
                        },
                    )
                    assertNotNull(
                        files.bitmap(url, version, 120, fallbackCacheKey = uploadedKey),
                    )
                    assertEquals(1, server.requestCount)
                }
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun oversizedUploadedImageWarmsMemoryPreviewWithoutRetainingDiskBytes() = runBlocking {
        val png =
            ByteArrayOutputStream()
                .apply {
                    val source = Bitmap.createBitmap(4, 2, Bitmap.Config.ARGB_8888)
                    source.eraseColor(Color.BLUE)
                    assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, this))
                }
                .toByteArray()
        val local = temporary.newFile("oversized.png").apply { writeBytes(png) }
        val uploadedKey = uploadedAttachmentImageKey("file-oversized-1")
        SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
            ArtifactImageFiles(::testImageContext, transfers).use { files ->
                assertFalse(
                    files.retainLocalFile(
                        uploadedKey,
                        local,
                        maxDiskBytes = (png.size - 1).toLong(),
                    ),
                )
                assertNotNull(files.cachedBitmap(files.uploadedPreviewKey(uploadedKey)))
                assertNull(
                    checkNotNull(testImageContext().imageLoader.diskCache)
                        .openSnapshot(uploadedKey),
                )
            }
        }
    }

    @Test
    fun invalidLocalVideoPosterExtractionFailsGracefullyWithoutThrowing() = runBlocking {
        val invalidVideo = temporary.newFile("invalid.mp4").apply { writeText("not a video") }
        SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
            ArtifactImageFiles(::testImageContext, transfers).use { files ->
                assertFalse(
                    files.retainLocalVideoPoster(
                        uploadedAttachmentVideoPosterKey("video-invalid-1"),
                        invalidVideo,
                    ),
                )
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun removeMemoryPreviewClearsWarmedAndDiskDecodedUploadKeysWithoutTouchingAuthorizedThumbnails() =
        runBlocking {
            val png =
                Base64.decode(
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
                    Base64.DEFAULT,
                )
            val local = temporary.newFile("evict-memory.png").apply { writeBytes(png) }
            val uploadedKey = uploadedAttachmentImageKey("file-evict-memory-1")
            val url = "https://storage.test/uploaded/evict-memory.png".toHttpUrl()
            val version = imageVersion("file-evict-memory-1", url)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactImageFiles(::testImageContext, transfers).use { files ->
                    assertTrue(files.retainLocalFile(uploadedKey, local))
                    assertNotNull(files.cachedBitmap(files.uploadedPreviewKey(uploadedKey)))
                    assertNotNull(files.cachedBitmapFromDisk(uploadedKey, uploadedKey, 120))
                    assertNotNull(files.cachedBitmap(uploadedKey, 120))
                    assertNotNull(files.bitmap(url, version, 120, fallbackCacheKey = uploadedKey))
                    assertNotNull(files.cachedBitmap(version, 120))

                    files.removeMemoryPreview(uploadedKey)

                    assertNull(files.cachedBitmap(files.uploadedPreviewKey(uploadedKey)))
                    assertNull(files.cachedBitmap(uploadedKey, 120))
                    assertNotNull(files.cachedBitmap(version, 120))
                }
            }
        }
}
