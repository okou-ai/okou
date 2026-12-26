package ai.okou.android.artifacts

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

const val MAX_TAR_UNCOMPRESSED_STREAM_BYTES = 128L * 1024 * 1024

private const val TAR_BLOCK_SIZE = 512
private const val TAR_NAME_OFFSET = 0
private const val TAR_NAME_LENGTH = 100
private const val TAR_SIZE_OFFSET = 124
private const val TAR_SIZE_LENGTH = 12
private const val TAR_CHECKSUM_OFFSET = 148
private const val TAR_CHECKSUM_LENGTH = 8
private const val TAR_TYPEFLAG_OFFSET = 156
private const val TAR_MAGIC_OFFSET = 257
private const val TAR_PREFIX_OFFSET = 345
private const val TAR_PREFIX_LENGTH = 155

private const val TYPE_REGULAR_OLD: Byte = 0
private const val TYPE_REGULAR: Byte = '0'.code.toByte()
private const val TYPE_HARDLINK: Byte = '1'.code.toByte()
private const val TYPE_SYMLINK: Byte = '2'.code.toByte()
private const val TYPE_CHAR_DEVICE: Byte = '3'.code.toByte()
private const val TYPE_BLOCK_DEVICE: Byte = '4'.code.toByte()
private const val TYPE_DIRECTORY: Byte = '5'.code.toByte()
private const val TYPE_FIFO: Byte = '6'.code.toByte()
private const val TYPE_CONTIGUOUS: Byte = '7'.code.toByte()
private const val TYPE_GNU_LONGNAME: Byte = 'L'.code.toByte()
private const val TYPE_GNU_LONGLINK: Byte = 'K'.code.toByte()
private const val TYPE_PAX_HEADER: Byte = 'x'.code.toByte()
private const val TYPE_PAX_GLOBAL_HEADER: Byte = 'g'.code.toByte()
private const val TYPE_SOLARIS_PAX_HEADER: Byte = 'X'.code.toByte()

private const val MAX_TAR_HEADER_PAYLOAD_BYTES = 64L * 1024
private const val MAX_TAR_BOMB_RATIO = 100L
private const val STREAM_BUFFER_SIZE = 16 * 1024
private const val GZIP_MAGIC_0 = 0x1F
private const val GZIP_MAGIC_1 = 0x8B
private const val GZIP_CM_DEFLATE = 0x08
private const val GZIP_FLAG_FEXTRA = 0x04
private const val GZIP_FLAG_FNAME = 0x08
private const val MAX_GZIP_FNAME_BYTES = 1024

internal object TarArchiveReader {
    private val ustarMagic =
        byteArrayOf(
            'u'.code.toByte(),
            's'.code.toByte(),
            't'.code.toByte(),
            'a'.code.toByte(),
            'r'.code.toByte(),
            0,
        )

    private class TarStreamOversizedException : IOException()

    private class TarStreamUnsafeException : IOException()

    private class TarEntryRecord(
        val rawName: ByteArray?,
        val utf8Name: String?,
        val uncompressedSize: Long,
        val dataOffset: Long,
    )

    private interface TarHeaderSource {
        val currentOffset: Long

        fun readHeaderBlock(buffer: ByteArray): Int

        fun readExactBytes(count: Int): ByteArray?

        fun skipBytesFully(count: Long): Boolean
    }

    fun inspect(
        file: File,
        gzip: Boolean,
        maxEntries: Int = MAX_ZIP_ENTRIES,
        maxUncompressedStreamBytes: Long = MAX_TAR_UNCOMPRESSED_STREAM_BYTES,
        checkActive: () -> Unit = {},
    ): ZipInspectResult {
        if (!file.isFile || !file.canRead()) return ZipInspectResult.Corrupt
        val fileLength = file.length()
        if (fileLength <= 0L) return ZipInspectResult.Corrupt
        if (gzip && !hasGzipMagic(file)) {
            val plainResult =
                inspect(
                    file = file,
                    gzip = false,
                    maxEntries = maxEntries,
                    maxUncompressedStreamBytes = maxUncompressedStreamBytes,
                    checkActive = checkActive,
                )
            return when (plainResult) {
                is ZipInspectResult.Ready,
                ZipInspectResult.TooManyEntries,
                ZipInspectResult.Oversized,
                ZipInspectResult.Unsafe -> plainResult
                ZipInspectResult.Empty,
                ZipInspectResult.Corrupt -> ZipInspectResult.Corrupt
            }
        }
        val format = if (gzip) ArchiveFormat.TarGz else ArchiveFormat.Tar
        val result =
            try {
                if (gzip) {
                    inspectGzipTar(
                        file = file,
                        fileLength = fileLength,
                        maxEntries = maxEntries,
                        maxUncompressedStreamBytes = maxUncompressedStreamBytes,
                        checkActive = checkActive,
                    )
                } else {
                    inspectPlainTar(
                        file = file,
                        fileLength = fileLength,
                        maxEntries = maxEntries,
                        checkActive = checkActive,
                    )
                }
            } catch (_: TarStreamUnsafeException) {
                ZipInspectResult.Unsafe
            } catch (_: TarStreamOversizedException) {
                ZipInspectResult.Oversized
            } catch (_: ZipException) {
                ZipInspectResult.Corrupt
            } catch (_: EOFException) {
                ZipInspectResult.Corrupt
            } catch (_: IOException) {
                ZipInspectResult.Corrupt
            } catch (_: SecurityException) {
                ZipInspectResult.Corrupt
            } catch (_: IllegalArgumentException) {
                ZipInspectResult.Corrupt
            }
        return if (result is ZipInspectResult.Ready) {
            ZipInspectResult.Ready(result.index.copy(format = format))
        } else {
            result
        }
    }

