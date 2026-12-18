package ai.okou.android.artifacts

import android.graphics.ImageDecoder
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.util.Locale

private const val MAX_SVG_SNIFF_BYTES = 4096

private val supplementalMediaExtensionMimeTypes =
    mapOf(
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "jfif" to "image/jpeg",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "avif" to "image/avif",
        "avifs" to "image/avif",
        "bmp" to "image/bmp",
        "heic" to "image/heic",
        "heics" to "image/heic-sequence",
        "heif" to "image/heif",
        "heifs" to "image/heif-sequence",
        "hif" to "image/heif",
        "svg" to "image/svg+xml",
        "ico" to "image/x-icon",
        "wbmp" to "image/vnd.wap.wbmp",
        "dng" to "image/x-adobe-dng",
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "webm" to "video/webm",
        "mov" to "video/quicktime",
        "mkv" to "video/x-matroska",
        "3gp" to "video/3gpp",
        "3gpp" to "video/3gpp",
        "3g2" to "video/3gpp2",
        "avi" to "video/x-msvideo",
        "flv" to "video/x-flv",
        "mpg" to "video/mpeg",
        "mpeg" to "video/mpeg",
        "ogv" to "video/ogg",
        "mts" to "video/mp2t",
        "m2ts" to "video/mp2t",
        "mp3" to "audio/mpeg",
        "m4a" to "audio/mp4",
        "wav" to "audio/wav",
        "ogg" to "audio/ogg",
        "oga" to "audio/ogg",
        "aac" to "audio/aac",
        "flac" to "audio/flac",
        "opus" to "audio/opus",
        "amr" to "audio/amr",
        "awb" to "audio/amr-wb",
        "mka" to "audio/x-matroska",
        "weba" to "audio/webm",
    )

/**
 * Resolves a supplemental media MIME type for extensions that older Android `MimeTypeMap` tables
 * omit or map inconsistently. Intentionally excludes `ts` so TypeScript files stay documents unless
 * an explicit `video/mp2ts` MIME type is supplied.
 */
fun supplementalMediaMimeTypeForExtension(extension: String): String? =
    supplementalMediaExtensionMimeTypes[extension.lowercase(Locale.ROOT)]

/**
 * Queries Android's platform [MimeTypeMap] for image, video, and audio extensions. Callers should
 * check document/code extensions (such as `.ts`) before falling back here.
 */
fun platformMediaMimeTypeFromOs(extension: String): String? {
    val ext = extension.lowercase(Locale.ROOT)
    if (ext.isEmpty()) return null
    return runCatching { MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext) }
        .getOrNull()
        ?.substringBefore(';')
        ?.trim()
        ?.lowercase(Locale.ROOT)
        ?.takeIf(::isMediaMimeType)
}

private fun isMediaMimeType(mime: String): Boolean =
    mime.startsWith("image/") || mime.startsWith("video/") || mime.startsWith("audio/")

data class ProbedImageHeader(
    val isAnimated: Boolean,
    val mimeType: String,
    val width: Int,
    val height: Int,
)

private class ImageHeaderProbeDone : RuntimeException()

/**
 * Reads image header metadata via Android [ImageDecoder] without decoding pixel frames. Returns
 * `null` when the file is unreadable, unsupported by `ImageDecoder`, or shadowed without native
 * header metadata.
 */
fun probeImageHeader(file: File): ProbedImageHeader? {
    if (!file.isFile || !file.canRead()) return null
    var header: ProbedImageHeader? = null
    try {
        ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) { _, info, _ ->
            val mime = info.mimeType.substringBefore(';').trim().lowercase(Locale.ROOT)
            val size = info.size
            if (size.width > 0 && size.height > 0 && mime.isNotEmpty()) {
                header = ProbedImageHeader(info.isAnimated, mime, size.width, size.height)
            }
            throw ImageHeaderProbeDone()
        }
    } catch (_: ImageHeaderProbeDone) {
        // Expected short-circuit before pixel decoding.
    } catch (_: Exception) {
        return null
    } catch (_: LinkageError) {
        return null
    }
    return header
}

/**
 * Checks whether [file] is an SVG document whose root XML element is `<svg`, after optional UTF-8
 * BOM, whitespace, XML processing instructions, comments, and `<!DOCTYPE svg ...>`.
 */
fun isSvgDocument(file: File): Boolean {
    if (!file.isFile || !file.canRead()) return false
    val bytes =
        try {
            val buffer = ByteArray(MAX_SVG_SNIFF_BYTES)
            var total = 0
            file.inputStream().use { input ->
                while (total < buffer.size) {
                    val read = input.read(buffer, total, buffer.size - total)
                    if (read < 0) break
                    total += read
                }
            }
            if (total == 0) return false
            buffer.copyOf(total)
        } catch (_: IOException) {
            return false
        }
    if (bytes.any { it == 0.toByte() }) return false
    val raw = bytes.decodeToString()
    val text = if (raw.startsWith('\uFEFF')) raw.substring(1) else raw
    var index = 0
    while (index < text.length) {
        index = skipAsciiWhitespace(text, index)
        when {
            text.startsWith("<?", index) -> {
                val close = text.indexOf("?>", index + 2)
                if (close < 0) return false
                index = close + 2
            }
            text.startsWith("<!--", index) -> {
                val close = text.indexOf("-->", index + 4)
                if (close < 0) return false
                index = close + 3
            }
            text.startsWith("<!DOCTYPE", index, ignoreCase = true) -> {
                val afterKeyword = index + 9
                if (afterKeyword >= text.length || !isAsciiWhitespace(text[afterKeyword])) {
                    return false
                }
                val nameStart = skipAsciiWhitespace(text, afterKeyword)
                if (!text.startsWith("svg", nameStart, ignoreCase = true)) return false
                val afterName = nameStart + 3
                if (
                    afterName >= text.length ||
                        (!isAsciiWhitespace(text[afterName]) && text[afterName] != '>')
                ) {
                    return false
                }
                val close = findDoctypeClose(text, afterName)
                if (close < 0) return false
                index = close + 1
            }
            else -> break
        }
    }
    if (!text.startsWith("<svg", index, ignoreCase = true)) return false
    val afterTag = index + 4
    if (afterTag >= text.length) return false
    val delimiter = text[afterTag]
    return isAsciiWhitespace(delimiter) || delimiter == '>' || delimiter == '/'
}

private fun isAsciiWhitespace(ch: Char): Boolean =
    ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n'

private fun skipAsciiWhitespace(text: String, start: Int): Int {
    var index = start
    while (index < text.length && isAsciiWhitespace(text[index])) {
        index++
    }
    return index
}

private fun findDoctypeClose(text: String, start: Int): Int {
    var index = start
    var bracketDepth = 0
    var quote = '\u0000'
    while (index < text.length) {
        val ch = text[index]
        when {
            quote != '\u0000' -> if (ch == quote) quote = '\u0000'
            ch == '"' || ch == '\'' -> quote = ch
            ch == '[' -> bracketDepth++
            ch == ']' -> if (bracketDepth > 0) bracketDepth--
            ch == '>' && bracketDepth == 0 -> return index
        }
        index++
    }
    return -1
}
