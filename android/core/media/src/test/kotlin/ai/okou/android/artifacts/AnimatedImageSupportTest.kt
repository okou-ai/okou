package ai.okou.android.artifacts

import android.util.Base64
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.Options
import java.io.ByteArrayInputStream
import java.io.File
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
        assertEquals(AnimatedImageFormat.Gif, detectAnimatedImage(animatedGifFile))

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
        assertEquals(
            AnimatedImageFormat.Gif,
            detectAnimatedImage(ByteArrayInputStream(gif87aTwoFrames)),
        )
    }

    @Test
    fun rejectsSingleFrameGifStaticWebPNonAnimatedFormatsAndBrokenFiles() {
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
        val truncatedGif = AnimatedImageTestFixtures.animatedGif.copyOf(16)
        val missingFile = File(temporary.root, "missing.gif")

        assertNull(detectAnimatedImage(staticGifFile))
        assertNull(detectAnimatedImage(staticWebPFile))
        assertNull(detectAnimatedImage(pngFile))
        assertNull(detectAnimatedImage(ByteArrayInputStream(vp8xStaticWebP)))
        assertNull(detectAnimatedImage(ByteArrayInputStream(truncatedGif)))
        assertNull(detectAnimatedImage(missingFile))
    }

    @Test
    fun detectsAnimatedWebPHeaderFlag() {
        val file =
            temporary.newFile("animated.webp").apply {
                writeBytes(AnimatedImageTestFixtures.animatedWebP)
            }
        assertEquals(AnimatedImageFormat.WebP, detectAnimatedImage(file))
    }

    @Test
    fun resolvesBadgeKindForGifTranscodedWebPAndNativeAnimatedWebP() {
        assertNull(
            resolveAnimatedImageBadgeKind(null, contentType = "image/gif", filename = "a.gif"),
        )
        assertEquals(
            AnimatedImageBadgeKind.Gif,
            resolveAnimatedImageBadgeKind(AnimatedImageFormat.Gif),
        )
        assertEquals(
            AnimatedImageBadgeKind.Gif,
            resolveAnimatedImageBadgeKind(
                AnimatedImageFormat.WebP,
                contentType = "image/gif; charset=binary",
                filename = "anim.webp",
            ),
        )
        assertEquals(
            AnimatedImageBadgeKind.Gif,
            resolveAnimatedImageBadgeKind(AnimatedImageFormat.WebP, isGifSource = true),
        )
        assertEquals(
            AnimatedImageBadgeKind.Gif,
            resolveAnimatedImageBadgeKind(
                AnimatedImageFormat.WebP,
                contentType = "application/octet-stream",
                filename = "loop.GIF?v=1",
            ),
        )
        assertEquals(
            AnimatedImageBadgeKind.Animated,
            resolveAnimatedImageBadgeKind(
                AnimatedImageFormat.WebP,
                contentType = "image/webp",
                filename = "sticker.gif",
            ),
        )
        assertEquals(
            AnimatedImageBadgeKind.Animated,
            resolveAnimatedImageBadgeKind(AnimatedImageFormat.WebP, filename = "sticker.webp"),
        )
    }

    @Test
    fun mediaTypeHelperIdentifiesGifExplicitlyAndViaFallbackFilename() {
        assertTrue(isGifMediaType("image/gif", null))
        assertTrue(isGifMediaType("IMAGE/GIF; foo=bar", "photo.png"))
        assertTrue(isGifMediaType(null, "clip.gif"))
        assertTrue(isGifMediaType("application/octet-stream", "clip.gif#frame"))
        assertTrue(isGifMediaType("image/*", "clip.GIF?token=1"))
        assertFalse(isGifMediaType("image/webp", "clip.gif"))
        assertFalse(isGifMediaType("image/png", "photo.png"))
        assertFalse(isGifMediaType(null, "sticker.webp"))
    }

    @Test
    fun gatedDecoderFactoryRequiresBothHostToggleAndRequestOptIn() {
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
        assertNotNull(
            enabledFactory.create(
                fetchResult(AnimatedImageTestFixtures.animatedGif),
                optedInOptions,
                loader,
            ),
        )
        assertNotNull(
            enabledFactory.create(
                fetchResult(AnimatedImageTestFixtures.animatedWebP),
                optedInOptions,
                loader,
            ),
        )
        assertNull(
            enabledFactory.create(
                fetchResult(AnimatedImageTestFixtures.staticWebP),
                optedInOptions,
                loader,
            ),
        )
        assertNull(
            enabledFactory.create(
                fetchResult(AnimatedImageTestFixtures.staticPng),
                optedInOptions,
                loader,
            ),
        )
    }
}
