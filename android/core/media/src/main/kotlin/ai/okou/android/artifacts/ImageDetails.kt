package ai.okou.android.artifacts

import ai.okou.android.core.media.R
import android.content.Context
import android.graphics.BitmapFactory
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.annotation.WorkerThread
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.text.NumberFormat
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.ResolverStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class ImageDetail(@StringRes val label: Int, val value: String)

internal data class ImageDetailSection(@StringRes val title: Int, val rows: List<ImageDetail>)

internal data class ImageDetails(
    val sections: List<ImageDetailSection>,
    val hasImageMetadata: Boolean,
)

internal class ImageFileInfo(file: File) {
    private val bounds =
        BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            BitmapFactory.decodeFile(file.path, this)
        }
    private val header =
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) probeImageHeader(file) else null
    val mime = header?.mimeType ?: bounds.outMimeType
    val exif =
        if (mime != null && (ExifInterface.isSupportedMimeType(mime) || mime == "image/avif")) {
            try {
                ExifInterface(file)
            } catch (_: IOException) {
                null
            }
        } else null

    // Only BitmapFactory bounds are in storage orientation. ImageDecoder already applies EXIF.
    private val swap = exif?.rotationDegrees == 90 || exif?.rotationDegrees == 270
    val width = header?.width ?: if (swap) bounds.outHeight else bounds.outWidth
    val height = header?.height ?: if (swap) bounds.outWidth else bounds.outHeight
    val colorSpace: String?
        get() =
            when {
                exif?.getAttributeInt(ExifInterface.TAG_COLOR_SPACE, -1) ==
                    ExifInterface.COLOR_SPACE_S_RGB -> "sRGB"
                bounds.outColorSpace?.isSrgb == true -> "sRGB"
                else -> bounds.outColorSpace?.name
            }
}

/** Only the active details panel requests this projection. Keep the EXIF object on the worker. */
@WorkerThread
internal fun readImageDetails(
    context: Context,
    file: File?,
    knownSize: Long?,
    svgPreview: Boolean = false,
    previewOnly: Boolean = false,
): ImageDetails {
    val locale = context.resources.configuration.locales[0]
    val original = file?.takeIf { it.isFile && it.canRead() }
    val size = original?.length() ?: knownSize
    val info = original?.let(::ImageFileInfo)
    val svg = if (original == null) svgPreview else info?.mime == null && isSvgDocument(original)
    val raster = info?.takeIf { it.width > 0 && it.height > 0 }
    val basic = buildList {
        if (raster != null) {
            add(
                ImageDetail(
                    R.string.image_details_dimensions,
                    context.getString(R.string.image_details_pixels, raster.width, raster.height),
                ),
            )
            val pixels = raster.width.toLong() * raster.height
            val count =
                if (pixels >= 100_000) {
                    context.getString(R.string.image_details_mp, pixels / 1_000_000.0)
                } else NumberFormat.getIntegerInstance(locale).format(pixels)
            add(ImageDetail(R.string.image_details_count, count))
        }
        if (svg)
            add(
                ImageDetail(
                    R.string.image_details_dimensions,
                    context.getString(R.string.image_details_vector),
                ),
            )
        val format = if (svg) "SVG" else info?.mime?.removePrefix("image/")?.uppercase(Locale.ROOT)
        if (format != null)
            add(
                ImageDetail(
                    R.string.image_details_format,
                    if (format == "WEBP") "WebP" else format,
                ),
            )
        if (size != null && size >= 0) {
            val bytes =
                context.getString(
                    R.string.image_details_bytes,
                    NumberFormat.getIntegerInstance(locale).format(size),
                )
            val display =
                if (size < 1000) bytes
                else "${Formatter.formatShortFileSize(context, size)}\n$bytes"
            add(ImageDetail(R.string.image_details_size, display))
        }
        if (original != null && info?.mime != null) {
            val animated = isAnimatedImage(original)
            val type =
                if (animated) R.string.artifact_image_animated_state
                else R.string.image_details_static
            add(ImageDetail(R.string.image_details_type, context.getString(type)))
            if (animated) {
                imagePlayCount(original, info.mime)?.let { plays ->
                    val value =
                        if (plays == 0) context.getString(R.string.image_details_infinite)
                        else plays.toString()
                    add(ImageDetail(R.string.image_details_plays, value))
                }
            }
        }
        info?.colorSpace?.let { add(ImageDetail(R.string.image_details_color, it)) }
        if (previewOnly) {
            add(
                ImageDetail(
                    R.string.artifact_details_access,
                    context.getString(R.string.artifact_preview_only),
                ),
            )
        }
    }

    val sections = buildList {
        if (basic.isNotEmpty()) add(ImageDetailSection(R.string.image_details_basic, basic))
        info?.exif?.let { addAll(it.sections(context, locale)) }
    }
    return ImageDetails(sections, hasImageMetadata = svg || raster != null)
}

