package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.LocalFileViewer
import ai.okou.android.chat.ModalLocalFileViewerDialog
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.runWithManualClock
import ai.okou.android.state.rememberArtifactPageState
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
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
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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
import org.robolectric.shadows.ShadowDialog

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
class ArtifactPreviewFindHostTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private fun clipboardText() =
        compose.activity
            .getSystemService(ClipboardManager::class.java)
            .primaryClip
            ?.getItemAt(0)
            ?.text
            ?.toString()

    private fun str(id: Int, vararg args: Any): String = compose.activity.getString(id, *args)

    private fun waitText(text: String) = compose.waitUntilExactlyOneExists(hasText(text), 5_000)

    private fun waitTag(tag: String) = compose.waitUntilExactlyOneExists(hasTestTag(tag), 5_000)

    private fun writeFile(name: String, bytes: ByteArray): File =
        temporary.newFile(name).apply { writeBytes(bytes) }

    private fun localItem(
        accessKey: String,
        kind: LocalFilePreviewKind,
        file: File,
        contentType: String,
        filename: String = file.name,
        fileState: LocalFileState = LocalFileState.Ready(file),
    ) =
        LocalFilePreviewItem(
            accessKey = accessKey,
            kind = kind,
            filename = filename,
            contentType = contentType,
            size = file.length(),
            file = fileState,
        )

    private fun mountLocalViewer(
        items: List<LocalFilePreviewItem>,
        scopeTitle: String? = "Attachments",
        interactive: Boolean = false,
    ) {
        compose.setContent {
            OkouTheme(dark = false) {
                if (interactive) {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        LocalFileViewer(
                            items = items,
                            wide = false,
                            onBack = {},
                            scopeTitle = scopeTitle,
                        )
                    }
                } else {
                    LocalFileViewer(
                        items = items,
                        wide = false,
                        onBack = {},
                        scopeTitle = scopeTitle,
                    )
                }
            }
        }
    }

    private fun mountLocalViewer(
        item: LocalFilePreviewItem,
        scopeTitle: String? = "Attachments",
        interactive: Boolean = false,
    ) = mountLocalViewer(listOf(item), scopeTitle = scopeTitle, interactive = interactive)

    private fun openPopupItem(label: String): SemanticsNodeInteraction {
        compose.onNodeWithContentDescription("More actions").performClick()
        waitTag("workspace_popup")
        return compose.onNode(hasAnyAncestor(hasTestTag("workspace_popup")) and hasText(label))
    }

    private fun openFindAndSearch(query: String) {
        openPopupItem("Find").performClick()
        waitTag("artifact_find_input")
        compose.onNodeWithTag("artifact_find_input").performTextInput(query)
    }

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
    ) =
        mountLocalViewer(
            localItem(accessKey, LocalFilePreviewKind.Zip, file, contentType, filename = filename),
            scopeTitle = null,
            interactive = true,
        )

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
            ArtifactFileRoutes(api)
                .apply {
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
                        body = {
                            beforeBytes()
                            bytesResponse(bytes)
                        },
                    )
                }
                .installOn(api)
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
            block(model)
        }
    }

    private fun openArchiveMenu() {
        compose
            .onNode(
                hasContentDescription(str(UiR.string.chat_more_actions)) and
                    hasAnyAncestor(hasTestTag("artifact_image_toolbar")),
            )
            .performClick()
        waitText(str(MediaR.string.artifact_save))
        compose.onNodeWithText(str(MediaR.string.artifact_share_file)).assertIsDisplayed()
    }

    private fun assertArchiveExportWithoutOpen() {
        compose.onNodeWithTag("artifact_open_with_button").assertDoesNotExist()
        openArchiveMenu()
        compose.onNodeWithText(str(MediaR.string.artifact_open_with)).assertDoesNotExist()
    }

    private fun assertUnsafeArchiveChrome() {
        waitText(str(ArtifactsR.string.artifact_zip_invalid))
        assertArchiveExportWithoutOpen()
    }

    @Test
    fun overflowMenuCopiesOnlyTheCurrentTextOrMarkdownSourceAfterFind() {
        val logFile = temporary.newFile("server.log").apply { writeText("INFO ready\nERROR boom") }
        val mdFile = temporary.newFile("guide.md").apply { writeText("# Heading\nSome markdown") }
        mountLocalViewer(
            listOf(
                localItem("log-1", LocalFilePreviewKind.Document, logFile, "text/plain"),
                localItem("md-1", LocalFilePreviewKind.Document, mdFile, "text/markdown"),
            ),
        )

        waitTag("artifact_plain_text_source")
        val findBounds = openPopupItem("Find").assertIsDisplayed().getUnclippedBoundsInRoot()
        val saveBounds =
            compose
                .onNode(hasAnyAncestor(hasTestTag("workspace_popup")) and hasText("Save file"))
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val copy = compose.onNodeWithText("Copy content")
        val copyBounds = copy.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(findBounds.top < copyBounds.top && copyBounds.top < saveBounds.top)
        copy.performClick()
        compose.waitUntil(5_000) { clipboardText() == "INFO ready\nERROR boom" }

        // The Markdown page gets a fresh Find action after switching from the log.
        openPopupItem("Find").performClick()
        waitTag("artifact_find_bar")
        compose.onNodeWithContentDescription("Close find").performClick()
        waitTag("artifact_image_toolbar")

        compose.onNodeWithTag("image_viewer_pager").performTouchInput { swipeLeft() }
        waitText("Heading")
        val find = openPopupItem("Find")
        val save =
            compose.onNode(hasAnyAncestor(hasTestTag("workspace_popup")) and hasText("Save file"))
        assertTrue(find.getUnclippedBoundsInRoot().top < save.getUnclippedBoundsInRoot().top)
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
        val item = localItem("large-log", LocalFilePreviewKind.Document, file, "text/plain")
        var allowed by mutableStateOf(true)
        compose.setContent {
            OkouTheme(dark = false) {
                LocalFileViewer(item = item, wide = false, onBack = {}, canAccess = { allowed })
            }
        }
        waitText("complete line")
        openPopupItem("Copy preview").performClick()
        compose.waitUntil(5_000) { clipboardText() == "complete line" }
        compose.runOnIdle { allowed = false }
        openPopupItem("Find").assertIsDisplayed()
        compose.onNodeWithText("Copy preview").assertDoesNotExist()
        compose.onNodeWithText("Copy content").assertDoesNotExist()
    }

    @Test
    fun markdownArchiveEntryFindSearchesItsOwnDocument() {
        val zip = writeFile("docs.zip", textZip("Guide.md" to "# Steps\n\n- Step one\n- Step two"))
        mountLocalViewer(localItem("docs", LocalFilePreviewKind.Zip, zip, "application/zip"))
        waitTag("artifact_zip_entry_0")
        compose.onNodeWithTag("artifact_zip_entry_0").performClick()
        waitText("Steps")
        openPopupItem("Copy content").performClick()
        compose.waitUntil(5_000) { clipboardText() == "# Steps\n\n- Step one\n- Step two" }
        openFindAndSearch("step")
        waitText("1 / 3")
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitTag("artifact_image_toolbar")
        compose.onNodeWithText("Steps").assertIsDisplayed()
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
        mountLocalViewer(localItem("zip-1", LocalFilePreviewKind.Zip, zipFile, "application/zip"))

        waitTag("artifact_zip_entry_1")
        // Filter parent archive to "auth" -> only src/auth/Token.kt remains.
        openFindAndSearch("auth")
        waitText("1 / 3")
        compose.onNodeWithTag("artifact_zip_entry_0").assertDoesNotExist()
        compose.onNodeWithTag("artifact_zip_entry_1").assertIsDisplayed().performClick()

        // Inside ZipEntrySequenceScreen, open independent Find on Token.kt.
        waitTag("artifact_code_preview")
        openFindAndSearch("token")
        waitText("1 / 3")

        // First Back closes child entry Find; second Back returns to parent archive with filter
        // intact.
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitTag("artifact_image_toolbar")
        compose.runWithManualClock {
            compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.mainClock.advanceTimeUntil(1_000) {
                compose
                    .onAllNodes(hasTestTag("artifact_zip_summary"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            // The first frame back must already show the filtered directory.
            compose.onNodeWithTag("artifact_zip_entry_1").assertExists()
            compose.onNodeWithTag("artifact_zip_entry_0").assertDoesNotExist()
            compose.onNodeWithTag("artifact_zip_entry_2").assertDoesNotExist()
        }
        waitTag("artifact_find_bar")
        waitText("1 / 3")
        compose.onNodeWithTag("artifact_zip_entry_1").assertIsDisplayed()
        compose.onNodeWithTag("artifact_zip_entry_0").assertDoesNotExist()
    }

    @Test
    fun pagerSwitchResetsOpenFindStateCleanly() {
        val file1 = temporary.newFile("a.txt").apply { writeText("needle one needle two") }
        val file2 = temporary.newFile("b.txt").apply { writeText("other content needle") }
        mountLocalViewer(
            listOf(
                localItem("txt-1", LocalFilePreviewKind.Document, file1, "text/plain"),
                localItem("txt-2", LocalFilePreviewKind.Document, file2, "text/plain"),
            ),
        )

        waitTag("artifact_plain_text_source")
        openFindAndSearch("needle")
        waitText("1 / 2")

        compose.onNodeWithTag("image_viewer_pager").performTouchInput { swipeLeft() }
        waitTag("artifact_image_toolbar")
        compose.onNodeWithTag("artifact_find_bar").assertDoesNotExist()
    }

    @Test
    fun localPdfWithoutSearchFeatureHidesFindInOverflowMenu() {
        attachRobolectricDisplay(compose.activity)
        val pdfFile = temporary.newFile("old-api.pdf").apply { writeText("%PDF-1.7") }
        val handle = FakePdfDocumentHandle(Uri.fromFile(pdfFile), pageCount = 2)
        val item = localItem("pdf-1", LocalFilePreviewKind.Pdf, pdfFile, "application/pdf")
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(
                    LocalPdfDocumentOpener provides
                        PdfDocumentOpener { _, _, _ -> handle.document },
                    LocalPdfTextSearchSupported provides false,
                ) {
                    LocalFileViewer(
                        item = item,
                        wide = false,
                        onBack = {},
                        scopeTitle = "Attachments",
                    )
                }
            }
        }

        waitTag("artifact_pdf_surface")
        openPopupItem("Find").assertDoesNotExist()
    }

    @Test
    fun contentBecomingUnavailableClosesOpenFindBarAndHidesFind() {
        val logFile = temporary.newFile("ephemeral.log").apply { writeText("alpha one alpha two") }
        var fileState by mutableStateOf<LocalFileState>(LocalFileState.Ready(logFile))
        compose.setContent {
            OkouTheme(dark = false) {
                val item =
                    localItem(
                        "doc-revoke-1",
                        LocalFilePreviewKind.Document,
                        logFile,
                        "text/plain",
                        fileState = fileState,
                    )
                LocalFileViewer(
                    item = item,
                    wide = false,
                    onBack = {},
                    scopeTitle = "Attachments",
                )
            }
        }

        waitTag("artifact_plain_text_source")
        openFindAndSearch("alpha")
        waitText("1 / 2")

        compose.runOnIdle { fileState = LocalFileState.Unavailable }
        waitTag("artifact_image_toolbar")
        compose.onNodeWithTag("artifact_find_bar").assertDoesNotExist()
        compose.onNodeWithContentDescription("More actions").assertDoesNotExist()
    }

    @Test
    fun modalLocalFileViewerDialogBackClosesFindBeforeDismissingModal() {
        val logFile = temporary.newFile("modal.log").apply { writeText("alpha one alpha two") }
        val item = localItem("modal-doc-1", LocalFilePreviewKind.Document, logFile, "text/plain")
        var modalOpen by mutableStateOf(true)
        var modalDismissed = 0
        compose.setContent {
            OkouTheme(dark = false) {
                if (modalOpen) {
                    ModalLocalFileViewerDialog(
                        onBack = {
                            modalDismissed += 1
                            modalOpen = false
                        },
                    ) {
                        LocalFileViewer(
                            item = item,
                            wide = false,
                            handleSystemBack = false,
                            onBack = {
                                modalDismissed += 1
                                modalOpen = false
                            },
                            scopeTitle = "Attachments",
                        )
                    }
                }
            }
        }

        waitTag("artifact_plain_text_source")
        openPopupItem("Find").performClick()
        waitTag("artifact_find_bar")

        // First System Back on the modal Dialog closes Find without dismissing the modal.
        compose.runOnIdle {
            (ShadowDialog.getLatestDialog() as ComponentDialog)
                .onBackPressedDispatcher
                .onBackPressed()
        }
        waitTag("artifact_image_toolbar")
        compose.onNodeWithTag("artifact_find_bar").assertDoesNotExist()
        assertEquals(0, modalDismissed)

        // Second System Back dismisses the modal Dialog.
        compose.runOnIdle {
            (ShadowDialog.getLatestDialog() as ComponentDialog)
                .onBackPressedDispatcher
                .onBackPressed()
        }
        compose.waitUntil(5_000) { modalDismissed == 1 }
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

            waitTag("artifact_zip_summary")
            compose
                .onAllNodesWithText(str(ArtifactsR.string.artifact_zip), substring = true)
                .onFirst()
                .assertIsDisplayed()
            compose.onNodeWithTag("artifact_zip_dir_nested").assertIsDisplayed()
            compose.onNodeWithText("inner.zip").performClick()

            waitText("hello.txt")
            compose.onNodeWithText("hello.txt").performClick()
            waitText("Inside ZIP inside TarGz")

            val backToArchive = str(ArtifactsR.string.artifact_zip_back)
            compose.onNodeWithContentDescription(backToArchive).performClick()
            waitText("hello.txt")
            compose.onNodeWithContentDescription(backToArchive).performClick()
            waitTag("artifact_zip_dir_nested")
        }
    }

    @Test
    fun rendersLocalZipContainingNestedTarGzAndOpensLeafEntry() {
        val innerTarGz =
            buildTarGzBytes(listOf("./src/leaf.txt" to "Inside TarGz inside ZIP".toByteArray()))
        val outerZipFile =
            writeFile("outer.zip", buildZipBytes(listOf("bundles/nested.tar.gz" to innerTarGz)))

        showLocalArchive("local-outer-zip", "outer.zip", "application/zip", outerZipFile)

        waitTag("artifact_zip_dir_bundles")
        compose.onNodeWithText("nested.tar.gz").performClick()
        waitTag("artifact_zip_dir_src")
        compose.onNodeWithText("leaf.txt").performClick()
        waitText("Inside TarGz inside ZIP")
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
            compose.onNodeWithText(openWith).performClick()
            waitText(str(MediaR.string.artifact_open_denied))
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

        waitText("app.log")
        compose.onNodeWithText("app.log").performClick()
        waitTag("artifact_text_truncation_notice")
        compose
            .onNodeWithText(
                str(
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

        waitText("server.log")
        compose.onNodeWithText("server.log").performClick()
        waitTag("artifact_text_truncation_notice")
        compose.onNodeWithText("standalone-gzip-header", substring = true).assertIsDisplayed()
    }

    @Test
    fun rendersNestedGzAndJarEntriesInsideLocalZip() {
        val innerGzBytes = gzipBytes("Inside GZ inside ZIP".toByteArray())
        val innerJarBytes = textZip("README.txt" to "Inside JAR package")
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
        val backToArchive = str(ArtifactsR.string.artifact_zip_back)

        showLocalArchive(
            "local-outer-zip-nested",
            "packages-nested.zip",
            "application/zip",
            outerZipFile,
        )

        waitText("service.log.gz")
        compose.onNodeWithText("service.log.gz").performClick()
        waitText("service.log")
        compose.onNodeWithText("service.log").performClick()
        waitText("Inside GZ inside ZIP")

        compose.onNodeWithContentDescription(backToArchive).performClick()
        waitText("service.log")
        compose.onNodeWithContentDescription(backToArchive).performClick()
        waitText("demo.jar")

        compose.onNodeWithText("demo.jar").performClick()
        waitText("README.txt")
        compose.onNodeWithText("README.txt").performClick()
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
        mountLocalViewer(
            localItem("local-sql-1", LocalFilePreviewKind.Database, db, "application/vnd.sqlite3"),
            scopeTitle = null,
            interactive = true,
        )

        waitTag("artifact_sqlite_object_tasks")
        compose.onNodeWithTag("artifact_sqlite_object_tasks").performClick()

        waitTag("artifact_sqlite_table_header")
        compose.onNodeWithText("Ship preview").assertIsDisplayed()

        compose
            .onNodeWithContentDescription(str(ArtifactsR.string.artifact_sqlite_back))
            .performClick()

        waitTag("artifact_sqlite_object_tasks")
    }

    @Test
    fun localFileViewerSqliteTableDetailFiltersAndSortsRows() {
        val db =
            temporary.createSqliteFile(
                "sortable.sqlite",
                "CREATE TABLE metrics (name TEXT, value INTEGER)",
                "INSERT INTO metrics VALUES ('Gamma', 30)",
                "INSERT INTO metrics VALUES ('Alpha', 5)",
                "INSERT INTO metrics VALUES ('Beta', 12)",
            )
        mountLocalViewer(
            localItem(
                "local-sql-sort-1",
                LocalFilePreviewKind.Database,
                db,
                "application/vnd.sqlite3",
            ),
            scopeTitle = null,
            interactive = true,
        )

        waitTag("artifact_sqlite_object_metrics")
        compose.onNodeWithTag("artifact_sqlite_object_metrics").performClick()
        waitTag("artifact_sqlite_find_button")

        // Sort ascending by value (Alpha 5 < Beta 12 < Gamma 30).
        compose.onNodeWithTag("artifact_sqlite_header_1").performClick()
        compose.waitUntil(5_000) {
            val alphaTop = compose.onNodeWithText("Alpha").getUnclippedBoundsInRoot().top
            val betaTop = compose.onNodeWithText("Beta").getUnclippedBoundsInRoot().top
            val gammaTop = compose.onNodeWithText("Gamma").getUnclippedBoundsInRoot().top
            alphaTop < betaTop && betaTop < gammaTop
        }

        // Open Find and filter for "al" (matches Alpha; Beta and Gamma hidden).
        compose.onNodeWithTag("artifact_sqlite_find_button").performClick()
        waitTag("artifact_find_input")
        compose.onNodeWithTag("artifact_find_input").performTextInput("al")
        waitText("1 / 3")
        compose.onNodeWithText("Alpha").assertIsDisplayed()
        compose.onNodeWithText("Beta").assertDoesNotExist()
    }
}
