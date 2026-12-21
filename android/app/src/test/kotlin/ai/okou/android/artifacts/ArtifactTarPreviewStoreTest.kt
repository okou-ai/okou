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
    private fun tarHeader(name: String, size: Long): ByteArray {
        val header = ByteArray(512)
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        nameBytes.copyInto(header, 0, 0, minOf(nameBytes.size, 100))
        "0000644\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 100)
        "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 108)
        "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 116)
        (size.toString(8).padStart(11, '0') + "\u0000")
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
        return header
    }

    private fun buildTarBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((name, payload) in entries) {
            out.write(tarHeader(name, payload.size.toLong()))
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

    private fun ByteArray.gzip(): ByteArray =
        ByteArrayOutputStream()
            .also { GZIPOutputStream(it).use { gz -> gz.write(this) } }
            .toByteArray()

    private class ArchiveRoutes {
        private val handlers = LinkedHashMap<String, ChatListApiFixture.() -> MockResponse>()

        fun file(
            id: String,
            fileId: String,
            filename: String,
            contentType: String,
            ref: String,
            bytes: ByteArray,
            downloads: AtomicInteger? = null,
        ) {
            handlers["/api/artifacts/catalog/$id"] = {
                jsonResponse(
                    """{"id":"$id","title":"$filename","kind":"file","createdAt":"2026-12-18T10:00:00.000Z","updatedAt":"2026-12-18T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"$fileId","filename":"$filename","contentType":"$contentType","size":${bytes.size},"url":"/artifacts/$ref","previewImageUrl":null}}""",
                )
            }
            handlers["/api/artifact-references/$ref"] = {
                val url = server.url("/bytes/$filename")
                jsonResponse(
                    """{"artifactId":"$id","url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","downloadAllowed":true,"filename":"$filename","contentType":"$contentType","target":{"kind":"file","id":"$fileId"}}""",
                )
            }
            handlers["/bytes/$filename"] = {
                downloads?.incrementAndGet()
                MockResponse().setBody(Buffer().write(bytes))
            }
        }

        fun respond(api: ChatListApiFixture, path: String?): MockResponse? =
            handlers[path]?.invoke(api)
    }

    private fun withCatalog(
        routes: ArchiveRoutes.() -> Unit,
        block: suspend TestScope.(ArtifactCatalogModel) -> Unit,
    ) = runTest {
        val archiveRoutes = ArchiveRoutes().apply(routes)
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                ArtifactApiFixture(api).apply { install() }
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    archiveRoutes.respond(api, request.requestUrl?.encodedPath) ?: previous(request)
                }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)
                block(model)
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    private suspend fun ArtifactCatalogModel.awaitArchive(
        id: String,
        title: String,
        expectedFormat: ArchiveFormat,
        expectedPaths: List<String>,
    ) {
        select(id, ArtifactItem(id, title, ArtifactKind.File, null))
        val state = checkNotNull(observePreview(id).first { it?.content is ArtifactContent.Zip })
        val index = (state.content as ArtifactContent.Zip).index
        assertEquals(expectedFormat, index.format)
        assertEquals(expectedPaths, index.entries.map { it.normalizedPath })
    }

    private suspend fun ArtifactCatalogModel.awaitUnsupported(id: String, title: String) {
        select(id, ArtifactItem(id, title, ArtifactKind.File, null))
        val state =
            checkNotNull(observePreview(id).first { it?.content == ArtifactContent.Unsupported })
        assertEquals(ArtifactKind.File, state.item?.kind)
        assertFalse(state.isZip)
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
        val tarGzBytes = buildTarBytes(listOf("./README.md" to "Hello TarGz".toByteArray())).gzip()
        val tarBytes = buildTarBytes(listOf("docs/info.txt" to "Hello Tar".toByteArray()))
        val plainGzBytes = "plain log\n".toByteArray().gzip()
        val jarBytes =
            buildZipBytes(listOf("META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n".toByteArray()))

        withCatalog(
            routes = {
                file(
                    tarGzId,
                    "file-tgz-1",
                    "release.tar.gz",
                    "application/gzip",
                    "tgz0000001.gz",
                    tarGzBytes,
                )
                file(
                    tarId,
                    "file-tar-1",
                    "bundle.tar",
                    "application/x-tar",
                    "tar0000001.tar",
                    tarBytes,
                )
                file(
                    plainGzId,
                    "file-gz-1",
                    "server.log.gz",
                    "application/gzip",
                    "loggz00001.gz",
                    plainGzBytes,
                )
                file(
                    jarId,
                    "file-jar-1",
                    "lib.jar",
                    "application/java-archive",
                    "lib0000001.jar",
                    jarBytes,
                )
                file(
                    apkId,
                    "file-apk-1",
                    "app-release.apk",
                    "application/zip",
                    "apk0000001.apk",
                    jarBytes,
                    excludedDownloads,
                )
                file(
                    docxId,
                    "file-docx-1",
                    "report.docx",
                    "application/zip",
                    "docx000001.docx",
                    jarBytes,
                    excludedDownloads,
                )
            },
        ) { model ->
            model.awaitArchive(tarGzId, "release.tar.gz", ArchiveFormat.TarGz, listOf("README.md"))
            model.awaitArchive(tarId, "bundle.tar", ArchiveFormat.Tar, listOf("docs/info.txt"))
            model.awaitArchive(plainGzId, "server.log.gz", ArchiveFormat.Gzip, listOf("server.log"))
            model.awaitArchive(jarId, "lib.jar", ArchiveFormat.Zip, listOf("META-INF/MANIFEST.MF"))
            model.awaitUnsupported(apkId, "app-release.apk")
            model.awaitUnsupported(docxId, "report.docx")
            assertEquals(0, excludedDownloads.get())
        }
    }

    @Test
    fun preservesArchiveDraftFilenamesAndClassifiesLocalArchivePreviews() {
        listOf(
                "bundle.tgz" to "application/gzip",
                "bundle.tar.gz" to "application/gzip",
                "bundle.tar.gz" to "application/x-compressed-tar",
                "backup.tar" to "application/x-tar",
                "app.log.gz" to "application/gzip",
                "lib.jar" to "application/zip",
                "pkg.whl" to "application/zip",
                "comic.cbz" to "application/zip",
            )
            .forEach { (name, mime) -> assertEquals(name, normalizeAttachmentFilename(name, mime)) }

        assertTrue(isAttachmentArchive("application/gzip", "bundle.tar.gz"))
        assertFalse(isAttachmentArchive("application/zip", "app.apk"))
        assertEquals(
            LocalFilePreviewKind.Zip,
            localFilePreviewKind("application/gzip", "bundle.tar.gz"),
        )
        assertNull(localFilePreviewKind("application/octet-stream", ".tar.gz"))
        assertEquals(ArtifactKind.Zip, fileArtifactKind("application/gzip", "bundle.tar.gz"))
        assertEquals(ArtifactKind.File, fileArtifactKind("application/octet-stream", ".tar.gz"))
    }

    @Test
    fun marksDeclaredGzipBombTarArchiveAsUnsafeAndEvictsCachedFile() {
        val bombId = "20000000-1000-4000-8000-000000000004"
        // Single TAR header declaring a 200 MiB entry inside a tiny gzip stream triggers the
        // pre-skip bomb classification (>128 MiB ceiling and >100x ratio) without large test RAM.
        val bombTarGz = tarHeader("bomb.bin", 200L * 1024 * 1024).gzip()
        val downloads = AtomicInteger()

        withCatalog(
            routes = {
                file(
                    bombId,
                    "file-bomb-1",
                    "bomb.tar.gz",
                    "application/gzip",
                    "bomb000001.gz",
                    bombTarGz,
                    downloads,
                )
            },
        ) { model ->
            model.select(bombId, ArtifactItem(bombId, "bomb.tar.gz", ArtifactKind.File, null))
            val preview =
                model.observePreview(bombId).first { it?.content == ArtifactContent.ZipUnsafe }
            assertEquals(ArtifactKind.Zip, checkNotNull(preview).item?.kind)
            assertEquals(1, downloads.get())
        }
    }
}
