package ai.okou.android.connectors

import ai.okou.android.api.FALLBACK_BINARY_MIME_TYPE
import ai.okou.android.share.isAllowedSharedUri
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import androidx.core.graphics.createBitmap
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val CUSTOM_CONNECTOR_ICON_SIZE = 256
internal const val CUSTOM_CONNECTOR_ICON_INPUT_MAX_BYTES = 2 * 1024 * 1024
internal const val CUSTOM_CONNECTOR_ICON_MIN_DIMENSION = 32
internal const val CUSTOM_CONNECTOR_ICON_MAX_DIMENSION = 4096
private const val PNG_DATA_URL_PREFIX = "data:image/png;base64,"
private const val MIN_CANONICAL_PNG_BYTES = 45

private val supportedIconMimeTypes = setOf("image/png", "image/jpeg", "image/jpg", "image/webp")
private val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
private val ihdrType = byteArrayOf(0x49, 0x48, 0x44, 0x52)
private val iendChunk =
    byteArrayOf(
        0x00,
        0x00,
        0x00,
        0x00,
        0x49,
        0x45,
        0x4E,
        0x44,
        0xAE.toByte(),
        0x42,
        0x60,
        0x82.toByte(),
    )

enum class CustomConnectorIconError {
    Type,
    Size,
    Dimensions,
    Unreadable,
}

sealed interface CustomConnectorIconResult {
    data class Success(val dataUrl: String) : CustomConnectorIconResult

    data class Failure(val error: CustomConnectorIconError) : CustomConnectorIconResult
}

internal suspend fun normalizeCustomConnectorIcon(
    context: Context,
    uri: Uri,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
): CustomConnectorIconResult =
    withContext(dispatcher) {
        currentCoroutineContext().ensureActive()
        if (!isAllowedSharedUri(context, uri)) {
            return@withContext CustomConnectorIconResult.Failure(
                CustomConnectorIconError.Unreadable,
            )
        }
        val resolver = context.contentResolver
        val mimeType =
            try {
                resolver.getType(uri)?.lowercase(Locale.ROOT)?.substringBefore(';')?.trim()
            } catch (_: SecurityException) {
                return@withContext CustomConnectorIconResult.Failure(
                    CustomConnectorIconError.Unreadable,
                )
            }
        if (
            mimeType != null &&
                mimeType != FALLBACK_BINARY_MIME_TYPE &&
                mimeType != "image/*" &&
                mimeType !in supportedIconMimeTypes
        ) {
            return@withContext CustomConnectorIconResult.Failure(CustomConnectorIconError.Type)
        }
        val bytes =
            try {
                resolver.openInputStream(uri)?.use(::readBoundedIconBytes)
            } catch (_: IOException) {
                return@withContext CustomConnectorIconResult.Failure(
                    CustomConnectorIconError.Unreadable,
                )
            } catch (_: SecurityException) {
                return@withContext CustomConnectorIconResult.Failure(
                    CustomConnectorIconError.Unreadable,
                )
            }
                ?: return@withContext CustomConnectorIconResult.Failure(
                    CustomConnectorIconError.Unreadable,
                )
        currentCoroutineContext().ensureActive()
        when (bytes) {
            is BoundedIconRead.TooLarge ->
                CustomConnectorIconResult.Failure(CustomConnectorIconError.Size)
            is BoundedIconRead.Loaded -> normalizeCustomConnectorIconBytes(bytes.bytes, mimeType)
        }
    }

