package ai.okou.android.artifacts

import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.imageVersion
import ai.okou.android.testing.WarmedNativeRuntimeLoader
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.gif.AnimatedImageDecoder
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.Options
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.FileSystem
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

internal object AnimatedImageTestFixtures {
    // 2-frame 1x1 GIF89a generated with ffmpeg.
    val animatedGif: ByteArray =
        Base64.decode(
            "R0lGODlhAQABAIAAAP8AAAAA/yH5BAAKAAAALAAAAAABAAEAAAICRAEAIfkEAAoAAAAsAAAAAAEAAQAAAgJMAQA7",
            Base64.DEFAULT,
        )

    // 1-frame 1x1 GIF89a generated with ffmpeg.
    val staticGif: ByteArray =
        Base64.decode(
            "R0lGODlhAQABAIAAAP8AAAAA/yH5BAAKAAAALAAAAAABAAEAAAICRAEAOw==",
            Base64.DEFAULT,
        )

    // 2-frame 2x2 Animated WebP (VP8X animation flag set) generated with ffmpeg.
    val animatedWebP: ByteArray =
        Base64.decode(
            "UklGRsAAAABXRUJQVlA4WAoAAAACAAAAAQAAAQAAQU5JTQYAAAD/////AABBTk1GSAAAAAAAAAAAAAEAAAEAAGQAAAJWUDggMAAAANABAJ0BKgIAAgACADQloAJ0ugH4AAOwAP7w6Pf/ILlhdcjX/yA/5Af8gP/48gAAAEFOTUZEAAAAAAAAAAAAAQAAAQAAZAAAAFZQOCAsAAAAlAEAnQEqAgACAAAANCWgAnS6AAOYAP75k2//kB//kB//kB//ID/iF3sgMAA=",
            Base64.DEFAULT,
        )

    // 1-frame 2x2 lossy WebP generated with ffmpeg.
    val staticWebP: ByteArray =
        Base64.decode(
            "UklGRjwAAABXRUJQVlA4IDAAAADQAQCdASoCAAIAAgA0JaACdLoB+AADsAD+8Oj3/yC5YXXI1/8gP+QH/ID/+PIAAAA=",
            Base64.DEFAULT,
        )

    // 1x1 PNG.
    val staticPng: ByteArray =
        Base64.decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGN4X28IAAQAAaCXWPbdAAAAAElFTkSuQmCC",
            Base64.DEFAULT,
        )

    fun ftypBox(majorBrand: String, vararg compatibleBrands: String): ByteArray {
        val totalSize = 16 + compatibleBrands.size * 4
        return ByteArrayOutputStream(totalSize)
            .apply {
                write((totalSize ushr 24) and 0xFF)
                write((totalSize ushr 16) and 0xFF)
                write((totalSize ushr 8) and 0xFF)
                write(totalSize and 0xFF)
                write("ftyp".toByteArray(Charsets.US_ASCII))
                write(majorBrand.toByteArray(Charsets.US_ASCII))
                write(byteArrayOf(0, 0, 0, 0))
                for (brand in compatibleBrands) {
                    write(brand.toByteArray(Charsets.US_ASCII))
                }
            }
            .toByteArray()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MediaTestApplication::class)
class ArtifactImageFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun decodedThumbnailSurvivesSourceEvictionAndNewVersionsMiss() =
        withServerImageFiles { server, files ->
            val png = AnimatedImageTestFixtures.staticPng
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
            server.enqueueBytes(AnimatedImageTestFixtures.staticPng)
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
            val local =
                temporary.newFile("evict-memory.png").apply {
                    writeBytes(AnimatedImageTestFixtures.staticPng)
                }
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

    private fun tempFile(name: String, bytes: ByteArray): File =
        temporary.newFile(name).apply { writeBytes(bytes) }

    private fun tempFile(name: String, text: String): File =
        temporary.newFile(name).apply { writeText(text) }

    @Test
    fun detectsMultiFrameGif89aAndGif87aWithLocalColorTables() {
        assertTrue(isAnimatedImage(tempFile("animated.gif", AnimatedImageTestFixtures.animatedGif)))

        // Hand-built GIF87a with no GCT and a 2-entry local color table on frame 1.
        val gif87aTwoFrames =
            byteArrayOf(
                'G'.code.toByte(),
                'I'.code.toByte(),
                'F'.code.toByte(),
                '8'.code.toByte(),
                '7'.code.toByte(),
                'a'.code.toByte(),
                1,
                0,
                1,
                0,
                0x00, // no GCT
                0,
                0,
                // Frame 1 with LCT flag (0x80, size=0 -> 2 colors = 6 bytes).
                0x2C,
                0,
                0,
                0,
                0,
                1,
                0,
                1,
                0,
                0x80.toByte(),
                0,
                0,
                0,
                255.toByte(),
                255.toByte(),
                255.toByte(),
                0x02, // LZW min code size
                0x02,
                0x4C,
                0x01,
                0x00, // sub-block terminator
                // Frame 2 descriptor starts here.
                0x2C,
                0,
                0,
                0,
                0,
                1,
                0,
                1,
                0,
                0x00,
                0x02,
                0x00,
                0x3B,
            )
        assertTrue(isAnimatedImage(ByteArrayInputStream(gif87aTwoFrames)))
    }

    @Test
    fun rejectsSingleFrameGifStaticWebPStaticHeifAndBrokenFiles() {
        val staticFiles =
            listOf(
                tempFile("static.gif", AnimatedImageTestFixtures.staticGif),
                tempFile("static.webp", AnimatedImageTestFixtures.staticWebP),
                tempFile("pixel.png", AnimatedImageTestFixtures.staticPng),
                tempFile("icon.svg", """<svg xmlns="http://www.w3.org/2000/svg"><rect/></svg>"""),
                File(temporary.root, "missing.gif"),
            )
        staticFiles.forEach { assertFalse(it.name, isAnimatedImage(it)) }

        val vp8xStaticWebP =
            byteArrayOf(
                'R'.code.toByte(),
                'I'.code.toByte(),
                'F'.code.toByte(),
                'F'.code.toByte(),
                0x1A,
                0,
                0,
                0,
                'W'.code.toByte(),
                'E'.code.toByte(),
                'B'.code.toByte(),
                'P'.code.toByte(),
                'V'.code.toByte(),
                'P'.code.toByte(),
                '8'.code.toByte(),
                'X'.code.toByte(),
                0x0A,
                0,
                0,
                0,
                0x10, // alpha bit set, animation bit (0x02) clear
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
            )
        val truncatedFtyp =
            byteArrayOf(
                0,
                0,
                0,
                12,
                'f'.code.toByte(),
                't'.code.toByte(),
                'y'.code.toByte(),
                'p'.code.toByte(),
            )
        listOf(
                vp8xStaticWebP,
                AnimatedImageTestFixtures.ftypBox("heic", "mif1", "heic"),
                AnimatedImageTestFixtures.ftypBox("avif", "mif1", "miaf"),
                AnimatedImageTestFixtures.ftypBox("isom", "iso2", "mp41", "hvc1"),
                truncatedFtyp,
                AnimatedImageTestFixtures.animatedGif.copyOf(16),
            )
            .forEach { assertFalse(isAnimatedImage(ByteArrayInputStream(it))) }
    }

    @Test
    fun detectsAnimatedWebPAndAnimatedHeifContainerBrands() {
        assertTrue(
            isAnimatedImage(tempFile("animated.webp", AnimatedImageTestFixtures.animatedWebP)),
        )

        val compatibleMsf1 = AnimatedImageTestFixtures.ftypBox("mif1", "heic", "msf1")
        listOf(
                AnimatedImageTestFixtures.ftypBox("msf1", "hevc"),
                AnimatedImageTestFixtures.ftypBox("hevc", "msf1"),
                AnimatedImageTestFixtures.ftypBox("hevx"),
                compatibleMsf1,
            )
            .forEach { assertTrue(isAnimatedImage(ByteArrayInputStream(it))) }

        assertTrue(isAnimatedImage(tempFile("sequence.heics", compatibleMsf1)))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun probeImageHeaderReportsNativeAnimationMimeAndDimensions() {
        data class HeaderCase(
            val name: String,
            val bytes: ByteArray,
            val animated: Boolean,
            val mime: String,
            val dims: Pair<Int, Int>? = null,
        )
        listOf(
                HeaderCase(
                    "native-anim.gif",
                    AnimatedImageTestFixtures.animatedGif,
                    true,
                    "image/gif",
                    1 to 1,
                ),
                HeaderCase(
                    "native-static.gif",
                    AnimatedImageTestFixtures.staticGif,
                    false,
                    "image/gif",
                ),
                HeaderCase(
                    "native-anim.webp",
                    AnimatedImageTestFixtures.animatedWebP,
                    true,
                    "image/webp",
                    2 to 2,
                ),
                HeaderCase(
                    "native-static.webp",
                    AnimatedImageTestFixtures.staticWebP,
                    false,
                    "image/webp",
                ),
                HeaderCase(
                    "native-static.png",
                    AnimatedImageTestFixtures.staticPng,
                    false,
                    "image/png",
                ),
            )
            .forEach { case ->
                val header = checkNotNull(probeImageHeader(tempFile(case.name, case.bytes)))
                assertEquals(case.name, case.animated, header.isAnimated)
                assertEquals(case.name, case.mime, header.mimeType)
                case.dims?.let { (w, h) ->
                    assertEquals(w, header.width)
                    assertEquals(h, header.height)
                }
            }

        listOf(
                tempFile("native.svg", """<svg xmlns="http://www.w3.org/2000/svg"><rect/></svg>"""),
                tempFile("corrupt.bin", byteArrayOf(1, 2, 3, 4)),
                File(temporary.root, "missing.png"),
            )
            .forEach { assertNull(it.name, probeImageHeader(it)) }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun probeImageHeaderAndIsAnimatedImageAreSafeAcrossConcurrentWorkerThreads() {
        assertTrue(WarmedNativeRuntimeLoader.isJniConstantsWarmed)

        val cases =
            listOf(
                Triple(
                    tempFile("concurrent-a.png", AnimatedImageTestFixtures.staticPng),
                    "image/png",
                    false,
                ),
                Triple(
                    tempFile("concurrent-b.png", AnimatedImageTestFixtures.staticPng),
                    "image/png",
                    false,
                ),
                Triple(
                    tempFile("concurrent-anim.gif", AnimatedImageTestFixtures.animatedGif),
                    "image/gif",
                    true,
                ),
                Triple(
                    tempFile("concurrent-anim.webp", AnimatedImageTestFixtures.animatedWebP),
                    "image/webp",
                    true,
                ),
            )
        val workers = Executors.newFixedThreadPool(cases.size)
        val start = CyclicBarrier(cases.size)
        try {
            val tasks = cases.map { (file, expectedMime, expectedAnimated) ->
                workers.submit {
                    repeat(4) {
                        start.await(5, TimeUnit.SECONDS)
                        val header = checkNotNull(probeImageHeader(file))
                        assertEquals(expectedMime, header.mimeType)
                        assertEquals(expectedAnimated, header.isAnimated)
                        assertEquals(expectedAnimated, isAnimatedImage(file))
                    }
                }
            }
            tasks.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun gatedDecoderFactoryRoutesAllAnimatedFormatsAndSkipsStaticOrSvg() {
        val context = mediaTestContext()
        val loader = context.imageLoader
        val defaultOptions =
            Options(
                context = context,
                extras = ImageRequest.Builder(context).data("test").build().extras,
            )
        val optedInOptions =
            Options(
                context = context,
                extras =
                    ImageRequest.Builder(context)
                        .data("test")
                        .allowAnimatedImage(true)
                        .build()
                        .extras,
            )

        fun fetchResult(bytes: ByteArray): SourceFetchResult =
            SourceFetchResult(
                source = ImageSource(Buffer().write(bytes), FileSystem.SYSTEM),
                mimeType = null,
                dataSource = DataSource.DISK,
            )

        val enabledFactory = GatedAnimatedImageDecoderFactory(enabled = { true })
        val disabledFactory = GatedAnimatedImageDecoderFactory(enabled = { false })
        val animatedHeif = AnimatedImageTestFixtures.ftypBox("msf1", "hevc")
        val staticHeif = AnimatedImageTestFixtures.ftypBox("heic", "mif1")
        val animatedAvif = AnimatedImageTestFixtures.ftypBox("avis", "mif1", "miaf")
        val svgBytes = """<svg xmlns="http://www.w3.org/2000/svg"><rect/></svg>""".toByteArray()

        assertNull(
            enabledFactory.create(
                fetchResult(AnimatedImageTestFixtures.animatedGif),
                defaultOptions,
                loader,
            ),
        )
        assertNull(
            disabledFactory.create(
                fetchResult(AnimatedImageTestFixtures.animatedGif),
                optedInOptions,
                loader,
            ),
        )
        listOf(
                AnimatedImageTestFixtures.animatedGif,
                AnimatedImageTestFixtures.animatedWebP,
                animatedHeif,
            )
            .forEach { bytes ->
                assertTrue(
                    enabledFactory.create(fetchResult(bytes), optedInOptions, loader)
                        is AnimatedImageDecoder,
                )
            }
        listOf(
                AnimatedImageTestFixtures.staticWebP,
                staticHeif,
                AnimatedImageTestFixtures.staticPng,
                svgBytes,
            )
            .forEach { bytes ->
                assertNull(enabledFactory.create(fetchResult(bytes), optedInOptions, loader))
            }

        // When the OS reports an animated format outside GIF/WebP/HEIF (e.g. Animated AVIF),
        // GatedAnimatedImageDecoderFactory still routes directly to AnimatedImageDecoder.
        val osAnimatedFactory =
            GatedAnimatedImageDecoderFactory(enabled = { true }, isAnimated = { true })
        val avifDecoder =
            osAnimatedFactory.create(fetchResult(animatedAvif), optedInOptions, loader)
        assertNotNull(avifDecoder)
        assertTrue(avifDecoder is AnimatedImageDecoder)
    }

    private fun landscapePng(color: Int): ByteArray =
        ByteArrayOutputStream()
            .apply {
                val source = Bitmap.createBitmap(4, 2, Bitmap.Config.ARGB_8888)
                source.eraseColor(color)
                assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, this))
            }
            .toByteArray()
}
