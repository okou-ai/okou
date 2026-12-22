package ai.okou.android.artifacts

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ZipArchiveReaderTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun writeStandardZip(name: String, entries: List<Pair<String, ByteArray>>): File {
        val file = temporary.newFile(name)
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((entryName, bytes) in entries) {
                zos.putNextEntry(ZipEntry(entryName))
                if (!entryName.endsWith("/")) {
                    zos.write(bytes)
                }
                zos.closeEntry()
            }
        }
        return file
    }

    private data class RawZipEntrySpec(
        val nameBytes: ByteArray,
        val payload: ByteArray,
        val gpbf: Int = 0,
        val method: Int = ZipEntry.STORED,
        val uncompressedSizeOverride: Int? = null,
        val localGpbf: Int = gpbf,
        val localMethod: Int = method,
    )

    private fun writeRawZip(name: String, specs: List<RawZipEntrySpec>): File {
        val file = temporary.newFile(name)
        val out = ByteArrayOutputStream()
        val cd = ByteArrayOutputStream()

        fun ByteArrayOutputStream.writeU16(v: Int) {
            write(v and 0xFF)
            write((v ushr 8) and 0xFF)
        }

        fun ByteArrayOutputStream.writeU32(v: Int) {
            write(v and 0xFF)
            write((v ushr 8) and 0xFF)
            write((v ushr 16) and 0xFF)
            write((v ushr 24) and 0xFF)
        }

        for (spec in specs) {
            val localOffset = out.size()
            val crc = CRC32().apply { update(spec.payload) }.value.toInt()
            val compressedBytes =
                if (spec.method == ZipEntry.DEFLATED) {
                    val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
                    deflater.setInput(spec.payload)
                    deflater.finish()
                    val buf = ByteArray(4096)
                    val baos = ByteArrayOutputStream()
                    while (!deflater.finished()) {
                        val n = deflater.deflate(buf)
                        if (n > 0) baos.write(buf, 0, n)
                    }
                    deflater.end()
                    baos.toByteArray()
                } else {
                    spec.payload
                }
            val uncompressedSize = spec.uncompressedSizeOverride ?: spec.payload.size

            // Local file header
            out.writeU32(0x04034B50)
            out.writeU16(20)
            out.writeU16(spec.localGpbf)
            out.writeU16(spec.localMethod)
            out.writeU16(0)
            out.writeU16(0)
            out.writeU32(crc)
            out.writeU32(compressedBytes.size)
            out.writeU32(uncompressedSize)
            out.writeU16(spec.nameBytes.size)
            out.writeU16(0)
            out.write(spec.nameBytes)
            out.write(compressedBytes)

            // Central directory header
            cd.writeU32(0x02014B50)
            cd.writeU16(20)
            cd.writeU16(20)
            cd.writeU16(spec.gpbf)
            cd.writeU16(spec.method)
            cd.writeU16(0)
            cd.writeU16(0)
            cd.writeU32(crc)
            cd.writeU32(compressedBytes.size)
            cd.writeU32(uncompressedSize)
            cd.writeU16(spec.nameBytes.size)
            cd.writeU16(0)
            cd.writeU16(0)
            cd.writeU16(0)
            cd.writeU16(0)
            cd.writeU32(0)
            cd.writeU32(localOffset)
            cd.write(spec.nameBytes)
        }

        val cdOffset = out.size()
        val cdBytes = cd.toByteArray()
        out.write(cdBytes)

        // End of Central Directory
        val eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
        eocd.putInt(0x06054B50)
        eocd.putShort(0)
        eocd.putShort(0)
        eocd.putShort(specs.size.toShort())
        eocd.putShort(specs.size.toShort())
        eocd.putInt(cdBytes.size)
        eocd.putInt(cdOffset)
        eocd.putShort(0)
        out.write(eocd.array())

        file.writeBytes(out.toByteArray())
        return file
    }

    private fun inspectReady(file: File): ZipArchiveIndex {
        val result = ZipArchiveReader.inspect(file)
        assertTrue("Expected Ready, got $result", result is ZipInspectResult.Ready)
        return (result as ZipInspectResult.Ready).index
    }

    @Test
    fun directoryGroupedFlatOrderingRootFirstAndAlphabeticalSubdirectories() {
        val file =
            writeStandardZip(
                "grouped.zip",
                listOf(
                    "docs/spec.md" to "# Spec".toByteArray(),
                    "zeta.txt" to "z".toByteArray(),
                    "assets/images/logo.png" to byteArrayOf(1, 2, 3),
                    "alpha.txt" to "a".toByteArray(),
                    "docs/API.md" to "# API".toByteArray(),
                    "docs/" to ByteArray(0),
                    "assets/icon.webp" to byteArrayOf(4, 5),
                ),
            )

        val index = inspectReady(file)

        assertEquals(
            listOf("", "assets", "assets/images", "docs"),
            index.groups.map { it.directoryPath },
        )
        assertTrue(index.groups[0].isRoot)
        assertEquals(listOf("alpha.txt", "zeta.txt"), index.groups[0].entries.map { it.filename })
        assertEquals(listOf("icon.webp"), index.groups[1].entries.map { it.filename })
        assertEquals(listOf("logo.png"), index.groups[2].entries.map { it.filename })
        assertEquals(listOf("API.md", "spec.md"), index.groups[3].entries.map { it.filename })

        assertEquals(
            listOf(
                "alpha.txt",
                "zeta.txt",
                "assets/icon.webp",
                "assets/images/logo.png",
                "docs/API.md",
                "docs/spec.md",
            ),
            index.entries.map { it.normalizedPath },
        )
        assertEquals(0, index.encryptedCount)
        assertFalse(index.allEncrypted)
    }

    @Test
    fun rootOnlyArchiveProducesSingleRootGroupWithNoSubdirectories() {
        val file =
            writeStandardZip(
                "root-only.zip",
                listOf(
                    "b.txt" to "bbb".toByteArray(),
                    "a.md" to "aa".toByteArray(),
                ),
            )
        val index = inspectReady(file)
        assertEquals(1, index.groups.size)
        assertTrue(index.groups.single().isRoot)
        assertEquals(listOf("a.md", "b.txt"), index.entries.map { it.filename })
        assertEquals(5L, index.totalUncompressedBytes)
    }

    @Test
    fun decodesUtf8FlaggedAndLegacyGb18030Filenames() {
        val gb18030 = Charset.forName("GB18030")
        val legacyFile =
            writeRawZip(
                "legacy-gb.zip",
                listOf(
                    RawZipEntrySpec(
                        nameBytes = "报告/季度总结.txt".toByteArray(gb18030),
                        payload = "中文内容".toByteArray(Charsets.UTF_8),
                        gpbf = 0,
                    ),
                ),
            )
        val index = inspectReady(legacyFile)
        assertEquals("GB18030", index.charsetName)
        val entry = index.entries.single()
        assertEquals("报告", entry.directoryPath)
        assertEquals("季度总结.txt", entry.filename)

        val text = ZipArchiveReader.extractEntryToText(legacyFile, entry)
        assertEquals(ZipTextExtractResult.Ready("中文内容"), text)
    }

    @Test
    fun detectsEncryptedEntriesByGpbfAndAesMethodWithoutFailingListing() {
        val file =
            writeRawZip(
                "encrypted.zip",
                listOf(
                    RawZipEntrySpec(
                        nameBytes = "plain.txt".toByteArray(Charsets.UTF_8),
                        payload = "visible".toByteArray(Charsets.UTF_8),
                        gpbf = 0x0800,
                    ),
                    RawZipEntrySpec(
                        nameBytes = "classic-secret.txt".toByteArray(Charsets.UTF_8),
                        payload = byteArrayOf(1, 2, 3, 4),
                        gpbf = 0x0001 or 0x0800,
                    ),
                    RawZipEntrySpec(
                        nameBytes = "aes-secret.pdf".toByteArray(Charsets.UTF_8),
                        payload = byteArrayOf(5, 6, 7, 8),
                        gpbf = 0x0800,
                        method = 99,
                    ),
                ),
            )
        val index = inspectReady(file)
        assertEquals(3, index.entries.size)
        assertEquals(2, index.encryptedCount)
        assertFalse(index.allEncrypted)

        val byName = index.entries.associateBy { it.filename }
        assertFalse(byName.getValue("plain.txt").isEncrypted)
        assertTrue(byName.getValue("classic-secret.txt").isEncrypted)
        assertTrue(byName.getValue("aes-secret.pdf").isEncrypted)

        assertEquals(
            ZipTextExtractResult.Ready("visible"),
            ZipArchiveReader.extractEntryToText(file, byName.getValue("plain.txt")),
        )
        assertEquals(
            ZipTextExtractResult.Encrypted,
            ZipArchiveReader.extractEntryToText(file, byName.getValue("classic-secret.txt")),
        )
        assertEquals(
            ZipExtractResult.Encrypted,
            ZipArchiveReader.extractEntryToFile(
                file,
                byName.getValue("aes-secret.pdf"),
                temporary.newFolder("enc-out"),
            ),
        )
    }

    @Test
    fun listsEntriesAsEncryptedWhenEitherZipHeaderMarksThem() {
        val file =
            writeRawZip(
                "mixed.zip",
                listOf(
                    // Keep the first local header outside the buffered ZIP tail.
                    RawZipEntrySpec("flag.bin".toByteArray(), ByteArray(70_000), localGpbf = 1),
                    RawZipEntrySpec("aes.docx".toByteArray(), byteArrayOf(1), localMethod = 99),
                    RawZipEntrySpec(
                        "central.txt".toByteArray(),
                        byteArrayOf(2),
                        gpbf = 1,
                        localGpbf = 0,
                    ),
                    RawZipEntrySpec("plain.txt".toByteArray(), "ok".toByteArray()),
                ),
            )
        val index = inspectReady(file)
        assertEquals(3, index.encryptedCount)
        assertEquals(
            setOf("flag.bin", "aes.docx", "central.txt"),
            index.entries.filter { it.isEncrypted }.map { it.filename }.toSet(),
        )
        val plain = index.entries.single { !it.isEncrypted }
        assertEquals(
            ZipTextExtractResult.Ready("ok"),
            ZipArchiveReader.extractEntryToText(file, plain),
        )
    }

    @Test
    fun filtersMacOsMetadataEntriesAndReturnsEmptyWhenOnlyMetadata() {
        val mixed =
            writeStandardZip(
                "macos.zip",
                listOf(
                    "__MACOSX/._notes.txt" to byteArrayOf(0, 1),
                    ".DS_Store" to byteArrayOf(2, 3),
                    "sub/.DS_Store" to byteArrayOf(4, 5),
                    "notes.txt" to "real".toByteArray(),
                ),
            )
        val index = inspectReady(mixed)
        assertEquals(listOf("notes.txt"), index.entries.map { it.normalizedPath })

        val onlyMeta =
            writeStandardZip(
                "only-macos.zip",
                listOf(
                    "__MACOSX/._a" to byteArrayOf(0),
                    ".DS_Store" to byteArrayOf(1),
                ),
            )
        assertEquals(ZipInspectResult.Empty, ZipArchiveReader.inspect(onlyMeta))
    }

    @Test
    fun rejectsZipSlipTraversalAndUnsafePaths() {
        val mixed =
            writeStandardZip(
                "zipslip-mixed.zip",
                listOf(
                    "../evil.txt" to "bad".toByteArray(),
                    "a/../../evil2.txt" to "bad".toByteArray(),
                    "/etc/passwd" to "bad".toByteArray(),
                    "C:\\Windows\\system.ini" to "bad".toByteArray(),
                    "dir\\..\\escape.txt" to "bad".toByteArray(),
                    "bad\u0000name.txt" to "bad".toByteArray(),
                    "safe/good.txt" to "ok".toByteArray(),
                ),
            )
        val index = inspectReady(mixed)
        assertEquals(listOf("safe/good.txt"), index.entries.map { it.normalizedPath })

        val onlyUnsafe =
            writeStandardZip(
                "zipslip-only.zip",
                listOf("../escape.txt" to "bad".toByteArray()),
            )
        assertEquals(ZipInspectResult.Corrupt, ZipArchiveReader.inspect(onlyUnsafe))
    }

    @Test
    fun enforcesMaxEntriesLimit() {
        val entries = (1..6).map { i -> "file-$i.txt" to "x".toByteArray() }
        val file = writeStandardZip("many.zip", entries)
        assertEquals(
            ZipInspectResult.TooManyEntries,
            ZipArchiveReader.inspect(file, maxEntries = 5),
        )
        assertTrue(ZipArchiveReader.inspect(file, maxEntries = 6) is ZipInspectResult.Ready)
    }

    @Test
    fun oversizedLocalArchivesAreRejectedBeforeFormatSpecificParsing() {
        val file = temporary.newFile("oversized")
        RandomAccessFile(file, "rw").use { it.setLength(MAX_ZIP_BYTES + 1) }
        for (format in ArchiveFormat.entries) {
            assertEquals(
                ZipInspectResult.Oversized,
                ZipArchiveReader.inspect(file, format = format),
            )
        }
    }

    @Test
    fun returnsEmptyOrCorruptForEmptyAndMalformedArchives() {
        val empty = writeStandardZip("empty.zip", emptyList())
        assertEquals(ZipInspectResult.Empty, ZipArchiveReader.inspect(empty))

        val dirsOnly =
            writeStandardZip("dirs.zip", listOf("a/" to ByteArray(0), "a/b/" to ByteArray(0)))
        assertEquals(ZipInspectResult.Empty, ZipArchiveReader.inspect(dirsOnly))

        val corrupt = temporary.newFile("corrupt.zip").apply { writeText("not a zip archive") }
        assertEquals(ZipInspectResult.Corrupt, ZipArchiveReader.inspect(corrupt))

        val missing = File(temporary.root, "does-not-exist.zip")
        assertEquals(ZipInspectResult.Corrupt, ZipArchiveReader.inspect(missing))
    }

    @Test
    fun extractsEntryToSyntheticFilenameAndStreamsCleanly() {
        val payload = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val file = writeStandardZip("media.zip", listOf("sub/weird name (1).PNG" to payload))
        val entry = inspectReady(file).entries.single()
        val targetDir = temporary.newFolder("extract-synthetic")

        val extracted = ZipArchiveReader.extractEntryToFile(file, entry, targetDir)
        assertTrue(extracted is ZipExtractResult.Ready)
        val outFile = (extracted as ZipExtractResult.Ready).file
        assertEquals(targetDir.canonicalFile, outFile.canonicalFile.parentFile)
        assertTrue(outFile.name.matches(Regex("^entry-\\d+\\.png$")))
        assertArrayEquals(payload, outFile.readBytes())

        val streamed = ByteArrayOutputStream()
        val streamResult =
            ZipArchiveReader.extractEntryToStream(
                archiveFile = file,
                entry = entry,
                maxBytes = 1024L,
                output = streamed,
            )
        assertEquals(ZipStreamResult.Ready(payload.size.toLong()), streamResult)
        assertArrayEquals(payload, streamed.toByteArray())
    }

    @Test
    fun releasingAnEarlierExtractionKeepsTheReopenedArchiveReadable() {
        val inner = writeStandardZip("inner.zip", listOf("notes.txt" to "hello".toByteArray()))
        val outer = writeStandardZip("outer.zip", listOf("inner.zip" to inner.readBytes()))
        val entry = inspectReady(outer).entries.single()
        val layer = temporary.newFolder()

        fun extract() =
            (ZipArchiveReader.extractEntryToFile(outer, entry, layer) as ZipExtractResult.Ready)
                .file

        val previous = extract()
        val reopened = extract()
        // A quick swipe back can reopen the entry before the first inspection releases it.
        assertTrue(previous.delete())
        assertEquals("notes.txt", inspectReady(reopened).entries.single().filename)
    }

    @Test
    fun extractEntryToTextDecodesUtf8StripsBomAndRejectsBinaryNulBytes() {
        val bomUtf8 = "\uFEFFHello UTF-8".toByteArray(Charsets.UTF_8)
        val binaryTxt = byteArrayOf(0x41, 0x42, 0x00, 0x43)
        val file =
            writeStandardZip(
                "text-cases.zip",
                listOf(
                    "bom.txt" to bomUtf8,
                    "binary.txt" to binaryTxt,
                ),
            )
        val byName = inspectReady(file).entries.associateBy { it.filename }

        assertEquals(
            ZipTextExtractResult.Ready("Hello UTF-8"),
            ZipArchiveReader.extractEntryToText(file, byName.getValue("bom.txt")),
        )
        assertEquals(
            ZipTextExtractResult.Binary,
            ZipArchiveReader.extractEntryToText(file, byName.getValue("binary.txt")),
        )
    }

    @Test
    fun enforcesMaxBytesAndSuspiciousCompressionRatioZipBombGuard() {
        // 2 MiB of zeros compresses down to ~2 KiB -> ratio ~1000x (> 100x limit & > 1 MiB
        // threshold).
        val zeroBomb = ByteArray(2 * 1024 * 1024)
        val bombZip =
            writeRawZip(
                "bomb.zip",
                listOf(
                    RawZipEntrySpec(
                        nameBytes = "bomb.bin".toByteArray(Charsets.UTF_8),
                        payload = zeroBomb,
                        gpbf = 0x0800,
                        method = ZipEntry.DEFLATED,
                    ),
                ),
            )
        val entry = inspectReady(bombZip).entries.single()

        val extractDir = temporary.newFolder("bomb-out")
        assertEquals(
            ZipExtractResult.Unsafe,
            ZipArchiveReader.extractEntryToFile(
                archiveFile = bombZip,
                entry = entry,
                targetDir = extractDir,
                maxBytes = 10 * 1024 * 1024L,
            ),
        )
        assertTrue(extractDir.listFiles().orEmpty().isEmpty())

        // Also enforce strict maxBytes limit.
        assertEquals(
            ZipExtractResult.TooLarge,
            ZipArchiveReader.extractEntryToFile(
                archiveFile = bombZip,
                entry = entry,
                targetDir = extractDir,
                maxBytes = 1024L,
            ),
        )
    }

    @Test
    fun classifyEntryAndMimeTypeCoverPreviewKindsAndExtensionlessDocs() {
        val kindCases =
            listOf(
                ZipEntryKind.Image to
                    "photo.WEBP logo.svg favicon.ico raw.dng live.heics anim.avifs photo.hif",
                ZipEntryKind.Pdf to "spec.pdf",
                ZipEntryKind.Video to
                    "demo.mp4 clip.avi stream.flv mobile.3g2 movie.mpeg clip.ogv capture.m2ts",
                ZipEntryKind.Audio to "clip.m4a voice.amr track.mka",
                ZipEntryKind.Zip to
                    "nested.ZIP archive.tar server.log.gz lib.jar sdk.aar pkg.whl comic.cbz",
                ZipEntryKind.Document to
                    "app.ts README.md data.csv Main.kt changes.diff fix.patch style.scss native.cxx rules.mk Dockerfile Makefile README LICENSE",
                ZipEntryKind.Other to
                    "app.apk bundle.xapk report.docx deck.pptx book.epub archive.7z binaryblob",
            )
        for ((expectedKind, names) in kindCases) {
            for (name in names.split(' ')) {
                assertEquals(name, expectedKind, ZipArchiveReader.classifyEntry(name))
            }
        }

        val mimeCases =
            listOf(
                "logo.svg" to "image/svg+xml",
                "raw.dng" to "image/x-adobe-dng",
                "live.heics" to "image/heic-sequence",
                "clip.avi" to "video/x-msvideo",
                "stream.flv" to "video/x-flv",
                "capture.m2ts" to "video/mp2t",
                "app.ts" to "text/plain",
                "README.md" to "text/markdown",
                "data.csv" to "text/csv",
                "deploy.yaml" to "text/yaml",
                "deploy.yml" to "text/yaml",
                "index.mjs" to "text/javascript",
                "nested.zip" to "application/zip",
                "lib.jar" to "application/java-archive",
                "comic.cbz" to "application/vnd.comicbook+zip",
                "server.log.gz" to "application/gzip",
                "pkg.whl" to "application/zip",
                "README" to "text/plain",
                "archive.bin" to "application/octet-stream",
            )
        for ((name, expectedMime) in mimeCases) {
            assertEquals(name, expectedMime, ZipArchiveReader.mimeTypeForEntry(name))
        }
    }

    @Test
    fun rejectsCorruptCrcAndStoredSizeMismatchWithoutProducingReadyResult() {
        val mismatched =
            writeRawZip(
                "stored-mismatch.zip",
                listOf(
                    RawZipEntrySpec(
                        nameBytes = "bad.txt".toByteArray(Charsets.UTF_8),
                        payload = "hello world".toByteArray(Charsets.UTF_8),
                        gpbf = 0x0800,
                        method = ZipEntry.STORED,
                        uncompressedSizeOverride = 5,
                    ),
                ),
            )
        val index = inspectReady(mismatched)
        val out = ByteArrayOutputStream()
        assertEquals(
            ZipStreamResult.Failed,
            ZipArchiveReader.extractEntryToStream(
                archiveFile = mismatched,
                entry = index.entries.single(),
                maxBytes = 1024L,
                output = out,
            ),
        )
        assertEquals(0, out.size())

        // Corrupt a single payload byte in a valid archive -> CRC32 check fails extraction.
        val valid =
            writeStandardZip("crc-test.zip", listOf("data.txt" to "abcdefghij".toByteArray()))
        val validEntry = inspectReady(valid).entries.single()
        val bytes = valid.readBytes()
        val dataPos = validEntry.localHeaderOffset.toInt() + 30 + "data.txt".length
        bytes[dataPos] = (bytes[dataPos].toInt() xor 0xFF).toByte()
        valid.writeBytes(bytes)
        assertEquals(
            ZipTextExtractResult.Failed,
            ZipArchiveReader.extractEntryToText(valid, validEntry),
        )
    }

    @Test
    fun extractEntryToTextTruncatesOversizedStoredAndDeflatedEntriesCleanlyAtUtf8Boundary() {
        val prefix =
            "line1\n" + "a".repeat(22) + "中" // 6 + 22 + 3 = 31 bytes (cut at 30 splits '中')
        val payload = (prefix + "\nline-tail-that-exceeds-limit").encodeToByteArray()
        val zip =
            writeRawZip(
                "oversized-text.zip",
                listOf(
                    RawZipEntrySpec(
                        nameBytes = "stored.log".toByteArray(Charsets.UTF_8),
                        payload = payload,
                        gpbf = 0x0800,
                        method = ZipEntry.STORED,
                    ),
                    RawZipEntrySpec(
                        nameBytes = "deflated.log".toByteArray(Charsets.UTF_8),
                        payload = payload,
                        gpbf = 0x0800,
                        method = ZipEntry.DEFLATED,
                    ),
                ),
            )
        for (entry in inspectReady(zip).entries) {
            val result =
                ZipArchiveReader.extractEntryToText(
                    archiveFile = zip,
                    entry = entry,
                    maxBytes = 30L,
                ) as ZipTextExtractResult.Ready
            assertTrue(entry.filename, result.truncated)
            assertEquals(30L, result.previewBytes)
            assertEquals(payload.size.toLong(), result.totalBytes)
            assertEquals("line1\n" + "a".repeat(22), result.text)
        }
    }

    @Test
    fun extractEntryToTextRejectsBinaryPrefixAndSpoofedOrPrematurelyEndedOversizedEntries() {
        val binaryPayload = ByteArray(64) { if (it == 10) 0 else 'x'.code.toByte() }
        val binaryZip = writeStandardZip("oversized-bin.zip", listOf("fake.log" to binaryPayload))
        assertEquals(
            ZipTextExtractResult.Binary,
            ZipArchiveReader.extractEntryToText(
                binaryZip,
                inspectReady(binaryZip).entries.single(),
                maxBytes = 32L,
            ),
        )

        val shortPayload = "short".encodeToByteArray()
        val prematureZip =
            writeRawZip(
                "premature.zip",
                listOf(
                    RawZipEntrySpec(
                        nameBytes = "corrupt.log".toByteArray(Charsets.UTF_8),
                        payload = shortPayload,
                        gpbf = 0x0800,
                        method = ZipEntry.DEFLATED,
                        uncompressedSizeOverride = 1024,
                    ),
                ),
            )
        assertEquals(
            ZipTextExtractResult.Failed,
            ZipArchiveReader.extractEntryToText(
                prematureZip,
                inspectReady(prematureZip).entries.single(),
                maxBytes = 32L,
            ),
        )

        val spoofedZip =
            writeRawZip(
                "spoofed.zip",
                listOf(
                    RawZipEntrySpec(
                        nameBytes = "spoof.log".toByteArray(Charsets.UTF_8),
                        payload = "a".repeat(128).encodeToByteArray(),
                        gpbf = 0x0800,
                        method = ZipEntry.DEFLATED,
                        uncompressedSizeOverride = 16,
                    ),
                ),
            )
        assertEquals(
            ZipTextExtractResult.TooLarge,
            ZipArchiveReader.extractEntryToText(
                spoofedZip,
                inspectReady(spoofedZip).entries.single(),
                maxBytes = 32L,
            ),
        )
    }

    @Test
    fun classifiesSvgAsImageAndHtmlAndExtensionlessFilesAsDocuments() {
        assertEquals(MAX_ARTIFACT_TEXT_BYTES, MAX_ZIP_TEXT_BYTES)
        assertEquals(ZipEntryKind.Image, ZipArchiveReader.classifyEntry("diagram.svg"))
        assertEquals("image/svg+xml", ZipArchiveReader.mimeTypeForEntry("diagram.svg"))
        assertEquals(ZipEntryKind.Document, ZipArchiveReader.classifyEntry("index.html"))
        assertEquals("text/html", ZipArchiveReader.mimeTypeForEntry("index.html"))
        assertEquals(ZipEntryKind.Document, ZipArchiveReader.classifyEntry("PAGE.HTM"))
        assertEquals("text/html", ZipArchiveReader.mimeTypeForEntry("PAGE.HTM"))
        for (name in listOf("README", "Makefile", "Dockerfile", "LICENSE")) {
            assertEquals(name, ZipEntryKind.Document, ZipArchiveReader.classifyEntry(name))
            assertEquals(name, "text/plain", ZipArchiveReader.mimeTypeForEntry(name))
        }
        assertEquals(ZipEntryKind.Document, ZipArchiveReader.classifyEntry("app.ts"))
        assertEquals("text/plain", ZipArchiveReader.mimeTypeForEntry("app.ts"))
    }
}
