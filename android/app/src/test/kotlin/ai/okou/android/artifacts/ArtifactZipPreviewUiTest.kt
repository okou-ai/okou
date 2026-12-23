package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.LocalFileViewer
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.runWithManualClock
import ai.okou.android.state.rememberArtifactPageState
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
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
import org.junit.Assert.assertArrayEquals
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

    private fun buildEncryptedZipBytes(
        entries: List<Triple<String, ByteArray, Boolean>>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val cd = ByteArrayOutputStream()
        fun writeLe(target: ByteArrayOutputStream, size: Int, fill: ByteBuffer.() -> Unit) {
            target.write(
                ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array(),
            )
        }
        for ((name, payload, encrypted) in entries) {
            val localOffset = out.size()
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val gpbf = (0x0800 or if (encrypted) 0x0001 else 0).toShort()
            val crc = CRC32().apply { update(payload) }.value.toInt()
            writeLe(out, 30) {
                val _ =
                    putInt(0x04034B50)
                        .putShort(20)
                        .putShort(gpbf)
                        .putShort(ZipEntry.STORED.toShort())
                        .putInt(0)
                        .putInt(crc)
                        .putInt(payload.size)
                        .putInt(payload.size)
                        .putShort(nameBytes.size.toShort())
                        .putShort(0)
            }
            out.write(nameBytes)
            out.write(payload)
            writeLe(cd, 46) {
                val _ =
                    putInt(0x02014B50)
                        .putShort(20)
                        .putShort(20)
                        .putShort(gpbf)
                        .putShort(ZipEntry.STORED.toShort())
                        .putInt(0)
                        .putInt(crc)
                        .putInt(payload.size)
                        .putInt(payload.size)
                        .putShort(nameBytes.size.toShort())
                        .putLong(0L)
                        .putInt(0)
                        .putInt(localOffset)
            }
            cd.write(nameBytes)
        }
        val cdOffset = out.size()
        val cdBytes = cd.toByteArray()
        out.write(cdBytes)
        writeLe(out, 22) {
            val _ =
                putInt(0x06054B50)
                    .putInt(0)
                    .putShort(entries.size.toShort())
                    .putShort(entries.size.toShort())
                    .putInt(cdBytes.size)
                    .putInt(cdOffset)
                    .putShort(0)
        }
        return out.toByteArray()
    }

    private fun openAndLockedZip(): ByteArray =
        buildEncryptedZipBytes(
            listOf(
                Triple("open.txt", "Readable".toByteArray(Charsets.UTF_8), false),
                Triple("locked.txt", byteArrayOf(1, 2, 3), true),
            ),
        )

    private fun str(id: Int, vararg args: Any): String = compose.activity.getString(id, *args)

    private fun waitText(text: String) = compose.waitUntilExactlyOneExists(hasText(text), 5_000)

    private fun waitTag(tag: String) = compose.waitUntilExactlyOneExists(hasTestTag(tag), 5_000)

    private fun openEntry(name: String) {
        waitText(name)
        compose.onNodeWithText(name).performClick()
    }

    private fun toolbarMore() =
        compose.onNode(
            hasContentDescription(str(UiR.string.chat_more_actions)) and
                hasAnyAncestor(hasTestTag("artifact_image_toolbar")),
        )

    private fun awaitViewIntent(
        expectedType: String,
        expectedLabel: String? = null,
        verify: (Intent) -> Unit = {},
    ) {
        var launched: Intent? = null
        compose.waitUntil(5_000) {
            launched = shadowOf(compose.activity).nextStartedActivity
            launched != null
        }
        val view = checkNotNull(launched)
        assertEquals(Intent.ACTION_VIEW, view.action)
        assertEquals(expectedType, view.type)
        if (expectedLabel != null) assertEquals(expectedLabel, view.clipData?.description?.label)
        verify(view)
    }

    private fun localItem(
        accessKey: String,
        kind: LocalFilePreviewKind,
        file: File,
        contentType: String,
    ) =
        LocalFilePreviewItem(
            accessKey = accessKey,
            kind = kind,
            filename = file.name,
            contentType = contentType,
            size = file.length(),
            file = LocalFileState.Ready(file),
        )

    private fun mountLocalViewer(items: List<LocalFilePreviewItem>, interactive: Boolean = true) {
        compose.setContent {
            OkouTheme {
                if (interactive) {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        LocalFileViewer(items = items, wide = false, onBack = {})
                    }
                } else {
                    LocalFileViewer(items = items, wide = false, onBack = {})
                }
            }
        }
    }

    private fun mountLocalViewer(item: LocalFilePreviewItem) = mountLocalViewer(listOf(item))

    private fun backToDirectory(backDescription: String, filename: String, rowTag: String) {
        compose.runWithManualClock {
            compose.onNodeWithContentDescription(backDescription).performClick()
            val title = hasTestTag("artifact_preview_title") and hasText(filename)
            compose.mainClock.advanceTimeUntil(1_000) {
                compose.onAllNodes(title).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag(rowTag).assertExists()
        }
    }

    private fun verifyOversizedZipTextNotice(
        title: String,
        downloadAllowed: Boolean,
        noticeRes: Int,
        verifyBody: Boolean = false,
    ) {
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

        mountZipArtifact(zipBytes, title = title, downloadAllowed = downloadAllowed) { _, _ ->
            openEntry("server.log")
            waitTag("artifact_text_truncation_notice")
            compose.onNodeWithText(str(noticeRes, previewLabel, totalLabel)).assertIsDisplayed()
            if (verifyBody) {
                compose.onNodeWithText("zip-log-header-line", substring = true).assertIsDisplayed()
            }
        }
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
            ArtifactFileRoutes(api)
                .apply {
                    file(
                        id = zipId,
                        filename = title,
                        bytes = zipBytes,
                        ref = "zipui00001.zip",
                        fileId = "file-zip-ui",
                        path = "/artifact-bytes/ui.zip",
                        downloadAllowed = downloadAllowed,
                    )
                }
                .installOn(api)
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
                        ArtifactDocumentHost(
                            model = model,
                            visit = visit,
                            wide = false,
                            onBack = {},
                            backLabel = UiR.string.okou_back,
                            page = page,
                            saveLauncher = saveLauncher,
                            actions = rememberArtifactPreviewActions(),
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
            waitTag("artifact_zip_summary")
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
            waitTag("artifact_zip_all_encrypted_notice")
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
            openEntry("a-note.txt")

            waitText("First note body")
            compose.onNodeWithTag("artifact_preview_title").assertTextEquals("a-note.txt")

            // Swipe left to encrypted entry.
            compose.onNodeWithTag("artifact_preview").performTouchInput { swipeLeft() }
            waitText(str(ArtifactsR.string.artifact_zip_entry_encrypted))

            // Swipe left to unsupported binary entry.
            compose.onNodeWithTag("artifact_preview").performTouchInput { swipeLeft() }
            waitText(str(MediaR.string.artifact_preview_unsupported))
        }
    }

    @Test
    fun movingPagerIgnoresAnActivationOfThePreviousDirectoryRow() {
        val inner = buildZipBytes(listOf("leaf.txt" to "Leaf".encodeToByteArray()))
        val outer =
            buildZipBytes(listOf("a.zip" to inner, "b.txt" to "Second entry".encodeToByteArray()))
        mountZipArtifact(outer) { model, _ ->
            openEntry("a.zip")
            waitText("leaf.txt")
            compose.waitForIdle()
            compose.runWithManualClock {
                val pager = compose.onNodeWithTag("image_viewer_pager")
                pager.performTouchInput {
                    down(center)
                    moveBy(Offset(-width * 0.35f, 0f))
                }
                compose.mainClock.advanceTimeByFrame()
                compose.onNodeWithText("leaf.txt").performSemanticsAction(SemanticsActions.OnClick)
                pager.performTouchInput {
                    moveBy(Offset(-width * 0.3f, 0f))
                    up()
                }
            }
            waitText("Second entry")
            assertEquals(1, model.previewStore.overlays.zipEntryStack.size)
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
            openEntry("inner1.zip")
            // Depth 0 settled on inner1.zip -> shows nested listing with inner2.zip.
            openEntry("inner2.zip")
            // Depth 1 settled on inner2.zip -> shows nested listing with deep.txt.
            openEntry("deep.txt")

            // Depth 2 settled on deep.txt -> shows deepest text body.
            waitText("Deepest content!")
            assertEquals(3, model.previewStore.overlays.zipEntryStack.size)

            val backToArchive = str(ArtifactsR.string.artifact_zip_back)
            compose.onNodeWithContentDescription(backToArchive).performClick()
            compose.waitUntil(5_000) { model.previewStore.overlays.zipEntryStack.size == 2 }
            waitText("deep.txt")

            compose.onNodeWithContentDescription(backToArchive).performClick()
            compose.waitUntil(5_000) { model.previewStore.overlays.zipEntryStack.size == 1 }
            waitText("inner2.zip")

            compose.onNodeWithContentDescription(backToArchive).performClick()
            compose.waitUntil(5_000) { model.previewStore.overlays.zipEntryStack.isEmpty() }
            waitText("top.txt")
            assertTrue(model.observePreview(zipId).value?.content is ArtifactContent.Zip)
        }
    }

    @Test
    fun hidesExportWhenPreviewOnlyOrEncryptedAndNeverExposesParentLinks() {
        // previewOnly archive: open entry still exposes Find while hiding Save/Share/Open/Link;
        // an encrypted entry has no menu at all.
        mountZipArtifact(openAndLockedZip(), title = "restricted.zip", downloadAllowed = false) {
            _,
            _ ->
            openEntry("open.txt")
            waitText("Readable")
            toolbarMore().assertIsDisplayed().performClick()
            waitText(str(MediaR.string.artifact_find))
            compose.onNodeWithText(str(MediaR.string.artifact_open_with)).assertDoesNotExist()
            compose
                .onNodeWithContentDescription(str(MediaR.string.artifact_share_file))
                .assertDoesNotExist()
            compose.onNodeWithText(str(MediaR.string.artifact_save)).assertDoesNotExist()
            compose.onNodeWithText(str(UiR.string.okou_copy_link)).assertDoesNotExist()
        }
    }

    @Test
    fun downloadableArchiveAllowsEntryExportForPlainEntryAndHidesForEncryptedEntry() {
        mountZipArtifact(openAndLockedZip(), title = "exportable.zip", downloadAllowed = true) {
            _,
            _ ->
            // Start on encrypted entry ("locked.txt" sorts before "open.txt") -> export hidden.
            openEntry("locked.txt")
            waitText(str(ArtifactsR.string.artifact_zip_entry_encrypted))
            compose
                .onNodeWithContentDescription(str(MediaR.string.artifact_share_file))
                .assertDoesNotExist()
            toolbarMore().assertDoesNotExist()

            // Swipe left to plain entry ("open.txt") -> Share in the bar, Save in the menu, never
            // Copy link.
            compose.onNodeWithTag("artifact_preview").performTouchInput { swipeLeft() }
            waitText("Readable")
            toolbarMore().assertIsDisplayed().performClick()
            waitText(str(MediaR.string.artifact_save))
            compose
                .onNodeWithContentDescription(str(MediaR.string.artifact_share_file))
                .assertIsDisplayed()
            compose.onNodeWithText(str(UiR.string.okou_copy_link)).assertDoesNotExist()
        }
    }

    @Test
    fun hidesExportForAnExternalOnlyEntryMarkedEncryptedInTheLocalHeader() {
        val archive = buildZipBytes(listOf("locked.docx" to byteArrayOf(1)))
        archive[6] = (archive[6].toInt() or 1).toByte()
        mountZipArtifact(archive) { _, _ ->
            waitTag("artifact_zip_all_encrypted_notice")
            openEntry("locked.docx")
            waitText(str(ArtifactsR.string.artifact_zip_entry_encrypted))
            compose
                .onNodeWithContentDescription(str(MediaR.string.artifact_share_file))
                .assertDoesNotExist()
            toolbarMore().assertDoesNotExist()
            compose.onNodeWithTag("artifact_open_with_button").assertDoesNotExist()
        }
    }

    @Test
    fun hidesExportWhenReadingRevealsEncryptionAfterIndexing() {
        val archive = buildZipBytes(listOf("locked.txt" to byteArrayOf(1)))
        mountZipArtifact(archive) { model, id ->
            val indexed = model.observePreview(id).value?.content as ArtifactContent.Zip
            archive[6] = (archive[6].toInt() or 1).toByte()
            indexed.file.writeBytes(archive)
            openEntry("locked.txt")
            waitText(str(ArtifactsR.string.artifact_zip_entry_encrypted))
            compose
                .onNodeWithContentDescription(str(MediaR.string.artifact_share_file))
                .assertDoesNotExist()
            toolbarMore().assertDoesNotExist()
        }
    }

    @Test
    fun switchingEntriesWhilePickingADestinationDiscardsOnlyTheOldSave() {
        val second = "Second entry".encodeToByteArray()
        val archive =
            buildZipBytes(listOf("a.txt" to "First entry".encodeToByteArray(), "b.txt" to second))
        mountZipArtifact(archive) { _, _ ->
            openEntry("a.txt")
            waitText("First entry")
            verifySaveAfterSwitch("Second entry", second)
        }
    }

    @Test
    fun switchingLocalArchivesWhilePickingADestinationDiscardsOnlyTheOldSave() {
        fun archive(name: String): LocalFilePreviewItem {
            val file =
                temporary.newFile("$name.zip").apply { writeBytes(textZip("$name.txt" to name)) }
            return localItem(name, LocalFilePreviewKind.Zip, file, "application/zip")
        }
        mountLocalViewer(listOf(archive("first"), archive("second")), interactive = false)
        waitText("first.txt")
        verifySaveAfterSwitch("second.txt", File(temporary.root, "second.zip").readBytes())
    }

    private fun verifySaveAfterSwitch(secondPage: String, expected: ByteArray) {
        fun pick(name: String, beforeResult: () -> Unit = {}): ByteArrayOutputStream {
            toolbarMore().performClick()
            val save = str(MediaR.string.artifact_save)
            compose.waitUntilExactlyOneExists(hasText(save) and isEnabled(), 5_000)
            compose.onNodeWithText(save).performClick()
            val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
            val uri = Uri.parse("content://save-fixture/$name")
            val output = ByteArrayOutputStream()
            shadowOf(compose.activity.contentResolver).registerOutputStream(uri, output)
            beforeResult()
            compose.activityRule.scenario.onActivity {
                assertTrue(
                    it.activityResultRegistry.dispatchResult(
                        launch.requestCode,
                        Activity.RESULT_OK,
                        Intent().setData(uri),
                    ),
                )
            }
            return output
        }

        val old =
            pick("old") {
                compose.onNodeWithTag("artifact_preview").performTouchInput { swipeLeft() }
                waitText(secondPage)
            }
        val current = pick("current")
        waitText(str(MediaR.string.artifact_saved))
        assertArrayEquals(expected, current.toByteArray())
        assertEquals(0, old.size())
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

        mountLocalViewer(
            listOf(
                localItem("local-zip-1", LocalFilePreviewKind.Zip, outerZipFile, "application/zip"),
                localItem(
                    "local-zip-2",
                    LocalFilePreviewKind.Zip,
                    corruptZipFile,
                    "application/zip",
                ),
            ),
        )

        waitTag("artifact_zip_dir_sub")
        compose.onNodeWithText("inner.zip").performClick()
        openEntry("inside.txt")
        waitText("Local nested text")

        val backToArchive = str(ArtifactsR.string.artifact_zip_back)

        // Both directories must be present on the first frame with their heading.
        backToDirectory(backToArchive, "inner.zip", "artifact_zip_entry_0")
        waitText("inside.txt")
        backToDirectory(backToArchive, "draft-bundle.zip", "artifact_zip_dir_sub")
        waitTag("artifact_zip_dir_sub")

        // Swipe to the second local item (corrupt ZIP) -> shows invalid status and inline Open
        // with.
        compose.onNodeWithTag("artifact_preview").performTouchInput { swipeLeft() }
        waitText(str(ArtifactsR.string.artifact_zip_invalid))
        compose.onNodeWithTag("artifact_open_with_button").assertIsDisplayed().performClick()
        awaitViewIntent("application/zip", "broken-local.zip")
    }

    @Test
    fun rootArchiveRendersScrollableLongDirectoryList() {
        val entries =
            (1..25).map { i ->
                "dir${i % 3}/item-${"%02d".format(i)}.txt" to "Body $i".toByteArray()
            }
        val zipBytes = buildZipBytes(entries)
        mountZipArtifact(zipBytes, title = "many-dirs.zip") { _, _ ->
            waitTag("artifact_zip_summary")
            compose.onNodeWithText("item-25.txt").performScrollTo().performClick()
            waitText("Body 25")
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
            openEntry("index.html")

            waitTag("artifact_code_preview")
            compose.onNodeWithText("HTML").assertIsDisplayed()
            compose.onNodeWithText("<h1>Hello</h1>", substring = true).assertIsDisplayed()

            // Swipe left to src/Main.kt -> renders Kotlin code card.
            compose.onNodeWithTag("artifact_preview").performTouchInput { swipeLeft() }
            waitText("Kotlin")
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
        val openWithLabel = str(MediaR.string.artifact_open_with)
        val packageTitle = str(MediaR.string.artifact_open_package_title)
        val packageConfirm = str(MediaR.string.artifact_open_package_confirm)
        val cancelLabel = str(UiR.string.settings_cancel)

        mountZipArtifact(zipBytes, title = "deliverables.zip", downloadAllowed = true) { _, _ ->
            // Open report.docx -> unsupported fallback shows inline Open with and launches
            // ACTION_VIEW directly with concrete Office MIME.
            openEntry("report.docx")
            waitTag("artifact_open_with_button")
            compose.onNodeWithTag("artifact_open_with_button").performClick()

            awaitViewIntent(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "report.docx",
            ) { view ->
                assertEquals(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    view.flags and
                        (Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
                )
                val uri = checkNotNull(view.data)
                assertEquals("content", uri.scheme)
                assertEquals(
                    docxBytes.toList(),
                    compose.activity.contentResolver
                        .openInputStream(uri)
                        ?.use { it.readBytes() }
                        ?.toList(),
                )
            }

            // Swipe right to installer.apk -> Open with is shown and prompts before staging/launch.
            compose.onNodeWithTag("artifact_preview").performTouchInput { swipeRight() }
            waitText("installer.apk")
            compose.onNodeWithTag("artifact_open_with_button").assertIsDisplayed()
            toolbarMore().performClick()
            waitText(str(MediaR.string.artifact_save))
            compose
                .onNodeWithContentDescription(str(MediaR.string.artifact_share_file))
                .assertIsDisplayed()
            val overflowOpenWith =
                compose.onNode(hasText(openWithLabel) and hasAnyAncestor(isPopup()))
            overflowOpenWith.assertIsDisplayed()

            val cache = File(compose.activity.cacheDir, "artifact-shares")
            val beforeApkCopies = cache.list()?.toSet().orEmpty()
            overflowOpenWith.performClick()
            waitText(packageTitle)
            compose.onNodeWithText(cancelLabel).performClick()
            compose.waitForIdle()
            compose.onNodeWithText(packageTitle).assertDoesNotExist()
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(beforeApkCopies, cache.list()?.toSet().orEmpty())

            compose.onNodeWithTag("artifact_open_with_button").performClick()
            waitText(packageTitle)
            compose.onNodeWithText(packageConfirm).performClick()

            awaitViewIntent("application/vnd.android.package-archive", "installer.apk") { view ->
                assertEquals(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    view.flags and
                        (Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
                )
                val uri = checkNotNull(view.data)
                assertEquals(
                    apkBytes.toList(),
                    compose.activity.contentResolver
                        .openInputStream(uri)
                        ?.use { it.readBytes() }
                        ?.toList(),
                )
            }
        }
    }

    @Test
    fun zipOverlayRefusesOpenWithAfterOverlayPopBeforeRecomposition() {
        val zipBytes =
            buildZipBytes(
                listOf("report.docx" to "PK\u0003\u0004zip-docx-payload".toByteArray()),
            )
        mountZipArtifact(zipBytes, title = "deliverables.zip", downloadAllowed = true) { model, _ ->
            openEntry("report.docx")
            waitTag("artifact_open_with_button")

            // Simulate system back popping the ZIP overlay before the next recomposition frame.
            compose.runWithManualClock {
                compose.runOnUiThread {
                    val top = checkNotNull(model.previewStore.overlays.zipEntryStack.lastOrNull())
                    model.previewStore.overlays.popZipOverlay(top)
                }
                compose
                    .onNodeWithTag("artifact_open_with_button")
                    .performSemanticsAction(SemanticsActions.OnClick)
                compose.runOnUiThread { compose.mainClock.scheduler.runCurrent() }
            }
            compose.waitUntil(5_000) { model.previewStore.overlays.zipEntryStack.isEmpty() }
            compose.waitForIdle()
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            compose.onNodeWithTag("artifact_action_feedback").assertDoesNotExist()
        }
    }

    @Test
    fun oversizedZipTextEntryShowsTruncatedPreviewWithExportNotice() =
        verifyOversizedZipTextNotice(
            title = "logs.zip",
            downloadAllowed = true,
            noticeRes = ArtifactsR.string.artifact_text_truncated_of_total_exportable,
            verifyBody = true,
        )

    @Test
    fun previewOnlyOversizedZipTextEntryOmitsExportGuidance() =
        verifyOversizedZipTextNotice(
            title = "restricted.zip",
            downloadAllowed = false,
            noticeRes = ArtifactsR.string.artifact_text_truncated_of_total,
        )

    @Test
    fun localFileViewerDemotesNonSqliteDbToUnsupportedFallback() {
        val fakeDb = File(temporary.newFolder(), "legacy.db").apply { writeText("plain text file") }
        mountLocalViewer(
            localItem(
                "local-sql-2",
                LocalFilePreviewKind.Database,
                fakeDb,
                "application/octet-stream",
            ),
        )

        waitText(str(MediaR.string.artifact_preview_unsupported))
        compose.onNodeWithTag("artifact_open_with_button").assertIsDisplayed().performClick()
        awaitViewIntent("application/octet-stream")
    }

    @Test
    fun localZipViewerPreviewsSqliteEntryAndDrillsIntoTableDetail() {
        val db =
            temporary.createSqliteFile(
                "inside.sqlite",
                "CREATE TABLE notes (id INTEGER PRIMARY KEY, body TEXT)",
                "INSERT INTO notes VALUES (1, 'From archive')",
            )
        val zip =
            File(temporary.newFolder(), "bundle.zip").apply {
                writeBytes(buildZipBytes(listOf("db/inside.sqlite" to db.readBytes())))
            }
        mountLocalViewer(
            localItem("local-zip-sql-1", LocalFilePreviewKind.Zip, zip, "application/zip"),
        )

        openEntry("inside.sqlite")

        waitTag("artifact_sqlite_object_notes")
        compose.onNodeWithTag("artifact_sqlite_object_notes").performClick()

        waitTag("artifact_sqlite_table_header")
        compose.onNodeWithText("From archive").assertIsDisplayed()

        backToDirectory(
            str(ArtifactsR.string.artifact_sqlite_back),
            "inside.sqlite",
            "artifact_sqlite_object_notes",
        )
    }
}
