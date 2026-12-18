package ai.okou.android.artifacts

import ai.okou.android.testing.WarmedNativeRuntimeLoader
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
import okio.Buffer
import okio.FileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
class AnimatedImageSupportTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun detectsMultiFrameGif89aAndGif87aWithLocalColorTables() {
        val animatedGifFile =
            temporary.newFile("animated.gif").apply {
                writeBytes(AnimatedImageTestFixtures.animatedGif)
            }
        assertTrue(isAnimatedImage(animatedGifFile))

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
        val staticGifFile =
            temporary.newFile("static.gif").apply {
                writeBytes(AnimatedImageTestFixtures.staticGif)
            }
        val staticWebPFile =
            temporary.newFile("static.webp").apply {
                writeBytes(AnimatedImageTestFixtures.staticWebP)
            }
        val pngFile =
            temporary.newFile("pixel.png").apply {
                writeBytes(AnimatedImageTestFixtures.staticPng)
            }
        val svgFile =
            temporary.newFile("icon.svg").apply {
                writeText("""<svg xmlns="http://www.w3.org/2000/svg"><rect/></svg>""")
            }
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
        val staticHeic = AnimatedImageTestFixtures.ftypBox("heic", "mif1", "heic")
        val staticAvif = AnimatedImageTestFixtures.ftypBox("avif", "mif1", "miaf")
        val mp4Video = AnimatedImageTestFixtures.ftypBox("isom", "iso2", "mp41", "hvc1")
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
        val truncatedGif = AnimatedImageTestFixtures.animatedGif.copyOf(16)
        val missingFile = File(temporary.root, "missing.gif")

