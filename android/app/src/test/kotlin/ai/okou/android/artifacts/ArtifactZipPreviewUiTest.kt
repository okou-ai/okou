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
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
class ArtifactZipPreviewUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private fun buildZipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun buildEncryptedZipBytes(
        entries: List<Triple<String, ByteArray, Boolean>>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val cd = ByteArrayOutputStream()

        fun ByteArrayOutputStream.u16(v: Int) {
            write(v and 0xFF)
            write((v ushr 8) and 0xFF)
        }

        fun ByteArrayOutputStream.u32(v: Int) {
            write(v and 0xFF)
            write((v ushr 8) and 0xFF)
            write((v ushr 16) and 0xFF)
            write((v ushr 24) and 0xFF)
        }

        for ((name, payload, encrypted) in entries) {
            val localOffset = out.size()
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val gpbf = 0x0800 or if (encrypted) 0x0001 else 0
            val crc = CRC32().apply { update(payload) }.value.toInt()
            out.u32(0x04034B50)
            out.u16(20)
            out.u16(gpbf)
            out.u16(ZipEntry.STORED)
            out.u16(0)
            out.u16(0)
            out.u32(crc)
            out.u32(payload.size)
            out.u32(payload.size)
            out.u16(nameBytes.size)
            out.u16(0)
            out.write(nameBytes)
            out.write(payload)

            cd.u32(0x02014B50)
            cd.u16(20)
            cd.u16(20)
            cd.u16(gpbf)
            cd.u16(ZipEntry.STORED)
            cd.u16(0)
            cd.u16(0)
            cd.u32(crc)
            cd.u32(payload.size)
            cd.u32(payload.size)
            cd.u16(nameBytes.size)
            cd.u16(0)
            cd.u16(0)
            cd.u16(0)
            cd.u16(0)
            cd.u32(0)
            cd.u32(localOffset)
            cd.write(nameBytes)
        }
        val cdOffset = out.size()
        val cdBytes = cd.toByteArray()
        out.write(cdBytes)
        val eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
        eocd.putInt(0x06054B50)
        eocd.putShort(0)
        eocd.putShort(0)
        eocd.putShort(entries.size.toShort())
        eocd.putShort(entries.size.toShort())
        eocd.putInt(cdBytes.size)
        eocd.putInt(cdOffset)
        eocd.putShort(0)
        out.write(eocd.array())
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

    private fun mountZipArtifact(
        zipBytes: ByteArray,
        title: String = "release.zip",
        downloadAllowed: Boolean = true,
        block: (ArtifactCatalogModel, String) -> Unit,
    ) {
        val zipId = "10000000-3000-4000-8000-000000000001"
        ChatListApiFixture().use { api ->
            ArtifactApiFixture(api).apply { install() }
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifacts/catalog/$zipId" ->
                        jsonResponse(
                            """{"id":"$zipId","title":"$title","kind":"file","createdAt":"2026-12-10T10:00:00.000Z","updatedAt":"2026-12-10T10:00:00.000Z","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"file-zip-ui","filename":"$title","contentType":"application/zip","size":${zipBytes.size},"url":"/artifacts/zipui00001.zip","previewImageUrl":null}}""",
                        )
                    "/api/artifact-references/zipui00001.zip" ->
                        jsonResponse(
                            """{"artifactId":"$zipId","url":"${api.server.url("/artifact-bytes/ui.zip")}","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"${api.server.url("/artifact-bytes/ui.zip")}","downloadAllowed":$downloadAllowed,"filename":"$title","contentType":"application/zip","target":{"kind":"file","id":"file-zip-ui"}}""",
                        )
                    "/artifact-bytes/ui.zip" -> MockResponse().setBody(Buffer().write(zipBytes))
                    else -> previous(request)
                }
            }
            val model = createModel(api)
            val item = ArtifactItem(zipId, title, ArtifactKind.Zip, null)
            val visit =
                ArtifactPreviewVisit(
                    CHAT_PERSONAL,
                    listOf(ArtifactPreviewEntry(zipId, title, item = item)),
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
                model.observePreview(zipId).value?.content is ArtifactContent.Zip
            }
            block(model, zipId)
        }
    }

    @Test
    fun rendersDirectoryGroupedFlatListWithRootFilesFirstAndSubdirectoryHeadings() {
        val zipBytes =
            buildZipBytes(
                listOf(
                    "docs/spec.md" to "# Spec".toByteArray(),
                    "README.md" to "# Root Readme".toByteArray(),
                    "assets/notes.txt" to "asset note".toByteArray(),
                ),
            )
        mountZipArtifact(zipBytes, title = "project.zip") { _, _ ->
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_zip_summary"), 5_000)
            compose.onNodeWithText("README.md").assertIsDisplayed()
            compose.onNodeWithTag("artifact_zip_dir_assets").assertIsDisplayed()
            compose.onNodeWithTag("artifact_zip_dir_docs").assertIsDisplayed()
            compose.onNodeWithText("notes.txt").assertIsDisplayed()
            compose.onNodeWithText("spec.md").assertIsDisplayed()
        }
    }

    @Test
    fun omitsDirectoryHeadingsForRootOnlyArchiveAndShowsAllEncryptedNotice() {
        val zipBytes =
            buildEncryptedZipBytes(
                listOf(
                    Triple("secret-a.txt", byteArrayOf(1, 2, 3), true),
                    Triple("secret-b.pdf", byteArrayOf(4, 5, 6), true),
                ),
            )
        mountZipArtifact(zipBytes, title = "locked.zip") { _, _ ->
            compose.waitUntilExactlyOneExists(
                hasTestTag("artifact_zip_all_encrypted_notice"),
                5_000,
            )
            compose.onNodeWithText("secret-a.txt").assertIsDisplayed()
            compose.onNodeWithText("secret-b.pdf").assertIsDisplayed()
            compose.onNodeWithTag("artifact_zip_dir_").assertDoesNotExist()
        }
    }

    @Test
    fun opensAnyEntryAndSwipesAcrossAllFlattenedEntriesIncludingUnsupportedAndEncrypted() {
        val zipBytes =
            buildEncryptedZipBytes(
                listOf(
                    Triple("a-note.txt", "First note body".toByteArray(Charsets.UTF_8), false),
                    Triple("b-secret.txt", byteArrayOf(1, 2, 3), true),
                    Triple("c-blob.bin", byteArrayOf(0x00, 0x01, 0x02), false),
                ),
            )
        mountZipArtifact(zipBytes, title = "mixed.zip") { _, _ ->
            compose.waitUntilExactlyOneExists(hasText("a-note.txt"), 5_000)
            compose.onNodeWithText("a-note.txt").performClick()

            // First page shows text body and scope title = archive name.
            compose.waitUntilExactlyOneExists(hasText("First note body"), 5_000)
            compose.onNodeWithText("mixed.zip").assertIsDisplayed()

            // Swipe left to encrypted entry.
            compose.onNodeWithTag("artifact_preview").performTouchInput { swipeLeft() }
            compose.waitUntilExactlyOneExists(
                hasText(compose.activity.getString(R.string.artifact_zip_entry_encrypted)),
                5_000,
            )

            // Swipe left to unsupported binary entry.
            compose.onNodeWithTag("artifact_preview").performTouchInput { swipeLeft() }
            compose.waitUntilExactlyOneExists(
                hasText(compose.activity.getString(MediaR.string.artifact_preview_unsupported)),
                5_000,
            )
        }
    }

    @Test
    fun supportsMultiLevelNestedZipRecursionAndRestoresSettledFocusOnBack() {
        val level2 = buildZipBytes(listOf("deep.txt" to "Deepest content!".toByteArray()))
        val level1 =
            buildZipBytes(listOf("inner2.zip" to level2, "mid.txt" to "Mid body".toByteArray()))
        val level0 =
            buildZipBytes(listOf("inner1.zip" to level1, "top.txt" to "Top body".toByteArray()))

        mountZipArtifact(level0, title = "outer.zip") { model, zipId ->
            compose.waitUntilExactlyOneExists(hasText("inner1.zip"), 5_000)
            compose.onNodeWithText("inner1.zip").performClick()

            // Depth 0 settled on inner1.zip -> shows nested listing with inner2.zip.
            compose.waitUntilExactlyOneExists(hasText("inner2.zip"), 5_000)
            compose.onNodeWithText("inner2.zip").performClick()

            // Depth 1 settled on inner2.zip -> shows nested listing with deep.txt.
            compose.waitUntilExactlyOneExists(hasText("deep.txt"), 5_000)
            compose.onNodeWithText("deep.txt").performClick()

            // Depth 2 settled on deep.txt -> shows deepest text body.
            compose.waitUntilExactlyOneExists(hasText("Deepest content!"), 5_000)
            assertEquals(3, model.previewStore.zipEntryStack.size)

            val backToArchive = compose.activity.getString(R.string.artifact_zip_back)
            compose.onNodeWithContentDescription(backToArchive).performClick()
            compose.waitUntil(5_000) { model.previewStore.zipEntryStack.size == 2 }
            compose.waitUntilExactlyOneExists(hasText("deep.txt"), 5_000)

            compose.onNodeWithContentDescription(backToArchive).performClick()
            compose.waitUntil(5_000) { model.previewStore.zipEntryStack.size == 1 }
            compose.waitUntilExactlyOneExists(hasText("inner2.zip"), 5_000)

            compose.onNodeWithContentDescription(backToArchive).performClick()
            compose.waitUntil(5_000) { model.previewStore.zipEntryStack.isEmpty() }
            compose.waitUntilExactlyOneExists(hasText("top.txt"), 5_000)
            assertTrue(model.observePreview(zipId).value?.content is ArtifactContent.Zip)
        }
    }

    @Test
    fun hidesExportWhenPreviewOnlyOrEncryptedAndNeverExposesParentLinks() {
        val zipBytes =
            buildEncryptedZipBytes(
                listOf(
                    Triple("open.txt", "Readable".toByteArray(Charsets.UTF_8), false),
                    Triple("locked.txt", byteArrayOf(1, 2, 3), true),
                ),
            )
        val moreDesc = compose.activity.getString(UiR.string.chat_more_actions)
        val shareLabel = compose.activity.getString(MediaR.string.artifact_share_file)
        val saveLabel = compose.activity.getString(MediaR.string.artifact_save)
        val copyLinkLabel = compose.activity.getString(ArtifactsR.string.artifact_copy_link)

        // previewOnly archive: neither open nor encrypted entry exposes Save/Share/Link.
        mountZipArtifact(zipBytes, title = "restricted.zip", downloadAllowed = false) { _, _ ->
            compose.waitUntilExactlyOneExists(hasText("open.txt"), 5_000)
            compose.onNodeWithText("open.txt").performClick()
            compose.waitUntilExactlyOneExists(hasText("Readable"), 5_000)
            compose
                .onNode(
                    hasContentDescription(moreDesc) and
                        hasAnyAncestor(hasTestTag("artifact_image_toolbar")),
                )
                .assertDoesNotExist()
            compose.onNodeWithText(shareLabel).assertDoesNotExist()
            compose.onNodeWithText(saveLabel).assertDoesNotExist()
            compose.onNodeWithText(copyLinkLabel).assertDoesNotExist()
        }
    }

    @Test
    fun downloadableArchiveAllowsEntryExportForPlainEntryAndHidesForEncryptedEntry() {
        val zipBytes =
            buildEncryptedZipBytes(
                listOf(
                    Triple("open.txt", "Readable".toByteArray(Charsets.UTF_8), false),
                    Triple("locked.txt", byteArrayOf(1, 2, 3), true),
                ),
            )
        val moreDesc = compose.activity.getString(UiR.string.chat_more_actions)
        val saveLabel = compose.activity.getString(MediaR.string.artifact_save)
        val shareLabel = compose.activity.getString(MediaR.string.artifact_share_file)
        val copyLinkLabel = compose.activity.getString(ArtifactsR.string.artifact_copy_link)

        mountZipArtifact(zipBytes, title = "exportable.zip", downloadAllowed = true) { _, _ ->
            // Start on encrypted entry ("locked.txt" sorts before "open.txt") -> More/Export
            // hidden.
            compose.waitUntilExactlyOneExists(hasText("locked.txt"), 5_000)
            compose.onNodeWithText("locked.txt").performClick()
            compose.waitUntilExactlyOneExists(
                hasText(compose.activity.getString(R.string.artifact_zip_entry_encrypted)),
                5_000,
            )
            compose
                .onNode(
                    hasContentDescription(moreDesc) and
                        hasAnyAncestor(hasTestTag("artifact_image_toolbar")),
                )
                .assertDoesNotExist()

            // Swipe left to plain entry ("open.txt") -> More menu exposes Save & Share, never Copy
            // link.
            compose.onNodeWithTag("artifact_preview").performTouchInput { swipeLeft() }
            compose.waitUntilExactlyOneExists(hasText("Readable"), 5_000)
            compose
                .onNode(
                    hasContentDescription(moreDesc) and
                        hasAnyAncestor(hasTestTag("artifact_image_toolbar")),
                )
                .assertIsDisplayed()
                .performClick()
            compose.waitUntilExactlyOneExists(hasText(saveLabel), 5_000)
            compose.onNodeWithText(shareLabel).assertIsDisplayed()
            compose.onNodeWithText(copyLinkLabel).assertDoesNotExist()
        }
    }

    @Test
    fun localFileViewerPreviewsLocalZipRecursivelyAndHandlesCorruptZip() {
        val innerZip = buildZipBytes(listOf("inside.txt" to "Local nested text".toByteArray()))
        val outerZipFile =
            temporary.newFile("draft-bundle.zip").apply {
                writeBytes(buildZipBytes(listOf("sub/inner.zip" to innerZip)))
            }
        val corruptZipFile =
            temporary.newFile("broken-local.zip").apply { writeText("corrupt bytes") }

        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    LocalFileViewer(
                        items =
                            listOf(
                                LocalFilePreviewItem(
                                    accessKey = "local-zip-1",
                                    kind = LocalFilePreviewKind.Zip,
                                    filename = "draft-bundle.zip",
                                    contentType = "application/zip",
                                    size = outerZipFile.length(),
                                    file = LocalFileState.Ready(outerZipFile),
                                ),
                                LocalFilePreviewItem(
                                    accessKey = "local-zip-2",
                                    kind = LocalFilePreviewKind.Zip,
                                    filename = "broken-local.zip",
                                    contentType = "application/zip",
                                    size = corruptZipFile.length(),
                                    file = LocalFileState.Ready(corruptZipFile),
                                ),
                            ),
                        wide = false,
                        onBack = {},
                    )
                }
            }
        }

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_zip_dir_sub"), 5_000)
        compose.onNodeWithText("inner.zip").performClick()
        compose.waitUntilExactlyOneExists(hasText("inside.txt"), 5_000)
        compose.onNodeWithText("inside.txt").performClick()
        compose.waitUntilExactlyOneExists(hasText("Local nested text"), 5_000)

        val backToArchive = compose.activity.getString(R.string.artifact_zip_back)
        compose.onNodeWithContentDescription(backToArchive).performClick()
        compose.waitUntilExactlyOneExists(hasText("inside.txt"), 5_000)
        compose.onNodeWithContentDescription(backToArchive).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_zip_dir_sub"), 5_000)

        // Swipe to the second local item (corrupt ZIP) -> shows invalid status and inline Open
        // with.
        compose.onNodeWithTag("artifact_preview").performTouchInput { swipeLeft() }
        compose.waitUntilExactlyOneExists(
            hasText(compose.activity.getString(ArtifactsR.string.artifact_zip_invalid)),
            5_000,
        )
        compose.onNodeWithTag("artifact_open_with_button").assertIsDisplayed().performClick()
        var launched: Intent? = null
        compose.waitUntil(5_000) {
            launched = shadowOf(compose.activity).nextStartedActivity
            launched != null
        }
        val view = checkNotNull(launched)
        assertEquals(Intent.ACTION_VIEW, view.action)
        assertEquals("application/zip", view.type)
        assertEquals("broken-local.zip", view.clipData?.description?.label)
    }

    @Test
    fun rootArchiveRendersScrollableLongDirectoryList() {
        val entries =
            (1..25).map { i ->
                "dir${i % 3}/item-${"%02d".format(i)}.txt" to "Body $i".toByteArray()
            }
        val zipBytes = buildZipBytes(entries)
        mountZipArtifact(zipBytes, title = "many-dirs.zip") { _, _ ->
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_zip_summary"), 5_000)
            compose.onNodeWithText("item-25.txt").performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasText("Body 25"), 5_000)
        }
    }

    @Test
    fun zipEntryCodeAndHtmlFilesRenderSyntaxHighlightedCodeCards() {
        val zipBytes =
            buildZipBytes(
                listOf(
                    "index.html" to "<h1>Hello</h1>\n".toByteArray(),
                    "src/Main.kt" to "fun main() {\n    println(\"ok\")\n}\n".toByteArray(),
                ),
            )
        mountZipArtifact(zipBytes, title = "sources.zip") { _, _ ->
            compose.waitUntilExactlyOneExists(hasText("index.html"), 5_000)
            compose.onNodeWithText("index.html").performClick()

            compose.waitUntilExactlyOneExists(hasTestTag("artifact_code_preview"), 5_000)
            compose.onNodeWithText("HTML").assertIsDisplayed()
            compose.onNodeWithText("<h1>Hello</h1>", substring = true).assertIsDisplayed()

            // Swipe left to src/Main.kt -> renders Kotlin code card.
            compose.onNodeWithTag("artifact_preview").performTouchInput { swipeLeft() }
            compose.waitUntilExactlyOneExists(hasText("Kotlin"), 5_000)
            compose.onNodeWithText("fun main()", substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun zipEntryOfficeOpensDirectlyWhileApkRequiresConfirmation() {
        val docxBytes = "PK\u0003\u0004zip-docx-payload".toByteArray()
        val apkBytes = "apk-bytes".toByteArray()
        val zipBytes =
            buildZipBytes(
                listOf(
                    "installer.apk" to apkBytes,
                    "report.docx" to docxBytes,
                ),
            )
        val moreDesc = compose.activity.getString(UiR.string.chat_more_actions)
        val openWithLabel = compose.activity.getString(MediaR.string.artifact_open_with)
        val saveLabel = compose.activity.getString(MediaR.string.artifact_save)
        val shareLabel = compose.activity.getString(MediaR.string.artifact_share_file)
        val packageTitle = compose.activity.getString(MediaR.string.artifact_open_package_title)
        val packageConfirm = compose.activity.getString(MediaR.string.artifact_open_package_confirm)
        val cancelLabel = compose.activity.getString(UiR.string.settings_cancel)

        mountZipArtifact(zipBytes, title = "deliverables.zip", downloadAllowed = true) { _, _ ->
            // Open report.docx -> unsupported fallback shows inline Open with and launches
            // ACTION_VIEW directly with concrete Office MIME.
            compose.waitUntilExactlyOneExists(hasText("report.docx"), 5_000)
            compose.onNodeWithText("report.docx").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_open_with_button"), 5_000)
            compose.onNodeWithTag("artifact_open_with_button").performClick()

            var launched: Intent? = null
            compose.waitUntil(5_000) {
                launched = shadowOf(compose.activity).nextStartedActivity
                launched != null
            }
            val view = checkNotNull(launched)
            assertEquals(Intent.ACTION_VIEW, view.action)
            assertEquals(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                view.type,
            )
            assertEquals(
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                view.flags and
                    (Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
            )
            val uri = checkNotNull(view.data)
            assertEquals("content", uri.scheme)
            assertEquals("report.docx", view.clipData?.description?.label)
            assertEquals(
                docxBytes.toList(),
                compose.activity.contentResolver
                    .openInputStream(uri)
                    ?.use { it.readBytes() }
                    ?.toList(),
            )

            // Swipe right to installer.apk -> Open with is shown and prompts before staging/launch.
            compose.onNodeWithTag("artifact_preview").performTouchInput { swipeRight() }
            compose.waitUntilExactlyOneExists(hasText("installer.apk"), 5_000)
            compose.onNodeWithTag("artifact_open_with_button").assertIsDisplayed()
            compose
                .onNode(
                    hasContentDescription(moreDesc) and
                        hasAnyAncestor(hasTestTag("artifact_image_toolbar")),
                )
                .performClick()
            compose.waitUntilExactlyOneExists(hasText(saveLabel), 5_000)
            compose.onNodeWithText(shareLabel).assertIsDisplayed()
            val overflowOpenWith =
                compose.onNode(hasText(openWithLabel) and hasAnyAncestor(isPopup()))
            overflowOpenWith.assertIsDisplayed()

            val cache = File(compose.activity.cacheDir, "artifact-shares")
            val beforeApkCopies = cache.list()?.toSet().orEmpty()
            overflowOpenWith.performClick()
            compose.waitUntilExactlyOneExists(hasText(packageTitle), 5_000)
            compose.onNodeWithText(cancelLabel).performClick()
            compose.waitForIdle()
            compose.onNodeWithText(packageTitle).assertDoesNotExist()
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(beforeApkCopies, cache.list()?.toSet().orEmpty())

            compose.onNodeWithTag("artifact_open_with_button").performClick()
            compose.waitUntilExactlyOneExists(hasText(packageTitle), 5_000)
            compose.onNodeWithText(packageConfirm).performClick()

            var apkLaunched: Intent? = null
            compose.waitUntil(5_000) {
                apkLaunched = shadowOf(compose.activity).nextStartedActivity
                apkLaunched != null
            }
            val apkView = checkNotNull(apkLaunched)
            assertEquals(Intent.ACTION_VIEW, apkView.action)
            assertEquals("application/vnd.android.package-archive", apkView.type)
            assertEquals(
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                apkView.flags and
                    (Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
            )
            val apkUri = checkNotNull(apkView.data)
            assertEquals("installer.apk", apkView.clipData?.description?.label)
            assertEquals(
                apkBytes.toList(),
                compose.activity.contentResolver
                    .openInputStream(apkUri)
                    ?.use { it.readBytes() }
                    ?.toList(),
            )
        }
    }

    @Test
    fun zipOverlayRefusesOpenWithAfterOverlayPopBeforeRecomposition() {
        val zipBytes =
            buildZipBytes(
                listOf("report.docx" to "PK\u0003\u0004zip-docx-payload".toByteArray()),
            )
        mountZipArtifact(zipBytes, title = "deliverables.zip", downloadAllowed = true) { model, _ ->
            compose.waitUntilExactlyOneExists(hasText("report.docx"), 5_000)
            compose.onNodeWithText("report.docx").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_open_with_button"), 5_000)

            // Simulate system back popping the ZIP overlay before the next recomposition frame.
            compose.mainClock.autoAdvance = false
            try {
                compose.runOnUiThread {
                    val top = checkNotNull(model.previewStore.zipEntryStack.lastOrNull())
                    model.previewStore.popZipOverlay(top)
                }
                compose
                    .onNodeWithTag("artifact_open_with_button")
                    .performSemanticsAction(SemanticsActions.OnClick)
                compose.runOnUiThread { compose.mainClock.scheduler.runCurrent() }
            } finally {
                compose.mainClock.autoAdvance = true
            }
            compose.waitUntil(5_000) { model.previewStore.zipEntryStack.isEmpty() }
            compose.waitForIdle()
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            compose.onNodeWithTag("artifact_action_feedback").assertDoesNotExist()
        }
    }

    @Test
    fun oversizedZipTextEntryShowsTruncatedPreviewWithExportNotice() {
        val header = "zip-log-header-line\n"
        val oversizedPayload =
            (header + "z".repeat(MAX_ZIP_TEXT_BYTES.toInt() + 20_000)).encodeToByteArray()
        val zipBytes = buildZipBytes(listOf("server.log" to oversizedPayload))
        val previewLabel =
            android.text.format.Formatter.formatShortFileSize(compose.activity, MAX_ZIP_TEXT_BYTES)
        val totalLabel =
            android.text.format.Formatter.formatShortFileSize(
                compose.activity,
                oversizedPayload.size.toLong(),
            )

        mountZipArtifact(zipBytes, title = "logs.zip", downloadAllowed = true) { _, _ ->
            compose.waitUntilExactlyOneExists(hasText("server.log"), 5_000)
            compose.onNodeWithText("server.log").performClick()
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
            compose.onNodeWithText("zip-log-header-line", substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun previewOnlyOversizedZipTextEntryOmitsExportGuidance() {
        val header = "zip-log-header-line\n"
        val oversizedPayload =
            (header + "z".repeat(MAX_ZIP_TEXT_BYTES.toInt() + 20_000)).encodeToByteArray()
        val zipBytes = buildZipBytes(listOf("server.log" to oversizedPayload))
        val previewLabel =
            android.text.format.Formatter.formatShortFileSize(compose.activity, MAX_ZIP_TEXT_BYTES)
        val totalLabel =
            android.text.format.Formatter.formatShortFileSize(
                compose.activity,
                oversizedPayload.size.toLong(),
            )

        mountZipArtifact(zipBytes, title = "restricted.zip", downloadAllowed = false) { _, _ ->
            compose.waitUntilExactlyOneExists(hasText("server.log"), 5_000)
            compose.onNodeWithText("server.log").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_text_truncation_notice"), 5_000)
            compose
                .onNodeWithText(
                    compose.activity.getString(
                        ArtifactsR.string.artifact_text_truncated_of_total,
                        previewLabel,
                        totalLabel,
                    ),
                )
                .assertIsDisplayed()
        }
    }
}
