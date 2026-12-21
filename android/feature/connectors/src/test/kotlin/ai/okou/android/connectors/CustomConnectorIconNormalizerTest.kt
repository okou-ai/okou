package ai.okou.android.connectors

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.exifinterface.media.ExifInterface
import coil3.BitmapImage
import coil3.ImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class CustomConnectorIconNormalizerTest {
    private fun encodeBitmap(
        width: Int,
        height: Int,
        format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG,
        fillColor: Int = Color.rgb(32, 128, 224),
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            Canvas(bitmap).drawColor(fillColor)
            val output = ByteArrayOutputStream()
            assertTrue(bitmap.compress(format, 95, output))
            output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun normalizesNonSquarePngAndJpegToCentered256PngDataUrl() {
        val pngBytes = encodeBitmap(width = 128, height = 64, format = Bitmap.CompressFormat.PNG)
        val pngResult = normalizeCustomConnectorIconBytes(pngBytes, "image/png")
        assertTrue(pngResult is CustomConnectorIconResult.Success)
        val pngDataUrl = (pngResult as CustomConnectorIconResult.Success).dataUrl
        assertTrue(pngDataUrl.startsWith("data:image/png;base64,"))
        val decodedPng =
            Base64.getDecoder().decode(pngDataUrl.removePrefix("data:image/png;base64,"))
        assertTrue(isCanonicalCustomConnectorIconPng(decodedPng))
        assertNotNull(decodeCustomConnectorIconPng(pngDataUrl))

        val jpegBytes = encodeBitmap(width = 640, height = 320, format = Bitmap.CompressFormat.JPEG)
        val jpegResult = normalizeCustomConnectorIconBytes(jpegBytes, "image/jpeg")
        assertTrue(jpegResult is CustomConnectorIconResult.Success)
        val jpegDataUrl = (jpegResult as CustomConnectorIconResult.Success).dataUrl
        val decodedJpeg =
            Base64.getDecoder().decode(jpegDataUrl.removePrefix("data:image/png;base64,"))
        assertTrue(isCanonicalCustomConnectorIconPng(decodedJpeg))
    }

    @Test
    fun respectsExifRotationOrientationForJpeg() {
        val rawJpeg = encodeBitmap(width = 128, height = 64, format = Bitmap.CompressFormat.JPEG)
        val tempFile = File.createTempFile("custom-icon-exif", ".jpg")
        try {
            tempFile.writeBytes(rawJpeg)
            val exif = ExifInterface(tempFile)
            exif.setAttribute(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_ROTATE_90.toString(),
            )
            exif.saveAttributes()
            val rotatedBytes = tempFile.readBytes()
            val result = normalizeCustomConnectorIconBytes(rotatedBytes, "image/jpeg")
            assertTrue(result is CustomConnectorIconResult.Success)

            // Verify matrix maps a horizontal source into a vertical centered strip when rotated
            // 90°.
            val matrix =
                buildCenteredIconMatrix(
                    sourceWidth = 128,
                    sourceHeight = 64,
                    orientation = ExifInterface.ORIENTATION_ROTATE_90,
                    swapped = true,
                )
            val corners = floatArrayOf(0f, 0f, 128f, 64f)
            matrix.mapPoints(corners)
            val mappedWidth = kotlin.math.abs(corners[2] - corners[0])
            val mappedHeight = kotlin.math.abs(corners[3] - corners[1])
            assertEquals(128f, mappedWidth, 0.5f)
            assertEquals(256f, mappedHeight, 0.5f)
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun rejectsUnsupportedMimeTypesAndInvalidSignatures() {
        val svg = "<svg xmlns='http://www.w3.org/2000/svg'/>".toByteArray()
        assertEquals(
            CustomConnectorIconResult.Failure(CustomConnectorIconError.Type),
            normalizeCustomConnectorIconBytes(svg, "image/svg+xml"),
        )
        assertEquals(
            CustomConnectorIconResult.Failure(CustomConnectorIconError.Type),
            normalizeCustomConnectorIconBytes("GIF89a......".toByteArray(), "image/gif"),
        )
        assertEquals(
            CustomConnectorIconResult.Failure(CustomConnectorIconError.Type),
            normalizeCustomConnectorIconBytes("plain text bytes".toByteArray(), null),
        )
        assertEquals(
            CustomConnectorIconResult.Failure(CustomConnectorIconError.Unreadable),
            normalizeCustomConnectorIconBytes("not actually png".toByteArray(), "image/png"),
        )
        assertFalse(hasSupportedImageSignature(byteArrayOf(0x00, 0x01, 0x02)))
        assertTrue(
            hasSupportedImageSignature(
                byteArrayOf(
                    'R'.code.toByte(),
                    'I'.code.toByte(),
                    'F'.code.toByte(),
                    'F'.code.toByte(),
                    0,
                    0,
                    0,
                    0,
                    'W'.code.toByte(),
                    'E'.code.toByte(),
                    'B'.code.toByte(),
                    'P'.code.toByte(),
                ),
            ),
        )
    }

    @Test
    fun rejectsOversizedOutOfRangeDimensionsAndTruncatedInputs() {
        val tooLarge = ByteArray(CUSTOM_CONNECTOR_ICON_INPUT_MAX_BYTES + 1)
        assertEquals(
            CustomConnectorIconResult.Failure(CustomConnectorIconError.Size),
            normalizeCustomConnectorIconBytes(tooLarge, "image/png"),
        )

        val tooSmall = encodeBitmap(width = 16, height = 16)
        assertEquals(
            CustomConnectorIconResult.Failure(CustomConnectorIconError.Dimensions),
            normalizeCustomConnectorIconBytes(tooSmall, "image/png"),
        )

        val tooWide = encodeBitmap(width = 4097, height = 64)
        assertEquals(
            CustomConnectorIconResult.Failure(CustomConnectorIconError.Dimensions),
            normalizeCustomConnectorIconBytes(tooWide, "image/png"),
        )

        val truncatedPng =
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2)
        assertEquals(
            CustomConnectorIconResult.Failure(CustomConnectorIconError.Unreadable),
            normalizeCustomConnectorIconBytes(truncatedPng, "image/png"),
        )
        assertEquals(
            CustomConnectorIconResult.Failure(CustomConnectorIconError.Unreadable),
            normalizeCustomConnectorIconBytes(ByteArray(0), "image/png"),
        )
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

    @Test
    fun solidAlphaMaskPreservesPaintAndCoverage() = runBlocking {
        val svg =
            """
            <svg xmlns="http://www.w3.org/2000/svg" width="32" height="32" viewBox="0 0 32 32">
                <mask id="coverage" maskUnits="userSpaceOnUse" x="0" y="0" width="32" height="32"
                    style="mask-type:alpha">
                    <path fill="#b43333" d="M0 0h16v32H0z"/>
                </mask>
                <g mask="url(#coverage)">
                    <path fill="#0ebc5f" d="M0 0h32v32H0z"/>
                </g>
            </svg>
            """
                .trimIndent()
                .encodeToByteArray()
        val context = RuntimeEnvironment.getApplication()
        val loader = ImageLoader.Builder(context).diskCache(null).build()
        try {
            val result =
                loader.execute(
                    ImageRequest.Builder(context)
                        .data(svg)
                        .size(32)
                        .decoderFactory(connectorSvgDecoder)
                        .build(),
                ) as SuccessResult
            val bitmap = (result.image as BitmapImage).bitmap
            assertEquals(Color.rgb(14, 188, 95), bitmap.getPixel(8, 16))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(24, 16))
        } finally {
            loader.shutdown()
        }
    }
}
