package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.LocalFilePreviewItem
import ai.okou.android.chat.LocalFilePreviewKind
import ai.okou.android.chat.LocalFileViewer
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.jsonResponse
import ai.okou.android.state.rememberArtifactPageState
import android.content.Intent
import android.os.Looper
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
class ArtifactTarPreviewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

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

    private fun gzipBytes(raw: ByteArray): ByteArray =
        ByteArrayOutputStream().apply { GZIPOutputStream(this).use { it.write(raw) } }.toByteArray()

    private fun buildTarGzBytes(entries: List<Pair<String, ByteArray>>): ByteArray =
        gzipBytes(buildTarBytes(entries))

    private fun buildDeclaredBombTarGzBytes(): ByteArray =
        gzipBytes(tarHeader("bomb.bin", 200L * 1024 * 1024))

    private fun writeFile(name: String, bytes: ByteArray): File =
        temporary.newFile(name).apply { writeBytes(bytes) }

    private fun createModel(api: ChatListApiFixture): ArtifactCatalogModel = compose.runOnUiThread {
        ViewModelProvider(
            compose.activity,
            viewModelFactory {
                initializer { ArtifactCatalogModel(api.service.artifacts, sessionFailure = {}) }
            },
        )[ArtifactCatalogModel::class.java]
    }

    private fun showLocalArchive(
        accessKey: String,
        filename: String,
        contentType: String,
        file: File,
    ) {
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    LocalFileViewer(
                        items =
                            listOf(
                                LocalFilePreviewItem(
                                    accessKey = accessKey,
                                    kind = LocalFilePreviewKind.Zip,
                                    filename = filename,
                                    contentType = contentType,
                                    size = file.length(),
                                    file = LocalFileState.Ready(file),
                                ),
                            ),
                        wide = false,
                        onBack = {},
                    )
                }
            }
        }
    }

    private fun withRemoteTarPreview(
        id: String,
        fileId: String,
        filename: String,
        refName: String,
        bytesPath: String,
        bytes: ByteArray,
        beforeBytes: () -> Unit = {},
        downloadBytes: () -> ByteArray = { bytes },
        block: (ArtifactCatalogModel) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            ArtifactApiFixture(api).apply { install() }
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifacts/catalog/$id" ->
                        jsonResponse(
                            """{"id":"$id","title":"$filename","kind":"file","createdAt":"2026-12-18T10:00:00.000Z","updatedAt":"2026-12-18T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"$fileId","filename":"$filename","contentType":"application/gzip","size":${bytes.size},"url":"/artifacts/$refName","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/$refName" ->
                        jsonResponse(
                            """{"artifactId":"$id","url":"${api.server.url(bytesPath)}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url(bytesPath)}","downloadAllowed":true,"filename":"$filename","contentType":"application/gzip","target":{"kind":"file","id":"$fileId"}}""",
                        )
                    "/api/artifact-references/$refName/download" ->
                        jsonResponse(
                            """{"kind":"file","filename":"$filename","contentType":"application/gzip","url":"${api.server.url("/download/$refName")}"}""",
                        )
                    "/download/$refName" -> MockResponse().setBody(Buffer().write(downloadBytes()))
                    bytesPath -> {
                        beforeBytes()
                        MockResponse().setBody(Buffer().write(bytes))
                    }
                    else -> previous(request)
                }
            }
            val model = createModel(api)
            val item = ArtifactItem(id, filename, ArtifactKind.File, null)
            val visit =
                ArtifactPreviewVisit(
                    CHAT_PERSONAL,
                    listOf(ArtifactPreviewEntry(id, filename, item = item)),
                    start = 0,
                )
            compose.runOnUiThread {
                model.setActive(true, showCatalog = false)
                model.showArtifactVisit(visit)
            }
            compose.setContent {
                OkouTheme {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        val page = rememberArtifactPageState()
                        val saveLauncher = rememberArtifactSaveLauncher(model, page)
                        ArtifactPreviewSequence(
                            model = model,
                            visit = visit,
                            wide = false,
                            onBack = {},
                            backLabel = UiR.string.okou_back,
                            page = page,
                            saveLauncher = saveLauncher,
                        )
                    }
                }
            }
            block(model)
        }
    }

    private fun assertUnsafeArchiveChrome() {
        val invalidText = compose.activity.getString(ArtifactsR.string.artifact_zip_invalid)
        compose.waitUntilExactlyOneExists(hasText(invalidText), 5_000)
        assertArchiveExportWithoutOpen()
    }

    private fun openArchiveMenu() {
        val moreDesc = compose.activity.getString(UiR.string.chat_more_actions)
        val saveLabel = compose.activity.getString(MediaR.string.artifact_save)
        val shareLabel = compose.activity.getString(MediaR.string.artifact_share_file)

        compose
            .onNode(
                hasContentDescription(moreDesc) and
                    hasAnyAncestor(hasTestTag("artifact_image_toolbar")),
            )
            .performClick()
        compose.waitUntilExactlyOneExists(hasText(saveLabel), 5_000)
        compose.onNodeWithText(shareLabel).assertIsDisplayed()
    }

    private fun assertArchiveExportWithoutOpen() {
        val openWithLabel = compose.activity.getString(MediaR.string.artifact_open_with)
        compose.onNodeWithTag("artifact_open_with_button").assertDoesNotExist()
        openArchiveMenu()
        compose.onNodeWithText(openWithLabel).assertDoesNotExist()
    }

    @Test
    fun rendersTarGzDirectoryListAndNestedCrossFormatZipInsideTarGz() {
        val innerZip = buildZipBytes(listOf("hello.txt" to "Inside ZIP inside TarGz".toByteArray()))
        val outerTarGz =
            buildTarGzBytes(
                listOf(
                    "./README.md" to "# Outer".toByteArray(),
                    "./nested/inner.zip" to innerZip,
                ),
            )
        val tarGzId = "20000000-2000-4000-8000-000000000001"

        withRemoteTarPreview(
            id = tarGzId,
            fileId = "file-tgz-ui",
            filename = "release.tar.gz",
            refName = "tgzui00001.gz",
            bytesPath = "/bytes/ui.tar.gz",
            bytes = outerTarGz,
        ) { model ->
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(tarGzId).value?.content is ArtifactContent.Zip
            }

            compose.waitUntilExactlyOneExists(hasTestTag("artifact_zip_summary"), 5_000)
            compose
                .onAllNodesWithText(
                    compose.activity.getString(ArtifactsR.string.artifact_zip),
                    substring = true,
                )
                .onFirst()
                .assertIsDisplayed()
            compose.onNodeWithTag("artifact_zip_dir_nested").assertIsDisplayed()
            compose.onNodeWithText("inner.zip").performClick()

            compose.waitUntilExactlyOneExists(hasText("hello.txt"), 5_000)
            compose.onNodeWithText("hello.txt").performClick()
            compose.waitUntilExactlyOneExists(hasText("Inside ZIP inside TarGz"), 5_000)

            val backToArchive = compose.activity.getString(R.string.artifact_zip_back)
            compose.onNodeWithContentDescription(backToArchive).performClick()
            compose.waitUntilExactlyOneExists(hasText("hello.txt"), 5_000)
            compose.onNodeWithContentDescription(backToArchive).performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_zip_dir_nested"), 5_000)
        }
    }

    @Test
    fun rendersLocalZipContainingNestedTarGzAndOpensLeafEntry() {
        val innerTarGz =
            buildTarGzBytes(listOf("./src/leaf.txt" to "Inside TarGz inside ZIP".toByteArray()))
        val outerZipFile =
            writeFile("outer.zip", buildZipBytes(listOf("bundles/nested.tar.gz" to innerTarGz)))

        showLocalArchive("local-outer-zip", "outer.zip", "application/zip", outerZipFile)

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_zip_dir_bundles"), 5_000)
        compose.onNodeWithText("nested.tar.gz").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_zip_dir_src"), 5_000)
        compose.onNodeWithText("leaf.txt").performClick()
        compose.waitUntilExactlyOneExists(hasText("Inside TarGz inside ZIP"), 5_000)
    }

    @Test
    fun archiveAllowsSaveAndShareButNotOpenWhileWaitingForBytes() {
        val id = "20000000-2000-4000-8000-000000000003"
        val release = CountDownLatch(1)
        withRemoteTarPreview(
            id = id,
            fileId = "file-pending-ui",
            filename = "pending.tar.gz",
            refName = "pending001.gz",
            bytesPath = "/bytes/pending-ui.tar.gz",
            bytes = buildDeclaredBombTarGzBytes(),
            beforeBytes = { check(release.await(10, TimeUnit.SECONDS)) },
        ) { model ->
            try {
                val preview = model.observePreview(id)
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    preview.value?.access?.save != null && preview.value?.content == null
                }
                assertArchiveExportWithoutOpen()
            } finally {
                release.countDown()
            }
            val invalidText = compose.activity.getString(ArtifactsR.string.artifact_zip_invalid)
            compose.waitUntilExactlyOneExists(hasText(invalidText), 5_000)
        }
    }

    @Test
    fun openWithChecksTheDownloadedArchiveWhenALiveReferenceChangesAfterPreview() {
        val safe = buildTarGzBytes(listOf("readme.txt" to "ok".toByteArray()))
        val download = AtomicReference(buildDeclaredBombTarGzBytes())
        withRemoteTarPreview(
            id = "20000000-2000-4000-8000-000000000004",
            fileId = "file-live-ui",
            filename = "live.tar.gz",
            refName = "livetar001.gz",
            bytesPath = "/bytes/live-ui.tar.gz",
            bytes = safe,
            downloadBytes = download::get,
        ) {
            compose.waitUntilExactlyOneExists(hasText("readme.txt"), 5_000)
            val openWith = compose.activity.getString(MediaR.string.artifact_open_with)
            openArchiveMenu()
            compose.onNodeWithText(openWith).performClick()
            val denied = compose.activity.getString(MediaR.string.artifact_open_denied)
            compose.waitUntilExactlyOneExists(hasText(denied), 5_000)
            assertNull(shadowOf(compose.activity).nextStartedActivity)

            download.set(safe)
            openArchiveMenu()
            compose.onNodeWithText(openWith).performClick()
            var launched: Intent? = null
            compose.waitUntil(5_000) {
                launched = shadowOf(compose.activity).nextStartedActivity
                launched != null
            }
            assertEquals(Intent.ACTION_VIEW, launched?.action)
        }
    }

    @Test
    fun omitsOpenWithInToolbarAndStatusForRemoteUnsafeTarGz() =
        withRemoteTarPreview(
            id = "20000000-2000-4000-8000-000000000002",
            fileId = "file-bomb-ui",
            filename = "bomb.tar.gz",
            refName = "bombui0001.gz",
            bytesPath = "/bytes/bomb-ui.tar.gz",
            bytes = buildDeclaredBombTarGzBytes(),
        ) {
            assertUnsafeArchiveChrome()
        }

    @Test
    fun omitsOpenWithInToolbarAndStatusForLocalUnsafeTarGz() {
        val bombFile = writeFile("bomb-local.tar.gz", buildDeclaredBombTarGzBytes())
        showLocalArchive("local-bomb-targz", "bomb-local.tar.gz", "application/gzip", bombFile)
        assertUnsafeArchiveChrome()
    }

    @Test
    fun oversizedTarGzTextEntryShowsTruncatedPreviewWithExportNotice() {
        val header = "targz-log-header-line\n"
        val oversizedPayload =
            (header + "t".repeat(MAX_ZIP_TEXT_BYTES.toInt() + 20_000)).encodeToByteArray()
        val tarGzFile =
            writeFile(
                "oversized-log.tar.gz",
                buildTarGzBytes(listOf("./logs/app.log" to oversizedPayload)),
            )
        val previewLabel = Formatter.formatShortFileSize(compose.activity, MAX_ZIP_TEXT_BYTES)
        val totalLabel =
            Formatter.formatShortFileSize(compose.activity, oversizedPayload.size.toLong())

        showLocalArchive(
            "local-oversized-targz",
            "oversized-log.tar.gz",
            "application/gzip",
            tarGzFile,
        )

        compose.waitUntilExactlyOneExists(hasText("app.log"), 5_000)
        compose.onNodeWithText("app.log").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_text_truncation_notice"), 5_000)
        compose
            .onNodeWithText(
                compose.activity.getString(
                    ArtifactsR.string.artifact_text_truncated_of_total_exportable,
                    previewLabel,
                    totalLabel,
                ),
            )
            .assertIsDisplayed()
        compose.onNodeWithText("targz-log-header-line", substring = true).assertIsDisplayed()
    }

    @Test
    fun rendersStandaloneGzipAsOneEntryListWithTruncatedTextPreview() {
        val header = "standalone-gzip-header\n"
        val oversizedPayload =
            (header + "g".repeat(MAX_ZIP_TEXT_BYTES.toInt() + 12_000)).encodeToByteArray()
        val standaloneFile = writeFile("opaque-mail-temp.tmp", gzipBytes(oversizedPayload))

        showLocalArchive("local-standalone-gz", "server.log.gz", "application/gzip", standaloneFile)

        compose.waitUntilExactlyOneExists(hasText("server.log"), 5_000)
        compose.onNodeWithText("server.log").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_text_truncation_notice"), 5_000)
        compose.onNodeWithText("standalone-gzip-header", substring = true).assertIsDisplayed()
    }

    @Test
    fun rendersNestedGzAndJarEntriesInsideLocalZip() {
        val innerGzBytes = gzipBytes("Inside GZ inside ZIP".toByteArray())
        val innerJarBytes =
            buildZipBytes(listOf("README.txt" to "Inside JAR package".toByteArray()))
        val outerZipFile =
            writeFile(
                "packages-nested.zip",
                buildZipBytes(
                    listOf(
                        "logs/service.log.gz" to innerGzBytes,
                        "libs/demo.jar" to innerJarBytes,
                    ),
                ),
            )
        val backToArchive = compose.activity.getString(R.string.artifact_zip_back)

        showLocalArchive(
            "local-outer-zip-nested",
            "packages-nested.zip",
            "application/zip",
            outerZipFile,
        )

        compose.waitUntilExactlyOneExists(hasText("service.log.gz"), 5_000)
        compose.onNodeWithText("service.log.gz").performClick()
        compose.waitUntilExactlyOneExists(hasText("service.log"), 5_000)
        compose.onNodeWithText("service.log").performClick()
        compose.waitUntilExactlyOneExists(hasText("Inside GZ inside ZIP"), 5_000)

        compose.onNodeWithContentDescription(backToArchive).performClick()
        compose.waitUntilExactlyOneExists(hasText("service.log"), 5_000)
        compose.onNodeWithContentDescription(backToArchive).performClick()
        compose.waitUntilExactlyOneExists(hasText("demo.jar"), 5_000)

        compose.onNodeWithText("demo.jar").performClick()
        compose.waitUntilExactlyOneExists(hasText("README.txt"), 5_000)
        compose.onNodeWithText("README.txt").performClick()
        compose.waitUntilExactlyOneExists(hasText("Inside JAR package"), 5_000)
    }
}