    fun inspectGzipFile(
        file: File,
        archiveFilename: String,
        maxEntries: Int = MAX_ZIP_ENTRIES,
        maxUncompressedStreamBytes: Long = MAX_TAR_UNCOMPRESSED_STREAM_BYTES,
        checkActive: () -> Unit = {},
    ): ZipInspectResult {
        if (!file.isFile || !file.canRead()) return ZipInspectResult.Corrupt
        val fileLength = file.length()
        if (fileLength <= 0L || !hasGzipMagic(file)) return ZipInspectResult.Corrupt
        var looksLikeTar = false
        val totalUncompressedBytes =
            try {
                FileInputStream(file).use { raw ->
                    val buffered = BufferedInputStream(raw, STREAM_BUFFER_SIZE)
                    val counting = AvailableCountingInputStream(buffered)
                    GZIPInputStream(counting, STREAM_BUFFER_SIZE).use { gzipStream ->
                        val bounded =
                            BoundedTarInputStream(
                                delegate = gzipStream,
                                countingSource = counting,
                                maxUncompressedBytes = maxUncompressedStreamBytes,
                                checkActive = checkActive,
                            )
                        val firstBlock = ByteArray(TAR_BLOCK_SIZE)
                        var firstRead = 0
                        while (firstRead < TAR_BLOCK_SIZE) {
                            checkActive()
                            val read =
                                bounded.read(firstBlock, firstRead, TAR_BLOCK_SIZE - firstRead)
                            if (read < 0) break
                            firstRead += read
                        }
                        if (
                            firstRead == TAR_BLOCK_SIZE &&
                                !isAllZeroBlock(firstBlock) &&
                                isValidHeaderChecksum(firstBlock)
                        ) {
                            looksLikeTar = true
                            0L
                        } else {
                            var total = firstRead.toLong()
                            val discard = ByteArray(STREAM_BUFFER_SIZE)
                            while (true) {
                                checkActive()
                                val read = bounded.read(discard)
                                if (read < 0) break
                                total += read
                            }
                            total
                        }
                    }
                }
            } catch (_: TarStreamUnsafeException) {
                return ZipInspectResult.Unsafe
            } catch (_: TarStreamOversizedException) {
                return ZipInspectResult.Oversized
            } catch (_: ZipException) {
                return ZipInspectResult.Corrupt
            } catch (_: EOFException) {
                return ZipInspectResult.Corrupt
            } catch (_: IOException) {
                return ZipInspectResult.Corrupt
            } catch (_: SecurityException) {
                return ZipInspectResult.Corrupt
            } catch (_: IllegalArgumentException) {
                return ZipInspectResult.Corrupt
            }
        if (looksLikeTar) {
            val tarResult =
                inspect(
                    file = file,
                    gzip = true,
                    maxEntries = maxEntries,
                    maxUncompressedStreamBytes = maxUncompressedStreamBytes,
                    checkActive = checkActive,
                )
            if (tarResult !is ZipInspectResult.Corrupt && tarResult !is ZipInspectResult.Empty) {
                return tarResult
            }
            return inspectSingleGzipStream(
                file = file,
                fileLength = fileLength,
                archiveFilename = archiveFilename,
                maxUncompressedStreamBytes = maxUncompressedStreamBytes,
                checkActive = checkActive,
            )
        }
        return buildSingleGzipIndex(
            file = file,
            fileLength = fileLength,
            archiveFilename = archiveFilename,
            totalUncompressedBytes = totalUncompressedBytes,
        )
    }

    fun extractEntryToStream(
        archiveFile: File,
        entry: ZipArchiveEntry,
        gzip: Boolean,
        maxBytes: Long,
        output: OutputStream,
        maxUncompressedStreamBytes: Long = MAX_TAR_UNCOMPRESSED_STREAM_BYTES,
        verifyEof: Boolean = false,
        checkActive: () -> Unit = {},
    ): ZipStreamResult {
        if (entry.isEncrypted) return ZipStreamResult.Encrypted
        if (normalizeTarPath(entry.zipEntryName) == null) return ZipStreamResult.Unsafe
        if (entry.uncompressedSize < 0L || entry.localHeaderOffset < 0L) {
            return ZipStreamResult.Failed
        }
        if (entry.uncompressedSize > maxBytes) return ZipStreamResult.TooLarge
        if (!archiveFile.isFile || !archiveFile.canRead()) return ZipStreamResult.Failed
        if (gzip && !hasGzipMagic(archiveFile)) return ZipStreamResult.Failed
        return try {
            if (gzip) {
                extractFromGzipTar(
                    archiveFile = archiveFile,
                    entry = entry,
                    maxUncompressedStreamBytes = maxUncompressedStreamBytes,
                    output = output,
                    verifyEof = verifyEof,
                    checkActive = checkActive,
                )
            } else {
                extractFromPlainTar(
                    archiveFile = archiveFile,
                    entry = entry,
                    output = output,
                    checkActive = checkActive,
                )
            }
        } catch (_: TarStreamUnsafeException) {
            ZipStreamResult.Unsafe
        } catch (_: TarStreamOversizedException) {
            ZipStreamResult.TooLarge
        } catch (_: ZipException) {
            ZipStreamResult.Failed
        } catch (_: EOFException) {
            ZipStreamResult.Failed
        } catch (_: IOException) {
            ZipStreamResult.Failed
        } catch (_: SecurityException) {
            ZipStreamResult.Failed
        } catch (_: IllegalArgumentException) {
            ZipStreamResult.Failed
        }
    }

    fun extractEntryTextPrefix(
        archiveFile: File,
        entry: ZipArchiveEntry,
        gzip: Boolean,
        maxBytes: Long,
        maxUncompressedStreamBytes: Long = MAX_TAR_UNCOMPRESSED_STREAM_BYTES,
        checkActive: () -> Unit = {},
    ): ZipTextExtractResult {
        require(maxBytes in 1..(Int.MAX_VALUE - 1).toLong())
        if (entry.isEncrypted) return ZipTextExtractResult.Encrypted
        if (normalizeTarPath(entry.zipEntryName) == null) return ZipTextExtractResult.Unsafe
        if (entry.uncompressedSize <= maxBytes || entry.localHeaderOffset < 0L) {
            return ZipTextExtractResult.Failed
        }
        if (!archiveFile.isFile || !archiveFile.canRead()) return ZipTextExtractResult.Failed
        if (gzip && !hasGzipMagic(archiveFile)) return ZipTextExtractResult.Failed
        return try {
            if (gzip) {
                extractTextPrefixFromGzipTar(
                    archiveFile = archiveFile,
                    entry = entry,
                    maxBytes = maxBytes,
                    maxUncompressedStreamBytes = maxUncompressedStreamBytes,
                    checkActive = checkActive,
                )
            } else {
                extractTextPrefixFromPlainTar(
                    archiveFile = archiveFile,
                    entry = entry,
                    maxBytes = maxBytes,
                    checkActive = checkActive,
                )
            }
        } catch (_: TarStreamUnsafeException) {
            ZipTextExtractResult.Unsafe
        } catch (_: TarStreamOversizedException) {
            ZipTextExtractResult.TooLarge
        } catch (_: ZipException) {
            ZipTextExtractResult.Failed
        } catch (_: EOFException) {
            ZipTextExtractResult.Failed
        } catch (_: IOException) {
            ZipTextExtractResult.Failed
        } catch (_: SecurityException) {
            ZipTextExtractResult.Failed
        } catch (_: IllegalArgumentException) {
            ZipTextExtractResult.Failed
        }
    }

