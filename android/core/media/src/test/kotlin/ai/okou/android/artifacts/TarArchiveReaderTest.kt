package ai.okou.android.artifacts

import ai.okou.android.artifacts.ArchiveFormat as Format
import ai.okou.android.artifacts.ZipArchiveReader as ZipReader
import ai.okou.android.artifacts.ZipTextExtractResult as TextResult
import java.io.*
import java.nio.charset.Charset
import java.util.Random
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class TarArchiveReaderTest {
    @get:Rule val temporary = TemporaryFolder()

    private val ustarMagicBytes = "ustar\u0000".toByteArray(Charsets.US_ASCII)

    private class RawTarEntry(
        name: String,
        val payload: ByteArray = ByteArray(0),
        val typeflag: Char = '0',
        prefix: String = "",
        val magic: ByteArray = "ustar\u0000".toByteArray(Charsets.US_ASCII),
        val sizeOverride: ByteArray? = null,
        val signedChecksum: Boolean = false,
        val corruptChecksum: Boolean = false,
        charset: Charset = Charsets.UTF_8,
    ) {
        val name = name.toByteArray(charset)
        val prefix = prefix.toByteArray(Charsets.UTF_8)
    }

    private fun tarEntry(
        name: String,
        payload: String,
        typeflag: Char = '0',
        prefix: String = "",
        magic: ByteArray = ustarMagicBytes,
        corruptChecksum: Boolean = false,
    ) =
        RawTarEntry(
            name,
            payload.toByteArray(),
            typeflag,
            prefix,
            magic,
            corruptChecksum = corruptChecksum,
        )

    private fun tarBlock(spec: RawTarEntry): ByteArray {
        val header = ByteArray(512)
        spec.name.copyInto(header, destinationOffset = 0, endIndex = minOf(spec.name.size, 100))
        writeAscii(header, 100, "0000644\u0000")
        writeAscii(header, 108, "0000000\u0000")
        writeAscii(header, 116, "0000000\u0000")
        if (spec.sizeOverride != null) spec.sizeOverride.copyInto(header, destinationOffset = 124)
        else writeOctal(header, 124, 12, spec.payload.size.toLong())
        writeOctal(header, 136, 12, 1_700_000_000L)
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = spec.typeflag.code.toByte()
        spec.magic.copyInto(header, destinationOffset = 257)
        if (spec.magic.contentEquals(ustarMagicBytes)) {
            header[263] = '0'.code.toByte()
            header[264] = '0'.code.toByte()
        }
        if (spec.prefix.isNotEmpty()) {
            val endIndex = minOf(spec.prefix.size, 155)
            spec.prefix.copyInto(header, destinationOffset = 345, endIndex = endIndex)
        }
        var sum = 0L
        for (b in header) sum +=
            if (spec.signedChecksum) b.toInt().toLong() else (b.toInt() and 0xFF).toLong()
        if (spec.corruptChecksum) sum += 7L
        writeAscii(header, 148, sum.toString(8).padStart(6, '0'))
        header[154] = 0
        header[155] = ' '.code.toByte()
        return header
    }

    private fun writeAscii(target: ByteArray, offset: Int, text: String) {
        text.toByteArray(Charsets.US_ASCII).copyInto(target, destinationOffset = offset)
    }

    private fun writeOctal(target: ByteArray, offset: Int, length: Int, value: Long) {
        writeAscii(target, offset, value.toString(8).padStart(length - 1, '0'))
        target[offset + length - 1] = 0
    }

    private fun buildTarBytes(entries: List<RawTarEntry>, trailingZeroBlocks: Int = 2): ByteArray {
        val out = ByteArrayOutputStream()
        for (entry in entries) {
            out.write(tarBlock(entry))
            if (entry.payload.isNotEmpty()) {
                out.write(entry.payload)
                val rem = entry.payload.size % 512
                if (rem != 0) out.write(ByteArray(512 - rem))
            }
        }
        repeat(trailingZeroBlocks) { out.write(ByteArray(512)) }
        return out.toByteArray()
    }

    private fun gzipBytes(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(raw) }
        return out.toByteArray()
    }

    private fun gzipBytesWithHeader(
        input: ByteArray,
        fname: String? = null,
        extra: ByteArray? = null,
    ): ByteArray {
        val base = gzipBytes(input)
        val out = ByteArrayOutputStream()
        var flags = base[3].toInt() and 0xFF
        if (extra != null) flags = flags or 0x04
        if (fname != null) flags = flags or 0x08
        out.write(base, 0, 3)
        out.write(flags)
        out.write(base, 4, 6)
        if (extra != null) {
            out.write(extra.size and 0xFF)
            out.write((extra.size ushr 8) and 0xFF)
            out.write(extra)
        }
        if (fname != null) {
            out.write(fname.toByteArray(Charsets.UTF_8))
            out.write(0)
        }
        out.write(base, 10, base.size - 10)
        return out.toByteArray()
    }

    private fun writeFile(name: String, bytes: ByteArray): File =
        temporary.newFile(name).apply { writeBytes(bytes) }

    private fun writeFile(name: String, text: String): File =
        temporary.newFile(name).apply { writeText(text) }

    private fun writeTar(name: String, vararg entries: RawTarEntry): File =
        writeFile(name, buildTarBytes(entries.toList()))

    private fun writeTarGz(name: String, entries: List<RawTarEntry>): File =
        writeFile(name, gzipBytes(buildTarBytes(entries)))

    private fun writeTarGz(name: String, vararg entries: RawTarEntry): File =
        writeTarGz(name, entries.toList())

    private fun inspectReady(
        file: File,
        format: Format,
        archiveFilename: String = file.name,
    ): ZipArchiveIndex {
        val result = ZipReader.inspect(file, format = format, archiveFilename = archiveFilename)
        assertTrue("Expected Ready, got $result", result is ZipInspectResult.Ready)
        return (result as ZipInspectResult.Ready).index
    }

    private fun assertInspect(
        expected: ZipInspectResult,
        file: File,
        format: Format,
        maxEntries: Int = MAX_ZIP_ENTRIES,
    ) = assertEquals(expected, ZipReader.inspect(file, maxEntries, format))

    private fun extractText(
        file: File,
        entry: ZipArchiveEntry,
        format: Format,
        maxBytes: Long = MAX_ZIP_TEXT_BYTES,
        checkActive: () -> Unit = {},
    ) = ZipReader.extractEntryToText(file, entry, maxBytes, checkActive, format)

    private fun assertText(
        expected: String,
        file: File,
        entry: ZipArchiveEntry,
        format: Format,
    ) = assertEquals(entry.toString(), TextResult.Ready(expected), extractText(file, entry, format))

    @Test
    fun inspectsAndExtractsPlainTarWithUstarPrefixAndDirectoryGrouping() {
        val tar =
            writeTar(
                "project.tar",
                tarEntry("README.md", "# Root"),
                tarEntry("main.kt", "fun main() {}", prefix = "src/app"),
                tarEntry("notes.txt", "hello docs", prefix = "docs"),
            )

        val index = inspectReady(tar, Format.Tar)
        assertEquals(Format.Tar, index.format)
        assertEquals(listOf("", "docs", "src/app"), index.groups.map { it.directoryPath })
        val expected = listOf("README.md", "docs/notes.txt", "src/app/main.kt")
        assertEquals(expected, index.entries.map { it.normalizedPath })

        assertText("fun main() {}", tar, index.entries.last(), Format.Tar)
    }

    @Test
    fun skipsNonRegularEntriesAndMacOsMetadataWhileFilteringZipSlipPaths() {
        val oneByte = byteArrayOf(1)
        val mixed =
            writeTar(
                "mixed.tar",
                RawTarEntry("link.txt", typeflag = '2'),
                RawTarEntry("hard.txt", typeflag = '1'),
                RawTarEntry("fifo", typeflag = '6'),
                RawTarEntry("sparse.bin", typeflag = 'S'),
                RawTarEntry("__MACOSX/._a.txt", oneByte),
                RawTarEntry("sub/.DS_Store", oneByte),
                RawTarEntry("sub/._a.txt", oneByte),
                RawTarEntry("../escape.txt", oneByte),
                RawTarEntry("./../escape2.txt", oneByte),
                RawTarEntry("/abs.txt", oneByte),
                RawTarEntry("C:/win.txt", oneByte),
                RawTarEntry("bad\u0001.txt", oneByte),
                tarEntry("./sub/keep.txt", "safe"),
            )
        val expected = listOf("sub/keep.txt")
        assertEquals(expected, inspectReady(mixed, Format.Tar).entries.map { it.normalizedPath })

        val file = writeTar("only-unsafe.tar", RawTarEntry("../evil.txt", oneByte))
        assertInspect(ZipInspectResult.Corrupt, file, Format.Tar)

        val onlyMeta =
            writeTar(
                "only-meta.tar",
                RawTarEntry("./", typeflag = '5'),
                RawTarEntry("._AppleDouble", oneByte),
                RawTarEntry(".DS_Store", oneByte),
            )
        assertInspect(ZipInspectResult.Empty, onlyMeta, Format.Tar)
    }

    @Test
    fun fallsBackToGb18030ForLegacyNonUtf8TarEntryNames() {
        val gb18030 = Charset.forName("GB18030")
        val rawTarEntry =
            RawTarEntry("目录/测试.txt", charset = gb18030, payload = "gbk content".toByteArray())
        val index = inspectReady(writeTar("gbk.tar", rawTarEntry), Format.Tar)
        assertEquals("GB18030", index.charsetName)
        assertEquals("目录/测试.txt", index.entries.single().normalizedPath)
    }

    @Test
    fun keepsLastEntryForDuplicateNormalizedPaths() {
        val tar = writeTar("dups.tar", tarEntry("notes.txt", "old"), tarEntry("./notes.txt", "new"))
        assertText("new", tar, inspectReady(tar, Format.Tar).entries.single(), Format.Tar)
    }

    @Test
    fun rejectsCorruptNonTarGzipAndZeroByteFilesAndHandlesEmptyTar() {
        val file = writeFile("plain.tar.gz", gzipBytes("just plain text, not tar".toByteArray()))
        assertInspect(ZipInspectResult.Corrupt, file, Format.TarGz)
        assertInspect(ZipInspectResult.Corrupt, writeFile("zero.tar", ByteArray(0)), Format.Tar)
        assertInspect(ZipInspectResult.Empty, writeFile("empty.tar", ByteArray(1024)), Format.Tar)
        assertInspect(
            ZipInspectResult.Corrupt,
            writeTar("bad-sum.tar", tarEntry("a.txt", "abc", corruptChecksum = true)),
            Format.Tar,
        )
        val tarBytes =
            buildTarBytes(listOf(tarEntry("cut.txt", "0123456789")), trailingZeroBlocks = 0)
                .copyOf(512 + 4)
        val truncatedPayload = writeFile("truncated-payload.tar", tarBytes)
        assertInspect(ZipInspectResult.Corrupt, truncatedPayload, Format.Tar)
    }

    @Test
    fun enforcesEntryCountAndUncompressedStreamCeilingVersusGzipBomb() {
        // Legitimate small-file tarball has high zero-padding compression ratio (>100x).
        val manySmall = (1..200).map { i -> tarEntry("src/file-$i.txt", "item-$i") }
        val smallTarGz = writeTarGz("small-files.tar.gz", manySmall)
        assertInspect(ZipInspectResult.TooManyEntries, smallTarGz, Format.TarGz, maxEntries = 50)
        assertEquals(200, inspectReady(smallTarGz, Format.TarGz).entries.size)

        // A high-ratio gzip bomb exceeding the stream cap fails closed as Unsafe.
        val bombTarGz =
            writeTarGz("bomb.tar.gz", RawTarEntry("zeros.bin", ByteArray(2 * 1024 * 1024)))
        val actual =
            TarArchiveReader.inspect(
                file = bombTarGz,
                gzip = true,
                maxUncompressedStreamBytes = 512L * 1024,
            )
        assertEquals(ZipInspectResult.Unsafe, actual)

        // A normal-ratio (incompressible) tarball exceeding the stream cap reports Oversized.
        val noisy = ByteArray(256 * 1024).also { Random(42L).nextBytes(it) }
        val actualValue =
            TarArchiveReader.inspect(
                file = writeTarGz("big-normal.tar.gz", RawTarEntry("noisy.bin", noisy)),
                gzip = true,
                maxUncompressedStreamBytes = 128L * 1024,
            )
        assertEquals(ZipInspectResult.Oversized, actualValue)
    }

    @Test
    fun extractEntryToTextTruncatesOversizedTarAndTarGzCleanlyAndRejectsBinaryAndPrematureEof() {
        val prefix = "line1\n" + "a".repeat(22) + "中"
        val textPayload = (prefix + "\nline-tail-that-exceeds-limit").encodeToByteArray()
        val binaryPayload = ByteArray(64) { if (it == 10) 0 else 'x'.code.toByte() }
        val rawTarEntries =
            listOf(
                RawTarEntry("empty.txt"),
                RawTarEntry("oversized.log", textPayload),
                RawTarEntry("fake.log", binaryPayload),
            )
        val rawTarBytes = buildTarBytes(rawTarEntries)
        val formats =
            listOf(
                Format.Tar to writeFile("oversized-text.tar", rawTarBytes),
                Format.TarGz to writeFile("oversized-text.tar.gz", gzipBytes(rawTarBytes)),
            )

        for ((format, archiveFile) in formats) {
            val index = inspectReady(archiveFile, format)
            val emptyEntry = index.entries.first { it.filename == "empty.txt" }
            val textEntry = index.entries.first { it.filename == "oversized.log" }
            val binaryEntry = index.entries.first { it.filename == "fake.log" }

            fun stream(
                entry: ZipArchiveEntry,
                limit: Long,
                output: ByteArrayOutputStream = ByteArrayOutputStream(),
            ) = ZipReader.extractEntryToStream(archiveFile, entry, limit, output, format = format)
            val out = ByteArrayOutputStream()
            assertEquals(ZipStreamResult.Ready(0L), stream(emptyEntry, 1024L, out))
            assertArrayEquals(ByteArray(0), out.toByteArray())
            assertEquals(ZipStreamResult.TooLarge, stream(textEntry, 10L))

            val result =
                extractText(archiveFile, textEntry, format, maxBytes = 30L) as TextResult.Ready
            assertTrue(result.truncated)
            assertEquals(30L, result.previewBytes)
            assertEquals(textPayload.size.toLong(), result.totalBytes)
            assertEquals("line1\n" + "a".repeat(22), result.text)

            assertEquals(TextResult.Binary, extractText(archiveFile, binaryEntry, format))
            val actual = extractText(archiveFile, binaryEntry, format, maxBytes = 32L)
            assertEquals(TextResult.Binary, actual)

            for (limit in listOf(MAX_ZIP_TEXT_BYTES, 30L)) assertThrows(
                CancellationException::class.java,
            ) {
                extractText(archiveFile, textEntry, format, limit) {
                    throw CancellationException("cancelled at limit $limit")
                }
            }

            // Premature EOF before maxBytes + 1 bytes fails cleanly for both plain and gzipped TAR.
            val prematureLimit = rawTarBytes.size.toLong() + 100L
            val prematureEntry = textEntry.copy(uncompressedSize = prematureLimit + 4096L)
            val actualValue =
                extractText(archiveFile, prematureEntry, format, maxBytes = prematureLimit)
            assertEquals(TextResult.Failed, actualValue)
        }
    }

    @Test
    fun inspectsAndExtractsStandaloneGzipWithFnameTarAutoDetectTruncationAndSafety() {
        // Standalone .gz from an opaque cache file derives its entry name from archiveFilename.
        val logText = "line1\n" + "a".repeat(22) + "中\nline-tail-exceeding-limit"
        val opaqueGz = writeFile("cache-opaque.tmp", gzipBytes(logText.encodeToByteArray()))
        val logIndex = inspectReady(opaqueGz, Format.Gzip, archiveFilename = "server.log.gz")
        assertEquals(Format.Gzip, logIndex.format)
        val logEntry = logIndex.entries.single()
        assertEquals("server.log", logEntry.filename)
        assertEquals(ZipEntryKind.Document, logEntry.kind)
        assertEquals("text/plain", logEntry.mimeType)
        assertEquals(logText.encodeToByteArray().size.toLong(), logEntry.uncompressedSize)
        assertText(logText, opaqueGz, logEntry, Format.Gzip)
        val truncated =
            extractText(opaqueGz, logEntry, Format.Gzip, maxBytes = 30L) as TextResult.Ready
        assertTrue(truncated.truncated)
        assertEquals(30L, truncated.previewBytes)
        assertEquals(logText.encodeToByteArray().size.toLong(), truncated.totalBytes)
        assertEquals("line1\n" + "a".repeat(22), truncated.text)

        // 0-byte standalone .gz produces 1 empty entry and validates EOF on extraction.
        val emptyGz = writeFile("empty.txt.gz", gzipBytes(ByteArray(0)))
        val emptyEntry = inspectReady(emptyGz, Format.Gzip).entries.single()
        assertEquals("empty.txt", emptyEntry.filename)
        assertEquals(0L, emptyEntry.uncompressedSize)
        assertText("", emptyGz, emptyEntry, Format.Gzip)

        // Binary standalone .gz is rejected by text preview.
        val binaryGz = writeFile("fake.log.gz", gzipBytes(byteArrayOf(0x41, 0x00, 0x42, 0x43)))
        val actualValue =
            extractText(
                binaryGz,
                inspectReady(binaryGz, Format.Gzip).entries.single(),
                Format.Gzip,
            )
        assertEquals(TextResult.Binary, actualValue)

        // Multi-member standalone .gz concatenates members accurately.
        val multiGz =
            writeFile(
                "multi.txt.gz",
                gzipBytes("alpha-".encodeToByteArray()) + gzipBytes("beta".encodeToByteArray()),
            )
        assertText(
            "alpha-beta",
            multiGz,
            inspectReady(multiGz, Format.Gzip).entries.single(),
            Format.Gzip,
        )

        // RFC 1952 FNAME with FEXTRA recovers inner filename when archive stem has no extension;
        // traversal in FNAME is rejected safely.
        val fnameGz =
            writeFile(
                "archive-with-fname.gz",
                gzipBytesWithHeader(
                    "a,b\n1,2\n".encodeToByteArray(),
                    fname = "report.csv",
                    extra = byteArrayOf(0x01, 0x02, 0x03),
                ),
            )
        val fnameEntry =
            inspectReady(fnameGz, Format.Gzip, archiveFilename = "download.gz").entries.single()
        assertEquals("report.csv", fnameEntry.filename)
        assertEquals("text/csv", fnameEntry.mimeType)

        val evilFnameGz =
            writeFile(
                "evil-fname.gz",
                gzipBytesWithHeader(input = "safe".encodeToByteArray(), fname = "../../etc/passwd"),
            )
        val evilEntry =
            inspectReady(evilFnameGz, Format.Gzip, archiveFilename = "download.gz").entries.single()
        assertEquals("download", evilEntry.filename)

        // A .gz wrapping a valid TAR archive auto-expands as ArchiveFormat.TarGz.
        val tarInsideGz =
            writeTarGz("backup.gz", tarEntry("nested/hello.txt", "from tar inside gz"))
        val tarIndex = inspectReady(tarInsideGz, Format.Gzip, archiveFilename = "backup.gz")
        assertEquals(Format.TarGz, tarIndex.format)
        assertEquals(listOf("nested/hello.txt"), tarIndex.entries.map { it.normalizedPath })
        assertText("from tar inside gz", tarInsideGz, tarIndex.entries.single(), tarIndex.format)

        // Bomb, oversized, and corrupt standalone .gz files fail closed with matching results.
        fun inspectLimited(name: String, bytes: ByteArray, limit: Long) =
            TarArchiveReader.inspectGzipFile(
                file = writeFile(name, gzipBytes(bytes)),
                archiveFilename = name,
                maxUncompressedStreamBytes = limit,
            )
        val actual = inspectLimited("bomb.bin.gz", ByteArray(2 * 1024 * 1024), 512L * 1024)
        assertEquals(ZipInspectResult.Unsafe, actual)
        val noisy = ByteArray(256 * 1024).also { Random(99L).nextBytes(it) }
        val expected = ZipInspectResult.Oversized
        assertEquals(expected, inspectLimited("big-normal.bin.gz", noisy, 128L * 1024))
        val rawValidGz = gzipBytes("hello".toByteArray())
        assertInspect(
            ZipInspectResult.Corrupt,
            writeFile("corrupt.txt.gz", rawValidGz.copyOf(rawValidGz.size - 4)),
            Format.Gzip,
        )
        assertInspect(
            ZipInspectResult.Corrupt,
            writeFile("not-a-gzip.txt.gz", "plain text".toByteArray()),
            Format.Gzip,
        )
    }
}
