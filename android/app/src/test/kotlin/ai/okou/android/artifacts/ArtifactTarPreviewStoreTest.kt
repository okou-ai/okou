package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.LocalFilePreviewKind
import ai.okou.android.chat.isAttachmentArchive
import ai.okou.android.chat.localFilePreviewKind
import ai.okou.android.chat.normalizeAttachmentFilename
import ai.okou.android.jsonResponse
import androidx.lifecycle.ViewModelStore
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ArtifactTarPreviewStoreTest {
    private fun buildTarBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((name, payload) in entries) {
            val header = ByteArray(512)
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            nameBytes.copyInto(header, 0, 0, minOf(nameBytes.size, 100))
            "0000644\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 100)
            "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 108)
            "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 116)
            (payload.size.toLong().toString(8).padStart(11, '0') + "\u0000")
                .toByteArray(Charsets.US_ASCII)
                .copyInto(header, 124)
            "00000000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 136)
            for (i in 148 until 156) header[i] = ' '.code.toByte()
            header[156] = '0'.code.toByte()
            "ustar\u000000".toByteArray(Charsets.US_ASCII).copyInto(header, 257)
            var sum = 0L
            for (b in header) sum += (b.toInt() and 0xFF).toLong()
            (sum.toString(8).padStart(6, '0') + "\u0000 ")
                .toByteArray(Charsets.US_ASCII)
                .copyInto(header, 148)
            out.write(header)
            if (payload.isNotEmpty()) {
                out.write(payload)
                val rem = payload.size % 512
                if (rem != 0) out.write(ByteArray(512 - rem))
            }
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    private fun buildZipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun buildTarGzBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(buildTarBytes(entries)) }
        return out.toByteArray()
    }

    private fun withCatalog(
        routes: ChatListApiFixture.(String?) -> MockResponse? = { null },
        block: suspend TestScope.(ChatListApiFixture, ArtifactCatalogModel) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                ArtifactApiFixture(api).apply { install() }
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    api.routes(request.requestUrl?.encodedPath) ?: previous(request)
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)
                block(api, model)
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun loadsRemoteTarGzPlainTarStandaloneGzAndJarWhileExcludingApkAndDocx() {
        val tarGzId = "20000000-1000-4000-8000-000000000001"
        val tarId = "20000000-1000-4000-8000-000000000002"
        val plainGzId = "20000000-1000-4000-8000-000000000003"
        val jarId = "20000000-1000-4000-8000-000000000005"
        val apkId = "20000000-1000-4000-8000-000000000006"
        val docxId = "20000000-1000-4000-8000-000000000007"
        val excludedDownloads = AtomicInteger()
        val tarGzBytes = buildTarGzBytes(listOf("./README.md" to "Hello TarGz".toByteArray()))
        val tarBytes = buildTarBytes(listOf("docs/info.txt" to "Hello Tar".toByteArray()))
        val plainGzBytes =
            ByteArrayOutputStream()
                .apply { GZIPOutputStream(this).use { it.write("plain log\n".toByteArray()) } }
                .toByteArray()
        val jarBytes =
            buildZipBytes(listOf("META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n".toByteArray()))

        withCatalog(
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$tarGzId" ->
                        jsonResponse(
                            """{"id":"$tarGzId","title":"release.tar.gz","kind":"file","createdAt":"2026-12-18T10:00:00.000Z","updatedAt":"2026-12-18T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-tgz-1","filename":"release.tar.gz","contentType":"application/gzip","size":${tarGzBytes.size},"url":"/artifacts/tgz0000001.gz","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/tgz0000001.gz" ->
                        jsonResponse(
                            """{"artifactId":"$tarGzId","url":"${server.url("/bytes/release.tar.gz")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${server.url("/bytes/release.tar.gz")}","downloadAllowed":true,"filename":"release.tar.gz","contentType":"application/gzip","target":{"kind":"file","id":"file-tgz-1"}}""",
                        )
                    "/bytes/release.tar.gz" -> MockResponse().setBody(Buffer().write(tarGzBytes))
                    "/api/artifacts/catalog/$tarId" ->
                        jsonResponse(
                            """{"id":"$tarId","title":"bundle.tar","kind":"file","createdAt":"2026-12-18T10:00:00.000Z","updatedAt":"2026-12-18T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-tar-1","filename":"bundle.tar","contentType":"application/x-tar","size":${tarBytes.size},"url":"/artifacts/tar0000001.tar","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/tar0000001.tar" ->
                        jsonResponse(
                            """{"artifactId":"$tarId","url":"${server.url("/bytes/bundle.tar")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${server.url("/bytes/bundle.tar")}","downloadAllowed":true,"filename":"bundle.tar","contentType":"application/x-tar","target":{"kind":"file","id":"file-tar-1"}}""",
                        )
                    "/bytes/bundle.tar" -> MockResponse().setBody(Buffer().write(tarBytes))
                    "/api/artifacts/catalog/$plainGzId" ->
                        jsonResponse(
                            """{"id":"$plainGzId","title":"server.log.gz","kind":"file","createdAt":"2026-12-18T10:00:00.000Z","updatedAt":"2026-12-18T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-gz-1","filename":"server.log.gz","contentType":"application/gzip","size":${plainGzBytes.size},"url":"/artifacts/loggz00001.gz","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/loggz00001.gz" ->
                        jsonResponse(
                            """{"artifactId":"$plainGzId","url":"${server.url("/bytes/server.log.gz")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${server.url("/bytes/server.log.gz")}","downloadAllowed":true,"filename":"server.log.gz","contentType":"application/gzip","target":{"kind":"file","id":"file-gz-1"}}""",
                        )
                    "/bytes/server.log.gz" -> MockResponse().setBody(Buffer().write(plainGzBytes))
                    "/api/artifacts/catalog/$jarId" ->
                        jsonResponse(
                            """{"id":"$jarId","title":"lib.jar","kind":"file","createdAt":"2026-12-18T10:00:00.000Z","updatedAt":"2026-12-18T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-jar-1","filename":"lib.jar","contentType":"application/java-archive","size":${jarBytes.size},"url":"/artifacts/lib0000001.jar","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/lib0000001.jar" ->
                        jsonResponse(
                            """{"artifactId":"$jarId","url":"${server.url("/bytes/lib.jar")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${server.url("/bytes/lib.jar")}","downloadAllowed":true,"filename":"lib.jar","contentType":"application/java-archive","target":{"kind":"file","id":"file-jar-1"}}""",
                        )
                    "/bytes/lib.jar" -> MockResponse().setBody(Buffer().write(jarBytes))
                    "/api/artifacts/catalog/$apkId" ->
                        jsonResponse(
                            """{"id":"$apkId","title":"app-release.apk","kind":"file","createdAt":"2026-12-18T10:00:00.000Z","updatedAt":"2026-12-18T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-apk-1","filename":"app-release.apk","contentType":"application/zip","size":${jarBytes.size},"url":"/artifacts/apk0000001.apk","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/apk0000001.apk" ->
                        jsonResponse(
                            """{"artifactId":"$apkId","url":"${server.url("/bytes/app-release.apk")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${server.url("/bytes/app-release.apk")}","downloadAllowed":true,"filename":"app-release.apk","contentType":"application/zip","target":{"kind":"file","id":"file-apk-1"}}""",
                        )
                    "/bytes/app-release.apk" -> {
                        excludedDownloads.incrementAndGet()
                        MockResponse().setBody(Buffer().write(jarBytes))
                    }
                    "/api/artifacts/catalog/$docxId" ->
                        jsonResponse(
                            """{"id":"$docxId","title":"report.docx","kind":"file","createdAt":"2026-12-18T10:00:00.000Z","updatedAt":"2026-12-18T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-docx-1","filename":"report.docx","contentType":"application/zip","size":${jarBytes.size},"url":"/artifacts/docx000001.docx","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/docx000001.docx" ->
                        jsonResponse(
                            """{"artifactId":"$docxId","url":"${server.url("/bytes/report.docx")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${server.url("/bytes/report.docx")}","downloadAllowed":true,"filename":"report.docx","contentType":"application/zip","target":{"kind":"file","id":"file-docx-1"}}""",
                        )
                    "/bytes/report.docx" -> {
                        excludedDownloads.incrementAndGet()
                        MockResponse().setBody(Buffer().write(jarBytes))
                    }
                    else -> null
                }
            },
        ) { _, model ->
            model.select(tarGzId, ArtifactItem(tarGzId, "release.tar.gz", ArtifactKind.File, null))
            val tarGzState =
                checkNotNull(
                    model.observePreview(tarGzId).first { it?.content is ArtifactContent.Zip },
                )
            val tarGzIndex = (tarGzState.content as ArtifactContent.Zip).index
            assertEquals(ArchiveFormat.TarGz, tarGzIndex.format)
            assertEquals(listOf("README.md"), tarGzIndex.entries.map { it.normalizedPath })

            model.select(tarId, ArtifactItem(tarId, "bundle.tar", ArtifactKind.File, null))
            val tarState =
                checkNotNull(
                    model.observePreview(tarId).first { it?.content is ArtifactContent.Zip },
                )
            val tarIndex = (tarState.content as ArtifactContent.Zip).index
            assertEquals(ArchiveFormat.Tar, tarIndex.format)
            assertEquals(listOf("docs/info.txt"), tarIndex.entries.map { it.normalizedPath })

            model.select(
                plainGzId,
                ArtifactItem(plainGzId, "server.log.gz", ArtifactKind.File, null),
            )
            val gzState =
                checkNotNull(
                    model.observePreview(plainGzId).first { it?.content is ArtifactContent.Zip },
                )
            val gzIndex = (gzState.content as ArtifactContent.Zip).index
            assertEquals(ArchiveFormat.Gzip, gzIndex.format)
            assertEquals(listOf("server.log"), gzIndex.entries.map { it.normalizedPath })

            model.select(jarId, ArtifactItem(jarId, "lib.jar", ArtifactKind.File, null))
            val jarState =
                checkNotNull(
                    model.observePreview(jarId).first { it?.content is ArtifactContent.Zip },
                )
            val jarIndex = (jarState.content as ArtifactContent.Zip).index
            assertEquals(ArchiveFormat.Zip, jarIndex.format)
            assertEquals(
                listOf("META-INF/MANIFEST.MF"),
                jarIndex.entries.map { it.normalizedPath },
            )

            model.select(apkId, ArtifactItem(apkId, "app-release.apk", ArtifactKind.File, null))
            val apkState =
                checkNotNull(
                    model.observePreview(apkId).first {
                        it?.content == ArtifactContent.Unsupported
                    },
                )
            assertEquals(ArtifactKind.File, apkState.item?.kind)
            assertFalse(apkState.isZip)

            model.select(docxId, ArtifactItem(docxId, "report.docx", ArtifactKind.File, null))
            val docxState =
                checkNotNull(
                    model.observePreview(docxId).first {
                        it?.content == ArtifactContent.Unsupported
                    },
                )
            assertEquals(ArtifactKind.File, docxState.item?.kind)
            assertFalse(docxState.isZip)
            assertEquals(0, excludedDownloads.get())
        }
    }

    @Test
    fun preservesArchiveDraftFilenamesAndClassifiesLocalArchivePreviews() {
        assertEquals("bundle.tgz", normalizeAttachmentFilename("bundle.tgz", "application/gzip"))
        assertEquals(
            "bundle.tar.gz",
            normalizeAttachmentFilename("bundle.tar.gz", "application/gzip"),
        )
        assertEquals(
            "bundle.tar.gz",
            normalizeAttachmentFilename("bundle.tar.gz", "application/x-compressed-tar"),
        )
        assertEquals("backup.tar", normalizeAttachmentFilename("backup.tar", "application/x-tar"))
        assertEquals("app.log.gz", normalizeAttachmentFilename("app.log.gz", "application/gzip"))
        assertEquals("lib.jar", normalizeAttachmentFilename("lib.jar", "application/zip"))
        assertEquals("pkg.whl", normalizeAttachmentFilename("pkg.whl", "application/zip"))
        assertEquals("comic.cbz", normalizeAttachmentFilename("comic.cbz", "application/zip"))

        assertTrue(isAttachmentArchive("application/gzip", "bundle.tar.gz"))
        assertTrue(isAttachmentArchive("application/gzip", "bundle.tgz"))
        assertTrue(isAttachmentArchive("application/x-tar", "backup.tar"))
        assertTrue(isAttachmentArchive("application/gzip", "app.log.gz"))
        assertTrue(isAttachmentArchive("application/java-archive", "lib.jar"))
        assertTrue(isAttachmentArchive("application/octet-stream", "pkg.whl"))
        assertFalse(isAttachmentArchive("application/zip", "app.apk"))
        assertFalse(isAttachmentArchive("application/octet-stream", "bundle.xapk"))
        assertFalse(isAttachmentArchive("application/octet-stream", "split.apks"))
        assertFalse(isAttachmentArchive("application/zip", "report.docx"))

        assertEquals(
            LocalFilePreviewKind.Zip,
            localFilePreviewKind("application/gzip", "bundle.tar.gz"),
        )
        assertEquals(
            LocalFilePreviewKind.Zip,
            localFilePreviewKind("application/gzip", "bundle.tgz"),
        )
        assertEquals(
            LocalFilePreviewKind.Zip,
            localFilePreviewKind("application/x-tar", "backup.tar"),
        )
        assertEquals(
            LocalFilePreviewKind.Zip,
            localFilePreviewKind("application/gzip", "app.log.gz"),
        )
        assertEquals(
            LocalFilePreviewKind.Zip,
            localFilePreviewKind("application/octet-stream", "lib.jar"),
        )
        assertNull(localFilePreviewKind("application/zip", "app.apk"))
        assertNull(localFilePreviewKind("application/octet-stream", "bundle.xapk"))
        assertNull(localFilePreviewKind("application/zip", "report.docx"))
        assertNull(localFilePreviewKind("application/octet-stream", ".tar.gz"))
        assertNull(localFilePreviewKind("application/octet-stream", ".gz"))
        assertNull(localFilePreviewKind("application/octet-stream", ".jar"))
        assertEquals(ArtifactKind.File, fileArtifactKind("application/octet-stream", ".tar.gz"))
        assertEquals(ArtifactKind.File, fileArtifactKind("application/octet-stream", ".gz"))
        assertEquals(ArtifactKind.File, fileArtifactKind("application/octet-stream", ".jar"))
        assertEquals(ArtifactKind.File, fileArtifactKind("application/octet-stream", ".zip"))
    }

    @Test
    fun marksDeclaredGzipBombTarArchiveAsUnsafeAndEvictsCachedFile() {
        val bombId = "20000000-1000-4000-8000-000000000004"
        // Single TAR header declaring a 200 MiB entry inside a tiny gzip stream triggers the
        // pre-skip bomb classification (>128 MiB ceiling and >100x ratio) without large test RAM.
        val header = ByteArray(512)
        "bomb.bin".toByteArray(Charsets.UTF_8).copyInto(header, 0)
        "0000644\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 100)
        "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 108)
        "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 116)
        ((200L * 1024 * 1024).toString(8).padStart(11, '0') + "\u0000")
            .toByteArray(Charsets.US_ASCII)
            .copyInto(header, 124)
        "00000000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 136)
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = '0'.code.toByte()
        "ustar\u000000".toByteArray(Charsets.US_ASCII).copyInto(header, 257)
        var sum = 0L
        for (b in header) sum += (b.toInt() and 0xFF).toLong()
        (sum.toString(8).padStart(6, '0') + "\u0000 ")
            .toByteArray(Charsets.US_ASCII)
            .copyInto(header, 148)
        val bombTarGz =
            ByteArrayOutputStream()
                .apply { GZIPOutputStream(this).use { it.write(header) } }
                .toByteArray()
        val downloads = AtomicInteger()

        withCatalog(
            routes = { path ->
                when (path) {
                    "/api/artifacts/catalog/$bombId" ->
                        jsonResponse(
                            """{"id":"$bombId","title":"bomb.tar.gz","kind":"file","createdAt":"2026-12-18T10:00:00.000Z","updatedAt":"2026-12-18T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-bomb-1","filename":"bomb.tar.gz","contentType":"application/gzip","size":${bombTarGz.size},"url":"/artifacts/bomb000001.gz","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/bomb000001.gz" ->
                        jsonResponse(
                            """{"artifactId":"$bombId","url":"${server.url("/bytes/bomb.tar.gz")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${server.url("/bytes/bomb.tar.gz")}","downloadAllowed":true,"filename":"bomb.tar.gz","contentType":"application/gzip","target":{"kind":"file","id":"file-bomb-1"}}""",
                        )
                    "/bytes/bomb.tar.gz" -> {
                        downloads.incrementAndGet()
                        MockResponse().setBody(Buffer().write(bombTarGz))
                    }
                    else -> null
                }
            },
        ) { _, model ->
            model.select(bombId, ArtifactItem(bombId, "bomb.tar.gz", ArtifactKind.File, null))
            val preview =
                model.observePreview(bombId).first { it?.content == ArtifactContent.ZipUnsafe }
            assertEquals(ArtifactKind.Zip, checkNotNull(preview).item?.kind)
            assertEquals(1, downloads.get())
        }
    }
}
