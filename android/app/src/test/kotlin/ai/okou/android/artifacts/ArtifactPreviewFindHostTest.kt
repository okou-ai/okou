package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.LocalFilePreviewKind as Kind
import ai.okou.android.chat.*
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import android.net.Uri
import android.text.format.Formatter
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.lifecycle.viewmodel.*
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

@OptIn(ExperimentalTestApi::class)
internal class ArtifactPreviewFindHostTest : ArtifactPreviewUiFixture() {
    private fun clipboardText() =
        compose.activity.clipboardManager().primaryClip?.getItemAt(0)?.text?.toString()

    private fun mountAttachments(items: List<LocalFilePreviewItem>) =
        mountLocalViewer(items, scopeTitle = "Attachments", interactive = false)

    private fun mountAttachments(item: LocalFilePreviewItem) = mountAttachments(listOf(item))

    private fun openPopupItem(label: String): SemanticsNodeInteraction {
        desc("More actions").clickAndExpect { waitTag("workspace_popup", 5_000) }
        return popupItem(label)
    }

    private fun popupItem(label: String) = node(inTag("workspace_popup") and hasText(label))

    private fun openFindAndSearch(query: String) {
        openPopupItem("Find").performClick()
        awaitTagNode("artifact_find_input", 5_000).performTextInput(query)
    }

    private fun pressBack() = compose.runOnUiThread {
        compose.activity.onBackPressedDispatcher.onBackPressed()
    }

