package ai.okou.android.artifacts

import ai.okou.android.api.*
import ai.okou.android.artifacts.AnimatedImageTestFixtures as Images
import android.graphics.*
import android.util.Base64
import coil3.decode.*
import coil3.fetch.SourceFetchResult
import coil3.gif.*
import coil3.imageLoader
import coil3.request.*
import java.io.*
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.*
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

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
                for (brand in compatibleBrands) write(brand.toByteArray(Charsets.US_ASCII))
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
            val png = Images.staticPng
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
    fun galleryDecodeKeepsTheTopCropSharpAfterASquarePreview() =
        withServerImageFiles { server, files ->
            val image = Bitmap.createBitmap(128, 1152, Bitmap.Config.ARGB_8888)
            val bytes = ByteArrayOutputStream()
            image.eraseColor(Color.RED)
            image.compress(Bitmap.CompressFormat.PNG, 100, bytes)
            server.enqueueBytes(bytes.toByteArray())
            val url = server.url("/page.png")
            val version = imageVersion("tall", url)
            val square = checkNotNull(files.bitmap(url, version, 128))
            val page = checkNotNull(files.bitmap(url, version, 128, height = 2048))
            assertTrue(page.width > square.width)
            assertEquals(128, page.width)
            assertSame(square, files.bitmap(url, version, 128))
            assertSame(page, files.bitmap(url, version, 128, height = 2048))
            assertEquals(1, server.requestCount)
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun retainedUploadedImageBytesServeThumbnailsAndOriginalsWithoutDownloading() =
        withServerImageFiles { server, files ->
            // 4x2 landscape PNG so Scale.FIT decoding preserves the 2:1 aspect ratio.
            val png = landscapePng(Color.RED)
            val local = tempFile("uploaded.png", png)
            val uploadedKey = uploadedAttachmentImageKey("file-uploaded-1")
            server.enqueueBytes(png)
            val originalUrl = server.url("/signed/uploaded.png?X-Amz-Signature=sig1")
            val resizedUrl = server.url("/cdn-cgi/image/width=240/signed/uploaded.png")
            val version = imageVersion("file-uploaded-1", originalUrl)
            assertTrue(files.retainLocalFile(uploadedKey, local))
            assertTrue(local.delete())
            assertNotNull(files.cachedBitmap(files.uploadedPreviewKey(uploadedKey)))

            val thumbOrNull = files.bitmap(resizedUrl, "$version/thumb/240", 240, uploadedKey)
            val thumb = checkNotNull(thumbOrNull)
            assertTrue(thumb.width in 1..240)
            assertTrue(thumb.height in 1..240)
            assertTrue(thumb.width > thumb.height)
            assertEquals(0, server.requestCount)

            suspend fun originalBytes(cachedOnly: Boolean) =
                files.withFile(originalUrl, version, cachedOnly, fallbackCacheKey = uploadedKey) {
                    it.file.readBytes()
                }

            assertArrayEquals(png, originalBytes(cachedOnly = true))
            assertEquals(0, server.requestCount)

            // Evicting the disk fallback falls back cleanly to the network.
            assertTrue(checkNotNull(mediaTestContext().imageLoader.diskCache).remove(uploadedKey))
            assertNull(files.cachedFile(originalUrl, version, uploadedKey))
            assertArrayEquals(png, originalBytes(cachedOnly = false))
            assertEquals(1, server.requestCount)
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun unreadableRetainedUploadedBytesEvictFallbackAndRecoverFromNetwork() =
        withServerImageFiles { server, files ->
            val corrupt = tempFile("corrupt.png", "not a png")
            val uploadedKey = uploadedAttachmentImageKey("file-corrupt-1")
            server.enqueueBytes(Images.staticPng)
            val url = server.url("/signed/healthy.png")
            val version = imageVersion("file-corrupt-1", url)
            assertTrue(files.retainLocalFile(uploadedKey, corrupt))
            assertNull(files.bitmap(url, version, 120, fallbackCacheKey = uploadedKey))
            assertEquals(0, server.requestCount)
            assertNull(files.cachedFile(url, version, uploadedKey))
            assertNotNull(files.bitmap(url, version, 120, fallbackCacheKey = uploadedKey))
            assertEquals(1, server.requestCount)
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun oversizedUploadedImageWarmsMemoryPreviewWithoutRetainingDiskBytes() =
        withImageFiles { files ->
            val png = landscapePng(Color.BLUE)
            val local = tempFile("oversized.png", png)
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
            val invalidVideo = tempFile("invalid.mp4", "not a video")
            val cacheKey = uploadedAttachmentVideoPosterKey("video-invalid-1")
            assertFalse(files.retainLocalVideoPoster(cacheKey, invalidVideo))
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun removeMemoryPreviewClearsWarmedAndDiskDecodedUploadKeysWithoutTouchingAuthorizedThumbnails() =
        withImageFiles { files ->
            val local = tempFile("evict-memory.png", Images.staticPng)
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
            val gifFile = tempFile("uploaded.gif", Images.animatedGif)
            val gifUploadedKey = uploadedAttachmentImageKey("file-animated-gif-1")
            val gifUrl = "https://storage.test/uploaded/animated.gif".toHttpUrl()
            val gifVersion = imageVersion("file-animated-gif-1", gifUrl)

            server.enqueueBytes(Images.animatedWebP)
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
            assertNotNull(files.cachedFile(gifUrl, gifVersion, gifUploadedKey))

            assertNotNull(files.bitmap(webpUrl, webpVersion, 120))
            assertTrue(files.cachedImage(webpVersion, 120)?.isAnimated == true)

            server.enqueueBytes(Images.staticGif)
            val staticGifUrl = server.url("/signed/static.gif")
            val staticGifVersion = imageVersion("file-static-gif-1", staticGifUrl)
            assertNotNull(files.bitmap(staticGifUrl, staticGifVersion, 120))
            assertFalse(checkNotNull(files.cachedImage(staticGifVersion, 120)).isAnimated)
            assertEquals(2, server.requestCount)
        }

    private suspend fun ArtifactImageFiles.cachedFile(
        url: HttpUrl,
        version: String?,
        fallback: String,
    ) = withFile(url, version, cachedOnly = true, fallbackCacheKey = fallback) { it.file }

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

    private fun MockWebServer.enqueueBytes(bytes: ByteArray) =
        enqueue(MockResponse().setBody(Buffer().write(bytes)))

    private fun tempFile(name: String, bytes: ByteArray): File =
        temporary.newFile(name).apply { writeBytes(bytes) }

    private fun tempFile(name: String, text: String): File =
        temporary.newFile(name).apply { writeText(text) }

    private fun asciiAndHex(vararg parts: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (part in parts) {
            if (part.startsWith("0x")) {
                val hex = part.removePrefix("0x").filterNot(Char::isWhitespace)
                for (i in hex.indices step 2) out.write(hex.substring(i, i + 2).toInt(16))
            } else {
                out.write(part.toByteArray(Charsets.US_ASCII))
            }
        }
        return out.toByteArray()
    }

    @Test
    fun detectsMultiFrameGif89aAndGif87aWithLocalColorTables() {
        assertTrue(isAnimatedImage(tempFile("animated.gif", Images.animatedGif)))

        // Hand-built GIF87a with no GCT and a 2-entry local color table on frame 1.
        val gif87aTwoFrames =
            asciiAndHex(
                "GIF87a",
                "0x0100 0100 00 0000", // 1x1, no GCT
                "0x2C 0000 0000 0100 0100 80", // Frame 1 with LCT flag (2 colors = 6 bytes)
                "0x000000 FFFFFF", // LCT
                "0x02 02 4C01 00", // LZW min code size + sub-block + terminator
                "0x2C 0000 0000 0100 0100 00 02 00 3B", // Frame 2 + trailer
            )
        assertTrue(isAnimatedImage(ByteArrayInputStream(gif87aTwoFrames)))
    }

    @Test
    fun rejectsSingleFrameGifStaticWebPStaticHeifAndBrokenFiles() {
        val staticFiles =
            listOf(
                tempFile("static.gif", Images.staticGif),
                tempFile("static.webp", Images.staticWebP),
                tempFile("pixel.png", Images.staticPng),
                tempFile("icon.svg", """<svg xmlns="http://www.w3.org/2000/svg"><rect/></svg>"""),
                File(temporary.root, "missing.gif"),
            )
        staticFiles.forEach { assertFalse(it.name, isAnimatedImage(it)) }

        val vp8xStaticWebP =
            asciiAndHex(
                "RIFF",
                "0x1A000000",
                "WEBPVP8X",
                "0x0A000000 10 000000000000000000", // alpha bit set, animation bit (0x02) clear
            )
        val truncatedFtyp = asciiAndHex("0x0000000C", "ftyp")
        listOf(
                vp8xStaticWebP,
                Images.ftypBox("heic", "mif1", "heic"),
                Images.ftypBox("avif", "mif1", "miaf"),
                Images.ftypBox("isom", "iso2", "mp41", "hvc1"),
                truncatedFtyp,
                Images.animatedGif.copyOf(16),
            )
            .forEach { assertFalse(isAnimatedImage(ByteArrayInputStream(it))) }
    }

    @Test
    fun detectsAnimatedWebPAndAnimatedHeifContainerBrands() {
        assertTrue(isAnimatedImage(tempFile("animated.webp", Images.animatedWebP)))

        val compatibleMsf1 = Images.ftypBox("mif1", "heic", "msf1")
        listOf(
                Images.ftypBox("msf1", "hevc"),
                Images.ftypBox("hevc", "msf1"),
                Images.ftypBox("hevx"),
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
                HeaderCase("native-anim.gif", Images.animatedGif, true, "image/gif", 1 to 1),
                HeaderCase("native-static.gif", Images.staticGif, false, "image/gif"),
                HeaderCase("native-anim.webp", Images.animatedWebP, true, "image/webp", 2 to 2),
                HeaderCase("native-static.webp", Images.staticWebP, false, "image/webp"),
                HeaderCase("native-static.png", Images.staticPng, false, "image/png"),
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
                    ImageRequest.Builder(context).data("test").allowAnimatedImage().build().extras,
            )

        fun fetchResult(bytes: ByteArray): SourceFetchResult =
            SourceFetchResult(
                source = ImageSource(Buffer().write(bytes), FileSystem.SYSTEM),
                mimeType = null,
                dataSource = DataSource.DISK,
            )

        val factory = GatedAnimatedImageDecoderFactory()
        val animatedHeif = Images.ftypBox("msf1", "hevc")
        val staticHeif = Images.ftypBox("heic", "mif1")
        val animatedAvif = Images.ftypBox("avis", "mif1", "miaf")
        val svgBytes = """<svg xmlns="http://www.w3.org/2000/svg"><rect/></svg>""".toByteArray()

        assertEquals(AnimatedImageDecoder.ENCODED_LOOP_COUNT, optedInOptions.repeatCount)
        assertNull(factory.create(fetchResult(Images.animatedGif), defaultOptions, loader))
        listOf(Images.animatedGif, Images.animatedWebP, animatedHeif).forEach { bytes ->
            assertTrue(
                factory.create(fetchResult(bytes), optedInOptions, loader) is AnimatedImageDecoder,
            )
        }
        listOf(Images.staticWebP, staticHeif, Images.staticPng, svgBytes).forEach { bytes ->
            assertNull(factory.create(fetchResult(bytes), optedInOptions, loader))
        }

        // When the OS reports an animated format outside GIF/WebP/HEIF (e.g. Animated AVIF),
        // GatedAnimatedImageDecoderFactory still routes directly to AnimatedImageDecoder.
        val osAnimatedFactory = GatedAnimatedImageDecoderFactory(isAnimated = { true })
        val avifDecoder =
            osAnimatedFactory.create(fetchResult(animatedAvif), optedInOptions, loader)
        assertTrue(avifDecoder is AnimatedImageDecoder)
    }

    @Test
    fun gatedDecoderFactoryReusesVerifiedFileDecisionAndReprobesChanges() {
        val context = mediaTestContext()
        val loader = context.imageLoader
        val gifFile = tempFile("verified.gif", Images.animatedGif)
        val otherFile = tempFile("other.png", Images.staticPng)
        val avifFile = tempFile("native.avif", Images.ftypBox("avis", "mif1", "miaf"))

        fun fileFetchResult(file: File): SourceFetchResult =
            SourceFetchResult(
                source = ImageSource(file.toOkioPath(), FileSystem.SYSTEM),
                mimeType = null,
                dataSource = DataSource.DISK,
            )

        fun optionsFor(request: ImageRequest): Options =
            Options(context = context, extras = request.extras)

        var probes = 0
        val factory = GatedAnimatedImageDecoderFactory { result ->
            probes++
            isAnimatedSource(result)
        }

        fun createDecoder(file: File, options: Options): Decoder? =
            factory.create(fileFetchResult(file), options, loader)

        val verified = checkNotNull(verifyAnimatedImage(gifFile))
        val verifiedRequest =
            ImageRequest.Builder(context).data(gifFile).allowAnimatedImage(verified).build()
        val verifiedOptions = optionsFor(verifiedRequest)

        assertEquals(AnimatedImageDecoder.ENCODED_LOOP_COUNT, verifiedOptions.repeatCount)
        assertTrue(createDecoder(gifFile, verifiedOptions) is AnimatedImageDecoder)
        assertEquals(0, probes)

        val unclassified =
            optionsFor(ImageRequest.Builder(context).data(gifFile).allowAnimatedImage().build())
        assertTrue(createDecoder(gifFile, unclassified) is AnimatedImageDecoder)
        assertEquals(1, probes)

        val cleared = optionsFor(verifiedRequest.newBuilder().allowAnimatedImage().build())
        assertTrue(createDecoder(gifFile, cleared) is AnimatedImageDecoder)
        assertEquals(2, probes)

        val copiedOptions = optionsFor(verifiedRequest.newBuilder().data(otherFile).build())
        assertNull(createDecoder(otherFile, copiedOptions))
        assertEquals(3, probes)

        val bufferResult =
            SourceFetchResult(
                source = ImageSource(Buffer().write(Images.staticPng), FileSystem.SYSTEM),
                mimeType = null,
                dataSource = DataSource.MEMORY,
            )
        assertNull(factory.create(bufferResult, verifiedOptions, loader))
        assertEquals(4, probes)

        gifFile.writeBytes(Images.staticPng)
        assertNull(createDecoder(gifFile, verifiedOptions))
        assertEquals(5, probes)

        assertTrue(gifFile.delete())
        assertNull(createDecoder(gifFile, verifiedOptions))
        assertEquals(6, probes)

        val avifVerified = checkNotNull(classifyAnimatedImage(avifFile, probe = { true }).verified)
        val avifRequest =
            ImageRequest.Builder(context)
                .data(avifFile)
                .allowAnimatedImage(avifVerified)
                .build()
        val avifOptions = optionsFor(avifRequest)
        var avifProbes = 0
        val osAnimatedFactory = GatedAnimatedImageDecoderFactory {
            avifProbes++
            true
        }
        assertTrue(
            osAnimatedFactory.create(fileFetchResult(avifFile), avifOptions, loader)
                is AnimatedImageDecoder,
        )
        assertEquals(0, avifProbes)

        val mutatedFile = tempFile("mutated.gif", Images.animatedGif)
        val midProbeMutated =
            classifyAnimatedImage(mutatedFile) { file ->
                val animated = isAnimatedImage(file)
                file.writeBytes(Images.staticPng)
                animated
            }
        assertTrue(midProbeMutated.isAnimated)
        assertNull(midProbeMutated.verified)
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
