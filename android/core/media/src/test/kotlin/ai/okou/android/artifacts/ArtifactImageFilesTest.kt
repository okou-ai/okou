package ai.okou.android.artifacts

import ai.okou.android.api.*
import ai.okou.android.artifacts.AnimatedImageTestFixtures as Images
import android.graphics.*
import android.util.Base64
import coil3.decode.*
import coil3.gif.*
import coil3.imageLoader
import coil3.request.*
import java.io.*
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.*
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun retainingAnUploadKeepsItsBytesIndependentOfTheOriginal() = withImageFiles { files ->
        val local = tempFile("original.png", Images.staticPng)
        val key = uploadedAttachmentImageKey("editable")
        assertTrue(files.retainLocalFile(key, local))
        assertArrayEquals(Images.staticPng, local.readBytes())
        local.writeText("changed")
        val disk = checkNotNull(mediaTestContext().imageLoader.diskCache)
        checkNotNull(disk.openSnapshot(key)).use {
            assertArrayEquals(Images.staticPng, it.data.toFile().readBytes())
        }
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

    private fun withImageFiles(block: suspend (ArtifactImageFiles) -> Unit) = runBlocking {
        SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
            ArtifactImageFiles(::mediaTestContext, transfers).use { block(it) }
        }
    }

    private fun tempFile(name: String, bytes: ByteArray): File =
        temporary.newFile(name).apply { writeBytes(bytes) }

    private fun tempFile(name: String, text: String): File =
        temporary.newFile(name).apply { writeText(text) }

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

    private fun landscapePng(color: Int): ByteArray =
        ByteArrayOutputStream()
            .apply {
                val source = Bitmap.createBitmap(4, 2, Bitmap.Config.ARGB_8888)
                source.eraseColor(color)
                assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, this))
            }
            .toByteArray()
}
