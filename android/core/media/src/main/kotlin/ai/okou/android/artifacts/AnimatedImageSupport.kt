package ai.okou.android.artifacts

import ai.okou.android.core.media.R
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.Extras
import coil3.ImageLoader
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.getExtra
import coil3.gif.AnimatedImageDecoder
import coil3.gif.repeatCount
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.Options
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.FileSystem

private const val MAX_FTYP_BOX_BYTES = 512

/**
 * Snapshot of a readable regular file already classified as animated so
 * [GatedAnimatedImageDecoderFactory] can skip a duplicate probe when decoding the same unchanged
 * file.
 */
class VerifiedAnimatedImage
internal constructor(
    private val path: Path,
    private val size: Long,
    private val lastModified: FileTime,
    private val fileKey: Any?,
) {
    internal fun matches(source: ImageSource): Boolean {
        if (source.fileSystem != FileSystem.SYSTEM) return false
        val file = source.fileOrNull()?.toFile() ?: return false
        return readAnimatedImageIdentity(file) == this
    }

    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is VerifiedAnimatedImage &&
                path == other.path &&
                size == other.size &&
                lastModified == other.lastModified &&
                fileKey == other.fileKey)

    override fun hashCode(): Int {
        var result = path.hashCode()
        result = 31 * result + size.hashCode()
        result = 31 * result + lastModified.hashCode()
        result = 31 * result + (fileKey?.hashCode() ?: 0)
        return result
    }
}

internal data class AnimatedImageClassification(
    val isAnimated: Boolean,
    val verified: VerifiedAnimatedImage? = null,
) {
    companion object {
        val Static = AnimatedImageClassification(isAnimated = false)
    }
}

internal val LocalAnimatedImageClassifier =
    staticCompositionLocalOf<(File) -> AnimatedImageClassification> { ::classifyAnimatedImage }

private val allowAnimatedImageKey = Extras.Key(default = false)
private val verifiedAnimatedImageKey = Extras.Key<VerifiedAnimatedImage?>(default = null)

/** Decode a fresh drawable for playback even when a static preview is already cached. */
fun ImageRequest.Builder.allowAnimatedImage(
    verified: VerifiedAnimatedImage? = null,
): ImageRequest.Builder = apply {
    extras[allowAnimatedImageKey] = true
    extras[verifiedAnimatedImageKey] = verified
    repeatCount(AnimatedImageDecoder.ENCODED_LOOP_COUNT)
    memoryCachePolicy(CachePolicy.DISABLED)
}

val Options.allowAnimatedImage: Boolean
    get() = getExtra(allowAnimatedImageKey)

internal val Options.verifiedAnimatedImage: VerifiedAnimatedImage?
    get() = getExtra(verifiedAnimatedImageKey)

/** Leave previews and non-animated sources to Coil's other decoders. */
class GatedAnimatedImageDecoderFactory(
    private val isAnimated: (SourceFetchResult) -> Boolean = ::isAnimatedSource,
) : Decoder.Factory {
    override fun create(
        result: SourceFetchResult,
        options: Options,
        imageLoader: ImageLoader,
    ): Decoder? {
        if (!options.allowAnimatedImage) return null
        val verified = options.verifiedAnimatedImage
        if (verified?.matches(result.source) != true && !isAnimated(result)) return null
        return AnimatedImageDecoder(result.source, options)
    }
}

/**
 * Classifies [file] once and returns a [VerifiedAnimatedImage] when it is animated and remains
 * unchanged across the probe. Returns `null` for static, unreadable, or concurrently modified
 * files.
 */
fun verifyAnimatedImage(file: File): VerifiedAnimatedImage? = classifyAnimatedImage(file).verified

internal fun classifyAnimatedImage(file: File): AnimatedImageClassification =
    classifyAnimatedImage(file, ::isAnimatedImage)

internal fun classifyAnimatedImage(
    file: File,
    probe: (File) -> Boolean,
): AnimatedImageClassification {
    val before = readAnimatedImageIdentity(file) ?: return AnimatedImageClassification.Static
    if (!probe(file)) return AnimatedImageClassification.Static
    val after = readAnimatedImageIdentity(file)
    return AnimatedImageClassification(
        isAnimated = true,
        verified = after?.takeIf { it == before },
    )
}

