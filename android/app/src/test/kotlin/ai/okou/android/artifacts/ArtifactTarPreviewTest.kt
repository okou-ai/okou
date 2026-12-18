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
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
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

    private fun buildTarGzBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(buildTarBytes(entries)) }
        return out.toByteArray()
    }

    private fun createModel(api: ChatListApiFixture): ArtifactCatalogModel = compose.runOnUiThread {
        ViewModelProvider(
            compose.activity,
            viewModelFactory {
                initializer { ArtifactCatalogModel(api.service.artifacts, sessionFailure = {}) }
            },
        )[ArtifactCatalogModel::class.java]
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

        ChatListApiFixture().use { api ->
            ArtifactApiFixture(api).apply { install() }
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifacts/catalog/$tarGzId" ->
                        jsonResponse(
                            """{"id":"$tarGzId","title":"release.tar.gz","kind":"file","createdAt":"2026-12-18T10:00:00.000Z","updatedAt":"2026-12-18T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-tgz-ui","filename":"release.tar.gz","contentType":"application/gzip","size":${outerTarGz.size},"url":"/artifacts/tgzui00001.gz","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/tgzui00001.gz" ->
                        jsonResponse(
                            """{"artifactId":"$tarGzId","url":"${api.server.url("/bytes/ui.tar.gz")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url("/bytes/ui.tar.gz")}","downloadAllowed":true,"filename":"release.tar.gz","contentType":"application/gzip","target":{"kind":"file","id":"file-tgz-ui"}}""",
                        )
                    "/bytes/ui.tar.gz" -> MockResponse().setBody(Buffer().write(outerTarGz))
                    else -> previous(request)
                }
            }
            val model = createModel(api)
            val item = ArtifactItem(tarGzId, "release.tar.gz", ArtifactKind.File, null)
            val visit =
                ArtifactPreviewVisit(
                    CHAT_PERSONAL,
                    listOf(ArtifactPreviewEntry(tarGzId, "release.tar.gz", item = item)),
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
                            backLabel = UiR.string.back,
                            page = page,
                            saveLauncher = saveLauncher,
                        )
                    }
                }
            }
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
        val outerZip = buildZipBytes(listOf("bundles/nested.tar.gz" to innerTarGz))
        val outerZipFile = temporary.newFile("outer.zip").apply { writeBytes(outerZip) }

        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    LocalFileViewer(
                        items =
                            listOf(
                                LocalFilePreviewItem(
                                    accessKey = "local-outer-zip",
                                    kind = LocalFilePreviewKind.Zip,
                                    filename = "outer.zip",
                                    contentType = "application/zip",
                                    size = outerZipFile.length(),
                                    file = LocalFileState.Ready(outerZipFile),
                                ),
                            ),
                        wide = false,
                        onBack = {},
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_zip_dir_bundles"), 5_000)
        compose.onNodeWithText("nested.tar.gz").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_zip_dir_src"), 5_000)
        compose.onNodeWithText("leaf.txt").performClick()
        compose.waitUntilExactlyOneExists(hasText("Inside TarGz inside ZIP"), 5_000)
    }

    private fun buildDeclaredBombTarGzBytes(): ByteArray {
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
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(header) }
        return out.toByteArray()
    }

    @Test
    fun omitsOpenWithInToolbarAndStatusForRemoteUnsafeTarGz() {
        val bombTarGz = buildDeclaredBombTarGzBytes()
        val bombId = "20000000-2000-4000-8000-000000000002"
        val invalidText = compose.activity.getString(ArtifactsR.string.artifact_zip_invalid)
        val moreDesc = compose.activity.getString(UiR.string.chat_more_actions)
        val openWithLabel = compose.activity.getString(MediaR.string.artifact_open_with)
        val saveLabel = compose.activity.getString(MediaR.string.artifact_save)
        val shareLabel = compose.activity.getString(MediaR.string.artifact_share_file)

        ChatListApiFixture().use { api ->
            ArtifactApiFixture(api).apply { install() }
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifacts/catalog/$bombId" ->
                        jsonResponse(
                            """{"id":"$bombId","title":"bomb.tar.gz","kind":"file","createdAt":"2026-12-18T10:00:00.000Z","updatedAt":"2026-12-18T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-bomb-ui","filename":"bomb.tar.gz","contentType":"application/gzip","size":${bombTarGz.size},"url":"/artifacts/bombui0001.gz","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/bombui0001.gz" ->
                        jsonResponse(
                            """{"artifactId":"$bombId","url":"${api.server.url("/bytes/bomb-ui.tar.gz")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url("/bytes/bomb-ui.tar.gz")}","downloadAllowed":true,"filename":"bomb.tar.gz","contentType":"application/gzip","target":{"kind":"file","id":"file-bomb-ui"}}""",
                        )
                    "/bytes/bomb-ui.tar.gz" -> MockResponse().setBody(Buffer().write(bombTarGz))
                    else -> previous(request)
                }
            }
            val model = createModel(api)
            val item = ArtifactItem(bombId, "bomb.tar.gz", ArtifactKind.File, null)
            val visit =
                ArtifactPreviewVisit(
                    CHAT_PERSONAL,
                    listOf(ArtifactPreviewEntry(bombId, "bomb.tar.gz", item = item)),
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
                            backLabel = UiR.string.back,
                            page = page,
                            saveLauncher = saveLauncher,
                        )
                    }
                }
            }
            compose.waitUntilExactlyOneExists(hasText(invalidText), 5_000)
            compose.onNodeWithTag("artifact_open_with_button").assertDoesNotExist()
            compose
                .onNode(
                    hasContentDescription(moreDesc) and
                        hasAnyAncestor(hasTestTag("artifact_image_toolbar")),
                )
                .performClick()
            compose.waitUntilExactlyOneExists(hasText(saveLabel), 5_000)
            compose.onNodeWithText(shareLabel).assertIsDisplayed()
            compose.onNodeWithText(openWithLabel).assertDoesNotExist()
        }
    }

    @Test
    fun omitsOpenWithInToolbarAndStatusForLocalUnsafeTarGz() {
        val bombBytes = buildDeclaredBombTarGzBytes()
        val bombFile = temporary.newFile("bomb-local.tar.gz").apply { writeBytes(bombBytes) }
        val invalidText = compose.activity.getString(ArtifactsR.string.artifact_zip_invalid)
        val moreDesc = compose.activity.getString(UiR.string.chat_more_actions)
        val openWithLabel = compose.activity.getString(MediaR.string.artifact_open_with)
        val saveLabel = compose.activity.getString(MediaR.string.artifact_save)
        val shareLabel = compose.activity.getString(MediaR.string.artifact_share_file)

        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    LocalFileViewer(
                        items =
                            listOf(
                                LocalFilePreviewItem(
                                    accessKey = "local-bomb-targz",
                                    kind = LocalFilePreviewKind.Zip,
                                    filename = "bomb-local.tar.gz",
                                    contentType = "application/gzip",
                                    size = bombFile.length(),
                                    file = LocalFileState.Ready(bombFile),
                                ),
                            ),
                        wide = false,
                        onBack = {},
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasText(invalidText), 5_000)
        compose.onNodeWithTag("artifact_open_with_button").assertDoesNotExist()
        compose
            .onNode(
                hasContentDescription(moreDesc) and
                    hasAnyAncestor(hasTestTag("artifact_image_toolbar")),
            )
            .performClick()
        compose.waitUntilExactlyOneExists(hasText(saveLabel), 5_000)
        compose.onNodeWithText(shareLabel).assertIsDisplayed()
        compose.onNodeWithText(openWithLabel).assertDoesNotExist()
    }

    @Test
    fun oversizedTarGzTextEntryShowsTruncatedPreviewWithExportNotice() {
        val header = "targz-log-header-line\n"
        val oversizedPayload =
            (header + "t".repeat(MAX_ZIP_TEXT_BYTES.toInt() + 20_000)).encodeToByteArray()
        val tarGzBytes = buildTarGzBytes(listOf("./logs/app.log" to oversizedPayload))
        val tarGzFile = temporary.newFile("oversized-log.tar.gz").apply { writeBytes(tarGzBytes) }
        val previewLabel = Formatter.formatShortFileSize(compose.activity, MAX_ZIP_TEXT_BYTES)
        val totalLabel =
            Formatter.formatShortFileSize(compose.activity, oversizedPayload.size.toLong())

        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    LocalFileViewer(
                        items =
                            listOf(
                                LocalFilePreviewItem(
                                    accessKey = "local-oversized-targz",
                                    kind = LocalFilePreviewKind.Zip,
                                    filename = "oversized-log.tar.gz",
                                    contentType = "application/gzip",
                                    size = tarGzFile.length(),
                                    file = LocalFileState.Ready(tarGzFile),
                                ),
                            ),
                        wide = false,
                        onBack = {},
                    )
                }
            }
        }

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
        val standaloneGzBytes =
            ByteArrayOutputStream()
                .apply { GZIPOutputStream(this).use { it.write(oversizedPayload) } }
                .toByteArray()
        val standaloneFile =
            temporary.newFile("opaque-mail-temp.tmp").apply { writeBytes(standaloneGzBytes) }

        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    LocalFileViewer(
                        items =
                            listOf(
                                LocalFilePreviewItem(
                                    accessKey = "local-standalone-gz",
                                    kind = LocalFilePreviewKind.Zip,
                                    filename = "server.log.gz",
                                    contentType = "application/gzip",
                                    size = standaloneFile.length(),
                                    file = LocalFileState.Ready(standaloneFile),
                                ),
                            ),
                        wide = false,
                        onBack = {},
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasText("server.log"), 5_000)
        compose.onNodeWithText("server.log").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_text_truncation_notice"), 5_000)
        compose.onNodeWithText("standalone-gzip-header", substring = true).assertIsDisplayed()
    }

    @Test
    fun rendersNestedGzAndJarEntriesInsideLocalZip() {
        val innerGzBytes =
            ByteArrayOutputStream()
                .apply {
                    GZIPOutputStream(this).use { it.write("Inside GZ inside ZIP".toByteArray()) }
                }
                .toByteArray()
        val innerJarBytes =
            buildZipBytes(listOf("README.txt" to "Inside JAR package".toByteArray()))
        val outerZipFile =
            temporary.newFile("packages-nested.zip").apply {
                writeBytes(
                    buildZipBytes(
                        listOf(
                            "logs/service.log.gz" to innerGzBytes,
                            "libs/demo.jar" to innerJarBytes,
                        ),
                    ),
                )
            }
        val backToArchive = compose.activity.getString(R.string.artifact_zip_back)

        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    LocalFileViewer(
                        items =
                            listOf(
                                LocalFilePreviewItem(
                                    accessKey = "local-outer-zip-nested",
                                    kind = LocalFilePreviewKind.Zip,
                                    filename = "packages-nested.zip",
                                    contentType = "application/zip",
                                    size = outerZipFile.length(),
                                    file = LocalFileState.Ready(outerZipFile),
                                ),
                            ),
                        wide = false,
                        onBack = {},
                    )
                }
            }
        }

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