    private fun showLocalArchive(
        accessKey: String,
        filename: String,
        contentType: String,
        file: File,
    ) = mountLocalViewer(localItem(accessKey, Kind.Zip, file, contentType, filename = filename))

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
    ) =
        withRemoteArtifactPreview(
            id = id,
            filename = filename,
            kind = ArtifactKind.File,
            routes = {
                file(
                    id = id,
                    filename = filename,
                    bytes = bytes,
                    ref = refName,
                    fileId = fileId,
                    contentType = "application/gzip",
                    date = "2026-12-18T10:00:00.000Z",
                    path = bytesPath,
                    downloadPath = "/download/$refName",
                    downloadBody = { bytesResponse(downloadBytes()) },
                ) {
                    beforeBytes()
                    bytesResponse(bytes)
                }
            },
            block = block,
        )

    private fun openArchiveMenu() {
        toolbarMore().clickAndExpect { waitText(str(MediaR.string.artifact_save)) }
        desc(str(MediaR.string.artifact_share_file)).assertExists()
    }

    private fun assertArchiveExportWithoutOpen() {
        tag("artifact_open_with_button").assertDoesNotExist()
        openArchiveMenu()
        text(str(MediaR.string.artifact_open_with)).assertDoesNotExist()
    }

    private fun assertUnsafeArchiveChrome() {
        waitText(str(ArtifactsR.string.artifact_zip_invalid))
        assertArchiveExportWithoutOpen()
    }

    @Test
    fun overflowMenuCopiesOnlyTheCurrentTextOrMarkdownSourceAfterFind() {
        val logFile = temporary.newFile("server.log").apply { writeText("INFO ready\nERROR boom") }
        val mdFile = temporary.newFile("guide.md").apply { writeText("# Heading\nSome markdown") }
        mountAttachments(
            listOf(
                localItem("log-1", Kind.Document, logFile, "text/plain"),
                localItem("md-1", Kind.Document, mdFile, "text/markdown"),
            ),
        )
        waitTag("artifact_plain_text_source", 5_000)
        val findBounds = openPopupItem("Find").displayedBounds()
        val saveBounds = popupItem("Save file").displayedBounds()
        val copy = text("Copy content")
        val copyBounds = copy.displayedBounds()
        assertTrue(findBounds.top < copyBounds.top && copyBounds.top < saveBounds.top)
        copy.performClick()
        compose.waitUntil(5_000) { clipboardText() == "INFO ready\nERROR boom" }
        // The Markdown page gets a fresh Find action after switching from the log.
        openPopupItem("Find").clickAndExpect { waitTag("artifact_find_bar", 5_000) }
        desc("Close find").clickAndExpect { waitTag("artifact_image_toolbar", 5_000) }
        tag("image_viewer_pager").performTouchInput { swipeLeft() }
        waitText("Heading")
        assertTrue(openPopupItem("Find").bounds().top < popupItem("Save file").bounds().top)
        copy.performClick()
        compose.waitUntil(5_000) { clipboardText() == "# Heading\nSome markdown" }
        openFindAndSearch("heading")
        waitText("1 / 1")
    }

    @Test
    fun truncatedLogCopiesOnlyThePreparedPrefixAndLosesCopyWhenAccessIsRevoked() {
        val file =
            temporary.newFile("large.log").apply {
                writeText("complete line\n" + "x".repeat(MAX_ARTIFACT_TEXT_BYTES.toInt()))
            }
        val item = localItem("large-log", Kind.Document, file, "text/plain")
        var allowed by mutableStateOf(true)
        compose.setOkouContent {
            LocalFileViewer(item = item, wide = false, onBack = {}, canAccess = { allowed })
        }
        waitText("complete line")
        openPopupItem("Copy preview").performClick()
        compose.waitUntil(5_000) { clipboardText() == "complete line" }
        compose.runOnIdle { allowed = false }
        openPopupItem("Find").assertIsDisplayed()
        assertMissing("Copy preview", "Copy content")
    }

    @Test
    fun markdownArchiveEntryFindSearchesItsOwnDocument() {
        val zip = writeFile("docs.zip", textZip("Guide.md" to "# Steps\n\n- Step one\n- Step two"))
        mountAttachments(localItem("docs", Kind.Zip, zip, "application/zip"))
        awaitTagNode("artifact_zip_entry_0", 5_000).clickAndExpect { waitText("Steps") }
        openPopupItem("Copy content").performClick()
        compose.waitUntil(5_000) { clipboardText() == "# Steps\n\n- Step one\n- Step two" }
        openFindAndSearch("step")
        waitText("1 / 3")
        pressBack()
        waitTag("artifact_image_toolbar", 5_000)
        assertDisplayed("Steps")
    }

    @Test
    fun localArchiveFilterPreservesStateAcrossEntryDrillDownAndSupportsEntryFind() {
        val zipFile =
            writeFile(
                "bundle.zip",
                textZip(
                    "README.md" to "# Root readme",
                    "src/auth/Token.kt" to "val token = \"abc\"\nval nextToken = token",
                    "src/ui/Theme.kt" to "val palette = 1",
                ),
            )
        mountAttachments(localItem("zip-1", Kind.Zip, zipFile, "application/zip"))
        waitTag("artifact_zip_entry_1", 5_000)
        // Filter parent archive to "auth" -> only src/auth/Token.kt remains.
        openFindAndSearch("auth")
        waitText("1 / 3")
        tag("artifact_zip_entry_0").assertDoesNotExist()
        tag("artifact_zip_entry_1").assertDisplayedAndClick()
        // Inside ZipEntrySequenceScreen, open independent Find on Token.kt.
        waitTag("artifact_code_preview", 5_000)
        openFindAndSearch("token")
        waitText("1 / 3")
        // First Back closes child entry Find; second Back returns to parent archive with filter
        // intact.
        pressBack()
        waitTag("artifact_image_toolbar", 5_000)
        compose.runWithManualClock {
            pressBack()
            compose.mainClock.advanceTimeUntil(1_000) { hasAny(hasTestTag("artifact_zip_summary")) }
            // The first frame back must already show the filtered directory.
            tag("artifact_zip_entry_1").assertExists()
            assertMissing(tag("artifact_zip_entry_0"), tag("artifact_zip_entry_2"))
        }
        waitTag("artifact_find_bar", 5_000)
        waitText("1 / 3")
        assertDisplayedWithout(tag("artifact_zip_entry_1"), tag("artifact_zip_entry_0"))
    }

    private fun withLinkedArchive(count: Int, block: (ArtifactCatalogModel) -> Unit) {
        val guideId = "10000000-3000-4000-8000-000000000011"
        withRemoteArtifactPreview(
            id = guideId,
            filename = "guide.md",
            kind = ArtifactKind.File,
            routes = {
                file(
                    id = guideId,
                    filename = "guide.md",
                    bytes = "[Browse files](/artifacts/zipfiles01.zip)".encodeToByteArray(),
                    contentType = "text/markdown",
                    ref = "zipguide01.md",
                )
                file(
                    id = "10000000-3000-4000-8000-000000000012",
                    filename = "bundle.zip",
                    bytes = directoryZip(count),
                    ref = "zipfiles01.zip",
                )
            },
        ) { model ->
            waitText("Browse files")
            text("Browse files").performFirstLinkClick()
            waitTag("artifact_zip_summary", 5_000)
            block(model)
        }
    }

    @Test
    fun linkedArchiveKeepsItsFilterAfterReturningFromAnEntry() {
        withLinkedArchive(25) {
            openFindAndSearch("item-0025")
            waitText("1 / 25")
            openEntry("item-0025.txt")
            waitText("Body 25")
            waitGone(hasTestTag("artifact_zip_summary"), 5_000)
            pressBack()
            waitText("1 / 25")
            tag("artifact_find_input").assertTextContains("item-0025")
            text("item-0025.txt").assertIsDisplayed()
        }
    }

    @Test
    @KeyboardInput
    fun linkedArchiveKeepsFilteredPositionOnReloadAndFocusesTheLastViewedFile() {
        withLinkedArchive(2_000) { model ->
            openFindAndSearch("dir2")
            waitText("667 / 2,000")
            // The fixture interleaves three directories. Consecutive rows are three records apart.
            tag("artifact_preview_surface").performScrollToKey("997:dir2/item-0998.txt")
            val anchor = hasText("item-0998.txt")
            val top = node(anchor).assertIsDisplayed().getUnclippedBoundsInRoot().top
            compose.runOnIdle(model::pause)
            waitGone(anchor, 5_000)
            compose.runOnIdle(model::resume)
            waitMainIdle(5_000) { hasAny(anchor) }
            assertEquals(top, node(anchor).assertIsDisplayed().getUnclippedBoundsInRoot().top)
            tag("artifact_find_input").assertTextContains("dir2")
            waitText("667 / 2,000")

            val opened = text("item-1001.txt")
            opened.performSemanticsAction(SemanticsActions.RequestFocus)
            opened.assertIsFocused().performSemanticsAction(SemanticsActions.OnClick)
            waitText("Body 1001")
            waitGone(anchor, 5_000)
            tag("image_viewer_pager").performSemanticsAction(SemanticsActions.PageRight)
            waitText("Body 1004")
            pressBack()

            val destination = hasText("item-1004.txt") and isFocused()
            awaitMatch(destination, 5_000).assertIsDisplayed()
            tag("artifact_find_input").assertTextContains("dir2")
            waitText("667 / 2,000")
            assertEquals(top, node(anchor).assertIsDisplayed().getUnclippedBoundsInRoot().top)
        }
    }

    @Test
    fun pagerSwitchResetsOpenFindStateCleanly() {
        val file1 = temporary.newFile("a.txt").apply { writeText("needle one needle two") }
        val file2 = temporary.newFile("b.txt").apply { writeText("other content needle") }
        mountAttachments(
            listOf(
                localItem("txt-1", Kind.Document, file1, "text/plain"),
                localItem("txt-2", Kind.Document, file2, "text/plain"),
            ),
        )
        waitTag("artifact_plain_text_source", 5_000)
        openFindAndSearch("needle")
        waitText("1 / 2")
        tag("image_viewer_pager").performTouchInput { swipeLeft() }
        waitTag("artifact_image_toolbar", 5_000)
        tag("artifact_find_bar").assertDoesNotExist()
    }

    @Test
    fun localPdfWithoutSearchFeatureHidesFindInOverflowMenu() {
        attachRobolectricDisplay(compose.activity)
        val pdfFile = temporary.newFile("old-api.pdf").apply { writeText("%PDF-1.7") }
        val handle = FakePdfDocumentHandle(Uri.fromFile(pdfFile))
        val item = localItem("pdf-1", Kind.Pdf, pdfFile, "application/pdf")
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalPdfDocumentOpener provides PdfDocumentOpener { _, _, _ -> handle.document },
                LocalPdfTextSearchSupported provides false,
            ) {
                LocalFileViewer(item = item, wide = false, onBack = {}, scopeTitle = "Attachments")
            }
        }
        waitTag("artifact_pdf_surface", 5_000)
        openPopupItem("Find").assertDoesNotExist()
    }

    @Test
    fun contentBecomingUnavailableClosesOpenFindBarAndHidesFind() {
        val logFile = temporary.newFile("ephemeral.log").apply { writeText("alpha one alpha two") }
        var fileState by mutableStateOf<LocalFileState>(LocalFileState.Ready(logFile))
        compose.setOkouContent {
            val item =
                localItem(
                    "doc-revoke-1",
                    Kind.Document,
                    logFile,
                    "text/plain",
                    fileState = fileState,
                )
            LocalFileViewer(item = item, wide = false, onBack = {}, scopeTitle = "Attachments")
        }
        waitTag("artifact_plain_text_source", 5_000)
        openFindAndSearch("alpha")
        waitText("1 / 2")
        compose.runOnIdle { fileState = LocalFileState.Unavailable }
        waitTag("artifact_image_toolbar", 5_000)
        assertMissing(tag("artifact_find_bar"), desc("More actions"))
    }

    @Test
    fun modalLocalFileViewerDialogBackClosesFindBeforeDismissingModal() {
        val logFile = temporary.newFile("modal.log").apply { writeText("alpha one alpha two") }
        val item = localItem("modal-doc-1", Kind.Document, logFile, "text/plain")
        var modalOpen by mutableStateOf(true)
        var modalDismissed = 0
        compose.setOkouContent {
            if (modalOpen) {
                val close = {
                    modalDismissed += 1
                    modalOpen = false
                }
                ModalLocalFileViewerDialog(onBack = close) {
                    LocalFileViewer(
                        item = item,
                        wide = false,
                        handleSystemBack = false,
                        onBack = close,
                        scopeTitle = "Attachments",
                    )
                }
            }
        }
        waitTag("artifact_plain_text_source", 5_000)
        openPopupItem("Find").clickAndExpect { waitTag("artifact_find_bar", 5_000) }
        // First System Back on the modal Dialog closes Find without dismissing the modal.
        pressDialogBack()
        waitTag("artifact_image_toolbar", 5_000)
        tag("artifact_find_bar").assertDoesNotExist()
        assertEquals(0, modalDismissed)
        // Second System Back dismisses the modal Dialog.
        pressDialogBack()
        compose.waitUntil(5_000) { modalDismissed == 1 }
    }

    @Test
    fun rendersTarGzDirectoryListAndNestedCrossFormatZipInsideTarGz() {
        val innerZip = buildZipBytes("hello.txt" to "Inside ZIP inside TarGz".toByteArray())
        val outerTarGz =
            buildTarGzBytes(
                listOf("./README.md" to "# Outer".toByteArray(), "./nested/inner.zip" to innerZip),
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
            waitMainIdle(5_000) {
                model.observePreview(tarGzId).value?.content is ArtifactContent.Zip
            }
            waitTag("artifact_zip_summary", 5_000)
            compose
                .onAllNodesWithText(str(MediaR.string.artifact_zip), substring = true)
                .onFirst()
                .assertIsDisplayed()
            tag("artifact_zip_dir_nested").assertIsDisplayed()
            text("inner.zip").performClick()
            openEntry("hello.txt")
            waitText("Inside ZIP inside TarGz")
            val backToArchive = str(ArtifactsR.string.artifact_zip_back)
            desc(backToArchive).clickAndExpect { waitText("hello.txt") }
            desc(backToArchive).clickAndExpect { waitTag("artifact_zip_dir_nested", 5_000) }
        }
    }

    @Test
    fun rendersLocalZipContainingNestedTarGzAndOpensLeafEntry() {
        val innerTarGz =
            buildTarGzBytes(listOf("./src/leaf.txt" to "Inside TarGz inside ZIP".toByteArray()))
        val outerZipFile =
            writeFile("outer.zip", buildZipBytes("bundles/nested.tar.gz" to innerTarGz))
        showLocalArchive("local-outer-zip", "outer.zip", "application/zip", outerZipFile)
        waitTag("artifact_zip_dir_bundles", 5_000)
        text("nested.tar.gz").clickAndExpect { waitTag("artifact_zip_dir_src", 5_000) }
        text("leaf.txt").clickAndExpect { waitText("Inside TarGz inside ZIP") }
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
            releaseLatches(release) {
                val preview = model.observePreview(id)
                waitMainIdle(5_000) {
                    preview.value?.access?.save != null && preview.value?.content == null
                }
                assertArchiveExportWithoutOpen()
            }
            waitText(str(ArtifactsR.string.artifact_zip_invalid))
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
            waitText("readme.txt")
            val openWith = str(MediaR.string.artifact_open_with)
            openArchiveMenu()
            text(openWith).clickAndExpect { waitText(str(MediaR.string.artifact_open_denied)) }
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            download.set(safe)
            openArchiveMenu()
            text(openWith).clickAndExpect { awaitViewIntent() }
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
        val bytes = buildTarGzBytes(listOf("./logs/app.log" to oversizedPayload))
        val tarGzFile = writeFile("oversized-log.tar.gz", bytes)
        val previewLabel = Formatter.formatShortFileSize(compose.activity, MAX_ZIP_TEXT_BYTES)
        val totalLabel =
            Formatter.formatShortFileSize(compose.activity, oversizedPayload.size.toLong())
        showLocalArchive(
            "local-oversized-targz",
            "oversized-log.tar.gz",
            "application/gzip",
            tarGzFile,
        )
        openEntry("app.log")
        waitTag("artifact_text_truncation_notice", 5_000)
        text(
                str(
                    ArtifactsR.string.artifact_text_truncated_of_total_exportable,
                    previewLabel,
                    totalLabel,
                ),
            )
            .assertIsDisplayed()
        partialText("targz-log-header-line").assertIsDisplayed()
    }

    @Test
    fun rendersStandaloneGzipAsOneEntryListWithTruncatedTextPreview() {
        val header = "standalone-gzip-header\n"
        val oversizedPayload =
            (header + "g".repeat(MAX_ZIP_TEXT_BYTES.toInt() + 12_000)).encodeToByteArray()
        val standaloneFile = writeFile("opaque-mail-temp.tmp", gzipBytes(oversizedPayload))
        showLocalArchive("local-standalone-gz", "server.log.gz", "application/gzip", standaloneFile)
        openEntry("server.log")
        waitTag("artifact_text_truncation_notice", 5_000)
        partialText("standalone-gzip-header").assertIsDisplayed()
    }

    @Test
    fun rendersNestedGzAndJarEntriesInsideLocalZip() {
        val innerGzBytes = gzipBytes("Inside GZ inside ZIP".toByteArray())
        val innerJarBytes = textZip("README.txt" to "Inside JAR package")
        val zipBytes =
            buildZipBytes(
                "logs/service.log.gz" to innerGzBytes,
                "libs/demo.jar" to innerJarBytes,
            )
        val outerZipFile = writeFile("packages-nested.zip", zipBytes)
        val backToArchive = str(ArtifactsR.string.artifact_zip_back)
        showLocalArchive(
            "local-outer-zip-nested",
            "packages-nested.zip",
            "application/zip",
            outerZipFile,
        )
        openEntry("service.log.gz")
        openEntry("service.log")
        waitText("Inside GZ inside ZIP")
        desc(backToArchive).clickAndExpect { waitText("service.log") }
        desc(backToArchive).performClick()
        openEntry("demo.jar")
        openEntry("README.txt")
        waitText("Inside JAR package")
    }

    @Test
    fun localFileViewerRendersSqliteOverviewAndOpensTableDetailOverlay() {
        val db =
            temporary.createSqliteFile(
                "local.sqlite",
                "CREATE TABLE tasks (id INTEGER PRIMARY KEY, title TEXT)",
                "INSERT INTO tasks VALUES (1, 'Ship preview')",
            )
        mountLocalViewer(localItem("local-sql-1", Kind.Database, db, "application/vnd.sqlite3"))
        awaitTagNode("artifact_sqlite_object_tasks", 5_000).performClick()
        waitTag("artifact_sqlite_table_header", 5_000)
        assertDisplayed("Ship preview")
        desc(str(ArtifactsR.string.artifact_sqlite_back)).performClick()
        waitTag("artifact_sqlite_object_tasks", 5_000)
    }
}