    internal fun normalizeTarPath(rawName: String): String? {
        if (rawName.isEmpty()) return null
        for (ch in rawName) {
            if (ch.code < 0x20 || ch.code == 0x7F) return null
        }
        var unified = rawName.replace('\\', '/')
        while (unified.startsWith("./")) {
            unified = unified.removePrefix("./")
        }
        if (unified.isEmpty() || unified == ".") return null
        return ZipArchiveReader.normalizeZipPath(unified)
    }

    private fun inspectPlainTar(
        file: File,
        fileLength: Long,
        maxEntries: Int,
        checkActive: () -> Unit,
    ): ZipInspectResult =
        RandomAccessFile(file, "r").use { raf ->
            val source = RafTarSource(raf, fileLength, checkActive)
            scanTarStream(
                source = source,
                compressedFileLength = fileLength,
                maxEntries = maxEntries,
                maxUncompressedStreamBytes = fileLength,
                isGzip = false,
                checkActive = checkActive,
            )
        }

    private fun inspectGzipTar(
        file: File,
        fileLength: Long,
        maxEntries: Int,
        maxUncompressedStreamBytes: Long,
        checkActive: () -> Unit,
    ): ZipInspectResult =
        FileInputStream(file).use { raw ->
            val buffered = BufferedInputStream(raw, STREAM_BUFFER_SIZE)
            val counting = AvailableCountingInputStream(buffered)
            GZIPInputStream(counting, STREAM_BUFFER_SIZE).use { gzipStream ->
                val bounded =
                    BoundedTarInputStream(
                        delegate = gzipStream,
                        countingSource = counting,
                        maxUncompressedBytes = maxUncompressedStreamBytes,
                        checkActive = checkActive,
                    )
                val source = StreamTarSource(bounded, checkActive)
                val result =
                    scanTarStream(
                        source = source,
                        compressedFileLength = fileLength,
                        maxEntries = maxEntries,
                        maxUncompressedStreamBytes = maxUncompressedStreamBytes,
                        isGzip = true,
                        checkActive = checkActive,
                    )
                if (result is ZipInspectResult.Ready || result == ZipInspectResult.Empty) {
                    source.drainToEof()
                }
                result
            }
        }

