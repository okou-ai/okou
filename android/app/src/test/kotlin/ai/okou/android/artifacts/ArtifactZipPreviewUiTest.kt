package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.LocalFilePreviewKind as PreviewKind
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.runWithManualClock
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import java.io.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

internal class ArtifactZipPreviewUiTest : ArtifactPreviewUiFixture() {
    private fun openAndLockedZip(): ByteArray =
        buildStoredZipBytes(
            listOf(
                Triple("open.txt", "Readable".toByteArray(Charsets.UTF_8), false),
                Triple("locked.txt", byteArrayOf(1, 2, 3), true),
            ),
        )

    private fun swipePreview(right: Boolean = false) =
        tag("artifact_preview").performTouchInput { if (right) swipeRight() else swipeLeft() }

    private fun verifyOversizedZipTextNotice(
        title: String,
        downloadAllowed: Boolean,
        noticeRes: Int,
        verifyBody: Boolean = false,
    ) {
        val header = "zip-log-header-line\n"
        val oversizedPayload =
            (header + "z".repeat(MAX_ZIP_TEXT_BYTES.toInt() + 20_000)).encodeToByteArray()
        val zipBytes = buildZipBytes("server.log" to oversizedPayload)
        val previewLabel = Formatter.formatShortFileSize(compose.activity, MAX_ZIP_TEXT_BYTES)
        val totalLabel =
            Formatter.formatShortFileSize(compose.activity, oversizedPayload.size.toLong())
        mountZipArtifact(zipBytes, title = title, downloadAllowed = downloadAllowed) { _, _ ->
            openEntry("server.log")
            waitTag("artifact_text_truncation_notice", 5_000)
            text(str(noticeRes, previewLabel, totalLabel)).assertIsDisplayed()
            if (verifyBody) partialText("zip-log-header-line").assertIsDisplayed()
        }
    }

    private fun mountZipArtifact(
        zipBytes: ByteArray,
        title: String = "release.zip",
        downloadAllowed: Boolean = true,
        block: (ArtifactCatalogModel, String) -> Unit,
    ) {
        val zipId = "10000000-3000-4000-8000-000000000001"
        withRemoteArtifactPreview(
            id = zipId,
            filename = title,
            kind = ArtifactKind.Zip,
            awaitZipContent = true,
            routes = {
                file(
                    id = zipId,
                    filename = title,
                    bytes = zipBytes,
                    ref = "zipui00001.zip",
                    fileId = "file-zip-ui",
                    path = "/artifact-bytes/ui.zip",
                    downloadAllowed = downloadAllowed,
                )
            },
        ) {
            block(it, zipId)
        }
    }

    @Test
    fun rendersDirectoryGroupedFlatListWithRootFilesFirstAndSubdirectoryHeadings() {
        val zipBytes =
            textZip(
                "docs/spec.md" to "# Spec",
                "README.md" to "# Root Readme",
                "assets/notes.txt" to "asset note",
            )
        mountZipArtifact(zipBytes, title = "project.zip") { _, _ ->
            waitTag("artifact_zip_summary", 5_000)
            assertDisplayed(
                text("README.md"),
                tag("artifact_zip_dir_assets"),
                tag("artifact_zip_dir_docs"),
                text("notes.txt"),
                text("spec.md"),
            )
        }
    }

    @Test
    fun omitsDirectoryHeadingsForRootOnlyArchiveAndShowsAllEncryptedNotice() {
        val entries =
            listOf(
                Triple("secret-a.txt", byteArrayOf(1, 2, 3), true),
                Triple("secret-b.pdf", byteArrayOf(4, 5, 6), true),
            )
        val zipBytes = buildStoredZipBytes(entries)
        mountZipArtifact(zipBytes, title = "locked.zip") { _, _ ->
            waitTag("artifact_zip_all_encrypted_notice", 5_000)
            assertDisplayed("secret-a.txt", "secret-b.pdf")
            tag("artifact_zip_dir_").assertDoesNotExist()
        }
    }

