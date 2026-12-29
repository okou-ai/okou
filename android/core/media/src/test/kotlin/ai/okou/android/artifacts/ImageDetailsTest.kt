package ai.okou.android.artifacts

import ai.okou.android.core.media.R
import android.graphics.Bitmap
import androidx.exifinterface.media.ExifInterface
import java.io.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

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

    private fun details(file: File?, knownSize: Long? = null) =
        readImageDetails(mediaTestContext(), file, knownSize).sections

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
    fun missingOriginalNeverBorrowsThumbnailFactsAndVectorHasNoPixelCount() {
        assertTrue(details(null).isEmpty())
        val sizeOnly = details(null, 12345).single().rows.single()
        assertEquals(R.string.image_details_size, sizeOnly.label)
        assertTrue(sizeOnly.value.endsWith("12,345 B"))
        val file = temporary.newFile("icon.png")
        // Android can round files over 900 bytes to kB. Keep the exact size even
        // when the catalog contains a different value.
        file.writeText(
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 160 90"/>""".padEnd(997),
        )
        val vector = details(file, 12345).single().rows.associate { it.label to it.value }
        assertEquals("997 B", vector[R.string.image_details_size])
        assertEquals("SVG", vector[R.string.image_details_format])
        assertEquals("No fixed resolution", vector[R.string.image_details_dimensions])
        assertNull(vector[R.string.image_details_count])
    }
}