private fun readAnimatedImageIdentity(file: File): VerifiedAnimatedImage? {
    if (!file.isFile || !file.canRead()) return null
    return try {
        val realPath = file.toPath().toRealPath()
        val attributes = Files.readAttributes(realPath, BasicFileAttributes::class.java)
        if (!attributes.isRegularFile) return null
        VerifiedAnimatedImage(
            path = realPath,
            size = attributes.size(),
            lastModified = attributes.lastModifiedTime(),
            fileKey = attributes.fileKey(),
        )
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}

/**
 * Detects whether [file] is an animated image supported by Android's `ImageDecoder` on the current
 * device (GIF, Animated WebP, API 30+ Animated HEIF, or any other OS-supported animated format).
 * Falls back to container header inspection when `ImageDecoder` header probing is unavailable.
 */
fun isAnimatedImage(file: File): Boolean {
    if (!file.isFile || !file.canRead()) return false
    probeImageHeader(file)?.let {
        return it.isAnimated
    }
    return try {
        BufferedInputStream(file.inputStream(), 16 * 1024).use(::isAnimatedImage)
    } catch (_: IOException) {
        false
    }
}

fun isAnimatedImage(stream: InputStream): Boolean =
    try {
        val header = ByteArray(21)
        val count = readUpTo(stream, header, 0, header.size)
        when {
            count >= 21 && isWebPHeader(header) -> isAnimatedWebPHeader(header)
            count >= 13 && isGifHeader(header) -> {
                val remainder =
                    SequenceInputStream(
                        ByteArrayInputStream(header, 13, count - 13),
                        stream,
                    )
                hasMultipleGifFrames(header[10].toInt() and 0xFF, remainder)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                count >= 16 &&
                isIsoBmffFtypHeader(header) -> isAnimatedHeifFtypBox(header, count, stream)
            else -> false
        }
    } catch (_: IOException) {
        false
    }

@Composable
fun rememberLocalAnimatedImage(file: File?): Boolean =
    if (file == null) {
        false
    } else {
        key(file) {
            produceState(false) { value = withContext(Dispatchers.IO) { isAnimatedImage(file) } }
                .value
        }
    }

@Composable
fun AnimatedImageBadge(modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier
            .background(
                colors.secondaryContainer.copy(alpha = 0.92f),
                RoundedCornerShape(4.dp),
            )
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = stringResource(R.string.artifact_image_gif_badge),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSecondaryContainer,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

fun isAnimatedSource(result: SourceFetchResult): Boolean {
    val file = result.source.takeIf { it.fileSystem == FileSystem.SYSTEM }?.fileOrNull()?.toFile()
    return if (file != null) {
        isAnimatedImage(file)
    } else {
        try {
            isAnimatedImage(result.source.source().peek().inputStream())
        } catch (_: IOException) {
            false
        }
    }
}

private fun isWebPHeader(header: ByteArray): Boolean =
    header[0] == 'R'.code.toByte() &&
        header[1] == 'I'.code.toByte() &&
        header[2] == 'F'.code.toByte() &&
        header[3] == 'F'.code.toByte() &&
        header[8] == 'W'.code.toByte() &&
        header[9] == 'E'.code.toByte() &&
        header[10] == 'B'.code.toByte() &&
        header[11] == 'P'.code.toByte()

private fun isAnimatedWebPHeader(header: ByteArray): Boolean =
    header[12] == 'V'.code.toByte() &&
        header[13] == 'P'.code.toByte() &&
        header[14] == '8'.code.toByte() &&
        header[15] == 'X'.code.toByte() &&
        (header[20].toInt() and 0x02) != 0

private fun isGifHeader(header: ByteArray): Boolean =
    header[0] == 'G'.code.toByte() &&
        header[1] == 'I'.code.toByte() &&
        header[2] == 'F'.code.toByte() &&
        header[3] == '8'.code.toByte() &&
        (header[4] == '7'.code.toByte() || header[4] == '9'.code.toByte()) &&
        header[5] == 'a'.code.toByte()

private fun isIsoBmffFtypHeader(header: ByteArray): Boolean =
    header[4] == 'f'.code.toByte() &&
        header[5] == 't'.code.toByte() &&
        header[6] == 'y'.code.toByte() &&
        header[7] == 'p'.code.toByte()

private fun isAnimatedHeifFtypBox(
    prefix: ByteArray,
    prefixCount: Int,
    stream: InputStream,
): Boolean {
    val boxSize =
        ((prefix[0].toLong() and 0xFFL) shl 24) or
            ((prefix[1].toLong() and 0xFFL) shl 16) or
            ((prefix[2].toLong() and 0xFFL) shl 8) or
            (prefix[3].toLong() and 0xFFL)
    if (boxSize < 16L) return false
    if (isAnimatedHeifBrand(prefix, 8)) return true
    val targetBytes = minOf(boxSize, MAX_FTYP_BOX_BYTES.toLong()).toInt()
    if (targetBytes < 20) return false
    val box = ByteArray(targetBytes)
    val copied = minOf(prefixCount, targetBytes)
    System.arraycopy(prefix, 0, box, 0, copied)
    val totalRead =
        if (copied < targetBytes) {
            copied + readUpTo(stream, box, copied, targetBytes - copied)
        } else {
            copied
        }
    var offset = 16
    while (offset + 4 <= totalRead) {
        if (isAnimatedHeifBrand(box, offset)) return true
        offset += 4
    }
    return false
}

private fun isAnimatedHeifBrand(bytes: ByteArray, offset: Int): Boolean =
    matchesFourCc(bytes, offset, 'm', 's', 'f', '1') ||
        matchesFourCc(bytes, offset, 'h', 'e', 'v', 'c') ||
        matchesFourCc(bytes, offset, 'h', 'e', 'v', 'x')

private fun matchesFourCc(
    bytes: ByteArray,
    offset: Int,
    b0: Char,
    b1: Char,
    b2: Char,
    b3: Char,
): Boolean =
    bytes[offset] == b0.code.toByte() &&
        bytes[offset + 1] == b1.code.toByte() &&
        bytes[offset + 2] == b2.code.toByte() &&
        bytes[offset + 3] == b3.code.toByte()

// Inspect only a bounded prefix of animated originals. A missing or incomplete loop
// instruction leaves the count unknown, including when playback is disabled.
internal fun imagePlayCount(file: File, mime: String): Int? {
    if (mime != "image/gif" && mime != "image/webp") return null
    val bytes = ByteArray(64 * 1024)
    val length =
        try {
            file.inputStream().use { readUpTo(it, bytes, 0, bytes.size) }
        } catch (_: IOException) {
            return null
        }
    if (length >= 13 && isGifHeader(bytes)) {
        val body = ByteArrayInputStream(bytes, 13, length - 13)
        val scratch = ByteArray(16)
        if (!skipGifColorTable(bytes[10].toInt(), body, scratch)) return null
        while (body.read() == 0x21) {
            if (body.read() == 0xff) {
                if (body.read() != 11 || readUpTo(body, scratch, 0, 11) != 11) return null
                val app = String(scratch, 0, 11, Charsets.US_ASCII)
                if (app == "NETSCAPE2.0" || app == "ANIMEXTS1.0") {
                    if (body.read() != 3 || body.read() != 1) return null
                    val repeats = body.read() or (body.read() shl 8)
                    if (body.read() != 0) return null
                    // GIF stores additional repeats. Zero means infinite.
                    return if (repeats == 0) 0 else repeats + 1
                }
            }
            if (!skipGifSubBlocks(body, scratch)) return null
        }
    } else if (length >= 21 && isWebPHeader(bytes) && isAnimatedWebPHeader(bytes)) {
        val chunks =
            java.nio.ByteBuffer.wrap(bytes, 0, length).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        while (offset + 8 <= length) {
            val size = chunks.getInt(offset + 4)
            if (size !in 0..(length - offset - 8)) return null
            if (matchesFourCc(bytes, offset, 'A', 'N', 'I', 'M')) {
                // WebP counts the first play and uses zero for infinite looping.
                return if (size == 6) chunks.getShort(offset + 12).toInt() and 0xffff else null
            }
            offset += 8 + size + (size and 1)
        }
    }
    return null
}

private fun skipGifColorTable(packed: Int, body: InputStream, scratch: ByteArray): Boolean =
    packed and 0x80 == 0 || skipExact(body, 3L * (1 shl ((packed and 7) + 1)), scratch)

private fun hasMultipleGifFrames(lsdPacked: Int, body: InputStream): Boolean {
    val scratch = ByteArray(4096)
    if (!skipGifColorTable(lsdPacked, body, scratch)) return false
    val descriptor = ByteArray(9)
    var frames = 0
    while (true) {
        when (body.read()) {
            -1,
            0x3B -> return false
            0x00 -> continue
            0x2C -> {
                frames++
                if (frames >= 2) return true
                if (readUpTo(body, descriptor, 0, descriptor.size) < descriptor.size) return false
                val imagePacked = descriptor[8].toInt() and 0xFF
                if (!skipGifColorTable(imagePacked, body, scratch)) return false
                if (body.read() < 0) return false
                if (!skipGifSubBlocks(body, scratch)) return false
            }
            0x21 -> {
                if (body.read() < 0) return false
                if (!skipGifSubBlocks(body, scratch)) return false
            }
            else -> return false
        }
    }
}

private fun skipGifSubBlocks(input: InputStream, scratch: ByteArray): Boolean {
    while (true) {
        val blockSize = input.read()
        if (blockSize < 0) return false
        if (blockSize == 0) return true
        if (!skipExact(input, blockSize.toLong(), scratch)) return false
    }
}

private fun readUpTo(input: InputStream, buffer: ByteArray, offset: Int, length: Int): Int {
    var total = 0
    while (total < length) {
        val read = input.read(buffer, offset + total, length - total)
        if (read < 0) break
        total += read
    }
    return total
}

private fun skipExact(input: InputStream, count: Long, scratch: ByteArray): Boolean {
    var remaining = count
    while (remaining > 0L) {
        val toRead = minOf(remaining, scratch.size.toLong()).toInt()
        val read = input.read(scratch, 0, toRead)
        if (read < 0) return false
        remaining -= read
    }
    return true
}