    @Test
    fun opensAnyEntryAndSwipesAcrossAllFlattenedEntriesIncludingUnsupportedAndEncrypted() {
        val zipBytes =
            buildStoredZipBytes(
                listOf(
                    Triple("a-note.txt", "First note body".toByteArray(Charsets.UTF_8), false),
                    Triple("b-secret.txt", byteArrayOf(1, 2, 3), true),
                    Triple("c-blob.bin", byteArrayOf(0x00, 0x01, 0x02), false),
                ),
            )
        mountZipArtifact(zipBytes, title = "mixed.zip") { _, _ ->
            openEntry("a-note.txt")
            waitText("First note body")
            tag("artifact_preview_title").assertTextEquals("a-note.txt")
            // Swipe left to encrypted entry.
            swipePreview()
            waitText(str(ArtifactsR.string.artifact_zip_entry_encrypted))
            // Swipe left to unsupported binary entry.
            swipePreview()
            waitText(str(MediaR.string.artifact_preview_unsupported))
        }
    }

    @Test
    fun movingPagerIgnoresAnActivationOfThePreviousDirectoryRow() {
        val inner = textZip("leaf.txt" to "Leaf")
        val outer = buildZipBytes("a.zip" to inner, "b.txt" to "Second entry".encodeToByteArray())
        mountZipArtifact(outer) { model, _ ->
            openEntry("a.zip")
            waitText("leaf.txt")
            compose.waitForIdle()
            compose.runWithManualClock {
                val pager = tag("image_viewer_pager")
                pager.performTouchInput {
                    down(center)
                    moveBy(Offset(-width * 0.35f, 0f))
                }
                advanceFrame()
                text("leaf.txt").performSemanticsAction(SemanticsActions.OnClick)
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
        val level2 = textZip("deep.txt" to "Deepest content!")
        val level1 = buildZipBytes("inner2.zip" to level2, "mid.txt" to "Mid body".toByteArray())
        val level0 = buildZipBytes("inner1.zip" to level1, "top.txt" to "Top body".toByteArray())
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
            for ((depth, label) in listOf(2 to "deep.txt", 1 to "inner2.zip", 0 to "top.txt")) {
                desc(backToArchive).performClick()
                compose.waitUntil(5_000) { model.previewStore.overlays.zipEntryStack.size == depth }
                waitText(label)
            }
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
            toolbarMore().assertDisplayedAndClick()
            waitText(str(MediaR.string.artifact_find))
            assertMissing(
                str(MediaR.string.artifact_open_with),
                str(MediaR.string.artifact_share_file),
                str(MediaR.string.artifact_save),
                str(UiR.string.okou_copy_link),
            )
        }
    }

    @Test
    fun downloadableArchiveAllowsEntryExportForPlainEntryAndHidesForEncryptedEntry(): Unit =
        mountZipArtifact(openAndLockedZip(), title = "exportable.zip") { _, _ ->
            // Start on encrypted entry ("locked.txt" sorts before "open.txt") -> export hidden.
            openEntry("locked.txt")
            waitText(str(ArtifactsR.string.artifact_zip_entry_encrypted))
            desc(str(MediaR.string.artifact_share_file)).assertDoesNotExist()
            toolbarMore().assertDoesNotExist()
            // Swipe left to plain entry ("open.txt") -> Share in the bar, Save in the menu, never
            // Copy link.
            swipePreview()
            waitText("Readable")
            toolbarMore().assertDisplayedAndClick()
            waitText(str(MediaR.string.artifact_save))
            desc(str(MediaR.string.artifact_share_file)).assertIsDisplayed()
            text(str(UiR.string.okou_copy_link)).assertDoesNotExist()
        }

    @Test
    fun hidesExportForAnExternalOnlyEntryMarkedEncryptedInTheLocalHeader() {
        val archive = buildZipBytes("locked.docx" to byteArrayOf(1))
        archive[6] = (archive[6].toInt() or 1).toByte()
        mountZipArtifact(archive) { _, _ ->
            waitTag("artifact_zip_all_encrypted_notice", 5_000)
            openEntry("locked.docx")
            waitText(str(ArtifactsR.string.artifact_zip_entry_encrypted))
            desc(str(MediaR.string.artifact_share_file)).assertDoesNotExist()
            assertMissing(toolbarMore(), tag("artifact_open_with_button"))
        }
    }

    @Test
    fun hidesExportWhenReadingRevealsEncryptionAfterIndexing() {
        val archive = buildZipBytes("locked.txt" to byteArrayOf(1))
        mountZipArtifact(archive) { model, id ->
            val indexed = model.observePreview(id).value?.content as ArtifactContent.Zip
            archive[6] = (archive[6].toInt() or 1).toByte()
            indexed.file.writeBytes(archive)
            openEntry("locked.txt")
            waitText(str(ArtifactsR.string.artifact_zip_entry_encrypted))
            desc(str(MediaR.string.artifact_share_file)).assertDoesNotExist()
            toolbarMore().assertDoesNotExist()
        }
    }

    @Test
    fun switchingEntriesWhilePickingADestinationDiscardsOnlyTheOldSave() {
        val second = "Second entry".encodeToByteArray()
        mountZipArtifact(textZip("a.txt" to "First entry", "b.txt" to "Second entry")) { _, _ ->
            openEntry("a.txt")
            waitText("First entry")
            verifySaveAfterSwitch("Second entry", second)
        }
    }

    @Test
    fun switchingLocalArchivesWhilePickingADestinationDiscardsOnlyTheOldSave() {
        fun archive(name: String): LocalFilePreviewItem {
            val file = writeFile("$name.zip", textZip("$name.txt" to name))
            return localItem(name, PreviewKind.Zip, file, "application/zip")
        }
        mountLocalViewer(listOf(archive("first"), archive("second")), interactive = false)
        waitText("first.txt")
        verifySaveAfterSwitch("second.txt", File(temporary.root, "second.zip").readBytes())
    }

    private fun verifySaveAfterSwitch(secondPage: String, expected: ByteArray) {
        fun pick(name: String, beforeResult: () -> Unit = {}): ByteArrayOutputStream {
            toolbarMore().performClick()
            val save = str(MediaR.string.artifact_save)
            waitExists(hasText(save) and isEnabled(), 5_000)
            text(save).performClick()
            val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
            val uri = Uri.parse("content://save-fixture/$name")
            val output = ByteArrayOutputStream()
            shadowOf(compose.activity.contentResolver).registerOutputStream(uri, output)
            beforeResult()
            compose.activityRule.scenario.onActivity {
                val handled =
                    it.activityResultRegistry.dispatchResult(
                        launch.requestCode,
                        Activity.RESULT_OK,
                        Intent().setData(uri),
                    )
                assertTrue(handled)
            }
            return output
        }
        val old =
            pick("old") {
                swipePreview()
                waitText(secondPage)
            }
        val current = pick("current")
        waitText(str(MediaR.string.artifact_saved))
        assertArrayEquals(expected, current.toByteArray())
        assertEquals(0, old.size())
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi", fontScale = 2f)
    fun localFileViewerPreviewsLocalZipRecursivelyAndHandlesCorruptZip() {
        val files = (1..25).map { "file-$it.txt" to "Body $it".encodeToByteArray() }
        val innerZip =
            buildZipBytes(files + ("sub/inside.txt" to "Local nested text".encodeToByteArray()))
        val outerZipFile =
            writeFile("draft-bundle.zip", buildZipBytes(files + ("sub/inner.zip" to innerZip)))
        val corruptZipFile =
            temporary.newFile("broken-local.zip").apply { writeText("corrupt bytes") }
        mountLocalViewer(
            listOf(
                localItem("local-zip-1", PreviewKind.Zip, outerZipFile, "application/zip"),
                localItem("local-zip-2", PreviewKind.Zip, corruptZipFile, "application/zip"),
            ),
        )
        waitTag("artifact_zip_summary", 5_000)
        // Start inside the reading column's 20dp side inset, outside the file rows.
        tag("image_viewer_pager").performTouchInput {
            val x = 10.dp.toPx()
            swipe(Offset(x, height * 0.8f), Offset(x, height * 0.2f))
        }
        tag("artifact_zip_summary").assertIsNotDisplayed()
        tag("artifact_preview_surface").performScrollToKey("25:sub/inner.zip")
        tag("artifact_zip_dir_sub").assertIsDisplayed()
        text("inner.zip").performClick()
        waitTag("artifact_zip_entry_0", 5_000)
        tag("artifact_preview_surface").performScrollToKey("25:sub/inside.txt")
        openEntry("inside.txt")
        waitText("Local nested text")
        val backToArchive = str(ArtifactsR.string.artifact_zip_back)
        // Both directories must be present on the first frame with their heading.
        backToDirectory(backToArchive, "inner.zip", "artifact_zip_entry_25")
        waitText("inside.txt")
        backToDirectory(backToArchive, "draft-bundle.zip", "artifact_zip_dir_sub")
        waitTag("artifact_zip_dir_sub", 5_000)
        // Swipe to the second local item (corrupt ZIP) -> shows invalid status and inline Open
        // with.
        swipePreview()
        waitText(str(ArtifactsR.string.artifact_zip_invalid))
        tag("artifact_open_with_button").assertDisplayedAndClick()
        awaitViewIntent("application/zip", "broken-local.zip")
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi", fontScale = 2f)
    fun remoteDirectoryKeepsPositionOnReloadAndFocusOnBack() = compose.withKeyboardInput {
        mountZipArtifact(directoryZip(2_000), title = "many-dirs.zip") { model, id ->
            waitTag("artifact_zip_summary", 5_000)
            val zip = model.observePreview(id).value?.content as ArtifactContent.Zip
            val last = zip.index.entries.last()
            val lastRow = hasTestTag("artifact_zip_entry_${last.index}")
            val row = node(lastRow)
            row.assertDoesNotExist()
            tag("artifact_preview_surface").performScrollToKey(last.key)
            tag("artifact_zip_summary").assertDoesNotExist()
            row.assertIsDisplayed().assertTextContains("item-2000.txt")
            val top = row.getUnclippedBoundsInRoot().top

            // Release the file before opening any entry so Back cannot mask a lost position.
            compose.runOnIdle(model::pause)
            waitGone(lastRow, 5_000)
            compose.runOnIdle(model::resume)
            waitMainIdle(5_000) { hasAny(lastRow) }
            assertEquals(top, row.assertIsDisplayed().getUnclippedBoundsInRoot().top)

            row.performSemanticsAction(SemanticsActions.RequestFocus)
            row.assertIsFocused().performSemanticsAction(SemanticsActions.OnClick)
            waitText("Body 2000")
            desc(str(ArtifactsR.string.artifact_zip_back))
                .performSemanticsAction(SemanticsActions.OnClick)
            waitExists(lastRow and isFocused(), 5_000)
            assertEquals(top, row.assertIsDisplayed().getUnclippedBoundsInRoot().top)
        }
    }

    @Test
    fun zipEntryCodeAndHtmlFilesRenderSyntaxHighlightedCodeCards() {
        val zipBytes =
            textZip(
                "index.html" to "<h1>Hello</h1>\n",
                "src/Main.kt" to "fun main() {\n    println(\"ok\")\n}\n",
            )
        mountZipArtifact(zipBytes, title = "sources.zip") { _, _ ->
            openEntry("index.html")
            waitTag("artifact_code_preview", 5_000)
            assertDisplayed(text("HTML"), partialText("<h1>Hello</h1>"))
            // Swipe left to src/Main.kt -> renders Kotlin code card.
            swipePreview()
            waitText("Kotlin")
            partialText("fun main()").assertIsDisplayed()
        }
    }

    @Test
    fun zipEntryOfficeOpensDirectlyWhileApkRequiresConfirmation() {
        val docxBytes = "PK\u0003\u0004zip-docx-payload".toByteArray()
        val apkBytes = "apk-bytes".toByteArray()
        val zipBytes = buildZipBytes("installer.apk" to apkBytes, "report.docx" to docxBytes)
        val openWithLabel = str(MediaR.string.artifact_open_with)
        val packageTitle = str(MediaR.string.artifact_open_package_title)
        val packageConfirm = str(MediaR.string.artifact_open_package_confirm)
        val cancelLabel = str(UiR.string.settings_cancel)

        mountZipArtifact(zipBytes, title = "deliverables.zip") { _, _ ->
            // Open report.docx -> unsupported fallback shows inline Open with and launches
            // ACTION_VIEW directly with concrete Office MIME.
            openEntry("report.docx")
            awaitTagNode("artifact_open_with_button", 5_000).performClick()
            val mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            awaitViewIntent(mimeType, "report.docx", docxBytes)
            // Swipe right to installer.apk -> Open with is shown and prompts before staging/launch.
            swipePreview(right = true)
            waitText("installer.apk")
            tag("artifact_open_with_button").assertIsDisplayed()
            toolbarMore().clickAndExpect { waitText(str(MediaR.string.artifact_save)) }
            desc(str(MediaR.string.artifact_share_file)).assertIsDisplayed()
            val overflowOpenWith = node(hasText(openWithLabel) and hasAnyAncestor(isPopup()))
            overflowOpenWith.assertIsDisplayed()
            val cache = File(compose.activity.cacheDir, "artifact-shares")
            val beforeApkCopies = cache.list()?.toSet().orEmpty()
            overflowOpenWith.clickAndExpect { waitText(packageTitle) }
            text(cancelLabel).clickAndSettle()
            text(packageTitle).assertDoesNotExist()
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(beforeApkCopies, cache.list()?.toSet().orEmpty())
            tag("artifact_open_with_button").clickAndExpect { waitText(packageTitle) }
            text(packageConfirm).performClick()
            awaitViewIntent("application/vnd.android.package-archive", "installer.apk", apkBytes)
        }
    }

    @Test
    fun zipOverlayRefusesOpenWithAfterOverlayPopBeforeRecomposition() {
        val zipBytes = textZip("report.docx" to "PK\u0003\u0004zip-docx-payload")
        mountZipArtifact(zipBytes, title = "deliverables.zip") { model, _ ->
            openEntry("report.docx")
            waitTag("artifact_open_with_button", 5_000)
            // Simulate system back popping the ZIP overlay before the next recomposition frame.
            compose.runWithManualClock {
                compose.runOnUiThread {
                    val top = checkNotNull(model.previewStore.overlays.zipEntryStack.lastOrNull())
                    model.previewStore.overlays.popZipOverlay(top)
                }
                tag("artifact_open_with_button").performSemanticsAction(SemanticsActions.OnClick)
                compose.runOnUiThread { compose.mainClock.scheduler.runCurrent() }
            }
            compose.waitUntil(5_000) { model.previewStore.overlays.zipEntryStack.isEmpty() }
            compose.expectAfterIdle { assertNull(shadowOf(compose.activity).nextStartedActivity) }
            tag("artifact_action_feedback").assertDoesNotExist()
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
            localItem("local-sql-2", PreviewKind.Database, fakeDb, "application/octet-stream"),
        )
        waitText(str(MediaR.string.artifact_preview_unsupported))
        tag("artifact_open_with_button").assertDisplayedAndClick()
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
                writeBytes(buildZipBytes("db/inside.sqlite" to db.readBytes()))
            }
        mountLocalViewer(localItem("local-zip-sql-1", PreviewKind.Zip, zip, "application/zip"))
        openEntry("inside.sqlite")
        awaitTagNode("artifact_sqlite_object_notes", 5_000).performClick()
        waitTag("artifact_sqlite_table_header", 5_000)
        assertDisplayed("From archive")
        val backDescription = str(ArtifactsR.string.artifact_sqlite_back)
        backToDirectory(backDescription, "inside.sqlite", "artifact_sqlite_object_notes")
    }
}