        assertFalse(isAnimatedImage(staticGifFile))
        assertFalse(isAnimatedImage(staticWebPFile))
        assertFalse(isAnimatedImage(pngFile))
        assertFalse(isAnimatedImage(svgFile))
        assertFalse(isAnimatedImage(ByteArrayInputStream(vp8xStaticWebP)))
        assertFalse(isAnimatedImage(ByteArrayInputStream(staticHeic)))
        assertFalse(isAnimatedImage(ByteArrayInputStream(staticAvif)))
        assertFalse(isAnimatedImage(ByteArrayInputStream(mp4Video)))
        assertFalse(isAnimatedImage(ByteArrayInputStream(truncatedFtyp)))
        assertFalse(isAnimatedImage(ByteArrayInputStream(truncatedGif)))
        assertFalse(isAnimatedImage(missingFile))
    }

    @Test
    fun detectsAnimatedWebPAndAnimatedHeifContainerBrands() {
        val webpFile =
            temporary.newFile("animated.webp").apply {
                writeBytes(AnimatedImageTestFixtures.animatedWebP)
            }
        assertTrue(isAnimatedImage(webpFile))

        val msf1Major = AnimatedImageTestFixtures.ftypBox("msf1", "hevc")
        val hevcMajor = AnimatedImageTestFixtures.ftypBox("hevc", "msf1")
        val hevxMajor = AnimatedImageTestFixtures.ftypBox("hevx")
        val compatibleMsf1 = AnimatedImageTestFixtures.ftypBox("mif1", "heic", "msf1")

        assertTrue(isAnimatedImage(ByteArrayInputStream(msf1Major)))
        assertTrue(isAnimatedImage(ByteArrayInputStream(hevcMajor)))
        assertTrue(isAnimatedImage(ByteArrayInputStream(hevxMajor)))
        assertTrue(isAnimatedImage(ByteArrayInputStream(compatibleMsf1)))

        val heifFile = temporary.newFile("sequence.heics").apply { writeBytes(compatibleMsf1) }
        assertTrue(isAnimatedImage(heifFile))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun probeImageHeaderReportsNativeAnimationMimeAndDimensions() {
        val animatedGifFile =
            temporary.newFile("native-anim.gif").apply {
                writeBytes(AnimatedImageTestFixtures.animatedGif)
            }
        val staticGifFile =
            temporary.newFile("native-static.gif").apply {
                writeBytes(AnimatedImageTestFixtures.staticGif)
            }
        val animatedWebPFile =
            temporary.newFile("native-anim.webp").apply {
                writeBytes(AnimatedImageTestFixtures.animatedWebP)
            }
        val staticWebPFile =
            temporary.newFile("native-static.webp").apply {
                writeBytes(AnimatedImageTestFixtures.staticWebP)
            }
        val pngFile =
            temporary.newFile("native-static.png").apply {
                writeBytes(AnimatedImageTestFixtures.staticPng)
            }
        val svgFile =
            temporary.newFile("native.svg").apply {
                writeText("""<svg xmlns="http://www.w3.org/2000/svg"><rect/></svg>""")
            }
        val corruptFile =
            temporary.newFile("corrupt.bin").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }

        val gifHeader = checkNotNull(probeImageHeader(animatedGifFile))
        assertTrue(gifHeader.isAnimated)
        assertEquals("image/gif", gifHeader.mimeType)
        assertEquals(1, gifHeader.width)
        assertEquals(1, gifHeader.height)

        val staticGifHeader = checkNotNull(probeImageHeader(staticGifFile))
        assertFalse(staticGifHeader.isAnimated)
        assertEquals("image/gif", staticGifHeader.mimeType)

        val webpHeader = checkNotNull(probeImageHeader(animatedWebPFile))
        assertTrue(webpHeader.isAnimated)
        assertEquals("image/webp", webpHeader.mimeType)
        assertEquals(2, webpHeader.width)
        assertEquals(2, webpHeader.height)

        val staticWebpHeader = checkNotNull(probeImageHeader(staticWebPFile))
        assertFalse(staticWebpHeader.isAnimated)
        assertEquals("image/webp", staticWebpHeader.mimeType)

        val pngHeader = checkNotNull(probeImageHeader(pngFile))
        assertFalse(pngHeader.isAnimated)
        assertEquals("image/png", pngHeader.mimeType)

        assertNull(probeImageHeader(svgFile))
        assertNull(probeImageHeader(corruptFile))
        assertNull(probeImageHeader(File(temporary.root, "missing.png")))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun probeImageHeaderAndIsAnimatedImageAreSafeAcrossConcurrentWorkerThreads() {
        assertTrue(WarmedNativeRuntimeLoader.isJniConstantsWarmed)

        val pngA = temporary.newFile("concurrent-a.png")
        pngA.writeBytes(AnimatedImageTestFixtures.staticPng)
        val pngB = temporary.newFile("concurrent-b.png")
        pngB.writeBytes(AnimatedImageTestFixtures.staticPng)
        val gif = temporary.newFile("concurrent-anim.gif")
        gif.writeBytes(AnimatedImageTestFixtures.animatedGif)
        val webp = temporary.newFile("concurrent-anim.webp")
        webp.writeBytes(AnimatedImageTestFixtures.animatedWebP)
        val cases =
            listOf(
                Triple(pngA, "image/png", false),
                Triple(pngB, "image/png", false),
                Triple(gif, "image/gif", true),
                Triple(webp, "image/webp", true),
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
    fun isSvgDocumentMatchesRootSvgAndRejectsHtmlXmlMarkdownAndBinary() {
        fun tempWith(name: String, content: String): File =
            temporary.newFile(name).apply { writeText(content) }

        assertTrue(
            isSvgDocument(
                tempWith(
                    "plain.svg",
                    """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><rect/></svg>""",
                ),
            ),
        )
        val prologSvg =
            "\uFEFF  <?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                "<!-- icon -->\n" +
                "<!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" " +
                "\"http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd\">\n" +
                "<svg viewBox=\"0 0 10 10\"/>"
        assertTrue(isSvgDocument(tempWith("prolog.svg", prologSvg)))
        val subsetSvg = "<!DOCTYPE svg[<!ENTITY a \"b\">]><svg viewBox=\"0 0 4 4\"/>"
        assertTrue(isSvgDocument(tempWith("subset.svg", subsetSvg)))
        assertFalse(isSvgDocument(tempWith("upper.svg", "<SVG viewBox=\"0 0 10 10\"/>")))

        assertFalse(
            isSvgDocument(
                tempWith("page.html", "<!DOCTYPE html><html><body><svg></svg></body></html>"),
            ),
        )
        assertFalse(isSvgDocument(tempWith("frag.html", "<html><svg/></html>")))
        assertFalse(isSvgDocument(tempWith("doc.md", "# Title\n<svg></svg>")))
        assertFalse(
            isSvgDocument(
                tempWith("data.xml", """<?xml version="1.0"?><root><svg/></root>"""),
            ),
        )
        assertFalse(isSvgDocument(tempWith("prefix.txt", "<svgfoo></svgfoo>")))
        assertFalse(isSvgDocument(tempWith("pdf.bin", "%PDF-1.7")))
        assertFalse(isSvgDocument(tempWith("empty.bin", "")))
        val nulFile =
            temporary.newFile("nul.bin").apply { writeBytes(byteArrayOf('<'.code.toByte(), 0)) }
        assertFalse(isSvgDocument(nulFile))
        assertFalse(isSvgDocument(File(temporary.root, "missing.svg")))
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
        val gifDecoder =
            enabledFactory.create(
                fetchResult(AnimatedImageTestFixtures.animatedGif),
                optedInOptions,
                loader,
            )
        assertTrue(gifDecoder is AnimatedImageDecoder)
        val webpDecoder =
            enabledFactory.create(
                fetchResult(AnimatedImageTestFixtures.animatedWebP),
                optedInOptions,
                loader,
            )
        assertTrue(webpDecoder is AnimatedImageDecoder)
        val heifDecoder = enabledFactory.create(fetchResult(animatedHeif), optedInOptions, loader)
        assertTrue(heifDecoder is AnimatedImageDecoder)
        assertNull(
            enabledFactory.create(
                fetchResult(AnimatedImageTestFixtures.staticWebP),
                optedInOptions,
                loader,
            ),
        )
        assertNull(enabledFactory.create(fetchResult(staticHeif), optedInOptions, loader))
        assertNull(
            enabledFactory.create(
                fetchResult(AnimatedImageTestFixtures.staticPng),
                optedInOptions,
                loader,
            ),
        )
        assertNull(enabledFactory.create(fetchResult(svgBytes), optedInOptions, loader))

        // When the OS reports an animated format outside GIF/WebP/HEIF (e.g. Animated AVIF),
        // GatedAnimatedImageDecoderFactory still routes directly to AnimatedImageDecoder.
        val osAnimatedFactory =
            GatedAnimatedImageDecoderFactory(enabled = { true }, isAnimated = { true })
        val avifDecoder =
            osAnimatedFactory.create(fetchResult(animatedAvif), optedInOptions, loader)
        assertNotNull(avifDecoder)
        assertTrue(avifDecoder is AnimatedImageDecoder)
    }
}
