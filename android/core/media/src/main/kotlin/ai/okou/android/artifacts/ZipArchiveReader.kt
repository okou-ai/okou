package ai.okou.android.artifacts

import androidx.compose.runtime.Immutable
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException

const val MAX_ZIP_ENTRIES = 2_000
const val MAX_ZIP_ENTRY_EXTRACT_BYTES = 64L * 1024 * 1024
const val MAX_ZIP_TEXT_BYTES = 256L * 1024
const val MAX_ZIP_COMPRESSION_RATIO = 100L
const val ZIP_RATIO_CHECK_THRESHOLD_BYTES = 1L * 1024 * 1024
const val ZIP_UNKNOWN_COMPRESSED_DEFLATE_LIMIT_BYTES = 4L * 1024 * 1024
private const val ZIP_TEXT_PREFIX_MAX_COMPRESSED_BYTES = 4L * 1024 * 1024

private const val MAX_ZIP_CENTRAL_DIRECTORY_BYTES = 8L * 1024 * 1024
private const val EOCD_SIGNATURE = 0x06054b50
private const val ZIP64_LOCATOR_SIGNATURE = 0x07064b50
private const val ZIP64_EOCD_SIGNATURE = 0x06064b50
private const val CENTRAL_DIR_SIGNATURE = 0x02014b50
private const val LOCAL_HEADER_SIGNATURE = 0x04034b50
private const val ZIP64_EXTRA_HEADER_ID = 0x0001
private const val GPBF_ENCRYPTED = 0x0001
private const val GPBF_UTF8 = 0x0800
private const val COMPRESSION_AES = 99
private const val EOCD_MIN_SIZE = 22
private const val EOCD_MAX_COMMENT = 65_535
private const val ZIP64_LOCATOR_SIZE = 20
private const val ZIP64_EOCD_MIN_SIZE = 56
private const val CENTRAL_DIR_FIXED_SIZE = 46
private const val LOCAL_HEADER_FIXED_SIZE = 30
private const val UINT16_MAX = 0xFFFF
private const val UINT32_MAX = 0xFFFFFFFFL
private const val STREAM_BUFFER_SIZE = 16 * 1024

enum class ArchiveFormat {
    Zip,
    Tar,
    TarGz,
    Gzip,
}

private val zipArchiveMimeTypes =
    setOf(
        "application/zip",
        "application/x-zip-compressed",
        "application/x-zip",
        "application/java-archive",
        "application/x-java-archive",
        "application/vnd.comicbook+zip",
        "application/x-cbz",
        "application/x-xpinstall",
    )

private val zipArchiveExtensions =
    setOf("zip", "jar", "war", "ear", "aar", "whl", "egg", "cbz", "nupkg", "vsix", "xpi", "ipa")

private val excludedZipPackageExtensions =
    setOf(
        "apk",
        "xapk",
        "apks",
        "apkm",
        "docx",
        "docm",
        "dotx",
        "dotm",
        "xlsx",
        "xlsm",
        "xlsb",
        "xltx",
        "xltm",
        "pptx",
        "pptm",
        "potx",
        "potm",
        "ppsx",
        "ppsm",
        "odt",
        "ods",
        "odp",
        "epub",
        "pages",
        "numbers",
        "key",
    )

private val tarArchiveMimeTypes =
    setOf("application/x-tar", "application/tar", "application/x-gtar")

private val tarGzArchiveMimeTypes =
    setOf(
        "application/x-compressed-tar",
        "application/x-gtar-compressed",
        "application/tar+gzip",
        "application/x-tgz",
    )

private val gzipMimeTypes = setOf("application/gzip", "application/x-gzip")

private fun lowercaseFileExtension(filename: String): String {
    val name = filename.substringAfterLast('/').substringAfterLast('\\').trim()
    val dot = name.lastIndexOf('.')
    return if (dot > 0 && dot < name.lastIndex) name.substring(dot + 1).lowercase(Locale.ROOT)
    else ""
}

fun archiveFormatForFilename(filename: String): ArchiveFormat? {
    val name =
        filename.substringAfterLast('/').substringAfterLast('\\').trim().lowercase(Locale.ROOT)
    return when {
        name.endsWith(".tar.gz") && name.length > ".tar.gz".length -> ArchiveFormat.TarGz
        name.endsWith(".tgz") && name.length > ".tgz".length -> ArchiveFormat.TarGz
        name.endsWith(".tar") && name.length > ".tar".length -> ArchiveFormat.Tar
        name.endsWith(".gz") && name.length > ".gz".length -> ArchiveFormat.Gzip
        lowercaseFileExtension(name) in zipArchiveExtensions -> ArchiveFormat.Zip
        else -> null
    }
}

fun detectArchiveFormat(contentType: String, filename: String): ArchiveFormat? {
    val mime = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
    val extension = lowercaseFileExtension(filename)
    val filenameFormat = archiveFormatForFilename(filename)
    return when {
        mime == "application/vnd.android.package-archive" -> null
        mime in zipArchiveMimeTypes ->
            if (extension in excludedZipPackageExtensions) null else ArchiveFormat.Zip
        mime in tarGzArchiveMimeTypes -> ArchiveFormat.TarGz
        mime in tarArchiveMimeTypes ->
            if (filenameFormat == ArchiveFormat.TarGz) ArchiveFormat.TarGz else ArchiveFormat.Tar
        mime in gzipMimeTypes ->
            if (filenameFormat == ArchiveFormat.TarGz) ArchiveFormat.TarGz else ArchiveFormat.Gzip
        mime.isEmpty() || mime == "application/octet-stream" -> filenameFormat
        else -> null
    }
}

enum class ZipEntryKind {
    Image,
    Pdf,
    Video,
    Audio,
    Document,
    Zip,
    Other,
}