    private fun scanTarStream(
        source: TarHeaderSource,
        compressedFileLength: Long,
        maxEntries: Int,
        maxUncompressedStreamBytes: Long,
        isGzip: Boolean,
        checkActive: () -> Unit,
    ): ZipInspectResult {
        val header = ByteArray(TAR_BLOCK_SIZE)
        val records = ArrayList<TarEntryRecord>()
        var globalPaxPath: String? = null
        var globalPaxSize: Long? = null
        var pendingPaxPath: String? = null
        var pendingPaxSize: Long? = null
        var clearGlobalPaxPath = false
        var clearGlobalPaxSize = false
        var pendingLongName: ByteArray? = null
        var sawAnyBlock = false

        while (true) {
            checkActive()
            val headerRead = source.readHeaderBlock(header)
            if (headerRead == 0) {
                if (!sawAnyBlock) return ZipInspectResult.Corrupt
                break
            }
            if (headerRead != TAR_BLOCK_SIZE) return ZipInspectResult.Corrupt
            sawAnyBlock = true

            if (isAllZeroBlock(header)) {
                break
            }
            if (!isValidHeaderChecksum(header)) return ZipInspectResult.Corrupt

            val headerSize =
                parseTarSize(header, TAR_SIZE_OFFSET, TAR_SIZE_LENGTH)
                    ?: return ZipInspectResult.Corrupt
            val typeflag = header[TAR_TYPEFLAG_OFFSET]

            when (typeflag) {
                TYPE_PAX_HEADER,
                TYPE_SOLARIS_PAX_HEADER -> {
                    if (headerSize > MAX_TAR_HEADER_PAYLOAD_BYTES) return ZipInspectResult.Corrupt
                    val payload =
                        readMetadataPayload(source, headerSize.toInt())
                            ?: return ZipInspectResult.Corrupt
                    val parsed = parsePaxRecords(payload) ?: return ZipInspectResult.Corrupt
                    parsed["path"]?.let { pathValue ->
                        if (pathValue.isEmpty()) {
                            pendingPaxPath = null
                            clearGlobalPaxPath = true
                        } else {
                            pendingPaxPath = pathValue
                            clearGlobalPaxPath = false
                        }
                    }
                    parsed["size"]?.let { sizeValue ->
                        if (sizeValue.isEmpty()) {
                            pendingPaxSize = null
                            clearGlobalPaxSize = true
                        } else {
                            pendingPaxSize =
                                parseNonNegativeDecimal(sizeValue)
                                    ?: return ZipInspectResult.Corrupt
                            clearGlobalPaxSize = false
                        }
                    }
                    continue
                }
                TYPE_PAX_GLOBAL_HEADER -> {
                    if (headerSize > MAX_TAR_HEADER_PAYLOAD_BYTES) return ZipInspectResult.Corrupt
                    val payload =
                        readMetadataPayload(source, headerSize.toInt())
                            ?: return ZipInspectResult.Corrupt
                    val parsed = parsePaxRecords(payload) ?: return ZipInspectResult.Corrupt
                    parsed["path"]?.let { pathValue ->
                        globalPaxPath = pathValue.takeIf { it.isNotEmpty() }
                    }
                    parsed["size"]?.let { sizeValue ->
                        globalPaxSize =
                            if (sizeValue.isEmpty()) {
                                null
                            } else {
                                parseNonNegativeDecimal(sizeValue)
                                    ?: return ZipInspectResult.Corrupt
                            }
                    }
                    continue
                }
                TYPE_GNU_LONGNAME -> {
                    if (headerSize > MAX_TAR_HEADER_PAYLOAD_BYTES) return ZipInspectResult.Corrupt
                    val payload =
                        readMetadataPayload(source, headerSize.toInt())
                            ?: return ZipInspectResult.Corrupt
                    pendingLongName = trimTrailingNuls(payload)
                    continue
                }
                TYPE_GNU_LONGLINK -> {
                    if (headerSize > MAX_TAR_HEADER_PAYLOAD_BYTES) return ZipInspectResult.Corrupt
                    val padded = paddedBlockSize(headerSize) ?: return ZipInspectResult.Corrupt
                    if (!source.skipBytesFully(padded)) return ZipInspectResult.Corrupt
                    continue
                }
            }

            val hasNoPayload =
                typeflag == TYPE_HARDLINK ||
                    typeflag == TYPE_SYMLINK ||
                    typeflag == TYPE_CHAR_DEVICE ||
                    typeflag == TYPE_BLOCK_DEVICE ||
                    typeflag == TYPE_DIRECTORY ||
                    typeflag == TYPE_FIFO
            val effectiveGlobalSize = if (clearGlobalPaxSize) null else globalPaxSize
            val effectiveSize =
                if (hasNoPayload) 0L else pendingPaxSize ?: effectiveGlobalSize ?: headerSize
            val paddedSize = paddedBlockSize(effectiveSize) ?: return ZipInspectResult.Corrupt
            val dataOffset = source.currentOffset

            if (isGzip) {
                if (
                    Long.MAX_VALUE - dataOffset < paddedSize ||
                        dataOffset + paddedSize > maxUncompressedStreamBytes
                ) {
                    return classifyOversizedOrBomb(
                        declaredUncompressedBytes =
                            if (Long.MAX_VALUE - dataOffset < effectiveSize) Long.MAX_VALUE
                            else dataOffset + effectiveSize,
                        compressedBytes = compressedFileLength,
                    )
                }
            } else {
                if (
                    Long.MAX_VALUE - dataOffset < effectiveSize ||
                        dataOffset + effectiveSize > compressedFileLength
                ) {
                    return ZipInspectResult.Corrupt
                }
            }

            // Index regular files only; skip directories, symlinks, hardlinks, devices, FIFOs,
            // and sparse records while still advancing past their payloads below.
            val isRegular =
                typeflag == TYPE_REGULAR ||
                    typeflag == TYPE_REGULAR_OLD ||
                    typeflag == TYPE_CONTIGUOUS
            if (isRegular) {
                val effectiveGlobalPath = if (clearGlobalPaxPath) null else globalPaxPath
                val utf8Name = pendingPaxPath ?: effectiveGlobalPath
                val rawName =
                    if (utf8Name == null) {
                        pendingLongName ?: extractHeaderNameBytes(header)
                    } else null
                // A regular entry whose name ends with '/' is treated as a directory by V7 tar.
                val endsWithSlash =
                    if (utf8Name != null) {
                        utf8Name.endsWith("/") || utf8Name.endsWith("\\")
                    } else {
                        val last = rawName?.lastOrNull()
                        last == null || last == '/'.code.toByte() || last == '\\'.code.toByte()
                    }
                if (!endsWithSlash) {
                    if (records.size >= maxEntries) return ZipInspectResult.TooManyEntries
                    records.add(
                        TarEntryRecord(
                            rawName = rawName,
                            utf8Name = utf8Name,
                            uncompressedSize = effectiveSize,
                            dataOffset = dataOffset,
                        ),
                    )
                }
            }

            // Always clear per-entry metadata after consuming any non-metadata record so
            // metadata for skipped symlinks/directories cannot leak onto the next file.
            pendingPaxPath = null
            pendingPaxSize = null
            clearGlobalPaxPath = false
            clearGlobalPaxSize = false
            pendingLongName = null

            if (paddedSize > 0L) {
                val toSkip =
                    if (!isGzip && dataOffset + paddedSize > compressedFileLength) {
                        compressedFileLength - dataOffset
                    } else {
                        paddedSize
                    }
                if (!source.skipBytesFully(toSkip)) return ZipInspectResult.Corrupt
            }
        }

        if (records.isEmpty()) return ZipInspectResult.Empty

        val needsFallback = records.any { record ->
            record.utf8Name == null &&
                record.rawName != null &&
                !ZipArchiveReader.isValidStrictUtf8(record.rawName)
        }
        val archiveCharset = if (needsFallback) ZipArchiveReader.gb18030Charset else Charsets.UTF_8
        val charsetName = archiveCharset.name()

        val byNormalizedPath = LinkedHashMap<String, ZipArchiveEntry>()
        var unsafeCount = 0
        for ((index, record) in records.withIndex()) {
            val rawEntryName =
                record.utf8Name ?: String(record.rawName ?: ByteArray(0), archiveCharset)
            val normalized = normalizeTarPath(rawEntryName)
            if (normalized == null) {
                unsafeCount++
                continue
            }
            if (ZipArchiveReader.isMacOsMetadata(normalized)) continue
            val lastSlash = normalized.lastIndexOf('/')
            val directoryPath = if (lastSlash >= 0) normalized.substring(0, lastSlash) else ""
            val filename = if (lastSlash >= 0) normalized.substring(lastSlash + 1) else normalized
            if (filename.isEmpty()) continue
            val entry =
                ZipArchiveEntry(
                    index = index,
                    zipEntryName = rawEntryName,
                    normalizedPath = normalized,
                    directoryPath = directoryPath,
                    filename = filename,
                    uncompressedSize = record.uncompressedSize,
                    compressedSize = record.uncompressedSize,
                    isEncrypted = false,
                    compressionMethod = 0,
                    kind = ZipArchiveReader.classifyEntry(filename),
                    mimeType = ZipArchiveReader.mimeTypeForEntry(filename),
                    crc32 = 0L,
                    localHeaderOffset = record.dataOffset,
                )
            byNormalizedPath[normalized] = entry
        }

        if (byNormalizedPath.isEmpty()) {
            return if (unsafeCount > 0) ZipInspectResult.Corrupt else ZipInspectResult.Empty
        }

        return ZipInspectResult.Ready(
            ZipArchiveReader.buildArchiveIndex(
                entries = byNormalizedPath.values,
                charsetName = charsetName,
                format = if (isGzip) ArchiveFormat.TarGz else ArchiveFormat.Tar,
            ),
        )
    }

