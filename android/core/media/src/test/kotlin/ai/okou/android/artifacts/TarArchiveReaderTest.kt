package ai.okou.android.artifacts

import ai.okou.android.api.imageVersion
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.Random
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TarArchiveReaderTest {
    @get:Rule val temporary = TemporaryFolder()

    private val ustarMagicBytes =
        byteArrayOf(
            'u'.code.toByte(),
            's'.code.toByte(),
            't'.code.toByte(),
            'a'.code.toByte(),
            'r'.code.toByte(),
            0,
        )

    private class RawTarEntry(
        val name: ByteArray,
        val payload: ByteArray = ByteArray(0),
        val typeflag: Byte = '0'.code.toByte(),
        val prefix: ByteArray = ByteArray(0),
        val magic: ByteArray =
            byteArrayOf(
                'u'.code.toByte(),
                's'.code.toByte(),
                't'.code.toByte(),
                'a'.code.toByte(),
                'r'.code.toByte(),
                0,
            ),
        val sizeOverride: ByteArray? = null,
        val signedChecksum: Boolean = false,
        val corruptChecksum: Boolean = false,
    )

    private fun tarEntry(
        name: String,
        payload: ByteArray,
        typeflag: Char = '0',
        prefix: String = "",
        magic: ByteArray = ustarMagicBytes,
        sizeOverride: ByteArray? = null,
        signedChecksum: Boolean = false,
        corruptChecksum: Boolean = false,
    ) =
        RawTarEntry(
            name = name.toByteArray(Charsets.UTF_8),
            payload = payload,
            typeflag = typeflag.code.toByte(),
            prefix = prefix.toByteArray(Charsets.UTF_8),
            magic = magic,
            sizeOverride = sizeOverride,
            signedChecksum = signedChecksum,
            corruptChecksum = corruptChecksum,
        )

    private fun tarEntry(
        name: String,
        payload: String = "",
        typeflag: Char = '0',
        prefix: String = "",
        magic: ByteArray = ustarMagicBytes,
        sizeOverride: ByteArray? = null,
        signedChecksum: Boolean = false,
        corruptChecksum: Boolean = false,
    ) =
        tarEntry(
            name = name,
            payload = payload.toByteArray(Charsets.UTF_8),
            typeflag = typeflag,
            prefix = prefix,
            magic = magic,
            sizeOverride = sizeOverride,
            signedChecksum = signedChecksum,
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
        header[156] = spec.typeflag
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

    private fun assertCancels(block: () -> Unit) {
        var cancelled = false
        try {
            block()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun detectsSystemSupportedArchiveFormatsAndEnforcesExclusions() {
        val detected =
            listOf(
                Triple("application/zip", "bundle.bin", ArchiveFormat.Zip),
                Triple("application/octet-stream", "bundle.ZIP", ArchiveFormat.Zip),
                Triple("application/java-archive", "library.jar", ArchiveFormat.Zip),
                Triple("application/x-tar", "backup", ArchiveFormat.Tar),
                Triple("application/tar", "backup.tar", ArchiveFormat.Tar),
                Triple("application/x-gtar", "backup.tar", ArchiveFormat.Tar),
                Triple("application/x-gtar", "backup", ArchiveFormat.Tar),
                Triple("", "backup.tar", ArchiveFormat.Tar),
                Triple("application/gzip", "release.tar.gz", ArchiveFormat.TarGz),
                Triple("application/x-gzip", "release.TGZ", ArchiveFormat.TarGz),
                Triple("application/x-gtar", "release.tar.gz", ArchiveFormat.TarGz),
                Triple("application/x-gtar", "release.tgz", ArchiveFormat.TarGz),
                Triple("application/x-tar", "release.tar.gz", ArchiveFormat.TarGz),
                Triple("application/x-compressed-tar", "archive", ArchiveFormat.TarGz),
                Triple("application/tar+gzip", "archive", ArchiveFormat.TarGz),
                Triple("application/octet-stream", "dir/release.tar.gz", ArchiveFormat.TarGz),
                Triple("application/gzip", "app.log.gz", ArchiveFormat.Gzip),
                Triple("application/x-gzip", "dump.sql.gz", ArchiveFormat.Gzip),
                Triple("application/gzip", "notes.gz", ArchiveFormat.Gzip),
                Triple("application/gzip", "blob", ArchiveFormat.Gzip),
                Triple("application/octet-stream", "app.log.gz", ArchiveFormat.Gzip),
                Triple("", "APP.LOG.GZ", ArchiveFormat.Gzip),
            )
        for ((mime, filename, expected) in detected) {
            assertEquals("$mime / $filename", expected, detectArchiveFormat(mime, filename))
        }

        val zipPackages =
            listOf(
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
        for (zipPackage in zipPackages) {
            assertEquals(
                "Expected Zip for $zipPackage",
                ArchiveFormat.Zip,
                detectArchiveFormat("application/octet-stream", zipPackage),
            )
            assertEquals(
                "Expected Zip entry kind for $zipPackage",
                ZipEntryKind.Zip,
                ZipArchiveReader.classifyEntry(zipPackage),
            )
        }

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
        for (excluded in excludedFiles) {
            assertNull(
                "Expected excluded under octet-stream: $excluded",
                detectArchiveFormat("application/octet-stream", excluded),
            )
            assertNull(
                "Expected excluded under application/zip: $excluded",
                detectArchiveFormat("application/zip", excluded),
            )
            assertEquals(
                "Expected non-archive entry kind: $excluded",
                ZipEntryKind.Other,
                ZipArchiveReader.classifyEntry(excluded),
            )
        }
        val excludedPairs =
            listOf(
                "application/vnd.android.package-archive" to "release.bin",
                "text/plain" to "app.log.gz",
                "application/octet-stream" to ".tar.gz",
                "application/octet-stream" to ".tgz",
                "application/octet-stream" to ".gz",
                "application/octet-stream" to ".jar",
                "application/octet-stream" to "archive.7z",
                "application/octet-stream" to "archive.rar",
                "application/octet-stream" to "data.bin",
            )
        for ((mime, filename) in excludedPairs) {
            assertNull("$mime / $filename", detectArchiveFormat(mime, filename))
        }

        for (entry in listOf("nested.tar", "nested.tar.gz", "nested.tgz", "app.log.gz")) {
            assertEquals(ZipEntryKind.Zip, ZipArchiveReader.classifyEntry(entry))
        }
        val entryMimes =
            listOf(
                "nested.tar" to "application/x-tar",
                "nested.tar.gz" to "application/gzip",
                "nested.tgz" to "application/gzip",
                "app.log.gz" to "application/gzip",
                "lib.jar" to "application/java-archive",
                "comic.cbz" to "application/vnd.comicbook+zip",
                ".gz" to "application/octet-stream",
                ".tar.gz" to "application/octet-stream",
                ".jar" to "application/octet-stream",
            )
        for ((name, mime) in entryMimes) {
            assertEquals(name, mime, ZipArchiveReader.mimeTypeForEntry(name))
        }
        val externalMimes =
            listOf(
                "backup.tar" to "application/x-tar",
                "backup.tar.gz" to "application/gzip",
                "backup.tgz" to "application/gzip",
                "app.log.gz" to "application/gzip",
                "lib.jar" to "application/java-archive",
            )
        for ((name, mime) in externalMimes) {
            assertEquals(name, mime, resolveExternalOpenMimeType("application/octet-stream", name))
        }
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

        val text =
            ZipArchiveReader.extractEntryToText(
                tar,
                index.entries.last(),
                format = ArchiveFormat.Tar,
            )
        assertEquals(ZipTextExtractResult.Ready("fun main() {}"), text)
    }

    @Test
    fun inspectsAndExtractsGzippedTarWithLeadingDotSlashAndMultiMemberGzip() {
        val part1 =
            buildTarBytes(
                listOf(tarEntry("./", typeflag = '5'), tarEntry("./README.md", "Member one")),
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
        assertEquals(
            ZipTextExtractResult.Ready("""{"ok":true}"""),
            ZipArchiveReader.extractEntryToText(
                multiMember,
                index.entries[1],
                format = ArchiveFormat.TarGz,
            ),
        )
    }

    @Test
    fun supportsPaxPerEntryAndGlobalUtf8LongPathsAndSizes() {
        val longUtf8Path = "文档/" + "a".repeat(110) + "/报告=v1.txt"
        val payload = "PAX payload content".toByteArray(Charsets.UTF_8)
        val tarGz =
            writeTarGz(
                "pax.tgz",
                tarEntry("pax_global", paxRecord("size", payload.size.toString()), typeflag = 'g'),
                // Directory entry must ignore global PAX size so stream stays aligned.
                tarEntry("docs/", typeflag = '5'),
                tarEntry("PaxHeaders/file", paxRecord("path", longUtf8Path), typeflag = 'x'),
                tarEntry(
                    "truncated-placeholder",
                    payload,
                    // Octal size is 0 so PAX global size takes effect.
                    sizeOverride = "00000000000\u0000".toByteArray(Charsets.US_ASCII),
                ),
                // Unset global PAX size via empty value per POSIX PAX.
                tarEntry("pax_global_clear", paxRecord("size", ""), typeflag = 'g'),
                tarEntry("second.txt", "ok"),
            )

        val index = inspectReady(tarGz, ArchiveFormat.TarGz)
        assertEquals(2, index.entries.size)
        val paxEntry = index.entries.first { it.filename == "报告=v1.txt" }
        assertEquals(longUtf8Path, paxEntry.normalizedPath)
        assertEquals(
            ZipTextExtractResult.Ready("PAX payload content"),
            ZipArchiveReader.extractEntryToText(tarGz, paxEntry, format = ArchiveFormat.TarGz),
        )
        val secondEntry = index.entries.first { it.filename == "second.txt" }
        assertEquals(
            ZipTextExtractResult.Ready("ok"),
            ZipArchiveReader.extractEntryToText(tarGz, secondEntry, format = ArchiveFormat.TarGz),
        )

        val emptyKeyPax =
            writeTar(
                "bad-pax.tar",
                tarEntry("PaxHeaders/bad", "4 =\n".toByteArray(Charsets.US_ASCII), typeflag = 'x'),
                tarEntry("a.txt", "a"),
            )
        assertEquals(
            ZipInspectResult.Corrupt,
            ZipArchiveReader.inspect(emptyKeyPax, format = ArchiveFormat.Tar),
        )
    }

    @Test
    fun supportsGnuLongLinkAndClearsPerEntryMetadataAfterSkippedNonRegularEntries() {
        val longName = "deep/" + "segment_".repeat(16) + "notes.txt"
        val gnuMagic =
            byteArrayOf(
                'u'.code.toByte(),
                's'.code.toByte(),
                't'.code.toByte(),
                'a'.code.toByte(),
                'r'.code.toByte(),
                ' '.code.toByte(),
            )
        val tar =
            writeTar(
                "gnu.tar",
                // A symlink with a PAX path header must not leak its path to the next file.
                tarEntry(
                    "PaxHeaders/link",
                    paxRecord("path", "leaked/symlink.txt"),
                    typeflag = 'x',
                ),
                tarEntry("link", typeflag = '2'),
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
        assertEquals(
            ZipTextExtractResult.Ready("gnu body"),
            ZipArchiveReader.extractEntryToText(
                tar,
                index.entries.single(),
                format = ArchiveFormat.Tar,
            ),
        )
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
                tarEntry(
                    "café.txt",
                    payload,
                    sizeOverride = base256Size,
                    signedChecksum = true,
                ),
            )
        val entry = inspectReady(tar, ArchiveFormat.Tar).entries.single()
        assertEquals("café.txt", entry.normalizedPath)
        assertEquals(
            ZipTextExtractResult.Ready("base256-ok"),
            ZipArchiveReader.extractEntryToText(tar, entry, format = ArchiveFormat.Tar),
        )

        val negativeSize = ByteArray(12) { 0xFF.toByte() }
        val invalid = writeTar("negative.tar", tarEntry("bad.txt", sizeOverride = negativeSize))
        assertEquals(
            ZipInspectResult.Corrupt,
            ZipArchiveReader.inspect(invalid, format = ArchiveFormat.Tar),
        )
    }

    @Test
    fun skipsNonRegularEntriesAndMacOsMetadataWhileFilteringZipSlipPaths() {
        val oneByte = byteArrayOf(1)
        val mixed =
            writeTar(
                "mixed.tar",
                tarEntry("link.txt", typeflag = '2'),
                tarEntry("hard.txt", typeflag = '1'),
                tarEntry("fifo", typeflag = '6'),
                tarEntry("sparse.bin", typeflag = 'S'),
                tarEntry("__MACOSX/._a.txt", oneByte),
                tarEntry("sub/.DS_Store", oneByte),
                tarEntry("sub/._a.txt", oneByte),
                tarEntry("../escape.txt", oneByte),
                tarEntry("./../escape2.txt", oneByte),
                tarEntry("/abs.txt", oneByte),
                tarEntry("C:/win.txt", oneByte),
                tarEntry("bad\u0001.txt", oneByte),
                tarEntry("./sub/keep.txt", "safe"),
            )
        assertEquals(
            listOf("sub/keep.txt"),
            inspectReady(mixed, ArchiveFormat.Tar).entries.map { it.normalizedPath },
        )

        val onlyUnsafe = writeTar("only-unsafe.tar", tarEntry("../evil.txt", oneByte))
        assertEquals(
            ZipInspectResult.Corrupt,
            ZipArchiveReader.inspect(onlyUnsafe, format = ArchiveFormat.Tar),
        )

        val onlyMeta =
            writeTar(
                "only-meta.tar",
                tarEntry("./", typeflag = '5'),
                tarEntry("._AppleDouble", oneByte),
                tarEntry(".DS_Store", oneByte),
            )
        assertEquals(
            ZipInspectResult.Empty,
            ZipArchiveReader.inspect(onlyMeta, format = ArchiveFormat.Tar),
        )
    }

    @Test
    fun fallsBackToGb18030ForLegacyNonUtf8TarEntryNames() {
        val gb18030 = Charset.forName("GB18030")
        val tar =
            writeTar(
                "gbk.tar",
                RawTarEntry(
                    name = "目录/测试.txt".toByteArray(gb18030),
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
        assertEquals(1, index.entries.size)
        assertEquals(
            ZipTextExtractResult.Ready("new"),
            ZipArchiveReader.extractEntryToText(
                tar,
                index.entries.single(),
                format = ArchiveFormat.Tar,
            ),
        )
    }

    @Test
    fun detectsTruncatedOrCorruptGzipTrailerDuringInspect() {
        val validGzip = gzipBytes(buildTarBytes(listOf(tarEntry("a.txt", "hello"))))
        val flippedCrc =
            validGzip.copyOf().also {
                it[it.lastIndex - 5] = (it[it.lastIndex - 5].toInt() xor 0xFF).toByte()
            }
        val corruptCrcFile = writeFile("bad-crc.tar.gz", flippedCrc)
        assertEquals(
            ZipInspectResult.Corrupt,
            ZipArchiveReader.inspect(corruptCrcFile, format = ArchiveFormat.TarGz),
        )

        val truncatedFile = writeFile("truncated.tar.gz", validGzip.copyOf(validGzip.size - 4))
        assertEquals(
            ZipInspectResult.Corrupt,
            ZipArchiveReader.inspect(truncatedFile, format = ArchiveFormat.TarGz),
        )
    }

    @Test
    fun rejectsCorruptNonTarGzipAndZeroByteFilesAndHandlesEmptyTar() {
        val disguisedGz =
            writeFile("plain.tar.gz", gzipBytes("just plain text, not tar".toByteArray()))
        assertEquals(
            ZipInspectResult.Corrupt,
            ZipArchiveReader.inspect(disguisedGz, format = ArchiveFormat.TarGz),
        )

        val zeroByte = writeFile("zero.tar", ByteArray(0))
        assertEquals(
            ZipInspectResult.Corrupt,
            ZipArchiveReader.inspect(zeroByte, format = ArchiveFormat.Tar),
        )

        val emptyTar = writeFile("empty.tar", ByteArray(1024))
        assertEquals(
            ZipInspectResult.Empty,
            ZipArchiveReader.inspect(emptyTar, format = ArchiveFormat.Tar),
        )

        val badChecksum = writeTar("bad-sum.tar", tarEntry("a.txt", "abc", corruptChecksum = true))
        assertEquals(
            ZipInspectResult.Corrupt,
            ZipArchiveReader.inspect(badChecksum, format = ArchiveFormat.Tar),
        )

        val truncatedPayload =
            writeFile(
                "truncated-payload.tar",
                buildTarBytes(listOf(tarEntry("cut.txt", "0123456789")), trailingZeroBlocks = 0)
                    .copyOf(512 + 4),
            )
        assertEquals(
            ZipInspectResult.Corrupt,
            ZipArchiveReader.inspect(truncatedPayload, format = ArchiveFormat.Tar),
        )
    }

    @Test
    fun enforcesEntryCountAndUncompressedStreamCeilingVersusGzipBomb() {
        // Legitimate small-file tarball has high zero-padding compression ratio (>100x).
        val manySmall = (1..200).map { i -> tarEntry("src/file-$i.txt", "item-$i") }
        val smallTarGz = writeTarGz("small-files.tar.gz", manySmall)
        assertEquals(
            ZipInspectResult.TooManyEntries,
            ZipArchiveReader.inspect(smallTarGz, maxEntries = 50, format = ArchiveFormat.TarGz),
        )
        assertEquals(200, inspectReady(smallTarGz, ArchiveFormat.TarGz).entries.size)

        // A high-ratio gzip bomb exceeding the stream cap fails closed as Unsafe.
        val bombTarGz = writeTarGz("bomb.tar.gz", tarEntry("zeros.bin", ByteArray(2 * 1024 * 1024)))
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
        val bigNormalTarGz = writeTarGz("big-normal.tar.gz", tarEntry("noisy.bin", noisy))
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
    fun extractsZeroByteEntryEnforcesLimitsDetectsBinaryAndPropagatesCancellation() {
        val tarGz =
            writeTarGz(
                "extract.tar.gz",
                tarEntry("empty.txt"),
                tarEntry("binary.txt", byteArrayOf(0x41, 0x00, 0x42)),
                tarEntry("big.txt", "x".repeat(1024)),
            )
        val index = inspectReady(tarGz, ArchiveFormat.TarGz)
        val emptyEntry = index.entries.first { it.filename == "empty.txt" }
        val binaryEntry = index.entries.first { it.filename == "binary.txt" }
        val bigEntry = index.entries.first { it.filename == "big.txt" }

        val out = ByteArrayOutputStream()
        assertEquals(
            ZipStreamResult.Ready(0L),
            ZipArchiveReader.extractEntryToStream(
                archiveFile = tarGz,
                entry = emptyEntry,
                maxBytes = 1024L,
                output = out,
                format = ArchiveFormat.TarGz,
            ),
        )
        assertArrayEquals(ByteArray(0), out.toByteArray())

        assertEquals(
            ZipTextExtractResult.Binary,
            ZipArchiveReader.extractEntryToText(tarGz, binaryEntry, format = ArchiveFormat.TarGz),
        )
        assertEquals(
            ZipStreamResult.TooLarge,
            ZipArchiveReader.extractEntryToStream(
                archiveFile = tarGz,
                entry = bigEntry,
                maxBytes = 100L,
                output = ByteArrayOutputStream(),
                format = ArchiveFormat.TarGz,
            ),
        )

        assertCancels {
            ZipArchiveReader.extractEntryToText(
                archiveFile = tarGz,
                entry = bigEntry,
                checkActive = { throw CancellationException("cancelled") },
                format = ArchiveFormat.TarGz,
            )
        }
    }

    @Test
    fun extractEntryToTextTruncatesOversizedTarAndTarGzCleanlyAndRejectsBinaryAndPrematureEof() {
        val prefix = "line1\n" + "a".repeat(22) + "中"
        val textPayload = (prefix + "\nline-tail-that-exceeds-limit").encodeToByteArray()
        val binaryPayload = ByteArray(64) { if (it == 10) 0 else 'x'.code.toByte() }
        val rawTarBytes =
            buildTarBytes(
                listOf(
                    tarEntry("oversized.log", textPayload),
                    tarEntry("fake.log", binaryPayload),
                ),
            )
        val formats =
            listOf(
                ArchiveFormat.Tar to writeFile("oversized-text.tar", rawTarBytes),
                ArchiveFormat.TarGz to writeFile("oversized-text.tar.gz", gzipBytes(rawTarBytes)),
            )

        for ((format, archiveFile) in formats) {
            val index = inspectReady(archiveFile, format)
            val textEntry = index.entries.first { it.filename == "oversized.log" }
            val binaryEntry = index.entries.first { it.filename == "fake.log" }

            val result =
                ZipArchiveReader.extractEntryToText(
                    archiveFile = archiveFile,
                    entry = textEntry,
                    maxBytes = 30L,
                    format = format,
                ) as ZipTextExtractResult.Ready
            assertTrue(result.truncated)
            assertEquals(30L, result.previewBytes)
            assertEquals(textPayload.size.toLong(), result.totalBytes)
            assertEquals("line1\n" + "a".repeat(22), result.text)

            assertEquals(
                ZipTextExtractResult.Binary,
                ZipArchiveReader.extractEntryToText(
                    archiveFile = archiveFile,
                    entry = binaryEntry,
                    maxBytes = 32L,
                    format = format,
                ),
            )

            assertCancels {
                ZipArchiveReader.extractEntryToText(
                    archiveFile = archiveFile,
                    entry = textEntry,
                    maxBytes = 30L,
                    checkActive = { throw CancellationException("prefix cancelled") },
                    format = format,
                )
            }

            // Premature EOF before maxBytes + 1 bytes fails cleanly for both plain and gzipped TAR.
            val prematureLimit = rawTarBytes.size.toLong() + 100L
            val prematureEntry = textEntry.copy(uncompressedSize = prematureLimit + 4096L)
            assertEquals(
                ZipTextExtractResult.Failed,
                ZipArchiveReader.extractEntryToText(
                    archiveFile = archiveFile,
                    entry = prematureEntry,
                    maxBytes = prematureLimit,
                    format = format,
                ),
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
        assertEquals(
            ZipTextExtractResult.Ready(logText),
            ZipArchiveReader.extractEntryToText(opaqueGz, logEntry, format = ArchiveFormat.Gzip),
        )
        val truncated =
            ZipArchiveReader.extractEntryToText(
                archiveFile = opaqueGz,
                entry = logEntry,
                maxBytes = 30L,
                format = ArchiveFormat.Gzip,
            ) as ZipTextExtractResult.Ready
        assertTrue(truncated.truncated)
        assertEquals(30L, truncated.previewBytes)
        assertEquals(logText.encodeToByteArray().size.toLong(), truncated.totalBytes)
        assertEquals("line1\n" + "a".repeat(22), truncated.text)

        // 0-byte standalone .gz produces 1 empty entry and validates EOF on extraction.
        val emptyGz = writeFile("empty.txt.gz", gzipBytes(ByteArray(0)))
        val emptyEntry = inspectReady(emptyGz, ArchiveFormat.Gzip).entries.single()
        assertEquals("empty.txt", emptyEntry.filename)
        assertEquals(0L, emptyEntry.uncompressedSize)
        assertEquals(
            ZipTextExtractResult.Ready(""),
            ZipArchiveReader.extractEntryToText(emptyGz, emptyEntry, format = ArchiveFormat.Gzip),
        )

        // Binary standalone .gz is rejected by text preview.
        val binaryGz = writeFile("fake.log.gz", gzipBytes(byteArrayOf(0x41, 0x00, 0x42, 0x43)))
        assertEquals(
            ZipTextExtractResult.Binary,
            ZipArchiveReader.extractEntryToText(
                binaryGz,
                inspectReady(binaryGz, ArchiveFormat.Gzip).entries.single(),
                format = ArchiveFormat.Gzip,
            ),
        )

        // Multi-member standalone .gz concatenates members accurately.
        val multiGz =
            writeFile(
                "multi.txt.gz",
                gzipBytes("alpha-".encodeToByteArray()) + gzipBytes("beta".encodeToByteArray()),
            )
        assertEquals(
            ZipTextExtractResult.Ready("alpha-beta"),
            ZipArchiveReader.extractEntryToText(
                multiGz,
                inspectReady(multiGz, ArchiveFormat.Gzip).entries.single(),
                format = ArchiveFormat.Gzip,
            ),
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
        assertEquals(
            ZipTextExtractResult.Ready("from tar inside gz"),
            ZipArchiveReader.extractEntryToText(
                tarInsideGz,
                tarIndex.entries.single(),
                format = tarIndex.format,
            ),
        )

        // Bomb, oversized, and corrupt standalone .gz files fail closed with matching results.
        val bombGz = writeFile("bomb.bin.gz", gzipBytes(ByteArray(2 * 1024 * 1024)))
        assertEquals(
            ZipInspectResult.Unsafe,
            TarArchiveReader.inspectGzipFile(
                file = bombGz,
                archiveFilename = "bomb.bin.gz",
                maxUncompressedStreamBytes = 512L * 1024,
            ),
        )
        val noisy = ByteArray(256 * 1024).also { Random(99L).nextBytes(it) }
        val bigNormalGz = writeFile("big-normal.bin.gz", gzipBytes(noisy))
        assertEquals(
            ZipInspectResult.Oversized,
            TarArchiveReader.inspectGzipFile(
                file = bigNormalGz,
                archiveFilename = "big-normal.bin.gz",
                maxUncompressedStreamBytes = 128L * 1024,
            ),
        )
        val rawValidGz = gzipBytes("hello".toByteArray())
        val corruptGz = writeFile("corrupt.txt.gz", rawValidGz.copyOf(rawValidGz.size - 4))
        assertEquals(
            ZipInspectResult.Corrupt,
            ZipArchiveReader.inspect(corruptGz, format = ArchiveFormat.Gzip),
        )
        val nonGzip = writeFile("not-a-gzip.txt.gz", "plain text".toByteArray())
        assertEquals(
            ZipInspectResult.Corrupt,
            ZipArchiveReader.inspect(nonGzip, format = ArchiveFormat.Gzip),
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
        assertEquals(
            ZipTextExtractResult.Ready("contiguous payload"),
            ZipArchiveReader.extractEntryToText(decompressedTarGz, entry, format = index.format),
        )

        val tooManyTarGz =
            writeTar("proxy-too-many.tar.gz", tarEntry("a.txt", "a"), tarEntry("b.txt", "b"))
        assertEquals(
            ZipInspectResult.TooManyEntries,
            ZipArchiveReader.inspect(tooManyTarGz, maxEntries = 1, format = ArchiveFormat.TarGz),
        )

        val zeroTarGz = writeFile("zeros.tar.gz", ByteArray(1024))
        assertEquals(
            ZipInspectResult.Corrupt,
            ZipArchiveReader.inspect(zeroTarGz, format = ArchiveFormat.TarGz),
        )
    }
}

class MediaPureParsingTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun tempFile(name: String, bytes: ByteArray): File =
        temporary.newFile(name).apply { writeBytes(bytes) }

    private fun tempFile(name: String, text: String): File =
        temporary.newFile(name).apply { writeText(text) }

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
        // 2-byte UTF-8: 'é' = C3 A9
        val twoByteFull = "aé".encodeToByteArray()
        val twoByteCut = twoByteFull.copyOf(twoByteFull.size - 1)
        assertEquals("aé", decodeBoundedUtf8Text(twoByteFull, truncated = true))
        assertEquals("a", decodeBoundedUtf8Text(twoByteCut, truncated = true))

        // 3-byte UTF-8: '中' = E4 B8 AD
        val threeByteFull = "hi中".encodeToByteArray()
        assertEquals("hi中", decodeBoundedUtf8Text(threeByteFull, truncated = true))
        assertEquals(
            "hi",
            decodeBoundedUtf8Text(threeByteFull.copyOf(threeByteFull.size - 1), truncated = true),
        )
        assertEquals(
            "hi",
            decodeBoundedUtf8Text(threeByteFull.copyOf(threeByteFull.size - 2), truncated = true),
        )

        // 4-byte UTF-8: '😀' = F0 9F 98 80
        val fourByteFull = "ok😀".encodeToByteArray()
        assertEquals("ok😀", decodeBoundedUtf8Text(fourByteFull, truncated = true))
        assertEquals(
            "ok",
            decodeBoundedUtf8Text(fourByteFull.copyOf(fourByteFull.size - 1), truncated = true),
        )
        assertEquals(
            "ok",
            decodeBoundedUtf8Text(fourByteFull.copyOf(fourByteFull.size - 2), truncated = true),
        )
        assertEquals(
            "ok",
            decodeBoundedUtf8Text(fourByteFull.copyOf(fourByteFull.size - 3), truncated = true),
        )

        // Non-truncated input keeps standard replacement handling rather than dropping bytes.
        assertEquals("a\uFFFD", decodeBoundedUtf8Text(twoByteCut, truncated = false))

        // Buffer containing only an incomplete lead/continuation sequence decodes to empty.
        assertEquals(
            "",
            decodeBoundedUtf8Text(byteArrayOf(0xE4.toByte(), 0xB8.toByte()), truncated = true),
        )
    }

    @Test
    fun signaturesRotateIndependentlyOfContentAndTransformParameters() {
        val first =
            "https://storage.test/file?versionId=one&width=120&X-Amz-Date=first&X-Amz-Signature=first"
                .toHttpUrl()
        val renewed =
            first
                .newBuilder()
                .setQueryParameter("X-Amz-Signature", "renewed")
                .setQueryParameter("X-Amz-Date", "later")
                .build()
        val version = imageVersion("file", first)
        assertEquals(version, imageVersion("file", renewed))
        assertNotEquals(
            version,
            imageVersion(
                "file",
                renewed.newBuilder().setQueryParameter("versionId", "two").build(),
            ),
        )
        assertNotEquals(
            version,
            imageVersion("file", renewed.newBuilder().setQueryParameter("width", "480").build()),
        )
        assertNotEquals(version, imageVersion("other-file", first))
        val transformed =
            "https://cdn.test/cdn-cgi/image/width=120/https://storage.test/file?X-Amz-Signature=first"
                .toHttpUrl()
        assertEquals(
            imageVersion("file", transformed),
            imageVersion(
                "file",
                transformed.newBuilder().setQueryParameter("X-Amz-Signature", "renewed").build(),
            ),
        )
        assertNotEquals(
            imageVersion("file", transformed),
            imageVersion(
                "file",
                transformed
                    .newBuilder()
                    .encodedPath(transformed.encodedPath.replace("width=120", "width=480"))
                    .build(),
            ),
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
            .forEach { (name, content) -> assertTrue(name, isSvgDocument(tempFile(name, content))) }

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
                assertFalse(name, isSvgDocument(tempFile(name, content)))
            }
        assertFalse(isSvgDocument(tempFile("nul.bin", byteArrayOf('<'.code.toByte(), 0))))
        assertFalse(isSvgDocument(File(temporary.root, "missing.svg")))
    }
}
