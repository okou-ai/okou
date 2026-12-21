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
    fun isSvgDocumentMatchesRootSvgAndRejectsHtmlXmlMarkdownAndBinary() {
        val prologSvg =
            "\uFEFF  <?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                "<!-- icon -->\n" +
                "<!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" " +
                "\"http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd\">\n" +
                "<svg viewBox=\"0 0 10 10\"/>"
        listOf(
                "plain.svg" to
                    """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><rect/></svg>""",
                "prolog.svg" to prologSvg,
                "subset.svg" to "<!DOCTYPE svg[<!ENTITY a \"b\">]><svg viewBox=\"0 0 4 4\"/>",
            )
            .forEach { (name, content) -> assertTrue(name, isSvgDocument(tempFile(name, content))) }

        listOf(
                "upper.svg" to "<SVG viewBox=\"0 0 10 10\"/>",
                "page.html" to "<!DOCTYPE html><html><body><svg></svg></body></html>",
                "frag.html" to "<html><svg/></html>",
                "doc.md" to "# Title\n<svg></svg>",
                "data.xml" to """<?xml version="1.0"?><root><svg/></root>""",
                "prefix.txt" to "<svgfoo></svgfoo>",
                "pdf.bin" to "%PDF-1.7",
                "empty.bin" to "",
            )
            .forEach { (name, content) ->
                assertFalse(name, isSvgDocument(tempFile(name, content)))
            }
        assertFalse(isSvgDocument(tempFile("nul.bin", byteArrayOf('<'.code.toByte(), 0))))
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
}