    private fun extractFromPlainTar(
        archiveFile: File,
        entry: ZipArchiveEntry,
        output: OutputStream,
        checkActive: () -> Unit,
    ): ZipStreamResult {
        RandomAccessFile(archiveFile, "r").use { raf ->
            val fileLength = raf.length()
            val start = entry.localHeaderOffset
            val expected = entry.uncompressedSize
            if (
                start < 0L || expected < 0L || start > fileLength || expected > fileLength - start
            ) {
                return ZipStreamResult.Failed
            }
            if (expected == 0L) return ZipStreamResult.Ready(0L)
            raf.seek(start)
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            var remaining = expected
            while (remaining > 0L) {
                checkActive()
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = raf.read(buffer, 0, toRead)
                if (read <= 0) return ZipStreamResult.Failed
                output.write(buffer, 0, read)
                remaining -= read
            }
            return ZipStreamResult.Ready(expected)
        }
    }

    private fun extractFromGzipTar(
        archiveFile: File,
        entry: ZipArchiveEntry,
        maxUncompressedStreamBytes: Long,
        output: OutputStream,
        verifyEof: Boolean,
        checkActive: () -> Unit,
    ): ZipStreamResult {
        val start = entry.localHeaderOffset
        val expected = entry.uncompressedSize
        if (Long.MAX_VALUE - start < expected || start + expected > maxUncompressedStreamBytes) {
            return when (
                classifyOversizedOrBomb(
                    declaredUncompressedBytes =
                        if (Long.MAX_VALUE - start < expected) Long.MAX_VALUE else start + expected,
                    compressedBytes = archiveFile.length(),
                )
            ) {
                ZipInspectResult.Unsafe -> ZipStreamResult.Unsafe
                else -> ZipStreamResult.TooLarge
            }
        }
        if (expected == 0L && !verifyEof) return ZipStreamResult.Ready(0L)
        FileInputStream(archiveFile).use { raw ->
            val buffered = BufferedInputStream(raw, STREAM_BUFFER_SIZE)
            val counting = AvailableCountingInputStream(buffered)
            GZIPInputStream(counting, STREAM_BUFFER_SIZE).use { gzipStream ->
                val bounded =
                    BoundedTarInputStream(
                        delegate = gzipStream,
                        countingSource = counting,
                        maxUncompressedBytes = maxUncompressedStreamBytes,
                        checkActive = checkActive,
                    )
                if (start > 0L || expected > 0L) {
                    val buffer = ByteArray(STREAM_BUFFER_SIZE)
                    if (!skipStreamFully(bounded, start, buffer, checkActive)) {
                        return ZipStreamResult.Failed
                    }
                    var remaining = expected
                    while (remaining > 0L) {
                        checkActive()
                        val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                        val read = bounded.read(buffer, 0, toRead)
                        if (read <= 0) return ZipStreamResult.Failed
                        output.write(buffer, 0, read)
                        remaining -= read
                    }
                }
                if (verifyEof) {
                    checkActive()
                    if (bounded.read() != -1) return ZipStreamResult.Failed
                }
                return ZipStreamResult.Ready(expected)
            }
        }
    }

    private fun inspectSingleGzipStream(
        file: File,
        fileLength: Long,
        archiveFilename: String,
        maxUncompressedStreamBytes: Long,
        checkActive: () -> Unit,
    ): ZipInspectResult =
        try {
            val total =
                FileInputStream(file).use { raw ->
                    val buffered = BufferedInputStream(raw, STREAM_BUFFER_SIZE)
                    val counting = AvailableCountingInputStream(buffered)
                    GZIPInputStream(counting, STREAM_BUFFER_SIZE).use { gzipStream ->
                        val bounded =
                            BoundedTarInputStream(
                                delegate = gzipStream,
                                countingSource = counting,
                                maxUncompressedBytes = maxUncompressedStreamBytes,
                                checkActive = checkActive,
                            )
                        var sum = 0L
                        val discard = ByteArray(STREAM_BUFFER_SIZE)
                        while (true) {
                            checkActive()
                            val read = bounded.read(discard)
                            if (read < 0) break
                            sum += read
                        }
                        sum
                    }
                }
            buildSingleGzipIndex(
                file = file,
                fileLength = fileLength,
                archiveFilename = archiveFilename,
                totalUncompressedBytes = total,
            )
        } catch (_: TarStreamUnsafeException) {
            ZipInspectResult.Unsafe
        } catch (_: TarStreamOversizedException) {
            ZipInspectResult.Oversized
        } catch (_: ZipException) {
            ZipInspectResult.Corrupt
        } catch (_: EOFException) {
            ZipInspectResult.Corrupt
        } catch (_: IOException) {
            ZipInspectResult.Corrupt
        } catch (_: SecurityException) {
            ZipInspectResult.Corrupt
        } catch (_: IllegalArgumentException) {
            ZipInspectResult.Corrupt
        }

    private fun buildSingleGzipIndex(
        file: File,
        fileLength: Long,
        archiveFilename: String,
        totalUncompressedBytes: Long,
    ): ZipInspectResult.Ready {
        val headerFilename = readGzipHeaderFilename(file)
        val innerFilename = resolveGzipEntryFilename(archiveFilename, headerFilename)
        val entry =
            ZipArchiveEntry(
                index = 0,
                zipEntryName = innerFilename,
                normalizedPath = innerFilename,
                directoryPath = "",
                filename = innerFilename,
                uncompressedSize = totalUncompressedBytes,
                compressedSize = fileLength,
                isEncrypted = false,
                compressionMethod = 0,
                kind = ZipArchiveReader.classifyEntry(innerFilename),
                mimeType = ZipArchiveReader.mimeTypeForEntry(innerFilename),
                crc32 = 0L,
                localHeaderOffset = 0L,
            )
        return ZipInspectResult.Ready(
            ZipArchiveReader.buildArchiveIndex(
                entries = listOf(entry),
                charsetName = Charsets.UTF_8.name(),
                format = ArchiveFormat.Gzip,
            ),
        )
    }