@Immutable
data class ZipArchiveEntry(
    val index: Int,
    val zipEntryName: String,
    val normalizedPath: String,
    val directoryPath: String,
    val filename: String,
    val uncompressedSize: Long,
    val compressedSize: Long,
    val isEncrypted: Boolean,
    val compressionMethod: Int,
    val kind: ZipEntryKind,
    val mimeType: String,
    val crc32: Long = 0L,
    val localHeaderOffset: Long = 0L,
) {
    val key: String = "$index:$normalizedPath"
}

@Immutable
data class ZipDirectoryGroup(val directoryPath: String, val entries: List<ZipArchiveEntry>) {
    val isRoot: Boolean
        get() = directoryPath.isEmpty()
}

@Immutable
data class ZipArchiveIndex(
    val entries: List<ZipArchiveEntry>,
    val groups: List<ZipDirectoryGroup>,
    val totalUncompressedBytes: Long,
    val encryptedCount: Int,
    val charsetName: String,
    val format: ArchiveFormat = ArchiveFormat.Zip,
) {
    val hasSubdirectories: Boolean
        get() = groups.any { !it.isRoot }

    val allEncrypted: Boolean
        get() = entries.isNotEmpty() && encryptedCount == entries.size
}

sealed interface ZipInspectResult {
    data class Ready(val index: ZipArchiveIndex) : ZipInspectResult

    data object Empty : ZipInspectResult

    data object Oversized : ZipInspectResult

    data object TooManyEntries : ZipInspectResult

    data object Unsafe : ZipInspectResult

    data object Corrupt : ZipInspectResult
}

sealed interface ZipStreamResult {
    data class Ready(val bytesWritten: Long) : ZipStreamResult

    data object TooLarge : ZipStreamResult

    data object Unsafe : ZipStreamResult

    data object Encrypted : ZipStreamResult

    data object Failed : ZipStreamResult
}

sealed interface ZipExtractResult {
    data class Ready(val file: File) : ZipExtractResult

    data object TooLarge : ZipExtractResult

    data object Unsafe : ZipExtractResult

    data object Encrypted : ZipExtractResult

    data object Failed : ZipExtractResult
}

sealed interface ZipTextExtractResult {
    data class Ready(
        val text: String,
        val truncated: Boolean = false,
        val previewBytes: Long? = null,
        val totalBytes: Long? = null,
    ) : ZipTextExtractResult

    data object TooLarge : ZipTextExtractResult

    data object Unsafe : ZipTextExtractResult

    data object Encrypted : ZipTextExtractResult

    data object Binary : ZipTextExtractResult

    data object Failed : ZipTextExtractResult
}

object ZipArchiveReader {
    internal val gb18030Charset: Charset by lazy {
        runCatching { Charset.forName("GB18030") }.getOrElse { Charsets.UTF_8 }
    }

    private val imageExtensions =
        setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif", "avif")

    private val videoExtensions = setOf("mp4", "m4v", "mov", "webm", "mkv", "3gp")

    private val audioExtensions = setOf("mp3", "m4a", "aac", "wav", "ogg", "opus", "flac")

    private val documentExtensions =
        setOf(
            "md",
            "markdown",
            "txt",
            "log",
            "csv",
            "tsv",
            "json",
            "xml",
            "yaml",
            "yml",
            "toml",
            "ini",
            "cfg",
            "conf",
            "properties",
            "html",
            "htm",
            "css",
            "scss",
            "js",
            "mjs",
            "cjs",
            "ts",
            "tsx",
            "jsx",
            "kt",
            "kts",
            "java",
            "py",
            "rb",
            "rs",
            "go",
            "c",
            "h",
            "cpp",
            "hpp",
            "cc",
            "cxx",
            "cs",
            "swift",
            "sh",
            "bash",
            "zsh",
            "sql",
            "diff",
            "patch",
            "mk",
            "gradle",
            "env",
        )

    private val extensionlessTextNames =
        setOf("readme", "license", "licence", "makefile", "dockerfile", "changelog", "authors")

    private val extensionMimeTypes =
        mapOf(
            "png" to "image/png",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "webp" to "image/webp",
            "gif" to "image/gif",
            "bmp" to "image/bmp",
            "heic" to "image/heic",
            "heif" to "image/heif",
            "avif" to "image/avif",
            "svg" to "image/svg+xml",
            "pdf" to "application/pdf",
            "mp4" to "video/mp4",
            "m4v" to "video/mp4",
            "mov" to "video/quicktime",
            "webm" to "video/webm",
            "mkv" to "video/x-matroska",
            "3gp" to "video/3gpp",
            "mp3" to "audio/mpeg",
            "m4a" to "audio/mp4",
            "aac" to "audio/aac",
            "wav" to "audio/wav",
            "ogg" to "audio/ogg",
            "opus" to "audio/opus",
            "flac" to "audio/flac",
            "zip" to "application/zip",
            "jar" to "application/java-archive",
            "war" to "application/java-archive",
            "ear" to "application/java-archive",
            "aar" to "application/zip",
            "whl" to "application/zip",
            "egg" to "application/zip",
            "cbz" to "application/vnd.comicbook+zip",
            "nupkg" to "application/zip",
            "vsix" to "application/zip",
            "xpi" to "application/x-xpinstall",
            "ipa" to "application/zip",
            "tar" to "application/x-tar",
            "tgz" to "application/gzip",
            "gz" to "application/gzip",
            "md" to "text/markdown",
            "markdown" to "text/markdown",
            "txt" to "text/plain",
            "log" to "text/plain",
            "csv" to "text/csv",
            "tsv" to "text/tab-separated-values",
            "json" to "application/json",
            "xml" to "application/xml",
            "yaml" to "text/yaml",
            "yml" to "text/yaml",
            "html" to "text/html",
            "htm" to "text/html",
            "css" to "text/css",
            "js" to "text/javascript",
            "mjs" to "text/javascript",
            "cjs" to "text/javascript",
        )

