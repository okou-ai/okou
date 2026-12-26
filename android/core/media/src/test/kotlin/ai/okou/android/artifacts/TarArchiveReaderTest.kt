package ai.okou.android.artifacts

import ai.okou.android.artifacts.ArchiveFormat as Format
import ai.okou.android.artifacts.ZipArchiveReader as ZipReader
import ai.okou.android.artifacts.ZipTextExtractResult as TextResult
import com.sun.management.ThreadMXBean
import java.io.*
import java.lang.management.ManagementFactory
import java.nio.charset.Charset
import java.util.Random
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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

    private fun paxRecord(key: String, value: String): ByteArray {
        val tail = " $key=$value\n".toByteArray(Charsets.UTF_8)
        var digits = 1
        while (true) {
            val total = digits + tail.size
            val text = total.toString()
            if (text.length == digits) return text.toByteArray(Charsets.US_ASCII) + tail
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
    fun detectsSystemSupportedArchiveFormatsAndEnforcesExclusions() {
        val binary = "application/octet-stream"
        fun checkFormat(expected: Format?, mime: String, vararg names: String) {
            for (name in names) assertEquals(
                "$mime / $name",
                expected,
                detectArchiveFormat(mime, name),
            )
        }
        checkFormat(Format.Zip, "application/zip", "bundle.bin")
        checkFormat(Format.Zip, binary, "bundle.ZIP")
        checkFormat(Format.Zip, "application/java-archive", "library.jar")
        checkFormat(Format.Tar, "application/x-tar", "backup")
        checkFormat(Format.Tar, "application/tar", "backup.tar")
        checkFormat(Format.Tar, "application/x-gtar", "backup.tar", "backup")
        checkFormat(Format.Tar, "", "backup.tar")
        checkFormat(Format.TarGz, "application/gzip", "release.tar.gz")
        checkFormat(Format.TarGz, "application/x-gzip", "release.TGZ")
        checkFormat(Format.TarGz, "application/x-gtar", "release.tar.gz", "release.tgz")
        checkFormat(Format.TarGz, "application/x-tar", "release.tar.gz")
        checkFormat(Format.TarGz, "application/x-compressed-tar", "archive")
        checkFormat(Format.TarGz, "application/tar+gzip", "archive")
        checkFormat(Format.TarGz, binary, "dir/release.tar.gz")
        checkFormat(Format.Gzip, "application/gzip", "app.log.gz", "notes.gz", "blob")
        checkFormat(Format.Gzip, "application/x-gzip", "dump.sql.gz")
        checkFormat(Format.Gzip, binary, "app.log.gz")
        checkFormat(Format.Gzip, "", "APP.LOG.GZ")
        checkFormat(
            Format.Zip,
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

        val index = inspectReady(tar, Format.Tar)
        assertEquals(Format.Tar, index.format)
        assertEquals(listOf("", "docs", "src/app"), index.groups.map { it.directoryPath })
        val expected = listOf("README.md", "docs/notes.txt", "src/app/main.kt")
        assertEquals(expected, index.entries.map { it.normalizedPath })

        assertText("fun main() {}", tar, index.entries.last(), Format.Tar)
    }

    @Test
    fun inspectsAndExtractsGzippedTarWithLeadingDotSlashAndMultiMemberGzip() {
        val tarEntries =
            listOf(RawTarEntry("./", typeflag = '5'), tarEntry("./README.md", "Member one"))
        val part1 = buildTarBytes(tarEntries, trailingZeroBlocks = 0)
        val part2 = buildTarBytes(listOf(tarEntry("././sub/data.json", """{"ok":true}""")))
        val multiMember = writeFile("multi.tar.gz", gzipBytes(part1) + gzipBytes(part2))

        val index = inspectReady(multiMember, Format.TarGz)
        assertEquals(Format.TarGz, index.format)
        assertEquals(listOf("README.md", "sub/data.json"), index.entries.map { it.normalizedPath })
        assertText("""{"ok":true}""", multiMember, index.entries[1], Format.TarGz)
    }

    @Test
    fun supportsPaxPerEntryAndGlobalUtf8LongPathsAndSizes() {
        val longUtf8Path = "文档/" + "a".repeat(110) + "/报告=v1.txt"
        val payload = "PAX payload content".toByteArray(Charsets.UTF_8)
        val tarGz =
            writeTarGz(
                "pax.tgz",
                RawTarEntry("pax_global", paxRecord("size", payload.size.toString()), 'g'),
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

        val index = inspectReady(tarGz, Format.TarGz)
        assertEquals(2, index.entries.size)
        val paxEntry = index.entries.first { it.filename == "报告=v1.txt" }
        assertEquals(longUtf8Path, paxEntry.normalizedPath)
        assertText("PAX payload content", tarGz, paxEntry, Format.TarGz)
        assertText("ok", tarGz, index.entries.first { it.filename == "second.txt" }, Format.TarGz)

        val badHeader = RawTarEntry("PaxHeaders/bad", "4 =\n".toByteArray(Charsets.US_ASCII), 'x')
        val emptyKeyPax = writeTar("bad-pax.tar", badHeader, tarEntry("a.txt", "a"))
        assertInspect(ZipInspectResult.Corrupt, emptyKeyPax, Format.Tar)
    }

    @Test
    fun supportsGnuLongLinkAndClearsPerEntryMetadataAfterSkippedNonRegularEntries() {
        val longName = "deep/" + "segment_".repeat(16) + "notes.txt"
        val longTarget = "targets/" + "link_".repeat(24) + "dest.txt"
        val gnuMagic = "ustar ".toByteArray(Charsets.US_ASCII)
        val rawBytes =
            buildTarBytes(
                listOf(
                    // A symlink with PAX path and GNU LongLink target must not leak or desync.
                    RawTarEntry("PaxHeaders/link", paxRecord("path", "leaked/symlink.txt"), 'x'),
                    tarEntry(
                        "././@LongLink",
                        longTarget + "\u0000",
                        typeflag = 'K',
                        magic = gnuMagic,
                    ),
                    RawTarEntry("link", typeflag = '2'),
                    // GNU LongName for a real regular file.
                    tarEntry(
                        "././@LongLink",
                        longName + "\u0000",
                        typeflag = 'L',
                        magic = gnuMagic,
                    ),
                    tarEntry(
                        "short",
                        "gnu body",
                        magic = gnuMagic,
                        // Non-ustar prefix area carries GNU atime/ctime bytes; must be ignored.
                        prefix = "1234567890",
                    ),
                ),
            )
        val tar = writeFile("gnu.tar", rawBytes)
        val tarGz = writeFile("gnu.tar.gz", gzipBytes(rawBytes))

        val plainIndex = inspectReady(tar, Format.Tar)
        val gzipIndex = inspectReady(tarGz, Format.TarGz)
        assertEquals(plainIndex.copy(format = Format.TarGz), gzipIndex)
        assertEquals(listOf(longName), plainIndex.entries.map { it.normalizedPath })
        assertText("gnu body", tar, plainIndex.entries.single(), Format.Tar)
        assertText("gnu body", tarGz, gzipIndex.entries.single(), Format.TarGz)
    }

    @Test
    fun supportsGnuBase256SizeAndLegacySignedHeaderChecksums() {
        val payload = "base256-ok".toByteArray()
        val base256Size =
            ByteArray(12).apply {
                this[0] = 0x80.toByte()
                this[11] = payload.size.toByte()
            }
        val rawTarEntry =
            RawTarEntry("café.txt", payload, sizeOverride = base256Size, signedChecksum = true)
        val tar = writeTar("legacy.tar", rawTarEntry)
        val entry = inspectReady(tar, Format.Tar).entries.single()
        assertEquals("café.txt", entry.normalizedPath)
        assertText("base256-ok", tar, entry, Format.Tar)

        val negativeSize = ByteArray(12) { 0xFF.toByte() }
        val invalid = writeTar("negative.tar", RawTarEntry("bad.txt", sizeOverride = negativeSize))
        assertInspect(ZipInspectResult.Corrupt, invalid, Format.Tar)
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
    fun detectsTruncatedOrCorruptGzipTrailerDuringInspect() {
        val validGzip = gzipBytes(buildTarBytes(listOf(tarEntry("a.txt", "hello"))))
        val flippedCrc =
            validGzip.copyOf().also {
                it[it.lastIndex - 5] = (it[it.lastIndex - 5].toInt() xor 0xFF).toByte()
            }
        val file = writeFile("bad-crc.tar.gz", flippedCrc)
        assertInspect(ZipInspectResult.Corrupt, file, Format.TarGz)
        assertInspect(
            ZipInspectResult.Corrupt,
            writeFile("truncated.tar.gz", validGzip.copyOf(validGzip.size - 4)),
            Format.TarGz,
        )

        // Truncated uncompressed TAR payload/padding inside a valid gzip envelope fails closed.
        val truncatedPayload =
            buildTarBytes(listOf(tarEntry("cut.txt", "0123456789")), trailingZeroBlocks = 0)
                .copyOf(512 + 4)
        assertInspect(
            ZipInspectResult.Corrupt,
            writeFile("truncated-payload.tar.gz", gzipBytes(truncatedPayload)),
            Format.TarGz,
        )
        val paxPayload = paxRecord("path", "dir/file.txt")
        val paxTar =
            buildTarBytes(
                listOf(
                    RawTarEntry("PaxHeaders/file", paxPayload, 'x'),
                    tarEntry("placeholder.txt", "body"),
                ),
                trailingZeroBlocks = 0,
            )
        assertInspect(
            ZipInspectResult.Corrupt,
            writeFile(
                "truncated-pax-pad.tar.gz",
                gzipBytes(paxTar.copyOf(512 + paxPayload.size + 4)),
            ),
            Format.TarGz,
        )
        val gnuLinkTar =
            buildTarBytes(
                listOf(
                    tarEntry(
                        "././@LongLink",
                        "target-name\u0000",
                        typeflag = 'K',
                        magic = "ustar ".toByteArray(Charsets.US_ASCII),
                    ),
                    RawTarEntry("link", typeflag = '2'),
                ),
                trailingZeroBlocks = 0,
            )
        assertInspect(
            ZipInspectResult.Corrupt,
            writeFile("truncated-gnu-link.tar.gz", gzipBytes(gnuLinkTar.copyOf(512 + 4))),
            Format.TarGz,
        )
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
    fun indexesManySmallTarGzEntriesMatchingPlainTarWithBoundedAllocations() {
        val largeBody = "large-entry-" + "x".repeat(20 * 1024)
        val entries = buildList {
            for (i in 0 until MAX_ZIP_ENTRIES) {
                val path = "dir-${i % 10}/file-$i.txt"
                val body = if (i == 0) largeBody else "entry-$i-" + "a".repeat(380)
                if (i % 10 == 0) {
                    add(RawTarEntry("PaxHeaders/file-$i", paxRecord("path", path), 'x'))
                    add(tarEntry("placeholder-$i.txt", body))
                } else {
                    add(tarEntry(path, body))
                }
            }
        }
        val rawTarBytes = buildTarBytes(entries)
        val plainTar = writeFile("many-small.tar", rawTarBytes)
        val gzipTar = writeFile("many-small.tar.gz", gzipBytes(rawTarBytes))

        val plainIndex = inspectReady(plainTar, Format.Tar)
        val gzipIndex = inspectReady(gzipTar, Format.TarGz)
        assertEquals(MAX_ZIP_ENTRIES, gzipIndex.entries.size)
        assertEquals(plainIndex.copy(format = Format.TarGz), gzipIndex)

        val firstEntry = gzipIndex.entries.first { it.normalizedPath == "dir-0/file-0.txt" }
        val lastIndex = MAX_ZIP_ENTRIES - 1
        val lastPath = "dir-${lastIndex % 10}/file-$lastIndex.txt"
        val lastEntry = gzipIndex.entries.first { it.normalizedPath == lastPath }
        assertText(largeBody, gzipTar, firstEntry, Format.TarGz)
        assertText("entry-$lastIndex-" + "a".repeat(380), gzipTar, lastEntry, Format.TarGz)
        assertInspect(
            ZipInspectResult.TooManyEntries,
            gzipTar,
            Format.TarGz,
            maxEntries = MAX_ZIP_ENTRIES - 1,
        )

        var activeChecks = 0
        assertThrows(CancellationException::class.java) {
            ZipReader.inspect(
                file = gzipTar,
                format = Format.TarGz,
                checkActive = {
                    if (++activeChecks >= 12) throw CancellationException("cancelled mid-scan")
                },
            )
        }

        // Concurrent inspections keep independent buffers and produce exact indexes.
        val secondEntries =
            List(100) { i -> tarEntry("alt/item-$i.txt", "alt-$i-" + "b".repeat(380)) }
        val secondRawBytes = buildTarBytes(secondEntries)
        val secondPlainIndex = inspectReady(writeFile("second.tar", secondRawBytes), Format.Tar)
        val secondGzipTar = writeFile("second.tar.gz", gzipBytes(secondRawBytes))
        val ready = CountDownLatch(2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val futures =
                executor.invokeAll(
                    listOf(
                        Callable {
                            ready.countDown()
                            assertTrue(ready.await(5, TimeUnit.SECONDS))
                            inspectReady(gzipTar, Format.TarGz)
                        },
                        Callable {
                            ready.countDown()
                            assertTrue(ready.await(5, TimeUnit.SECONDS))
                            inspectReady(secondGzipTar, Format.TarGz)
                        },
                    ),
                )
            assertEquals(gzipIndex, futures[0].get(10, TimeUnit.SECONDS))
            assertEquals(
                secondPlainIndex.copy(format = Format.TarGz),
                futures[1].get(10, TimeUnit.SECONDS),
            )
        } finally {
            executor.shutdownNow()
        }

        val threadBean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
        if (
            threadBean != null &&
                threadBean.isThreadAllocatedMemorySupported &&
                threadBean.isThreadAllocatedMemoryEnabled
        ) {
            fun minInspectBytes(file: File, format: Format): Long {
                var minBytes = Long.MAX_VALUE
                repeat(3) {
                    val before = threadBean.currentThreadAllocatedBytes
                    val measured = inspectReady(file, format)
                    val allocated = threadBean.currentThreadAllocatedBytes - before
                    assertEquals(MAX_ZIP_ENTRIES, measured.entries.size)
                    minBytes = minOf(minBytes, allocated)
                }
                return minBytes
            }
            assertEquals(plainIndex, inspectReady(plainTar, Format.Tar))
            assertEquals(gzipIndex, inspectReady(gzipTar, Format.TarGz))
            val plainAllocatedBytes = minInspectBytes(plainTar, Format.Tar)
            val gzipAllocatedBytes = minInspectBytes(gzipTar, Format.TarGz)
            val gzipOverheadBytes = gzipAllocatedBytes - plainAllocatedBytes
            assertTrue(
                "Expected bounded tar.gz overhead, got $gzipOverheadBytes bytes " +
                    "(gzip=$gzipAllocatedBytes, plain=$plainAllocatedBytes)",
                gzipOverheadBytes < 2L * 1024 * 1024,
            )
        }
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

    @Test
    fun indexesPosixContiguousTarEntriesAndRecoversTransparentlyDecompressedTarGz() {
        val decompressedTarGz =
            writeTar(
                "proxy-decompressed.tar.gz",
                tarEntry("contiguous.txt", "contiguous payload", typeflag = '7'),
            )
        val index = inspectReady(decompressedTarGz, Format.TarGz)
        assertEquals(Format.Tar, index.format)
        val entry = index.entries.single()
        assertEquals("contiguous.txt", entry.filename)
        assertText("contiguous payload", decompressedTarGz, entry, index.format)

        val tooManyTarGz =
            writeTar("proxy-too-many.tar.gz", tarEntry("a.txt", "a"), tarEntry("b.txt", "b"))
        assertInspect(ZipInspectResult.TooManyEntries, tooManyTarGz, Format.TarGz, maxEntries = 1)
        val file = writeFile("zeros.tar.gz", ByteArray(1024))
        assertInspect(ZipInspectResult.Corrupt, file, Format.TarGz)
    }

    @Test
    fun decodesPlainUtf8StripsBomAndRejectsNulBytes() {
        val withBom =
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "hello".encodeToByteArray()
        assertEquals("hello", decodeBoundedUtf8Text(withBom, truncated = false))
        assertEquals("", decodeBoundedUtf8Text(byteArrayOf(), truncated = false))
        val bytes = byteArrayOf('a'.code.toByte(), 0, 'b'.code.toByte())
        assertNull(decodeBoundedUtf8Text(bytes, truncated = false))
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
                val diagnostic = "$value minus $drop"
                assertEquals(diagnostic, prefix, decodeBoundedUtf8Text(cut, truncated = true))
                assertEquals("$prefix\uFFFD", decodeBoundedUtf8Text(cut, truncated = false))
            }
        }

        // Buffer containing only an incomplete lead/continuation sequence decodes to empty.
        val actual =
            decodeBoundedUtf8Text(byteArrayOf(0xE4.toByte(), 0xB8.toByte()), truncated = true)
        assertEquals("", actual)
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
