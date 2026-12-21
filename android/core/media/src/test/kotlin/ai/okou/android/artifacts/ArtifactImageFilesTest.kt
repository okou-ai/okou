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
    fun decodedThumbnailSurvivesSourceEvictionAndNewVersionsMiss() =
        withServerImageFiles { server, files ->
            val png = onePixelPng()
            repeat(2) { server.enqueueBytes(png) }
            val url = server.url("/image")
            val first = checkNotNull(files.bitmap(url, imageVersion("v1", url), 120))
            val key =
                checkNotNull(
                    files.withFile(url, imageVersion("v1", url), cachedOnly = true) { it.cacheKey },
                )
            assertTrue(checkNotNull(mediaTestContext().imageLoader.diskCache).remove(key))
            assertNull(files.withFile(url, imageVersion("v1", url), cachedOnly = true) { it.file })

            assertSame(first, files.bitmap(url, imageVersion("v1", url), 120))
            assertEquals(1, server.requestCount)

            assertNotSame(first, checkNotNull(files.bitmap(url, imageVersion("v2", url), 120)))
            assertEquals(2, server.requestCount)
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun retainedUploadedImageBytesServeThumbnailsAndOriginalsWithoutDownloading() =
        withServerImageFiles { server, files ->
            // 4x2 landscape PNG so Scale.FIT decoding preserves the 2:1 aspect ratio.
            val png = landscapePng(Color.RED)
            val local = temporary.newFile("uploaded.png").apply { writeBytes(png) }
            val uploadedKey = uploadedAttachmentImageKey("file-uploaded-1")
            server.enqueueBytes(png)
            val originalUrl = server.url("/signed/uploaded.png?X-Amz-Signature=sig1")
            val resizedUrl = server.url("/cdn-cgi/image/width=240/signed/uploaded.png")
            val version = imageVersion("file-uploaded-1", originalUrl)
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
            assertTrue(checkNotNull(mediaTestContext().imageLoader.diskCache).remove(uploadedKey))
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

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun unreadableRetainedUploadedBytesEvictFallbackAndRecoverFromNetwork() =
        withServerImageFiles { server, files ->
            val corrupt = temporary.newFile("corrupt.png").apply { writeText("not a png") }
            val uploadedKey = uploadedAttachmentImageKey("file-corrupt-1")
            server.enqueueBytes(onePixelPng())
            val url = server.url("/signed/healthy.png")
            val version = imageVersion("file-corrupt-1", url)
            assertTrue(files.retainLocalFile(uploadedKey, corrupt))
            assertNull(files.bitmap(url, version, 120, fallbackCacheKey = uploadedKey))
            assertEquals(0, server.requestCount)
            assertNull(
                files.withFile(url, version, cachedOnly = true, fallbackCacheKey = uploadedKey) {
                    it.file
                },
            )
            assertNotNull(files.bitmap(url, version, 120, fallbackCacheKey = uploadedKey))
            assertEquals(1, server.requestCount)
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun oversizedUploadedImageWarmsMemoryPreviewWithoutRetainingDiskBytes() =
        withImageFiles { files ->
            val png = landscapePng(Color.BLUE)
            val local = temporary.newFile("oversized.png").apply { writeBytes(png) }
            val uploadedKey = uploadedAttachmentImageKey("file-oversized-1")
            assertFalse(
                files.retainLocalFile(uploadedKey, local, maxDiskBytes = (png.size - 1).toLong()),
            )
            assertNotNull(files.cachedBitmap(files.uploadedPreviewKey(uploadedKey)))
            assertNull(
                checkNotNull(mediaTestContext().imageLoader.diskCache).openSnapshot(uploadedKey),
            )
        }

    @Test
    fun invalidLocalVideoPosterExtractionFailsGracefullyWithoutThrowing() =
        withImageFiles { files ->
            val invalidVideo = temporary.newFile("invalid.mp4").apply { writeText("not a video") }
            assertFalse(
                files.retainLocalVideoPoster(
                    uploadedAttachmentVideoPosterKey("video-invalid-1"),
                    invalidVideo,
                ),
            )
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun removeMemoryPreviewClearsWarmedAndDiskDecodedUploadKeysWithoutTouchingAuthorizedThumbnails() =
        withImageFiles { files ->
            val local = temporary.newFile("evict-memory.png").apply { writeBytes(onePixelPng()) }
            val uploadedKey = uploadedAttachmentImageKey("file-evict-memory-1")
            val url = "https://storage.test/uploaded/evict-memory.png".toHttpUrl()
            val version = imageVersion("file-evict-memory-1", url)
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

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun animatedGifAndWebPDecodeStaticThumbnailsAndPreserveAnimatedFlagAcrossCaches() =
        withServerImageFiles { server, files ->
            val gifFile =
                temporary.newFile("uploaded.gif").apply {
                    writeBytes(AnimatedImageTestFixtures.animatedGif)
                }
            val gifUploadedKey = uploadedAttachmentImageKey("file-animated-gif-1")
            val gifUrl = "https://storage.test/uploaded/animated.gif".toHttpUrl()
            val gifVersion = imageVersion("file-animated-gif-1", gifUrl)

            server.enqueueBytes(AnimatedImageTestFixtures.animatedWebP)
            val webpUrl = server.url("/signed/animated.webp")
            val webpVersion = imageVersion("file-animated-webp-1", webpUrl)
            val aliasedVersion = "$webpVersion/alias"
            assertTrue(files.retainLocalFile(gifUploadedKey, gifFile))
            val previewKey = files.uploadedPreviewKey(gifUploadedKey)
            assertTrue(files.cachedImage(previewKey)?.isAnimated == true)
            val diskGif =
                checkNotNull(files.cachedBitmapFromDisk(gifUploadedKey, gifUploadedKey, 120))
            assertTrue(files.cachedImage(gifUploadedKey, 120)?.isAnimated == true)
            val aliasedGif =
                checkNotNull(files.cachedBitmapFromDisk(gifUploadedKey, aliasedVersion, 120))
            assertSame(diskGif, aliasedGif)
            assertTrue(files.cachedImage(aliasedVersion, 120)?.isAnimated == true)
            assertNotNull(files.bitmap(gifUrl, gifVersion, 120, fallbackCacheKey = gifUploadedKey))
            assertTrue(files.cachedImage(gifVersion, 120)?.isAnimated == true)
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
            assertTrue(files.cachedImage(webpVersion, 120)?.isAnimated == true)
            assertEquals(1, server.requestCount)
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun staticGifAndStaticWebPCacheWithoutAnimatedFlag() = withServerImageFiles { server, files ->
        server.enqueueBytes(AnimatedImageTestFixtures.staticGif)
        server.enqueueBytes(AnimatedImageTestFixtures.staticWebP)
        val gifUrl = server.url("/signed/static.gif")
        val webpUrl = server.url("/signed/static.webp")
        val gifVersion = imageVersion("file-static-gif-1", gifUrl)
        val webpVersion = imageVersion("file-static-webp-1", webpUrl)
        assertNotNull(files.bitmap(gifUrl, gifVersion, 120))
        val cachedGif = checkNotNull(files.cachedImage(gifVersion, 120))
        assertFalse(cachedGif.isAnimated)

        assertNotNull(files.bitmap(webpUrl, webpVersion, 120))
        val cachedWebp = checkNotNull(files.cachedImage(webpVersion, 120))
        assertFalse(cachedWebp.isAnimated)
    }

    private fun withImageFiles(block: suspend (ArtifactImageFiles) -> Unit) = runBlocking {
        SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
            ArtifactImageFiles(::mediaTestContext, transfers).use { block(it) }
        }
    }

    private fun withServerImageFiles(block: suspend (MockWebServer, ArtifactImageFiles) -> Unit) =
        runBlocking {
            MockWebServer().use { server ->
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    ArtifactImageFiles(::mediaTestContext, transfers).use { block(server, it) }
                }
            }
        }

    private fun MockWebServer.enqueueBytes(bytes: ByteArray) {
        enqueue(MockResponse().setBody(Buffer().write(bytes)))
    }

    private fun onePixelPng(): ByteArray =
        Base64.decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
            Base64.DEFAULT,
        )

    private fun landscapePng(color: Int): ByteArray =
        ByteArrayOutputStream()
            .apply {
                val source = Bitmap.createBitmap(4, 2, Bitmap.Config.ARGB_8888)
                source.eraseColor(color)
                assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, this))
            }
            .toByteArray()
}