private fun ExifInterface.text(tag: String) = getAttribute(tag)?.trim()?.takeIf { it.isNotEmpty() }

private fun ExifInterface.device(make: String, model: String): String? {
    val brand = text(make) ?: return text(model)
    val name = text(model) ?: return brand
    return if (name.startsWith(brand, ignoreCase = true)) name else "$brand $name"
}

private fun ExifInterface.captureTime(locale: Locale): String? {
    val raw = text(ExifInterface.TAG_DATETIME_ORIGINAL) ?: return null
    val stamp =
        try {
            val format =
                DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT)
                    .withResolverStyle(ResolverStyle.STRICT)
            val time = LocalDateTime.parse(raw, format)
            time.format(
                DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withLocale(locale),
            )
        } catch (_: DateTimeException) {
            return null
        }
    val zone = text(ExifInterface.TAG_OFFSET_TIME_ORIGINAL) ?: return stamp
    return try {
        val offset = ZoneOffset.of(zone)
        if (offset == ZoneOffset.UTC) "$stamp UTC" else "$stamp UTC$offset"
    } catch (_: DateTimeException) {
        stamp
    }
}

// ExifInterface maps a zero denominator to 0/1. Where zero is meaningful, check the
// original pairs of 32-bit integers first. Zero has the same bytes in either byte order.
private fun ExifInterface.hasNonzeroDenominators(tag: String, count: Int): Boolean {
    val bytes = getAttributeBytes(tag) ?: return false
    if (bytes.size != count * 8) return false
    val buffer = ByteBuffer.wrap(bytes)
    return (0 until count).all { buffer.getInt(it * 8 + 4) != 0 }
}

private fun ExifInterface.validDms(tag: String): Boolean {
    if (!hasNonzeroDenominators(tag, 3)) return false
    val parts = getAttribute(tag)?.split(',') ?: return false
    if (parts.size != 3) return false
    for ((index, part) in parts.withIndex()) {
        val numerator = part.substringBefore('/').toLongOrNull() ?: return false
        val denominator = part.substringAfter('/', "").toLongOrNull() ?: return false
        if (numerator < 0 || denominator <= 0) return false
        if (index == 1 && numerator >= 60 * denominator) return false
        // AndroidX setLatLong can round the last fraction of a minute to exactly 60 seconds.
        if (index == 2 && numerator > 60 * denominator) return false
    }
    return true
}

// ExifInterface 1.4.2 logs raw coordinates on parse failure and accepts overflowing minutes.
private fun ExifInterface.coordinates(): DoubleArray? {
    val ns = getAttribute(ExifInterface.TAG_GPS_LATITUDE_REF)
    val ew = getAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF)
    if ((ns != "N" && ns != "S") || (ew != "E" && ew != "W")) return null
    if (!validDms(ExifInterface.TAG_GPS_LATITUDE) || !validDms(ExifInterface.TAG_GPS_LONGITUDE))
        return null
    return latLong
}