    internal fun resolveGzipEntryFilename(
        archiveFilename: String,
        headerFilename: String?,
    ): String {
        val base = archiveFilename.substringAfterLast('/').substringAfterLast('\\').trim()
        val stripped =
            if (base.lowercase(Locale.ROOT).endsWith(".gz") && base.length > ".gz".length) {
                sanitizeSingleFilename(base.dropLast(3))
            } else {
                null
            }
        val header = headerFilename?.let(::sanitizeSingleFilename)
        val strippedHasExt =
            stripped != null &&
                stripped.lastIndexOf('.').let { dot -> dot > 0 && dot < stripped.lastIndex }
        return when {
            strippedHasExt -> stripped
            header != null -> header
            stripped != null -> stripped
            else -> sanitizeSingleFilename(base) ?: "file"
        }
    }

    private fun sanitizeSingleFilename(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") return null
        if ('/' in trimmed || '\\' in trimmed) return null
        return if (ZipArchiveReader.normalizeZipPath(trimmed) == trimmed) trimmed else null
    }

    private fun readGzipHeaderFilename(file: File): String? =
        try {
            FileInputStream(file).use { fileStream ->
                val raw = BufferedInputStream(fileStream, MAX_GZIP_FNAME_BYTES)
                val header = ByteArray(10)
                var headerRead = 0
                while (headerRead < header.size) {
                    val read = raw.read(header, headerRead, header.size - headerRead)
                    if (read < 0) return null
                    headerRead += read
                }
                if (
                    (header[0].toInt() and 0xFF) != GZIP_MAGIC_0 ||
                        (header[1].toInt() and 0xFF) != GZIP_MAGIC_1 ||
                        (header[2].toInt() and 0xFF) != GZIP_CM_DEFLATE
                ) {
                    return null
                }
                val flags = header[3].toInt() and 0xFF
                if ((flags and GZIP_FLAG_FNAME) == 0) return null
                if ((flags and GZIP_FLAG_FEXTRA) != 0) {
                    val lo = raw.read()
                    val hi = raw.read()
                    if (lo < 0 || hi < 0) return null
                    val xlen = (lo and 0xFF) or ((hi and 0xFF) shl 8)
                    if (xlen > 0) {
                        val discard = ByteArray(minOf(xlen, STREAM_BUFFER_SIZE))
                        if (!skipStreamFully(raw, xlen.toLong(), discard) {}) return null
                    }
                }
                val nameOut = ByteArrayOutputStream()
                var count = 0
                while (count < MAX_GZIP_FNAME_BYTES) {
                    val b = raw.read()
                    if (b < 0) return null
                    if (b == 0) break
                    nameOut.write(b)
                    count++
                }
                if (count >= MAX_GZIP_FNAME_BYTES) return null
                val rawBytes = nameOut.toByteArray()
                if (rawBytes.isEmpty()) return null
                val charset =
                    if (ZipArchiveReader.isValidStrictUtf8(rawBytes)) Charsets.UTF_8
                    else Charsets.ISO_8859_1
                String(rawBytes, charset)
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }

    private fun extractTextPrefixFromPlainTar(
        archiveFile: File,
        entry: ZipArchiveEntry,
        maxBytes: Long,
        checkActive: () -> Unit,
    ): ZipTextExtractResult {
        RandomAccessFile(archiveFile, "r").use { raf ->
            val fileLength = raf.length()
            val start = entry.localHeaderOffset
            val expected = entry.uncompressedSize
            if (start > fileLength || expected > fileLength - start) {
                return ZipTextExtractResult.Failed
            }
            raf.seek(start)
            return decodePrefixFromReader(
                maxBytes = maxBytes,
                totalBytes = expected,
                checkActive = checkActive,
                readChunk = { buffer, len -> raf.read(buffer, 0, len) },
            )
        }
    }

    private fun extractTextPrefixFromGzipTar(
        archiveFile: File,
        entry: ZipArchiveEntry,
        maxBytes: Long,
        maxUncompressedStreamBytes: Long,
        checkActive: () -> Unit,
    ): ZipTextExtractResult {
        val start = entry.localHeaderOffset
        val expected = entry.uncompressedSize
        if (Long.MAX_VALUE - start < expected || start + expected > maxUncompressedStreamBytes) {
            return when (
                classifyOversizedOrBomb(
                    declaredUncompressedBytes =
                        if (Long.MAX_VALUE - start < expected) Long.MAX_VALUE else start + expected,
                    compressedBytes = archiveFile.length(),
                )
            ) {
                ZipInspectResult.Unsafe -> ZipTextExtractResult.Unsafe
                else -> ZipTextExtractResult.TooLarge
            }
        }
        FileInputStream(archiveFile).use { raw ->
            val buffered = BufferedInputStream(raw, STREAM_BUFFER_SIZE)
            val counting = AvailableCountingInputStream(buffered)
            GZIPInputStream(counting, STREAM_BUFFER_SIZE).use { gzipStream ->
                val bounded =
                    BoundedTarInputStream(
                        delegate = gzipStream,
                        countingSource = counting,
                        maxUncompressedBytes = maxUncompressedStreamBytes,
                        checkActive = checkActive,
                    )
                val buffer = ByteArray(STREAM_BUFFER_SIZE)
                if (!skipStreamFully(bounded, start, buffer, checkActive)) {
                    return ZipTextExtractResult.Failed
                }
                return decodePrefixFromReader(
                    maxBytes = maxBytes,
                    totalBytes = expected,
                    checkActive = checkActive,
                    buffer = buffer,
                    readChunk = { readBuffer, len -> bounded.read(readBuffer, 0, len) },
                )
            }
        }
    }

    private inline fun decodePrefixFromReader(
        maxBytes: Long,
        totalBytes: Long,
        checkActive: () -> Unit,
        buffer: ByteArray = ByteArray(STREAM_BUFFER_SIZE),
        readChunk: (ByteArray, Int) -> Int,
    ): ZipTextExtractResult {
        val probeLimit = maxBytes + 1L
        val output = ByteArrayOutputStream()
        var kept = 0L
        var totalRead = 0L
        while (totalRead < probeLimit) {
            checkActive()
            val toRead = minOf(buffer.size.toLong(), probeLimit - totalRead).toInt()
            val read = readChunk(buffer, toRead)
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
        if (totalRead <= maxBytes) return ZipTextExtractResult.Failed
        val bytes = output.toByteArray()
        val text = decodeBoundedUtf8Text(bytes, truncated = true)
        if (text == null) return ZipTextExtractResult.Binary
        return ZipTextExtractResult.Ready(
            text = text,
            truncated = true,
            previewBytes = bytes.size.toLong(),
            totalBytes = totalBytes,
        )
    }

    private fun classifyOversizedOrBomb(
        declaredUncompressedBytes: Long,
        compressedBytes: Long,
    ): ZipInspectResult =
        if (
            compressedBytes <= 0L ||
                declaredUncompressedBytes / compressedBytes > MAX_TAR_BOMB_RATIO
        ) {
            ZipInspectResult.Unsafe
        } else {
            ZipInspectResult.Oversized
        }

    private fun hasGzipMagic(file: File): Boolean =
        try {
            FileInputStream(file).use { input ->
                val b0 = input.read()
                val b1 = input.read()
                b0 == GZIP_MAGIC_0 && b1 == GZIP_MAGIC_1
            }
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }

    private fun readMetadataPayload(source: TarHeaderSource, size: Int): ByteArray? {
        if (size < 0) return null
        val payload = if (size == 0) ByteArray(0) else source.readExactBytes(size) ?: return null
        val rem = size % TAR_BLOCK_SIZE
        val pad = if (rem == 0) 0L else (TAR_BLOCK_SIZE - rem).toLong()
        if (pad > 0L && !source.skipBytesFully(pad)) return null
        return payload
    }

    private fun isAllZeroBlock(block: ByteArray): Boolean {
        for (b in block) {
            if (b != 0.toByte()) return false
        }
        return true
    }

    private fun isValidHeaderChecksum(header: ByteArray): Boolean {
        val stored =
            parseOctalLong(header, TAR_CHECKSUM_OFFSET, TAR_CHECKSUM_LENGTH) ?: return false
        var unsignedSum = 0L
        var signedSum = 0L
        val checksumEnd = TAR_CHECKSUM_OFFSET + TAR_CHECKSUM_LENGTH
        for (i in 0 until TAR_BLOCK_SIZE) {
            if (i in TAR_CHECKSUM_OFFSET until checksumEnd) {
                unsignedSum += 32L
                signedSum += 32L
            } else {
                val b = header[i]
                unsignedSum += (b.toInt() and 0xFF).toLong()
                signedSum += b.toInt().toLong()
            }
        }
        return stored == unsignedSum || stored == signedSum
    }

    private fun parseTarSize(header: ByteArray, offset: Int, length: Int): Long? {
        if ((header[offset].toInt() and 0x80) != 0) {
            // GNU base-256 big-endian binary size encoding.
            val firstByte = header[offset].toInt() and 0xFF
            if (firstByte == 0xFF) return null // Negative sizes are invalid.
            val topMask = firstByte and 0x7F
            if (topMask != 0) return null
            for (i in 1 until length - 8) {
                if (header[offset + i] != 0.toByte()) return null
            }
            if ((header[offset + length - 8].toInt() and 0x80) != 0) return null
            var result = 0L
            val valueStart = length - 8
            for (i in valueStart until length) {
                result = (result shl 8) or (header[offset + i].toLong() and 0xFFL)
            }
            return result
        }
        return parseOctalLong(header, offset, length)
    }

    private fun parseOctalLong(buffer: ByteArray, offset: Int, length: Int): Long? {
        val end = offset + length
        var pos = offset
        while (pos < end && (buffer[pos] == ' '.code.toByte() || buffer[pos] == 0.toByte())) {
            pos++
        }
        if (pos == end) return 0L
        var result = 0L
        var sawDigit = false
        while (pos < end) {
            val b = buffer[pos]
            if (b == 0.toByte() || b == ' '.code.toByte()) break
            val digit = b.toInt() - '0'.code
            if (digit !in 0..7) return null
            if (result > (Long.MAX_VALUE - digit) / 8L) return null
            result = result * 8L + digit
            sawDigit = true
            pos++
        }
        if (!sawDigit) return null
        while (pos < end) {
            val b = buffer[pos]
            if (b == 0.toByte()) break
            if (b != ' '.code.toByte()) return null
            pos++
        }
        return result
    }

    private fun parseNonNegativeDecimal(value: String): Long? {
        if (value.isEmpty()) return null
        for (ch in value) {
            if (ch !in '0'..'9') return null
        }
        return value.toLongOrNull()?.takeIf { it >= 0L }
    }

    private fun parsePaxRecords(bytes: ByteArray): Map<String, String>? {
        val result = HashMap<String, String>(2)
        var pos = 0
        while (pos < bytes.size) {
            val start = pos
            var length = 0
            var sawDigit = false
            while (pos < bytes.size && bytes[pos] != ' '.code.toByte()) {
                val digit = bytes[pos].toInt() - '0'.code
                if (digit !in 0..9) return null
                if (bytes.size - start < digit || length > (bytes.size - start - digit) / 10) {
                    return null
                }
                length = length * 10 + digit
                sawDigit = true
                pos++
            }
            if (!sawDigit || pos >= bytes.size || bytes[pos] != ' '.code.toByte()) return null
            val recordEnd = start + length
            val minRecordLen = pos - start + 2
            if (length <= minRecordLen || recordEnd > bytes.size) return null
            if (bytes[recordEnd - 1] != '\n'.code.toByte()) return null
            val keyStart = pos + 1
            var eqPos = keyStart
            while (eqPos < recordEnd - 1 && bytes[eqPos] != '='.code.toByte()) {
                eqPos++
            }
            if (eqPos == keyStart || eqPos >= recordEnd - 1) return null
            val key = String(bytes, keyStart, eqPos - keyStart, Charsets.UTF_8)
            if (key == "path" || key == "size") {
                val value = String(bytes, eqPos + 1, (recordEnd - 1) - (eqPos + 1), Charsets.UTF_8)
                result[key] = value
            }
            pos = recordEnd
        }
        return result
    }

    private fun isUstarMagic(header: ByteArray): Boolean {
        for (i in ustarMagic.indices) {
            if (header[TAR_MAGIC_OFFSET + i] != ustarMagic[i]) return false
        }
        return true
    }

    private fun extractHeaderNameBytes(header: ByteArray): ByteArray {
        val name = extractNulTerminated(header, TAR_NAME_OFFSET, TAR_NAME_LENGTH)
        if (!isUstarMagic(header)) return name
        val prefix = extractNulTerminated(header, TAR_PREFIX_OFFSET, TAR_PREFIX_LENGTH)
        if (prefix.isEmpty()) return name
        val combined = ByteArray(prefix.size + 1 + name.size)
        prefix.copyInto(combined, 0)
        combined[prefix.size] = '/'.code.toByte()
        name.copyInto(combined, prefix.size + 1)
        return combined
    }

    private fun extractNulTerminated(buffer: ByteArray, offset: Int, maxLength: Int): ByteArray {
        var len = 0
        while (len < maxLength && buffer[offset + len] != 0.toByte()) {
            len++
        }
        return buffer.copyOfRange(offset, offset + len)
    }

    private fun trimTrailingNuls(bytes: ByteArray): ByteArray {
        var end = bytes.size
        while (end > 0 && bytes[end - 1] == 0.toByte()) {
            end--
        }
        return if (end == bytes.size) bytes else bytes.copyOf(end)
    }

    private fun paddedBlockSize(size: Long): Long? {
        if (size < 0L) return null
        val rem = size % TAR_BLOCK_SIZE
        val pad = if (rem == 0L) 0L else TAR_BLOCK_SIZE - rem
        if (Long.MAX_VALUE - size < pad) return null
        return size + pad
    }

    private fun skipStreamFully(
        stream: InputStream,
        bytesToSkip: Long,
        discard: ByteArray,
        checkActive: () -> Unit,
    ): Boolean {
        if (bytesToSkip <= 0L) return true
        var remaining = bytesToSkip
        while (remaining > 0L) {
            checkActive()
            val toRead = minOf(discard.size.toLong(), remaining).toInt()
            val read = stream.read(discard, 0, toRead)
            if (read <= 0) return false
            remaining -= read
        }
        return true
    }

    private class RafTarSource(
        private val raf: RandomAccessFile,
        private val fileLength: Long,
        private val checkActive: () -> Unit,
    ) : TarHeaderSource {
        override var currentOffset: Long = 0L
            private set

        override fun readHeaderBlock(buffer: ByteArray): Int {
            checkActive()
            if (currentOffset >= fileLength) return 0
            val toRead = minOf(buffer.size.toLong(), fileLength - currentOffset).toInt()
            var total = 0
            while (total < toRead) {
                val read = raf.read(buffer, total, toRead - total)
                if (read < 0) break
                total += read
            }
            currentOffset += total
            return total
        }

        override fun readExactBytes(count: Int): ByteArray? {
            if (count < 0 || count.toLong() > fileLength - currentOffset) return null
            val out = ByteArray(count)
            var offset = 0
            while (offset < count) {
                checkActive()
                val read = raf.read(out, offset, count - offset)
                if (read <= 0) return null
                offset += read
            }
            currentOffset += count
            return out
        }

        override fun skipBytesFully(count: Long): Boolean {
            if (count < 0L || count > fileLength - currentOffset) return false
            currentOffset += count
            raf.seek(currentOffset)
            return true
        }
    }

    private class StreamTarSource(
        private val stream: InputStream,
        private val checkActive: () -> Unit,
    ) : TarHeaderSource {
        override var currentOffset: Long = 0L
            private set

        private var discardBuffer: ByteArray? = null

        private fun ensureDiscardBuffer(): ByteArray =
            discardBuffer ?: ByteArray(STREAM_BUFFER_SIZE).also { discardBuffer = it }

        override fun readHeaderBlock(buffer: ByteArray): Int {
            var total = 0
            while (total < buffer.size) {
                checkActive()
                val read = stream.read(buffer, total, buffer.size - total)
                if (read < 0) break
                total += read
            }
            currentOffset += total
            return total
        }

        override fun readExactBytes(count: Int): ByteArray? {
            if (count < 0) return null
            val out = ByteArray(count)
            var offset = 0
            while (offset < count) {
                checkActive()
                val read = stream.read(out, offset, count - offset)
                if (read <= 0) return null
                offset += read
            }
            currentOffset += count
            return out
        }

        override fun skipBytesFully(count: Long): Boolean {
            if (count < 0L) return false
            if (count == 0L) return true
            if (!skipStreamFully(stream, count, ensureDiscardBuffer(), checkActive)) return false
            currentOffset += count
            return true
        }

        fun drainToEof() {
            val discard = ensureDiscardBuffer()
            while (true) {
                checkActive()
                val read = stream.read(discard)
                if (read < 0) break
            }
        }
    }

    /**
     * Counts compressed bytes read while preserving [available] delegation so [GZIPInputStream]
     * continues seamlessly across multi-member (concatenated) gzip archives.
     */
    private class AvailableCountingInputStream(private val delegate: InputStream) : InputStream() {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val value = delegate.read()
            if (value >= 0) bytesRead++
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = delegate.read(b, off, len)
            if (count > 0) bytesRead += count
            return count
        }

        override fun skip(n: Long): Long {
            val skipped = delegate.skip(n)
            if (skipped > 0) bytesRead += skipped
            return skipped
        }

        override fun available(): Int = delegate.available()

        override fun close() = delegate.close()
    }

    private class BoundedTarInputStream(
        private val delegate: InputStream,
        private val countingSource: AvailableCountingInputStream,
        private val maxUncompressedBytes: Long,
        private val checkActive: () -> Unit,
    ) : InputStream() {
        private var uncompressedBytes: Long = 0L

        override fun read(): Int {
            checkActive()
            val value = delegate.read()
            if (value >= 0) recordBytes(1)
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            checkActive()
            val count = delegate.read(b, off, len)
            if (count > 0) recordBytes(count)
            return count
        }

        private fun recordBytes(count: Int) {
            uncompressedBytes += count
            if (uncompressedBytes > maxUncompressedBytes) {
                val compressed = countingSource.bytesRead
                if (compressed <= 0L || uncompressedBytes / compressed > MAX_TAR_BOMB_RATIO) {
                    throw TarStreamUnsafeException()
                }
                throw TarStreamOversizedException()
            }
        }
    }
}
