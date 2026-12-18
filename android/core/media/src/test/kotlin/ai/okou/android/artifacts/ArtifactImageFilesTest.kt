package ai.okou.android.artifacts

import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.imageVersion
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import coil3.imageLoader
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MediaTestApplication::class)
class ArtifactImageFilesTest {
    @get:Rule val temporary = TemporaryFolder()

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
                ArtifactImageFiles(::mediaTestContext, transfers).use { files ->
                    val first = checkNotNull(files.bitmap(url, imageVersion("v1", url), 120))
                    val key =
                        checkNotNull(
                            files.withFile(url, imageVersion("v1", url), cachedOnly = true) {
                                it.cacheKey
                            },
                        )
                    assertTrue(checkNotNull(mediaTestContext().imageLoader.diskCache).remove(key))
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
                ArtifactImageFiles(::mediaTestContext, transfers).use { files ->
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
                        checkNotNull(mediaTestContext().imageLoader.diskCache).remove(uploadedKey),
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
                ArtifactImageFiles(::mediaTestContext, transfers).use { files ->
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
            ArtifactImageFiles(::mediaTestContext, transfers).use { files ->
                assertFalse(
                    files.retainLocalFile(
                        uploadedKey,
                        local,
                        maxDiskBytes = (png.size - 1).toLong(),
                    ),
                )
                assertNotNull(files.cachedBitmap(files.uploadedPreviewKey(uploadedKey)))
                assertNull(
                    checkNotNull(mediaTestContext().imageLoader.diskCache)
                        .openSnapshot(uploadedKey),
                )
            }
        }
    }

    @Test
    fun invalidLocalVideoPosterExtractionFailsGracefullyWithoutThrowing() = runBlocking {
        val invalidVideo = temporary.newFile("invalid.mp4").apply { writeText("not a video") }
        SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
            ArtifactImageFiles(::mediaTestContext, transfers).use { files ->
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
                ArtifactImageFiles(::mediaTestContext, transfers).use { files ->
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

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun animatedGifAndWebPDecodeStaticThumbnailsAndPreserveFormatMetadataAcrossCaches() =
        runBlocking {
            val gifFile =
                temporary.newFile("uploaded.gif").apply {
                    writeBytes(AnimatedImageTestFixtures.animatedGif)
                }
            val gifUploadedKey = uploadedAttachmentImageKey("file-animated-gif-1")
            val gifUrl = "https://storage.test/uploaded/animated.gif".toHttpUrl()
            val gifVersion = imageVersion("file-animated-gif-1", gifUrl)

            MockWebServer().use { server ->
                server.enqueue(
                    MockResponse().setBody(Buffer().write(AnimatedImageTestFixtures.animatedWebP)),
                )
                val webpUrl = server.url("/signed/animated.webp")
                val webpVersion = imageVersion("file-animated-webp-1", webpUrl)
                val aliasedVersion = "$webpVersion/alias"
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    ArtifactImageFiles(::mediaTestContext, transfers).use { files ->
                        assertTrue(files.retainLocalFile(gifUploadedKey, gifFile))
                        val previewKey = files.uploadedPreviewKey(gifUploadedKey)
                        assertEquals(
                            AnimatedImageFormat.Gif,
                            files.cachedImage(previewKey)?.animatedFormat,
                        )
                        val diskGif =
                            checkNotNull(
                                files.cachedBitmapFromDisk(gifUploadedKey, gifUploadedKey, 120),
                            )
                        assertEquals(
                            AnimatedImageFormat.Gif,
                            files.cachedImage(gifUploadedKey, 120)?.animatedFormat,
                        )
                        val aliasedGif =
                            checkNotNull(
                                files.cachedBitmapFromDisk(gifUploadedKey, aliasedVersion, 120),
                            )
                        assertSame(diskGif, aliasedGif)
                        assertEquals(
                            AnimatedImageFormat.Gif,
                            files.cachedImage(aliasedVersion, 120)?.animatedFormat,
                        )
                        assertNotNull(
                            files.bitmap(
                                gifUrl,
                                gifVersion,
                                120,
                                fallbackCacheKey = gifUploadedKey,
                            ),
                        )
                        assertEquals(
                            AnimatedImageFormat.Gif,
                            files.cachedImage(gifVersion, 120)?.animatedFormat,
                        )
                        assertNotNull(
                            files.withFile(
                                gifUrl,
                                gifVersion,
                                cachedOnly = true,
                                fallbackCacheKey = gifUploadedKey,
                            ) {
                                it.file
                            },
                        )

                        assertNotNull(files.bitmap(webpUrl, webpVersion, 120))
                        assertEquals(
                            AnimatedImageFormat.WebP,
                            files.cachedImage(webpVersion, 120)?.animatedFormat,
                        )
                        assertEquals(1, server.requestCount)
                    }
                }
            }
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun staticGifAndStaticWebPCacheWithoutAnimatedFormatMetadata() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setBody(Buffer().write(AnimatedImageTestFixtures.staticGif)),
            )
            server.enqueue(
                MockResponse().setBody(Buffer().write(AnimatedImageTestFixtures.staticWebP)),
            )
            val gifUrl = server.url("/signed/static.gif")
            val webpUrl = server.url("/signed/static.webp")
            val gifVersion = imageVersion("file-static-gif-1", gifUrl)
            val webpVersion = imageVersion("file-static-webp-1", webpUrl)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                ArtifactImageFiles(::mediaTestContext, transfers).use { files ->
                    assertNotNull(files.bitmap(gifUrl, gifVersion, 120))
                    val cachedGif = checkNotNull(files.cachedImage(gifVersion, 120))
                    assertNull(cachedGif.animatedFormat)

                    assertNotNull(files.bitmap(webpUrl, webpVersion, 120))
                    val cachedWebp = checkNotNull(files.cachedImage(webpVersion, 120))
                    assertNull(cachedWebp.animatedFormat)
                }
            }
        }
    }
}
