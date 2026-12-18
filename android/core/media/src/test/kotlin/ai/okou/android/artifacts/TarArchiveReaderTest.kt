package ai.okou.android.artifacts

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.Random
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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

    @Test
    fun detectsSystemSupportedArchiveFormatsAndEnforcesExclusions() {
        assertEquals(ArchiveFormat.Zip, detectArchiveFormat("application/zip", "bundle.bin"))
        assertEquals(
            ArchiveFormat.Zip,
            detectArchiveFormat("application/octet-stream", "bundle.ZIP"),
        )
        assertEquals(
            ArchiveFormat.Zip,
            detectArchiveFormat("application/java-archive", "library.jar"),
        )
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
        assertEquals(ArchiveFormat.Tar, detectArchiveFormat("application/x-tar", "backup"))
        assertEquals(ArchiveFormat.Tar, detectArchiveFormat("application/tar", "backup.tar"))
        assertEquals(ArchiveFormat.Tar, detectArchiveFormat("application/x-gtar", "backup.tar"))
        assertEquals(ArchiveFormat.Tar, detectArchiveFormat("application/x-gtar", "backup"))
        assertEquals(ArchiveFormat.Tar, detectArchiveFormat("", "backup.tar"))
        assertEquals(ArchiveFormat.TarGz, detectArchiveFormat("application/gzip", "release.tar.gz"))
        assertEquals(ArchiveFormat.TarGz, detectArchiveFormat("application/x-gzip", "release.TGZ"))
        assertEquals(
            ArchiveFormat.TarGz,
            detectArchiveFormat("application/x-gtar", "release.tar.gz"),
        )
        assertEquals(ArchiveFormat.TarGz, detectArchiveFormat("application/x-gtar", "release.tgz"))
        assertEquals(
            ArchiveFormat.TarGz,
            detectArchiveFormat("application/x-tar", "release.tar.gz"),
        )
        assertEquals(
            ArchiveFormat.TarGz,
            detectArchiveFormat("application/x-compressed-tar", "archive"),
        )
        assertEquals(ArchiveFormat.TarGz, detectArchiveFormat("application/tar+gzip", "archive"))
        assertEquals(
            ArchiveFormat.TarGz,
            detectArchiveFormat("application/octet-stream", "dir/release.tar.gz"),
        )
        assertEquals(ArchiveFormat.Gzip, detectArchiveFormat("application/gzip", "app.log.gz"))
        assertEquals(ArchiveFormat.Gzip, detectArchiveFormat("application/x-gzip", "dump.sql.gz"))
        assertEquals(ArchiveFormat.Gzip, detectArchiveFormat("application/gzip", "notes.gz"))
        assertEquals(ArchiveFormat.Gzip, detectArchiveFormat("application/gzip", "blob"))
        assertEquals(
            ArchiveFormat.Gzip,
            detectArchiveFormat("application/octet-stream", "app.log.gz"),
        )
        assertEquals(ArchiveFormat.Gzip, detectArchiveFormat("", "APP.LOG.GZ"))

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
        assertNull(detectArchiveFormat("application/vnd.android.package-archive", "release.bin"))
        assertNull(detectArchiveFormat("text/plain", "app.log.gz"))
        assertNull(detectArchiveFormat("application/octet-stream", ".tar.gz"))
        assertNull(detectArchiveFormat("application/octet-stream", ".tgz"))
        assertNull(detectArchiveFormat("application/octet-stream", ".gz"))
        assertNull(detectArchiveFormat("application/octet-stream", ".jar"))
        assertNull(detectArchiveFormat("application/octet-stream", "archive.7z"))
        assertNull(detectArchiveFormat("application/octet-stream", "archive.rar"))
        assertNull(detectArchiveFormat("application/octet-stream", "data.bin"))

        assertEquals(ZipEntryKind.Zip, ZipArchiveReader.classifyEntry("nested.tar"))
        assertEquals(ZipEntryKind.Zip, ZipArchiveReader.classifyEntry("nested.tar.gz"))
        assertEquals(ZipEntryKind.Zip, ZipArchiveReader.classifyEntry("nested.tgz"))
        assertEquals(ZipEntryKind.Zip, ZipArchiveReader.classifyEntry("app.log.gz"))
        assertEquals("application/x-tar", ZipArchiveReader.mimeTypeForEntry("nested.tar"))
        assertEquals("application/gzip", ZipArchiveReader.mimeTypeForEntry("nested.tar.gz"))
        assertEquals("application/gzip", ZipArchiveReader.mimeTypeForEntry("nested.tgz"))
        assertEquals("application/gzip", ZipArchiveReader.mimeTypeForEntry("app.log.gz"))
        assertEquals("application/java-archive", ZipArchiveReader.mimeTypeForEntry("lib.jar"))
        assertEquals(
            "application/vnd.comicbook+zip",
            ZipArchiveReader.mimeTypeForEntry("comic.cbz"),
        )
        assertEquals("application/octet-stream", ZipArchiveReader.mimeTypeForEntry(".gz"))
        assertEquals("application/octet-stream", ZipArchiveReader.mimeTypeForEntry(".tar.gz"))
        assertEquals("application/octet-stream", ZipArchiveReader.mimeTypeForEntry(".jar"))
        assertEquals(
            "application/x-tar",
            resolveExternalOpenMimeType("application/octet-stream", "backup.tar"),
        )
        assertEquals(
            "application/gzip",
            resolveExternalOpenMimeType("application/octet-stream", "backup.tar.gz"),
        )
        assertEquals(
            "application/gzip",
            resolveExternalOpenMimeType("application/octet-stream", "backup.tgz"),
        )
        assertEquals(
            "application/gzip",
            resolveExternalOpenMimeType("application/octet-stream", "app.log.gz"),
        )
        assertEquals(
            "application/java-archive",
            resolveExternalOpenMimeType("application/octet-stream", "lib.jar"),
        )
    }

    @Test
    fun inspectsAndExtractsPlainTarWithUstarPrefixAndDirectoryGrouping() {
        val tar =
            writeFile(
                "project.tar",
                buildTarBytes(
                    listOf(
                        RawTarEntry(
                            name = "README.md".toByteArray(),
                            payload = "# Root".toByteArray(),
                        ),
                        RawTarEntry(
                            name = "main.kt".toByteArray(),
                            prefix = "src/app".toByteArray(),
                            payload = "fun main() {}".toByteArray(),
                        ),
                        RawTarEntry(
                            name = "notes.txt".toByteArray(),
                            prefix = "docs".toByteArray(),
                            payload = "hello docs".toByteArray(),
                        ),
                    ),
                ),
            )

        val result = ZipArchiveReader.inspect(tar, format = ArchiveFormat.Tar)
        assertTrue(result is ZipInspectResult.Ready)
        val index = (result as ZipInspectResult.Ready).index
        assertEquals(ArchiveFormat.Tar, index.format)
        assertEquals(3, index.entries.size)
        assertEquals(listOf("", "docs", "src/app"), index.groups.map { it.directoryPath })
        assertEquals(
            listOf("README.md", "docs/notes.txt", "src/app/main.kt"),
            index.entries.map { it.normalizedPath },
        )

        val kotlinEntry = index.entries.last()
        val text = ZipArchiveReader.extractEntryToText(tar, kotlinEntry, format = ArchiveFormat.Tar)
        assertEquals(ZipTextExtractResult.Ready("fun main() {}"), text)
    }

    @Test
    fun inspectsAndExtractsGzippedTarWithLeadingDotSlashAndMultiMemberGzip() {
        val part1 =
            buildTarBytes(
                listOf(
                    RawTarEntry(name = "./".toByteArray(), typeflag = '5'.code.toByte()),
                    RawTarEntry(
                        name = "./README.md".toByteArray(),
                        payload = "Member one".toByteArray(),
                    ),
                ),
                trailingZeroBlocks = 0,
            )
        val part2 =
            buildTarBytes(
                listOf(
                    RawTarEntry(
                        name = "././sub/data.json".toByteArray(),
                        payload = """{"ok":true}""".toByteArray(),
                    ),
                ),
                trailingZeroBlocks = 2,
            )
        val multiMember = writeFile("multi.tar.gz", gzipBytes(part1) + gzipBytes(part2))

        val result = ZipArchiveReader.inspect(multiMember, format = ArchiveFormat.TarGz)
        assertTrue(result is ZipInspectResult.Ready)
        val index = (result as ZipInspectResult.Ready).index
        assertEquals(ArchiveFormat.TarGz, index.format)
        assertEquals(listOf("README.md", "sub/data.json"), index.entries.map { it.normalizedPath })

        val second = index.entries[1]
        val extracted =
            ZipArchiveReader.extractEntryToText(multiMember, second, format = ArchiveFormat.TarGz)
        assertEquals(ZipTextExtractResult.Ready("""{"ok":true}"""), extracted)
    }

    @Test
    fun supportsPaxPerEntryAndGlobalUtf8LongPathsAndSizes() {
        val longUtf8Path = "文档/" + "a".repeat(110) + "/报告=v1.txt"
        val payload = "PAX payload content".toByteArray(Charsets.UTF_8)
        val globalPax = paxRecord("size", payload.size.toString())
        val perEntryPax = paxRecord("path", longUtf8Path)

        val tarGz =
            writeFile(
                "pax.tgz",
                gzipBytes(
                    buildTarBytes(
                        listOf(
                            RawTarEntry(
                                name = "pax_global".toByteArray(),
                                payload = globalPax,
                                typeflag = 'g'.code.toByte(),
                            ),
                            // Directory entry must ignore global PAX size so stream stays aligned.
                            RawTarEntry(name = "docs/".toByteArray(), typeflag = '5'.code.toByte()),
                            RawTarEntry(
                                name = "PaxHeaders/file".toByteArray(),
                                payload = perEntryPax,
                                typeflag = 'x'.code.toByte(),
                            ),
                            RawTarEntry(
                                name = "truncated-placeholder".toByteArray(),
                                payload = payload,
                                // Octal size is 0 so PAX global size takes effect.
                                sizeOverride = "00000000000\u0000".toByteArray(Charsets.US_ASCII),
                            ),
                            // Unset global PAX size via empty value per POSIX PAX.
                            RawTarEntry(
                                name = "pax_global_clear".toByteArray(),
                                payload = paxRecord("size", ""),
                                typeflag = 'g'.code.toByte(),
                            ),
                            RawTarEntry(
                                name = "second.txt".toByteArray(),
                                payload = "ok".toByteArray(),
                            ),
                        ),
                    ),
                ),
            )

        val result = ZipArchiveReader.inspect(tarGz, format = ArchiveFormat.TarGz)
        assertTrue(result is ZipInspectResult.Ready)
        val index = (result as ZipInspectResult.Ready).index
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
            writeFile(
                "bad-pax.tar",
                buildTarBytes(
                    listOf(
                        RawTarEntry(
                            name = "PaxHeaders/bad".toByteArray(),
                            payload = "4 =\n".toByteArray(Charsets.US_ASCII),
                            typeflag = 'x'.code.toByte(),
                        ),
                        RawTarEntry(name = "a.txt".toByteArray(), payload = "a".toByteArray()),
                    ),
                ),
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
            writeFile(
                "gnu.tar",
                buildTarBytes(
                    listOf(
                        // A symlink with a PAX path header must not leak its path to the next file.
                        RawTarEntry(
                            name = "PaxHeaders/link".toByteArray(),
                            payload = paxRecord("path", "leaked/symlink.txt"),
                            typeflag = 'x'.code.toByte(),
                        ),
                        RawTarEntry(name = "link".toByteArray(), typeflag = '2'.code.toByte()),
                        // GNU LongLink for a real regular file.
                        RawTarEntry(
                            name = "././@LongLink".toByteArray(),
                            payload = (longName + "\u0000").toByteArray(Charsets.UTF_8),
                            typeflag = 'L'.code.toByte(),
                            magic = gnuMagic,
                        ),
                        RawTarEntry(
                            name = "short".toByteArray(),
                            payload = "gnu body".toByteArray(),
                            magic = gnuMagic,
                            // Non-ustar prefix area carries GNU atime/ctime bytes; must be ignored.
                            prefix = "1234567890".toByteArray(),
                        ),
                    ),
                ),
            )

        val result = ZipArchiveReader.inspect(tar, format = ArchiveFormat.Tar)
        assertTrue(result is ZipInspectResult.Ready)
        val index = (result as ZipInspectResult.Ready).index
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
            writeFile(
                "legacy.tar",
                buildTarBytes(
                    listOf(
                        RawTarEntry(
                            name = "café.txt".toByteArray(Charsets.UTF_8),
                            payload = payload,
                            sizeOverride = base256Size,
                            signedChecksum = true,
                        ),
                    ),
                ),
            )
        val result = ZipArchiveReader.inspect(tar, format = ArchiveFormat.Tar)
        assertTrue(result is ZipInspectResult.Ready)
        val entry = (result as ZipInspectResult.Ready).index.entries.single()
        assertEquals("café.txt", entry.normalizedPath)
        assertEquals(
            ZipTextExtractResult.Ready("base256-ok"),
            ZipArchiveReader.extractEntryToText(tar, entry, format = ArchiveFormat.Tar),
        )

        val negativeSize = ByteArray(12) { 0xFF.toByte() }
        val invalid =
            writeFile(
                "negative.tar",
                buildTarBytes(
                    listOf(
                        RawTarEntry(name = "bad.txt".toByteArray(), sizeOverride = negativeSize),
                    ),
                ),
            )
        assertEquals(
            ZipInspectResult.Corrupt,
            ZipArchiveReader.inspect(invalid, format = ArchiveFormat.Tar),
        )
    }

    @Test
    fun skipsNonRegularEntriesAndMacOsMetadataWhileFilteringZipSlipPaths() {
        val mixed =
            writeFile(
                "mixed.tar",
                buildTarBytes(
                    listOf(
                        RawTarEntry(name = "link.txt".toByteArray(), typeflag = '2'.code.toByte()),
                        RawTarEntry(name = "hard.txt".toByteArray(), typeflag = '1'.code.toByte()),
                        RawTarEntry(name = "fifo".toByteArray(), typeflag = '6'.code.toByte()),
                        RawTarEntry(
                            name = "sparse.bin".toByteArray(),
                            typeflag = 'S'.code.toByte(),
                        ),
                        RawTarEntry(
                            name = "__MACOSX/._a.txt".toByteArray(),
                            payload = byteArrayOf(1),
                        ),
                        RawTarEntry(name = "sub/.DS_Store".toByteArray(), payload = byteArrayOf(1)),
                        RawTarEntry(name = "sub/._a.txt".toByteArray(), payload = byteArrayOf(1)),
                        RawTarEntry(name = "../escape.txt".toByteArray(), payload = byteArrayOf(1)),
                        RawTarEntry(
                            name = "./../escape2.txt".toByteArray(),
                            payload = byteArrayOf(1),
                        ),
                        RawTarEntry(name = "/abs.txt".toByteArray(), payload = byteArrayOf(1)),
                        RawTarEntry(name = "C:/win.txt".toByteArray(), payload = byteArrayOf(1)),
                        RawTarEntry(name = "bad\u0001.txt".toByteArray(), payload = byteArrayOf(1)),
                        RawTarEntry(
                            name = "./sub/keep.txt".toByteArray(),
                            payload = "safe".toByteArray(),
                        ),
                    ),
                ),
            )
        val result = ZipArchiveReader.inspect(mixed, format = ArchiveFormat.Tar)
        assertTrue(result is ZipInspectResult.Ready)
        assertEquals(
            listOf("sub/keep.txt"),
            (result as ZipInspectResult.Ready).index.entries.map { it.normalizedPath },
        )

        val onlyUnsafe =
            writeFile(
                "only-unsafe.tar",
                buildTarBytes(
                    listOf(
                        RawTarEntry(name = "../evil.txt".toByteArray(), payload = byteArrayOf(1)),
                    ),
                ),
            )
        assertEquals(
            ZipInspectResult.Corrupt,
            ZipArchiveReader.inspect(onlyUnsafe, format = ArchiveFormat.Tar),
        )

        val onlyMeta =
            writeFile(
                "only-meta.tar",
                buildTarBytes(
                    listOf(
                        RawTarEntry(name = "./".toByteArray(), typeflag = '5'.code.toByte()),
                        RawTarEntry(name = "._AppleDouble".toByteArray(), payload = byteArrayOf(1)),
                        RawTarEntry(name = ".DS_Store".toByteArray(), payload = byteArrayOf(1)),
                    ),
                ),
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
            writeFile(
                "gbk.tar",
                buildTarBytes(
                    listOf(
                        RawTarEntry(
                            name = "目录/测试.txt".toByteArray(gb18030),
                            payload = "gbk content".toByteArray(),
                        ),
                    ),
                ),
            )
        val result = ZipArchiveReader.inspect(tar, format = ArchiveFormat.Tar)
        assertTrue(result is ZipInspectResult.Ready)
        val index = (result as ZipInspectResult.Ready).index
        assertEquals("GB18030", index.charsetName)
        assertEquals("目录/测试.txt", index.entries.single().normalizedPath)
    }

    @Test
    fun keepsLastEntryForDuplicateNormalizedPaths() {
        val tar =
            writeFile(
                "dups.tar",
                buildTarBytes(
                    listOf(
                        RawTarEntry(
                            name = "notes.txt".toByteArray(),
                            payload = "old".toByteArray(),
                        ),
                        RawTarEntry(
                            name = "./notes.txt".toByteArray(),
                            payload = "new".toByteArray(),
                        ),
                    ),
                ),
            )
        val index =
            (ZipArchiveReader.inspect(tar, format = ArchiveFormat.Tar) as ZipInspectResult.Ready)
                .index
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
        val validGzip =
            gzipBytes(
                buildTarBytes(
                    listOf(
                        RawTarEntry(name = "a.txt".toByteArray(), payload = "hello".toByteArray()),
                    ),
                ),
            )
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

        val badChecksum =
            writeFile(
                "bad-sum.tar",
                buildTarBytes(
                    listOf(
                        RawTarEntry(
                            name = "a.txt".toByteArray(),
                            payload = "abc".toByteArray(),
                            corruptChecksum = true,
                        ),
                    ),
                ),
            )
        assertEquals(
            ZipInspectResult.Corrupt,
            ZipArchiveReader.inspect(badChecksum, format = ArchiveFormat.Tar),
        )

        val truncatedPayload =
            writeFile(
                "truncated-payload.tar",
                buildTarBytes(
                        listOf(
                            RawTarEntry(
                                name = "cut.txt".toByteArray(),
                                payload = "0123456789".toByteArray(),
                            ),
                        ),
                        trailingZeroBlocks = 0,
                    )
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
        val manySmall =
            (1..200).map { i ->
                RawTarEntry(
                    name = "src/file-$i.txt".toByteArray(),
                    payload = "item-$i".toByteArray(),
                )
            }
        val smallTarGz = writeFile("small-files.tar.gz", gzipBytes(buildTarBytes(manySmall)))
        assertEquals(
            ZipInspectResult.TooManyEntries,
            ZipArchiveReader.inspect(smallTarGz, maxEntries = 50, format = ArchiveFormat.TarGz),
        )
        val okSmall = ZipArchiveReader.inspect(smallTarGz, format = ArchiveFormat.TarGz)
        assertTrue(okSmall is ZipInspectResult.Ready)
        assertEquals(200, (okSmall as ZipInspectResult.Ready).index.entries.size)

        // A high-ratio gzip bomb exceeding the stream cap fails closed as Unsafe.
        val bombPayload = ByteArray(2 * 1024 * 1024)
        val bombTarGz =
            writeFile(
                "bomb.tar.gz",
                gzipBytes(
                    buildTarBytes(
                        listOf(
                            RawTarEntry(name = "zeros.bin".toByteArray(), payload = bombPayload),
                        ),
                    ),
                ),
            )
        assertEquals(
            ZipInspectResult.Unsafe,
            TarArchiveReader.inspect(
                file = bombTarGz,
                gzip = true,
                maxUncompressedStreamBytes = 512L * 1024,
            ),
        )

        // A normal-ratio (incompressible) tarball exceeding the stream cap reports Oversized.
        val noisy = ByteArray(256 * 1024)
        Random(42L).nextBytes(noisy)
        val bigNormalTarGz =
            writeFile(
                "big-normal.tar.gz",
                gzipBytes(
                    buildTarBytes(
                        listOf(RawTarEntry(name = "noisy.bin".toByteArray(), payload = noisy)),
                    ),
                ),
            )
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
            writeFile(
                "extract.tar.gz",
                gzipBytes(
                    buildTarBytes(
                        listOf(
                            RawTarEntry(name = "empty.txt".toByteArray(), payload = ByteArray(0)),
                            RawTarEntry(
                                name = "binary.txt".toByteArray(),
                                payload = byteArrayOf(0x41, 0x00, 0x42),
                            ),
                            RawTarEntry(
                                name = "big.txt".toByteArray(),
                                payload = "x".repeat(1024).toByteArray(),
                            ),
                        ),
                    ),
                ),
            )
        val ready = ZipArchiveReader.inspect(tarGz, format = ArchiveFormat.TarGz)
        assertTrue(ready is ZipInspectResult.Ready)
        val index = (ready as ZipInspectResult.Ready).index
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
        assertEquals(
            ZipTextExtractResult.Ready(
                text = "x".repeat(100),
                truncated = true,
                previewBytes = 100L,
                totalBytes = 1024L,
            ),
            ZipArchiveReader.extractEntryToText(
                archiveFile = tarGz,
                entry = bigEntry,
                maxBytes = 100L,
                format = ArchiveFormat.TarGz,
            ),
        )

        var cancelled = false
        try {
            ZipArchiveReader.extractEntryToText(
                archiveFile = tarGz,
                entry = bigEntry,
                checkActive = { throw CancellationException("cancelled") },
                format = ArchiveFormat.TarGz,
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun extractEntryToTextTruncatesOversizedTarAndTarGzCleanlyAndRejectsBinaryAndPrematureEof() {
        val prefix = "line1\n" + "a".repeat(22) + "中"
        val textPayload = (prefix + "\nline-tail-that-exceeds-limit").encodeToByteArray()
        val binaryPayload = ByteArray(64) { if (it == 10) 0 else 'x'.code.toByte() }
        val entries =
            listOf(
                RawTarEntry(name = "oversized.log".toByteArray(), payload = textPayload),
                RawTarEntry(name = "fake.log".toByteArray(), payload = binaryPayload),
            )
        val rawTarBytes = buildTarBytes(entries)
        val formats =
            listOf(
                ArchiveFormat.Tar to writeFile("oversized-text.tar", rawTarBytes),
                ArchiveFormat.TarGz to writeFile("oversized-text.tar.gz", gzipBytes(rawTarBytes)),
            )

        for ((format, archiveFile) in formats) {
            val inspected = ZipArchiveReader.inspect(archiveFile, format = format)
            val index = (inspected as ZipInspectResult.Ready).index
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

            var prefixCancelled = false
            try {
                ZipArchiveReader.extractEntryToText(
                    archiveFile = archiveFile,
                    entry = textEntry,
                    maxBytes = 30L,
                    checkActive = { throw CancellationException("prefix cancelled") },
                    format = format,
                )
            } catch (_: CancellationException) {
                prefixCancelled = true
            }
            assertTrue(prefixCancelled)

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
        val logReady =
            ZipArchiveReader.inspect(
                file = opaqueGz,
                format = ArchiveFormat.Gzip,
                archiveFilename = "server.log.gz",
            ) as ZipInspectResult.Ready
        assertEquals(ArchiveFormat.Gzip, logReady.index.format)
        val logEntry = logReady.index.entries.single()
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
        val emptyReady =
            ZipArchiveReader.inspect(emptyGz, format = ArchiveFormat.Gzip) as ZipInspectResult.Ready
        val emptyEntry = emptyReady.index.entries.single()
        assertEquals("empty.txt", emptyEntry.filename)
        assertEquals(0L, emptyEntry.uncompressedSize)
        assertEquals(
            ZipTextExtractResult.Ready(""),
            ZipArchiveReader.extractEntryToText(emptyGz, emptyEntry, format = ArchiveFormat.Gzip),
        )

        // Binary standalone .gz is rejected by text preview.
        val binaryGz = writeFile("fake.log.gz", gzipBytes(byteArrayOf(0x41, 0x00, 0x42, 0x43)))
        val binaryReady =
            ZipArchiveReader.inspect(binaryGz, format = ArchiveFormat.Gzip)
                as ZipInspectResult.Ready
        assertEquals(
            ZipTextExtractResult.Binary,
            ZipArchiveReader.extractEntryToText(
                binaryGz,
                binaryReady.index.entries.single(),
                format = ArchiveFormat.Gzip,
            ),
        )

        // Multi-member standalone .gz concatenates members accurately.
        val partA = "alpha-".encodeToByteArray()
        val partB = "beta".encodeToByteArray()
        val multiGz = writeFile("multi.txt.gz", gzipBytes(partA) + gzipBytes(partB))
        val multiReady =
            ZipArchiveReader.inspect(multiGz, format = ArchiveFormat.Gzip) as ZipInspectResult.Ready
        assertEquals(
            ZipTextExtractResult.Ready("alpha-beta"),
            ZipArchiveReader.extractEntryToText(
                multiGz,
                multiReady.index.entries.single(),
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
        val fnameReady =
            ZipArchiveReader.inspect(
                file = fnameGz,
                format = ArchiveFormat.Gzip,
                archiveFilename = "download.gz",
            ) as ZipInspectResult.Ready
        val fnameEntry = fnameReady.index.entries.single()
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
        val evilReady =
            ZipArchiveReader.inspect(
                file = evilFnameGz,
                format = ArchiveFormat.Gzip,
                archiveFilename = "download.gz",
            ) as ZipInspectResult.Ready
        val evilEntry = evilReady.index.entries.single()
        assertEquals("download", evilEntry.filename)

        // A .gz wrapping a valid TAR archive auto-expands as ArchiveFormat.TarGz.
        val tarInsideGz =
            writeFile(
                "backup.gz",
                gzipBytes(
                    buildTarBytes(
                        listOf(
                            RawTarEntry(
                                name = "nested/hello.txt".toByteArray(),
                                payload = "from tar inside gz".toByteArray(),
                            ),
                        ),
                    ),
                ),
            )
        val tarReady =
            ZipArchiveReader.inspect(
                file = tarInsideGz,
                format = ArchiveFormat.Gzip,
                archiveFilename = "backup.gz",
            ) as ZipInspectResult.Ready
        assertEquals(ArchiveFormat.TarGz, tarReady.index.format)
        assertEquals(
            listOf("nested/hello.txt"),
            tarReady.index.entries.map { it.normalizedPath },
        )
        assertEquals(
            ZipTextExtractResult.Ready("from tar inside gz"),
            ZipArchiveReader.extractEntryToText(
                tarInsideGz,
                tarReady.index.entries.single(),
                format = tarReady.index.format,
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
        val noisy = ByteArray(256 * 1024)
        Random(99L).nextBytes(noisy)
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
        val tarBytes =
            buildTarBytes(
                listOf(
                    RawTarEntry(
                        name = "contiguous.txt".toByteArray(),
                        payload = "contiguous payload".toByteArray(),
                        typeflag = '7'.code.toByte(),
                    ),
                ),
            )
        val decompressedTarGz = writeFile("proxy-decompressed.tar.gz", tarBytes)
        val ready =
            ZipArchiveReader.inspect(decompressedTarGz, format = ArchiveFormat.TarGz)
                as ZipInspectResult.Ready
        assertEquals(ArchiveFormat.Tar, ready.index.format)
        val entry = ready.index.entries.single()
        assertEquals("contiguous.txt", entry.filename)
        assertEquals(
            ZipTextExtractResult.Ready("contiguous payload"),
            ZipArchiveReader.extractEntryToText(
                decompressedTarGz,
                entry,
                format = ready.index.format,
            ),
        )

        val twoEntryTar =
            buildTarBytes(
                listOf(
                    RawTarEntry(name = "a.txt".toByteArray(), payload = "a".toByteArray()),
                    RawTarEntry(name = "b.txt".toByteArray(), payload = "b".toByteArray()),
                ),
            )
        val tooManyTarGz = writeFile("proxy-too-many.tar.gz", twoEntryTar)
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