private fun ExifInterface.sections(context: Context, locale: Locale): List<ImageDetailSection> {
    val decimal =
        NumberFormat.getNumberInstance(locale).apply {
            maximumFractionDigits = 2
            isGroupingUsed = false
        }
    fun measurement(tag: String) =
        getAttributeDouble(tag, Double.NaN).takeIf { it.isFinite() && it > 0 }
    fun MutableList<ImageDetail>.field(@StringRes label: Int, value: String?) {
        if (value != null) add(ImageDetail(label, value))
    }
    val capture =
        buildList<ImageDetail> {
            field(R.string.image_details_time, captureTime(locale))
            field(
                R.string.image_details_camera,
                device(ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL),
            )
            field(
                R.string.image_details_lens,
                device(ExifInterface.TAG_LENS_MAKE, ExifInterface.TAG_LENS_MODEL),
            )
            measurement(ExifInterface.TAG_F_NUMBER)?.let {
                field(R.string.image_details_aperture, "ƒ/" + decimal.format(it))
            }
            measurement(ExifInterface.TAG_EXPOSURE_TIME)?.let {
                val reciprocal = (1.0 / it).roundToInt()
                val seconds =
                    if (reciprocal > 1 && abs(it * reciprocal - 1) < 0.00001) "1/$reciprocal"
                    else
                        NumberFormat.getNumberInstance(locale)
                            .apply { maximumFractionDigits = 6 }
                            .format(it)
                field(R.string.image_details_shutter, "$seconds s")
            }
            val iso =
                getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0).takeIf {
                    it in 1..65534
                } ?: getAttributeInt(ExifInterface.TAG_ISO_SPEED, 0).takeIf { it > 0 }
            field(R.string.image_details_iso, iso?.toString())
            measurement(ExifInterface.TAG_FOCAL_LENGTH)?.let {
                field(R.string.image_details_focal, decimal.format(it) + " mm")
            }
            measurement(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM)?.let {
                field(R.string.image_details_equivalent, decimal.format(it) + " mm")
            }
            val compensation = getAttributeDouble(ExifInterface.TAG_EXPOSURE_BIAS_VALUE, Double.NaN)
            if (
                compensation.isFinite() &&
                    hasNonzeroDenominators(ExifInterface.TAG_EXPOSURE_BIAS_VALUE, 1)
            ) {
                val sign = if (compensation > 0) "+" else ""
                field(R.string.image_details_ev, sign + decimal.format(compensation) + " EV")
            }
            when (getAttributeInt(ExifInterface.TAG_WHITE_BALANCE, -1)) {
                0 ->
                    field(
                        R.string.image_details_balance,
                        context.getString(R.string.image_details_auto),
                    )
                1 ->
                    field(
                        R.string.image_details_balance,
                        context.getString(R.string.image_details_manual),
                    )
            }
            val flash = getAttributeInt(ExifInterface.TAG_FLASH, -1)
            if (flash in 0..127 && flash and 0x20 == 0) {
                val label =
                    if (flash and 1 != 0) R.string.image_details_fired
                    else R.string.image_details_not_fired
                field(R.string.image_details_flash, context.getString(label))
            }
        }
    val location =
        buildList<ImageDetail> {
            coordinates()?.let { (latitude, longitude) ->
                if (abs(latitude) <= 90 && abs(longitude) <= 180) {
                    field(
                        R.string.image_details_latitude,
                        String.format(
                            locale,
                            "%.4f° %s",
                            abs(latitude),
                            if (latitude < 0) "S" else "N",
                        ),
                    )
                    field(
                        R.string.image_details_longitude,
                        String.format(
                            locale,
                            "%.4f° %s",
                            abs(longitude),
                            if (longitude < 0) "W" else "E",
                        ),
                    )
                }
            }
            val altitude = getAltitude(Double.NaN)
            if (
                altitude.isFinite() &&
                    hasNonzeroDenominators(ExifInterface.TAG_GPS_ALTITUDE, 1) &&
                    getAttributeInt(ExifInterface.TAG_GPS_ALTITUDE_REF, -1) in 0..1
            )
                field(R.string.image_details_altitude, decimal.format(altitude) + " m")
        }
    val other =
        buildList<ImageDetail> {
            field(R.string.image_details_software, text(ExifInterface.TAG_SOFTWARE))
            field(R.string.image_details_artist, text(ExifInterface.TAG_ARTIST))
            field(R.string.image_details_copyright, text(ExifInterface.TAG_COPYRIGHT))
        }
    return listOf(
            ImageDetailSection(R.string.image_details_capture, capture),
            ImageDetailSection(R.string.image_details_location, location),
            ImageDetailSection(R.string.image_details_other, other),
        )
        .filter { it.rows.isNotEmpty() }
}
