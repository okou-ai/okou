package ai.okou.android.connectors

import ai.okou.android.share.rejectedPickerUris
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import java.io.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class CustomConnectorIconNormalizerTest {
    private fun encodeBitmap(
        width: Int,
        height: Int,
        format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            Canvas(bitmap).drawColor(Color.rgb(32, 128, 224))
            val output = ByteArrayOutputStream()
            assertTrue(bitmap.compress(format, 95, output))
            output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun assertRejected(
        error: CustomConnectorIconError,
        bytes: ByteArray,
        mime: String? = "image/png",
    ) =
        assertEquals(
            CustomConnectorIconResult.Failure(error),
            normalizeCustomConnectorIconBytes(bytes, mime),
        )

    private suspend fun normalizePickedIcon(input: InputStream): CustomConnectorIconResult {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://com.external.photos/icon.png")
        val stream =
            object : FilterInputStream(input) {
                var closed = false

                override fun available() = 0

                override fun read(b: ByteArray, off: Int, len: Int) =
                    super.read(b, off, minOf(len, 1_431))

                override fun close() {
                    super.close()
                    closed = true
                }
            }
        shadowOf(context.contentResolver).registerInputStream(uri, stream)
        val result = normalizeCustomConnectorIcon(context, uri)
        assertTrue(stream.closed)
        return result
    }

    @Test
    fun rejectsPrivatePickerImagesBeforeProbingAndAcceptsAnExternalPng() = runTest {
        val context = RuntimeEnvironment.getApplication()
        for (uri in rejectedPickerUris(context)) {
            assertEquals(
                CustomConnectorIconResult.Failure(CustomConnectorIconError.Unreadable),
                normalizeCustomConnectorIcon(context, uri),
            )
        }
        val png = encodeBitmap(64, 64)
        assertTrue(normalizePickedIcon(png.inputStream()) is CustomConnectorIconResult.Success)
    }

    @Test
    fun acceptsShortReadsAtTheLimitAndStopsAfterTheFirstExcessByte() = runTest {
        val limit = CUSTOM_CONNECTOR_ICON_INPUT_MAX_BYTES
        val png = encodeBitmap(1024, 1024)
        val exact = png.copyOf(limit).inputStream()
        assertTrue(normalizePickedIcon(exact) is CustomConnectorIconResult.Success)
        assertEquals(0, exact.available())

        val oversized = png.copyOf(limit + 2).inputStream()
        assertEquals(
            CustomConnectorIconResult.Failure(CustomConnectorIconError.Size),
            normalizePickedIcon(oversized),
        )
        assertEquals(1, oversized.available())
    }

    @Test
    fun reportsPickerReadFailureAsUnreadable() = runTest {
        val broken =
            object : InputStream() {
                override fun read(): Int = throw IOException("Provider read failed")
            }
        assertEquals(
            CustomConnectorIconResult.Failure(CustomConnectorIconError.Unreadable),
            normalizePickedIcon(broken),
        )
    }

    @Test
    fun rejectsUnsupportedMimeTypesAndInvalidSignatures() {
        val svg = "<svg xmlns='http://www.w3.org/2000/svg'/>".toByteArray()
        assertRejected(CustomConnectorIconError.Type, svg, "image/svg+xml")
        assertRejected(CustomConnectorIconError.Type, "GIF89a......".toByteArray(), "image/gif")
        assertRejected(CustomConnectorIconError.Type, "plain text bytes".toByteArray(), null)
        assertRejected(CustomConnectorIconError.Unreadable, "not actually png".toByteArray())
        assertFalse(hasSupportedImageSignature(byteArrayOf(0x00, 0x01, 0x02)))
        val webp = "RIFF".toByteArray() + ByteArray(4) + "WEBP".toByteArray()
        assertTrue(hasSupportedImageSignature(webp))
    }

    @Test
    fun rejectsOversizedOutOfRangeDimensionsAndTruncatedInputs() {
        val tooLarge = ByteArray(CUSTOM_CONNECTOR_ICON_INPUT_MAX_BYTES + 1)
        assertRejected(CustomConnectorIconError.Size, tooLarge)

        assertRejected(CustomConnectorIconError.Dimensions, encodeBitmap(width = 16, height = 16))

        assertRejected(CustomConnectorIconError.Dimensions, encodeBitmap(width = 4097, height = 64))

        val truncatedPng =
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2)
        assertRejected(CustomConnectorIconError.Unreadable, truncatedPng)
        assertRejected(CustomConnectorIconError.Unreadable, ByteArray(0))
    }

    @Test
    fun computesPowerOfTwoSampleSizesAndRejectsNonCanonicalPngs() {
        assertEquals(1, computeIconSampleSize(256, 256))
        assertEquals(2, computeIconSampleSize(512, 256))
        assertEquals(8, computeIconSampleSize(2048, 1024))
        assertEquals(16, computeIconSampleSize(4096, 4096))

        val smallPng = encodeBitmap(width = 64, height = 64)
        assertFalse(isCanonicalCustomConnectorIconPng(smallPng))
        val validPng = encodeBitmap(width = 256, height = 256)
        assertTrue(isCanonicalCustomConnectorIconPng(validPng))
        val corruptedEnd =
            validPng.copyOf().apply { this[size - 1] = (this[size - 1].toInt() xor 1).toByte() }
        assertFalse(isCanonicalCustomConnectorIconPng(corruptedEnd))
    }
}