internal fun normalizeCustomConnectorIconBytes(
    bytes: ByteArray,
    mimeType: String? = null,
): CustomConnectorIconResult {
    val normalizedMime = mimeType?.lowercase(Locale.ROOT)?.substringBefore(';')?.trim()
    if (
        normalizedMime != null &&
            normalizedMime != FALLBACK_BINARY_MIME_TYPE &&
            normalizedMime != "image/*" &&
            normalizedMime !in supportedIconMimeTypes
    ) {
        return CustomConnectorIconResult.Failure(CustomConnectorIconError.Type)
    }
    if (bytes.isEmpty()) {
        return CustomConnectorIconResult.Failure(CustomConnectorIconError.Unreadable)
    }
    if (bytes.size > CUSTOM_CONNECTOR_ICON_INPUT_MAX_BYTES) {
        return CustomConnectorIconResult.Failure(CustomConnectorIconError.Size)
    }
    if (!hasSupportedImageSignature(bytes)) {
        val error =
            if (normalizedMime in supportedIconMimeTypes) CustomConnectorIconError.Unreadable
            else CustomConnectorIconError.Type
        return CustomConnectorIconResult.Failure(error)
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    try {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    } catch (_: RuntimeException) {
        return CustomConnectorIconResult.Failure(CustomConnectorIconError.Unreadable)
    }
    val rawWidth = bounds.outWidth
    val rawHeight = bounds.outHeight
    if (rawWidth <= 0 || rawHeight <= 0) {
        return CustomConnectorIconResult.Failure(CustomConnectorIconError.Unreadable)
    }
    val orientation = readExifOrientation(bytes)
    val swapped =
        orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270
    val naturalWidth = if (swapped) rawHeight else rawWidth
    val naturalHeight = if (swapped) rawWidth else rawHeight
    if (
        naturalWidth !in CUSTOM_CONNECTOR_ICON_MIN_DIMENSION..CUSTOM_CONNECTOR_ICON_MAX_DIMENSION ||
            naturalHeight !in
                CUSTOM_CONNECTOR_ICON_MIN_DIMENSION..CUSTOM_CONNECTOR_ICON_MAX_DIMENSION
    ) {
        return CustomConnectorIconResult.Failure(CustomConnectorIconError.Dimensions)
    }
    val decodeOptions =
        BitmapFactory.Options().apply {
            inSampleSize = computeIconSampleSize(rawWidth, rawHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
    val source =
        try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
        } catch (_: RuntimeException) {
            null
        } ?: return CustomConnectorIconResult.Failure(CustomConnectorIconError.Unreadable)
    var rendered: Bitmap? = null
    return try {
        val target = createBitmap(CUSTOM_CONNECTOR_ICON_SIZE, CUSTOM_CONNECTOR_ICON_SIZE)
        rendered = target
        val canvas = Canvas(target)
        val matrix = buildCenteredIconMatrix(source.width, source.height, orientation, swapped)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(source, matrix, paint)
        val output = ByteArrayOutputStream()
        if (!target.compress(Bitmap.CompressFormat.PNG, 100, output)) {
            return CustomConnectorIconResult.Failure(CustomConnectorIconError.Unreadable)
        }
        val pngBytes = output.toByteArray()
        if (pngBytes.size > MAX_CUSTOM_CONNECTOR_ICON_BYTES) {
            return CustomConnectorIconResult.Failure(CustomConnectorIconError.Size)
        }
        if (!isCanonicalCustomConnectorIconPng(pngBytes)) {
            return CustomConnectorIconResult.Failure(CustomConnectorIconError.Unreadable)
        }
        val dataUrl = PNG_DATA_URL_PREFIX + Base64.getEncoder().encodeToString(pngBytes)
        CustomConnectorIconResult.Success(dataUrl)
    } finally {
        source.recycle()
        rendered?.recycle()
    }
}

private sealed interface BoundedIconRead {
    data object TooLarge : BoundedIconRead

    data class Loaded(val bytes: ByteArray) : BoundedIconRead
}

private fun readBoundedIconBytes(stream: InputStream): BoundedIconRead {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8_192)
    var total = 0
    while (true) {
        val read = stream.read(buffer)
        if (read < 0) break
        total += read
        if (total > CUSTOM_CONNECTOR_ICON_INPUT_MAX_BYTES) return BoundedIconRead.TooLarge
        output.write(buffer, 0, read)
    }
    return BoundedIconRead.Loaded(output.toByteArray())
}

internal fun hasSupportedImageSignature(bytes: ByteArray): Boolean {
    if (bytes.size >= pngMagic.size && pngMagic.indices.all { bytes[it] == pngMagic[it] }) {
        return true
    }
    if (
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
    ) {
        return true
    }
    if (
        bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
    ) {
        return true
    }
    return false
}

private fun readExifOrientation(bytes: ByteArray): Int =
    try {
        ExifInterface(ByteArrayInputStream(bytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (_: IOException) {
        ExifInterface.ORIENTATION_NORMAL
    } catch (_: RuntimeException) {
        ExifInterface.ORIENTATION_NORMAL
    }

internal fun computeIconSampleSize(width: Int, height: Int): Int {
    var sample = 1
    var longest = maxOf(width, height)
    while (longest / 2 >= CUSTOM_CONNECTOR_ICON_SIZE) {
        sample *= 2
        longest /= 2
    }
    return sample
}

internal fun buildCenteredIconMatrix(
    sourceWidth: Int,
    sourceHeight: Int,
    orientation: Int,
    swapped: Boolean,
): Matrix {
    val srcW = sourceWidth.toFloat()
    val srcH = sourceHeight.toFloat()
    val matrix = Matrix()
    matrix.postTranslate(-srcW / 2f, -srcH / 2f)
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> {
            matrix.postRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> {
            matrix.postRotate(270f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
    }
    val orientedW = if (swapped) srcH else srcW
    val orientedH = if (swapped) srcW else srcH
    val scale = CUSTOM_CONNECTOR_ICON_SIZE.toFloat() / maxOf(orientedW, orientedH)
    matrix.postScale(scale, scale)
    val half = CUSTOM_CONNECTOR_ICON_SIZE / 2f
    matrix.postTranslate(half, half)
    return matrix
}

internal fun isCanonicalCustomConnectorIconPng(bytes: ByteArray): Boolean {
    if (bytes.size !in MIN_CANONICAL_PNG_BYTES..MAX_CUSTOM_CONNECTOR_ICON_BYTES) return false
    for (index in pngMagic.indices) {
        if (bytes[index] != pngMagic[index]) return false
    }
    if (readPngInt(bytes, 8) != 13) return false
    for (index in ihdrType.indices) {
        if (bytes[12 + index] != ihdrType[index]) return false
    }
    if (
        readPngInt(bytes, 16) != CUSTOM_CONNECTOR_ICON_SIZE ||
            readPngInt(bytes, 20) != CUSTOM_CONNECTOR_ICON_SIZE
    ) {
        return false
    }
    val iendOffset = bytes.size - iendChunk.size
    for (index in iendChunk.indices) {
        if (bytes[iendOffset + index] != iendChunk[index]) return false
    }
    return true
}

private fun readPngInt(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 24) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
        (bytes[offset + 3].toInt() and 0xFF)
