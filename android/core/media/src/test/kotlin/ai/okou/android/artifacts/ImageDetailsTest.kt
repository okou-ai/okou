package ai.okou.android.artifacts

import ai.okou.android.core.media.R
import android.graphics.Bitmap
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = MediaTestApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageDetailsTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun photo(metadata: ExifInterface.() -> Unit): File {
        val file = temporary.newFile("original")
        val bitmap = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888)
        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        ExifInterface(file).apply(metadata).saveAttributes()
        return file
    }

    private fun details(file: File?) = readImageDetails(mediaTestContext(), file, knownSize = null)

    @Test
    fun rotatedPhotoUsesViewingDimensionsAndOnlySelectedEmbeddedFields() {
        val file = photo {
            setAttribute(ExifInterface.TAG_ORIENTATION, "6")
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2025:11:06 12:30:15")
            setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+08:00")
            setAttribute(ExifInterface.TAG_MAKE, "Example")
            setAttribute(ExifInterface.TAG_MODEL, "Example 10")
            setAttribute(ExifInterface.TAG_LENS_MODEL, "Prime")
            setAttribute(ExifInterface.TAG_F_NUMBER, "2.8")
            setAttribute(ExifInterface.TAG_EXPOSURE_TIME, "1/125")
            setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, "200")
            setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "50/1")
            setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, "75")
            setAttribute(ExifInterface.TAG_EXPOSURE_BIAS_VALUE, "0/1")
            setAttribute(ExifInterface.TAG_WHITE_BALANCE, "0")
            setAttribute(ExifInterface.TAG_FLASH, "0")
            setLatLong(31.25, -121.5)
            setAltitude(-2.5)
            setAttribute(ExifInterface.TAG_SOFTWARE, "Studio")
            setAttribute(ExifInterface.TAG_ARTIST, "Artist name")
            setAttribute(ExifInterface.TAG_COPYRIGHT, "Copyright holder")
            setAttribute(ExifInterface.TAG_BODY_SERIAL_NUMBER, "private-id")
        }
        val groups = details(file)
        assertEquals(
            listOf(
                R.string.image_details_basic,
                R.string.image_details_capture,
                R.string.image_details_location,
                R.string.image_details_other,
            ),
            groups.map { it.title },
        )
        val fields = groups.flatMap { it.rows }.associate { it.label to it.value }
        assertEquals("20 × 40 px", fields[R.string.image_details_dimensions])
        assertEquals("800", fields[R.string.image_details_count])
        assertEquals("JPEG", fields[R.string.image_details_format])
        assertTrue(fields.getValue(R.string.image_details_time).endsWith("UTC+08:00"))
        assertEquals("Example 10", fields[R.string.image_details_camera])
        assertEquals("Prime", fields[R.string.image_details_lens])
        assertEquals("ƒ/2.8", fields[R.string.image_details_aperture])
        assertEquals("1/125 s", fields[R.string.image_details_shutter])
        assertEquals("200", fields[R.string.image_details_iso])
        assertEquals("50 mm", fields[R.string.image_details_focal])
        assertEquals("75 mm", fields[R.string.image_details_equivalent])
        assertEquals("0 EV", fields[R.string.image_details_ev])
        assertEquals("Auto", fields[R.string.image_details_balance])
        assertEquals("Did not fire", fields[R.string.image_details_flash])
        assertEquals("31.2500° N", fields[R.string.image_details_latitude])
        assertEquals("121.5000° W", fields[R.string.image_details_longitude])
        assertEquals("-2.5 m", fields[R.string.image_details_altitude])
        assertEquals(
            listOf("Studio", "Artist name", "Copyright holder"),
            groups.last().rows.map { it.value },
        )
        assertFalse(fields.values.any { "private-id" in it })
    }

    @Test
    fun partialPhotoHidesInvalidFieldsWithoutUsingTheEditTimeOrAssumingFlash() {
        val file = photo {
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2025:02:30 01:00:00")
            setAttribute(ExifInterface.TAG_DATETIME, "2025:03:02 01:00:00")
            setAttribute(ExifInterface.TAG_FLASH, "32")
            setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "0/1")
            setAttribute(ExifInterface.TAG_MODEL, "Camera 1")
            setLatLong(30.0, 90.0)
            setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "W")
            setAltitude(100.0)
            setAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF, "3")
        }
        val groups = details(file)
        assertEquals(2, groups.size)
        assertEquals(
            listOf(ImageDetail(R.string.image_details_camera, "Camera 1")),
            groups.last().rows,
        )
    }

    @Test
    fun invalidGpsComponentsDoNotBecomePlausibleLocationsOrHideOtherMetadata() {
        val file = photo {
            setLatLong(12.1, -121.5)
            setAltitude(0.0)
            setAttribute(ExifInterface.TAG_MODEL, "Camera 1")
        }
        fun location() = details(file).single { it.title == R.string.image_details_location }.rows
        assertEquals(listOf("12.1000° N", "121.5000° W", "0 m"), location().map { it.value })
        for (latitude in listOf("31/1,99/1,0/1", "31/1,0/1,121/2")) {
            ExifInterface(file).apply {
                setAttribute(ExifInterface.TAG_GPS_LATITUDE, latitude)
                saveAttributes()
            }
            assertEquals(listOf(ImageDetail(R.string.image_details_altitude, "0 m")), location())
        }
    }

    @Test
    fun zeroDenominatorsAreNotReportedAsZeroMeasurements() {
        val file = photo {
            setLatLong(31.25, -121.5)
            setAltitude(0.0)
            setAttribute(ExifInterface.TAG_EXPOSURE_BIAS_VALUE, "0/1")
            setAttribute(ExifInterface.TAG_MODEL, "Camera 1")
        }
        // Corrupt the stored denominators directly. The AndroidX writer normalizes them to 1.
        val exif = ExifInterface(file)
        RandomAccessFile(file, "rw").use { output ->
            fun clearDenominator(tag: String, component: Int = 0) {
                val offset = checkNotNull(exif.getAttributeRange(tag))[0]
                output.seek(offset + component * 8 + 4)
                output.writeInt(0)
            }
            clearDenominator(ExifInterface.TAG_GPS_LONGITUDE, 1)
            clearDenominator(ExifInterface.TAG_GPS_ALTITUDE)
            clearDenominator(ExifInterface.TAG_EXPOSURE_BIAS_VALUE)
        }
        val groups = details(file)
        assertEquals(2, groups.size)
        assertEquals(
            listOf(ImageDetail(R.string.image_details_camera, "Camera 1")),
            groups.last().rows,
        )
    }

    @Test
    fun typeAndPlayCountComeFromTheContainerEvenWithNoFileExtension() {
        fun fields(bytes: ByteArray): Map<Int, String> =
            details(temporary.newFile().apply { writeBytes(bytes) }).single().rows.associate {
                it.label to it.value
            }
        val still = fields(AnimatedImageTestFixtures.staticGif)
        assertEquals("Still image", still[R.string.image_details_type])
        assertNull(still[R.string.image_details_plays])
        val gif = AnimatedImageTestFixtures.animatedGif
        assertEquals("Animated image", fields(gif)[R.string.image_details_type])
        assertNull(fields(gif)[R.string.image_details_plays])
        // Two additional repetitions after the first play. Insert after the global palette.
        val extension =
            byteArrayOf(0x21, 0xff.toByte(), 11) +
                "NETSCAPE2.0".toByteArray() +
                byteArrayOf(3, 1, 2, 0, 0)
        val looped = gif.copyOfRange(0, 19) + extension + gif.copyOfRange(19, gif.size)
        assertEquals("3", fields(looped)[R.string.image_details_plays])
        val webp = AnimatedImageTestFixtures.animatedWebP
        assertEquals("Infinite", fields(webp)[R.string.image_details_plays])
        val finite = webp.copyOf().apply { this[42] = 2 }
        assertEquals("2", fields(finite)[R.string.image_details_plays])
        val truncated = temporary.newFile().apply { writeBytes(finite.copyOf(43)) }
        assertNull(imagePlayCount(truncated, "image/webp"))
    }

    @Test
    fun missingOriginalNeverBorrowsThumbnailFactsAndVectorHasNoPixelCount() {
        assertTrue(details(null).isEmpty())
        val sizeOnly = readImageDetails(mediaTestContext(), null, 12345).single().rows.single()
        assertEquals(R.string.image_details_size, sizeOnly.label)
        assertTrue(sizeOnly.value.endsWith("12,345 B"))
        val file = temporary.newFile("icon.png")
        // Android can round files over 900 bytes to kB. Keep the exact size even
        // when the catalog contains a different value.
        file.writeText(
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 160 90"/>""".padEnd(997),
        )
        val vector =
            readImageDetails(mediaTestContext(), file, 12345).single().rows.associate {
                it.label to it.value
            }
        assertEquals("997 B", vector[R.string.image_details_size])
        assertEquals("SVG", vector[R.string.image_details_format])
        assertEquals("No fixed resolution", vector[R.string.image_details_dimensions])
        assertNull(vector[R.string.image_details_count])
    }
}