    private val windowsDrivePrefix = Regex("^[A-Za-z]:")

    fun classifyEntry(filename: String): ZipEntryKind {
        if (archiveFormatForFilename(filename) != null) return ZipEntryKind.Zip
        val ext = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isEmpty() || ext == filename.lowercase(Locale.ROOT)) {
            return if (filename.lowercase(Locale.ROOT) in extensionlessTextNames) {
                ZipEntryKind.Document
            } else {
                ZipEntryKind.Other
            }
        }
        return when (ext) {
            in imageExtensions -> ZipEntryKind.Image
            "pdf" -> ZipEntryKind.Pdf
            in videoExtensions -> ZipEntryKind.Video
            in audioExtensions -> ZipEntryKind.Audio
            in documentExtensions -> ZipEntryKind.Document
            else -> ZipEntryKind.Other
        }
    }

    fun mimeTypeForEntry(filename: String): String {
        val ext = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        when (archiveFormatForFilename(filename)) {
            ArchiveFormat.Zip -> return extensionMimeTypes[ext] ?: "application/zip"
            ArchiveFormat.Tar -> return "application/x-tar"
            ArchiveFormat.TarGz,
            ArchiveFormat.Gzip -> return "application/gzip"
            null -> Unit
        }
        if (ext.isNotEmpty() && ext != filename.lowercase(Locale.ROOT)) {
            extensionMimeTypes[ext]?.let {
                return it
            }
            if (ext in documentExtensions) return "text/plain"
        } else if (filename.lowercase(Locale.ROOT) in extensionlessTextNames) {
            return "text/plain"
        }
        return "application/octet-stream"
    }

    fun previewByteLimit(kind: ZipEntryKind): Long =
        when (kind) {
            ZipEntryKind.Document -> MAX_ZIP_TEXT_BYTES
            ZipEntryKind.Image -> MAX_IMAGE_BYTES
            ZipEntryKind.Zip -> MAX_ZIP_BYTES
            ZipEntryKind.Pdf,
            ZipEntryKind.Video,
            ZipEntryKind.Audio,
            ZipEntryKind.Other -> MAX_ZIP_ENTRY_EXTRACT_BYTES
        }

    fun inspect(
        file: File,
        maxEntries: Int = MAX_ZIP_ENTRIES,
        format: ArchiveFormat = ArchiveFormat.Zip,
        checkActive: () -> Unit = {},
        archiveFilename: String = file.name,
    ): ZipInspectResult {
        when (format) {
            ArchiveFormat.Tar ->
                return TarArchiveReader.inspect(
                    file = file,
                    gzip = false,
                    maxEntries = maxEntries,
                    checkActive = checkActive,
                )
            ArchiveFormat.TarGz ->
                return TarArchiveReader.inspect(
                    file = file,
                    gzip = true,
                    maxEntries = maxEntries,
                    checkActive = checkActive,
                )
            ArchiveFormat.Gzip ->
                return TarArchiveReader.inspectGzipFile(
                    file = file,
                    archiveFilename = archiveFilename,
                    maxEntries = maxEntries,
                    checkActive = checkActive,
                )
            ArchiveFormat.Zip -> Unit
        }
        if (!file.isFile || !file.canRead()) return ZipInspectResult.Corrupt
        val scan =
            try {
                scanCentralDirectory(file, maxEntries)
            } catch (_: IOException) {
                return ZipInspectResult.Corrupt
            } catch (_: SecurityException) {
                return ZipInspectResult.Corrupt
            }
        when (scan) {
            CentralDirScan.Corrupt -> return ZipInspectResult.Corrupt
            CentralDirScan.TooManyEntries -> return ZipInspectResult.TooManyEntries
            is CentralDirScan.Parsed -> {
                if (scan.records.isEmpty()) return ZipInspectResult.Empty
                val needsFallback =
                    scan.records.any {
                        (it.gpbf and GPBF_UTF8) == 0 && !isValidStrictUtf8(it.rawName)
                    }
                val archiveCharset = if (needsFallback) gb18030Charset else Charsets.UTF_8
                val charsetName = archiveCharset.name()

                // Keep the last Central Directory record for duplicate zipEntryNames.
                val byZipName = LinkedHashMap<String, ZipArchiveEntry>()
                var unsafeCount = 0
                for ((index, record) in scan.records.withIndex()) {
                    val zipEntryName =
                        if ((record.gpbf and GPBF_UTF8) != 0) {
                            String(record.rawName, Charsets.UTF_8)
                        } else {
                            String(record.rawName, archiveCharset)
                        }
                    if (isDirectoryRecord(zipEntryName, record)) continue
                    val normalized = normalizeZipPath(zipEntryName)
                    if (normalized == null) {
                        unsafeCount++
                        continue
                    }
                    if (isMacOsMetadata(normalized)) continue
                    val lastSlash = normalized.lastIndexOf('/')
                    val directoryPath =
                        if (lastSlash >= 0) normalized.substring(0, lastSlash) else ""
                    val filename =
                        if (lastSlash >= 0) normalized.substring(lastSlash + 1) else normalized
                    if (filename.isEmpty()) continue
                    val isEncrypted =
                        (record.gpbf and GPBF_ENCRYPTED) != 0 ||
                            record.compressionMethod == COMPRESSION_AES
                    val entry =
                        ZipArchiveEntry(
                            index = index,
                            zipEntryName = zipEntryName,
                            normalizedPath = normalized,
                            directoryPath = directoryPath,
                            filename = filename,
                            uncompressedSize = record.uncompressedSize.coerceAtLeast(0L),
                            compressedSize = record.compressedSize.coerceAtLeast(0L),
                            isEncrypted = isEncrypted,
                            compressionMethod = record.compressionMethod,
                            kind = classifyEntry(filename),
                            mimeType = mimeTypeForEntry(filename),
                            crc32 = record.crc32,
                            localHeaderOffset = record.localHeaderOffset,
                        )
                    byZipName[zipEntryName] = entry
                }

                if (byZipName.isEmpty()) {
                    return if (unsafeCount > 0) ZipInspectResult.Corrupt else ZipInspectResult.Empty
                }

                return ZipInspectResult.Ready(
                    buildArchiveIndex(
                        entries = byZipName.values,
                        charsetName = charsetName,
                        format = ArchiveFormat.Zip,
                    ),
                )
            }
        }
    }

    internal fun buildArchiveIndex(
        entries: Collection<ZipArchiveEntry>,
        charsetName: String,
        format: ArchiveFormat,
    ): ZipArchiveIndex {
        val grouped =
            entries
                .groupBy { it.directoryPath }
                .entries
                .sortedWith(
                    compareBy<Map.Entry<String, List<ZipArchiveEntry>>>(
                        { if (it.key.isEmpty()) 0 else 1 },
                        { it.key.lowercase(Locale.ROOT) },
                        { it.key },
                    ),
                )
                .map { (dir, items) ->
                    ZipDirectoryGroup(
                        directoryPath = dir,
                        entries =
                            items.sortedWith(
                                compareBy<ZipArchiveEntry>(
                                    { it.filename.lowercase(Locale.ROOT) },
                                    { it.filename },
                                    { it.index },
                                ),
                            ),
                    )
                }

        val flattened = grouped.flatMap { it.entries }
        var totalBytes = 0L
        var encryptedCount = 0
        for (entry in flattened) {
            totalBytes =
                if (Long.MAX_VALUE - totalBytes < entry.uncompressedSize) Long.MAX_VALUE
                else totalBytes + entry.uncompressedSize
            if (entry.isEncrypted) encryptedCount++
        }
        return ZipArchiveIndex(
            entries = flattened,
            groups = grouped,
            totalUncompressedBytes = totalBytes,
            encryptedCount = encryptedCount,
            charsetName = charsetName,
            format = format,
        )
    }

    fun extractEntryToStream(
        archiveFile: File,
        entry: ZipArchiveEntry,
        maxBytes: Long,
        output: OutputStream,
        checkActive: () -> Unit = {},
        format: ArchiveFormat = ArchiveFormat.Zip,
    ): ZipStreamResult {
        when (format) {
            ArchiveFormat.Tar ->
                return TarArchiveReader.extractEntryToStream(
                    archiveFile = archiveFile,
                    entry = entry,
                    gzip = false,
                    maxBytes = maxBytes,
                    output = output,
                    checkActive = checkActive,
                )
            ArchiveFormat.TarGz ->
                return TarArchiveReader.extractEntryToStream(
                    archiveFile = archiveFile,
                    entry = entry,
                    gzip = true,
                    maxBytes = maxBytes,
                    output = output,
                    checkActive = checkActive,
                )
            ArchiveFormat.Gzip ->
                return TarArchiveReader.extractEntryToStream(
                    archiveFile = archiveFile,
                    entry = entry,
                    gzip = true,
                    maxBytes = maxBytes,
                    output = output,
                    verifyEof = true,
                    checkActive = checkActive,
                )
            ArchiveFormat.Zip -> Unit
        }
        if (entry.isEncrypted) return ZipStreamResult.Encrypted
        if (normalizeZipPath(entry.zipEntryName) == null) return ZipStreamResult.Unsafe
        if (entry.uncompressedSize > maxBytes) return ZipStreamResult.TooLarge
        val isStored = entry.compressionMethod == ZipEntry.STORED
        val isDeflated = entry.compressionMethod == ZipEntry.DEFLATED
        if (!isStored && !isDeflated) return ZipStreamResult.Failed
        return try {
            RandomAccessFile(archiveFile, "r").use { raf ->
                val opened =
                    when (val payload = openValidatedEntryPayload(raf, entry)) {
                        is EntryPayloadOpen.Ready -> payload
                        EntryPayloadOpen.Encrypted -> return ZipStreamResult.Encrypted
                        EntryPayloadOpen.Failed -> return ZipStreamResult.Failed
                    }
                val compressedSize = opened.compressedSize
                raf.seek(opened.dataStart)

                val crc = CRC32()
                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                var totalWritten = 0L
                val inflater = if (opened.isDeflated) Inflater(true) else null
                try {
                    val bounded =
                        BoundedRafInputStream(
                            raf,
                            compressedSize,
                            appendDummyByte = opened.isDeflated,
                        )
                    val stream: InputStream =
                        if (inflater != null) InflaterInputStream(bounded, inflater) else bounded
                    while (true) {
                        checkActive()
                        val read = stream.read(buffer)
                        if (read < 0) break
                        totalWritten += read
                        if (totalWritten > maxBytes) return ZipStreamResult.TooLarge
                        if (
                            opened.isDeflated &&
                                isSuspiciousCompressionRatio(totalWritten, compressedSize)
                        ) {
                            return ZipStreamResult.Unsafe
                        }
                        crc.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                    if (inflater != null && !inflater.finished()) return ZipStreamResult.Failed
                } finally {
                    inflater?.end()
                }
                if (totalWritten != entry.uncompressedSize) return ZipStreamResult.Failed
                if (crc.value != entry.crc32) return ZipStreamResult.Failed
                ZipStreamResult.Ready(totalWritten)
            }
        } catch (_: ZipException) {
            ZipStreamResult.Failed
        } catch (_: IOException) {
            ZipStreamResult.Failed
        } catch (_: SecurityException) {
            ZipStreamResult.Failed
        } catch (_: IllegalArgumentException) {
            ZipStreamResult.Failed
        }
    }

    fun extractEntryToFile(
        archiveFile: File,
        entry: ZipArchiveEntry,
        targetDir: File,
        maxBytes: Long = previewByteLimit(entry.kind),
        checkActive: () -> Unit = {},
        format: ArchiveFormat = ArchiveFormat.Zip,
    ): ZipExtractResult {
        if (entry.isEncrypted) return ZipExtractResult.Encrypted
        val validPath =
            if (format == ArchiveFormat.Zip) normalizeZipPath(entry.zipEntryName) != null
            else TarArchiveReader.normalizeTarPath(entry.zipEntryName) != null
        if (!validPath) return ZipExtractResult.Unsafe
        if (entry.uncompressedSize > maxBytes) return ZipExtractResult.TooLarge
        if (!targetDir.exists() && !targetDir.mkdirs()) return ZipExtractResult.Failed
        val safeExtension = safeDiskExtension(entry.filename)
        val outFile = File(targetDir, "entry-${entry.index}$safeExtension")
        val canonicalDir =
            try {
                targetDir.canonicalFile
            } catch (_: IOException) {
                return ZipExtractResult.Failed
            }
        val canonicalOut =
            try {
                outFile.canonicalFile
            } catch (_: IOException) {
                return ZipExtractResult.Failed
            }
        if (canonicalOut.parentFile != canonicalDir) return ZipExtractResult.Unsafe
        val tempFile =
            try {
                File.createTempFile("entry-${entry.index}-", ".tmp", canonicalDir)
            } catch (_: IOException) {
                return ZipExtractResult.Failed
            }
        val result =
            try {
                tempFile.outputStream().use { stream ->
                    extractEntryToStream(
                        archiveFile = archiveFile,
                        entry = entry,
                        maxBytes = maxBytes,
                        output = stream,
                        checkActive = checkActive,
                        format = format,
                    )
                }
            } catch (error: Throwable) {
                tempFile.delete()
                throw error
            }
        return when (result) {
            is ZipStreamResult.Ready -> {
                if (tempFile.renameTo(outFile)) {
                    ZipExtractResult.Ready(outFile)
                } else {
                    tempFile.delete()
                    ZipExtractResult.Failed
                }
            }
            ZipStreamResult.TooLarge -> {
                tempFile.delete()
                ZipExtractResult.TooLarge
            }
            ZipStreamResult.Unsafe -> {
                tempFile.delete()
                ZipExtractResult.Unsafe
            }
            ZipStreamResult.Encrypted -> {
                tempFile.delete()
                ZipExtractResult.Encrypted
            }
            ZipStreamResult.Failed -> {
                tempFile.delete()
                ZipExtractResult.Failed
            }
        }
    }

    fun extractEntryToText(
        archiveFile: File,
        entry: ZipArchiveEntry,
        maxBytes: Long = MAX_ZIP_TEXT_BYTES,
        checkActive: () -> Unit = {},
        format: ArchiveFormat = ArchiveFormat.Zip,
    ): ZipTextExtractResult {
        require(maxBytes in 1..(Int.MAX_VALUE - 1).toLong())
        if (entry.uncompressedSize > maxBytes) {
            return when (format) {
                ArchiveFormat.Zip ->
                    extractEntryTextPrefix(archiveFile, entry, maxBytes, checkActive)
                ArchiveFormat.Tar ->
                    TarArchiveReader.extractEntryTextPrefix(
                        archiveFile = archiveFile,
                        entry = entry,
                        gzip = false,
                        maxBytes = maxBytes,
                        checkActive = checkActive,
                    )
                ArchiveFormat.TarGz,
                ArchiveFormat.Gzip ->
                    TarArchiveReader.extractEntryTextPrefix(
                        archiveFile = archiveFile,
                        entry = entry,
                        gzip = true,
                        maxBytes = maxBytes,
                        checkActive = checkActive,
                    )
            }
        }
        val output = ByteArrayOutputStream()
        return when (
            extractEntryToStream(
                archiveFile = archiveFile,
                entry = entry,
                maxBytes = maxBytes,
                output = output,
                checkActive = checkActive,
                format = format,
            )
        ) {
            is ZipStreamResult.Ready -> {
                val bytes = output.toByteArray()
                val text =
                    decodeBoundedUtf8Text(bytes, truncated = false)
                        ?: return ZipTextExtractResult.Binary
                ZipTextExtractResult.Ready(text = text)
            }
            ZipStreamResult.TooLarge -> ZipTextExtractResult.TooLarge
            ZipStreamResult.Unsafe -> ZipTextExtractResult.Unsafe
            ZipStreamResult.Encrypted -> ZipTextExtractResult.Encrypted
            ZipStreamResult.Failed -> ZipTextExtractResult.Failed
        }
    }

    private sealed interface EntryPayloadOpen {
        data class Ready(val dataStart: Long, val compressedSize: Long, val isDeflated: Boolean) :
            EntryPayloadOpen

        data object Encrypted : EntryPayloadOpen

        data object Failed : EntryPayloadOpen
    }

    private fun openValidatedEntryPayload(
        raf: RandomAccessFile,
        entry: ZipArchiveEntry,
    ): EntryPayloadOpen {
        val isStored = entry.compressionMethod == ZipEntry.STORED
        val isDeflated = entry.compressionMethod == ZipEntry.DEFLATED
        if (!isStored && !isDeflated) return EntryPayloadOpen.Failed
        val fileLength = raf.length()
        val lfhOffset = entry.localHeaderOffset
        if (lfhOffset < 0L || lfhOffset + LOCAL_HEADER_FIXED_SIZE > fileLength) {
            return EntryPayloadOpen.Failed
        }
        val lfh = ByteArray(LOCAL_HEADER_FIXED_SIZE)
        raf.seek(lfhOffset)
        raf.readFully(lfh)
        val lfhBuf = ByteBuffer.wrap(lfh).order(ByteOrder.LITTLE_ENDIAN)
        if (lfhBuf.getInt(0) != LOCAL_HEADER_SIGNATURE) return EntryPayloadOpen.Failed
        val lfhGpbf = lfhBuf.getShort(6).toInt() and 0xFFFF
        if ((lfhGpbf and GPBF_ENCRYPTED) != 0) return EntryPayloadOpen.Encrypted
        val lfhMethod = lfhBuf.getShort(8).toInt() and 0xFFFF
        if (lfhMethod == COMPRESSION_AES) return EntryPayloadOpen.Encrypted
        if (lfhMethod != entry.compressionMethod) return EntryPayloadOpen.Failed
        val lfhNameLen = lfhBuf.getShort(26).toInt() and 0xFFFF
        val lfhExtraLen = lfhBuf.getShort(28).toInt() and 0xFFFF
        val dataStart = lfhOffset + LOCAL_HEADER_FIXED_SIZE + lfhNameLen + lfhExtraLen
        val compressedSize = entry.compressedSize
        if (isStored && compressedSize != entry.uncompressedSize) {
            return EntryPayloadOpen.Failed
        }
        if (
            compressedSize < 0L || dataStart > fileLength || compressedSize > fileLength - dataStart
        ) {
            return EntryPayloadOpen.Failed
        }
        return EntryPayloadOpen.Ready(
            dataStart = dataStart,
            compressedSize = compressedSize,
            isDeflated = isDeflated,
        )
    }

    private fun extractEntryTextPrefix(
        archiveFile: File,
        entry: ZipArchiveEntry,
        maxBytes: Long,
        checkActive: () -> Unit,
    ): ZipTextExtractResult {
        if (entry.isEncrypted) return ZipTextExtractResult.Encrypted
        if (normalizeZipPath(entry.zipEntryName) == null) return ZipTextExtractResult.Unsafe
        val probeLimit = maxBytes + 1L
        return try {
            RandomAccessFile(archiveFile, "r").use { raf ->
                val opened =
                    when (val payload = openValidatedEntryPayload(raf, entry)) {
                        is EntryPayloadOpen.Ready -> payload
                        EntryPayloadOpen.Encrypted -> return ZipTextExtractResult.Encrypted
                        EntryPayloadOpen.Failed -> return ZipTextExtractResult.Failed
                    }
                raf.seek(opened.dataStart)
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                var kept = 0L
                var totalRead = 0L
                val compressedLimit =
                    if (opened.isDeflated) {
                        minOf(opened.compressedSize, ZIP_TEXT_PREFIX_MAX_COMPRESSED_BYTES)
                    } else {
                        minOf(opened.compressedSize, probeLimit)
                    }
                val inflater = if (opened.isDeflated) Inflater(true) else null
                try {
                    val bounded =
                        BoundedRafInputStream(
                            raf,
                            compressedLimit,
                            appendDummyByte = opened.isDeflated,
                        )
                    val stream: InputStream =
                        if (inflater != null) InflaterInputStream(bounded, inflater) else bounded
                    while (totalRead < probeLimit) {
                        checkActive()
                        val toRead = minOf(buffer.size.toLong(), probeLimit - totalRead).toInt()
                        val read = stream.read(buffer, 0, toRead)
                        if (read < 0) break
                        if (read > 0) {
                            val keep = minOf(read.toLong(), maxBytes - kept).toInt()
                            if (keep > 0) {
                                output.write(buffer, 0, keep)
                                kept += keep
                            }
                            totalRead += read
                        }
                    }
                } finally {
                    inflater?.end()
                }
                if (totalRead <= maxBytes) return ZipTextExtractResult.Failed
                val bytes = output.toByteArray()
                val text =
                    decodeBoundedUtf8Text(bytes, truncated = true)
                        ?: return ZipTextExtractResult.Binary
                ZipTextExtractResult.Ready(
                    text = text,
                    truncated = true,
                    previewBytes = bytes.size.toLong(),
                    totalBytes = entry.uncompressedSize,
                )
            }
        } catch (_: ZipException) {
            ZipTextExtractResult.Failed
        } catch (_: IOException) {
            ZipTextExtractResult.Failed
        } catch (_: SecurityException) {
            ZipTextExtractResult.Failed
        } catch (_: IllegalArgumentException) {
            ZipTextExtractResult.Failed
        }
    }

    internal fun normalizeZipPath(rawName: String): String? {
        if (rawName.isEmpty()) return null
        for (ch in rawName) {
            if (ch.code < 0x20 || ch.code == 0x7F) return null
        }
        val unified = rawName.replace('\\', '/')
        if (unified.startsWith("/") || windowsDrivePrefix.containsMatchIn(unified)) return null
        val rawSegments = unified.split('/')
        val cleanSegments = ArrayList<String>(rawSegments.size)
        for (segment in rawSegments) {
            if (segment.isEmpty()) continue
            if (segment == "." || segment == "..") return null
            cleanSegments.add(segment)
        }
        if (cleanSegments.isEmpty()) return null
        return cleanSegments.joinToString("/")
    }

    internal fun safeDiskExtension(filename: String): String {
        val ext = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isEmpty() || ext == filename.lowercase(Locale.ROOT)) return ""
        val sanitized = ext.filter { it in 'a'..'z' || it in '0'..'9' }.take(10)
        return if (sanitized.isEmpty()) "" else ".$sanitized"
    }

    private fun isSuspiciousCompressionRatio(totalWritten: Long, compressedSize: Long): Boolean {
        if (compressedSize <= 0L) {
            return totalWritten > ZIP_UNKNOWN_COMPRESSED_DEFLATE_LIMIT_BYTES
        }
        return totalWritten > ZIP_RATIO_CHECK_THRESHOLD_BYTES &&
            totalWritten / compressedSize > MAX_ZIP_COMPRESSION_RATIO
    }

    private fun isDirectoryRecord(zipEntryName: String, record: CentralDirRecord): Boolean {
        if (zipEntryName.endsWith("/") || zipEntryName.endsWith("\\")) return true
        // DOS directory attribute (0x10) with zero payload
        return (record.externalAttrs and 0x10L) != 0L && record.uncompressedSize == 0L
    }

    internal fun isMacOsMetadata(normalizedPath: String): Boolean {
        if (normalizedPath == "__MACOSX" || normalizedPath.startsWith("__MACOSX/")) return true
        val filename = normalizedPath.substringAfterLast('/')
        return filename == ".DS_Store" || (filename.startsWith("._") && filename.length > 2)
    }

    internal fun isValidStrictUtf8(bytes: ByteArray): Boolean =
        try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
            true
        } catch (_: CharacterCodingException) {
            false
        }

    private class BoundedRafInputStream(
        private val raf: RandomAccessFile,
        private var remaining: Long,
        private var appendDummyByte: Boolean,
    ) : InputStream() {
        override fun read(): Int {
            val single = ByteArray(1)
            val count = read(single, 0, 1)
            return if (count < 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0L) {
                if (appendDummyByte) {
                    appendDummyByte = false
                    b[off] = 0
                    return 1
                }
                return -1
            }
            val toRead = minOf(len.toLong(), remaining).toInt()
            val count = raf.read(b, off, toRead)
            if (count > 0) {
                remaining -= count
                return count
            }
            remaining = 0L
            return -1
        }
    }

    private data class CentralDirRecord(
        val gpbf: Int,
        val compressionMethod: Int,
        val crc32: Long,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val externalAttrs: Long,
        val localHeaderOffset: Long,
        val rawName: ByteArray,
    )

    private data class Zip64ExtraValues(
        val uncompressedSize: Long,
        val compressedSize: Long,
        val localHeaderOffset: Long,
    )

    private sealed interface CentralDirScan {
        data class Parsed(val records: List<CentralDirRecord>) : CentralDirScan

        data object TooManyEntries : CentralDirScan

        data object Corrupt : CentralDirScan
    }

    private fun scanCentralDirectory(file: File, maxEntries: Int): CentralDirScan {
        RandomAccessFile(file, "r").use { raf ->
            val fileLength = raf.length()
            if (fileLength < EOCD_MIN_SIZE) return CentralDirScan.Corrupt
            val searchLen = minOf(fileLength, (EOCD_MIN_SIZE + EOCD_MAX_COMMENT).toLong()).toInt()
            val tailStart = fileLength - searchLen
            val tail = ByteArray(searchLen)
            raf.seek(tailStart)
            raf.readFully(tail)
            val tailBuf = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)

            var eocdPosInTail = -1
            for (pos in searchLen - EOCD_MIN_SIZE downTo 0) {
                if (tailBuf.getInt(pos) == EOCD_SIGNATURE) {
                    val commentLen = tailBuf.getShort(pos + 20).toInt() and 0xFFFF
                    if (pos + EOCD_MIN_SIZE + commentLen == searchLen) {
                        eocdPosInTail = pos
                        break
                    }
                }
            }
            if (eocdPosInTail < 0) return CentralDirScan.Corrupt

            val eocdFileOffset = tailStart + eocdPosInTail
            val diskNumber = tailBuf.getShort(eocdPosInTail + 4).toInt() and 0xFFFF
            val cdDisk = tailBuf.getShort(eocdPosInTail + 6).toInt() and 0xFFFF
            if (
                (diskNumber != 0 && diskNumber != UINT16_MAX) ||
                    (cdDisk != 0 && cdDisk != UINT16_MAX)
            ) {
                return CentralDirScan.Corrupt
            }
            var totalEntries = (tailBuf.getShort(eocdPosInTail + 10).toInt() and 0xFFFF).toLong()
            var cdSize = tailBuf.getInt(eocdPosInTail + 12).toLong() and 0xFFFFFFFFL
            var cdOffset = tailBuf.getInt(eocdPosInTail + 16).toLong() and 0xFFFFFFFFL

            if (
                diskNumber == UINT16_MAX ||
                    cdDisk == UINT16_MAX ||
                    totalEntries == UINT16_MAX.toLong() ||
                    cdSize == UINT32_MAX ||
                    cdOffset == UINT32_MAX
            ) {
                val locatorOffset = eocdFileOffset - ZIP64_LOCATOR_SIZE
                if (locatorOffset < 0) return CentralDirScan.Corrupt
                val locator = ByteArray(ZIP64_LOCATOR_SIZE)
                raf.seek(locatorOffset)
                raf.readFully(locator)
                val locBuf = ByteBuffer.wrap(locator).order(ByteOrder.LITTLE_ENDIAN)
                if (locBuf.getInt(0) != ZIP64_LOCATOR_SIGNATURE) return CentralDirScan.Corrupt
                val zip64EocdOffset = locBuf.getLong(8)
                if (zip64EocdOffset < 0 || zip64EocdOffset + ZIP64_EOCD_MIN_SIZE > fileLength) {
                    return CentralDirScan.Corrupt
                }
                val zip64Eocd = ByteArray(ZIP64_EOCD_MIN_SIZE)
                raf.seek(zip64EocdOffset)
                raf.readFully(zip64Eocd)
                val z64Buf = ByteBuffer.wrap(zip64Eocd).order(ByteOrder.LITTLE_ENDIAN)
                if (z64Buf.getInt(0) != ZIP64_EOCD_SIGNATURE) return CentralDirScan.Corrupt
                if (z64Buf.getInt(16) != 0 || z64Buf.getInt(20) != 0) {
                    return CentralDirScan.Corrupt
                }
                totalEntries = z64Buf.getLong(32)
                cdSize = z64Buf.getLong(40)
                cdOffset = z64Buf.getLong(48)
            }

            if (totalEntries < 0 || cdSize < 0 || cdOffset < 0 || cdOffset + cdSize > fileLength) {
                return CentralDirScan.Corrupt
            }
            if (totalEntries > maxEntries.toLong()) return CentralDirScan.TooManyEntries
            if (cdSize > MAX_ZIP_CENTRAL_DIRECTORY_BYTES) return CentralDirScan.Corrupt
            if (totalEntries == 0L) return CentralDirScan.Parsed(emptyList())

            val cdBytes = ByteArray(cdSize.toInt())
            raf.seek(cdOffset)
            raf.readFully(cdBytes)
            val cdBuf = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
            val records = ArrayList<CentralDirRecord>(totalEntries.toInt())
            var cursor = 0
            for (i in 0 until totalEntries.toInt()) {
                if (cursor + CENTRAL_DIR_FIXED_SIZE > cdBytes.size) return CentralDirScan.Corrupt
                if (cdBuf.getInt(cursor) != CENTRAL_DIR_SIGNATURE) return CentralDirScan.Corrupt
                val gpbf = cdBuf.getShort(cursor + 8).toInt() and 0xFFFF
                val method = cdBuf.getShort(cursor + 10).toInt() and 0xFFFF
                val crc32 = cdBuf.getInt(cursor + 16).toLong() and 0xFFFFFFFFL
                var compressedSize = cdBuf.getInt(cursor + 20).toLong() and 0xFFFFFFFFL
                var uncompressedSize = cdBuf.getInt(cursor + 24).toLong() and 0xFFFFFFFFL
                val nameLen = cdBuf.getShort(cursor + 28).toInt() and 0xFFFF
                val extraLen = cdBuf.getShort(cursor + 30).toInt() and 0xFFFF
                val commentLen = cdBuf.getShort(cursor + 32).toInt() and 0xFFFF
                val externalAttrs = cdBuf.getInt(cursor + 38).toLong() and 0xFFFFFFFFL
                var localHeaderOffset = cdBuf.getInt(cursor + 42).toLong() and 0xFFFFFFFFL
                val nameStart = cursor + CENTRAL_DIR_FIXED_SIZE
                val extraStart = nameStart + nameLen
                val nextCursor = extraStart + extraLen + commentLen
                if (nextCursor > cdBytes.size) return CentralDirScan.Corrupt
                val rawName = cdBytes.copyOfRange(nameStart, extraStart)

                if (
                    uncompressedSize == UINT32_MAX ||
                        compressedSize == UINT32_MAX ||
                        localHeaderOffset == UINT32_MAX
                ) {
                    val zip64 =
                        parseZip64Extra(
                            cdBytes = cdBytes,
                            extraStart = extraStart,
                            extraLen = extraLen,
                            needUncompressed = uncompressedSize == UINT32_MAX,
                            needCompressed = compressedSize == UINT32_MAX,
                            needOffset = localHeaderOffset == UINT32_MAX,
                        ) ?: return CentralDirScan.Corrupt
                    if (uncompressedSize == UINT32_MAX) uncompressedSize = zip64.uncompressedSize
                    if (compressedSize == UINT32_MAX) compressedSize = zip64.compressedSize
                    if (localHeaderOffset == UINT32_MAX) localHeaderOffset = zip64.localHeaderOffset
                }
                if (
                    uncompressedSize < 0L ||
                        compressedSize < 0L ||
                        localHeaderOffset < 0L ||
                        localHeaderOffset + LOCAL_HEADER_FIXED_SIZE > fileLength
                ) {
                    return CentralDirScan.Corrupt
                }

                records.add(
                    CentralDirRecord(
                        gpbf = gpbf,
                        compressionMethod = method,
                        crc32 = crc32,
                        compressedSize = compressedSize,
                        uncompressedSize = uncompressedSize,
                        externalAttrs = externalAttrs,
                        localHeaderOffset = localHeaderOffset,
                        rawName = rawName,
                    ),
                )
                cursor = nextCursor
            }
            if (records.isNotEmpty()) {
                val sigBytes = ByteArray(4)
                raf.seek(records.first().localHeaderOffset)
                raf.readFully(sigBytes)
                val sig = ByteBuffer.wrap(sigBytes).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
                if (sig != LOCAL_HEADER_SIGNATURE) return CentralDirScan.Corrupt
            }
            return CentralDirScan.Parsed(records)
        }
    }

    private fun parseZip64Extra(
        cdBytes: ByteArray,
        extraStart: Int,
        extraLen: Int,
        needUncompressed: Boolean,
        needCompressed: Boolean,
        needOffset: Boolean,
    ): Zip64ExtraValues? {
        val buf = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = extraStart
        val end = extraStart + extraLen
        while (pos + 4 <= end) {
            val headerId = buf.getShort(pos).toInt() and 0xFFFF
            val dataSize = buf.getShort(pos + 2).toInt() and 0xFFFF
            val dataStart = pos + 4
            if (dataStart + dataSize > end) return null
            if (headerId == ZIP64_EXTRA_HEADER_ID) {
                var fieldPos = dataStart
                var uncompressed = 0L
                var compressed = 0L
                var offset = 0L
                if (needUncompressed) {
                    if (fieldPos + 8 > dataStart + dataSize) return null
                    uncompressed = buf.getLong(fieldPos)
                    fieldPos += 8
                }
                if (needCompressed) {
                    if (fieldPos + 8 > dataStart + dataSize) return null
                    compressed = buf.getLong(fieldPos)
                    fieldPos += 8
                }
                if (needOffset) {
                    if (fieldPos + 8 > dataStart + dataSize) return null
                    offset = buf.getLong(fieldPos)
                }
                return Zip64ExtraValues(uncompressed, compressed, offset)
            }
            pos = dataStart + dataSize
        }
        return null
    }
}
