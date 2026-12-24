package ai.okou.android.artifacts

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.Random
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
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
        if (spec.sizeOverride != null) {
            spec.sizeOverride.copyInto(header, destinationOffset = 124)
        } else {
            writeOctal(header, 124, 12, spec.payload.size.toLong())
        }
        writeOctal(header, 136, 12, 1_700_000_000L)
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = spec.typeflag.code.toByte()
        spec.magic.copyInto(header, destinationOffset = 257)
        if (spec.magic.contentEquals(ustarMagicBytes)) {
            header[263] = '0'.code.toByte()
            header[264] = '0'.code.toByte()
        }
        if (spec.prefix.isNotEmpty()) {
            spec.prefix.copyInto(
                header,
                destinationOffset = 345,
                endIndex = minOf(spec.prefix.size, 155),
            )
        }
        var sum = 0L
        for (b in header) {
            sum += if (spec.signedChecksum) b.toInt().toLong() else (b.toInt() and 0xFF).toLong()
        }
        if (spec.corruptChecksum) sum += 7L
        val octal = sum.toString(8).padStart(6, '0')
        writeAscii(header, 148, octal)
        header[154] = 0
        header[155] = ' '.code.toByte()
        return header
    }

    private fun writeAscii(target: ByteArray, offset: Int, text: String) {
        val bytes = text.toByteArray(Charsets.US_ASCII)
        bytes.copyInto(target, destinationOffset = offset)
    }

    private fun writeOctal(target: ByteArray, offset: Int, length: Int, value: Long) {
        val digits = value.toString(8).padStart(length - 1, '0')
        writeAscii(target, offset, digits)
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

    private fun paxRecord(key: String, value: String): ByteArray {
        val tail = " $key=$value\n".toByteArray(Charsets.UTF_8)
        var digits = 1
        while (true) {
            val total = digits + tail.size
            val text = total.toString()
            if (text.length == digits) {
                return text.toByteArray(Charsets.US_ASCII) + tail
            }
            digits = text.length
        }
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
        format: ArchiveFormat,
        archiveFilename: String = file.name,
    ): ZipArchiveIndex {
        val result =
            ZipArchiveReader.inspect(file, format = format, archiveFilename = archiveFilename)
        assertTrue("Expected Ready, got $result", result is ZipInspectResult.Ready)
        return (result as ZipInspectResult.Ready).index
    }

    private fun assertInspect(
        expected: ZipInspectResult,
        file: File,
        format: ArchiveFormat,
        maxEntries: Int = MAX_ZIP_ENTRIES,
    ) =
        assertEquals(
            expected,
            ZipArchiveReader.inspect(file, maxEntries = maxEntries, format = format),
        )

    private fun extractText(
        file: File,
        entry: ZipArchiveEntry,
        format: ArchiveFormat,
        maxBytes: Long = MAX_ZIP_TEXT_BYTES,
        checkActive: () -> Unit = {},
    ) =
        ZipArchiveReader.extractEntryToText(
            archiveFile = file,
            entry = entry,
            maxBytes = maxBytes,
            checkActive = checkActive,
            format = format,
        )

    private fun assertText(
        expected: String,
        file: File,
        entry: ZipArchiveEntry,
        format: ArchiveFormat,
    ) =
        assertEquals(
            entry.toString(),
            ZipTextExtractResult.Ready(expected),
            extractText(file, entry, format),
        )

    @Test
    fun detectsSystemSupportedArchiveFormatsAndEnforcesExclusions() {
        val binary = "application/octet-stream"
        fun checkFormat(expected: ArchiveFormat?, mime: String, vararg names: String) {
            for (name in names) assertEquals(
                "$mime / $name",
                expected,
                detectArchiveFormat(mime, name),
            )
        }
        checkFormat(ArchiveFormat.Zip, "application/zip", "bundle.bin")
        checkFormat(ArchiveFormat.Zip, binary, "bundle.ZIP")
        checkFormat(ArchiveFormat.Zip, "application/java-archive", "library.jar")
        checkFormat(ArchiveFormat.Tar, "application/x-tar", "backup")
        checkFormat(ArchiveFormat.Tar, "application/tar", "backup.tar")
        checkFormat(ArchiveFormat.Tar, "application/x-gtar", "backup.tar", "backup")
        checkFormat(ArchiveFormat.Tar, "", "backup.tar")
        checkFormat(ArchiveFormat.TarGz, "application/gzip", "release.tar.gz")
        checkFormat(ArchiveFormat.TarGz, "application/x-gzip", "release.TGZ")
        checkFormat(ArchiveFormat.TarGz, "application/x-gtar", "release.tar.gz", "release.tgz")
        checkFormat(ArchiveFormat.TarGz, "application/x-tar", "release.tar.gz")
        checkFormat(ArchiveFormat.TarGz, "application/x-compressed-tar", "archive")
        checkFormat(ArchiveFormat.TarGz, "application/tar+gzip", "archive")
        checkFormat(ArchiveFormat.TarGz, binary, "dir/release.tar.gz")
        checkFormat(ArchiveFormat.Gzip, "application/gzip", "app.log.gz", "notes.gz", "blob")
        checkFormat(ArchiveFormat.Gzip, "application/x-gzip", "dump.sql.gz")
        checkFormat(ArchiveFormat.Gzip, binary, "app.log.gz")
        checkFormat(ArchiveFormat.Gzip, "", "APP.LOG.GZ")
        checkFormat(
            ArchiveFormat.Zip,
            binary,
            "lib.jar",
            "app.war",
            "svc.ear",
            "sdk.aar",
            "pkg.whl",
            "mod.egg",
            "issue.cbz",
            "dep.nupkg",
            "ext.vsix",
            "addon.xpi",
            "ios.ipa",
        )

        // Installers, office/ebook ZIP docs, bare suffixes, and unrelated types stay excluded.
        val excludedFiles =
            listOf(
                "app.apk",
                "bundle.xapk",
                "split.apks",
                "split.apkm",
                "report.docx",
                "sheet.xlsx",
                "deck.pptx",
                "book.epub",
                "doc.odt",
                "note.pages",
            )
        for (name in excludedFiles) {
            checkFormat(null, binary, name)
            checkFormat(null, "application/zip", name)
        }
        checkFormat(null, "application/vnd.android.package-archive", "release.bin")
        checkFormat(null, "text/plain", "app.log.gz")
        checkFormat(
            null,
            binary,
            ".tar.gz",
            ".tgz",
            ".gz",
            ".jar",
            "archive.7z",
            "archive.rar",
            "data.bin",
        )
    }

    @Test
    fun inspectsAndExtractsPlainTarWithUstarPrefixAndDirectoryGrouping() {
        val tar =
            writeTar(
                "project.tar",
                tarEntry("README.md", "# Root"),
                tarEntry("main.kt", "fun main() {}", prefix = "src/app"),
                tarEntry("notes.txt", "hello docs", prefix = "docs"),
            )

        val index = inspectReady(tar, ArchiveFormat.Tar)
        assertEquals(ArchiveFormat.Tar, index.format)
        assertEquals(3, index.entries.size)
        assertEquals(listOf("", "docs", "src/app"), index.groups.map { it.directoryPath })
        assertEquals(
            listOf("README.md", "docs/notes.txt", "src/app/main.kt"),
            index.entries.map { it.normalizedPath },
        )

        assertText("fun main() {}", tar, index.entries.last(), ArchiveFormat.Tar)
    }

    @Test
    fun inspectsAndExtractsGzippedTarWithLeadingDotSlashAndMultiMemberGzip() {
        val part1 =
            buildTarBytes(
                listOf(RawTarEntry("./", typeflag = '5'), tarEntry("./README.md", "Member one")),
                trailingZeroBlocks = 0,
            )
        val part2 =
            buildTarBytes(
                listOf(tarEntry("././sub/data.json", """{"ok":true}""")),
                trailingZeroBlocks = 2,
            )
        val multiMember = writeFile("multi.tar.gz", gzipBytes(part1) + gzipBytes(part2))

        val index = inspectReady(multiMember, ArchiveFormat.TarGz)
        assertEquals(ArchiveFormat.TarGz, index.format)
        assertEquals(listOf("README.md", "sub/data.json"), index.entries.map { it.normalizedPath })
        assertText("""{"ok":true}""", multiMember, index.entries[1], ArchiveFormat.TarGz)
    }

    @Test
    fun supportsPaxPerEntryAndGlobalUtf8LongPathsAndSizes() {
        val longUtf8Path = "文档/" + "a".repeat(110) + "/报告=v1.txt"
        val payload = "PAX payload content".toByteArray(Charsets.UTF_8)
        val tarGz =
            writeTarGz(
                "pax.tgz",
                RawTarEntry(
                    "pax_global",
                    paxRecord("size", payload.size.toString()),
                    typeflag = 'g',
                ),
                // Directory entry must ignore global PAX size so stream stays aligned.
                RawTarEntry("docs/", typeflag = '5'),
                RawTarEntry("PaxHeaders/file", paxRecord("path", longUtf8Path), typeflag = 'x'),
                RawTarEntry(
                    "truncated-placeholder",
                    payload,
                    // Octal size is 0 so PAX global size takes effect.
                    sizeOverride = "00000000000\u0000".toByteArray(Charsets.US_ASCII),
                ),
                // Unset global PAX size via empty value per POSIX PAX.
                RawTarEntry("pax_global_clear", paxRecord("size", ""), typeflag = 'g'),
                tarEntry("second.txt", "ok"),
            )

        val index = inspectReady(tarGz, ArchiveFormat.TarGz)
        assertEquals(2, index.entries.size)
        val paxEntry = index.entries.first { it.filename == "报告=v1.txt" }
        assertEquals(longUtf8Path, paxEntry.normalizedPath)
        assertText("PAX payload content", tarGz, paxEntry, ArchiveFormat.TarGz)
        val secondEntry = index.entries.first { it.filename == "second.txt" }
        assertText("ok", tarGz, secondEntry, ArchiveFormat.TarGz)

        val emptyKeyPax =
            writeTar(
                "bad-pax.tar",
                RawTarEntry(
                    "PaxHeaders/bad",
                    "4 =\n".toByteArray(Charsets.US_ASCII),
                    typeflag = 'x',
                ),
                tarEntry("a.txt", "a"),
            )
        assertInspect(ZipInspectResult.Corrupt, emptyKeyPax, ArchiveFormat.Tar)
    }

    @Test
    fun supportsGnuLongLinkAndClearsPerEntryMetadataAfterSkippedNonRegularEntries() {
        val longName = "deep/" + "segment_".repeat(16) + "notes.txt"
        val gnuMagic = "ustar ".toByteArray(Charsets.US_ASCII)
        val tar =
            writeTar(
                "gnu.tar",
                // A symlink with a PAX path header must not leak its path to the next file.
                RawTarEntry(
                    "PaxHeaders/link",
                    paxRecord("path", "leaked/symlink.txt"),
                    typeflag = 'x',
                ),
                RawTarEntry("link", typeflag = '2'),
                // GNU LongLink for a real regular file.
                tarEntry("././@LongLink", longName + "\u0000", typeflag = 'L', magic = gnuMagic),
                tarEntry(
                    "short",
                    "gnu body",
                    magic = gnuMagic,
                    // Non-ustar prefix area carries GNU atime/ctime bytes; must be ignored.
                    prefix = "1234567890",
                ),
            )

        val index = inspectReady(tar, ArchiveFormat.Tar)
        assertEquals(listOf(longName), index.entries.map { it.normalizedPath })
        assertText("gnu body", tar, index.entries.single(), ArchiveFormat.Tar)
    }

    @Test
    fun supportsGnuBase256SizeAndLegacySignedHeaderChecksums() {
        val payload = "base256-ok".toByteArray()
        val base256Size =
            ByteArray(12).apply {
                this[0] = 0x80.toByte()
                this[11] = payload.size.toByte()
            }
        val tar =
            writeTar(
                "legacy.tar",
                RawTarEntry(
                    "café.txt",
                    payload,
                    sizeOverride = base256Size,
                    signedChecksum = true,
                ),
            )
        val entry = inspectReady(tar, ArchiveFormat.Tar).entries.single()
        assertEquals("café.txt", entry.normalizedPath)
        assertText("base256-ok", tar, entry, ArchiveFormat.Tar)

        val negativeSize = ByteArray(12) { 0xFF.toByte() }
        val invalid = writeTar("negative.tar", RawTarEntry("bad.txt", sizeOverride = negativeSize))
        assertInspect(ZipInspectResult.Corrupt, invalid, ArchiveFormat.Tar)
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
        assertEquals(
            listOf("sub/keep.txt"),
            inspectReady(mixed, ArchiveFormat.Tar).entries.map { it.normalizedPath },
        )

        assertInspect(
            ZipInspectResult.Corrupt,
            writeTar("only-unsafe.tar", RawTarEntry("../evil.txt", oneByte)),
            ArchiveFormat.Tar,
        )

        val onlyMeta =
            writeTar(
                "only-meta.tar",
                RawTarEntry("./", typeflag = '5'),
                RawTarEntry("._AppleDouble", oneByte),
                RawTarEntry(".DS_Store", oneByte),
            )
        assertInspect(ZipInspectResult.Empty, onlyMeta, ArchiveFormat.Tar)
    }

    @Test
    fun fallsBackToGb18030ForLegacyNonUtf8TarEntryNames() {
        val gb18030 = Charset.forName("GB18030")
        val tar =
            writeTar(
                "gbk.tar",
                RawTarEntry(
                    name = "目录/测试.txt",
                    charset = gb18030,
                    payload = "gbk content".toByteArray(),
                ),
            )
        val index = inspectReady(tar, ArchiveFormat.Tar)
        assertEquals("GB18030", index.charsetName)
        assertEquals("目录/测试.txt", index.entries.single().normalizedPath)
    }

    @Test
    fun keepsLastEntryForDuplicateNormalizedPaths() {
        val tar = writeTar("dups.tar", tarEntry("notes.txt", "old"), tarEntry("./notes.txt", "new"))
        val index = inspectReady(tar, ArchiveFormat.Tar)
        assertText("new", tar, index.entries.single(), ArchiveFormat.Tar)
    }

    @Test
    fun detectsTruncatedOrCorruptGzipTrailerDuringInspect() {
        val validGzip = gzipBytes(buildTarBytes(listOf(tarEntry("a.txt", "hello"))))
        val flippedCrc =
            validGzip.copyOf().also {
                it[it.lastIndex - 5] = (it[it.lastIndex - 5].toInt() xor 0xFF).toByte()
            }
        assertInspect(
            ZipInspectResult.Corrupt,
            writeFile("bad-crc.tar.gz", flippedCrc),
            ArchiveFormat.TarGz,
        )
        assertInspect(
            ZipInspectResult.Corrupt,
            writeFile("truncated.tar.gz", validGzip.copyOf(validGzip.size - 4)),
            ArchiveFormat.TarGz,
        )
    }

    @Test
    fun rejectsCorruptNonTarGzipAndZeroByteFilesAndHandlesEmptyTar() {
        assertInspect(
            ZipInspectResult.Corrupt,
            writeFile("plain.tar.gz", gzipBytes("just plain text, not tar".toByteArray())),
            ArchiveFormat.TarGz,
        )
        assertInspect(
            ZipInspectResult.Corrupt,
            writeFile("zero.tar", ByteArray(0)),
            ArchiveFormat.Tar,
        )
        assertInspect(
            ZipInspectResult.Empty,
            writeFile("empty.tar", ByteArray(1024)),
            ArchiveFormat.Tar,
        )
        assertInspect(
            ZipInspectResult.Corrupt,
            writeTar("bad-sum.tar", tarEntry("a.txt", "abc", corruptChecksum = true)),
            ArchiveFormat.Tar,
        )
        val truncatedPayload =
            writeFile(
                "truncated-payload.tar",
                buildTarBytes(listOf(tarEntry("cut.txt", "0123456789")), trailingZeroBlocks = 0)
                    .copyOf(512 + 4),
            )
        assertInspect(ZipInspectResult.Corrupt, truncatedPayload, ArchiveFormat.Tar)
    }

    @Test
    fun enforcesEntryCountAndUncompressedStreamCeilingVersusGzipBomb() {
        // Legitimate small-file tarball has high zero-padding compression ratio (>100x).
        val manySmall = (1..200).map { i -> tarEntry("src/file-$i.txt", "item-$i") }
        val smallTarGz = writeTarGz("small-files.tar.gz", manySmall)
        assertInspect(
            ZipInspectResult.TooManyEntries,
            smallTarGz,
            ArchiveFormat.TarGz,
            maxEntries = 50,
        )
        assertEquals(200, inspectReady(smallTarGz, ArchiveFormat.TarGz).entries.size)

        // A high-ratio gzip bomb exceeding the stream cap fails closed as Unsafe.
        val bombTarGz =
            writeTarGz("bomb.tar.gz", RawTarEntry("zeros.bin", ByteArray(2 * 1024 * 1024)))
        assertEquals(
            ZipInspectResult.Unsafe,
            TarArchiveReader.inspect(
                file = bombTarGz,
                gzip = true,
                maxUncompressedStreamBytes = 512L * 1024,
            ),
        )

        // A normal-ratio (incompressible) tarball exceeding the stream cap reports Oversized.
        val noisy = ByteArray(256 * 1024).also { Random(42L).nextBytes(it) }
        val bigNormalTarGz = writeTarGz("big-normal.tar.gz", RawTarEntry("noisy.bin", noisy))
        assertEquals(
            ZipInspectResult.Oversized,
            TarArchiveReader.inspect(
                file = bigNormalTarGz,
                gzip = true,
                maxUncompressedStreamBytes = 128L * 1024,
            ),
        )
    }

    @Test
    fun extractEntryToTextTruncatesOversizedTarAndTarGzCleanlyAndRejectsBinaryAndPrematureEof() {
        val prefix = "line1\n" + "a".repeat(22) + "中"
        val textPayload = (prefix + "\nline-tail-that-exceeds-limit").encodeToByteArray()
        val binaryPayload = ByteArray(64) { if (it == 10) 0 else 'x'.code.toByte() }
        val rawTarBytes =
            buildTarBytes(
                listOf(
                    RawTarEntry("empty.txt"),
                    RawTarEntry("oversized.log", textPayload),
                    RawTarEntry("fake.log", binaryPayload),
                ),
            )
        val formats =
            listOf(
                ArchiveFormat.Tar to writeFile("oversized-text.tar", rawTarBytes),
                ArchiveFormat.TarGz to writeFile("oversized-text.tar.gz", gzipBytes(rawTarBytes)),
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
            ) =
                ZipArchiveReader.extractEntryToStream(
                    archiveFile = archiveFile,
                    entry = entry,
                    maxBytes = limit,
                    output = output,
                    format = format,
                )
            val out = ByteArrayOutputStream()
            assertEquals(ZipStreamResult.Ready(0L), stream(emptyEntry, 1024L, out))
            assertArrayEquals(ByteArray(0), out.toByteArray())
            assertEquals(ZipStreamResult.TooLarge, stream(textEntry, 10L))

            val result =
                extractText(archiveFile, textEntry, format, maxBytes = 30L)
                    as ZipTextExtractResult.Ready
            assertTrue(result.truncated)
            assertEquals(30L, result.previewBytes)
            assertEquals(textPayload.size.toLong(), result.totalBytes)
            assertEquals("line1\n" + "a".repeat(22), result.text)

            assertEquals(ZipTextExtractResult.Binary, extractText(archiveFile, binaryEntry, format))
            assertEquals(
                ZipTextExtractResult.Binary,
                extractText(archiveFile, binaryEntry, format, maxBytes = 32L),
            )

            for (limit in listOf(MAX_ZIP_TEXT_BYTES, 30L)) {
                assertThrows(CancellationException::class.java) {
                    extractText(archiveFile, textEntry, format, limit) {
                        throw CancellationException("cancelled at limit $limit")
                    }
                }
            }

            // Premature EOF before maxBytes + 1 bytes fails cleanly for both plain and gzipped TAR.
            val prematureLimit = rawTarBytes.size.toLong() + 100L
            val prematureEntry = textEntry.copy(uncompressedSize = prematureLimit + 4096L)
            assertEquals(
                ZipTextExtractResult.Failed,
                extractText(archiveFile, prematureEntry, format, maxBytes = prematureLimit),
            )
        }
    }

    @Test
    fun inspectsAndExtractsStandaloneGzipWithFnameTarAutoDetectTruncationAndSafety() {
        // Standalone .gz from an opaque cache file derives its entry name from archiveFilename.
        val logText = "line1\n" + "a".repeat(22) + "中\nline-tail-exceeding-limit"
        val opaqueGz = writeFile("cache-opaque.tmp", gzipBytes(logText.encodeToByteArray()))
        val logIndex = inspectReady(opaqueGz, ArchiveFormat.Gzip, archiveFilename = "server.log.gz")
        assertEquals(ArchiveFormat.Gzip, logIndex.format)
        val logEntry = logIndex.entries.single()
        assertEquals("server.log", logEntry.filename)
        assertEquals(ZipEntryKind.Document, logEntry.kind)
        assertEquals("text/plain", logEntry.mimeType)
        assertEquals(logText.encodeToByteArray().size.toLong(), logEntry.uncompressedSize)
        assertText(logText, opaqueGz, logEntry, ArchiveFormat.Gzip)
        val truncated =
            extractText(opaqueGz, logEntry, ArchiveFormat.Gzip, maxBytes = 30L)
                as ZipTextExtractResult.Ready
        assertTrue(truncated.truncated)
        assertEquals(30L, truncated.previewBytes)
        assertEquals(logText.encodeToByteArray().size.toLong(), truncated.totalBytes)
        assertEquals("line1\n" + "a".repeat(22), truncated.text)

        // 0-byte standalone .gz produces 1 empty entry and validates EOF on extraction.
        val emptyGz = writeFile("empty.txt.gz", gzipBytes(ByteArray(0)))
        val emptyEntry = inspectReady(emptyGz, ArchiveFormat.Gzip).entries.single()
        assertEquals("empty.txt", emptyEntry.filename)
        assertEquals(0L, emptyEntry.uncompressedSize)
        assertText("", emptyGz, emptyEntry, ArchiveFormat.Gzip)

        // Binary standalone .gz is rejected by text preview.
        val binaryGz = writeFile("fake.log.gz", gzipBytes(byteArrayOf(0x41, 0x00, 0x42, 0x43)))
        assertEquals(
            ZipTextExtractResult.Binary,
            extractText(
                binaryGz,
                inspectReady(binaryGz, ArchiveFormat.Gzip).entries.single(),
                ArchiveFormat.Gzip,
            ),
        )

        // Multi-member standalone .gz concatenates members accurately.
        val multiGz =
            writeFile(
                "multi.txt.gz",
                gzipBytes("alpha-".encodeToByteArray()) + gzipBytes("beta".encodeToByteArray()),
            )
        assertText(
            "alpha-beta",
            multiGz,
            inspectReady(multiGz, ArchiveFormat.Gzip).entries.single(),
            ArchiveFormat.Gzip,
        )

        // RFC 1952 FNAME with FEXTRA recovers inner filename when archive stem has no extension;
        // traversal in FNAME is rejected safely.
        val fnameGz =
            writeFile(
                "archive-with-fname.gz",
                gzipBytesWithHeader(
                    input = "a,b\n1,2\n".encodeToByteArray(),
                    fname = "report.csv",
                    extra = byteArrayOf(0x01, 0x02, 0x03),
                ),
            )
        val fnameEntry =
            inspectReady(fnameGz, ArchiveFormat.Gzip, archiveFilename = "download.gz")
                .entries
                .single()
        assertEquals("report.csv", fnameEntry.filename)
        assertEquals("text/csv", fnameEntry.mimeType)

        val evilFnameGz =
            writeFile(
                "evil-fname.gz",
                gzipBytesWithHeader(
                    input = "safe".encodeToByteArray(),
                    fname = "../../etc/passwd",
                ),
            )
        val evilEntry =
            inspectReady(evilFnameGz, ArchiveFormat.Gzip, archiveFilename = "download.gz")
                .entries
                .single()
        assertEquals("download", evilEntry.filename)

        // A .gz wrapping a valid TAR archive auto-expands as ArchiveFormat.TarGz.
        val tarInsideGz =
            writeTarGz("backup.gz", tarEntry("nested/hello.txt", "from tar inside gz"))
        val tarIndex = inspectReady(tarInsideGz, ArchiveFormat.Gzip, archiveFilename = "backup.gz")
        assertEquals(ArchiveFormat.TarGz, tarIndex.format)
        assertEquals(listOf("nested/hello.txt"), tarIndex.entries.map { it.normalizedPath })
        assertText("from tar inside gz", tarInsideGz, tarIndex.entries.single(), tarIndex.format)

        // Bomb, oversized, and corrupt standalone .gz files fail closed with matching results.
        fun inspectLimited(name: String, bytes: ByteArray, limit: Long) =
            TarArchiveReader.inspectGzipFile(
                file = writeFile(name, gzipBytes(bytes)),
                archiveFilename = name,
                maxUncompressedStreamBytes = limit,
            )
        assertEquals(
            ZipInspectResult.Unsafe,
            inspectLimited("bomb.bin.gz", ByteArray(2 * 1024 * 1024), 512L * 1024),
        )
        val noisy = ByteArray(256 * 1024).also { Random(99L).nextBytes(it) }
        assertEquals(
            ZipInspectResult.Oversized,
            inspectLimited("big-normal.bin.gz", noisy, 128L * 1024),
        )
        val rawValidGz = gzipBytes("hello".toByteArray())
        assertInspect(
            ZipInspectResult.Corrupt,
            writeFile("corrupt.txt.gz", rawValidGz.copyOf(rawValidGz.size - 4)),
            ArchiveFormat.Gzip,
        )
        assertInspect(
            ZipInspectResult.Corrupt,
            writeFile("not-a-gzip.txt.gz", "plain text".toByteArray()),
            ArchiveFormat.Gzip,
        )
    }

    @Test
    fun indexesPosixContiguousTarEntriesAndRecoversTransparentlyDecompressedTarGz() {
        val decompressedTarGz =
            writeTar(
                "proxy-decompressed.tar.gz",
                tarEntry("contiguous.txt", "contiguous payload", typeflag = '7'),
            )
        val index = inspectReady(decompressedTarGz, ArchiveFormat.TarGz)
        assertEquals(ArchiveFormat.Tar, index.format)
        val entry = index.entries.single()
        assertEquals("contiguous.txt", entry.filename)
        assertText("contiguous payload", decompressedTarGz, entry, index.format)

        val tooManyTarGz =
            writeTar("proxy-too-many.tar.gz", tarEntry("a.txt", "a"), tarEntry("b.txt", "b"))
        assertInspect(
            ZipInspectResult.TooManyEntries,
            tooManyTarGz,
            ArchiveFormat.TarGz,
            maxEntries = 1,
        )
        assertInspect(
            ZipInspectResult.Corrupt,
            writeFile("zeros.tar.gz", ByteArray(1024)),
            ArchiveFormat.TarGz,
        )
    }

    @Test
    fun decodesPlainUtf8StripsBomAndRejectsNulBytes() {
        val withBom =
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "hello".encodeToByteArray()
        assertEquals("hello", decodeBoundedUtf8Text(withBom, truncated = false))
        assertEquals("", decodeBoundedUtf8Text(byteArrayOf(), truncated = false))
        assertNull(
            decodeBoundedUtf8Text(
                byteArrayOf('a'.code.toByte(), 0, 'b'.code.toByte()),
                truncated = false,
            ),
        )
        assertNull(decodeBoundedUtf8Text(byteArrayOf(0), truncated = true))
    }

    @Test
    fun trimsIncompleteTrailingMultiByteUtf8SequencesOnlyWhenTruncated() {
        for ((prefix, suffix) in listOf("a" to "é", "hi" to "中", "ok" to "😀")) {
            val value = prefix + suffix
            val bytes = value.encodeToByteArray()
            assertEquals(value, decodeBoundedUtf8Text(bytes, truncated = true))
            for (drop in 1 until suffix.encodeToByteArray().size) {
                val cut = bytes.copyOf(bytes.size - drop)
                assertEquals(
                    "$value minus $drop",
                    prefix,
                    decodeBoundedUtf8Text(cut, truncated = true),
                )
                assertEquals("$prefix\uFFFD", decodeBoundedUtf8Text(cut, truncated = false))
            }
        }

        // Buffer containing only an incomplete lead/continuation sequence decodes to empty.
        assertEquals(
            "",
            decodeBoundedUtf8Text(byteArrayOf(0xE4.toByte(), 0xB8.toByte()), truncated = true),
        )
    }

    @Test
    fun isSvgDocumentMatchesRootSvgAndRejectsHtmlXmlMarkdownAndBinary() {
        val prologSvg =
            "\uFEFF  <?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                "<!-- icon -->\n" +
                "<!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" " +
                "\"http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd\">\n" +
                "<svg viewBox=\"0 0 10 10\"/>"
        listOf(
                "plain.svg" to
                    """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><rect/></svg>""",
                "prolog.svg" to prologSvg,
                "subset.svg" to "<!DOCTYPE svg[<!ENTITY a \"b\">]><svg viewBox=\"0 0 4 4\"/>",
            )
            .forEach { (name, content) ->
                assertTrue(name, isSvgDocument(writeFile(name, content)))
            }

        listOf(
                "upper.svg" to "<SVG viewBox=\"0 0 10 10\"/>",
                "page.html" to "<!DOCTYPE html><html><body><svg></svg></body></html>",
                "frag.html" to "<html><svg/></html>",
                "doc.md" to "# Title\n<svg></svg>",
                "data.xml" to """<?xml version="1.0"?><root><svg/></root>""",
                "prefix.txt" to "<svgfoo></svgfoo>",
                "pdf.bin" to "%PDF-1.7",
                "empty.bin" to "",
            )
            .forEach { (name, content) ->
                assertFalse(name, isSvgDocument(writeFile(name, content)))
            }
        assertFalse(isSvgDocument(writeFile("nul.bin", byteArrayOf('<'.code.toByte(), 0))))
        assertFalse(isSvgDocument(File(temporary.root, "missing.svg")))
    }
}
